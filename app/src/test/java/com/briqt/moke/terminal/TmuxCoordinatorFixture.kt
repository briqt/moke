package com.briqt.moke.terminal

import kotlinx.coroutines.flow.MutableStateFlow

abstract class TmuxCoordinatorFixture {
    protected val scope = TmuxScope("target-a", "connection-a", 4)
    protected val nonce = "a".repeat(32)
    protected val boot = "12345678-1234-1234-1234-123456789abc"
    protected val server = TmuxServerId(90, 100, "/tmp/tmux-1000/default", boot, 200, 7, 800)
    protected val first = TmuxSession("\$0", "first", 1, 1, 1000)
    protected val second = TmuxSession("\$1", "second", 1, 1, 1001)
    protected val owner = TmuxOwnerProof(nonce, 70, 1000, 150, "/dev/pts/2")
    protected val client = TmuxClient(TmuxClientId(80, 900, owner.tty), first.id)
    protected val otherClient = TmuxClient(TmuxClientId(81, 901, "/dev/pts/3"), second.id)
    protected val p = "__MOKE_TMUX_V1__|"

    protected fun observed(
        kind: TmuxProbeKind = TmuxProbeKind.READY,
        owner: TmuxOwnerProof? = this.owner,
        sessions: List<TmuxSession> = listOf(first, second),
        clients: List<TmuxClient> = listOf(client, otherClient),
        server: TmuxServerId = this.server,
    ) = TmuxObservation(kind, owner, server.takeIf { kind == TmuxProbeKind.READY },
        sessions.takeIf { kind == TmuxProbeKind.READY }.orEmpty(),
        clients.takeIf { kind == TmuxProbeKind.READY }.orEmpty(),
        peerBootId = boot, defaultSocketPath = server.socketPath)

    protected fun serverRow(s: TmuxServerId) =
        "${s.pid}|${s.started}|${s.startedTicks}|${s.socketDevice}|${s.socketInode}|${s.bootId}|${s.socketPath}"

    protected fun frame(o: TmuxObservation, request: String): String = buildString {
        append("${p}BEGIN|$request\n")
        o.peerBootId?.let { append("${p}PEER|$it\n") }
        o.owner?.let { append("${p}OWNER|${it.nonce}|${it.pid}|${it.uid}|${it.startedTicks}|${it.tty}\n") }
        o.defaultSocketPath?.let { append("${p}DEFAULT_SOCKET|$it\n") }
        o.server?.let { append("${p}SERVER|${serverRow(it)}\n") }
        o.sessions.forEach { append("${p}SESSION|${it.id}|${it.created}|${it.windows}|${it.clients}|${it.name}\n") }
        o.clients.forEach {
            val pane = it.pane
            if (pane == null) append("${p}CLIENT|${it.identity.pid}|${it.identity.created}|${it.sessionId}|${it.identity.tty}\n")
            else {
                fun encode(value: String) = value.replace("%", "%25").replace("|", "%7C")
                append("${p}CLIENT_PANE|${it.identity.pid}|${it.identity.created}|${it.sessionId}|${it.sessionCreated}|${it.identity.tty}|${pane.id}|${encode(pane.title)}|${encode(pane.path.orEmpty())}|${if (pane.inMode) 1 else 0}|${encode(pane.command.orEmpty())}|${pane.windowPanes}\n")
            }
        }
        append("${p}KIND|${o.kind}\n${p}END|$request|0\n")
    }

    protected fun ack(code: TmuxOperationCode = TmuxOperationCode.OK, created: TmuxSessionRef? = null): String = buildString {
        append("${p}OP_BEGIN\n")
        created?.let {
            append("${p}SERVER|${serverRow(it.server)}\n")
            append("${p}CREATED|${it.id}|${it.created}|1|0|${it.name}\n")
        }
        append("${p}RESULT|$code\n${p}OP_END|0\n")
    }

    protected inner class FakeBridge : TmuxCoordinator.Bridge {
        var observation = observed()
        var output: ((String) -> String?)? = null
        var commandObservation: ((String, String) -> TmuxObservation)? = null
        var operationOutput: String? = ack()
        var beforeObserve: suspend () -> Unit = {}
        var beforeOperation: suspend () -> Unit = {}
        val observations = mutableListOf<String>()
        val operations = mutableListOf<String>()
        override suspend fun observe(command: String): String? {
            observations += command
            beforeObserve()
            val request = Regex("__MOKE_TMUX_V1__\\|BEGIN\\|([A-Za-z0-9_-]+)").find(command)!!.groupValues[1]
            return if (output != null) output!!.invoke(request) else
                frame(commandObservation?.invoke(command, request) ?: observation, request)
        }
        override suspend fun operation(command: String): String? {
            operations += command
            beforeOperation()
            return operationOutput
        }
    }

    protected inner class Fixture(
        intent: TmuxIntent = TmuxIntent.None,
        required: Boolean = true,
        injectObservation: Boolean = false,
        initial: TmuxUiState = TmuxUiState(),
        source: TmuxScope = scope,
        proof: TmuxOwnerProof = owner,
        onPublished: (TmuxUiState) -> Unit = {},
    ) {
        var ready = true
        var alive = true
        var currentNonce: String? = proof.nonce
        var now = 10L
        val bridge = FakeBridge().apply { observation = observed(owner = proof) }
        val state = MutableStateFlow(initial)
        val coordinator = TmuxCoordinator(source, intent, bridge,
            { currentNonce }, required, { ready }, { alive }, state, { it.name }, { now },
            if (injectObservation) { _, _ -> bridge.observation } else TmuxRemote::parseObservation,
            onPublished = onPublished)
        suspend fun select(session: TmuxSession = first): TmuxSelection {
            coordinator.refresh()
            return state.value.selectionFor(session)!!
        }
        fun ended(): TmuxPresence.Ended = state.value.presence as TmuxPresence.Ended
    }
}
