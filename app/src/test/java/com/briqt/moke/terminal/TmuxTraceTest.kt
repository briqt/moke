package com.briqt.moke.terminal

import com.briqt.moke.terminal.attach.AttachmentInputTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

@RunWith(Parameterized::class)
class TmuxTraceTest(private val scenario: String) : TmuxCoordinatorFixture() {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun scenarios() = listOf("01-pane", "02-refresh", "03-rename", "04-eof",
            "05-close", "06-create", "07-choice", "08-scroll")
    }

    private val rows = mutableListOf<JSONObject>()
    private var counts = JSONObject()
    private fun count(key: String) { counts.put(key, counts.optInt(key) + 1) }
    private var seq = 0
    private val a = "a"
    private val b = "b"
    private val target = first.ref(server)
    private val created = TmuxSessionRef(server, "\$2", 1100, "new")

    private fun event(id: String, type: String, vararg data: Pair<String, Any?>, expected: Boolean = false) {
        val body = JSONObject().put("type", type)
        for ((key, value) in data) body.put(key, value ?: JSONObject.NULL)
        rows += JSONObject().put("id", id).put(if (expected) "expected" else "recorded", body)
            .put("counts", JSONObject(counts.toString()))
    }

    private fun expect(id: String, type: String, vararg data: Pair<String, Any?>) =
        event(id, type, *data, expected = true)

    // A branch reuses the first "after" rows. Its suffix only specifies observable expectations.
    private fun fork(id: String, after: Int, name: String) {
        val prefix = rows[after - 1].getJSONObject("counts")
        counts = JSONObject(prefix.toString())
        expect(id, "fork", "after" to after, "name" to name)
    }

    private fun TmuxSessionRef.refData() = JSONArray(listOf(serverRow(server), id, created, name))
    private fun TmuxSelection.data() = JSONObject().put("target", session.refData()).put("generation", generation)
        .put("client", expectedClient?.let { JSONArray(listOf(it.pid, it.created, it.tty)) })

    private fun TmuxBinding.data() = JSONArray().put(session.refData()).put(owner.nonce)
        .put(owner.pid).put(owner.uid).put(owner.startedTicks).put(owner.tty)
        .put(client.pid).put(client.created).put(client.tty)

    private fun TmuxPaneSnapshot.data() = JSONArray(listOf(generation, pane.id, pane.title, pane.path,
        pane.command, pane.inMode, pane.windowPanes))

    private fun TmuxUiState.data(): JSONObject {
        val flags = buildList {
            if (busy) add("busy")
            if (refreshing) add("refreshing")
            if (snapshot?.verified == true) add("verified")
            if (restoreMissing) add("missing")
            if (targetChanged) add("changed")
            if (canStartNewConnection) add("canOpen")
            if (canManage) add("canManage")
            if (canCreate) add("canCreate")
            if ((presence as? TmuxPresence.Ended)?.remoteEnded == true) add("remoteEnded")
        }
        return JSONObject().put("phase", phase.name).put("presence", presence.javaClass.simpleName)
            .put("reason", (presence as? TmuxPresence.Unknown)?.reason?.name)
            .put("problem", message).put("flags", JSONArray(flags))
            .put("generation", snapshot?.generation).put("server", snapshot?.observation?.server?.let(::serverRow))
            .put("sessions", JSONArray(sessions.map { listOf(it.id, it.created, it.name, it.windows, it.clients) }))
            .put("current", currentBinding?.data()).put("last", lastBinding?.data()).put("pane", currentPane?.data())
    }

    private fun attached(row: TmuxSession = first, proof: TmuxOwnerProof = owner): TmuxObservation {
        val c = TmuxClient(TmuxClientId(proof.pid + 10, proof.pid + 830, proof.tty), row.id)
        val pane = TmuxPane("%1", "title", "/work", "sh", windowPanes = 1)
        val clients = buildList {
            add(c.copy(sessionCreated = row.created, pane = pane))
            if (scenario == "03-rename") add(if (proof == owner) otherClient.copy(sessionId = first.id) else client)
            if (scenario == "07-choice" && proof != owner) {
                add(if (row == second) TmuxClient(TmuxClientId(82, 902, "/dev/pts/4"), first.id) else otherClient)
            }
        }
        return observed(owner = proof, sessions = listOf(first, second).map { session ->
            session.copy(clients = clients.count { it.sessionId == session.id })
        }, clients = clients)
    }

    private inner class Connection(val id: String = a, seed: Boolean = false, stamp: String = "route") {
        val key = TmuxScope(stamp, id, 4)
        val proof = when (id) {
            a -> owner
            b -> owner.copy(nonce = id.repeat(32), pid = 71, startedTicks = 151, tty = otherClient.identity.tty)
            else -> owner.copy(nonce = id.repeat(32), pid = 72, startedTicks = 152, tty = "/dev/pts/4")
        }
        val input = AttachmentInputTracker()
        val fixture: Fixture
        val coordinator get() = fixture.coordinator
        val bridge get() = fixture.bridge
        val state get() = fixture.state.value
        val selection get() = checkNotNull(state.selectionFor(
            state.sessions.single { it.id == state.currentBinding?.session?.id }))
        var pauseRead: CompletableDeferred<Unit>? = null
        var pauseWrite: CompletableDeferred<Unit>? = null
        var failRead = false

        init {
            val observation = attached(if (scenario == "07-choice" && id == b) second else first, proof)
            val initial = if (seed) {
                val binding = checkNotNull(TmuxCoordinatorRules.binding(key, observation))
                TmuxUiState(phase = TmuxPhase.READY, sessions = observation.sessions,
                    snapshot = TmuxSnapshot(key, 1, observation, true),
                    presence = TmuxPresence.Attached(binding), lastBinding = binding)
            } else TmuxUiState()
            event(id, "register", "stamp" to stamp, "epoch" to key.networkEpoch, "nonce" to proof.nonce,
                "seed" to if (seed) frame(observation, "seed") else null)
            fixture = Fixture(initial = initial, source = key, proof = proof, onPublished = { publish(it) })
            bridge.observation = observation
            bridge.beforeObserve = {
                count("read")
                event(id, "observe")
                pauseRead?.await()
            }
            bridge.output = { request ->
                val reply = if (failRead) null else frame(bridge.observation, request)
                event(id, "observed", "frame" to reply)
                reply
            }
            bridge.beforeOperation = {
                val (kind, command) = when (scenario) {
                    "03-rename" -> "rename" to TmuxRemote.rename(target, "beta")
                    "04-eof", "05-close" -> "kill" to TmuxRemote.kill(target)
                    "06-create" -> "create" to TmuxRemote.create(created.name, server.socketPath)
                    "08-scroll" -> "detach" to TmuxRemote.detach(second.ref(server))
                    else -> throw AssertionError("Unexpected control write in $scenario")
                }
                assertEquals(TmuxRemote.guardPeer(proof.nonce, true, boot, command),
                    bridge.operations.last())
                count("write")
                event(id, "operate", "kind" to kind)
                pauseWrite?.await()
                event(id, "operated", "frame" to bridge.operationOutput)
            }
        }

        private fun publish(value: TmuxUiState, external: Boolean = false) {
            val pane = value.currentPane
            event(id, "published", "seq" to ++seq, "state" to value.data(),
                "revision" to input.observe(pane), "directory" to (TerminalDirectory.usablePaneKey(pane) != null),
                expected = external)
        }

        fun scrollFailure() {
            fixture.state.value = state.copy(message = TmuxProblem.RESULT_UNKNOWN.name)
            expect(id, "scrollFailure", "problem" to state.message)
            publish(state, external = true)
        }

        fun invalidate(network: Boolean = false) {
            expect(id, if (network) "networkInvalidated" else "routeChanged")
            fixture.state.value = state.copy(targetChanged = true, canStartNewConnection = false)
            publish(state, external = true)
        }

        suspend fun refresh(label: String = "refresh") {
            event(id, "refresh", "request" to label)
            event(id, "return", "request" to label, "value" to coordinator.refresh().data())
        }

        suspend fun validate(selected: TmuxSelection = selection, current: Boolean = true): Boolean {
            event(id, "validate", "selection" to selected.data(), "requireCurrent" to current)
            val result = coordinator.validateSelection(selected, requireCurrent = current)
            event(id, "return", "request" to "validate", "value" to result)
            return result
        }
    }

    private suspend fun pane() {
        val c = Connection()
        c.refresh()
        c.failRead = true
        c.refresh()
        c.failRead = false
        c.refresh()
        c.invalidate()
    }

    private suspend fun refresh() = coroutineScope {
        val c = Connection()
        val gate = CompletableDeferred<Unit>()
        c.pauseRead = gate
        val poll = async(start = CoroutineStart.UNDISPATCHED) { c.refresh("poll") }
        repeat(2) { c.refresh("overlap$it") }
        val fresh = async(start = CoroutineStart.UNDISPATCHED) {
            event(a, "freshPane")
            event(a, "return", "request" to "freshPane", "value" to c.coordinator.freshPane()?.data())
        }
        check(!poll.isCompleted && !fresh.isCompleted)
        event(a, "releaseRead")
        gate.complete(Unit)
        poll.await()
        fresh.await()
    }

    private suspend fun rename() = coroutineScope {
        val actor = Connection(seed = true)
        val peer = Connection(b, seed = true)
        val gate = CompletableDeferred<Unit>()
        peer.pauseRead = gate
        val old = async(start = CoroutineStart.UNDISPATCHED) { peer.refresh() }
        val selected = actor.selection
        event(a, "rename", "selection" to selected.data(), "name" to "beta")
        val ok = actor.coordinator.rename(selected, "beta")
        event(a, "return", "request" to "rename", "value" to ok)
        if (ok) for (c in listOf(actor, peer)) {
            expect(c.id, "broadcast", "target" to selected.session.refData(), "name" to "beta")
            c.coordinator.renamed(selected.session, "beta")
        }
        event(b, "releaseRead")
        gate.complete(Unit)
        old.await()
    }

    private suspend fun endCurrent(close: Boolean) = coroutineScope {
        val c = Connection(seed = true)
        val selected = c.selection
        val gate = CompletableDeferred<Unit>()
        c.pauseWrite = gate
        val action = async(start = CoroutineStart.UNDISPATCHED) {
            check(c.validate())
            event(a, "kill", "selection" to selected.data())
            event(a, "return", "request" to "kill", "value" to c.coordinator.kill(selected))
        }
        check(!action.isCompleted && c.bridge.operations.size == 1)
        val prefix = rows.size - 1 // Stop before the bridge receives the write.
        val signal = if (close) "close" else "eof"
        event(a, signal)
        if (close) c.coordinator.close() else c.coordinator.dataEnded()
        val endedBeforeReply = c.state
        gate.complete(Unit)
        action.await()
        fork(a, prefix, "beforeClaim")
        expect(a, signal)
        expect(a, "claim", "accepted" to false)
        expect(a, "return", "request" to "kill", "value" to false)
        expect(a, "finalState", "state" to endedBeforeReply.copy(busy = false).data())
    }

    private suspend fun create() {
        val source = Connection(seed = true)
        source.bridge.observation = observed(TmuxProbeKind.NO_SERVER)
        source.refresh()
        check(source.state.restoreMissing)
        expect(a, "createRequested", "name" to created.name)
        count("tempOpen")
        expect(b, "openTemp", "source" to a, "columns" to 80, "rows" to 24)
        val prefix = rows.size
        val temp = Connection(b)
        count("preflight")
        expect(b, "ready", "capability" to "Supported")
        temp.bridge.observation = observed(TmuxProbeKind.NO_SERVER, owner = temp.proof)
        temp.refresh("ready")
        temp.bridge.operationOutput = ack(created = created)
        event(b, "create", "name" to created.name)
        val result = temp.coordinator.create(created.name)
        event(b, "return", "request" to "create", "value" to result?.refData())
        expect(a, "openSession", "destination" to "destination", "target" to checkNotNull(result).refData())
        count("tempClose")
        expect(b, "disposeTemp")
        temp.coordinator.close()
        expect(a, "return", "request" to "createRequested", "value" to "destination")
        fork(b, prefix, "cancelBeforeHandoff")
        expect(a, "cancel")
        expect(b, "lateOpen")
        count("tempClose")
        expect(b, "disposeTemp", "owner" to "host")
        expect(a, "return", "request" to "createRequested", "value" to null)
    }

    private suspend fun choice() = coroutineScope {
        val tickets = TmuxChoiceTickets()
        val host = "shared"
        val old = Connection(seed = true, stamp = "old")
        val recent = Connection(b, seed = true)
        val candidate = Connection("c", seed = true)
        val previous = tickets.issue(host)
        event(a, "issue", "host" to host, "ticket" to previous)
        var oldAssigned = 0L
        val claimed = tickets.claim(host, previous) { oldAssigned = previous }
        event(a, "claimTicket", "ticket" to previous, "accepted" to claimed, "assigned" to oldAssigned)
        fun select(source: Connection, row: TmuxSession): TmuxSelection {
            val selected = checkNotNull(source.state.selectionFor(row))
            expect(source.id, "selectRequested", "host" to host, "mode" to "reuseOrOpen",
                "selection" to selected.data())
            return selected
        }
        val oldSelection = select(old, second)
        val firstTicket = tickets.issue(host)
        event(a, "issue", "host" to host, "ticket" to firstTicket)
        val gate = CompletableDeferred<Unit>()
        old.pauseRead = gate
        val late = async(start = CoroutineStart.UNDISPATCHED) {
            old.validate(oldSelection, current = false)
        }
        val newSelection = select(recent, first)
        val ticket = tickets.issue(host)
        event(b, "issue", "host" to host, "ticket" to ticket)
        check(recent.validate(newSelection, current = false))
        val eligible = TmuxLaunchPolicy.canReuse(host, recent.key.targetStamp, target, host, true, candidate.state)
        event(candidate.id, "canReuse", "target" to target.refData(), "value" to eligible)
        check(eligible && candidate.validate())
        var assigned = 0L
        val accepted = tickets.claim(host, ticket) { assigned = ticket }
        event(candidate.id, "claimTicket", "ticket" to ticket, "accepted" to accepted, "assigned" to assigned)
        expect(candidate.id, "rememberPrepare", "ticket" to assigned, "target" to target.refData())
        val prefix = rows.size
        count("remember")
        expect(candidate.id, "rememberCommit", "accepted" to true)
        expect(b, "return", "request" to "select", "value" to candidate.id)
        event(a, "invalidateTicket", "ticket" to oldAssigned, "revoked" to tickets.invalidate(host, oldAssigned))
        old.invalidate(network = true)
        event(a, "releaseRead")
        gate.complete(Unit)
        late.await()
        event(a, "claimTicket", "ticket" to firstTicket, "accepted" to tickets.claim(host, firstTicket) {
            oldAssigned = firstTicket
        }, "assigned" to oldAssigned)
        event(candidate.id, "isCurrent", "ticket" to ticket, "value" to tickets.isCurrent(host, ticket))
        expect(a, "return", "request" to "select", "value" to null)
        fork(candidate.id, prefix, "issueBeforeAssignment")
        expect(host, "issue", "host" to host, "ticket" to ticket + 1)
        expect(candidate.id, "rememberCommit", "accepted" to false)
        expect(b, "return", "request" to "select", "value" to candidate.id)
    }

    private suspend fun scroll() = coroutineScope {
        val c = Connection()
        val gate = CompletableDeferred<Unit>()
        val tracker = SessionTmuxTracker(c.key) { _, binding ->
            event(a, "scrollAttempt", "target" to binding.session.refData())
            check(c.validate())
            count("scroll")
            expect(a, "scrollWrite", "target" to binding.session.refData())
            val firstWrite = counts.getInt("scroll") == 1
            if (firstWrite) gate.await()
            expect(a, "scrollReply", "frame" to if (firstWrite) null else ack())
            if (firstWrite && c.state.currentBinding == binding) c.scrollFailure()
        }
        suspend fun track() {
            event(a, "track", "enabled" to true)
            event(a, "return", "request" to "track", "value" to tracker.observe(c.state, true)?.data())
        }
        c.refresh()
        val pending = async(start = CoroutineStart.UNDISPATCHED) { track() }
        check(!pending.isCompleted)
        val other = checkNotNull(c.state.selectionFor(second))
        event(a, "detach", "selection" to other.data())
        val detached = c.coordinator.detach(other)
        event(a, "return", "request" to "detach", "value" to detached)
        check(detached && !pending.isCompleted)
        expect(a, "managementDuringScroll", "completed" to true, "scrollPending" to true)
        gate.complete(Unit)
        pending.await()
        c.bridge.observation = observed(sessions = listOf(first, second).map { it.copy(clients = 0) },
            clients = emptyList())
        c.refresh()
        track()
        for (row in listOf(first, second, first)) {
            c.bridge.observation = attached(row)
            c.refresh()
            track()
        }
    }

    private fun json(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + json(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { json(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    @Test fun trace() = runBlocking {
        withTimeout(10_000) {
            when (scenario) {
                "01-pane" -> pane()
                "02-refresh" -> refresh()
                "03-rename" -> rename()
                "04-eof" -> endCurrent(false)
                "05-close" -> endCurrent(true)
                "06-create" -> create()
                "07-choice" -> choice()
                "08-scroll" -> scroll()
                else -> error(scenario)
            }
        }
        val file = "$scenario.jsonl"
        val output = File("build/tmux-traces/$file")
        checkNotNull(output.parentFile).mkdirs()
        val actual = rows.map(::json)
        output.writeText(actual.joinToString("\n", postfix = "\n"))
        val expected = checkNotNull(javaClass.getResourceAsStream("/tmux-traces/$file")) { file }
            .bufferedReader().use { it.readLines() }
        assertEquals("$file event count", expected.size, actual.size)
        actual.forEachIndexed { index, line ->
            assertEquals("$file event ${index + 1}", expected[index], line)
        }
    }
}
