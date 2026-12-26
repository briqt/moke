package com.briqt.moke.move

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class UnsettledTest {
    @Test fun nothingOpensUntilTheDeliveryIsInPlace() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        finishTerminalApplication()
        val opened = app.maintenance
        val incoming = File(app.noBackupFilesDir, "move-in")
        File(incoming, "files/fonts").mkdirs()
        File(incoming, "files/fonts/a.ttf").writeText("a")
        File(incoming, "READY").writeText("""{"files":["files/fonts/a.ttf"],"unreadable":[],"allowed":[],"parts":["FONTS"]}""")
        // A folder where the file has to be.
        val font = File(app.filesDir, "fonts/a.ttf").apply { mkdirs() }
        // The start of a process under the new package name that finds this.
        app.legacy = false
        app.onCreate()
        assertTrue(app.unsettled)
        assertSame("no store is touched", opened, app.maintenance)
        val main = Robolectric.buildActivity(MainActivity::class.java).create().get()
        assertTrue(main.isFinishing)
        assertEquals(UnsettledActivity::class.java.name, shadowOf(main).nextStartedActivity.component!!.className)
        Robolectric.buildActivity(UnsettledActivity::class.java).setup().pause().stop().destroy()
        assertTrue("it waits for the next start", File(incoming, "READY").isFile)
        assertTrue(font.delete())
        Delivery(app.dataDir).settle({ true }, { true })
        assertEquals("a", font.readText())
    }
}
