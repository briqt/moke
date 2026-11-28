package com.briqt.moke.terminal

import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class TelnetProtocolTest {

    @Test
    fun `proactive greeting and RFC 1143 acknowledgements never loop`() {
        val engine = TelnetEngine(initialColumns = 120, initialRows = 40)
        val greeting = engine.buildInitialGreeting()
        assertEquals(15, greeting.size)

        // Server acknowledges our proactive WILL/DO with DO TTYPE, DO NAWS, WILL SGA, WILL ECHO,
        // and asks DO ECHO (which a client must refuse with WONT ECHO) and WILL 99 (refused with DONT 99).
        val serverHandshake = byteArrayOf(
            TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_TTYPE.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_NAWS.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), TelnetEngine.OPT_SGA.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), TelnetEngine.OPT_ECHO.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_ECHO.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), 99.toByte(),
        )
        val chunk1 = engine.processInbound(serverHandshake)
        assertEquals(0, chunk1.terminalUtf8.size)

        // Expect ONLY: initial NAWS SB (9 bytes: FF FA 1F 00 78 00 28 FF F0) + WONT ECHO (3) + DONT 99 (3) = 15 bytes!
        // Notice NO duplicate WILL TTYPE / WILL NAWS / DO SGA / DO ECHO were emitted!
        val expectedReply = byteArrayOf(
            TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), TelnetEngine.OPT_NAWS.toByte(),
            0x00, 120.toByte(), 0x00, 40.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.SE.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.WONT.toByte(), TelnetEngine.OPT_ECHO.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.DONT.toByte(), 99.toByte(),
        )
        assertArrayEquals(expectedReply, chunk1.wireReply)

        // Repeating the exact same DO TTYPE / WILL ECHO from a buggy firmware produces 0 reply bytes!
        val duplicate = byteArrayOf(
            TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_TTYPE.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), TelnetEngine.OPT_ECHO.toByte(),
        )
        val chunk2 = engine.processInbound(duplicate)
        assertEquals(0, chunk2.wireReply.size)
    }

    @Test
    fun `ttype subnegotiation and naws 255 byte escaping`() {
        val engine = TelnetEngine(initialColumns = 80, initialRows = 24)
        engine.buildInitialGreeting()
        engine.processInbound(
            byteArrayOf(
                TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_TTYPE.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_NAWS.toByte(),
            )
        )

        // TTYPE SEND split across two packets
        val sbPart1 = byteArrayOf(TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), TelnetEngine.OPT_TTYPE.toByte())
        val sbPart2 = byteArrayOf(1, TelnetEngine.IAC.toByte(), TelnetEngine.SE.toByte())
        assertEquals(0, engine.processInbound(sbPart1).wireReply.size)
        val reply = engine.processInbound(sbPart2).wireReply
        val expectedTtype = ByteArrayOutputStream().apply {
            write(byteArrayOf(TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), TelnetEngine.OPT_TTYPE.toByte(), 0))
            write("xterm-256color".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(TelnetEngine.IAC.toByte(), TelnetEngine.SE.toByte()))
        }.toByteArray()
        assertArrayEquals(expectedTtype, reply)

        // NAWS with width = 255 must escape 0xFF -> 0xFF 0xFF
        val naws255 = engine.updateWindowSize(255, 50)
        assertArrayEquals(
            byteArrayOf(
                TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), TelnetEngine.OPT_NAWS.toByte(),
                0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 50.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.SE.toByte(),
            ),
            naws255,
        )
    }

    @Test
    fun `gb18030 streaming inbound decodes 1-byte split packets without mojibake`() {
        val gb = Charset.forName("GB18030")
        val engine = TelnetEngine(initialCharset = TelnetCharset.GB18030)
        val banner = "<SW-Core> 核心交换机端口状态：正常 (Uplink 10GE)\r\n"
        val rawGb = banner.toByteArray(gb)

        // Feed 1 byte at a time, interleaving an IAC NOP mid-character!
        val decodedUtf8 = ByteArrayOutputStream()
        for ((idx, b) in rawGb.withIndex()) {
            val c1 = engine.processInbound(byteArrayOf(b))
            decodedUtf8.write(c1.terminalUtf8)
            if (idx == 9) {
                // Inject IAC NOP (0xFF 0xF1) right in the middle of a multi-byte Chinese char!
                val cNop = engine.processInbound(byteArrayOf(0xFF.toByte(), 0xF1.toByte()))
                decodedUtf8.write(cNop.terminalUtf8)
            }
        }
        assertEquals(banner, decodedUtf8.toString(StandardCharsets.UTF_8.name()))
    }

    @Test
    fun `outbound nvt crlf normalization backspace mapping and gb18030 encoding`() {
        val gb = Charset.forName("GB18030")
        val engine = TelnetEngine(
            initialCharset = TelnetCharset.GB18030,
            initialBackspace = TelnetBackspace.CTRL_H,
        )

        // Bare \r -> \r\n, existing \r\n stays \r\n, 0x7F -> 0x08, Chinese -> GB18030
        val inputUtf8 = "description 汇聚上联\u007F\rdisplay cur\r\n".toByteArray(StandardCharsets.UTF_8)
        val wire = engine.encodeOutbound(inputUtf8)
        val expected = "description 汇聚上联\u0008\r\ndisplay cur\r\n".toByteArray(gb)
        assertArrayEquals(expected, wire)

        // Verify 0xFF data byte in UTF-8/raw mode is doubled to 0xFF 0xFF
        engine.setCharset(TelnetCharset.UTF_8)
        val rawWithIac = byteArrayOf(0x41, 0xFF.toByte(), 0x42)
        val escaped = engine.encodeOutbound(rawWithIac)
        assertTrue(escaped.contentEquals(byteArrayOf(0x41, 0xFF.toByte(), 0xFF.toByte(), 0x42)))

        // Split \r\n across two encodeOutbound calls must emit a single \r\n, not \r\n\n
        val partCr = engine.encodeOutbound(byteArrayOf(0x0D))
        val partLf = engine.encodeOutbound(byteArrayOf(0x0A, 'x'.code.toByte()))
        assertArrayEquals(byteArrayOf(0x0D, 0x0A), partCr)
        assertArrayEquals(byteArrayOf('x'.code.toByte()), partLf)

        // Stateless scroll IAC escaping preserves 0x7F and bare 0x0D while doubling 0xFF
        val rawScroll = byteArrayOf(0x1B, '['.code.toByte(), 'M'.code.toByte(), 0x60, 0x7F, 0xFF.toByte())
        assertArrayEquals(
            byteArrayOf(0x1B, '['.code.toByte(), 'M'.code.toByte(), 0x60, 0x7F, 0xFF.toByte(), 0xFF.toByte()),
            TelnetEngine.escapeRawIac(rawScroll),
        )
    }

    @Test
    fun `malformed command inside subnegotiation and deferred naws stay synchronized`() {
        val engine = TelnetEngine(initialColumns = 100, initialRows = 30)
        engine.buildInitialGreeting()

        // Malformed SB terminated by IAC WILL ECHO (without IAC SE) must negotiate ECHO without leaking option byte
        val malformed = byteArrayOf(
            TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), 99.toByte(), 'x'.code.toByte(),
            TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), TelnetEngine.OPT_ECHO.toByte(),
            'O'.code.toByte(), 'K'.code.toByte(),
        )
        val c1 = engine.processInbound(malformed)
        assertEquals("OK", String(c1.terminalUtf8, StandardCharsets.UTF_8))
        assertEquals(0, c1.wireReply.size)

        // Deferred NAWS lets send queue serialize the freshest dimensions
        val doNaws = byteArrayOf(
            TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_NAWS.toByte(),
        )
        val c2 = engine.processInbound(doNaws, deferNawsToSendQueue = true)
        assertTrue(c2.nawsRequested)
        assertEquals(0, c2.wireReply.size)
        engine.updateWindowSize(132, 43)
        assertArrayEquals(
            byteArrayOf(
                TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), TelnetEngine.OPT_NAWS.toByte(),
                0x00, 132.toByte(), 0x00, 43.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.SE.toByte(),
            ),
            engine.encodeCurrentNawsIfEnabled(),
        )
    }
}
