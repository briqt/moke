package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf

/** The native runtime outlives each test application. Drain its only reader
 * before the next one can acknowledge deliveries from the same kernel. */
internal fun finishTerminalApplication() = runBlocking {
    val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    app.sessions.sessions.value.forEach { app.sessions.close(it.id) }
    withTimeout(5_000) {
        val closing = async {
            while (!app.kernelHost.idle) yield()
            app.kernelHost.finishApplication()
        }
        while (!closing.isCompleted) {
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
        closing.await()
    }
}
