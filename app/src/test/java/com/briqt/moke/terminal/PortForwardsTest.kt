package com.briqt.moke.terminal

import com.briqt.moke.data.Host
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortForwardsTest {

    @Test
    fun `parse ports - separators, dedupe, order`() {
        val p = PortForwards.parsePorts("5173, 8080  3000，5173\n9229")
        assertEquals(listOf(5173, 8080, 3000, 9229), p.ports)
        assertEquals(emptyList<String>(), p.invalid)
    }

    @Test
    fun `parse ports - invalid tokens are reported, not dropped silently`() {
        val p = PortForwards.parsePorts("5173, abc, 0, 70000, 8080")
        assertEquals(listOf(5173, 8080), p.ports)
        assertEquals(listOf("abc", "0", "70000"), p.invalid)
        assertEquals(PortForwards.Parsed(emptyList(), emptyList()), PortForwards.parsePorts("  "))
    }

    @Test
    fun `parse local URLs without discarding explicit addresses`() {
        assertEquals(PortForwards.Target(8000, "127.0.0.1"), PortForwards.targetOf("http://127.0.0.1:8000/api?x=1"))
        assertEquals(PortForwards.Target(8000, "::1"), PortForwards.targetOf("http://[::1]:8000/"))
        assertEquals(PortForwards.Target(8000), PortForwards.targetOf("http://localhost:8000/"))
        assertEquals(PortForwards.Target(3000), PortForwards.targetOf("http://0.0.0.0:3000"))
        assertEquals(PortForwards.Target(80), PortForwards.targetOf("HTTP://LOCALHOST"))
        assertEquals(PortForwards.Target(443, "::1"), PortForwards.targetOf("https://[::1]?q"))
        assertNull(PortForwards.targetOf("http://localhost:/"))
        assertNull(PortForwards.targetOf("https://[::1]:/"))
        assertEquals("[::1]:8000", PortForwards.Target(8000, "::1").address)
    }

    @Test
    fun `reject nonlocal and malformed targets without guessing a port`() {
        for (url in listOf(
            "https://example.com:8080/", "http://localhost.example.com/", "ftp://localhost:8000/",
            "http://localhost:99999/", "http://localhost:0/", "http://localhost:abc/", "http://[::1]::/",
            "http://localhost:+80/", "http://localhost:80@example.com/", "http://[::1]8000/", "http://[::1",
        )) {
            assertNull(url, PortForwards.targetOf(url))
        }
    }

    @Test
    fun `rewrite keeps scheme, path, query and fragment`() {
        assertEquals("http://127.0.0.1:41234/app?x=1#top", PortForwards.rewriteToLocal("http://localhost:5173/app?x=1#top", 41234))
        assertEquals("http://127.0.0.1:41234", PortForwards.rewriteToLocal("http://localhost:5173", 41234))
        assertEquals("http://127.0.0.1:41234/", PortForwards.rewriteToLocal("http://[::1]:8000/", 41234))
        assertEquals("https://127.0.0.1:41234/?q", PortForwards.rewriteToLocal("https://127.0.0.1:8443/?q", 41234))
    }

    @Test
    fun `host forwardPorts survives json round trip and defaults to empty for old data`() {
        val h = Host(host = "a", username = "u", forwardPorts = "5173, 8080")
        assertEquals("5173, 8080", Host.fromJson(h.toJson()).forwardPorts)
        val old = JSONObject().put("id", "x").put("host", "a").put("username", "u")
        assertEquals("", Host.fromJson(old).forwardPorts)
    }
}
