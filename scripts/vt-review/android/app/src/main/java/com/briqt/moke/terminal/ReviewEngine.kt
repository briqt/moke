// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.briqt.moke.core.uniffi.VtEffect
import com.briqt.moke.core.uniffi.VtException
import com.briqt.moke.core.uniffi.VtPoint
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import com.briqt.moke.core.uniffi.VtUpdate
import com.termux.terminal.TerminalBufferSearch
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalRow
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.WindowEngine

/** A session captures the choice when opened. No disk preference or live switching. */
internal object ReviewEngine {
    var enabled by mutableStateOf(false)
    private var failures = 0L

    fun disable() {
        failures++
        enabled = false
    }

    fun inject(
        session: TerminalSession,
        controller: TerminalController,
        create: (VtSize, Int) -> VtSession = { size, total -> VtSession(size, total) },
    ) {
        if (!enabled) return
        val generation = failures
        session.setWindowFactory { owner, client, cols, rows, w, h, total ->
            if (generation != failures) return@setWindowFactory null
            val size = VtSize(cols, rows, w.coerceAtLeast(1), h.coerceAtLeast(1))
            var handle: VtSession? = null
            try {
                val vt = create(size, total)
                handle = vt
                Grid(owner, controller, vt).attach(client, size, total)
            } catch (failure: Throwable) {
                if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
                runCatching { handle?.close() }
                disable()
                null
            }
        }
    }
}

private class Grid(
    private val session: TerminalSession,
    private val controller: TerminalController,
    private val vt: VtSession,
) : WindowEngine {
    private lateinit var emulator: TerminalEmulator
    private var closed = false
    private val projection = WindowProjection()
    private var version = 0L
    private var sequence = 0L

    fun attach(client: TerminalSessionClient?, size: VtSize, total: Int): TerminalEmulator {
        emulator = TerminalEmulator(session, client, size.columns, size.rows, total, this)
        publish(vt.palette(emulator.mColors.mCurrentColors.toList()))
        // Confirm the grid can be read before the transport owns any bytes.
        projection.read(vt, emulator, version, 0, 1)
        return emulator
    }

    private inline fun <T> guarded(fallback: () -> T, action: () -> T): T {
        if (closed) return fallback()
        return try {
            action()
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
            ReviewEngine.disable()
            emulator.releaseWindow()
            session.windowFailure()
            fallback()
        }
    }

    // A rejected read leaves the live parser and transport untouched.
    private inline fun <T> queryOr(fallback: () -> T, action: () -> T): T = guarded(fallback) {
        try {
            action()
        } catch (failure: VtException) {
            when (failure) {
                is VtException.Bounds, is VtException.Limit, is VtException.Stale -> fallback()
                else -> throw failure
            }
        }
    }

    override fun release() {
        if (closed) return
        closed = true
        projection.clear()
        runCatching { vt.shutdown() }
        runCatching { vt.close() }
    }

    private fun publish(state: VtUpdate) {
        check(state.version > version)
        if (state.epoch != emulator.screenEpoch) projection.clear()
        version = state.version
        emulator.project(
            version, state.epoch, state.shift, state.history, state.alternate,
            state.cursor.col, state.cursor.row, state.shape, state.visible, state.reverse,
            state.cursorKeys, state.keypad, state.mouse, state.motion, state.sgr, state.paste,
            state.alternateScroll, state.anchor?.let { intArrayOf(it.col, it.row) },
        )
        for (event in state.events) {
            check(event.sequence == ++sequence)
            when (val effect = event.effect) {
                is VtEffect.Reply -> session.write(effect.data, 0, effect.data.size)
                is VtEffect.Title -> emulator.projectTitle(effect.text)
                is VtEffect.Directory -> emulator.projectDirectory(effect.uri, effect.row)
                is VtEffect.Notification -> session.onNotification(effect.title, effect.body)
                is VtEffect.Clipboard -> if (controller.isForegroundVisible()) {
                    session.onRemoteCopyTextToClipboard(effect.text)
                }
                VtEffect.Bell -> session.onBell()
                VtEffect.Reset -> Unit
            }
        }
    }

    override fun append(data: ByteArray, length: Int) = guarded({}) {
        val bytes = if (length == data.size) data else data.copyOf(length)
        publish(vt.feed(bytes, controller.isForegroundVisible()))
    }

    override fun resize(cols: Int, rows: Int, w: Int, h: Int, anchor: IntArray?) = guarded({}) {
        val size = VtSize(cols, rows, w.coerceAtLeast(1), h.coerceAtLeast(1))
        publish(vt.resize(size, anchor?.let { VtPoint(it[1], it[0]) }))
    }

    override fun primaryOnly(enabled: Boolean) = guarded({}) { vt.primaryOnly(enabled) }
    override fun reset() = guarded({}) { publish(vt.reset()) }
    override fun palette() = guarded({}) { publish(vt.palette(emulator.mColors.mCurrentColors.toList())) }

    override fun select(x1: Int, y1: Int, x2: Int, y2: Int): String {
        if (y1 > y2 || (y1 == y2 && x1 > x2)) return ""
        return queryOr({ "" }) { vt.selectedText(version, VtPoint(y1, x1), VtPoint(y2, x2)) }
    }

    override fun search(query: String): Array<TerminalBufferSearch.Match> = queryOr({ emptyArray() }) {
        vt.search(version, query).map { hit ->
            TerminalBufferSearch.Match(hit.map {
                TerminalBufferSearch.Span(it.row, it.startCol, it.endCol)
            }.toTypedArray())
        }.toTypedArray()
    }

    override fun readRows(first: Int, count: Int): Array<TerminalRow> = queryOr({
        projection.clear()
        Array(count) { TerminalRow.emptyWindow(emulator.mColumns) }
    }) {
        var limit = minOf(256, 65536 / emulator.mColumns)
        var done = 0
        var batches: ArrayList<TerminalRow>? = null
        while (done < count) {
            val n = minOf(limit, count - done)
            val rows = try {
                projection.read(vt, emulator, version, first + done, n)
            } catch (_: VtException.Limit) {
                if (n > 1) {
                    limit = n / 2
                    continue
                }
                projection.clear()
                arrayOf(TerminalRow.emptyWindow(emulator.mColumns))
            }
            if (n == count) return@queryOr rows
            if (batches == null) batches = ArrayList(count)
            batches.addAll(rows)
            done += n
        }
        batches?.toTypedArray() ?: emptyArray()
    }
}
