package com.briqt.moke.terminal

import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CharsetEncoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Telnet NVT state machine (RFC 854 / 856 / 857 / 858 / 1073 / 1091 / 1143) paired
 * with streaming bidirectional UTF-8 / GB18030 transcoding and switch-friendly CR LF / Backspace
 * encoding. Free of Android dependencies for deterministic JVM testing.
 */
class TelnetEngine(
    initialCharset: TelnetCharset = TelnetCharset.UTF_8,
    initialBackspace: TelnetBackspace = TelnetBackspace.DEL,
    initialColumns: Int = 80,
    initialRows: Int = 24,
    private val terminalType: String = "xterm-256color",
) {
    private enum class ParseState { DATA, IAC, WILL, WONT, DO, DONT, SB, SB_IAC }
    private enum class OptState { NO, WANT_YES, YES }

    private val lock = Any()
    private var parseState = ParseState.DATA
    private val localOpt = Array(256) { OptState.NO }
    private val remoteOpt = Array(256) { OptState.NO }
    private val sbBuf = ByteArray(MAX_SB_BYTES)
    private var sbLen = 0
    private var sbOverflowed = false

    private var columns = initialColumns.coerceIn(1, 65535)
    private var rows = initialRows.coerceIn(1, 65535)

    private var charset: TelnetCharset = initialCharset
    private var backspace: TelnetBackspace = initialBackspace

    private var remoteDecoder: CharsetDecoder = newDecoderFor(initialCharset)
    private val inboundPending: ByteBuffer = ByteBuffer.allocate(16384)
    private val inboundChars: CharBuffer = CharBuffer.allocate(16384)

    private var utf8InputDecoder: CharsetDecoder = newUtf8Decoder()
    private val utf8InputPending: ByteBuffer = ByteBuffer.allocate(8192)
    private val outboundChars: CharBuffer = CharBuffer.allocate(8192)
    private var remoteEncoder: CharsetEncoder = newEncoderFor(initialCharset)
    private var lastOutboundWasBareCr = false

    /** Processed result of an inbound wire read: UTF-8 terminal display bytes + optional raw Telnet replies. */
    class InboundChunk(
        val terminalUtf8: ByteArray,
        val wireReply: ByteArray,
        val nawsRequested: Boolean = false,
    )

    /**
     * Generates the proactive client greeting (`WILL TTYPE`, `WILL NAWS`, `DO SGA`, `WILL SGA`, `DO ECHO`)
     * and records `WANT_YES` states per RFC 1143 so subsequent server `DO`/`WILL` acknowledgements do not
     * re-echo and cause negotiation loops.
     */
    fun buildInitialGreeting(): ByteArray = synchronized(lock) {
        localOpt[OPT_TTYPE] = OptState.WANT_YES
        localOpt[OPT_NAWS] = OptState.WANT_YES
        localOpt[OPT_SGA] = OptState.WANT_YES
        remoteOpt[OPT_SGA] = OptState.WANT_YES
        remoteOpt[OPT_ECHO] = OptState.WANT_YES
        byteArrayOf(
            IAC_BYTE, WILL_BYTE, OPT_TTYPE.toByte(),
            IAC_BYTE, WILL_BYTE, OPT_NAWS.toByte(),
            IAC_BYTE, DO_BYTE, OPT_SGA.toByte(),
            IAC_BYTE, WILL_BYTE, OPT_SGA.toByte(),
            IAC_BYTE, DO_BYTE, OPT_ECHO.toByte(),
        )
    }

    fun setCharset(next: TelnetCharset) {
        synchronized(lock) {
            if (charset == next) return
            charset = next
            inboundPending.clear()
            remoteDecoder = newDecoderFor(next)
            utf8InputPending.clear()
            utf8InputDecoder = newUtf8Decoder()
            remoteEncoder = newEncoderFor(next)
            lastOutboundWasBareCr = false
        }
    }

    fun setBackspace(next: TelnetBackspace) {
        synchronized(lock) {
            backspace = next
        }
    }

    /**
     * Encodes the current window size as a `NAWS` subnegotiation packet if `NAWS` is currently active,
     * allowing the writer queue to serialize the freshest dimensions in strict FIFO order.
     */
    fun encodeCurrentNawsIfEnabled(): ByteArray = synchronized(lock) {
        if (localOpt[OPT_NAWS] == OptState.YES) encodeNawsLocked() else ByteArray(0)
    }

    /**
     * Updates window dimensions and returns a raw `IAC SB NAWS ... IAC SE` packet if the remote peer
     * has enabled `NAWS`, or an empty array otherwise.
     */
    fun updateWindowSize(newColumns: Int, newRows: Int): ByteArray = synchronized(lock) {
        val clampedCols = newColumns.coerceIn(1, 65535)
        val clampedRows = newRows.coerceIn(1, 65535)
        val changed = clampedCols != columns || clampedRows != rows
        columns = clampedCols
        rows = clampedRows
        if (!changed || localOpt[OPT_NAWS] != OptState.YES) return ByteArray(0)
        encodeNawsLocked()
    }

    /**
     * Processes raw wire bytes received from the remote Telnet peer across arbitrary TCP packet boundaries.
     */
    fun processInbound(
        wire: ByteArray,
        offset: Int = 0,
        length: Int = wire.size - offset,
        deferNawsToSendQueue: Boolean = false,
    ): InboundChunk = synchronized(lock) {
        val cleanData = ByteArrayOutputStream(length)
        val replies = ByteArrayOutputStream(32)
        var nawsRequested = false

        for (i in offset until offset + length) {
            val b = wire[i].toInt() and 0xFF
            when (parseState) {
                ParseState.DATA -> {
                    if (b == IAC) {
                        parseState = ParseState.IAC
                    } else {
                        cleanData.write(b)
                    }
                }
                ParseState.IAC -> {
                    parseState = when (b) {
                        IAC -> {
                            cleanData.write(IAC)
                            ParseState.DATA
                        }
                        WILL -> ParseState.WILL
                        WONT -> ParseState.WONT
                        DO -> ParseState.DO
                        DONT -> ParseState.DONT
                        SB -> {
                            sbLen = 0
                            sbOverflowed = false
                            ParseState.SB
                        }
                        else -> ParseState.DATA // NOP, BRK, GA, etc.
                    }
                }
                ParseState.DO -> {
                    if (handleDoLocked(b, replies, deferNawsToSendQueue)) {
                        nawsRequested = true
                    }
                    parseState = ParseState.DATA
                }
                ParseState.DONT -> {
                    handleDontLocked(b, replies)
                    parseState = ParseState.DATA
                }
                ParseState.WILL -> {
                    handleWillLocked(b, replies)
                    parseState = ParseState.DATA
                }
                ParseState.WONT -> {
                    handleWontLocked(b, replies)
                    parseState = ParseState.DATA
                }
                ParseState.SB -> {
                    if (b == IAC) {
                        parseState = ParseState.SB_IAC
                    } else {
                        appendSbByteLocked(b)
                    }
                }
                ParseState.SB_IAC -> {
                    parseState = when (b) {
                        IAC -> {
                            appendSbByteLocked(IAC)
                            ParseState.SB
                        }
                        SE -> {
                            if (!sbOverflowed) {
                                handleSubnegotiationLocked(replies)
                            }
                            ParseState.DATA
                        }
                        WILL -> ParseState.WILL
                        WONT -> ParseState.WONT
                        DO -> ParseState.DO
                        DONT -> ParseState.DONT
                        SB -> {
                            sbLen = 0
                            sbOverflowed = false
                            ParseState.SB
                        }
                        else -> ParseState.DATA
                    }
                }
            }
        }

        val rawClean = cleanData.toByteArray()
        val utf8Out = decodeCleanInboundLocked(rawClean)
        InboundChunk(utf8Out, replies.toByteArray(), nawsRequested)
    }

    /**
     * Encodes UTF-8 bytes coming from the local terminal emulator into NVT wire bytes:
     * 1. Maps `0x7F` (`DEL`) to `0x08` (`^H`) when [TelnetBackspace.CTRL_H] is active.
     * 2. Expands bare `\r` (`0x0D` not followed by `\n` or `\0`) into standard NVT `\r\n` (`0x0D 0x0A`).
     * 3. Transcodes UTF-8 into `GB18030` when [TelnetCharset.GB18030] is active.
     * 4. Doubles any `0xFF` data byte into `0xFF 0xFF` per RFC 854.
     */
    fun encodeOutbound(utf8Bytes: ByteArray, offset: Int = 0, length: Int = utf8Bytes.size - offset): ByteArray = synchronized(lock) {
        if (length <= 0) return ByteArray(0)
        val normalized = normalizeInputControlsLocked(utf8Bytes, offset, length)
        val encoded = if (charset == TelnetCharset.UTF_8) {
            normalized
        } else {
            transcodeUtf8ToRemoteCharsetLocked(normalized)
        }
        escapeRawIac(encoded)
    }

    private fun normalizeInputControlsLocked(src: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length + 8)
        val ctrlH = backspace == TelnetBackspace.CTRL_H
        val end = offset + length
        var i = offset
        if (lastOutboundWasBareCr && i < end) {
            val first = src[i].toInt() and 0xFF
            lastOutboundWasBareCr = false
            if (first == 0x0A || first == 0x00) {
                i++
            }
        }
        while (i < end) {
            val b = src[i].toInt() and 0xFF
            when {
                ctrlH && b == 0x7F -> out.write(0x08)
                b == 0x0D -> {
                    out.write(0x0D)
                    if (i + 1 < end) {
                        val next = src[i + 1].toInt() and 0xFF
                        if (next != 0x0A && next != 0x00) {
                            out.write(0x0A)
                        }
                    } else {
                        out.write(0x0A)
                        lastOutboundWasBareCr = true
                    }
                }
                else -> out.write(b)
            }
            i++
        }
        return out.toByteArray()
    }

    private fun decodeCleanInboundLocked(rawClean: ByteArray): ByteArray {
        if (rawClean.isEmpty()) return ByteArray(0)
        if (charset == TelnetCharset.UTF_8) return rawClean

        val out = ByteArrayOutputStream(rawClean.size * 2)
        var srcPos = 0
        while (srcPos < rawClean.size) {
            val chunk = minOf(rawClean.size - srcPos, inboundPending.remaining())
            if (chunk == 0) {
                // Pathological overflow safety: flush one byte if pending buffer ever filled.
                inboundPending.clear()
            }
            val toPut = minOf(rawClean.size - srcPos, inboundPending.remaining())
            inboundPending.put(rawClean, srcPos, toPut)
            srcPos += toPut

            inboundPending.flip()
            while (true) {
                inboundChars.clear()
                val res = remoteDecoder.decode(inboundPending, inboundChars, false)
                inboundChars.flip()
                if (inboundChars.hasRemaining()) {
                    val utf8 = StandardCharsets.UTF_8.encode(inboundChars)
                    val arr = ByteArray(utf8.remaining())
                    utf8.get(arr)
                    out.write(arr)
                }
                if (res.isUnderflow) break
            }
            inboundPending.compact()
        }
        return out.toByteArray()
    }

    private fun transcodeUtf8ToRemoteCharsetLocked(utf8: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(utf8.size)
        var srcPos = 0
        while (srcPos < utf8.size) {
            if (!utf8InputPending.hasRemaining()) utf8InputPending.clear()
            val toPut = minOf(utf8.size - srcPos, utf8InputPending.remaining())
            utf8InputPending.put(utf8, srcPos, toPut)
            srcPos += toPut

            utf8InputPending.flip()
            while (true) {
                outboundChars.clear()
                val decRes = utf8InputDecoder.decode(utf8InputPending, outboundChars, false)
                outboundChars.flip()
                if (outboundChars.hasRemaining()) {
                    val encodedBuf = ByteBuffer.allocate(outboundChars.remaining() * 4 + 8)
                    remoteEncoder.encode(outboundChars, encodedBuf, false)
                    encodedBuf.flip()
                    if (encodedBuf.hasRemaining()) {
                        val arr = ByteArray(encodedBuf.remaining())
                        encodedBuf.get(arr)
                        out.write(arr)
                    }
                }
                if (decRes.isUnderflow) break
            }
            utf8InputPending.compact()
        }
        return out.toByteArray()
    }

    private fun handleDoLocked(
        opt: Int,
        replies: ByteArrayOutputStream,
        deferNawsToSendQueue: Boolean,
    ): Boolean {
        val supported = opt == OPT_SGA || opt == OPT_TTYPE || opt == OPT_NAWS || opt == OPT_BINARY
        if (!supported) {
            localOpt[opt] = OptState.NO
            writeCmd(replies, WONT, opt)
            return false
        }
        return when (localOpt[opt]) {
            OptState.NO -> {
                localOpt[opt] = OptState.YES
                writeCmd(replies, WILL, opt)
                if (opt == OPT_NAWS) {
                    if (deferNawsToSendQueue) true else { replies.write(encodeNawsLocked()); false }
                } else false
            }
            OptState.WANT_YES -> {
                localOpt[opt] = OptState.YES
                if (opt == OPT_NAWS) {
                    if (deferNawsToSendQueue) true else { replies.write(encodeNawsLocked()); false }
                } else false
            }
            OptState.YES -> false
        }
    }

    private fun handleDontLocked(opt: Int, replies: ByteArrayOutputStream) {
        when (localOpt[opt]) {
            OptState.NO -> Unit
            OptState.WANT_YES -> localOpt[opt] = OptState.NO
            OptState.YES -> {
                localOpt[opt] = OptState.NO
                writeCmd(replies, WONT, opt)
            }
        }
    }

    private fun handleWillLocked(opt: Int, replies: ByteArrayOutputStream) {
        val supported = opt == OPT_ECHO || opt == OPT_SGA || opt == OPT_BINARY
        if (!supported) {
            remoteOpt[opt] = OptState.NO
            writeCmd(replies, DONT, opt)
            return
        }
        when (remoteOpt[opt]) {
            OptState.NO -> {
                remoteOpt[opt] = OptState.YES
                writeCmd(replies, DO, opt)
            }
            OptState.WANT_YES -> remoteOpt[opt] = OptState.YES
            OptState.YES -> Unit
        }
    }

    private fun handleWontLocked(opt: Int, replies: ByteArrayOutputStream) {
        when (remoteOpt[opt]) {
            OptState.NO -> Unit
            OptState.WANT_YES -> remoteOpt[opt] = OptState.NO
            OptState.YES -> {
                remoteOpt[opt] = OptState.NO
                writeCmd(replies, DONT, opt)
            }
        }
    }

    private fun appendSbByteLocked(b: Int) {
        if (sbLen < sbBuf.size) {
            sbBuf[sbLen++] = b.toByte()
        } else {
            sbOverflowed = true
        }
    }

    private fun handleSubnegotiationLocked(replies: ByteArrayOutputStream) {
        if (sbLen >= 2 && (sbBuf[0].toInt() and 0xFF) == OPT_TTYPE && (sbBuf[1].toInt() and 0xFF) == TTYPE_SEND) {
            val ttypeBytes = terminalType.toByteArray(StandardCharsets.US_ASCII)
            replies.write(IAC)
            replies.write(SB)
            replies.write(OPT_TTYPE)
            replies.write(TTYPE_IS)
            for (b in ttypeBytes) {
                val v = b.toInt() and 0xFF
                replies.write(v)
                if (v == IAC) replies.write(IAC)
            }
            replies.write(IAC)
            replies.write(SE)
        }
    }

    private fun encodeNawsLocked(): ByteArray {
        val out = ByteArrayOutputStream(14)
        out.write(IAC)
        out.write(SB)
        out.write(OPT_NAWS)
        writeEscapedByte(out, (columns ushr 8) and 0xFF)
        writeEscapedByte(out, columns and 0xFF)
        writeEscapedByte(out, (rows ushr 8) and 0xFF)
        writeEscapedByte(out, rows and 0xFF)
        out.write(IAC)
        out.write(SE)
        return out.toByteArray()
    }

    private fun writeEscapedByte(out: ByteArrayOutputStream, b: Int) {
        out.write(b)
        if (b == IAC) out.write(IAC)
    }

    private fun writeCmd(out: ByteArrayOutputStream, cmd: Int, opt: Int) {
        out.write(IAC)
        out.write(cmd)
        out.write(opt)
    }

    companion object {
        const val IAC = 255
        const val DONT = 254
        const val DO = 253
        const val WONT = 252
        const val WILL = 251
        const val SB = 250
        const val SE = 240

        private const val IAC_BYTE = IAC.toByte()
        private const val DO_BYTE = DO.toByte()
        private const val WILL_BYTE = WILL.toByte()

        const val OPT_BINARY = 0
        const val OPT_ECHO = 1
        const val OPT_SGA = 3
        const val OPT_TTYPE = 24
        const val OPT_NAWS = 31

        private const val TTYPE_IS = 0
        private const val TTYPE_SEND = 1
        private const val MAX_SB_BYTES = 512

        /** Stateless RFC 854 `0xFF -> 0xFF 0xFF` escaping for raw protocol/scroll payloads. */
        fun escapeRawIac(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
            if (length <= 0) return ByteArray(0)
            val end = offset + length
            var hasIac = false
            for (i in offset until end) {
                if ((data[i].toInt() and 0xFF) == IAC) {
                    hasIac = true
                    break
                }
            }
            if (!hasIac) {
                return if (offset == 0 && length == data.size) data else data.copyOfRange(offset, end)
            }
            val out = ByteArrayOutputStream(length + 8)
            for (i in offset until end) {
                val v = data[i].toInt() and 0xFF
                out.write(v)
                if (v == IAC) out.write(IAC)
            }
            return out.toByteArray()
        }

        private fun resolveCharset(tc: TelnetCharset): Charset = when (tc) {
            TelnetCharset.UTF_8 -> StandardCharsets.UTF_8
            TelnetCharset.GB18030 -> runCatching { Charset.forName("GB18030") }
                .getOrElse { runCatching { Charset.forName("GBK") }.getOrDefault(StandardCharsets.UTF_8) }
        }

        private fun newDecoderFor(tc: TelnetCharset): CharsetDecoder =
            resolveCharset(tc).newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)

        private fun newEncoderFor(tc: TelnetCharset): CharsetEncoder =
            resolveCharset(tc).newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)

        private fun newUtf8Decoder(): CharsetDecoder =
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
    }
}
