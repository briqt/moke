package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.CreateKind
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.sftp.KernelFiles
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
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

@Implements(KernelFiles::class, isInAndroidSdk = false)
internal class HeldShare {
    companion object {
        val accepted = CompletableDeferred<File>()
        val resume = CompletableDeferred<Unit>()
    }

    @Implementation
    suspend fun exportShared(path: String, name: String): File {
        val viewer = ApplicationProvider.getApplicationContext<MokeApplication>().viewerFiles
        val (token, copy) = checkNotNull(viewer.create(1u, 1u, CreateKind.Shared(name)))
        copy.writeText(path)
        val file = checkNotNull(viewer.accept(1u, 1u, token))
        viewer.release(1u, 1u)
        accepted.complete(file)
        withTimeout(10_000) { resume.await() }
        return file
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, HeldShare::class])
class FileShareTest {
    @Test(timeout = 30_000)
    fun leavingAfterAcceptanceDiscardsTheCopyWithoutDeliveringIt(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val controller = FilesController(app, this)
        val page = KernelFiles(Host().summary(), null, app)
        val field = FilesController::class.java.getDeclaredField("work").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val work = field.get(controller) as FilesWork<KernelFiles>
        work.attach(page)
        val viewerField = FilesController::class.java.getDeclaredField("_viewerState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val viewer = viewerField.get(controller) as MutableStateFlow<FileViewerUiState>
        val share = async(start = CoroutineStart.UNDISPATCHED) {
            controller.downloadForExternalApp("/report", "report")
        }
        try {
            withTimeout(15_000) {
                val main = shadowOf(Looper.getMainLooper())
                while (!HeldShare.accepted.isCompleted) { main.idle(); yield() }
                val file = HeldShare.accepted.await()
                assertTrue(file.exists())
                controller.close()
                assertTrue(share.isActive)
                work.attach(KernelFiles(Host().summary(), null, app))
                viewer.value = FileViewerUiState(active = true, sharingExternal = true)
                HeldShare.resume.complete(Unit)
                while (!share.isCompleted) { main.idle(); yield() }
                assertNull(share.await())
                assertTrue(viewer.value.sharingExternal)
                assertFalse(file.exists())
                assertFalse(file.parentFile!!.exists())
            }
        } finally {
            HeldShare.resume.complete(Unit)
            controller.close()
            finishTerminalApplication()
        }
    }
}
