package com.briqt.moke.ui

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.CreateKind
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.RemoteListing
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@Implements(KernelFiles::class, isInAndroidSdk = false)
internal class HeldShare {
    var root = 1uL
    val accepted = CompletableDeferred<File>()
    val resume = CompletableDeferred<Unit>()
    private var nextRead = 0uL
    @RealObject private lateinit var page: KernelFiles
    private val origin get() = FileOrigin(ReflectionHelpers.getField(page, "target"), HostKeys("SHA256:first", null))

    @Implementation suspend fun ensureConnected() = Unit
    @Implementation suspend fun homePath() = "/"
    @Implementation suspend fun list(path: String) = RemoteListing(emptyList(), origin)

    @Implementation
    suspend fun inspectAndRead(
        path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?,
    ): RemoteFileContent = RemoteFileContent.Binary(
        RemoteFileSnapshot(path, path.substringAfterLast('/'), 1, 1, false, false, 0, "", origin = origin),
    )

    @Implementation
    suspend fun exportShared(path: String, name: String, server: HostKeys): File {
        assertEquals(origin.server, server)
        val viewer = ApplicationProvider.getApplicationContext<MokeApplication>().viewerFiles
        val read = ++nextRead
        val (token, copy) = checkNotNull(viewer.create(root, read, CreateKind.Shared(name)))
        copy.writeText(path)
        val file = checkNotNull(viewer.accept(root, read, token))
        viewer.release(root, read)
        accepted.complete(file)
        withTimeout(10_000) { resume.await() }
        return file
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, HeldShare::class])
class FileShareTest {
    @Test(timeout = 30_000)
    fun leavingAfterAcceptanceDiscardsTheCopyWithoutDeliveringIt() = checkShare(refresh = false)

    @Test(timeout = 30_000)
    fun aCopyThatNoApplicationCanTakeIsDeletedAtOnce(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        fun copy() = checkNotNull(app.viewerFiles.create(9u, 1u, CreateKind.Shared("report"))).second.apply { writeText("report") }
        try {
            val taken = copy()
            openReadOnlyExternalFile(object : ContextWrapper(app) {
                override fun startActivity(intent: Intent) = Unit
            }, taken, "report")
            val refused = copy()
            openReadOnlyExternalFile(object : ContextWrapper(app) {
                override fun startActivity(intent: Intent) = throw ActivityNotFoundException()
            }, refused, "report")
            withTimeout(10_000) { while (refused.exists()) yield() }
            assertTrue(taken.exists())
        } finally { finishTerminalApplication() }
    }

    @Test(timeout = 30_000)
    fun refreshingDuringShareDiscardsTheOldCopyAndAllowsAnotherShare() = checkShare(refresh = true)

    private fun checkShare(refresh: Boolean): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val controller = FilesController(app, this)
        val work = ReflectionHelpers.getField<FilesWork<KernelFiles>>(controller, "work")
        val viewer = controller.viewerState
        var replacement: HeldShare? = null
        val main = shadowOf(Looper.getMainLooper())
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
            while (!ready()) { main.idle(); yield() }
        }
        fun share() = async(start = CoroutineStart.UNDISPATCHED) {
            controller.downloadForExternalApp("/report", "report", viewer.value.content?.origin)
        }
        /** A page with the report open. */
        suspend fun opened(): HeldShare {
            controller.open(FilesConfig(Host().summary()))
            until { controller.state.value.path.isNotEmpty() }
            controller.openDocument("/report", "report", controller.state.value.origin?.let { FileOrigin(it.target) })
            until { viewer.value.content != null }
            return Shadow.extract(checkNotNull(work.snapshot()).page.connection)
        }
        val held = opened()
        try {
            val first = share()
            until { held.accepted.isCompleted }
            val file = held.accepted.await()
            assertTrue(file.exists())
            assertTrue(viewer.value.sharingExternal)
            val overlapping = if (refresh) {
                controller.refreshViewer()
                null
            } else {
                controller.close()
                val next = opened()
                next.root = 2u
                replacement = next
                val sharing = share()
                until { next.accepted.isCompleted }
                sharing
            }
            assertTrue(first.isActive)
            held.resume.complete(Unit)
            until { first.isCompleted && !viewer.value.refreshing }
            assertNull(first.await())
            assertFalse(file.exists())
            assertFalse(file.parentFile!!.exists())
            assertEquals("", viewer.value.error)
            assertEquals("", viewer.value.saveError)
            val stillSharing = viewer.value.sharingExternal
            replacement?.resume?.complete(Unit)
            val next = overlapping ?: share()
            until { next.isCompleted }
            assertEquals(!refresh, stillSharing)
            assertTrue(checkNotNull(next.await()).exists())
            assertFalse(viewer.value.sharingExternal)
        } finally {
            held.resume.complete(Unit)
            replacement?.resume?.complete(Unit)
            controller.close()
            finishTerminalApplication()
        }
    }
}
