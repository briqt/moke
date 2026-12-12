package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SessionTitleEntry
import com.briqt.moke.ui.SessionCloseTarget
import com.briqt.moke.ui.SessionTitleDraft
import com.briqt.moke.ui.currentTmuxSelection
import com.briqt.moke.ui.freezeSessionCloseTarget
import com.briqt.moke.ui.isCurrentTmuxRow
import com.briqt.moke.ui.requiresSessionCloseChoice
import com.briqt.moke.ui.sessionClosePresentationState
import com.briqt.moke.ui.shouldPollTmux
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Session title and close-target policy moved to the core. The Legacy* objects are the Kotlin
 * implementation as it stood before the move, copied verbatim (the session list helpers run on
 * plain stand-ins for live sessions); generated inputs must agree.
 */
class SessionTitleOracleTest {
    private fun <T> Random.pick(vararg items: T): T = items[nextInt(items.size)]

    private val tokens = listOf(
        "", " ", "  ", "\t", "\n", "\r\n", "\u000b", "\u000c", "\u001c", "\u001f", " ", " ", " ",
        "　", " ", " ", "\u0085", "​", "᠎", "\u0000", "\u0007", "\u001b", "\u007f",
        "\u009f", ".", "·", "..", " · ", "[mosh]", "[MOSH]", "[Mosh]", "[moſh]", "[MOſH]", "[mosh", "mosh]",
        "[ mosh]", "[mosh ]", "[mo sh]", "[m0sh]", "work", "root@server", "名前", "会话", "😀", "(2)", "(", ")",
        "x", "API logs",
    )
    private val lone = listOf("\ud800", "\udc00", "a\ud83d", "\ude00b", "😀\ud83d")

    private fun text(r: Random, allowLone: Boolean = false): String = when (r.nextInt(40)) {
        0 -> "x".repeat(r.pick(4095, 4096, 4097))
        1 -> "😀".repeat(2048) + r.pick("", "x")
        2 -> r.pick("[mosh] ", "[MOSH]·", " ") + "y".repeat(r.pick(4095, 4096, 4097))
        3 -> if (allowLone) r.pick(*lone.toTypedArray()) + text(r) else ""
        else -> buildString { repeat(r.nextInt(6)) { append(tokens[r.nextInt(tokens.size)]) } }
    }

    private fun maybe(r: Random): String? = if (r.nextInt(4) == 0) null else text(r)

    // tmux state fixtures around a confirmed binding

    private val scope = TmuxScope("target", "connection", 2)
    private val server = TmuxServerId(20, 10, "/socket", "12345678-1234-1234-1234-123456789abc", 15, 4, 7)
    private val owner = TmuxOwnerProof("a".repeat(32), 30, 1000, 16, "/dev/pts/4")
    private val client = TmuxClientId(40, 17, owner.tty)
    private val a = TmuxSession("\$0", "confirmed name", 1, 3, 18)
    private val b = TmuxSession("\$1", "other", 2, 1, 19)

    private fun scope(r: Random) = r.pick(scope, scope, scope.copy(connectionId = "other"),
        scope.copy(networkEpoch = 3), scope.copy(targetStamp = "other"))

    private fun server(r: Random) = r.pick(server, server, server, server.copy(startedTicks = 999),
        server.copy(socketInode = 0), server.copy(bootId = ""), server.copy(startedTicks = -1700000000000000L))

    private fun session(r: Random) = r.pick(a, a, b, a.copy(name = "renamed"), a.copy(created = 999),
        a.copy(clients = r.pick(0, -1, Int.MIN_VALUE, Int.MAX_VALUE, 7)), b.copy(id = "\$0"))

    private fun binding(r: Random) = TmuxBinding(scope(r), r.pick(owner, owner, owner.copy(startedTicks = 999)),
        r.pick(client, client, client.copy(pid = 41)), session(r).ref(server(r)))

    private fun state(r: Random): TmuxUiState = if (r.nextBoolean()) near(r) else random(r)

    /** A confirmed attached state with a few changes. */
    private fun near(r: Random): TmuxUiState {
        val bound = TmuxBinding(scope, owner, client, a.ref(server))
        val observation = TmuxObservation(TmuxProbeKind.READY, owner, server, listOf(a, b), listOf(TmuxClient(client, a.id)),
            peerBootId = server.bootId, defaultSocketPath = server.socketPath)
        var state = TmuxUiState(TmuxPhase.READY, listOf(a, b), snapshot = TmuxSnapshot(scope, 1, observation, verified = true),
            presence = TmuxPresence.Attached(bound), lastBinding = bound)
        repeat(r.nextInt(3)) {
            val snapshot = state.snapshot
            state = when (r.nextInt(12)) {
                0 -> state.copy(snapshot = null)
                1 -> state.copy(snapshot = snapshot?.copy(verified = false))
                2 -> state.copy(snapshot = snapshot?.copy(scope = scope(r)))
                3 -> state.copy(snapshot = snapshot?.copy(observation = snapshot.observation.copy(server = server(r))))
                4 -> state.copy(snapshot = snapshot?.copy(observation = snapshot.observation.copy(
                    owner = r.pick(null, owner.copy(startedTicks = 999)), sessions = List(r.nextInt(3)) { session(r) })))
                5 -> state.copy(sessions = r.pick(listOf(session(r), b), listOf(a, a), emptyList(), listOf(a.copy(name = "renamed"))))
                6 -> state.copy(sessions = listOf(a.copy(clients = r.pick(0, -1, 1, 9, Int.MIN_VALUE, Int.MAX_VALUE)), b))
                7 -> state.copy(presence = TmuxPresence.Ended(r.pick(null, bound, binding(r)), r.nextBoolean()))
                8 -> state.copy(presence = r.pick(TmuxPresence.Pending, TmuxPresence.Shell(owner), TmuxPresence.Unknown(),
                    TmuxPresence.Attached(binding(r))))
                9 -> state.copy(lastBinding = r.pick(null, binding(r)))
                10 -> state.copy(restoreMissing = true)
                else -> state.copy(targetChanged = true)
            }
        }
        return state
    }

    private fun random(r: Random): TmuxUiState {
        val rows = if (r.nextInt(6) == 0) emptyList() else List(r.nextInt(1, 4)) { session(r) }
        val clientSession = rows.firstOrNull() ?: a
        val observation = TmuxObservation(TmuxProbeKind.READY, r.pick(owner, owner, null, owner.copy(startedTicks = 999)),
            if (r.nextInt(8) == 0) null else server(r), r.pick(rows, rows, listOf(a, b), emptyList()),
            listOf(TmuxClient(r.pick(client, client, client.copy(pid = 41)), clientSession.id)),
            peerBootId = r.pick(server.bootId, server.bootId, "other-peer"), defaultSocketPath = server.socketPath)
        val snapshot = if (r.nextInt(6) == 0) null else
            TmuxSnapshot(scope(r), r.nextLong(1, 4), observation, verified = r.nextInt(5) != 0)
        val presence = when (r.nextInt(6)) {
            0 -> TmuxPresence.Pending
            1 -> TmuxPresence.Shell(owner)
            2 -> TmuxPresence.Unknown(r.pick(*TmuxUnknownReason.entries.toTypedArray()))
            3 -> TmuxPresence.Ended(if (r.nextBoolean()) binding(r) else null, r.nextInt(3) == 0)
            else -> TmuxPresence.Attached(binding(r))
        }
        return TmuxUiState(
            phase = r.pick(*TmuxPhase.entries.toTypedArray()),
            sessions = r.pick(rows, rows, observation.sessions, rows + rows.take(1)),
            busy = r.nextInt(4) == 0,
            message = r.pick(null, "message"),
            snapshot = snapshot,
            presence = presence,
            lastBinding = if (r.nextBoolean()) binding(r) else null,
            restoreMissing = r.nextInt(6) == 0,
            targetChanged = r.nextInt(8) == 0,
        )
    }

    @Test fun titlesAgreeWithTheLegacyImplementation() {
        val r = Random(20261213)
        val legacy = LegacySessionTitlePolicy
        val policy = SessionTitlePolicy
        repeat(40_000) { i ->
            val any = text(r, allowLone = true)
            val limit = r.pick(SESSION_TITLE_LIMIT, 0, 3, -1, 4097)
            assertEquals("safe $i ${any.take(64)}", legacy.safeSessionText(any, limit), safeSessionText(any, limit))
            val useMosh = r.nextBoolean()
            assertEquals("osc $i ${any.take(64)}", legacy.oscTitle(useMosh, any), policy.oscTitle(useMosh, any))
            val pane = if (r.nextBoolean()) null else text(r, allowLone = true)
            val osc = text(r, allowLone = true)
            val fallback = text(r)
            assertEquals("automatic $i", legacy.automaticTitle(useMosh, pane, osc, fallback),
                policy.automaticTitle(useMosh, pane, osc, fallback))

            val value = maybe(r)
            assertEquals("user $i", legacy.userValue(value), policy.userValue(value))
            val directory = if (r.nextBoolean()) null else SessionDirectory("/" + text(r), "key", text(r))
            assertEquals("fallback $i", legacy.fallback(fallback, directory), policy.fallback(fallback, directory))
            val (prefix, title, ap, at) = List(4) { text(r) }
            val custom = maybe(r)
            val mark = r.pick(null, "(2)", "(3)", " ", "", text(r))
            val collision = r.nextBoolean()
            assertEquals("main $i", legacy.mainTitle(at, custom, mark, collision), policy.mainTitle(at, custom, mark, collision))
            val p = maybe(r)
            assertEquals("display $i", legacy.display(p, custom, ap, at, mark, collision),
                policy.display(p, custom, ap, at, mark, collision))
            assertEquals("display defaults $i", legacy.display(p, custom, ap, at), policy.display(p, custom, ap, at))
            assertEquals("preview $i", LegacySessionTitleDraft(prefix, title).preview(ap, at),
                SessionTitleDraft(prefix, title).preview(ap, at))

            val source = if (r.nextInt(5) == 0) null else scope(r)
            val target = scope(r)
            val changed = r.nextInt(4) == 0
            val same = legacy.sameTarget(source, target, changed)
            assertEquals("same $i", same, policy.sameTarget(source, target, changed))
            val overrides = if (r.nextInt(5) == 0) null else SessionTitleOverrides(maybe(r), maybe(r))
            assertEquals("inherit $i", legacy.inherit(overrides, same), policy.inherit(overrides, same))
        }
    }

    @Test fun automaticPrefixAgreesWithTheLegacyImplementation() {
        val r = Random(20261214)
        var named = 0
        repeat(20_000) { i ->
            val state = state(r)
            val s = scope(r)
            val alive = r.nextBoolean()
            val expected = LegacySessionTitlePolicy.automaticPrefix(s, state, alive)
            if (expected.isNotEmpty()) named++
            assertEquals("prefix $i $state", expected, SessionTitlePolicy.automaticPrefix(s, state, alive))
        }
        println("automatic prefix oracle: $named named")
        assertTrue("too few named prefixes: $named", named > 1000)
    }

    @Test fun sessionListTitlesAgreeWithTheLegacyImplementation() {
        val r = Random(20261215)
        val stamps = listOf("a", "b", "c")
        val titles = listOf("work", "build", " work ", "", " ", "名前", "　work")
        repeat(10_000) { i ->
            val items = List(r.nextInt(7)) {
                LegacyItem(
                    TmuxScope(r.pick(*stamps.toTypedArray()), "c$it", 0),
                    V(r.pick(null, "p", " ", "")), V(r.pick(null, null, "work", " work ", "  ", "API")),
                    V(r.pick("", "tmux", " ")), V(r.pick(*titles.toTypedArray())),
                    r.pick(null, "(2)", "(3)", "(4)", " ", "(+5)", "(05)", "(x)", "()", "(", "2", "(-1)", "(99999999999)"),
                    H(r.pick("h1", "h2")),
                )
            }
            val legacy = LegacySessionList(items)
            assertEquals("titles $i", legacy.refreshDisplayTitles(), SessionTitlePolicy.displayTitles(items.map {
                SessionTitleEntry(it.scopeKey.targetStamp, it.customPrefix.value, it.customTitle.value,
                    it.automaticPrefix.value, it.automaticTitle.value, it.copyMark)
            }))
            for (host in listOf("h1", "h2")) {
                assertEquals("mark $i", legacy.nextCopyMark(host),
                    SessionTitlePolicy.nextCopyMark(items.filter { it.host.id == host }.map { it.copyMark }))
            }
        }
    }

    @Test fun closeTargetsAgreeWithTheLegacyImplementation() {
        val r = Random(20261216)
        var selected = 0
        repeat(30_000) { i ->
            val state = state(r)
            val observe = r.nextBoolean()
            val row = r.pick(*(state.sessions + listOf(a, b)).toTypedArray())
            assertEquals("row $i $state", LegacyClose.isCurrentTmuxRow(state, row), isCurrentTmuxRow(state, row))
            val legacySelection = LegacyClose.currentTmuxSelection(state)
            if (legacySelection != null) selected++
            assertEquals("selection $i $state", legacySelection, currentTmuxSelection(state))
            val target = freezeSessionCloseTarget(state, "title", "label", observe)
            assertEquals("freeze $i $state", LegacyClose.freezeSessionCloseTarget(state, "title", "label", observe), target)
            val confirm = r.nextBoolean()
            val alive = r.nextBoolean()
            assertEquals("choice $i $state", LegacyClose.requiresSessionCloseChoice(state, confirm, observe, alive),
                requiresSessionCloseChoice(state, confirm, observe, alive))
            val other = r.pick(target, target.copy(unknown = !target.unknown), target.copy(selection = null))
            assertEquals("presentation $i", LegacyClose.sessionClosePresentationState(state, other, observe),
                sessionClosePresentationState(state, other, observe))
            val panel = r.nextBoolean()
            val close = r.pick(null, target, other)
            assertEquals("poll $i", LegacyClose.shouldPollTmux(observe, panel, close), shouldPollTmux(observe, panel, close))
        }
        println("close target oracle: $selected selections")
        assertTrue("too few selections: $selected", selected > 1000)
    }

    // Verbatim from SessionMetadata.kt and SessionTitlePolicy.kt before the move.
    private object LegacySessionTitlePolicy {
        const val SESSION_TITLE_LIMIT = 4096

        fun safeSessionText(value: String, limit: Int): Boolean =
            value.length <= limit && value.none { it.isISOControl() || it == ' ' || it == ' ' } &&
                validSurrogates(value)

        private fun validSurrogates(value: String): Boolean {
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                if (c.isHighSurrogate()) {
                    if (i == value.length || !value[i++].isLowSurrogate()) return false
                } else if (c.isLowSurrogate()) return false
            }
            return true
        }

        private val moshPrefix = Regex("^(?:\\[mosh][\\s.·]*)+", RegexOption.IGNORE_CASE)

        fun userValue(value: String?): String? = value?.trim()?.ifBlank { null }

        fun sameTarget(source: TmuxScope?, target: TmuxScope, sourceTargetChanged: Boolean = false): Boolean =
            !sourceTargetChanged && source != null && source.targetStamp == target.targetStamp && source.networkEpoch == target.networkEpoch

        fun inherit(source: SessionTitleOverrides?, sameTarget: Boolean): SessionTitleOverrides =
            if (sameTarget && source != null) source.copy(prefix = userValue(source.prefix), title = userValue(source.title))
            else SessionTitleOverrides(null, null)

        fun oscTitle(useMosh: Boolean, raw: String): String =
            (if (useMosh) raw.replaceFirst(moshPrefix, "") else raw).trim()
                .takeIf { safeSessionText(it, SESSION_TITLE_LIMIT) }.orEmpty()

        fun automaticPrefix(scope: TmuxScope, state: TmuxUiState, alive: Boolean): String {
            if (state.targetChanged) return ""
            val ended = (state.presence as? TmuxPresence.Ended)?.lastBinding
            if (ended != null && ended.scope == scope && ended.server.witnessed) return ended.session.name
            if (!alive) return ""
            val binding = state.currentBinding ?: return ""
            val snapshot = state.snapshot ?: return ""
            return binding.session.name.takeIf {
                binding.scope == scope && snapshot.scope == scope && snapshot.verified &&
                    TmuxCoordinatorRules.confirmed(snapshot.observation, binding)
            }.orEmpty()
        }

        fun fallback(hostLabel: String, directory: SessionDirectory?): String =
            directory?.let { "${it.targetLabel} ${it.path}" } ?: hostLabel

        fun automaticTitle(useMosh: Boolean, paneTitle: String?, osc: String, fallback: String): String =
            if (paneTitle != null) paneTitle.takeIf { it.isNotBlank() && safeSessionText(it, SESSION_TITLE_LIMIT) } ?: fallback
            else oscTitle(useMosh, osc).ifEmpty { fallback }

        fun mainTitle(automatic: String, custom: String?, mark: String?, hasCollision: Boolean): String {
            userValue(custom)?.let { return it }
            return if (hasCollision && !mark.isNullOrBlank()) "$automatic $mark" else automatic
        }

        fun display(prefix: String?, title: String?, automaticPrefix: String, automaticTitle: String,
                    mark: String? = null, hasCollision: Boolean = false): String {
            val actualPrefix = userValue(prefix) ?: automaticPrefix
            val main = mainTitle(automaticTitle, title, mark, hasCollision)
            return if (actualPrefix.isEmpty()) main else "$actualPrefix · $main"
        }
    }

    // Verbatim from SessionTitleDraft.kt before the move.
    private data class LegacySessionTitleDraft(val prefix: String, val title: String) {
        fun preview(automaticPrefix: String, automaticTitle: String): String = listOf(
            prefix.trim().ifEmpty { automaticPrefix.trim() },
            title.trim().ifEmpty { automaticTitle.trim() },
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private class V<T>(val value: T)
    private class H(val id: String)
    private class LegacyItem(
        val scopeKey: TmuxScope, val customPrefix: V<String?>, val customTitle: V<String?>,
        val automaticPrefix: V<String>, val automaticTitle: V<String>, val copyMark: String?, val host: H,
    ) {
        var displayed: String? = null
        fun updateDisplayTitle(title: String) { displayed = title }
    }

    // Verbatim from SessionManager.kt before the move, over the stand-ins above.
    private class LegacySessionList(items: List<LegacyItem>) {
        private val _sessions = V(items)
        private val SessionTitlePolicy = LegacySessionTitlePolicy

        fun refreshDisplayTitles(): List<String?> {
            refreshDisplayTitlesVerbatim()
            return _sessions.value.map { it.displayed }
        }

        private fun refreshDisplayTitlesVerbatim() {
            val list = _sessions.value
            val counts = list.groupingBy {
                it.scopeKey.targetStamp to (SessionTitlePolicy.userValue(it.customTitle.value) ?: it.automaticTitle.value)
            }.eachCount()
            list.forEach { item ->
                item.updateDisplayTitle(SessionTitlePolicy.display(item.customPrefix.value, item.customTitle.value,
                    item.automaticPrefix.value, item.automaticTitle.value, item.copyMark,
                    (counts[item.scopeKey.targetStamp to item.automaticTitle.value] ?: 0) > 1))
            }
        }

        fun nextCopyMark(hostId: String): String {
            val used = _sessions.value.filter { it.host.id == hostId }
                .mapNotNull { it.copyMark?.removeSurrounding("(", ")")?.toIntOrNull() }.toSet()
            var number = 2
            while (number in used) number++
            return "($number)"
        }
    }

    // Verbatim from TmuxPresentation.kt before the move.
    private object LegacyClose {
        fun isCurrentTmuxRow(state: TmuxUiState, row: TmuxSession): Boolean {
            val binding = state.currentBinding ?: return false
            val snapshot = state.snapshot ?: return false
            return snapshot.scope == binding.scope && snapshot.observation.server == binding.server &&
                binding.session.id == row.id && binding.session.created == row.created
        }

        fun currentTmuxSelection(state: TmuxUiState): TmuxSelection? {
            val snapshot = state.snapshot ?: return null
            if (!snapshot.verified || snapshot.observation.server?.witnessed != true) return null
            val binding = state.currentBinding ?: return null
            val row = state.sessions.singleOrNull { isCurrentTmuxRow(state, it) } ?: return null
            return state.selectionFor(row)?.takeIf {
                it.scope == binding.scope && it.session == binding.session && it.expectedClient == binding.client
            }
        }

        private fun hasTmuxCloseContext(state: TmuxUiState): Boolean =
            state.currentBinding != null || state.lastBinding != null ||
                (state.presence as? TmuxPresence.Ended)?.lastBinding != null ||
                (state.presence as? TmuxPresence.Ended)?.remoteEnded == true || state.restoreMissing || state.targetChanged

        fun freezeSessionCloseTarget(
            state: TmuxUiState,
            title: String,
            targetLabel: String,
            observeCurrent: Boolean = true,
        ): SessionCloseTarget {
            val selection = currentTmuxSelection(state)
            val clients = selection?.let { selected ->
                state.sessions.firstOrNull { it.id == selected.session.id && it.created == selected.session.created }?.clients
            } ?: 0
            return SessionCloseTarget(
                title = title,
                targetLabel = targetLabel,
                selection = selection,
                otherClients = if (selection == null) 0 else (clients - 1).coerceAtLeast(0),
                unknown = selection == null && !state.restoreMissing &&
                    (state.presence as? TmuxPresence.Ended)?.remoteEnded != true &&
                    (hasTmuxCloseContext(state) || (observeCurrent &&
                        (state.presence is TmuxPresence.Unknown || state.presence is TmuxPresence.Pending))),
            )
        }

        fun requiresSessionCloseChoice(
            state: TmuxUiState,
            confirmClose: Boolean,
            observeCurrent: Boolean = true,
            alive: Boolean = true,
        ): Boolean = if (!alive) {
            hasTmuxCloseContext(state)
        } else {
            confirmClose || hasTmuxCloseContext(state) ||
                (observeCurrent && (state.presence is TmuxPresence.Pending || state.presence is TmuxPresence.Unknown))
        }

        fun sessionClosePresentationState(
            state: TmuxUiState,
            target: SessionCloseTarget,
            observeCurrent: Boolean = true,
        ): TmuxUiState = if (!observeCurrent && !hasTmuxCloseContext(state) && target.selection == null && !target.unknown) {
            state.copy(message = null)
        } else state

        fun shouldPollTmux(observeCurrent: Boolean, panelOpen: Boolean, closeTarget: SessionCloseTarget?): Boolean =
            observeCurrent || panelOpen || closeTarget?.unknown == true
    }
}
