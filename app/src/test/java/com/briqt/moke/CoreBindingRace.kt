package com.briqt.moke

import com.briqt.moke.core.uniffi.RustBuffer
import com.briqt.moke.core.uniffi.applicationKernel
import com.briqt.moke.core.uniffi.danglingJumpRows
import com.sun.jna.NativeLibrary
import com.sun.jna.Structure
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

/**
 * A program for a fresh JVM that makes the two kinds of first call into the native binding
 * from two threads at once:
 *
 * - starting the application kernel, which loads and registers the library;
 * - a plain call, which first builds the reusable call status, a structure holding a buffer.
 *
 * Arguments: a mode, optionally `prepared` to run [CoreBinding.prepare] first as the
 * application does, and optionally `deadline=<ms>`.
 *
 * - `cold`: both calls start together from a barrier.
 * - `aligned`: as `cold`, after loading the library and the coroutine runtime, so that both calls
 *   reach the JNA type setup at about the same time.
 * - `forced`: the plain call is replaced by a structure of the same shape that pauses inside
 *   JNA's field check, with the cache lock held, until the kernel start waits for that lock.
 *   This fixes the order in which the two threads take the lock and the type setup.
 */
internal object CoreBindingRace {
    const val FINISHED = 0
    const val FAILED = 2
    const val DEADLOCKED = 3
    const val UNORDERED = 4

    private val threads = ManagementFactory.getThreadMXBean()

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.first()
        val deadline = args.firstNotNullOfOrNull { it.removePrefix("deadline=").takeIf { v -> v != it }?.toLong() } ?: 5_000L
        if ("prepared" in args) CoreBinding.prepare()
        if (mode == "aligned") {
            NativeLibrary.getInstance("moke_core")
            runBlocking { }
        }
        val failure = AtomicReference<Throwable>()
        fun racer(name: String, body: () -> Unit) = Thread({
            try { body() } catch (t: Throwable) { failure.compareAndSet(null, t) }
        }, name).apply { isDaemon = true }

        val kernel: Thread
        val call: Thread
        when (mode) {
            "cold", "aligned" -> {
                val start = CyclicBarrier(2)
                kernel = racer("kernel-start") { start.await(deadline, TimeUnit.MILLISECONDS); runBlocking { applicationKernel() } }
                call = racer("first-call") { start.await(deadline, TimeUnit.MILLISECONDS); danglingJumpRows(emptyList()) }
                kernel.start()
                call.start()
            }
            "forced" -> {
                kernel = racer("kernel-start") { runBlocking { applicationKernel() } }
                call = racer("first-call") { StatusProbe() }
                ForcedOrder.peer = kernel
                ForcedOrder.deadline = deadline
                call.start()
                if (!ForcedOrder.holding.await(deadline, TimeUnit.MILLISECONDS)) finish(UNORDERED, "the field check never paused", kernel, call)
                kernel.start()
            }
            else -> error("unknown mode $mode")
        }

        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadline)
        for (thread in listOf(kernel, call)) {
            thread.join(TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()).coerceAtLeast(1))
        }
        when {
            kernel.isAlive || call.isAlive -> finish(DEADLOCKED, "the calls did not finish within $deadline ms", kernel, call)
            failure.get() != null -> {
                failure.get().printStackTrace(System.out)
                finish(FAILED, "a call failed", kernel, call)
            }
            mode == "forced" && !ForcedOrder.ordered -> finish(UNORDERED, "the kernel start never waited on the held lock", kernel, call)
            else -> finish(FINISHED, "both calls finished", kernel, call)
        }
    }

    private fun finish(code: Int, reason: String, vararg racers: Thread): Nothing {
        println("result=$code $reason")
        if (code == DEADLOCKED) dump(*racers)
        System.out.flush()
        Runtime.getRuntime().halt(code)
        error("unreachable")
    }

    private fun dump(vararg racers: Thread) {
        println("(a thread waiting for another thread's class initializer shows as RUNNABLE without a lock)")
        for (info in threads.getThreadInfo(racers.map { it.threadId() }.toLongArray(), true, true)) {
            if (info == null) continue
            println("\"${info.threadName}\" ${info.threadState} lock=${info.lockName} owner=${info.lockOwnerName}")
            val held = info.lockedSynchronizers.joinToString { it.toString() }
            if (held.isNotEmpty()) println("    holds synchronizers: $held")
            info.stackTrace.forEach { println("    at $it") }
        }
    }

    /** Whether [thread] waits for a read-write lock that [owner] holds exclusively. */
    fun waitsForLockOf(thread: Thread, owner: Thread): Boolean {
        val info = threads.getThreadInfo(thread.threadId()) ?: return false
        return info.threadState == Thread.State.WAITING &&
            info.lockInfo?.className?.contains("ReentrantReadWriteLock") == true &&
            info.lockOwnerId == owner.threadId()
    }
}

/** Coordinates [StatusProbe] with the kernel start in `forced` mode. */
internal object ForcedOrder {
    val holding = CountDownLatch(1)
    @Volatile var peer: Thread? = null
    @Volatile var deadline = 5_000L
    @Volatile var ordered = false
    @Volatile private var paused = false

    /** Called from JNA's field check, which holds the structure cache lock exclusively. */
    fun pause() {
        if (paused) return
        paused = true
        holding.countDown()
        val peer = peer ?: return
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadline)
        while (System.nanoTime() < end && peer.state != Thread.State.TERMINATED) {
            if (CoreBindingRace.waitsForLockOf(peer, Thread.currentThread())) {
                ordered = true
                return
            }
            Thread.onSpinWait()
        }
    }
}

/** The same shape as the binding's call status: a byte and a nested buffer structure. */
@Structure.FieldOrder("code", "error_buf")
open class StatusProbe : Structure() {
    @JvmField var code: Byte = 0
    @JvmField var error_buf: RustBuffer.ByValue = RustBuffer.ByValue()

    // JNA lists the fields inside its field check, with the cache lock held.
    override fun getFieldList(): MutableList<Field> {
        ForcedOrder.pause()
        return super.getFieldList()
    }
}

/** Runs [CoreBindingRace] in a new JVM with this test classpath. */
internal data class RaceRun(val exit: Int, val output: String)

internal fun runRace(vararg args: String): RaceRun {
    val log = File.createTempFile("binding-race", ".log")
    try {
        val command = listOf(
            File(System.getProperty("java.home"), "bin/java").path,
            "--enable-native-access=ALL-UNNAMED",
            "-Djna.library.path=" + System.getProperty("jna.library.path"),
            "-cp", System.getProperty("java.class.path"),
            CoreBindingRace::class.java.name,
        ) + args
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
            return RaceRun(-1, log.readText() + "\nchild process did not exit within 60 s")
        }
        return RaceRun(process.exitValue(), log.readText())
    } finally {
        log.delete()
    }
}
