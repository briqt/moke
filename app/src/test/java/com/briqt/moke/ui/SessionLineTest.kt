package com.briqt.moke.ui

import com.briqt.moke.terminal.SessionDirectory
import java.util.Locale
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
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

    @Test fun `a title that keeps changing is drawn once in a while and ends as it is`() = runBlocking {
        val titles = MutableStateFlow("0")
        val pauses = Channel<Unit>()
        val drawn = mutableListOf<String>()
        val list = launch { titles.paced { pauses.receive() }.collect { drawn += it } }
        yield()
        for (i in 1..9) { titles.value = "$i"; yield() }
        assertEquals("at first at once, then not before the pause is over", listOf("0"), drawn)
        withTimeout(10_000) { pauses.send(Unit); while (drawn.size < 2) yield() }
        assertEquals(listOf("0", "9"), drawn)
        list.cancel()
    }

    @Test fun `how long ago is told from the first minute on`() {
        assertEquals(null, ago(0, Locale.ENGLISH))
        assertEquals("2 minutes ago", ago(2, Locale.ENGLISH))
        assertEquals("1 hour ago", ago(119, Locale.ENGLISH))
        assertEquals("2 days ago", ago(3000, Locale.ENGLISH))
    }
}
