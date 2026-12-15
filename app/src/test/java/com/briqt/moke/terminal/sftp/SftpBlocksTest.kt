package com.briqt.moke.terminal.sftp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Test

class SftpBlocksTest {
    private val offset = 4_500_000_000L
    private val source = ByteArray(SFTP_BLOCK_BYTES + 17) { (it % 251).toByte() }

    @Test fun shortProviderReadsAreCombinedWithoutPaddingTheLastWrite() {
        val input = object : ByteArrayInputStream(source) {
            override fun read(dst: ByteArray, off: Int, len: Int): Int = super.read(dst, off, minOf(len, 8191))
        }
        val writes = mutableListOf<Int>()
        val progress = mutableListOf<Long>()
        val sent = ByteArrayOutputStream()
        val end = uploadBlocks(input, offset, { progress += it }, { false }) { pos, bytes ->
            assertEquals(offset + sent.size(), pos)
            writes += bytes.size
            sent.write(bytes)
        }
        assertArrayEquals(source, sent.toByteArray())
        assertEquals(listOf(SFTP_BLOCK_BYTES, 17), writes)
        assertEquals(listOf(offset + SFTP_BLOCK_BYTES, offset + source.size), progress)
        assertEquals(offset + source.size, end)
    }

    @Test fun cancelledOrFailedWritesDoNotAdvancePastTheLastAcknowledgement() {
        val progress = mutableListOf<Long>()
        assertThrows(IOException::class.java) {
            uploadBlocks(source.inputStream(), offset, { progress += it }, { false }) { pos, _ ->
                if (pos != offset) throw IOException("closed")
            }
        }
        assertEquals(listOf(offset + SFTP_BLOCK_BYTES), progress)
        val input = source.inputStream()
        val stopped = uploadBlocks(input, offset, { error("unexpected progress") }, { input.available() < source.size }) { _, _ ->
            error("cancelled before submitting the write")
        }
        assertEquals(offset, stopped)
    }

    @Test fun downloadsUseActualLengthsAndStopBeforeWritingCancelledData() {
        val sink = ByteArrayOutputStream()
        val end = downloadBlocks(sink, offset, {}, { false }) { pos, length ->
            assertEquals(SFTP_BLOCK_BYTES, length)
            assertEquals(offset + sink.size(), pos)
            source.copyOfRange(sink.size(), minOf(source.size, sink.size() + 10_003))
        }
        assertArrayEquals(source, sink.toByteArray())
        assertEquals(offset + source.size, end)
        var cancelled = false
        val stopped = downloadBlocks(sink, end, { error("unexpected progress") }, { cancelled }) { _, _ ->
            cancelled = true
            byteArrayOf(1)
        }
        assertEquals(end, stopped)
        assertEquals(source.size, sink.size())
    }

    @Test fun onlyAnExclusiveOpenCollisionAsksForOverwrite() {
        val failure = SftpStatusException(SftpStatus.FAILURE, "write failed")
        val exclusive = uploadOpenModes(0, false)
        assertThrows(SftpEntryExistsException::class.java) {
            openUpload<Unit>(exclusive, { true }) { throw failure }
        }
        for (modes in listOf(uploadOpenModes(1, false), uploadOpenModes(0, true))) {
            assertSame(failure, assertThrows(SftpStatusException::class.java) {
                openUpload<Unit>(modes, { true }) { throw failure }
            })
        }
        for (failOnClose in listOf(true, false)) {
            val error = assertThrows(SftpStatusException::class.java) {
                openUpload(exclusive, { true }) {
                    AutoCloseable { if (failOnClose) throw failure }
                }.use { if (!failOnClose) throw failure }
            }
            assertSame(failure, error)
        }
    }

    @Test fun onlyAnInterruptedWriteCanAuthorizeARewindOnTheSameLengthHandle() {
        val batch = UploadBatch()
        val expected = offset + 12
        val handle = SftpAttributes(size = expected, mode = 0x81a4u)
        fun refuse(attrs: SftpAttributes) {
            assertThrows(UploadTargetChanged::class.java) {
                batch.rewind(offset, expected, attrs) { error("unexpected truncation") }
            }
        }
        refuse(handle)
        batch.write(offset, source) { _, _ -> }
        refuse(handle)
        assertThrows(IOException::class.java) {
            batch.write(offset, ByteArray(13)) { _, _ -> throw IOException("interrupted") }
        }
        refuse(handle.copy(size = expected + 1))
        refuse(handle.copy(size = null))
        refuse(handle.copy(mode = 0xa1ffu))
        assertEquals(false, batch.canRewind(offset, offset + 14))
        val lengths = mutableListOf<Long>()
        batch.rewind(offset, expected, handle) { lengths += it }
        assertEquals(listOf(offset), lengths)
        refuse(handle)
    }

    @Test fun rewindSamplesOnlyTheLastConfirmedBytesAndPreservesTheNextByte() {
        for (checkpoint in listOf(1, 4095, 4096, 4097, 9999)) {
            val input = source.inputStream()
            val sample = positionUpload(input, checkpoint.toLong(), true) { stream, distance ->
                assertEquals(distance, stream.skip(distance))
            }
            assertArrayEquals(source.copyOfRange(maxOf(0, checkpoint - 4096), checkpoint), sample)
            assertEquals(source[checkpoint].toInt() and 255, input.read())
        }
        assertThrows(IOException::class.java) {
            positionUpload(byteArrayOf(1).inputStream(), 2, true) { _, _ -> error("unexpected skip") }
        }
    }

    @Test fun editorWritesCoverEveryByteOnce() {
        val sink = ByteArrayOutputStream()
        writeContent(byteArrayOf()) { _, _ -> error("unexpected empty write") }
        writeContent(source) { pos, bytes ->
            assertEquals(sink.size().toLong(), pos)
            assertEquals(minOf(SFTP_BLOCK_BYTES, source.size - sink.size()), bytes.size)
            sink.write(bytes)
        }
        assertArrayEquals(source, sink.toByteArray())
    }
}
