package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.FfiTelnetBackspace
import com.briqt.moke.core.uniffi.FfiTelnetCharset
import com.briqt.moke.core.uniffi.FfiTelnetEngine
import com.briqt.moke.core.uniffi.telnetEscapeRawIac
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset

/**
 * Telnet NVT state machine (RFC 854 / 856 / 857 / 858 / 1073 / 1091 / 1143) and streaming
 * bidirectional UTF-8 / GB18030 transcoder backed by the shared Rust `moke-telnet` core via UniFFI.
 */
class TelnetEngine(
    initialCharset: TelnetCharset = TelnetCharset.UTF_8,
    initialBackspace: TelnetBackspace = TelnetBackspace.DEL,
    initialColumns: Int = 80,
    initialRows: Int = 24,
    terminalType: String = "xterm-256color",
) : AutoCloseable {

    private val native = FfiTelnetEngine(
        initialCharset = initialCharset.toFfi(),
        initialBackspace = initialBackspace.toFfi(),
        initialColumns = initialColumns,
        initialRows = initialRows,
        terminalType = terminalType,
    )

    /** Processed result of an inbound wire read: UTF-8 terminal display bytes + optional raw Telnet replies. */
    class InboundChunk(
        val terminalUtf8: ByteArray,
        val wireReply: ByteArray,
        val nawsRequested: Boolean = false,
    )

    fun buildInitialGreeting(): ByteArray = withNativeOr(EMPTY_BYTES) {
        it.buildInitialGreeting()
    }

    fun setCharset(next: TelnetCharset) = withNativeOr(Unit) {
        it.setCharset(next.toFfi())
    }

    fun setBackspace(next: TelnetBackspace) = withNativeOr(Unit) {
        it.setBackspace(next.toFfi())
    }

    fun encodeCurrentNawsIfEnabled(): ByteArray = withNativeOr(EMPTY_BYTES) {
        it.encodeCurrentNawsIfEnabled()
    }

    fun updateWindowSize(newColumns: Int, newRows: Int): ByteArray = withNativeOr(EMPTY_BYTES) {
        it.updateWindowSize(newColumns, newRows)
    }

    fun processInbound(
        wire: ByteArray,
        offset: Int = 0,
        length: Int = wire.size - offset,
        deferNawsToSendQueue: Boolean = false,
    ): InboundChunk {
        if (length <= 0) return InboundChunk(EMPTY_BYTES, EMPTY_BYTES, false)
        val slice = sliceBytes(wire, offset, length)
        return withNativeOr(InboundChunk(EMPTY_BYTES, EMPTY_BYTES, false)) { eng ->
            val out = eng.processInbound(slice, deferNawsToSendQueue)
            InboundChunk(
                terminalUtf8 = out.terminalUtf8,
                wireReply = out.wireReply,
                nawsRequested = out.nawsRequested,
            )
        }
    }

    fun encodeOutbound(
        utf8Bytes: ByteArray,
        offset: Int = 0,
        length: Int = utf8Bytes.size - offset,
    ): ByteArray {
        if (length <= 0) return EMPTY_BYTES
        val slice = sliceBytes(utf8Bytes, offset, length)
        return withNativeOr(EMPTY_BYTES) { it.encodeOutbound(slice) }
    }

    override fun close() {
        native.destroy()
    }

    private inline fun <R> withNativeOr(fallback: R, block: (FfiTelnetEngine) -> R): R {
        if (native.uniffiIsDestroyed) return fallback
        return try {
            block(native)
        } catch (e: IllegalStateException) {
            // Only swallow a concurrent destroy() race; rethrow any genuine state violation.
            if (native.uniffiIsDestroyed) fallback else throw e
        }
    }

    companion object {
        const val IAC = 255
        const val DONT = 254
        const val DO = 253
        const val WONT = 252
        const val WILL = 251
        const val SB = 250
        const val SE = 240

        const val OPT_BINARY = 0
        const val OPT_ECHO = 1
        const val OPT_SGA = 3
        const val OPT_TTYPE = 24
        const val OPT_NAWS = 31

        private val EMPTY_BYTES = ByteArray(0)

        /** Stateless RFC 854 `0xFF -> 0xFF 0xFF` escaping for raw protocol/scroll payloads. */
        fun escapeRawIac(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
        ): ByteArray {
            if (length <= 0) return EMPTY_BYTES
            return telnetEscapeRawIac(sliceBytes(data, offset, length))
        }

        private fun sliceBytes(src: ByteArray, offset: Int, length: Int): ByteArray =
            if (offset == 0 && length == src.size) src else src.copyOfRange(offset, offset + length)

        private fun TelnetCharset.toFfi(): FfiTelnetCharset = when (this) {
            TelnetCharset.UTF_8 -> FfiTelnetCharset.UTF8
            TelnetCharset.GB18030 -> FfiTelnetCharset.GB18030
        }

        private fun TelnetBackspace.toFfi(): FfiTelnetBackspace = when (this) {
            TelnetBackspace.DEL -> FfiTelnetBackspace.DEL
            TelnetBackspace.CTRL_H -> FfiTelnetBackspace.CTRL_H
        }
    }
}
