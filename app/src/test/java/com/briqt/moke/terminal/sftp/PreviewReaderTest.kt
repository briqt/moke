package com.briqt.moke.terminal.sftp

import com.briqt.moke.ui.DocViewMode
import com.briqt.moke.ui.defaultDocMode
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewReaderTest {
    @get:Rule val cache = TemporaryFolder()

    private fun snapshot(name: String, size: Long) =
        RemoteFileSnapshot("/$name", name, size, 0, false, false, 0, "",
            FileEvidence("/$name", SftpAttributes(size.takeIf { it >= 0 }), null, null, null))

    /** Simulate short reads and a file whose actual length differs from stat. */
    private class Source(
        val length: Long,
        val prefix: ByteArray = byteArrayOf(),
        val chunk: Int = Int.MAX_VALUE,
    ) : PreviewSource {
        val passes = mutableListOf<Long>()
        var reads = 0
        var closed = 0

        override fun <T> withFile(block: (PreviewFile) -> T): T {
            val pass = passes.size
            passes.add(0)
            return try {
                block(PreviewFile { offset, buffer, start, requested ->
                    reads++
                    assertEquals(passes[pass], offset)
                    if (offset >= length) return@PreviewFile -1
                    val n = minOf(length - offset, requested.toLong(), chunk.toLong()).toInt()
                    buffer.fill(65, start, start + n)
                    if (offset < prefix.size) {
                        prefix.copyInto(buffer, start, offset.toInt(), minOf(prefix.size, offset.toInt() + n))
                    }
                    passes[pass] += n.toLong()
                    n
                })
            } finally {
                closed++
            }
        }
    }

    private fun Source.load(
        name: String,
        reported: Long = length,
        confirmed: Boolean = false,
        cancelled: () -> Boolean = { false },
        progress: (Long, Long) -> Unit = { _, _ -> },
    ) = readPreview(snapshot(name, reported), cache.root, cancelled, confirmed, progress)

    private fun noCacheFiles() = assertFalse(cache.root.walkTopDown().any { it.isFile })

    @Test fun directoryIsRejectedBeforeAnyReadOrReconnect() {
        val source = Source(0)
        val directory = snapshot("dir", 0).copy(isDir = true)
        val error = assertThrows(DirectoryPreviewException::class.java) {
            source.readPreview(directory, cache.root, { false }, false) { _, _ -> }
        }
        assertFalse(shouldRetrySftpBrowse(error))
        assertTrue(source.passes.isEmpty())
    }

    @Test fun confirmationAndHardLimitsNeverReadPastTheProbe() {
        for (name in listOf("a.png", "a.svg", "a.pdf")) {
            val source = Source(30_000_000)
            val prompt = source.load(name) as RemoteFileContent.ConfirmLargePreview
            assertFalse(prompt.isText)
            assertTrue(source.load(name, reported = 200_000_001, confirmed = true) is RemoteFileContent.OversizedMedia)
            assertEquals(0, source.reads)
            assertTrue(source.passes.isEmpty())
        }
        val text = Source(10_000_001, chunk = 3000)
        val prompt = text.load("a.md") as RemoteFileContent.ConfirmLargePreview
        assertTrue(prompt.isText)
        assertEquals(10_000_000L, prompt.softLimitBytes)
        assertEquals(3, text.reads)
        assertEquals(listOf(8192L), text.passes)
        assertTrue(text.load("a.md", reported = 50_000_001, confirmed = true) is RemoteFileContent.OversizedText)
        assertEquals(listOf(8192L, 8192L), text.passes)
        val binary = Source(50_000_001, byteArrayOf(0))
        assertTrue(binary.load("a") is RemoteFileContent.Binary)
        assertEquals(listOf(8192L), binary.passes)
        noCacheFiles()
    }

    @Test fun smallTextUsesOnePassAndKeepsLossyDecodingReadOnly() {
        val input = Source(8193, "abc".toByteArray(), chunk = 4096)
        val text = input.load("a.md") as RemoteFileContent.Text
        assertEquals(listOf(8193L), input.passes)
        assertEquals(4, input.reads)
        assertEquals("abc" + "A".repeat(8190), text.decoded.text)
        assertTrue(text.decoded.canEdit)
        assertEquals(DocViewMode.PREVIEW, defaultDocMode(text))
        val broken = Source(2, byteArrayOf(-1, -1)).load("a") as RemoteFileContent.Text
        assertFalse(broken.decoded.canEdit)
        val empty = Source(0).load("a") as RemoteFileContent.Text
        assertEquals("", empty.decoded.text)
        noCacheFiles()
    }

    @Test fun actualPreviewLengthDoesNotReplaceMissingOrStaleMetadata() {
        for (size in listOf(-1L, 0L, 5L)) {
            val text = Source(3).load("a", reported = size) as RemoteFileContent.Text
            assertEquals(3L, text.snapshot.size)
            assertEquals(size.takeIf { it >= 0 }, text.snapshot.evidence?.attributes?.size)
        }
    }

    @Test fun confirmedMediaStreamsWithoutAProbe() {
        val bytes = byteArrayOf(0, 1, 2)
        val source = Source(bytes.size.toLong(), bytes)
        val media = source.load("a.pdf", reported = 20_000_001, confirmed = true) as RemoteFileContent.PdfDocument
        assertEquals(listOf(3L), source.passes)
        assertEquals(3L, media.snapshot.size)
        assertArrayEquals(bytes, media.localCacheFile.readBytes())
    }

    @Test fun growthPastMemoryLimitRestartsFromZeroOnDisk() {
        val source = Source(5_000_001, "abc".toByteArray())
        val loaded = source.load("a.md", reported = 5_000_000) as RemoteFileContent.LargeText
        assertEquals(listOf(source.length, source.length), source.passes)
        assertEquals(2, source.closed)
        assertEquals(source.length, loaded.localCacheFile.length())
        assertEquals(source.length, loaded.snapshot.size)
        assertEquals(DocViewMode.SOURCE, defaultDocMode(loaded))
        val html = Source(12_000)
        val streamed = html.load("a.html", reported = 10_000_001, confirmed = true) as RemoteFileContent.LargeText
        assertEquals(listOf(8192L, html.length), html.passes)
        assertEquals(DocViewMode.PREVIEW, defaultDocMode(streamed))
    }

    @Test fun growthPastHardLimitDiscardsPartialFile() {
        val source = Source(50_000_001)
        val loaded = source.load("a", reported = 6_000_000) as RemoteFileContent.OversizedText
        assertEquals(50_000_000L, loaded.limitBytes)
        assertEquals(listOf(8192L, source.length), source.passes)
        noCacheFiles()
    }

    @Test fun cancellationAndReadErrorsCloseHandlesAndRemovePartialFiles() {
        for (name in listOf("a.pdf", "a.md")) {
            val source = Source(6_000_000)
            var cancelled = false
            assertThrows(IOException::class.java) {
                source.load(name, cancelled = { cancelled }) { n, _ -> if (n > 0) cancelled = true }
            }
            assertEquals(SftpSession.BUFFER.toLong(), source.passes.last())
            assertEquals(source.passes.size, source.closed)
            noCacheFiles()
            assertThrows(IOException::class.java) {
                source.load(name) { n, _ -> if (n > 0) throw IOException() }
            }
            assertEquals(source.passes.size, source.closed)
            noCacheFiles()
        }
        val probe = Source(6_000_000, chunk = 100)
        assertThrows(IOException::class.java) { probe.load("a", cancelled = { probe.reads > 0 }) }
        assertEquals(listOf(100L), probe.passes)
        noCacheFiles()
    }

    @Test fun tailStartsAtTheBoundedOffsetAndDropsPartialUtf8AtBothEdges() {
        val limit = 512 * 1024
        val bytes = ByteArray(limit) { 65 }
        byteArrayOf(0x80.toByte(), 10).copyInto(bytes)
        bytes[limit - 1] = 0xe4.toByte()
        var read = 0
        val result = readPreviewTail(snapshot("a", 3_000_000_000L + limit), { false }) { offset, buf, start, n ->
            assertEquals(3_000_000_000L + read, offset)
            val count = minOf(n, 12_345)
            bytes.copyInto(buf, start, read, read + count)
            read += count
            count
        }
        assertEquals(3_000_000_000L, result.fromOffset)
        assertEquals(limit, read)
        assertEquals("A".repeat(limit - 3), result.text)
    }
}
