package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.kernel.markKernelUnavailable
import com.briqt.moke.terminal.KernelHost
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
        abortKernelHost(app.kernelHost, failure)
        runCatching { shadowOf(Looper.getMainLooper()).idle() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}

/**
 * Finishes [host] in the caller's coroutine without touching the Android main looper.
 * When [timeoutMs] is null, shutdown inherits the caller's cancellation and timeout budget.
 * Any shutdown failure marks the process-wide kernel unavailable for later tests.
 */
internal suspend fun finishKernelHost(host: KernelHost, timeoutMs: Long? = null) {
    try {
        if (timeoutMs == null) host.finishApplication() else withTimeout(timeoutMs) { host.finishApplication() }
    } catch (failure: Throwable) {
        abortKernelHost(host, failure)
        throw failure
    }
}

private fun abortKernelHost(host: KernelHost, failure: Throwable) {
    markKernelUnavailable(failure)
    runCatching { host.scope.cancel() }.exceptionOrNull()?.let(failure::addSuppressed)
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
