package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.TransferEffect
import com.briqt.moke.core.uniffi.TransferFacts
import com.briqt.moke.core.uniffi.TransferPlan
import com.briqt.moke.core.uniffi.TransferResult
import com.briqt.moke.core.uniffi.TransferStage
import com.briqt.moke.core.uniffi.finishTransfer
import com.briqt.moke.core.uniffi.uploadBatchBytes
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel

internal val SFTP_BLOCK_BYTES = uploadBatchBytes().toInt()

internal class TransferFailure(val result: TransferResult) : IOException()
internal fun needsConfirmation(): Nothing = throw TransferFailure(TransferResult.NeedsConfirmation)

/** Keep the same seekable stream positioned immediately after the sample. */
internal fun FileInputStream.uploadSample(plan: TransferPlan): ByteArray {
    if (channel.size() != plan.total) needsConfirmation()
    val sample = ByteArray(plan.sampleSize.toInt())
    channel.position(plan.offset - sample.size)
    DataInputStream(this).readFully(sample)
    if (channel.position() != plan.offset) needsConfirmation()
    return sample
}

/** Positional reads do not move the append cursor or scan the prefix. */
internal fun FileChannel.downloadSample(plan: TransferPlan): ByteArray {
    if (size() != plan.offset) needsConfirmation()
    val sample = java.nio.ByteBuffer.allocate(plan.sampleSize.toInt())
    val start = plan.offset - sample.capacity()
    while (sample.hasRemaining()) {
        if (read(sample, start + sample.position()) <= 0) needsConfirmation()
    }
    if (size() != plan.offset) needsConfirmation()
    return sample.array()
}

/** A successful return from the copy loop alone is never a completion receipt. */
internal class TransferStream(
    offset: Long,
    expected: Long?,
    private val progress: (Long) -> Unit,
    private val cancelled: () -> Boolean,
) {
    val facts = TransferFacts(offset, offset, expected, false, false, null, null, null, null, TransferEffect.UNTOUCHED)
    var stage = TransferStage.OPEN

    fun checkActive() {
        if (cancelled()) throw TransferFailure(TransferResult.Cancelled)
    }

    fun finish(): Long {
        checkActive()
        facts.closed = true
        val result = finishTransfer(facts)
        if (result is TransferResult.Completed) return result.pos
        throw TransferFailure(result)
    }

    fun failure(): TransferFailure {
        facts.failure = stage
        return TransferFailure(finishTransfer(facts))
    }

    private fun limit(): Int {
        val left = facts.expected?.let { Math.subtractExact(it, facts.pos) } ?: return SFTP_BLOCK_BYTES
        if (left < 0) throw TransferFailure(TransferResult.Unverifiable)
        return if (left == 0L) 1 else minOf(left, SFTP_BLOCK_BYTES.toLong()).toInt()
    }

    private inline fun accept(count: Int, remote: Boolean, write: () -> Unit) {
        checkActive()
        val end = Math.addExact(facts.pos, count.toLong())
        if (facts.expected?.let { end > it } == true) {
            facts.sourceSize = end
            return
        }
        stage = TransferStage.WRITE
        facts.effect = if (remote) TransferEffect.UNKNOWN else TransferEffect.POSSIBLY_PARTIAL
        write()
        facts.effect = TransferEffect.POSSIBLY_PARTIAL
        facts.pos = end
        progress(end)
    }

    fun download(sink: OutputStream, read: (Long, Int) -> ByteArray) {
        while (facts.sourceSize == null) {
            checkActive()
            stage = TransferStage.READ
            val length = limit()
            val bytes = read(facts.pos, length)
            if (bytes.size > length) throw IOException("Invalid read length")
            if (bytes.isEmpty()) {
                facts.eof = true
                break
            }
            accept(bytes.size, false) { sink.write(bytes) }
        }
        stage = TransferStage.FLUSH
        sink.flush()
        stage = TransferStage.CLOSE
    }

    fun upload(source: InputStream, write: (Long, ByteArray) -> Unit) {
        val buffer = ByteArray(SFTP_BLOCK_BYTES)
        while (!facts.eof && facts.sourceSize == null) {
            stage = TransferStage.READ
            val length = limit()
            var count = 0
            while (count < length) {
                checkActive()
                val n = source.read(buffer, count, length - count)
                if (n == -1) {
                    facts.eof = true
                    break
                }
                if (n !in 1..(length - count)) throw IOException("Invalid source read")
                count += n
            }
            if (count > 0) accept(count, true) {
                write(facts.pos, if (count == buffer.size) buffer else buffer.copyOf(count))
            }
        }
        stage = TransferStage.CLOSE
    }
}
