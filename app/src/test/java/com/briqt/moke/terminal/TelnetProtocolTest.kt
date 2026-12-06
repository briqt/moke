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
        TelnetEngine(initialColumns = 120, initialRows = 40).use { engine ->
            val greeting = engine.buildInitialGreeting()
            assertEquals(15, greeting.size)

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

            val expectedReply = byteArrayOf(
                TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), TelnetEngine.OPT_NAWS.toByte(),
                0x00, 120.toByte(), 0x00, 40.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.SE.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.WONT.toByte(), TelnetEngine.OPT_ECHO.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.DONT.toByte(), 99.toByte(),
            )
            assertArrayEquals(expectedReply, chunk1.wireReply)

            val duplicate = byteArrayOf(
                TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_TTYPE.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), TelnetEngine.OPT_ECHO.toByte(),
            )
            val chunk2 = engine.processInbound(duplicate)
            assertEquals(0, chunk2.wireReply.size)
        }
    }

    @Test
    fun `ttype subnegotiation and naws 255 byte escaping`() {
        TelnetEngine(initialColumns = 80, initialRows = 24).use { engine ->
            engine.buildInitialGreeting()
            engine.processInbound(
                byteArrayOf(
                    TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_TTYPE.toByte(),
                    TelnetEngine.IAC.toByte(), TelnetEngine.DO.toByte(), TelnetEngine.OPT_NAWS.toByte(),
                )
            )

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
    }

    @Test
    fun `gb18030 streaming inbound decodes 1-byte split packets without mojibake`() {
        val gb = Charset.forName("GB18030")
        TelnetEngine(initialCharset = TelnetCharset.GB18030).use { engine ->
            val banner = "<SW-Core> 核心交换机端口状态：正常 (Uplink 10GE)\r\n"
            val rawGb = banner.toByteArray(gb)

            val decodedUtf8 = ByteArrayOutputStream()
            for ((idx, b) in rawGb.withIndex()) {
                val c1 = engine.processInbound(byteArrayOf(b))
                decodedUtf8.write(c1.terminalUtf8)
                if (idx == 9) {
                    val cNop = engine.processInbound(byteArrayOf(0xFF.toByte(), 0xF1.toByte()))
                    decodedUtf8.write(cNop.terminalUtf8)
                }
            }
            assertEquals(banner, decodedUtf8.toString(StandardCharsets.UTF_8.name()))
        }
    }

    @Test
    fun `outbound nvt crlf normalization backspace mapping and gb18030 encoding`() {
        val gb = Charset.forName("GB18030")
        TelnetEngine(
            initialCharset = TelnetCharset.GB18030,
            initialBackspace = TelnetBackspace.CTRL_H,
        ).use { engine ->
            val inputUtf8 = "description 汇聚上联\u007F\rdisplay cur\r\n".toByteArray(StandardCharsets.UTF_8)
            val wire = engine.encodeOutbound(inputUtf8)
            val expected = "description 汇聚上联\u0008\r\ndisplay cur\r\n".toByteArray(gb)
            assertArrayEquals(expected, wire)

            engine.setCharset(TelnetCharset.UTF_8)
            val rawWithIac = byteArrayOf(0x41, 0xFF.toByte(), 0x42)
            val escaped = engine.encodeOutbound(rawWithIac)
            assertTrue(escaped.contentEquals(byteArrayOf(0x41, 0xFF.toByte(), 0xFF.toByte(), 0x42)))

            val partCr = engine.encodeOutbound(byteArrayOf(0x0D))
            val partLf = engine.encodeOutbound(byteArrayOf(0x0A, 'x'.code.toByte()))
            assertArrayEquals(byteArrayOf(0x0D, 0x0A), partCr)
            assertArrayEquals(byteArrayOf('x'.code.toByte()), partLf)

            val rawScroll = byteArrayOf(0x1B, '['.code.toByte(), 'M'.code.toByte(), 0x60, 0x7F, 0xFF.toByte())
            assertArrayEquals(
                byteArrayOf(0x1B, '['.code.toByte(), 'M'.code.toByte(), 0x60, 0x7F, 0xFF.toByte(), 0xFF.toByte()),
                TelnetEngine.escapeRawIac(rawScroll),
            )
        }
    }

    @Test
    fun `malformed command inside subnegotiation and deferred naws stay synchronized`() {
        TelnetEngine(initialColumns = 100, initialRows = 30).use { engine ->
            engine.buildInitialGreeting()

            val malformed = byteArrayOf(
                TelnetEngine.IAC.toByte(), TelnetEngine.SB.toByte(), 99.toByte(), 'x'.code.toByte(),
                TelnetEngine.IAC.toByte(), TelnetEngine.WILL.toByte(), TelnetEngine.OPT_ECHO.toByte(),
                'O'.code.toByte(), 'K'.code.toByte(),
            )
            val c1 = engine.processInbound(malformed)
            assertEquals("OK", String(c1.terminalUtf8, StandardCharsets.UTF_8))
            assertEquals(0, c1.wireReply.size)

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

    @Test
    fun `four-byte gb18030 split streaming and deterministic close safety`() {
        val gb = Charset.forName("GB18030")
        val engine = TelnetEngine(initialCharset = TelnetCharset.GB18030)
        val text = "机房核心 🚀 正常\r\n"

        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        val outWire = ByteArrayOutputStream()
        for (b in utf8) {
            outWire.write(engine.encodeOutbound(byteArrayOf(b)))
        }
        assertArrayEquals(text.toByteArray(gb), outWire.toByteArray())

        engine.close()
        engine.close() // idempotent
        assertEquals(0, engine.buildInitialGreeting().size)
        assertEquals(0, engine.encodeOutbound(utf8).size)
        assertEquals(0, engine.updateWindowSize(100, 40).size)
        assertEquals(0, engine.encodeCurrentNawsIfEnabled().size)
        val postCloseChunk = engine.processInbound(byteArrayOf(0x41, 0x42))
        assertEquals(0, postCloseChunk.terminalUtf8.size)
        assertEquals(0, postCloseChunk.wireReply.size)
        engine.setCharset(TelnetCharset.UTF_8)
        engine.setBackspace(TelnetBackspace.CTRL_H)
    }
}
