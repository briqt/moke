package com.briqt.moke.terminal

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * The tmux reply parsers as they were written in Kotlin before moving to the core, extracted
 * verbatim as an oracle. Valid frames and random corruptions of them must parse identically.
 */
private object LegacyTmuxWire {
    private const val P = "__MOKE_TMUX_V1__|"
    private val noncePattern = Regex("[a-f0-9]{32}")
    private val requestPattern = Regex("[A-Za-z0-9_-]{1,96}")
    private val bootPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val idPattern = Regex("\\$[0-9]+")
    private val ttyPattern = tmuxTtyPattern
    private val panePattern = Regex("%[0-9]{1,10}")
    private val termPattern = Regex("[A-Za-z0-9._-]{1,32}")
    private fun text(value: String) = value.isNotEmpty() && value.none { it.isISOControl() }
    private fun name(value: String) = text(value) && ':' !in value && '.' !in value
    fun parsePaneCwd(output: String): String? {
            val rows = frame(output, "CWD_BEGIN", "CWD_END|0") ?: return null
            var path: String? = null
            for (row in rows) {
                when {
                    row == "SKIP" -> Unit
                    row.startsWith("PATH|") -> {
                        val value = row.removePrefix("PATH|")
                        if (path != null || !text(value) || !value.startsWith('/')) return null
                        path = value
                    }
                    else -> return null
                }
            }
            return path
        }
    fun parseShellCwd(output: String, expectedNonce: String, expectedOwner: TmuxOwnerProof? = null): String? {
            if (!noncePattern.matches(expectedNonce)) return null
            val rows = frame(output, "SHELL_CWD_BEGIN", "SHELL_CWD_END|0") ?: return null
            var owner: TmuxOwnerProof? = null
            var path: String? = null
            for (row in rows) {
                when {
                    row == "UNAVAILABLE" -> return null
                    row.startsWith("OWNER|") -> {
                        if (owner != null) return null
                        val p = row.removePrefix("OWNER|").split('|', limit = 5)
                        if (p.size != 5 || !noncePattern.matches(p[0]) || !ttyPattern.matches(p[4])) return null
                        val started = positive(p[3]) ?: return null
                        if (!tmuxBirthMatchesTty(started, p[4])) return null
                        owner = TmuxOwnerProof(
                            nonce = p[0],
                            pid = positive(p[1])?.takeIf { it > 1 } ?: return null,
                            uid = uint(p[2]) ?: return null,
                            startedTicks = started,
                            tty = p[4],
                        )
                    }
                    row.startsWith("PATH|") -> {
                        val value = row.removePrefix("PATH|")
                        if (path != null || !safeSessionText(value, SESSION_PATH_LIMIT) || !value.startsWith('/')) return null
                        path = value
                    }
                    else -> return null
                }
            }
            val actualOwner = owner ?: return null
            if (actualOwner.nonce != expectedNonce) return null
            if (expectedOwner != null && actualOwner != expectedOwner) return null
            return path
        }
    private fun frame(output: String, begin: String, end: String): List<String>? {
            if (output.length > 2_000_000) return null
            val normalized = output.replace("\r\n", "\n")
            if (normalized.any { it.isISOControl() && it != '\n' }) return null
            val lines = normalized.split('\n')
            val protocol = lines.withIndex().filter { it.value.startsWith(P) }
            if (protocol.isEmpty() || protocol.first().value != P + begin || protocol.last().value != P + end) return null
            val first = protocol.first().index
            val last = protocol.last().index
            if (last <= first || last == lines.lastIndex || lines.subList(first + 1, last).any { !it.startsWith(P) }) return null
            return lines.subList(first + 1, last).map { it.removePrefix(P) }
        }
    private fun decodePaneField(value: String): String? {
            val decoded = StringBuilder()
            var i = 0
            while (i < value.length) {
                if (value[i] != '%') decoded.append(value[i++]) else {
                    if (i + 2 >= value.length) return null
                    decoded.append(when (value.substring(i, i + 3)) {
                        "%25" -> '%'
                        "%7C" -> '|'
                        else -> return null
                    })
                    i += 3
                }
            }
            return decoded.toString()
        }
    private fun uint(value: String): Long? = value.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
    private fun positive(value: String): Long? = uint(value)?.takeIf { it > 0 }
    private fun birth(value: String): Long? = positive(value) ?: value.takeIf {
            it.startsWith('-') && it.drop(1).firstOrNull() in '1'..'9' && it.drop(1).all { c -> c in '0'..'9' }
        }?.toLongOrNull()?.takeIf { it in -9_007_199_254_740_991L..-1L }
    private fun server(row: String): TmuxServerId? {
            val p = row.split('|', limit = 7)
            if (p.size != 7 || !bootPattern.matches(p[5]) || !text(p[6]) || !p[6].startsWith('/')) return null
            return TmuxServerId(
                pid = positive(p[0])?.takeIf { it > 1 } ?: return null,
                started = positive(p[1]) ?: return null,
                socketPath = p[6], bootId = p[5], startedTicks = birth(p[2]) ?: return null,
                socketDevice = uint(p[3]) ?: return null, socketInode = positive(p[4]) ?: return null,
            )
        }
    private fun session(row: String): TmuxSession? {
            val p = row.split('|', limit = 5)
            if (p.size != 5 || !idPattern.matches(p[0]) || !name(p[4])) return null
            val created = positive(p[1]) ?: return null
            val windows = positive(p[2])?.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: return null
            val clients = uint(p[3])?.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: return null
            return TmuxSession(p[0], p[4], windows, clients, created)
        }
    fun parseObservation(output: String, requestId: String): TmuxObservation? {
            if (!requestPattern.matches(requestId)) return null
            val rows = frame(output, "BEGIN|$requestId", "END|$requestId|0") ?: return null
            var kind: TmuxProbeKind? = null
            var owner: TmuxOwnerProof? = null
            var server: TmuxServerId? = null
            var peer: String? = null
            var defaultSocket: String? = null
            var term: String? = null
            var error: String? = null
            val sessions = mutableListOf<TmuxSession>()
            val clients = mutableListOf<TmuxClient>()
            for (row in rows) {
                if (kind != null) return null // KIND is the final record, including non-READY results.
                val key = row.substringBefore('|')
                val value = row.substringAfter('|', "")
                when (key) {
                    "PEER" -> { if (peer != null || !bootPattern.matches(value)) return null; peer = value }
                    "OWNER" -> {
                        if (owner != null) return null
                        val p = value.split('|', limit = 5)
                        if (p.size != 5 || !noncePattern.matches(p[0]) || !ttyPattern.matches(p[4])) return null
                        val started = birth(p[3]) ?: return null
                        if (!tmuxBirthMatchesTty(started, p[4])) return null
                        owner = TmuxOwnerProof(p[0], positive(p[1])?.takeIf { it > 1 } ?: return null, uint(p[2]) ?: return null, started, p[4])
                    }
                    "DEFAULT_SOCKET" -> { if (defaultSocket != null || !text(value) || !value.startsWith('/')) return null; defaultSocket = value }
                    "SERVER" -> { if (server != null) return null; server = server(value) ?: return null }
                    "SESSION" -> sessions += session(value) ?: return null
                    "CLIENT" -> {
                        val p = value.split('|', limit = 4)
                        if (p.size != 4 || !idPattern.matches(p[2]) || !ttyPattern.matches(p[3])) return null
                        clients += TmuxClient(TmuxClientId(positive(p[0])?.takeIf { it > 1 } ?: return null, positive(p[1]) ?: return null, p[3]), p[2])
                    }
                    "CLIENT_PANE" -> {
                        val p = value.split('|')
                        if (p.size != 11 || !idPattern.matches(p[2]) || !ttyPattern.matches(p[4]) || !panePattern.matches(p[5])) return null
                        val inMode = when (p[8]) { "0" -> false; "1" -> true; else -> return null }
                        val identity = TmuxClientId(positive(p[0])?.takeIf { it > 1 } ?: return null,
                            positive(p[1]) ?: return null, p[4])
                        val sessionCreated = positive(p[3]) ?: return null
                        val windowPanes = positive(p[10])?.takeIf { it <= UInt.MAX_VALUE.toLong() } ?: return null
                        val title = decodePaneField(p[6]) ?: return null
                        val path = decodePaneField(p[7]) ?: return null
                        val command = decodePaneField(p[9]) ?: return null
                        // A C-locale remote guard cannot recognize every unsafe Unicode character.
                        // Invalid optional content withdraws this entire pane sample, not the client's
                        // independently witnessed identity or another client's management capability.
                        // Row shape, escaping and all required identities remain strict protocol errors.
                        val pane = if (safeSessionText(title, SESSION_TITLE_LIMIT) &&
                            safeSessionText(path, SESSION_PATH_LIMIT) && safeSessionText(command, SESSION_TITLE_LIMIT) &&
                            (path.isEmpty() || path.startsWith('/')))
                            TmuxPane(p[5], title, path.ifEmpty { null }, command.ifEmpty { null }, inMode,
                                windowPanes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) else null
                        clients += TmuxClient(identity, p[2], sessionCreated, pane)
                    }
                    "TERM" -> { if (term != null || !termPattern.matches(value)) return null; term = value }
                    "ERROR" -> { if (error != null || !text(value)) return null; error = value }
                    "KIND" -> kind = TmuxProbeKind.entries.firstOrNull { it.name == value } ?: return null
                    else -> return null
                }
            }
            val actualKind = kind ?: return null
            if (actualKind == TmuxProbeKind.READY) {
                if (server == null || peer != server.bootId || sessions.isEmpty()) return null
                if (clients.any { !tmuxBirthMatchesTty(server.startedTicks, it.identity.tty) } ||
                    (owner != null && (owner.startedTicks < 0) != (server.startedTicks < 0))) return null
            } else if (server != null || sessions.isNotEmpty() || clients.isNotEmpty() || term != null) return null
            if (actualKind == TmuxProbeKind.NO_SERVER && (defaultSocket == null || peer == null)) return null
            if (actualKind == TmuxProbeKind.READY && defaultSocket != null && defaultSocket != server?.socketPath) return null
            if ((owner != null && peer == null) || (actualKind == TmuxProbeKind.PENDING && owner != null)) return null
            if (sessions.map { it.id }.distinct().size != sessions.size || sessions.map { it.name }.distinct().size != sessions.size) return null
            if (clients.map { it.identity.pid }.distinct().size != clients.size || clients.map { it.identity.tty }.distinct().size != clients.size) return null
            if (clients.any { c -> sessions.none { it.id == c.sessionId && (c.sessionCreated == null || it.created == c.sessionCreated) } }) return null
            return TmuxObservation(actualKind, owner, server, sessions, clients, term, error, peer, defaultSocket)
        }
    fun parseOperation(output: String): TmuxOperationResult? {
            val rows = frame(output, "OP_BEGIN", "OP_END|0") ?: return null
            var code: TmuxOperationCode? = null
            var server: TmuxServerId? = null
            var created: TmuxSession? = null
            val details = mutableListOf<String>()
            for (row in rows) {
                val value = row.substringAfter('|', "")
                when (row.substringBefore('|')) {
                    "RESULT" -> { if (code != null) return null; code = TmuxOperationCode.entries.firstOrNull { it.name == value } ?: return null }
                    "SERVER" -> { if (server != null) return null; server = server(value) ?: return null }
                    "CREATED" -> { if (created != null) return null; created = session(value) ?: return null }
                    "DETAIL" -> { if (!text(value)) return null; details += value }
                    else -> return null
                }
            }
            val actualCode = code ?: return null
            if ((server == null) != (created == null) || (created != null && actualCode != TmuxOperationCode.OK)) return null
            return TmuxOperationResult(actualCode, details.joinToString("\n"), created?.ref(server!!))
        }
}

class TmuxWireOracleTest {
    private val p = "__MOKE_TMUX_V1__|"
    private val boot = "0123abcd-0123-4567-89ab-0123456789ab"
    private val nonce = "0123456789abcdef0123456789abcdef"

    private fun <T> Random.of(vararg values: T): T = values[nextInt(values.size)]

    private fun Random.number(): String = of("0", "1", "2", "42", "4242", "1700000000", "00", "-1", "-1700000000000",
        "-0", "+5", "9223372036854775807", "9223372036854775808", "2147483648", "x", "", "-9007199254740992")

    private fun Random.tty(): String = of("/dev/pts/3", "/dev/pts/4", "/dev/ttys001", "/dev/pts/", "/dev/tty1", "/dev/pts/x")

    private fun Random.text(): String = of("main", "work", "a.b", "a:b", "", "\u58a8\u5ba2", "x\u2028", "t%7Cx%25", "%7", "%41", "\uD83D\uDE00", "/home/u", "rel/path", "a|b")

    private fun Random.row(): String = when (nextInt(12)) {
        0 -> "PEER|" + of(boot, boot.replace('a', 'A'), "x")
        1 -> "OWNER|" + of(nonce, "abc") + "|" + number() + "|" + number() + "|" + number() + "|" + tty()
        2 -> "DEFAULT_SOCKET|" + of("/tmp/tmux-1000/default", "/tmp/s", "rel", "")
        3 -> "SERVER|" + number() + "|" + number() + "|" + number() + "|" + number() + "|" + number() + "|" + of(boot, "x") + "|" + of("/tmp/tmux-1000/default", "/tmp/s", "x")
        4 -> "SESSION|" + of("\$0", "\$1", "0", "\$") + "|" + number() + "|" + number() + "|" + number() + "|" + text()
        5 -> "CLIENT|" + number() + "|" + number() + "|" + of("\$0", "\$1") + "|" + tty()
        6 -> "CLIENT_PANE|" + number() + "|" + number() + "|" + of("\$0", "\$1") + "|" + number() + "|" + tty() + "|" + of("%1", "%12345678901", "1") + "|" + text() + "|" + text() + "|" + of("0", "1", "2", "") + "|" + text() + of("|1", "|2", "|0", "|", "", "|1|x", "|4294967296")
        7 -> "TERM|" + of("xterm-256color", "vt100", "bad term", "")
        8 -> "ERROR|" + text()
        9 -> "KIND|" + of("READY", "NO_SERVER", "NOT_INSTALLED", "PENDING", "UNKNOWN", "ERROR", "UNSUPPORTED", "ready")
        10 -> of("SKIP", "PATH|" + text(), "UNAVAILABLE", "RESULT|" + of("OK", "STALE", "EXISTS", "FAILED", "UNKNOWN", "NOPE"))
        else -> of("CREATED|" + of("\$3", "x") + "|" + number() + "|" + number() + "|" + number() + "|" + text(), "DETAIL|" + text(), "BOGUS|1")
    }

    private val ready = listOf(
        "PEER|$boot", "OWNER|$nonce|4242|1000|777|/dev/pts/3", "DEFAULT_SOCKET|/tmp/tmux-1000/default",
        "SERVER|100|1700000000|555|2049|9876|$boot|/tmp/tmux-1000/default", "SESSION|\$0|1700000001|2|1|main",
        "SESSION|\$1|1700000005|1|0|work", "CLIENT|300|1700000002|\$0|/dev/pts/4",
        "CLIENT_PANE|301|1700000003|\$1|1700000005|/dev/pts/5|%1|a%7Cb|/home/u|0|bash|1", "TERM|xterm-256color", "KIND|READY",
    )

    private fun Random.rows(base: List<String>): List<String> {
        val rows = base.toMutableList()
        repeat(nextInt(4)) {
            when (nextInt(4)) {
                0 -> if (rows.isNotEmpty()) rows.removeAt(nextInt(rows.size))
                1 -> rows.add(nextInt(rows.size + 1), row())
                2 -> if (rows.isNotEmpty()) rows[nextInt(rows.size)] = row()
                else -> if (rows.size > 1) rows.add(rows.removeAt(nextInt(rows.size)))
            }
        }
        return rows
    }

    private var mutateAt = 0

    private fun Random.frame(begin: String, rows: List<String>, end: String): String {
        val sb = StringBuilder()
        if (nextBoolean()) sb.append(of("motd\n", "\u58a8\n", "x${p}y\n", "noise\r\n"))
        sb.append("$p$begin\n")
        rows.forEach { sb.append(p).append(it).append('\n') }
        sb.append("$p$end").append(of("\n", "\n", "", "\r\n", "\ntrailer"))
        var s = sb.toString()
        if (nextInt(5) == 0) s = s.replace("\n", "\r\n")
        // Replies are strict UTF-8 decoded before parsing, so never split a surrogate pair.
        if (nextInt(6) == 0 && s.isNotEmpty() && !s[nextInt(s.length).also { mutateAt = it }].isSurrogate()) {
            val at = mutateAt
            s = s.substring(0, at) + of("|", "%", "\r", "\u0001", "\u2028", "x", "-", "0", "\uD83D\uDE00", "\n", "") + s.substring(at + 1)
        }
        return s
    }

    @Test fun `observation parsing matches the former Kotlin parser`() {
        val random = Random(1212)
        var parsed = 0
        repeat(120_000) {
            val id = random.of("req", "r-1_A", "bad id", "")
            val frameId = random.of(id, "req", "other")
            val base = if (random.nextInt(3) == 0) listOf("PEER|$boot", "DEFAULT_SOCKET|/tmp/s", "KIND|NO_SERVER") else ready
            val text = random.frame("BEGIN|$frameId", random.rows(base), "END|$frameId|0")
            val expected = LegacyTmuxWire.parseObservation(text, id)
            if (expected != null) parsed++
            assertEquals(text, expected, TmuxRemote.parseObservation(text, id))
        }
        assert(parsed > 5_000) { "too few valid frames: $parsed" }
    }

    @Test fun `operation and directory parsing match the former Kotlin parser`() {
        val random = Random(2026)
        val op = listOf("RESULT|OK", "SERVER|100|1700000000|555|2049|9876|$boot|/tmp/s", "CREATED|\$3|1700000009|1|0|work", "DETAIL|made")
        val owner = "OWNER|$nonce|4242|1000|777|/dev/pts/3"
        val proof = TmuxOwnerProof(nonce, 4242, 1000, 777, "/dev/pts/3")
        repeat(60_000) {
            val opText = random.frame("OP_BEGIN", random.rows(op), "OP_END|0")
            assertEquals(opText, LegacyTmuxWire.parseOperation(opText), TmuxRemote.parseOperation(opText))
            val cwd = random.frame("CWD_BEGIN", random.rows(listOf("SKIP", "PATH|/srv")), "CWD_END|0")
            assertEquals(cwd, LegacyTmuxWire.parsePaneCwd(cwd), TmuxRemote.parsePaneCwd(cwd))
            val shell = random.frame("SHELL_CWD_BEGIN", random.rows(listOf(owner, "PATH|/home/u")), "SHELL_CWD_END|0")
            val expectedNonce = random.of(nonce, "bad")
            val expectedOwner = random.of(null, proof, proof.copy(pid = 1))
            assertEquals(shell, LegacyTmuxWire.parseShellCwd(shell, expectedNonce, expectedOwner),
                TmuxRemote.parseShellCwd(shell, expectedNonce, expectedOwner))
        }
        assertNotNull(TmuxRemote.parseOperation("${p}OP_BEGIN\n${op.joinToString("") { "$p$it\n" }}${p}OP_END|0\n"))
    }
}
