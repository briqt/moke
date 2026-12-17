package com.briqt.moke.ui

import com.briqt.moke.terminal.*
import org.junit.Assert.*
import org.junit.Test

// type: file-browser terminal directory isolation regression tests
class TerminalPathProbeTest {
    private val source = TmuxScope("target-a", "connection-a", 2)
    private val boot = "12345678-1234-1234-1234-123456789abc"
    private val server = TmuxServerId(90, 100, "/tmp/private-tmux/socket", boot, 200, 7, 800)
    private val session = TmuxSession("\$4", "metadata-not-a-target", 1, 1, 1000)
    private val owner = TmuxOwnerProof("a".repeat(32), 70, 1000, 150, "/dev/pts/2")
    private val client = TmuxClientId(80, 900, owner.tty)
    private val binding = TmuxBinding(source, owner, client, session.ref(server))
    private val observation = TmuxObservation(TmuxProbeKind.READY, owner, server, listOf(session),
        listOf(TmuxClient(client, session.id)), peerBootId = boot, defaultSocketPath = server.socketPath)
    private val state = TmuxUiState(canManage = true, phase = TmuxPhase.READY, sessions = listOf(session),
        snapshot = TmuxSnapshot(source, 3, observation, true), presence = TmuxPresence.Attached(binding), lastBinding = binding)

    @Test fun sameTargetCanUseVerifiedExactBinding() {
        assertEquals(binding, TerminalPathProbe.capture(source, source.targetStamp, state))
    }

    @Test fun sameHostIdWithChangedDestinationMustNotQueryOldTerminalCwd() {
        assertNull(TerminalPathProbe.capture(source, "target-b", state))
    }

    @Test fun changedConnectionOrNetworkEpochIsNotTheSourceBinding() {
        for (other in listOf(source.copy(connectionId = "other"), source.copy(networkEpoch = 3), source.copy(targetStamp = "other"))) {
            assertNull(TerminalPathProbe.capture(other, other.targetStamp, state))
        }
    }

    @Test fun unknownOrEndedStateAndUnverifiedCacheCannotSupplyCwd() {
        for (candidate in listOf(state.copy(presence = TmuxPresence.Unknown()),
            state.copy(presence = TmuxPresence.Ended(binding)), state.copy(snapshot = state.snapshot!!.copy(verified = false)),
            state.copy(targetChanged = true))) {
            assertNull(TerminalPathProbe.capture(source, source.targetStamp, candidate))
        }
    }

    @Test fun snapshotMustContainTheSameServerSessionBirthAndCurrentClient() {
        for (o in listOf(observation.copy(server = server.copy(socketInode = 999)),
            observation.copy(sessions = listOf(session.copy(created = session.created + 1))),
            observation.copy(clients = listOf(TmuxClient(client.copy(created = 999), session.id))),
            observation.copy(clients = listOf(TmuxClient(client, "\$9"))))) {
            assertNull(TerminalPathProbe.capture(source, source.targetStamp, state.copy(snapshot = state.snapshot!!.copy(observation = o))))
        }
    }

    @Test fun foreignSnapshotOrChangedOwnerProofCannotSupplyCwd() {
        val base = requireNotNull(state.snapshot)
        for (snapshot in listOf(base.copy(scope = source.copy(networkEpoch = 9)),
            base.copy(observation = observation.copy(owner = owner.copy(startedTicks = 999))),
            base.copy(observation = observation.copy(peerBootId = "87654321-1234-1234-1234-123456789abc")),
            base.copy(observation = observation.copy(clients = listOf(TmuxClient(client, session.id),
                TmuxClient(client.copy(pid = 99), session.id)))))) {
            assertNull(TerminalPathProbe.capture(source, source.targetStamp, state.copy(snapshot = snapshot)))
        }
    }

    @Test fun renameIsMetadataButClientSwitchInvalidatesCapturedCwd() {
        val renamed = session.copy(name = "new-metadata").ref(server)
        assertTrue(TerminalPathProbe.stillCurrent(binding, binding.copy(session = renamed)))
        assertFalse(TerminalPathProbe.stillCurrent(binding, binding.copy(session = renamed.copy(id = "\$8"))))
        assertFalse(TerminalPathProbe.stillCurrent(binding, binding.copy(client = client.copy(created = 999))))
        assertFalse(TerminalPathProbe.stillCurrent(binding, null))
    }

    private fun paneState(id: String = "%1", path: String = "/first", title: String = "task", generation: Long = 3): TmuxUiState =
        state.copy(currentPane = TmuxPaneSnapshot(binding, generation, TmuxPane(id, title, path)),
            snapshot = state.snapshot!!.copy(generation = generation, observation = observation.copy(
            clients = listOf(TmuxClient(client, session.id, session.created, TmuxPane(id, title, path))))))

    @Test fun jointPaneObservationIsTheOnlyFileDirectoryHint() {
        val sample = TerminalPathProbe.capturePane(source, source.targetStamp, paneState())!!
        assertEquals("/first", sample.pane.path)
        assertNull(TerminalPathProbe.capturePane(source, "other-account", paneState()))
        assertNull(TerminalPathProbe.capturePane(source, source.targetStamp, state))
        assertNull(TerminalPathProbe.capturePane(source, source.targetStamp, TmuxUiState()))
    }

    @Test fun paneSwitchOrDirectoryChangeWhileCanonicalizingRejectsOldHint() {
        val sample = TerminalPathProbe.capturePane(source, source.targetStamp, paneState())!!
        for (changed in listOf(paneState(id = "%2", generation = 4), paneState(path = "/second", generation = 4))) {
            assertFalse(TerminalPathProbe.stillCurrentPane(sample,
                TerminalPathProbe.capturePane(source, source.targetStamp, changed)))
        }
        assertFalse(TerminalPathProbe.stillCurrentPane(sample, null))
    }

    @Test fun newerSamePanePathMayRefreshItsTitleWithoutLosingTheFileHint() {
        val sample = TerminalPathProbe.capturePane(source, source.targetStamp, paneState())!!
        assertTrue(TerminalPathProbe.stillCurrentPane(sample,
            TerminalPathProbe.capturePane(source, source.targetStamp, paneState(title = "new task", generation = 4))))
        assertFalse(TerminalPathProbe.stillCurrentPane(sample,
            TerminalPathProbe.capturePane(source, source.targetStamp, paneState(generation = 2))))
    }

    private fun observed(pane: TmuxPane, b: TmuxBinding = binding, generation: Long = 3) = TmuxPaneSnapshot(b, generation, pane)

    @Test fun aPaneDirectoryVouchesOnlyAloneInItsWindowWithItsShellShowing() {
        assertFalse(TmuxPane("%1", "t", "/work", "bash").vouchesForOutput)
        val shell = TmuxPane("%1", "t", "/work", "bash", windowPanes = 1)
        val directory = TerminalDirectory.pane(observed(shell))!!
        assertTrue(directory.pane && directory.ready)
        assertEquals("/work", directory.path)
        assertNotNull(TerminalDirectory.usablePaneKey(observed(shell)))
        // Output in another pane of the window (for example below a rule) is copy only.
        for (pane in listOf(shell.copy(windowPanes = 2), shell.copy(command = "ssh"), shell.copy(inMode = true))) {
            assertFalse(TerminalDirectory.pane(observed(pane))!!.ready)
            assertNull(TerminalDirectory.usablePaneKey(observed(pane)))
        }
        assertNull(TerminalDirectory.pane(observed(shell.copy(path = "relative"))))
        assertNull(TerminalDirectory.usablePaneKey(null))
    }

    @Test fun aPaneDirectoryKeyHoldsTheStrongIdentityButNotTheGeneration() {
        val shell = TmuxPane("%1", "t", "/work", "bash", windowPanes = 1)
        val key = TerminalDirectory.usablePaneKey(observed(shell))
        assertEquals(key, TerminalDirectory.usablePaneKey(observed(shell.copy(title = "new"), generation = 9)))
        // The same pane number and path through another server, session, client or owner is another pane.
        val other = server.copy(pid = 91)
        for (b in listOf(binding.copy(session = session.ref(other)), binding.copy(session = session.copy(created = 1).ref(server)),
            binding.copy(client = client.copy(pid = 81)), binding.copy(owner = owner.copy(pid = 71)),
            binding.copy(scope = source.copy(connectionId = "connection-b")))) {
            assertNotEquals(key, TerminalDirectory.usablePaneKey(observed(shell, b)))
        }
        assertNotEquals(key, TerminalDirectory.usablePaneKey(observed(shell.copy(id = "%2"))))
        assertNotEquals(key, TerminalDirectory.usablePaneKey(observed(shell.copy(path = "/other"))))
    }
}
