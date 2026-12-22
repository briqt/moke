package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.CreateKind
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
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
import org.robolectric.shadow.api.Shadow

@Implements(KernelFiles::class, isInAndroidSdk = false)
internal class HeldShare {
    var root = 1uL
    val accepted = CompletableDeferred<File>()
    val resume = CompletableDeferred<Unit>()
    private var nextRead = 0uL

    @Implementation
    suspend fun inspectAndRead(
        path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?,
    ): RemoteFileContent = RemoteFileContent.Binary(
        RemoteFileSnapshot(path, path.substringAfterLast('/'), 1, 1, false, false, 0, ""),
    )

    @Implementation
    suspend fun exportShared(path: String, name: String): File {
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
    fun refreshingDuringShareDiscardsTheOldCopyAndAllowsAnotherShare() = checkShare(refresh = true)

    private fun checkShare(refresh: Boolean): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val controller = FilesController(app, this)
        val page = KernelFiles(Host().summary(), null, app)
        val field = FilesController::class.java.getDeclaredField("work").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val work = field.get(controller) as FilesWork<KernelFiles>
        work.attach(page)
        val held = Shadow.extract<HeldShare>(page)
        val viewer = controller.viewerState
        var replacement: HeldShare? = null
        val main = shadowOf(Looper.getMainLooper())
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
            while (!ready()) { main.idle(); yield() }
        }
        fun share() = async(start = CoroutineStart.UNDISPATCHED) {
            controller.downloadForExternalApp("/report", "report", null)
        }
        try {
            controller.openViewerPath("/report", "report", null)
            until { viewer.value.content != null }
            val first = share()
            until { held.accepted.isCompleted }
            val file = held.accepted.await()
            assertTrue(file.exists())
            assertTrue(viewer.value.sharingExternal)
            val overlapping = if (refresh) {
                controller.refreshViewer()
                assertTrue(viewer.value.refreshing)
                null
            } else {
                controller.close()
                val nextPage = KernelFiles(Host().summary(), null, app)
                work.attach(nextPage)
                val next = Shadow.extract<HeldShare>(nextPage)
                next.root = 2u
                replacement = next
                controller.openViewerPath("/report", "report", null)
                until { viewer.value.content != null }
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
