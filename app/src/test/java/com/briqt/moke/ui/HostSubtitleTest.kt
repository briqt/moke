package com.briqt.moke.ui

import androidx.compose.ui.graphics.Color
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.summary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostSubtitleTest {

    @Test fun `actionable or loading status precedes address and keeps its style`() {
        val host = Host(host = "198.51.100.21", port = 2200, username = "walkuser", group = "Prod", useMosh = true).summary()
        val status = BadgeSpec("Key not selected", Color.Red)

        val subtitle = hostSubtitle(host, showGroup = true, status = status)

        assertEquals("Key not selected · walkuser@198.51.100.21:2200 · Prod · mosh", subtitle.text)
        val span = subtitle.spanStyles.single()
        assertEquals(0, span.start)
        assertEquals(status.text.length, span.end)
        assertEquals(Color.Red, span.item.color)
    }

    @Test fun `normal network name stays after address, group, and protocol`() {
        val host = Host(host = "10.0.0.1", port = 22, username = "dev", group = "Work", useMosh = true).summary()

        val subtitle = hostSubtitle(host, showGroup = true, network = "office-vpn")

        assertEquals("dev@10.0.0.1 · Work · mosh · office-vpn", subtitle.text)
        assertTrue(subtitle.spanStyles.isEmpty())
    }

    @Test fun `without status or network the subtitle shows address, optional group, and non-default protocol`() {
        val ssh = Host(host = "10.0.0.1", port = 22, username = "dev", group = "Work").summary()
        assertEquals("dev@10.0.0.1 · Work", hostSubtitle(ssh, showGroup = true).text)
        assertEquals("dev@10.0.0.1", hostSubtitle(ssh, showGroup = false).text)

        val telnet = Host(hostProtocol = HostProtocol.TELNET, host = "10.0.0.2", port = 23, username = "ignored").summary()
        assertEquals("10.0.0.2 · Telnet", hostSubtitle(telnet, showGroup = true).text)

        val telnetCustom = Host(hostProtocol = HostProtocol.TELNET, host = "10.0.0.2", port = 2323).summary()
        assertEquals("10.0.0.2:2323 · Telnet", hostSubtitle(telnetCustom, showGroup = true).text)
    }
}
