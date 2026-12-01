package com.briqt.moke.terminal.sftp

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom

data class RemoteFileSnapshot(
    val path: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    val isDir: Boolean,
    val isSymlink: Boolean,
    val permissionsMask: Int,
    val permissions: String,
)

enum class ViewerFormat {
    CODE_OR_TEXT,
    MARKDOWN,
    HTML,
    SVG,
    BITMAP_IMAGE,
    PDF,
}

enum class TextCharset(val displayName: String) {
    UTF_8("UTF-8"),
    UTF_16LE("UTF-16 LE"),
    UTF_16BE("UTF-16 BE"),
    GB18030("GB18030"),
    LOSSY_UTF8("UTF-8 (lossy)"),
}

enum class LineEnding {
    LF,
    CRLF,
}

data class DecodedText(
    val text: String,
    val charset: TextCharset,
    val hasBom: Boolean,
    val lineEnding: LineEnding,
) {
    val canEdit: Boolean get() = charset != TextCharset.LOSSY_UTF8
}

sealed interface RemoteFileContent {
    val snapshot: RemoteFileSnapshot

    data class Text(
        override val snapshot: RemoteFileSnapshot,
        val format: ViewerFormat,
        val decoded: DecodedText,
    ) : RemoteFileContent

    data class TailText(
        override val snapshot: RemoteFileSnapshot,
        val text: String,
        val fromOffset: Long,
    ) : RemoteFileContent

    data class OversizedText(
        override val snapshot: RemoteFileSnapshot,
        val limitBytes: Long = RemoteFileLimits.TEXT_HARD_BYTES,
    ) : RemoteFileContent

    data class Binary(
        override val snapshot: RemoteFileSnapshot,
    ) : RemoteFileContent

    data class OversizedMedia(
        override val snapshot: RemoteFileSnapshot,
        val format: ViewerFormat,
        val limitBytes: Long,
    ) : RemoteFileContent

    /** Between the soft and hard limit: nothing beyond the probe has been read until the user confirms. */
    data class ConfirmLargePreview(
        override val snapshot: RemoteFileSnapshot,
        val format: ViewerFormat,
        val softLimitBytes: Long,
    ) : RemoteFileContent {
        val isText: Boolean get() = format.isTextual
    }

    /** Read-only text streamed to a private cache file; decoded inside the WebView renderer process. */
    data class LargeText(
        override val snapshot: RemoteFileSnapshot,
        val format: ViewerFormat,
        val localCacheFile: File,
        val charset: TextCharset,
        val lineEnding: LineEnding,
    ) : RemoteFileContent

    data class BitmapImage(
        override val snapshot: RemoteFileSnapshot,
        val localCacheFile: File,
    ) : RemoteFileContent

    data class SvgImage(
        override val snapshot: RemoteFileSnapshot,
        val localCacheFile: File,
    ) : RemoteFileContent

    data class PdfDocument(
        override val snapshot: RemoteFileSnapshot,
        val localCacheFile: File,
    ) : RemoteFileContent
}

sealed interface SaveOutcome {
    data class Saved(val snapshot: RemoteFileSnapshot) : SaveOutcome
    data class Conflict(val currentRemote: RemoteStat?) : SaveOutcome
}

internal class TempOpenFailedException(cause: Exception) : IOException(cause.message, cause)

internal interface SftpSaveOps {
    fun statExistence(path: String): RemoteStat?
    fun isSymlinkNow(path: String): Boolean = false
    fun statSnapshot(path: String): RemoteFileSnapshot
    fun writeExclusiveNew(path: String, bytes: ByteArray)
    fun chmod(path: String, permissionsMask: Int)
    fun renameOverwrite(tmpPath: String, targetPath: String)
    fun writeInPlaceTruncate(path: String, bytes: ByteArray)
    fun rm(path: String)
}

/** Preview limits use decimal MB, the unit the file list shows, so "10 MB" means what the user sees. */
object RemoteFileLimits {
    private const val MB = 1000L * 1000
    const val PROBE_BYTES = 8 * 1024
    /** Text up to this size is held in memory and may be edited; larger text is streamed to disk read-only. */
    const val EDITABLE_TEXT_BYTES = 5 * MB
    const val TEXT_SOFT_BYTES = 10 * MB
    const val TEXT_HARD_BYTES = 50 * MB
    const val IMAGE_SOFT_BYTES = 10 * MB
    const val IMAGE_HARD_BYTES = 100 * MB
    const val PDF_SOFT_BYTES = 20 * MB
    const val PDF_HARD_BYTES = 200 * MB
    const val TAIL_READ_BYTES = 512 * 1024
}

/** Soft limit: preview opens without asking. Hard limit: no built-in whole-file preview. */
data class PreviewLimits(val softBytes: Long, val hardBytes: Long)

enum class PreviewGate { DIRECT, CONFIRM, TOO_LARGE }

val ViewerFormat.isTextual: Boolean
    get() = this == ViewerFormat.CODE_OR_TEXT || this == ViewerFormat.MARKDOWN || this == ViewerFormat.HTML

fun previewLimitsFor(format: ViewerFormat): PreviewLimits = when (format) {
    ViewerFormat.BITMAP_IMAGE, ViewerFormat.SVG ->
        PreviewLimits(RemoteFileLimits.IMAGE_SOFT_BYTES, RemoteFileLimits.IMAGE_HARD_BYTES)
    ViewerFormat.PDF -> PreviewLimits(RemoteFileLimits.PDF_SOFT_BYTES, RemoteFileLimits.PDF_HARD_BYTES)
    ViewerFormat.CODE_OR_TEXT, ViewerFormat.MARKDOWN, ViewerFormat.HTML ->
        PreviewLimits(RemoteFileLimits.TEXT_SOFT_BYTES, RemoteFileLimits.TEXT_HARD_BYTES)
}

fun previewGate(format: ViewerFormat, sizeBytes: Long, confirmed: Boolean): PreviewGate {
    val limits = previewLimitsFor(format)
    return when {
        sizeBytes > limits.hardBytes -> PreviewGate.TOO_LARGE
        sizeBytes > limits.softBytes && !confirmed -> PreviewGate.CONFIRM
        else -> PreviewGate.DIRECT
    }
}

/** WHATWG encoding label used by the in-WebView `TextDecoder` and the HTTP response charset. */
val TextCharset.webLabel: String
    get() = when (this) {
        TextCharset.UTF_8, TextCharset.LOSSY_UTF8 -> "utf-8"
        TextCharset.UTF_16LE -> "utf-16le"
        TextCharset.UTF_16BE -> "utf-16be"
        TextCharset.GB18030 -> "gb18030"
    }

fun classifyViewerFormat(fileName: String): ViewerFormat {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico" -> ViewerFormat.BITMAP_IMAGE
        "svg" -> ViewerFormat.SVG
        "pdf" -> ViewerFormat.PDF
        "md", "markdown" -> ViewerFormat.MARKDOWN
        "html", "htm" -> ViewerFormat.HTML
        else -> ViewerFormat.CODE_OR_TEXT
    }
}

object TextCodec {
    private val GB18030_CHARSET: Charset? = runCatching { Charset.forName("GB18030") }.getOrNull()

    fun hasUtf8Bom(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()

    private fun hasUtf32LeBom(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() &&
            bytes[2] == 0x00.toByte() &&
            bytes[3] == 0x00.toByte()

    private fun hasUtf32BeBom(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x00.toByte() &&
            bytes[2] == 0xFE.toByte() &&
            bytes[3] == 0xFF.toByte()

    fun hasUtf16LeBom(bytes: ByteArray): Boolean =
        bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() &&
            !hasUtf32LeBom(bytes)

    fun hasUtf16BeBom(bytes: ByteArray): Boolean =
        bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte()

    /**
     * Checks an initial probe (up to 8 KiB) for binary content.
     * - UTF-16 LE/BE BOMs legitimately contain NUL bytes on ASCII code units and are treated as text.
     * - UTF-8 BOM or un-BOMed files containing NUL (`0x00`) bytes are classified as binary.
     */
    fun isBinaryProbe(probe: ByteArray): Boolean {
        if (probe.isEmpty()) return false
        if (hasUtf32LeBom(probe) || hasUtf32BeBom(probe)) return true
        if (hasUtf16LeBom(probe) || hasUtf16BeBom(probe)) return false
        val offset = if (hasUtf8Bom(probe)) 3 else 0
        for (i in offset until probe.size) {
            if (probe[i] == 0.toByte()) return true
        }
        return false
    }

    fun detectDominantLineEnding(rawText: String): LineEnding {
        var crlf = 0
        var lfOnly = 0
        var i = 0
        while (i < rawText.length) {
            val c = rawText[i]
            if (c == '\r' && i + 1 < rawText.length && rawText[i + 1] == '\n') {
                crlf++
                i += 2
                continue
            }
            if (c == '\n') {
                lfOnly++
            }
            i++
        }
        return if (crlf > 0 && crlf >= lfOnly) LineEnding.CRLF else LineEnding.LF
    }

    private fun normalizeToLf(rawText: String): String =
        if ('\r' in rawText) rawText.replace("\r\n", "\n").replace('\r', '\n') else rawText

    private fun strictDecode(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? =
        try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, length))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    private fun lossyUtf8Decode(bytes: ByteArray, offset: Int, length: Int): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()

    fun decodeText(bytes: ByteArray): DecodedText {
        if (bytes.isEmpty()) {
            return DecodedText("", TextCharset.UTF_8, hasBom = false, lineEnding = LineEnding.LF)
        }
        if (hasUtf8Bom(bytes)) {
            val bodyLen = bytes.size - 3
            val strict = strictDecode(bytes, 3, bodyLen, Charsets.UTF_8)
            if (strict != null) {
                val le = detectDominantLineEnding(strict)
                return DecodedText(normalizeToLf(strict), TextCharset.UTF_8, hasBom = true, lineEnding = le)
            }
            val replaced = lossyUtf8Decode(bytes, 3, bodyLen)
            return DecodedText(normalizeToLf(replaced), TextCharset.LOSSY_UTF8, hasBom = true, lineEnding = detectDominantLineEnding(replaced))
        }
        if (hasUtf16LeBom(bytes)) {
            val bodyLen = bytes.size - 2
            val strict = strictDecode(bytes, 2, bodyLen, Charsets.UTF_16LE)
            if (strict != null) {
                val le = detectDominantLineEnding(strict)
                return DecodedText(normalizeToLf(strict), TextCharset.UTF_16LE, hasBom = true, lineEnding = le)
            }
        }
        if (hasUtf16BeBom(bytes)) {
            val bodyLen = bytes.size - 2
            val strict = strictDecode(bytes, 2, bodyLen, Charsets.UTF_16BE)
            if (strict != null) {
                val le = detectDominantLineEnding(strict)
                return DecodedText(normalizeToLf(strict), TextCharset.UTF_16BE, hasBom = true, lineEnding = le)
            }
        }

        val strictUtf8 = strictDecode(bytes, 0, bytes.size, Charsets.UTF_8)
        if (strictUtf8 != null) {
            val le = detectDominantLineEnding(strictUtf8)
            return DecodedText(normalizeToLf(strictUtf8), TextCharset.UTF_8, hasBom = false, lineEnding = le)
        }

        val gbCharset = GB18030_CHARSET
        if (gbCharset != null) {
            val strictGb = strictDecode(bytes, 0, bytes.size, gbCharset)
            if (strictGb != null) {
                val le = detectDominantLineEnding(strictGb)
                return DecodedText(normalizeToLf(strictGb), TextCharset.GB18030, hasBom = false, lineEnding = le)
            }
        }

        val replaced = lossyUtf8Decode(bytes, 0, bytes.size)
        return DecodedText(normalizeToLf(replaced), TextCharset.LOSSY_UTF8, hasBom = false, lineEnding = detectDominantLineEnding(replaced))
    }

    /**
     * Detects a file's text encoding with bounded memory: BOM first, then streaming strict UTF-8,
     * then streaming strict GB18030, else lossy UTF-8 (read-only). Never loads the whole file.
     */
    fun detectFileEncoding(file: File, cancelled: () -> Boolean = { false }): TextCharset {
        val head = ByteArray(4)
        val headLen = FileInputStream(file).use { input ->
            var n = 0
            while (n < head.size) {
                val r = input.read(head, n, head.size - n)
                if (r <= 0) break
                n += r
            }
            n
        }
        val prefix = head.copyOf(headLen)
        if (hasUtf8Bom(prefix)) {
            return if (streamValidates(file, Charsets.UTF_8, 3, cancelled)) TextCharset.UTF_8 else TextCharset.LOSSY_UTF8
        }
        if (hasUtf16LeBom(prefix) && streamValidates(file, Charsets.UTF_16LE, 2, cancelled)) return TextCharset.UTF_16LE
        if (hasUtf16BeBom(prefix) && streamValidates(file, Charsets.UTF_16BE, 2, cancelled)) return TextCharset.UTF_16BE
        if (streamValidates(file, Charsets.UTF_8, 0, cancelled)) return TextCharset.UTF_8
        val gb = GB18030_CHARSET
        if (gb != null && streamValidates(file, gb, 0, cancelled)) return TextCharset.GB18030
        return TextCharset.LOSSY_UTF8
    }

    /** Dominant line ending of the first [sampleBytes] only; used for display metadata. */
    fun sampleLineEnding(file: File, charset: TextCharset, sampleBytes: Int = 64 * 1024): LineEnding {
        val buf = ByteArray(sampleBytes)
        val n = FileInputStream(file).use { input ->
            var read = 0
            while (read < buf.size) {
                val r = input.read(buf, read, buf.size - read)
                if (r <= 0) break
                read += r
            }
            read
        }
        val javaCharset = when (charset) {
            TextCharset.UTF_16LE -> Charsets.UTF_16LE
            TextCharset.UTF_16BE -> Charsets.UTF_16BE
            TextCharset.GB18030 -> GB18030_CHARSET ?: Charsets.UTF_8
            else -> Charsets.UTF_8
        }
        return detectDominantLineEnding(String(buf, 0, n, javaCharset))
    }

    private fun streamValidates(file: File, charset: Charset, skip: Long, cancelled: () -> Boolean): Boolean {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val input = ByteBuffer.allocate(64 * 1024)
        val output = java.nio.CharBuffer.allocate(64 * 1024)
        FileInputStream(file).channel.use { channel ->
            channel.position(skip)
            while (true) {
                if (cancelled()) throw IOException("Cancelled")
                val read = channel.read(input)
                val eof = read < 0
                input.flip()
                while (true) {
                    val result = decoder.decode(input, output, eof)
                    if (result.isError) return false
                    output.clear()
                    if (result.isUnderflow) break
                }
                input.compact()
                if (eof) break
            }
            output.clear()
            if (decoder.flush(output).isError) return false
        }
        return true
    }

    fun encodeText(
        text: String,
        charset: TextCharset,
        hasBom: Boolean,
        lineEnding: LineEnding,
    ): ByteArray {
        require(charset != TextCharset.LOSSY_UTF8) { "Refusing to encode lossy text document" }
        val lfNormalized = text.replace("\r\n", "\n")
        val lineFormatted = if (lineEnding == LineEnding.CRLF) {
            lfNormalized.replace("\n", "\r\n")
        } else {
            lfNormalized
        }
        return when (charset) {
            TextCharset.UTF_8 -> {
                val body = lineFormatted.toByteArray(Charsets.UTF_8)
                if (hasBom) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + body else body
            }
            TextCharset.UTF_16LE -> {
                val body = lineFormatted.toByteArray(Charsets.UTF_16LE)
                if (hasBom) byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + body else body
            }
            TextCharset.UTF_16BE -> {
                val body = lineFormatted.toByteArray(Charsets.UTF_16BE)
                if (hasBom) byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + body else body
            }
            TextCharset.GB18030 -> {
                val targetCharset = GB18030_CHARSET ?: throw IOException("GB18030 charset unavailable")
                lineFormatted.toByteArray(targetCharset)
            }
            TextCharset.LOSSY_UTF8 -> error("Unreachable")
        }
    }

    /**
     * Slices a tail buffer read from [startedAfterZeroOffset]:
     * 1. Skips partial leading UTF-8 continuation bytes (`10xxxxxx`, up to 3 bytes).
     * 2. Skips any partial first line up to and including the first `\n` when another line follows.
     * 3. Trims any incomplete trailing multi-byte UTF-8 sequence at EOF.
     */
    fun sliceTailText(rawBytes: ByteArray, startedAfterZeroOffset: Boolean): String {
        if (rawBytes.isEmpty()) return ""
        var start = 0
        if (startedAfterZeroOffset) {
            while (start < rawBytes.size && start < 3 && (rawBytes[start].toInt() and 0xC0) == 0x80) {
                start++
            }
            var nl = -1
            for (i in start until rawBytes.size - 1) {
                if (rawBytes[i] == '\n'.code.toByte()) {
                    nl = i
                    break
                }
            }
            if (nl >= 0) {
                start = nl + 1
            }
        }
        val end = trimIncompleteTrailingUtf8(rawBytes, start)
        if (start >= end) return ""
        return decodeText(rawBytes.copyOfRange(start, end)).text
    }

    internal fun trimIncompleteTrailingUtf8(bytes: ByteArray, start: Int): Int {
        if (bytes.size <= start) return start
        var contCount = 0
        var idx = bytes.size - 1
        while (idx >= start && contCount < 3 && (bytes[idx].toInt() and 0xC0) == 0x80) {
            contCount++
            idx--
        }
        if (idx < start) return bytes.size
        val lead = bytes[idx].toInt() and 0xFF
        val expectedLen = when (lead) {
            in 0xC2..0xDF -> 2
            in 0xE0..0xEF -> 3
            in 0xF0..0xF4 -> 4
            else -> 1
        }
        return if (expectedLen > 1 && contCount + 1 < expectedLen) idx else bytes.size
    }
}

private val TEMP_RANDOM = SecureRandom()

internal fun randomTempHex8(): String {
    val bytes = ByteArray(4)
    TEMP_RANDOM.nextBytes(bytes)
    return buildString(8) {
        for (b in bytes) {
            append(((b.toInt() ushr 4) and 0xF).toString(16))
            append((b.toInt() and 0xF).toString(16))
        }
    }
}

/**
 * Coordinates conflict detection and safe remote file replacement:
 * - Re-stats target before writing; aborts with [SaveOutcome.Conflict] if missing or `(size, mtime)` changed
 *   unless [forceOverwrite] is true.
 * - Symlink targets are written directly in-place (`WRITE | CREAT | TRUNC`) so the symlink itself is preserved.
 * - Regular files are written to a sibling hidden `.moke-tmp-<8hex>` file (`WRITE | CREAT | EXCL`), `chmod`ded
 *   to `snapshot.permissionsMask`, and atomically renamed with `RenameFlags.OVERWRITE` (`posix-rename@openssh.com`);
 *   if temp creation, `chmod`, or `OVERWRITE` rename fails, cleans up the temp file best-effort and falls back
 *   to in-place truncation write.
 */
internal fun saveRemoteFile(
    ops: SftpSaveOps,
    snapshot: RemoteFileSnapshot,
    bytes: ByteArray,
    forceOverwrite: Boolean,
    tempSuffix: () -> String = ::randomTempHex8,
): SaveOutcome {
    val currentStat = ops.statExistence(snapshot.path)
    if (currentStat?.isDir == true) {
        throw IOException("Target path is a directory")
    }
    if (!forceOverwrite) {
        val changed = currentStat == null ||
            currentStat.size != snapshot.size ||
            currentStat.mtime != snapshot.mtime
        if (changed) {
            return SaveOutcome.Conflict(currentStat)
        }
    }

    val liveIsSymlink = if (currentStat != null) {
        ops.isSymlinkNow(snapshot.path) || snapshot.isSymlink
    } else {
        snapshot.isSymlink
    }

    if (liveIsSymlink) {
        ops.writeInPlaceTruncate(snapshot.path, bytes)
    } else {
        val parentDir = RemotePath.parent(snapshot.path)
        val tmpPath = RemotePath.join(parentDir, ".moke-tmp-${tempSuffix()}")
        var tempWriteCompleted = false
        try {
            ops.writeExclusiveNew(tmpPath, bytes)
            tempWriteCompleted = true
            if (snapshot.permissionsMask != 0) {
                runCatching { ops.chmod(tmpPath, snapshot.permissionsMask) }
            }
            ops.renameOverwrite(tmpPath, snapshot.path)
        } catch (_: TempOpenFailedException) {
            ops.writeInPlaceTruncate(snapshot.path, bytes)
        } catch (e: Exception) {
            runCatching { ops.rm(tmpPath) }
            if (!tempWriteCompleted) {
                throw e
            }
            ops.writeInPlaceTruncate(snapshot.path, bytes)
        }
    }

    val updated = ops.statSnapshot(snapshot.path)
    return SaveOutcome.Saved(updated)
}
