package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * The trust rules moved to the core. [LegacyTmuxRules] is the Kotlin implementation as it
 * stood before the move, copied verbatim; random frames around a valid one must agree.
 */
class TmuxIdentityOracleTest {
    private val boot = "0123abcd-0123-4567-89ab-0123456789ab"
    private val nonce = "0123456789abcdef0123456789abcdef"

    private fun <T> Random.pick(vararg items: T): T = items[nextInt(items.size)]

    private fun server(r: Random) = TmuxServerId(
        pid = r.pick(2L, 1L, 0L, 4242L),
        started = r.pick(1700000000L, 0L, -1L),
        socketPath = r.pick("/tmp/tmux-1000/default", "/tmp/tmux-1000/other", "relative", "/tmp/\u0007x", ""),
        bootId = r.pick(boot, "", "0123ABCD-0123-4567-89ab-0123456789ab", "bad"),
        startedTicks = r.pick(12345L, -1700000000000000L, 0L, -9_007_199_254_740_992L),
        socketDevice = r.pick(64769L, 0L, -1L),
        socketInode = r.pick(99L, 0L, -5L),
    )

    private fun ttyFor(r: Random, linux: Boolean) =
        if (r.nextInt(6) == 0) r.pick("/dev/pts/x", "/dev/tty1", "/dev/ttys", "/dev/pts/") else if (linux) "/dev/pts/${r.nextInt(3)}" else "/dev/ttys00${r.nextInt(3)}"

    private fun observation(r: Random): TmuxObservation {
        val s = if (r.nextInt(5) == 0) server(r) else TmuxServerId(4242, 1700000000, "/tmp/tmux-1000/default", boot, r.pick(12345L, -1700000000000000L), 64769, 99)
        val linux = s.startedTicks > 0
        val sessions = List(r.nextInt(4)) { i ->
            TmuxSession(
                id = r.pick("\$$i", "\$$i", "\$0", "$i", "\$x"),
                name = r.pick("main", "work$i", "a.b", "a:b", "", "名$i"),
                windows = r.pick(1, 2, 0),
                clients = r.pick(0, 1, -1),
                created = r.pick(1700000000L + i, 1700000000L, 0L),
            )
        }
        val clients = List(r.nextInt(4)) { i ->
            val sid = if (sessions.isNotEmpty() && r.nextInt(4) != 0) sessions[r.nextInt(sessions.size)] else null
            TmuxClient(
                identity = TmuxClientId(r.pick(100L + i, 100L, 1L), r.pick(1700000100L, 0L), ttyFor(r, linux)),
                sessionId = sid?.id ?: r.pick("\$9", "\$0"),
                sessionCreated = r.pick(sid?.created, null, 5L),
                pane = if (r.nextBoolean()) null else TmuxPane(
                    r.pick("%1", "%12345678901", "1"), r.pick("vim", "", "a\u2028b", "t".repeat(4097)),
                    r.pick(null, "/home/u", "rel", "/x\u0000"),
                ),
            )
        }
        val ownerTty = if (clients.isNotEmpty() && r.nextInt(3) != 0) clients[r.nextInt(clients.size)].identity.tty else ttyFor(r, linux)
        val owner = if (r.nextInt(5) == 0) null else TmuxOwnerProof(
            r.pick(nonce, nonce, "ABC", "0123456789abcdef0123456789abcdeg"), r.pick(321L, 1L), r.pick(1000L, -1L),
            r.pick(if (linux) 777L else -1700000000000001L, 0L, if (linux) -5L else 5L), ownerTty,
        )
        return TmuxObservation(
            kind = r.pick(TmuxProbeKind.READY, TmuxProbeKind.READY, TmuxProbeKind.NO_SERVER, TmuxProbeKind.ERROR),
            owner = owner,
            server = if (r.nextInt(8) == 0) null else s,
            sessions = sessions,
            clients = clients,
            peerBootId = r.pick(boot, boot, null, "bad", "0123abcd-0123-4567-89ab-0123456789ac"),
            defaultSocketPath = r.pick(null, s.socketPath, "/tmp/tmux-1000/default", "x"),
        )
    }

    @Test fun rulesAgreeWithTheLegacyImplementation() {
        val r = Random(20261212)
        val scopes = listOf(TmuxScope("stamp", "c1", 0), TmuxScope("stamp", "c1", 1), TmuxScope("other", "c1", 0))
        var bound = 0
        repeat(60_000) { i ->
            val o = observation(r)
            val expected = r.pick(nonce, null, "x")
            val requireOwner = r.nextBoolean()
            val socket = r.pick(null, "/tmp/tmux-1000/default", "/tmp/tmux-1000/other")
            assertEquals("verified $i $o", LegacyTmuxRules.verified(o, expected, requireOwner, socket),
                TmuxCoordinatorRules.verified(o, expected, requireOwner, socket))
            val scope = scopes[r.nextInt(scopes.size)]
            val binding = TmuxCoordinatorRules.binding(scope, o)
            assertEquals("binding $i $o", LegacyTmuxRules.binding(scope, o), binding)
            if (binding != null) bound++
            o.server?.let { assertEquals("strong $i", LegacyTmuxRules.strongServer(it), TmuxCoordinatorRules.strongServer(it)) }
            val last = binding ?: if (r.nextBoolean()) LegacyTmuxRules.binding(scope, observation(r)) else null
            val session = o.sessions.firstOrNull()
            val target = if (session != null && o.server != null) session.ref(o.server!!) else last?.session
            val intent = when (r.nextInt(3)) {
                0 -> TmuxIntent.None
                1 -> TmuxIntent.Restore(r.pick("main", "work1", "zz"))
                else -> target?.let { TmuxIntent.Open(it) } ?: TmuxIntent.None
            }
            val lastArg = if (r.nextBoolean()) last else null
            assertEquals("missing $i", LegacyTmuxRules.targetMissing(intent, lastArg, o), TmuxCoordinatorRules.targetMissing(intent, lastArg, o))
            if (target != null) {
                assertEquals("ref $i", LegacyTmuxRules.validRef(target), TmuxCoordinatorRules.validRef(target))
                val snapshot = TmuxSnapshot(scopes[r.nextInt(scopes.size)], r.pick(0L, 1L, 3L), o, r.nextBoolean())
                val selection = TmuxSelection(scopes[r.nextInt(scopes.size)], r.pick(0L, 1L, 2L, 5L), target,
                    r.pick(null, binding?.client, TmuxClientId(5, 5, "/dev/pts/9")))
                val requireCurrent = r.nextBoolean()
                val b = r.pick(binding, last, null)
                assertEquals("selection $i", LegacyTmuxRules.selectionMatches(selection, scope, snapshot, b, requireCurrent),
                    TmuxCoordinatorRules.selectionMatches(selection, scope, snapshot, b, requireCurrent))
            }
        }
        // The generator must reach the interesting branch, not only rejections.
        check(bound > 1_000) { "only $bound bindings" }
    }
}

private val tmuxTtyPatternLegacy = Regex("(?:/dev/pts/[0-9]+|/dev/ttys[0-9]+)")
private fun tmuxBirthMatchesTtyLegacy(birth: Long, tty: String): Boolean =
    tmuxTtyPatternLegacy.matches(tty) && when {
        birth > 0 -> tty.startsWith("/dev/pts/")
        birth in -9_007_199_254_740_991L..-1L -> tty.startsWith("/dev/ttys")
        else -> false
    }
private val TmuxServerId.witnessedLegacy: Boolean get() = bootId.isNotEmpty() &&
    (startedTicks > 0 || startedTicks in -9_007_199_254_740_991L..-1L) && socketInode > 0

private object LegacyTmuxRules {
    private val nonce = Regex("[a-f0-9]{32}")
    private val boot = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val tty = tmuxTtyPatternLegacy
    private val id = Regex("\\$[0-9]+")
    private val paneId = Regex("%[0-9]{1,10}")
    fun validNonce(value: String) = nonce.matches(value)
    fun strongServer(server: TmuxServerId) = server.witnessedLegacy && server.pid > 1 && server.started > 0 &&
        server.socketDevice >= 0 && boot.matches(server.bootId) && validSocket(server.socketPath)
    private fun validSocket(value: String) = value.startsWith('/') && value.none(Char::isISOControl)
    private fun validName(value: String) = value.isNotEmpty() && value.none(Char::isISOControl) && ':' !in value && '.' !in value
    fun validRef(ref: TmuxSessionRef) = strongServer(ref.server) && id.matches(ref.id) && ref.created > 0 && validName(ref.name)
    fun sameObject(a: TmuxSessionRef, b: TmuxSessionRef) = a.server == b.server && a.id == b.id && a.created == b.created
    private fun validPane(pane: TmuxPane) = paneId.matches(pane.id) &&
        safeSessionText(pane.title, SESSION_TITLE_LIMIT) &&
        (pane.path == null || (pane.path.startsWith('/') && safeSessionText(pane.path, SESSION_PATH_LIMIT)))

    fun verified(o: TmuxObservation, expectedNonce: String?, requireOwner: Boolean, socket: String?): Boolean {
        if (o.peerBootId?.let(boot::matches) != true) return false
        val owner = o.owner
        if (requireOwner && owner == null) return false
        if (owner != null && (owner.nonce != expectedNonce || !validNonce(owner.nonce) || owner.pid <= 1 ||
            owner.uid < 0 || !tmuxBirthMatchesTtyLegacy(owner.startedTicks, owner.tty))) return false
        return when (o.kind) {
            TmuxProbeKind.NO_SERVER -> o.server == null && o.sessions.isEmpty() && o.clients.isEmpty() &&
                o.defaultSocketPath?.let { validSocket(it) && (socket == null || socket == it) } == true
            TmuxProbeKind.READY -> {
                val server = o.server ?: return false
                strongServer(server) && server.bootId == o.peerBootId && (socket == null || socket == server.socketPath) &&
                    (o.defaultSocketPath == null || o.defaultSocketPath == server.socketPath) &&
                    o.sessions.isNotEmpty() && o.sessions.all { validRef(it.ref(server)) && it.windows > 0 && it.clients >= 0 } &&
                    o.sessions.map { it.id }.distinct().size == o.sessions.size &&
                    o.sessions.map { it.name }.distinct().size == o.sessions.size &&
                    (owner == null || (owner.startedTicks < 0) == (server.startedTicks < 0)) &&
                    o.clients.all { c -> c.identity.pid > 1 && c.identity.created > 0 && tmuxBirthMatchesTtyLegacy(server.startedTicks, c.identity.tty) &&
                        o.sessions.count { it.id == c.sessionId && (c.sessionCreated == null || it.created == c.sessionCreated) } == 1 &&
                        (c.pane == null || (c.sessionCreated != null && validPane(c.pane))) } &&
                    o.clients.map { it.identity.pid }.distinct().size == o.clients.size &&
                    o.clients.map { it.identity.tty }.distinct().size == o.clients.size
            }
            else -> false
        }
    }

    fun binding(scope: TmuxScope, o: TmuxObservation): TmuxBinding? {
        val owner = o.owner ?: return null
        val server = o.server ?: return null
        val client = o.clients.singleOrNull { it.identity.tty == owner.tty } ?: return null
        if (client.identity.pid <= 1 || client.identity.created <= 0 || !tty.matches(client.identity.tty)) return null
        val session = o.sessions.singleOrNull { it.id == client.sessionId } ?: return null
        return TmuxBinding(scope, owner, client.identity, session.ref(server))
    }

    fun selectionMatches(
        selection: TmuxSelection,
        scope: TmuxScope,
        snapshot: TmuxSnapshot,
        binding: TmuxBinding?,
        requireCurrent: Boolean,
    ): Boolean {
        if (selection.scope != scope || snapshot.scope != scope || !snapshot.verified ||
            selection.generation !in 1..snapshot.generation || snapshot.observation.server != selection.session.server ||
            !validRef(selection.session) || snapshot.observation.sessions.singleOrNull {
                sameObject(it.ref(selection.session.server), selection.session)
            } == null) return false
        if (requireCurrent || selection.expectedClient != null) {
            if (binding == null || binding.scope != scope || !sameObject(binding.session, selection.session)) return false
            if (selection.expectedClient != null && selection.expectedClient != binding.client) return false
        }
        return true
    }

    fun targetMissing(intent: TmuxIntent, last: TmuxBinding?, o: TmuxObservation): Boolean {
        // A new frame's actual client binding wins over the initial launch intent. Once bound,
        // lastBinding is only a frozen fallback; it is never reconciled globally by name or $0.
        if (last != null) return o.server != last.server || o.sessions.none { sameObject(it.ref(last.server), last.session) }
        return when (intent) {
            TmuxIntent.None -> false
            is TmuxIntent.Restore -> o.sessions.none { it.name == intent.name }
            is TmuxIntent.Open -> o.server != intent.target.server || o.sessions.none { sameObject(it.ref(intent.target.server), intent.target) }
        }
    }
}
