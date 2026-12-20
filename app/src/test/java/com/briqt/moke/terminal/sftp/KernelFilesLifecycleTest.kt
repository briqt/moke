package com.briqt.moke.terminal.sftp

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.ui.FilesController
import com.briqt.moke.ui.FilesWork
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** File pages against the real kernel, without a server: a first job admits the root and then fails to dial. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class KernelFilesLifecycleTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val host = Host(id = "offline", host = "127.0.0.1", port = 1, username = "u", password = "p").summary()
    private val pages = mutableListOf<KernelFiles>()

    @After fun finish() {
        runBlocking { retire(*pages.toTypedArray()) }
        finishTerminalApplication()
    }

    private fun page() = KernelFiles(host, null, app).also { pages += it }

    /** Whether the page's root was admitted: a full quota refuses it before any dial. */
    private suspend fun admits(page: KernelFiles): Boolean {
        val failure = runCatching { page.ensureConnected() }.exceptionOrNull()
        return failure?.message != app.localized(R.string.sftp_operation_failed)
    }

    private suspend fun retire(vararg retired: KernelFiles) = withTimeout(20_000) {
        retired.forEach { it.close() }
        retired.forEach { it.retired.await() }
    }

    @Test(timeout = 60_000)
    fun aPageRefusedForAFullQuotaIsAdmittedOnceASeatFrees(): Unit = runBlocking {
        val full = List(4) { page() }
        full.forEach { assertTrue(admits(it)) }
        val waiting = page()
        assertFalse(admits(waiting))
        retire(full[0])
        // The same page tries again with an attempt of its own, which no earlier refusal retired.
        assertTrue(admits(waiting))
        assertFalse(waiting.authenticationOwner.isCancelled)
    }

    @Test(timeout = 60_000)
    fun aControllerWhoseScopeIsGoneStillGivesAnIdlePageBack(): Unit = runBlocking {
        val gone = CoroutineScope(Job().apply { cancel() })
        val controller = FilesController(app, gone)
        val idle = page()
        assertTrue(admits(idle))
        val field = FilesController::class.java.getDeclaredField("work").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(controller) as FilesWork<KernelFiles>).attach(idle)
        controller.close()
        withTimeout(20_000) { idle.retired.await() }
        // Its root is gone: the whole quota is free again.
        val next = List(4) { page() }
        next.forEach { assertTrue(admits(it)) }
        assertEquals(5, pages.size)
    }
}
