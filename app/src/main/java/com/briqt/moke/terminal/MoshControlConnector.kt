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
    val receivedBytes: ULong
    fun ping(): Boolean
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
    private var timer: ScheduledFuture<*>? = null
    private val reaper = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "moke-mosh-ctl-reaper").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    fun exec(command: String): String? = withConnection { connection ->
        val before = connection.receivedBytes
        val outcome = try {
            runTmuxCommand(connection.exec, command)
        } catch (failure: IOException) {
            // A channel refusal is a server reply. A transport failure can leave a stale socket looking alive.
            if (failure is SocketException || failure is SocketTimeoutException || failure is UnknownHostException) {
                checkRoute(connection, before)
            }
            throw failure
        }
        if (outcome == SshExecOutcome.StillOpen) checkRoute(connection, before)
        outcome.tmuxOutput()
    }

    // A probe reply can be queued behind a busy forward. Check activity
    // both before and after probing, without replaying the command.
    private fun checkRoute(connection: ControlConnection, before: ULong) {
        val borrowed = synchronized(lock) { current === connection && forwardHolds > 0 }
        if (borrowed && connection.alive) {
            val responsive = connection.receivedBytes != before || connection.ping() || connection.receivedBytes != before
            if (responsive && connection.alive) return
        }
        synchronized(lock) {
            if (current !== connection) return
            current = null
            forwardHolds = 0
        }
        connection.close()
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
            scheduleIfIdle()
        }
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
                scheduleIfIdle()
            }
        }
    }

    private fun cancelExpiry() {
        timer?.cancel(false)
        timer = null
    }

    private fun scheduleIfIdle() {
        if (closed || busy || forwardHolds != 0 || current == null) return
        cancelExpiry()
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
