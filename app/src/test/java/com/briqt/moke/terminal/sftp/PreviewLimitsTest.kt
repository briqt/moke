package com.briqt.moke.terminal.sftp

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewLimitsTest {
    @get:Rule val tmp = TemporaryFolder()

    // Limits are decimal MB, matching the sizes the file list shows.
    private val mib = 1000L * 1000

    @Test
    fun `text opens directly up to 10 MB, asks up to 50 MB, then refuses`() {
        for (format in listOf(ViewerFormat.CODE_OR_TEXT, ViewerFormat.MARKDOWN, ViewerFormat.HTML)) {
            assertEquals(PreviewGate.DIRECT, previewGate(format, 10 * mib, confirmed = false))
            assertEquals(PreviewGate.CONFIRM, previewGate(format, 10 * mib + 1, confirmed = false))
            assertEquals(PreviewGate.DIRECT, previewGate(format, 50 * mib, confirmed = true))
            assertEquals(PreviewGate.TOO_LARGE, previewGate(format, 50 * mib + 1, confirmed = true))
        }
    }

    @Test
    fun `images and PDF use their own soft and hard limits`() {
        for (format in listOf(ViewerFormat.BITMAP_IMAGE, ViewerFormat.SVG)) {
            assertEquals(PreviewGate.DIRECT, previewGate(format, 10 * mib, confirmed = false))
            assertEquals(PreviewGate.CONFIRM, previewGate(format, 10 * mib + 1, confirmed = false))
            assertEquals(PreviewGate.DIRECT, previewGate(format, 100 * mib, confirmed = true))
            assertEquals(PreviewGate.TOO_LARGE, previewGate(format, 100 * mib + 1, confirmed = true))
        }
        assertEquals(PreviewGate.DIRECT, previewGate(ViewerFormat.PDF, 20 * mib, confirmed = false))
        assertEquals(PreviewGate.CONFIRM, previewGate(ViewerFormat.PDF, 20 * mib + 1, confirmed = false))
        assertEquals(PreviewGate.DIRECT, previewGate(ViewerFormat.PDF, 200 * mib, confirmed = true))
        assertEquals(PreviewGate.TOO_LARGE, previewGate(ViewerFormat.PDF, 200 * mib + 1, confirmed = true))
    }

    @Test
    fun `editable in-memory text stays below the soft limit`() {
        assertEquals(true, RemoteFileLimits.EDITABLE_TEXT_BYTES < RemoteFileLimits.TEXT_SOFT_BYTES)
    }

    private fun write(name: String, bytes: ByteArray): File = tmp.newFile(name).apply { writeBytes(bytes) }

    @Test
    fun `streaming detection keeps UTF-8 when a multibyte character straddles the 64 KiB chunk boundary`() {
        val prefix = ByteArray(64 * 1024 - 1) { 'a'.code.toByte() }
        val file = write("straddle.txt", prefix + "中文\n".toByteArray(Charsets.UTF_8) + ByteArray(70_000) { 'b'.code.toByte() })
        assertEquals(TextCharset.UTF_8, TextCodec.detectFileEncoding(file))
    }

    @Test
    fun `streaming detection recognizes BOMs, GB18030 and falls back to lossy UTF-8`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals(TextCharset.UTF_8, TextCodec.detectFileEncoding(write("bom.txt", bom + "x".repeat(200_000).toByteArray())))

        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "日志行\n".repeat(30_000).toByteArray(Charsets.UTF_16LE)
        assertEquals(TextCharset.UTF_16LE, TextCodec.detectFileEncoding(write("utf16.txt", utf16)))

        val gb = java.nio.charset.Charset.forName("GB18030")
        val gbFile = write("gb.txt", "交换机配置 interface 1\r\n".repeat(20_000).toByteArray(gb))
        assertEquals(TextCharset.GB18030, TextCodec.detectFileEncoding(gbFile))
        assertEquals(LineEnding.CRLF, TextCodec.sampleLineEnding(gbFile, TextCharset.GB18030))

        val broken = "ok\n".repeat(40_000).toByteArray() + byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x81.toByte())
        assertEquals(TextCharset.LOSSY_UTF8, TextCodec.detectFileEncoding(write("broken.txt", broken)))
    }

    @Test
    fun `web labels match WHATWG encoding names`() {
        assertEquals("utf-8", TextCharset.UTF_8.webLabel)
        assertEquals("utf-8", TextCharset.LOSSY_UTF8.webLabel)
        assertEquals("utf-16le", TextCharset.UTF_16LE.webLabel)
        assertEquals("utf-16be", TextCharset.UTF_16BE.webLabel)
        assertEquals("gb18030", TextCharset.GB18030.webLabel)
    }

}
