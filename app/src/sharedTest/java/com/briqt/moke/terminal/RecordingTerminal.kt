package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TerminalContext
import com.briqt.moke.core.uniffi.TerminalText
import com.briqt.moke.core.uniffi.VtInput
import com.termux.terminal.TerminalSession
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A kernel terminal that never starts: it keeps a real screen for the view but records what the host asks it to
 * send instead of reaching the kernel. It never reads the application's kernel host.
 */
internal open class RecordingTerminal(context: Context) : KernelTerminal(context) {
    /** Intents in the order sent, with their repeat counts. */
    val sent = CopyOnWriteArrayList<VtInput>()
    val submitted = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val inserted = CopyOnWriteArrayList<Pair<String, TerminalContext?>>()
    val written = CopyOnWriteArrayList<ByteArray>()
    @Volatile var resizes = 0
    /** What [insert] answers, as the kernel would once it took or refused the insertion. */
    @Volatile var accepts = false
    private val typing = StringBuilder()
    /** Typed characters and literal writes, as text in the order they came. */
    val typed: String get() = synchronized(typing) { typing.toString() }

    override val owner = KernelOwner()
    override fun text() = TerminalText("", "", emptyMap(), "", "", "", "", "", "")
    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission = Admission.INVALID
    override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
    override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) { resizes++ }

    override fun send(input: VtInput, count: Int, token: ULong?, mode: Long) {
        repeat(count) { sent += input }
        if (input is VtInput.Character) synchronized(typing) { repeat(count) { typing.appendCodePoint(input.scalar.toInt()) } }
    }
    override fun submit(text: String, enter: Boolean) { submitted += text to enter }
    override suspend fun insert(text: String, expected: TerminalContext?): Boolean {
        inserted += text to expected
        return accepts
    }
    override fun write(data: ByteArray, offset: Int, count: Int) {
        val bytes = data.copyOfRange(offset, offset + count)
        written += bytes
        synchronized(typing) { typing.append(bytes.decodeToString()) }
    }

    /** The text of every paste intent so far, in order. */
    fun pasted(): List<String> = sent.filterIsInstance<VtInput.Paste>().map { it.text }
}
