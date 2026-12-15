package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.TransferAction
import com.briqt.moke.core.uniffi.TransferInput
import com.briqt.moke.core.uniffi.TransferResult
import com.briqt.moke.core.uniffi.TransferSource
import com.briqt.moke.core.uniffi.planTransfer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SftpBlocksTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun samplesStayWithinTheLastWindowAndLeaveTheSourceAtTheCheckpoint() {
        val file = folder.newFile()
        for (p in listOf(1L, 65536L, 65537L, 2_147_483_651L)) {
            val bytes = ByteArray(minOf(p, 65536).toInt()) { (it % 251).toByte() }
            RandomAccessFile(file, "rw").use {
                it.setLength(p)
                it.seek(p - bytes.size)
                it.write(bytes)
            }
            val source = TransferSource("file", p, 0, 0u, 0u)
            val plan = planTransfer(TransferInput(true, p, p, source, source, true, p, false, true))
            assertEquals(TransferAction.VERIFY, plan.action)
            file.inputStream().use {
                assertArrayEquals(bytes, it.channel.downloadSample(plan))
                assertEquals(0L, it.channel.position())
                assertArrayEquals(bytes, it.uploadSample(plan))
                assertEquals(p, it.channel.position())
            }
        }
    }

    @Test fun bothStreamsProbeEofAndNeverPublishAnUnacknowledgedBatch() {
        val bytes = ByteArray(SFTP_BLOCK_BYTES + 17) { it.toByte() }
        for (upload in listOf(true, false)) {
            for (length in listOf(null, 0L, 60L, bytes.size.toLong(), bytes.size + 1L)) {
                val sink = ByteArrayOutputStream()
                val io = TransferStream(0, length, { assertEquals(sink.size().toLong(), it) }, { false })
                if (upload) {
                    val input = object : ByteArrayInputStream(bytes) {
                        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(997, len))
                    }
                    io.upload(input) { _, data -> sink.write(data) }
                } else io.download(sink) { pos, count ->
                    val i = pos.toInt()
                    bytes.copyOfRange(i, minOf(i + minOf(count, 997), bytes.size))
                }
                val sent = minOf(length ?: Long.MAX_VALUE, bytes.size.toLong())
                assertArrayEquals(bytes.copyOf(sent.toInt()), sink.toByteArray())
                if (length == null || length == bytes.size.toLong()) assertEquals(sent, io.finish())
                else assertTrue(assertThrows(TransferFailure::class.java) { io.finish() }.result is TransferResult.LengthMismatch)
            }
        }
        val progress = mutableListOf<Long>()
        val io = TransferStream(0, null, progress::add, { false })
        assertThrows(IOException::class.java) {
            io.upload(bytes.inputStream()) { pos, _ -> if (pos > 0) throw IOException() }
        }
        assertEquals(listOf(SFTP_BLOCK_BYTES.toLong()), progress)
        assertTrue(io.failure().result is TransferResult.Failed)
        assertThrows(ArithmeticException::class.java) {
            TransferStream(Long.MAX_VALUE, null, {}, { false }).upload(bytes.inputStream()) { _, _ -> fail() }
        }
    }
}
