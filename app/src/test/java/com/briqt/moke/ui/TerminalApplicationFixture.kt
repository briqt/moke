package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Notice
import com.briqt.moke.core.uniffi.applicationKernel
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf

/**
 * The native runtime outlives each test application. Drain its only reader
 * before the next one can acknowledge deliveries from the same kernel, and
 * fall back to cancelling the host scope and clearing unacknowledged native
 * state if draining fails so later tests in the same JVM do not inherit it.
 */
internal fun finishTerminalApplication(timeoutMs: Long = 5_000L, advanceMain: Boolean = true) = runBlocking {
    val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    try {
        withTimeout(timeoutMs) {
            app.sessions.sessions.value.forEach { app.sessions.close(it.id) }
            suspend fun finish() {
                while (!app.kernelHost.idle) yield()
                app.kernelHost.finishApplication()
            }
            if (advanceMain) drainMain(app) { finish() } else finish()
        }
        shadowOf(Looper.getMainLooper()).idle()
    } catch (failure: Throwable) {
        withContext(NonCancellable) {
            runCatching { abortLeakedApplication(app) }.exceptionOrNull()?.let(failure::addSuppressed)
        }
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

private suspend fun abortLeakedApplication(app: MokeApplication) {
    val host = app.kernelHost
    val scopeJob = host.scope.coroutineContext[Job]
    try {
        // The store needs its reader for the seal request. Unbind just this root,
        // even if shutdown failed before entering finishApplication.
        val root = runCatching { host.storeRoot }.getOrNull()
        if (root != null) withTimeout(2_000) {
            drainMain(app) {
                applicationKernel().use { check(it.storeFinish(root)) }
                app.sessions.bindEpochs(null)
            }
        }
    } finally {
        scopeJob?.cancel()
        try {
            withTimeout(2_000) { drainMain(app) { scopeJob?.join() } }
            // Once the old reader has stopped, discard any outstanding control batches.
            withTimeout(2_000) {
                applicationKernel().use { kernel ->
                    for (step in 0 until 64) {
                        val batch = withTimeoutOrNull(100) { kernel.nextControl() } ?: break
                        check(kernel.ack(batch.instance, batch.sequence))
                        for (item in batch.items) {
                            when (item) {
                                is Notice.Request -> {
                                    kernel.cancel(item.id.owner)
                                    kernel.dispose(item.id.owner)
                                }
                                is Notice.Handoff -> kernel.dispose(item.id.owner)
                                is Notice.Release -> kernel.dispose(item.id.owner)
                                is Notice.Terminal -> kernel.dispose(item.op)
                                else -> Unit
                            }
                        }
                    }
                    check(kernel.tmuxFinish())
                }
            }
        } finally {
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
