package com.briqt.moke.diag

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

/**
 * 零依赖 Android 12+ Native Tombstone（`tombstone.proto`）流式 wire-format 解析器。
 *
 * 直接在输入流上跳过大体积 `registers` / `memory_dump` / `memory_mappings` / `log_buffers` 字段，
 * 只提取崩溃信号、中止消息、崩溃原因与崩溃线程（`crashingTid`）前 32 帧回溯（库名/函数名/相对偏移）：
 * 既能处理数 MB 的真实多进程 tombstone，也避免把原始栈内存字节带入诊断报告。
 */
object TombstoneParser {

    private const val MAX_STREAM_BYTES = 16 * 1024 * 1024
    private const val MAX_TEXT_FALLBACK_BYTES = 64 * 1024
    private const val MAX_SMALL_FIELD_BYTES = 64 * 1024
    private const val MAX_FRAMES = 32
    private const val MAX_OTHER_THREADS = 256

    data class ParsedTombstone(
        val signalName: String,
        val signalCodeName: String,
        val abortMessage: String,
        val cause: String,
        val threadName: String,
        val frames: List<String>,
    ) {
        fun toSummary(): String = buildString {
            append(signalName.ifBlank { "NATIVE_CRASH" })
            if (signalCodeName.isNotBlank()) append(" (").append(signalCodeName).append(')')
            val detail = abortMessage.ifBlank { cause }
            if (detail.isNotBlank()) append(": ").append(detail)
        }

        fun toStackTrace(): String = buildString {
            append("Signal: ").append(signalName.ifBlank { "UNKNOWN" })
            if (signalCodeName.isNotBlank()) append(" (").append(signalCodeName).append(')')
            appendLine()
            if (abortMessage.isNotBlank()) append("Abort: ").appendLine(abortMessage)
            if (cause.isNotBlank()) append("Cause: ").appendLine(cause)
            if (threadName.isNotBlank()) append("Thread: ").appendLine(threadName)
            frames.forEachIndexed { idx, frame ->
                append(String.format(Locale.US, "#%02d ", idx)).appendLine(frame)
            }
        }.trimEnd()
    }

    fun parse(stream: InputStream): ParsedTombstone? {
        val tee = PrefixCapturingInputStream(
            if (stream is BufferedInputStream) stream else BufferedInputStream(stream, 8192),
            maxStreamBytes = MAX_STREAM_BYTES,
            maxCaptureBytes = MAX_TEXT_FALLBACK_BYTES,
        )
        // 优先按 AOSP 二进制 tombstone.proto 流式解析（真实 proto 头部含大量 ASCII 字符串，绝不能按可打印比例误判为纯文本）
        val protoResult = runCatching { parseProtoStream(tee) }.getOrNull()
        if (protoResult != null) return protoResult

        // 仅当 proto 解析无结果时，补读满兜底缓冲，再校验是否含明确纯文本 tombstone 特征
        tee.fillCaptureBuffer()
        val prefix = tee.capturedPrefix()
        if (looksLikePlainTextTombstone(prefix)) {
            return parsePlainText(String(prefix, Charsets.UTF_8))
        }
        return null
    }

    fun parseBytes(bytes: ByteArray): ParsedTombstone? {
        if (bytes.isEmpty()) return null
        return parse(ByteArrayInputStream(bytes))
    }

    private fun parseProtoStream(input: InputStream): ParsedTombstone? {
        var crashingTid = -1
        var signalName = ""
        var signalCodeName = ""
        var abortMessage = ""
        var firstCause = ""
        var crashingThread: RawThread? = null
        val threads = linkedMapOf<Int, RawThread>()

        val reader = StreamReader(input, remaining = MAX_STREAM_BYTES)
        while (!reader.isAtLimit()) {
            val tag = reader.readVarintOrEof() ?: break
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (tag <= 0L || fieldNum <= 0 || !isValidProto3WireType(wireType)) return null
            when {
                fieldNum == 6 && wireType == 0 -> {
                    val v = reader.readVarint() ?: return if (reader.isAtLimit()) buildResult(
                        crashingTid, signalName, signalCodeName, abortMessage, firstCause, crashingThread, threads,
                    ) else null
                    crashingTid = v.toInt()
                    if (crashingThread == null) {
                        crashingThread = threads[crashingTid]
                    }
                }
                fieldNum == 10 && wireType == 2 -> {
                    val bytes = reader.readSmallLengthDelimited(MAX_SMALL_FIELD_BYTES) ?: return if (reader.isAtLimit()) buildResult(
                        crashingTid, signalName, signalCodeName, abortMessage, firstCause, crashingThread, threads,
                    ) else null
                    val sig = parseSignal(bytes)
                    if (sig.first.isNotBlank()) signalName = sig.first
                    if (sig.second.isNotBlank()) signalCodeName = sig.second
                }
                fieldNum == 14 && wireType == 2 -> {
                    abortMessage = reader.readSmallString(MAX_SMALL_FIELD_BYTES) ?: return if (reader.isAtLimit()) buildResult(
                        crashingTid, signalName, signalCodeName, abortMessage, firstCause, crashingThread, threads,
                    ) else null
                }
                fieldNum == 15 && wireType == 2 -> {
                    val bytes = reader.readSmallLengthDelimited(MAX_SMALL_FIELD_BYTES) ?: return if (reader.isAtLimit()) buildResult(
                        crashingTid, signalName, signalCodeName, abortMessage, firstCause, crashingThread, threads,
                    ) else null
                    if (firstCause.isBlank()) firstCause = parseCause(bytes)
                }
                fieldNum == 16 && wireType == 2 -> {
                    val len = reader.readLength() ?: return if (reader.isAtLimit()) buildResult(
                        crashingTid, signalName, signalCodeName, abortMessage, firstCause, crashingThread, threads,
                    ) else null
                    val sub = reader.subReader(len)
                    val entry = parseThreadMapEntry(sub)
                    if (!sub.drainRemaining() && !reader.isAtLimit()) return null
                    if (entry != null) {
                        if (crashingTid >= 0 && entry.first == crashingTid) {
                            crashingThread = entry.second
                        }
                        if (threads.size < MAX_OTHER_THREADS || entry.first == crashingTid) {
                            threads[entry.first] = entry.second
                        }
                    }
                }
                else -> if (!reader.skipField(wireType)) {
                    if (reader.isAtLimit()) break else return null
                }
            }
        }

        return buildResult(crashingTid, signalName, signalCodeName, abortMessage, firstCause, crashingThread, threads)
    }

    private fun buildResult(
        crashingTid: Int,
        signalName: String,
        signalCodeName: String,
        abortMessage: String,
        firstCause: String,
        crashingThread: RawThread?,
        threads: Map<Int, RawThread>,
    ): ParsedTombstone? {
        val targetThread = if (crashingTid >= 0) {
            crashingThread ?: threads[crashingTid]
        } else {
            threads.values.firstOrNull { it.frames.isNotEmpty() }
        }
        val hasFrames = targetThread != null && targetThread.frames.isNotEmpty()
        // 真实 AOSP Tombstone 必含崩溃信号或回溯帧，单靠偶发匹配的孤立字段绝不视为合法 protobuf
        if (signalName.isBlank() && !hasFrames) {
            return null
        }
        return ParsedTombstone(
            signalName = signalName,
            signalCodeName = signalCodeName,
            abortMessage = abortMessage,
            cause = firstCause,
            threadName = targetThread?.name.orEmpty(),
            frames = targetThread?.frames.orEmpty(),
        )
    }

    private fun parseSignal(bytes: ByteArray): Pair<String, String> {
        var name = ""
        var codeName = ""
        val r = ByteSliceReader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 2 && wire == 2 -> name = r.readString() ?: break
                field == 4 && wire == 2 -> codeName = r.readString() ?: break
                else -> if (!r.skipField(wire)) break
            }
        }
        return name to codeName
    }

    private fun parseCause(bytes: ByteArray): String {
        val r = ByteSliceReader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 2 -> return r.readString().orEmpty()
                else -> if (!r.skipField(wire)) break
            }
        }
        return ""
    }

    private fun isValidProto3WireType(wireType: Int): Boolean =
        wireType == 0 || wireType == 1 || wireType == 2 || wireType == 5

    private data class RawThread(val id: Int, val name: String, val frames: List<String>)

    private fun parseThreadMapEntry(reader: StreamReader): Pair<Int, RawThread>? {
        var key = -1
        var thread: RawThread? = null
        while (!reader.isAtLimit()) {
            val tag = reader.readVarintOrEof() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (tag <= 0L || field <= 0 || !isValidProto3WireType(wire)) return null
            when {
                field == 1 && wire == 0 -> key = (reader.readVarint() ?: break).toInt()
                field == 2 && wire == 2 -> {
                    val len = reader.readLength() ?: break
                    val sub = reader.subReader(len)
                    thread = parseThread(sub)
                    sub.drainRemaining()
                }
                else -> if (!reader.skipField(wire)) break
            }
        }
        val t = thread ?: return null
        val effectiveId = if (key >= 0) key else t.id
        return effectiveId to t
    }

    private fun parseThread(reader: StreamReader): RawThread? {
        var id = -1
        var name = ""
        val frames = mutableListOf<String>()
        while (!reader.isAtLimit()) {
            val tag = reader.readVarintOrEof() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (tag <= 0L || field <= 0 || !isValidProto3WireType(wire)) return null
            when {
                field == 1 && wire == 0 -> id = (reader.readVarint() ?: break).toInt()
                field == 2 && wire == 2 -> name = reader.readSmallString(256) ?: break
                field == 4 && wire == 2 -> {
                    if (frames.size < MAX_FRAMES) {
                        val bytes = reader.readSmallLengthDelimited(8192) ?: break
                        parseBacktraceFrame(bytes)?.let { frames.add(it) }
                    } else {
                        if (!reader.skipField(wire)) break
                    }
                }
                // 直接流式跳过 registers (3)、memory_dump (5) 等大字段，零内存驻留
                else -> if (!reader.skipField(wire)) break
            }
        }
        return RawThread(id, name, frames)
    }

    private fun parseBacktraceFrame(bytes: ByteArray): String? {
        var relPc = 0L
        var fnName = ""
        var fnOffset = 0L
        var fileName = ""
        val r = ByteSliceReader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> relPc = r.readVarint() ?: break
                field == 4 && wire == 2 -> fnName = r.readString() ?: break
                field == 5 && wire == 0 -> fnOffset = r.readVarint() ?: break
                field == 6 && wire == 2 -> fileName = r.readString() ?: break
                else -> if (!r.skipField(wire)) break
            }
        }
        if (relPc == 0L && fnName.isBlank() && fileName.isBlank()) return null
        val lib = fileName.substringAfterLast('/').ifBlank { "<unknown>" }
        return buildString {
            append(String.format(Locale.US, "pc %016x ", relPc))
            append(lib)
            if (fnName.isNotBlank()) {
                append(" (").append(fnName)
                if (fnOffset > 0L) append('+').append(fnOffset)
                append(')')
            }
        }
    }

    private fun looksLikePlainTextTombstone(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        for (b in bytes) {
            if (b == 0.toByte()) return false
        }
        val text = String(bytes, Charsets.UTF_8)
        return "*** *** *** *** ***" in text ||
            text.startsWith("signal ") ||
            "\nsignal " in text ||
            "\nbacktrace:\n" in text
    }

    private fun parsePlainText(text: String): ParsedTombstone? {
        var signalName = ""
        var abortMsg = ""
        val frames = mutableListOf<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (signalName.isBlank() && line.startsWith("signal ")) {
                signalName = line.take(80)
            } else if (abortMsg.isBlank() && line.startsWith("Abort message:")) {
                abortMsg = line.removePrefix("Abort message:").trim().take(200)
            } else if (line.startsWith("#") && " pc " in line && frames.size < MAX_FRAMES) {
                frames.add(line.substringAfter(' ').trim())
            }
        }
        if (signalName.isBlank() && abortMsg.isBlank() && frames.isEmpty()) return null
        return ParsedTombstone(
            signalName = signalName,
            signalCodeName = "",
            abortMessage = abortMsg,
            cause = "",
            threadName = "",
            frames = frames,
        )
    }

    private class PrefixCapturingInputStream(
        private val delegate: InputStream,
        private val maxStreamBytes: Int,
        private val maxCaptureBytes: Int,
    ) : InputStream() {
        private var totalRead = 0
        private val capture = ByteArrayOutputStream(minOf(4096, maxCaptureBytes))

        fun fillCaptureBuffer() {
            val buf = ByteArray(4096)
            while (capture.size() < maxCaptureBytes && totalRead < maxStreamBytes) {
                val want = minOf(buf.size, maxCaptureBytes - capture.size())
                if (read(buf, 0, want) <= 0) break
            }
        }

        fun capturedPrefix(): ByteArray = capture.toByteArray()

        override fun read(): Int {
            if (totalRead >= maxStreamBytes) return -1
            val b = delegate.read()
            if (b < 0) return -1
            totalRead++
            if (capture.size() < maxCaptureBytes) capture.write(b)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val allowed = minOf(len, maxStreamBytes - totalRead)
            if (allowed <= 0) return -1
            val n = delegate.read(b, off, allowed)
            if (n <= 0) return n
            totalRead += n
            val capLeft = maxCaptureBytes - capture.size()
            if (capLeft > 0) {
                capture.write(b, off, minOf(n, capLeft))
            }
            return n
        }
    }

    private class StreamReader(
        private val input: InputStream,
        private var remaining: Int,
        private val parent: StreamReader? = null,
        private val skipBuf: ByteArray = ByteArray(4096),
    ) {

        fun isAtLimit(): Boolean = remaining <= 0

        private fun consumeByte(): Int {
            if (remaining <= 0) return -1
            val b = if (parent != null) parent.consumeByte() else input.read()
            if (b >= 0) remaining--
            return b
        }

        private fun consumeBytes(dst: ByteArray, off: Int, len: Int): Int {
            val want = minOf(len, remaining)
            if (want <= 0) return -1
            val n = if (parent != null) parent.consumeBytes(dst, off, want) else input.read(dst, off, want)
            if (n > 0) remaining -= n
            return n
        }

        fun readVarintOrEof(): Long? {
            if (remaining <= 0) return null
            val first = consumeByte()
            if (first < 0) return null
            if ((first and 0x80) == 0) return first.toLong()
            var result = (first and 0x7F).toLong()
            var shift = 7
            while (shift < 64) {
                val b = consumeByte()
                if (b < 0) return null
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return null
        }

        fun readVarint(): Long? = readVarintOrEof()

        fun readLength(): Int? {
            val lenLong = readVarint() ?: return null
            if (lenLong < 0 || lenLong > remaining.toLong()) return null
            return lenLong.toInt()
        }

        fun subReader(len: Int): StreamReader = StreamReader(input, remaining = len, parent = this, skipBuf = skipBuf)

        fun readSmallLengthDelimited(maxBytes: Int): ByteArray? {
            val len = readLength() ?: return null
            if (len > maxBytes) {
                return if (skipExact(len)) ByteArray(0) else null
            }
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = consumeBytes(buf, off, len - off)
                if (n <= 0) return null
                off += n
            }
            return buf
        }

        fun readSmallString(maxBytes: Int): String? {
            val bytes = readSmallLengthDelimited(maxBytes) ?: return null
            return String(bytes, Charsets.UTF_8)
        }

        fun skipField(wireType: Int): Boolean = when (wireType) {
            0 -> readVarint() != null
            1 -> skipExact(8)
            2 -> {
                val len = readLength() ?: return false
                skipExact(len)
            }
            5 -> skipExact(4)
            else -> false
        }

        fun drainRemaining(): Boolean = if (remaining > 0) skipExact(remaining) else true

        private fun skipExact(count: Int): Boolean {
            var left = count
            while (left > 0) {
                val n = consumeBytes(skipBuf, 0, minOf(skipBuf.size, left))
                if (n <= 0) return false
                left -= n
            }
            return true
        }
    }

    private class ByteSliceReader(private val data: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < data.size

        fun readVarint(): Long? {
            var result = 0L
            var shift = 0
            while (shift < 64 && pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return null
        }

        fun readString(): String? {
            val lenLong = readVarint() ?: return null
            if (lenLong < 0 || lenLong > (data.size - pos).toLong()) return null
            val len = lenLong.toInt()
            val s = String(data, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        fun skipField(wireType: Int): Boolean = when (wireType) {
            0 -> readVarint() != null
            1 -> if (data.size - pos < 8) false else { pos += 8; true }
            2 -> {
                val lenLong = readVarint() ?: return false
                if (lenLong < 0 || lenLong > (data.size - pos).toLong()) false
                else { pos += lenLong.toInt(); true }
            }
            5 -> if (data.size - pos < 4) false else { pos += 4; true }
            else -> false
        }
    }
}
