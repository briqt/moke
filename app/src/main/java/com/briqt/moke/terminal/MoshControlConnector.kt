package com.briqt.moke.terminal

import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal interface ControlConnection : ForwardClient, AutoCloseable {
    val exec: SshExec
}

/**
 * Serializes control commands and connection establishment. A forward borrows the same
 * authenticated route until its listener stops. Only the owning route can return a lease.
 * The state lock never covers authentication, channel I/O, or connection teardown.
 */
internal class MoshControlConnector(
    private val idleMillis: Long = 45_000L,
    private val connect: () -> ControlConnection,
) : AutoCloseable {
    private val calls = ReentrantLock()
    private val lock = Any()
    private var current: ControlConnection? = null
    private var closed = false
    private var busy = false
    private var forwardHolds = 0
    private var retireWhenIdle = false
    private var timer: ScheduledFuture<*>? = null
    private val reaper = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "moke-mosh-ctl-reaper").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    fun exec(command: String): String? = withConnection { connection ->
        val outcome = try {
            runTmuxCommand(connection.exec, command)
        } catch (failure: IOException) {
            // A channel refusal is a server reply. A transport failure can leave a stale socket looking alive.
            if (failure is SocketException || failure is SocketTimeoutException || failure is UnknownHostException) {
                synchronized(lock) { retireWhenIdle = true }
            }
            throw failure
        }
        // A completed command on a pinned route also clears an earlier timeout, regardless of exit status.
        synchronized(lock) { retireWhenIdle = outcome == SshExecOutcome.StillOpen }
        outcome.tmuxOutput()
    }

    fun acquire(): ControlConnection = withConnection { connection ->
        synchronized(lock) {
            check(!closed)
            forwardHolds++
        }
        connection
    }

    fun release(connection: ForwardClient) {
        synchronized(lock) {
            if (connection !== current || forwardHolds == 0) return
            forwardHolds--
            settleIfIdle()
        }?.close()
    }

    private fun <T> withConnection(block: (ControlConnection) -> T): T = calls.withLock {
        val cached = synchronized(lock) {
            check(!closed)
            busy = true
            cancelExpiry()
            current
        }
        try {
            val connection = if (cached?.alive == true) cached else {
                synchronized(lock) {
                    check(!closed)
                    current = null
                    forwardHolds = 0
                    retireWhenIdle = false
                }
                cached?.close()
                val fresh = connect()
                val accepted = synchronized(lock) {
                    if (!closed) current = fresh
                    !closed
                }
                if (!accepted) {
                    fresh.close()
                    error("transport closed during control connection")
                }
                fresh
            }
            block(connection)
        } finally {
            synchronized(lock) {
                busy = false
                settleIfIdle()
            }?.close()
        }
    }

    private fun cancelExpiry() {
        timer?.cancel(false)
        timer = null
    }

    /** Called under lock. Return a stale route for immediate teardown outside the lock. */
    private fun settleIfIdle(): ControlConnection? {
        if (closed || busy || forwardHolds != 0 || current == null) return null
        cancelExpiry()
        if (retireWhenIdle) {
            retireWhenIdle = false
            return current.also { current = null }
        }
        // A cancelled timer may already be waiting on the lock. Check its identity before retiring a route.
        lateinit var task: ScheduledFuture<*>
        task = reaper.schedule({
            val idle = synchronized(lock) {
                if (timer !== task) return@schedule
                timer = null
                current.also { current = null }
            }
            idle?.close()
        }, idleMillis, TimeUnit.MILLISECONDS)
        timer = task
        return null
    }

    override fun close() {
        val connection = synchronized(lock) {
            if (closed) return
            closed = true
            cancelExpiry()
            forwardHolds = 0
            current.also { current = null }
        }
        reaper.shutdownNow()
        connection?.close()
    }
}
