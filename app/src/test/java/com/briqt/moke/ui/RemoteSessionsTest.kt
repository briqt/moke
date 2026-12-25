package com.briqt.moke.ui

import com.briqt.moke.terminal.*
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteSessionsTest {
    private val server = TmuxServerId(101, 1234, "/private/socket", "boot-a", 456, 7, 8)
    private val rows = listOf("api", "agent", "build").mapIndexed { i, name -> TmuxSession("\$$i", name, 1, if (i == 0) 3 else 1, 100L + i) }

    private fun viewer(
        id: String, inside: TmuxSession? = null, host: String = "host", target: String = "target", epoch: Long = 1, alive: Boolean = true,
        readAt: Long = 0, list: List<TmuxSession> = rows, wanted: TmuxSession? = null, change: TmuxUiState.() -> TmuxUiState = { this },
    ): RemoteViewer {
        val scope = TmuxScope(target, id, epoch)
        val owner = TmuxOwnerProof("nonce", 55, 1000, 44, "/dev/pts/4")
        val presence = when {
            inside != null -> TmuxPresence.Attached(TmuxBinding(scope, owner, TmuxClientId(201, 1200, owner.tty), inside.ref(server)))
            wanted != null -> TmuxPresence.Pending
            else -> TmuxPresence.Shell(owner)
        }
        // One that is on its way was not looked at yet.
        val snapshot = TmuxSnapshot(scope, 1, TmuxObservation(TmuxProbeKind.READY, owner, server, list), verified = true).takeIf { inside != null || wanted == null }
        return RemoteViewer(id, host, scope, alive, TmuxUiState(TmuxPhase.READY, list, snapshot = snapshot, presence = presence, lastBinding = (presence as? TmuxPresence.Attached)?.binding).change(), readAt, wanted?.ref(server))
    }
    private fun told(vararg viewers: RemoteViewer, front: String? = null) =
        remoteSessions(viewers.toList(), front).map { it.source to it.unopened.map(TmuxSession::name) }

    @Test fun whatIsNotOpenIsLeftOver() {
        assertEquals(listOf("a" to listOf("agent", "build")), told(viewer("a", rows[0])))
        assertEquals(listOf("a" to listOf("build")), told(viewer("a", rows[0]), viewer("b", rows[1])))
        assertEquals(emptyList<Any>(), told(viewer("a", rows[0]), viewer("b", rows[1]), viewer("c", rows[2])))
        // The connection to it was lost, so it is there to be opened again.
        assertEquals(listOf("a" to listOf("agent", "build")), told(viewer("a", rows[0]), viewer("b", rows[1], alive = false)))
    }

    @Test fun aNameSaysNothingAboutWhichOneIsOpen() {
        val renamed = rows.map { if (it == rows[0]) it.copy(name = "renamed") else it }
        assertEquals(listOf("a" to listOf("agent", "build")), told(viewer("a", rows[0], list = renamed)))
        val again = rows.map { if (it == rows[0]) it.copy(created = 999) else it }
        assertEquals(listOf("a" to listOf("api", "agent", "build")), told(viewer("a", rows[0], list = again)))
    }

    @Test fun oneThatIsOnItsWayIsNotOfferedAgain() {
        assertEquals(listOf("a" to listOf("build")), told(viewer("a", rows[0]), viewer("b", wanted = rows[1])))
        // Its page was left before anybody looked, or the look failed.
        val unseen = viewer("b", wanted = rows[1]) { copy(presence = TmuxPresence.Unknown()) }
        assertEquals(listOf("a" to listOf("build")), told(viewer("a", rows[0]), unseen))
        // Once there was a list it is in what the list says. The kernel goes on expecting it if it never got there.
        val list = viewer("b").state.snapshot
        for (presence in listOf(TmuxPresence.Pending, TmuxPresence.Unknown(), viewer("b").state.presence)) {
            val astray = viewer("b", wanted = rows[1]) { copy(presence = presence, snapshot = list?.copy(verified = presence == TmuxPresence.Pending)) }
            assertEquals("$presence", listOf("a" to listOf("agent", "build")), told(viewer("a", rows[0]), astray))
        }
    }

    @Test fun aHostThatLeadsElsewhereByNowTurnsToNothing() {
        fun TmuxUiState.moved() = copy(targetChanged = true)
        val here = viewer("a", rows[0])
        for (there in listOf(viewer("b", rows[1]) { moved() }, viewer("b", wanted = rows[1]) { moved() })) {
            assertEquals(listOf("a" to listOf("agent", "build")), told(here, there))
        }
        // What it lists can still be managed, and it knows where it is itself.
        val moved = viewer("a", rows[0]) { moved() }
        val coming = viewer("b", wanted = rows[1])
        assertEquals(RemotePlace(here = true, elsewhere = 2), listOf(moved, coming).place(moved, rows[0], front = null))
        assertEquals(RemotePlace(elsewhere = 1), listOf(moved, coming).place(moved, rows[1], front = null))
    }

    @Test fun aListThatComesUpLooksWhereTheOthersAre() {
        val list = viewer("b").state.snapshot
        fun late(host: String = "host", alive: Boolean = true, change: TmuxUiState.() -> TmuxUiState = { this }) =
            viewer("b", wanted = rows[1], host = host, alive = alive) { copy(snapshot = list).change() }
        fun looked(other: RemoteViewer) = listOf(viewer("a", rows[0]), other).toLookAt("a").map { it.id }
        assertEquals("its list may be older than its terminal", listOf("b"), looked(late()))
        for ((case, other) in mapOf(
            "still connecting" to viewer("b", wanted = rows[1]),
            "seen in there" to viewer("b", rows[1], wanted = rows[1]),
            "opened for none" to viewer("b"),
            "ended" to late(alive = false),
            "the same server by another entry" to late(host = "copy"),
            "its host leads elsewhere by now" to late { copy(targetChanged = true) },
        )) assertEquals(case, emptyList<String>(), looked(other))
    }

    @Test fun theSessionInFrontTellsAndOtherwiseTheLastThatAsked() {
        val old = viewer("a", rows[0], readAt = 1)
        val new = viewer("b", rows[1], readAt = 2, list = rows + TmuxSession("\$9", "new", 1, 1, 900))
        assertEquals(listOf("b" to listOf("build", "new")), told(old, new))
        assertEquals(listOf("a" to listOf("build")), told(old, new, front = "a"))
        // In front, but in a plain shell: another connection to the host knows.
        assertEquals(listOf("b" to listOf("api", "build", "new")), told(viewer("c", readAt = 3), new, front = "c"))
    }

    @Test fun nothingIsSaidOnceNobodyKnows() {
        for ((case, viewer) in mapOf(
            "in a plain shell" to viewer("a"),
            "ended" to viewer("a", rows[0], alive = false),
            "still looking" to viewer("a", rows[0]) { copy(phase = TmuxPhase.CHECKING) },
            "failed" to viewer("a", rows[0]) { copy(phase = TmuxPhase.ERROR) },
            "not installed" to viewer("a", rows[0]) { copy(phase = TmuxPhase.NOT_INSTALLED) },
            "never looked" to viewer("a", rows[0]) { copy(snapshot = null) },
            "not verified" to viewer("a", rows[0]) { copy(snapshot = snapshot?.copy(verified = false)) },
            "the host leads elsewhere by now" to viewer("a", rows[0]) { copy(targetChanged = true) },
            "cannot tell where it is" to viewer("a", rows[0]) { copy(presence = TmuxPresence.Unknown()) },
        )) assertEquals(case, emptyList<Any>(), told(viewer, front = "a"))
    }

    @Test fun onlyWhatCanBeTurnedToCountsAsOpen() {
        // A choice connects anew from another entry, another target or another network, so each has a list of its own.
        val here = viewer("a", rows[0])
        for (other in listOf(viewer("b", rows[1], host = "copy"), viewer("b", rows[1], target = "other"), viewer("b", rows[1], epoch = 2)))
            assertEquals(listOf("a" to listOf("agent", "build"), "b" to listOf("api", "build")), told(here, other))
    }

    @Test fun aRowTellsWhereItIsOpen() {
        val shared = rows[0].copy(clients = 4)
        val viewers = listOf(viewer("a", rows[0]), viewer("b", rows[0]), viewer("c", wanted = rows[1]))
        fun place(row: TmuxSession, front: String?) = viewers.place(viewers[0], row, front)
        assertEquals(RemotePlace(here = true, front = true, elsewhere = 2), place(shared, "a"))
        assertEquals(RemotePlace(here = true, front = false, elsewhere = 2), place(shared, null))
        assertEquals(RemotePlace(here = true, front = false, elsewhere = 1), place(rows[1], "a"))
        assertEquals(RemotePlace(elsewhere = 1), place(rows[2], "a"))
    }
}
