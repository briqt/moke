package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.PreviewRead
import com.briqt.moke.core.uniffi.planPreview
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
}
