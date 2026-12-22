package com.briqt.moke.ui

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.briqt.moke.MainActivity
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Starts only the debuggable target's launcher and waits for its input-ready window. */
internal class MokeActivityFixture private constructor(private val activity: MainActivity) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    fun <T> onActivity(action: (MainActivity) -> T): T {
        check(!closed.get()) { "Activity fixture is closed" }
        return onMain {
            check(!closed.get()) { "Activity fixture was closed before the action ran" }
            check(!activity.isFinishing && !activity.isDestroyed) { "Fixture Activity is no longer alive" }
            action(activity)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        onMain {
            // Never finish a different Activity, remove another task, or stop the instrumented process.
            if (!activity.isFinishing && !activity.isDestroyed) activity.finish()
        }
    }

    companion object {
        private const val TASK_TIMEOUT_SECONDS = 5L
        private const val RESUME_TIMEOUT_MILLIS = 10_000L
        private const val FOCUS_RECOVERY_MILLIS = 3_000L
        private const val AWAIT_TIMEOUT_MILLIS = 10_000L
        private const val EVENT_WAIT_MILLIS = 200L
        private const val TAG = "MokeActivityFixture"
        private val dumped = AtomicBoolean(false)
        private val mainHandler = Handler(Looper.getMainLooper())
        private val qualifiedName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+")

        fun await(
            label: String,
            timeoutMillis: Long = AWAIT_TIMEOUT_MILLIS,
            detail: () -> String? = { null },
            predicate: () -> Boolean,
        ) {
            checkTestThread()
            val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val deadline = SystemClock.uptimeMillis() + timeoutMillis
            while (true) {
                // The client's node cache can stay stale when an app update does not invalidate it, so read it afresh.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) uiAutomation.clearCache()
                if (predicate()) return
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0) {
                    val extra = detail()?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    throw AssertionError("Timed out: $label$extra")
                }
                try {
                    uiAutomation.executeAndWaitForEvent({}, { true }, minOf(remaining, EVENT_WAIT_MILLIS))
                } catch (_: TimeoutException) {
                    // Bounded fallback when an event preceded the wait or the predicate waits on non-accessibility state.
                }
            }
        }

        fun open(): MokeActivityFixture {
            checkTestThread()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                "Activity fixtures may launch only a debuggable target"
            }
            val packageName = context.packageName
            val className = MainActivity::class.java.name
            check(qualifiedName.matches(packageName) && qualifiedName.matches(className)) {
                "Invalid target package or Activity name"
            }
            val component = ComponentName(packageName, className)

            val existing = onMain {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                Stage.values().flatMap { monitor.getActivitiesInStage(it) }.filterIsInstance<MainActivity>().toSet()
            }
            try {
                val output = startTarget(instrumentation, component)
                check(output.lineSequence().none { it.trimStart().startsWith("Error:") || it.contains("SecurityException") }) {
                    "The target launcher could not be started: ${output.take(1_000)}"
                }
                return awaitWindow(instrumentation, packageName, existing, output)
            } catch (failure: Throwable) {
                dumpOnce(instrumentation, existing, failure.toString())
                throw failure
            }
        }

        private fun awaitWindow(
            instrumentation: Instrumentation,
            packageName: String,
            existing: Set<MainActivity>,
            output: String,
        ): MokeActivityFixture {
            var deadline = SystemClock.uptimeMillis() + RESUME_TIMEOUT_MILLIS
            var recovering: MainActivity? = null
            var sawResumed = false
            while (true) {
                val windows = onMain(delayMillis = 25) {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                        .filter { it !in existing && it.packageName == packageName && !it.isFinishing && !it.isDestroyed }
                        .filter { recovering == null || it === recovering }
                        .map { WindowState(it) }
                }
                windows.singleOrNull { it.visible && it.focused }?.let { return MokeActivityFixture(it.activity) }
                if (windows.isNotEmpty()) sawResumed = true
                if (SystemClock.uptimeMillis() < deadline) continue

                val window = windows.singleOrNull()
                val reason = when {
                    !sawResumed -> "No new RESUMED MainActivity"
                    windows.isEmpty() -> "MainActivity left RESUMED"
                    window == null -> "Multiple new RESUMED MainActivity instances"
                    !window.visible -> "RESUMED MainActivity without visible layout"
                    else -> "RESUMED MainActivity without window focus"
                }
                val message = "$reason for $packageName after am start (recovery=${recovering != null}): ${output.take(1_000)}"
                if (recovering != null || window == null || !window.visible) throw AssertionError(message)

                // Keep the same instance. Closing all system dialogs here can force-close an unresponsive app.
                dumpOnce(instrumentation, existing, message)
                recovering = window.activity
                shell(instrumentation, "wm dismiss-keyguard")
                shell(instrumentation, "cmd statusbar collapse")
                deadline = SystemClock.uptimeMillis() + FOCUS_RECOVERY_MILLIS
            }
        }

        // Snapshot view properties on the main thread, including for partially created or destroyed activities.
        private class WindowState(val activity: MainActivity) {
            private val decor = activity.window?.peekDecorView()
            val focused = decor != null && activity.hasWindowFocus()
            private val shown = decor?.isShown == true
            private val width = decor?.width ?: 0
            private val height = decor?.height ?: 0
            val visible = shown && width > 0 && height > 0

            override fun toString() = "focus=$focused shown=$shown size=${width}x$height"
        }

        private fun dumpOnce(instrumentation: Instrumentation, existing: Set<MainActivity>, message: String) {
            if (!dumped.compareAndSet(false, true)) return
            Log.e(TAG, message)
            runCatching {
                onMain {
                    val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                    for (stage in Stage.values()) {
                        val activities = monitor.getActivitiesInStage(stage).filterIsInstance<MainActivity>()
                        Log.e(TAG, "$stage MainActivity count=${activities.size}")
                        for (activity in activities) {
                            Log.e(TAG, "$stage MainActivity@${System.identityHashCode(activity)} existing=${activity in existing} " +
                                "finishing=${activity.isFinishing} destroyed=${activity.isDestroyed} ${WindowState(activity)}")
                        }
                    }
                }
            }.onFailure { Log.e(TAG, "Lifecycle snapshot failed: $it") }

            val fields = Regex(
                "mCurrentFocus|mFocusedApp|mTopFocusedDisplayId|mShowingLockscreen|KeyguardShowing|" +
                    "KeyguardOccluded|mKeyguardLocked|topResumedActivity|ResumedActivity|topActivity|Hist #0",
                RegexOption.IGNORE_CASE,
            )
            for (command in listOf("dumpsys window", "dumpsys activity activities")) {
                runCatching {
                    val lines = shell(instrumentation, command).lineSequence()
                        .filter { fields.containsMatchIn(it) }.take(40).toList()
                    Log.e(TAG, "$command (${lines.size} matching lines)")
                    lines.forEach { Log.e(TAG, it.trim().take(512)) }
                }.onFailure { Log.e(TAG, "$command failed: $it") }
            }
        }

        private fun startTarget(instrumentation: Instrumentation, component: ComponentName): String {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            // The only interpolated component is derived from our own validated target context.
            val command = "am start -a ${Intent.ACTION_MAIN} -c ${Intent.CATEGORY_LAUNCHER} " +
                "-f 0x${flags.toString(16)} -n ${component.flattenToString()}"
            return shell(instrumentation, command)
        }

        private fun shell(instrumentation: Instrumentation, command: String): String {
            val cancelled = AtomicBoolean(false)
            val descriptor = AtomicReference<ParcelFileDescriptor?>()
            val task = FutureTask(Callable {
                if (cancelled.get()) throw CancellationException("Fixture command was cancelled")
                val opened = instrumentation.uiAutomation.executeShellCommand(command)
                descriptor.set(opened)
                if (cancelled.get()) {
                    descriptor.getAndSet(null)?.close()
                    throw CancellationException("Fixture command was cancelled")
                }
                ParcelFileDescriptor.AutoCloseInputStream(opened).bufferedReader().use { it.readText() }
            })
            Thread(task, "moke-fixture-shell").apply { isDaemon = true; start() }
            try {
                return task.get(TASK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (error: ExecutionException) {
                throw (error.cause ?: error)
            } catch (error: TimeoutException) {
                throw AssertionError("Timed out running $command", error)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("Interrupted while running $command", error)
            } finally {
                cancelled.set(true)
                task.cancel(true)
                descriptor.getAndSet(null)?.close()
            }
        }

        private fun <T> onMain(delayMillis: Long = 0, action: () -> T): T {
            checkTestThread()
            val task = FutureTask(Callable { action() })
            check(mainHandler.postDelayed(task, delayMillis)) { "Main looper rejected the fixture action" }
            try {
                return task.get(TASK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (error: ExecutionException) {
                throw (error.cause ?: error)
            } catch (error: TimeoutException) {
                throw AssertionError("Timed out waiting for a fixture main-thread action", error)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("Interrupted while waiting for the main thread", error)
            } finally {
                // A timed-out task must not execute its user action when the main thread later recovers.
                task.cancel(false)
                mainHandler.removeCallbacks(task)
            }
        }

        private fun checkTestThread() {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Call the Activity fixture from the test thread" }
        }
    }
}
