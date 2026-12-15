package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.PreviewRead
import com.briqt.moke.core.uniffi.planPreview
import java.io.IOException
import java.nio.charset.Charset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteFileViewerTest {

    @Test
    fun `format classification maps extensions accurately`() {
        fun classifyViewerFormat(name: String) = planPreview(name, 0, false, null).format
        assertEquals(ViewerFormat.BITMAP_IMAGE, classifyViewerFormat("diagram.PNG"))
        assertEquals(ViewerFormat.BITMAP_IMAGE, classifyViewerFormat("photo.jpeg"))
        assertEquals(ViewerFormat.BITMAP_IMAGE, classifyViewerFormat("icon.webp"))
        assertEquals(ViewerFormat.SVG, classifyViewerFormat("architecture.svg"))
        assertEquals(ViewerFormat.PDF, classifyViewerFormat("manual.PDF"))
        assertEquals(ViewerFormat.MARKDOWN, classifyViewerFormat("README.md"))
        assertEquals(ViewerFormat.MARKDOWN, classifyViewerFormat("notes.markdown"))
        assertEquals(ViewerFormat.HTML, classifyViewerFormat("report.html"))
        assertEquals(ViewerFormat.HTML, classifyViewerFormat("index.htm"))
        assertEquals(ViewerFormat.CODE_OR_TEXT, classifyViewerFormat("nginx.conf"))
        assertEquals(ViewerFormat.CODE_OR_TEXT, classifyViewerFormat("Dockerfile"))
    }

    @Test
    fun `binary probe distinguishes NUL binaries from UTF-8 and UTF-16 BOM text`() {
        fun isBinaryProbe(bytes: ByteArray) = planPreview("", bytes.size.toLong(), false, bytes).read == PreviewRead.BINARY
        assertFalse(isBinaryProbe(ByteArray(0)))
        assertFalse(isBinaryProbe("server {\n  listen 80;\n}\n".toByteArray(Charsets.UTF_8)))

        val utf8BomText = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "中文配置\n".toByteArray(Charsets.UTF_8)
        assertFalse(isBinaryProbe(utf8BomText))

        val utf8BomWithNul = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0x41, 0x00, 0x42)
        assertTrue(isBinaryProbe(utf8BomWithNul))

        val elfHeader = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0x02, 0x01, 0x01, 0x00)
        assertTrue(isBinaryProbe(elfHeader))

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hello\r\n".toByteArray(Charsets.UTF_16LE)
        assertFalse(isBinaryProbe(utf16Le))

        val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "hello\r\n".toByteArray(Charsets.UTF_16BE)
        assertFalse(isBinaryProbe(utf16Be))

        val utf32Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00, 0x41, 0x00, 0x00, 0x00)
        assertTrue(isBinaryProbe(utf32Le))
    }

    @Test
    fun `text codec round-trips UTF-8 BOM CRLF UTF-16 and GB18030 losslessly`() {
        // 1. UTF-8 without BOM + LF
        val unixBytes = "line1\nline2\n中文\n".toByteArray(Charsets.UTF_8)
        val decodedUnix = TextCodec.decodeText(unixBytes)
        assertEquals(TextCharset.UTF_8, decodedUnix.charset)
        assertFalse(decodedUnix.hasBom)
        assertEquals(LineEnding.LF, decodedUnix.lineEnding)
        assertTrue(decodedUnix.canEdit)
        assertArrayEquals(unixBytes, TextCodec.encodeText(decodedUnix.text, decodedUnix.charset, decodedUnix.hasBom, decodedUnix.lineEnding))

        // 2. UTF-8 with BOM + CRLF
        val winRaw = "key=value\r\npath=C:\\app\r\n"
        val winBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + winRaw.toByteArray(Charsets.UTF_8)
        val decodedWin = TextCodec.decodeText(winBytes)
        assertEquals("key=value\npath=C:\\app\n", decodedWin.text)
        assertEquals(TextCharset.UTF_8, decodedWin.charset)
        assertTrue(decodedWin.hasBom)
        assertEquals(LineEnding.CRLF, decodedWin.lineEnding)
        assertTrue(decodedWin.canEdit)
        assertArrayEquals(winBytes, TextCodec.encodeText(decodedWin.text, decodedWin.charset, decodedWin.hasBom, decodedWin.lineEnding))

        // 3. UTF-16LE with BOM + CRLF
        val u16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "alpha\r\nbeta\r\n".toByteArray(Charsets.UTF_16LE)
        val decodedU16 = TextCodec.decodeText(u16Bytes)
        assertEquals(TextCharset.UTF_16LE, decodedU16.charset)
        assertTrue(decodedU16.hasBom)
        assertEquals(LineEnding.CRLF, decodedU16.lineEnding)
        assertArrayEquals(u16Bytes, TextCodec.encodeText(decodedU16.text, decodedU16.charset, decodedU16.hasBom, decodedU16.lineEnding))

        // 4. GB18030 legacy Chinese configuration file
        val gbCharset = Charset.forName("GB18030")
        val gbBytes = "# 交换机配置\r\nsysname Switch-Core\r\n".toByteArray(gbCharset)
        val decodedGb = TextCodec.decodeText(gbBytes)
        assertEquals(TextCharset.GB18030, decodedGb.charset)
        assertFalse(decodedGb.hasBom)
        assertEquals(LineEnding.CRLF, decodedGb.lineEnding)
        assertEquals("# 交换机配置\nsysname Switch-Core\n", decodedGb.text)
        assertArrayEquals(gbBytes, TextCodec.encodeText(decodedGb.text, decodedGb.charset, decodedGb.hasBom, decodedGb.lineEnding))

        // 5. Invalid byte sequence unmappable in both UTF-8 and GB18030 -> read-only LOSSY_UTF8
        val invalidBytes = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 'a'.code.toByte())
        val lossy = TextCodec.decodeText(invalidBytes)
        assertEquals(TextCharset.LOSSY_UTF8, lossy.charset)
        assertFalse(lossy.canEdit)
        assertThrows(IllegalArgumentException::class.java) {
            TextCodec.encodeText(lossy.text, lossy.charset, lossy.hasBom, lossy.lineEnding)
        }
    }

    @Test
    fun `tail slicing skips partial UTF-8 lead and partial first line safely`() {
        val full = "第一行日志内容\n第二行正常内容\n第三行末尾\n".toByteArray(Charsets.UTF_8)
        // Slice right in the middle of the first 3-byte UTF-8 character '第' (E7 AC AC -> start at index 1)
        val midCharSlice = full.copyOfRange(1, full.size)
        val sliced = TextCodec.sliceTailText(midCharSlice, startedAfterZeroOffset = true)
        assertEquals("第二行正常内容\n第三行末尾\n", sliced)
        assertFalse('\uFFFD' in sliced)

        // Single long line with no newline starting mid 4-byte emoji 😀 (F0 9F 98 80)
        val singleLine = "😀hello-single-line".toByteArray(Charsets.UTF_8)
        val midEmoji = singleLine.copyOfRange(2, singleLine.size)
        val slicedSingle = TextCodec.sliceTailText(midEmoji, startedAfterZeroOffset = true)
        assertEquals("hello-single-line", slicedSingle)

        // Incomplete multi-byte UTF-8 character at EOF (e.g. active log write cut mid-codepoint)
        val cutAtEnd = "lineA\nlineB-中".toByteArray(Charsets.UTF_8)
        val missingLastByte = cutAtEnd.copyOf(cutAtEnd.size - 1)
        val slicedEnd = TextCodec.sliceTailText(missingLastByte, startedAfterZeroOffset = false)
        assertEquals("lineA\nlineB-", slicedEnd)
    }

    private class FakeSaveOps(
        var remoteStat: RemoteStat?,
        val openFailure: IOException? = null,
        var failTempMidWrite: Boolean = false,
        val renameFailure: IOException? = null,
        private val isSymlinkOnServer: Boolean = false,
    ) : SftpSaveOps {
        val events = mutableListOf<String>()
        var savedBytes: ByteArray = "original10".toByteArray(Charsets.UTF_8)
        var appliedMode: Int = 0

        override fun statExistence(path: String): RemoteStat? {
            events += "statExistence:$path"
            return remoteStat
        }

        override fun isSymlinkNow(path: String): Boolean = isSymlinkOnServer

        override fun statSnapshot(path: String): RemoteFileSnapshot {
            events += "statSnapshot:$path"
            val st = checkNotNull(remoteStat)
            return RemoteFileSnapshot(
                path = path,
                name = RemotePath.name(path),
                size = st.size,
                mtime = st.mtime,
                isDir = st.isDir,
                isSymlink = isSymlinkOnServer,
                permissionsMask = if (appliedMode != 0) appliedMode else 0b110_100_100,
                permissions = "-rw-r--r--",
            )
        }

        override fun writeExclusiveNew(path: String, bytes: ByteArray) {
            events += "writeExcl:$path:${bytes.size}"
            openFailure?.let { throw TempOpenFailedException(it) }
            if (failTempMidWrite) throw IOException("No space left on device")
            savedBytes = bytes.copyOf()
        }

        override fun chmod(path: String, permissionsMask: Int) {
            events += "chmod:$path:${permissionsMask.toString(8)}"
            appliedMode = permissionsMask
        }

        override fun renameOverwrite(tmpPath: String, targetPath: String) {
            events += "renameOverwrite:$tmpPath->$targetPath"
            renameFailure?.let { throw it }
            remoteStat = RemoteStat(size = savedBytes.size.toLong(), mtime = 2000L, isDir = false)
        }

        override fun writeInPlaceTruncate(path: String, bytes: ByteArray) {
            events += "writeInPlace:$path:${bytes.size}"
            savedBytes = bytes.copyOf()
            remoteStat = RemoteStat(size = savedBytes.size.toLong(), mtime = 2000L, isDir = false)
        }

        override fun rm(path: String) {
            events += "rm:$path"
        }
    }

    private fun sampleSnapshot(isSymlink: Boolean = false) = RemoteFileSnapshot(
        path = "/etc/moke/app.conf",
        name = "app.conf",
        size = 10L,
        mtime = 1000L,
        isDir = false,
        isSymlink = isSymlink,
        permissionsMask = 0b110_100_000, // 0640
        permissions = if (isSymlink) "lrw-r-----" else "-rw-r-----",
    )

    @Test
    fun `atomic save uses temp file chmod and overwrite rename for regular files`() {
        val ops = FakeSaveOps(remoteStat = RemoteStat(size = 10L, mtime = 1000L, isDir = false))
        val payload = "updated=1\n".toByteArray(Charsets.UTF_8)

        val outcome = saveRemoteFile(
            ops = ops,
            snapshot = sampleSnapshot(isSymlink = false),
            bytes = payload,
            forceOverwrite = false,
            tempSuffix = { "deadbeef" },
        )

        assertTrue(outcome is SaveOutcome.Saved)
        val updated = (outcome as SaveOutcome.Saved).snapshot
        assertEquals(payload.size.toLong(), updated.size)
        assertEquals(2000L, updated.mtime)
        assertEquals(
            listOf(
                "statExistence:/etc/moke/app.conf",
                "writeExcl:/etc/moke/.moke-tmp-deadbeef:10",
                "chmod:/etc/moke/.moke-tmp-deadbeef:640",
                "renameOverwrite:/etc/moke/.moke-tmp-deadbeef->/etc/moke/app.conf",
                "statSnapshot:/etc/moke/app.conf",
            ),
            ops.events,
        )
    }

    @Test
    fun `atomic save detects remote size mtime or deletion conflict until forceOverwrite`() {
        val payload = "new".toByteArray(Charsets.UTF_8)

        // Modified mtime
        val opsMtime = FakeSaveOps(remoteStat = RemoteStat(size = 10L, mtime = 1005L, isDir = false))
        val conflict1 = saveRemoteFile(opsMtime, sampleSnapshot(), payload, forceOverwrite = false)
        assertTrue(conflict1 is SaveOutcome.Conflict)
        assertEquals(listOf("statExistence:/etc/moke/app.conf"), opsMtime.events)

        // Deleted remotely
        val opsMissing = FakeSaveOps(remoteStat = null)
        val conflict2 = saveRemoteFile(opsMissing, sampleSnapshot(), payload, forceOverwrite = false)
        assertEquals(SaveOutcome.Conflict(null), conflict2)
        assertEquals(listOf("statExistence:/etc/moke/app.conf"), opsMissing.events)

        // Explicit forceOverwrite proceeds
        val forced = saveRemoteFile(
            ops = opsMtime,
            snapshot = sampleSnapshot(),
            bytes = payload,
            forceOverwrite = true,
            tempSuffix = { "12345678" },
        )
        assertTrue(forced is SaveOutcome.Saved)
        assertArrayEquals(payload, opsMtime.savedBytes)
    }

    @Test
    fun `symlink save writes in place and never replaces symlink via rename`() {
        val ops = FakeSaveOps(
            remoteStat = RemoteStat(size = 10L, mtime = 1000L, isDir = false),
            isSymlinkOnServer = true,
        )
        val payload = "symlink-target-data".toByteArray(Charsets.UTF_8)

        val outcome = saveRemoteFile(
            ops = ops,
            snapshot = sampleSnapshot(isSymlink = true),
            bytes = payload,
            forceOverwrite = false,
            tempSuffix = { "unused00" },
        )

        assertTrue(outcome is SaveOutcome.Saved)
        assertTrue((outcome as SaveOutcome.Saved).snapshot.isSymlink)
        assertEquals(
            listOf(
                "statExistence:/etc/moke/app.conf",
                "writeInPlace:/etc/moke/app.conf:${payload.size}",
                "statSnapshot:/etc/moke/app.conf",
            ),
            ops.events,
        )
    }

    @Test
    fun `atomic save cleans up temp file and falls back to in-place write when rename or temp fails`() {
        val payload = "fallback-content".toByteArray(Charsets.UTF_8)

        // Case 1: renameOverwrite unsupported (non-OpenSSH SFTPv3 server)
        val opsNoRename = FakeSaveOps(
            remoteStat = RemoteStat(size = 10L, mtime = 1000L, isDir = false),
            renameFailure = SftpStatusException(SftpStatus.OP_UNSUPPORTED),
        )
        val res1 = saveRemoteFile(opsNoRename, sampleSnapshot(), payload, forceOverwrite = false, tempSuffix = { "aaaa1111" })
        assertTrue(res1 is SaveOutcome.Saved)
        assertEquals(
            listOf(
                "statExistence:/etc/moke/app.conf",
                "writeExcl:/etc/moke/.moke-tmp-aaaa1111:${payload.size}",
                "chmod:/etc/moke/.moke-tmp-aaaa1111:640",
                "renameOverwrite:/etc/moke/.moke-tmp-aaaa1111->/etc/moke/app.conf",
                "rm:/etc/moke/.moke-tmp-aaaa1111",
                "writeInPlace:/etc/moke/app.conf:${payload.size}",
                "statSnapshot:/etc/moke/app.conf",
            ),
            opsNoRename.events,
        )
        assertArrayEquals(payload, opsNoRename.savedBytes)

        // Case 2: directory not writable for temp file open, but target file itself is writable
        val opsNoDirWrite = FakeSaveOps(
            remoteStat = RemoteStat(size = 10L, mtime = 1000L, isDir = false),
            openFailure = SftpStatusException(SftpStatus.PERMISSION_DENIED),
        )
        val res2 = saveRemoteFile(opsNoDirWrite, sampleSnapshot(), payload, forceOverwrite = false, tempSuffix = { "bbbb2222" })
        assertTrue(res2 is SaveOutcome.Saved)
        assertEquals(
            listOf(
                "statExistence:/etc/moke/app.conf",
                "writeExcl:/etc/moke/.moke-tmp-bbbb2222:${payload.size}",
                "writeInPlace:/etc/moke/app.conf:${payload.size}",
                "statSnapshot:/etc/moke/app.conf",
            ),
            opsNoDirWrite.events,
        )
        assertArrayEquals(payload, opsNoDirWrite.savedBytes)

        // Case 3: ENOSPC / mid-stream temp write failure MUST remove temp file and rethrow WITHOUT truncating live target!
        val opsEnospc = FakeSaveOps(
            remoteStat = RemoteStat(size = 10L, mtime = 1000L, isDir = false),
            failTempMidWrite = true,
        )
        assertThrows(IOException::class.java) {
            saveRemoteFile(opsEnospc, sampleSnapshot(), payload, forceOverwrite = false, tempSuffix = { "cccc3333" })
        }
        assertEquals(
            listOf(
                "statExistence:/etc/moke/app.conf",
                "writeExcl:/etc/moke/.moke-tmp-cccc3333:${payload.size}",
                "rm:/etc/moke/.moke-tmp-cccc3333",
            ),
            opsEnospc.events,
        )
        assertArrayEquals("original10".toByteArray(Charsets.UTF_8), opsEnospc.savedBytes)

        // Case 4: forceOverwrite when regular file was replaced on server by a symlink preserves symlink via writeInPlace
        val opsReplacedByLink = FakeSaveOps(
            remoteStat = RemoteStat(size = 20L, mtime = 1500L, isDir = false),
            isSymlinkOnServer = true,
        )
        val resLink = saveRemoteFile(opsReplacedByLink, sampleSnapshot(isSymlink = false), payload, forceOverwrite = true)
        assertTrue(resLink is SaveOutcome.Saved)
        assertTrue(opsReplacedByLink.events.contains("writeInPlace:/etc/moke/app.conf:${payload.size}"))
        assertFalse(opsReplacedByLink.events.any { it.startsWith("renameOverwrite:") })
    }

    @Test fun legacyAmbiguousFailuresAlsoTruncateTheOriginal() {
        val original = RemoteStat(10, 1000, false)
        for (ops in listOf(
            FakeSaveOps(original, openFailure = SftpStatusException(SftpStatus.FILE_ALREADY_EXISTS)),
            FakeSaveOps(original, openFailure = SftpStatusException(SftpStatus.FAILURE)),
            FakeSaveOps(original, renameFailure = IOException("Missing reply")),
            FakeSaveOps(original, renameFailure = SftpStatusException(SftpStatus.PERMISSION_DENIED)),
        )) {
            val bytes = TextCodec.encodeText("a\n", TextCharset.UTF_16LE, true, LineEnding.CRLF)
            assertArrayEquals(byteArrayOf(-1, -2, 97, 0, 13, 0, 10, 0), bytes)
            assertTrue(saveRemoteFile(ops, sampleSnapshot(), bytes, false) is SaveOutcome.Saved)
            assertEquals(1, ops.events.count { it.startsWith("writeInPlace:") })
            assertEquals(ops.renameFailure != null, ops.events.any { it.startsWith("rm:") })
        }
    }

    @Test fun legacyZeroMaskSkipsPermissionSyncEvenOnEmptySave() {
        val ops = FakeSaveOps(RemoteStat(10, 1000, false))
        saveRemoteFile(ops, sampleSnapshot().copy(permissionsMask = 0), byteArrayOf(), false)
        assertTrue(ops.events.none { it.startsWith("chmod:") })
        assertArrayEquals(byteArrayOf(), ops.savedBytes)
    }
}
