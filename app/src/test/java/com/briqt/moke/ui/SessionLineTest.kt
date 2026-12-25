package com.briqt.moke.ui

import com.briqt.moke.terminal.SessionDirectory
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionLineTest {
    private val api = SessionDirectory("/srv/api", "target", "web-01")

    private fun line(
        title: String = "vim", header: String? = null, directory: SessionDirectory? = api, status: String? = null, protocol: String? = null,
    ) = sessionLine("web-01", title, header, directory, status, protocol)

    @Test fun `without a header the host comes first`() {
        assertEquals("web-01 · /srv/api", line())
        assertEquals("web-01 · Bell", line(status = "Bell"))
        assertEquals("web-01 · Disconnected · mosh", line(directory = null, status = "Disconnected", protocol = "mosh"))
    }

    @Test fun `under its host a row says only the rest`() {
        assertEquals("/srv/api", line(header = "web-01"))
        assertEquals("Bell · mosh", line(header = "web-01", status = "Bell", protocol = "mosh"))
        assertEquals(null, line(header = "web-01", directory = null))
    }

    @Test fun `under its directory a row still names the host`() {
        assertEquals("web-01", line(header = "web-01 /srv/api"))
        assertEquals("web-01 · Ended", line(header = "web-01 /srv/api", status = "Ended"))
    }

    @Test fun `what the title says is not said again`() {
        assertEquals("Telnet", line(title = "web-01", directory = null, protocol = "Telnet"))
        assertEquals("/srv/api", line(title = "web-01"))
        assertEquals("mosh", line(title = "web-01 /srv/api", protocol = "mosh"))
        assertEquals("web-01", line(title = "inner /work", directory = SessionDirectory("/work", "report", "inner")))
    }
}
