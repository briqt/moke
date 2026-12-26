package com.briqt.moke.move

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.StructPollfd
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.BuildConfig
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import java.io.OutputStream
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemClock

/** The environment of the tests cannot wait for a file. There is always something to read in these. */
@Implements(Os::class)
internal class NeverWaits {
    companion object {
        @Suppress("unused", "UNUSED_PARAMETER")
        @JvmStatic @Implementation fun poll(files: Array<StructPollfd>, timeoutMs: Int): Int = files.size
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, NeverWaits::class])
class MoverTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val packages = shadowOf(app.packageManager)

    /** These are the runs of the app under the new package name. */
    @Before fun newName() { app.legacy = false }
    @After fun finishApplication() = finishTerminalApplication()

    /** The other app, with one host and nothing else. Installed anew each time one is made. */
    private inner class OtherApp(private val host: String, private val unreadable: Set<Part> = emptySet()) : ContentProvider(), Identities {
        val movedOut = MovedOut(File(temporary.newFolder(), "moved-out"), Changes()) {}
        /** What happens before and after an answer is made. */
        var before: () -> Unit = {}
        var after: () -> Unit = {}
        var comparing: () -> Unit = {}
        var read = 0
        val leaving get() = movedOut.state.value

        init {
            val signed = arrayOf(Signature("00"))
            @Suppress("DEPRECATION")
            packages.getInternalMutablePackageInfo(app.packageName).signatures = signed
            val name = BuildConfig.OTHER_PACKAGE
            @Suppress("DEPRECATION")
            packages.installPackage(PackageInfo().apply {
                packageName = name
                signatures = signed
                providers = arrayOf(ProviderInfo().also { it.packageName = name; it.name = "Other"; it.authority = Exchange.authority(name) })
            })
            ShadowContentResolver.registerProviderInternal(Exchange.authority(name), this)
        }

        private fun pack(out: OutputStream) = with(Packing(out)) {
            put(Part.HOSTS.name, """[{"id":"$host"}]""".toByteArray())
            end(unreadable, emptySet())
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            read++
            val parcel = temporary.newFile().also { file -> file.outputStream().use { pack(it) } }
            return ParcelFileDescriptor.open(parcel, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle = runBlocking {
            before()
            val answer = if (method == Exchange.ARRIVED) { if (movedOut.arrived(arg!!)) Exchange.DONE else Exchange.CHANGED } else {
                val inTime = { SystemClock.elapsedRealtime() < extras!!.getLong(Exchange.UNTIL) }
                movedOut.leave(this@OtherApp, extras!!.getString(Exchange.ID)!!, arg!!, inTime, { true }) { comparing(); pack(Nowhere).sum }
            }
            after()
            Bundle().apply { putString(Exchange.ANSWER, answer) }
        }

        override suspend fun giveAway() = true
        override fun keep() = Unit
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    /** One run of this app. */
    private inner class Run {
        private val scope = CoroutineScope(SupervisorJob())
        val mover = Mover(app, scope)
        suspend fun does(step: Mover.() -> Unit) = apply {
            mover.step()
            while (scope.coroutineContext.job.children.any { it.isActive }) {
                shadowOf(app.mainLooper).idle()
                yield()
            }
        }
        /** Whether the other app goes when the user asks for it. */
        suspend fun goes(): Boolean {
            var gone = false
            does { ifAllHere { gone = true } }
            return gone
        }
        val offered get() = mover.offered.value
        val allHere get() = mover.allHere.value
        suspend fun take() = does { take(replace = true) }.mover.state.value
        /** Everything arrived, and the next one has it in place. The stores are open here, so only that is noted. */
        suspend fun next(): Run {
            assertEquals(Mover.State.Arrived, mover.state.value)
            assertTrue(File(app.noBackupFilesDir, "move-in/READY").renameTo(File(app.noBackupFilesDir, "moved-in")))
            return Run().does { begin() }
        }
    }

    @Test(timeout = 60_000) fun whatArrivedEarlierDoesNotStandForWhatIsHandedOverNow(): Unit = runBlocking {
        app.maintenance?.join()
        val first = OtherApp("first")
        val run = Run()
        assertEquals(Mover.State.Arrived, run.take())
        assertEquals(Leaving.HANDED_OVER, first.leaving)
        var here = run.next()
        assertEquals(Leaving.ARRIVED, first.leaving)
        assertEquals(true, here.allHere)
        assertTrue(here.goes())
        assertFalse(here.does { sent(); resultSeen() }.offered)
        assertTrue("the user may want to once more", here.does { offer() }.offered)

        // Installed anew, with something else.
        val second = OtherApp("second")
        assertEquals("told already, so nobody is asked", null, Run().does { begin() }.allHere)
        assertEquals(false, Run().does { look() }.allHere)
        assertFalse("it has something else", here.goes())
        assertEquals("so this one learns of it as well", false, here.allHere)
        // Nobody answers before it is noted, and then not after that either.
        second.before = { throw IllegalStateException() }
        assertEquals(Mover.State.Failed(Mover.Failure.CHANGING), Run().take())
        assertEquals(Leaving.NOT, second.leaving)
        second.before = {}
        second.after = { throw IllegalStateException() }
        assertEquals(Mover.State.Failed(Mover.Failure.CHANGING), Run().take())
        assertEquals(Leaving.HANDED_OVER, second.leaving)
        second.after = {}
        here = Run().does { begin(); sent() }
        assertTrue("there is something to take", here.offered)
        assertEquals(false, here.allHere)
        assertEquals(Leaving.HANDED_OVER, second.leaving)
        val before = here.mover.moved!!.id

        assertEquals(Mover.State.Arrived, here.take())
        here = here.next()
        assertEquals(Leaving.ARRIVED, second.leaving)
        assertEquals(true, here.allHere)
        assertNotEquals(before, here.mover.moved!!.id)
    }

    @Test(timeout = 60_000) fun anAnswerThatGotLostOrCameTooLateIsAskedForByItsParcel(): Unit = runBlocking {
        app.maintenance?.join()
        val other = OtherApp("first")
        // Longer than anyone waits.
        other.comparing = { ShadowSystemClock.advanceBy(Duration.ofHours(1)) }
        val run = Run()
        assertEquals(Mover.State.Failed(Mover.Failure.CHANGING), run.take())
        assertEquals(1, other.read)
        assertEquals("used as before", Leaving.NOT, other.leaving)
        assertTrue(app.changes.open)
        other.comparing = {}
        var lost = false
        other.after = { if (!lost) { lost = true; throw IllegalStateException() } }
        assertEquals(Mover.State.Arrived, run.take())
        assertTrue(lost)
        assertEquals("not read once more", 2, other.read)
        assertEquals(Leaving.HANDED_OVER, other.leaving)
    }

    @Test(timeout = 60_000) fun anAppWithAPartThatIsNotHereDoesNotGo(): Unit = runBlocking {
        app.maintenance?.join()
        val other = OtherApp("first", unreadable = setOf(Part.KEYS))
        val here = Run().apply { take() }.next()
        assertEquals(Leaving.ARRIVED, other.leaving)
        assertFalse("the keys are only there", here.goes())
        assertEquals(false, here.allHere)
    }

    @Test(timeout = 30_000) fun aWriteThatIsNotSettledStopsTheMoveAndNothingElse(): Unit = runBlocking {
        app.maintenance?.join()
        val stuck = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val disk = launch(Dispatchers.IO) {
            app.legacyBlobs.stores.getValue(Block.HOSTS).updateData { stuck.complete(Unit); go.await(); it }
        }
        stuck.await()
        // Whoever saved this does not wait for it any more.
        launch(Dispatchers.IO, UNDISPATCHED) { app.kernelStores.putHost(Host(id = "h1", label = "first", host = "h", username = "u"), false) }.cancelAndJoin()
        app.mover.take(replace = true)
        assertEquals(Mover.State.Failed(Mover.Failure.CHANGING), app.mover.state.first { it is Mover.State.Failed })
        assertTrue(app.changes.open)
        go.complete(Unit)
        disk.join()
        // Answered once it is known what became of the write.
        app.kernelStores.view(Block.HOSTS, wait = true)
        val second = Host(id = "h2", label = "second", host = "h", username = "u")
        assertEquals(StoreResult.Saved(second), app.kernelStores.putHost(second, false))
        assertTrue(app.kernelStores.settled())
    }

    @Test fun onlyAnAppThatLeftNothingBehindIsGone() {
        assertTrue(app.otherAppGone())
        OtherApp("first")
        assertTrue(app.otherAppInstalled())
        assertFalse(app.otherAppGone())
        // Its data is still there, as with one that is archived.
        packages.deletePackage(BuildConfig.OTHER_PACKAGE)
        assertFalse(app.otherAppInstalled())
        assertFalse(app.otherAppGone())
    }
}
