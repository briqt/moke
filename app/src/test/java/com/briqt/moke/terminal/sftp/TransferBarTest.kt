package com.briqt.moke.terminal.sftp

import com.briqt.moke.terminal.notifiedTransfer
import com.briqt.moke.ui.TransferBarVisitState
import com.briqt.moke.ui.selectTransferBarTask
import org.junit.Assert.*
import org.junit.Test

class TransferBarTest {
    @Test
    fun `the notification counts only what waits behind the transfer it names`() {
        fun task(name: String, state: TransferState) = TransferTask(id = name, hostId = "h", hostLabel = "h",
            direction = TransferDirection.DOWNLOAD, remotePath = "/$name", name = name, state = state)
        val running = task("a", TransferState.RUNNING)
        val queued = listOf(task("b", TransferState.QUEUED), task("c", TransferState.QUEUED))
        assertEquals(running to 0, notifiedTransfer(listOf(running)))
        assertEquals(running to 2, notifiedTransfer(listOf(queued[0], running, queued[1])))
        assertEquals(queued[0] to 1, notifiedTransfer(queued))
        assertEquals(null to 0, notifiedTransfer(emptyList()))
    }

    @Test
    fun `TransferBar eligibility hides stale DONE cancelled and foreign FAILED while showing active same-host FAILED and fresh DONE`() {
        fun task(id: String, hostId: String, state: TransferState, createdAt: Long): TransferTask = TransferTask(
            id = id,
            hostId = hostId,
            hostLabel = hostId,
            direction = TransferDirection.DOWNLOAD,
            remotePath = "/srv/$id",
            name = id,
            state = state,
            createdAt = createdAt,
        )

        val staleDone = task("stale-done", "h1", TransferState.DONE, 10L)
        val cancelled = task("cancelled", "h1", TransferState.CANCELLED, 20L)
        val foreignFailed = task("foreign-failed", "h2", TransferState.FAILED, 30L)

        // Re-entering FilesScreen on h1 with stale DONE, CANCELLED, and foreign-host FAILED shows nothing.
        assertNull(
            selectTransferBarTask(
                tasks = listOf(staleDone, cancelled, foreignFailed),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = emptySet(),
            )
        )

        // Same-host FAILED is shown on h1, hidden on h2, and hidden when dismissed.
        val sameHostFailed = task("same-failed", "h1", TransferState.FAILED, 40L)
        assertEquals(
            "same-failed",
            selectTransferBarTask(
                tasks = listOf(staleDone, foreignFailed, sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        assertNull(
            selectTransferBarTask(
                tasks = listOf(sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = setOf("same-failed"),
            )
        )

        // Fresh DONE (finished during this visit) shows while in recentDoneVisibleIds, then disappears after 3s expiry.
        val freshDone = task("fresh-done", "h1", TransferState.DONE, 50L)
        assertEquals(
            "fresh-done",
            selectTransferBarTask(
                tasks = listOf(staleDone, freshDone),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        assertNull(
            selectTransferBarTask(
                tasks = listOf(staleDone, freshDone),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = emptySet(), // 3s timer expired
                dismissedBarIds = emptySet(),
            )
        )

        // Active RUNNING / QUEUED tasks take priority over everything.
        val running = task("running-now", "h2", TransferState.RUNNING, 60L)
        assertEquals(
            "running-now",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed, freshDone, running),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Newer freshDone (createdAt >= hostFailed.createdAt) shows during 3s window, then falls back to hostFailed.
        assertEquals(
            "fresh-done",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed, freshDone),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        assertEquals(
            "same-failed",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed, freshDone),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = emptySet(), // 3s receipt expired -> falls back to older hostFailed
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Newer hostFailed (createdAt > freshDone.createdAt) wins over older freshDone.
        val newerFailed = task("newer-failed", "h1", TransferState.FAILED, 70L)
        assertEquals(
            "newer-failed",
            selectTransferBarTask(
                tasks = listOf(freshDone, newerFailed),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Ties in createdAt break in favor of the later list element.
        val tieFailEarly = task("tie-fail-1", "h1", TransferState.FAILED, 100L)
        val tieFailLate = task("tie-fail-2", "h1", TransferState.FAILED, 100L)
        assertEquals(
            "tie-fail-2",
            selectTransferBarTask(
                tasks = listOf(tieFailEarly, tieFailLate),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        val tieDoneEarly = task("tie-done-1", "h1", TransferState.DONE, 100L)
        val tieDoneLate = task("tie-done-2", "h1", TransferState.DONE, 100L)
        assertEquals(
            "tie-done-2",
            selectTransferBarTask(
                tasks = listOf(tieFailEarly, tieDoneEarly, tieDoneLate),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("tie-done-1", "tie-done-2"),
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Hoisted TransferBarVisitState keeps dismissals across Files <-> FileViewer and clears synchronously on resume.
        val visit = TransferBarVisitState(initialDoneIds = setOf("stale-done"))
        visit.dismiss(listOf("same-failed"))
        assertNull(
            selectTransferBarTask(
                tasks = listOf(sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = visit.initialDoneIds,
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = visit.dismissedBarIds,
            )
        )
        visit.clearDismissedAndExpired("same-failed")
        assertEquals(
            "same-failed",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = visit.initialDoneIds,
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = visit.dismissedBarIds,
            )?.id,
        )
    }
}
