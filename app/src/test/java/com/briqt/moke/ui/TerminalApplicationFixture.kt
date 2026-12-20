package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.kernel.markKernelUnavailable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf

/** A failed shutdown leaves the process-wide kernel unsafe to reuse. */
internal fun finishTerminalApplication(timeoutMs: Long = 5_000L, advanceMain: Boolean = true) = runBlocking {
    val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    try {
        withTimeout(timeoutMs) {
            app.maintenance?.join()
            app.sessions.sessions.value.forEach { app.sessions.close(it.id) }
            suspend fun finish() {
                while (!app.kernelHost.idle) yield()
                app.kernelHost.finishApplication()
            }
            if (advanceMain) drainMain(app) { finish() } else finish()
        }
        shadowOf(Looper.getMainLooper()).idle()
    } catch (failure: Throwable) {
        markKernelUnavailable(failure)
        runCatching { app.kernelHost.scope.cancel() }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { shadowOf(Looper.getMainLooper()).idle() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}

private suspend fun drainMain(app: MokeApplication, block: suspend () -> Unit) = coroutineScope {
    val action = async { block() }
    while (!action.isCompleted) {
        app.sessions.sessions.value.forEach { app.sessions.close(it.id) }
        shadowOf(Looper.getMainLooper()).idle()
        yield()
    }
    action.await()
}
