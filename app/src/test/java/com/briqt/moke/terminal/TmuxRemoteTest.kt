package com.briqt.moke.terminal

import org.junit.Assert.*
import org.junit.Test

// type: pure JVM remote protocol regression tests
class TmuxRemoteTest {
    private val p = "__MOKE_TMUX_V1__|"
    private val boot = "01234567-89ab-cdef-0123-456789abcdef"
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val socket = "/tmp/tmux-1000/default"
    private val server = TmuxServerId(123, 1700000000, socket, boot, 45678, 2049, 555)
    private val target = TmuxSessionRef(server, "\$7", 1700000001, "中文 | it's work")
    private val serverRow = "123|1700000000|45678|2049|555|$boot|$socket"
    private val sessionRow = "\$7|1700000001|2|1|中文 | it's work"

    private fun observation(vararg rows: String, id: String = "request_1") =
        p + "BEGIN|$id\n" + rows.joinToString("") { "$p$it\n" } + p + "END|$id|0\n"
    private fun ready() = observation(
        "PEER|$boot", "OWNER|$nonce|321|1000|44444|/dev/pts/8", "DEFAULT_SOCKET|$socket",
        "SERVER|$serverRow", "SESSION|$sessionRow", "CLIENT|456|1700000002|\$7|/dev/pts/8",
        "TERM|xterm-256color", "KIND|READY",
    )
    private fun operation(vararg rows: String) = p + "OP_BEGIN\n" +
        rows.joinToString("") { "$p$it\n" } + p + "OP_END|0\n"

    @Test fun `strict ready observation keeps full identity Unicode quotes pipes and exact client tty`() {
        val actual = TmuxRemote.parseObservation(ready(), "request_1")!!
        assertEquals(TmuxProbeKind.READY, actual.kind)
        assertEquals(server, actual.server)
        assertEquals(boot, actual.peerBootId)
        assertEquals(socket, actual.defaultSocketPath)
        assertTrue(actual.server!!.witnessed)
        assertEquals(target.name, actual.sessions.single().name)
        assertEquals(target, actual.sessions.single().ref(server))
        assertEquals(TmuxOwnerProof(nonce, 321, 1000, 44444, "/dev/pts/8"), actual.owner)
        assertEquals(TmuxClientId(456, 1700000002, "/dev/pts/8"), actual.clients.single().identity)
    }

    @Test fun `complete frame can follow banner but banner alone cannot imply empty sessions`() {
        assertNotNull(TmuxRemote.parseObservation("Welcome to host\n" + ready() + "logout\n", "request_1"))
        listOf("", "Welcome\n", "no server running\n", "Permission denied\n", "KIND|READY\n", "tmux: command not found\n")
            .forEach { assertNull(it, TmuxRemote.parseObservation(it, "request_1")) }
    }

    @Test fun `wrong request duplicate frames truncation command failure and garbage are rejected`() {
        val good = ready()
        val invalid = listOf(
            good + good, good.replace("END|request_1|0", "END|request_1|1"),
            good.substringBefore(p + "END"), good.trimEnd('\n'),
            good.replace("KIND|READY", "KIND|READY\nnot-a-record"),
            good.replace("KIND|READY", "KIND|READY\n${p}KIND|READY"),
            good.replace("KIND|READY", "KIND|BROKEN"),
            good.replace("KIND|READY", "STRANGER|42\n${p}KIND|READY"),
            good.replace("KIND|READY", "KIND|READY\n${p}TERM|xterm"),
        )
        invalid.forEach { assertNull(it, TmuxRemote.parseObservation(it, "request_1")) }
        assertNull(TmuxRemote.parseObservation(good, "another-request"))
        assertNull(TmuxRemote.parseObservation(good, "bad\nrequest"))
    }

    @Test fun `control characters invalid numeric identity and weak witnesses are rejected`() {
        val good = ready()
        val invalid = listOf(
            good.replace("中文", "中\t文"), good.replace("中文", "中\u001b文"), good.replace("中文", "中\u007f文"),
            good.replace("中文", "中\u0085文"), good.replace("|45678|", "|0|"), good.replace("|555|", "|0|"),
            good.replace("|2049|", "|-1|"), good.replace("|45678|", "|9223372036854775808|"),
            good.replace("SERVER|123|", "SERVER|1|"), good.replace("SERVER|123|", "SERVER|abc|"),
            good.replace("SESSION|\$7|", "SESSION|7|"), good.replace("|2|1|中文", "|0|1|中文"),
            good.replace("|2|1|中文", "|2|-1|中文"), good.replace("|2|1|中文", "|2147483648|1|中文"),
            good.replace("|1700000001|", "|0|"), good.replace("OWNER|$nonce", "OWNER|bad"),
            good.replace("|1000|44444|", "|-1|44444|"), good.replace("CLIENT|456|", "CLIENT|0|"),
            good.replace("/dev/pts/8", "/dev/pts/8evil"), good.replace("|/tmp/tmux", "|tmp/tmux"),
            good.replace("TERM|xterm-256color", "TERM|xterm;exec bad"),
            good.replace("PEER|$boot", "PEER|aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
            good.replace(boot, "not-a-boot-id"),
        )
        invalid.forEach { assertNull(it, TmuxRemote.parseObservation(it, "request_1")) }
        assertNotNull(TmuxRemote.parseObservation(good.replace("\n", "\r\n"), "request_1"))
    }

    @Test fun `cross session clients duplicate records and ready empty lists are rejected`() {
        val good = ready()
        listOf(
            good.replace("|\$7|/dev/pts/8", "|\$8|/dev/pts/8"),
            good.replace("${p}SESSION|$sessionRow\n", ""),
            good.replace("SESSION|$sessionRow", "SESSION|$sessionRow\n${p}SESSION|$sessionRow"),
            good.replace("CLIENT|456|1700000002|\$7|/dev/pts/8", "CLIENT|456|1700000002|\$7|/dev/pts/8\n${p}CLIENT|456|1700000002|\$7|/dev/pts/8"),
            good.replace("PEER|$boot", "PEER|$boot\n${p}PEER|$boot"),
            good.replace("DEFAULT_SOCKET|$socket", "DEFAULT_SOCKET|/elsewhere"),
        ).forEach { assertNull(it, TmuxRemote.parseObservation(it, "request_1")) }
    }

    @Test fun `missing server is distinct and requires controlled peer and default socket`() {
        val good = observation("PEER|$boot", "DEFAULT_SOCKET|$socket", "KIND|NO_SERVER")
        val actual = TmuxRemote.parseObservation(good, "request_1")!!
        assertEquals(TmuxProbeKind.NO_SERVER, actual.kind)
        assertEquals(socket, actual.defaultSocketPath)
        assertNull(actual.server)
        assertTrue(actual.sessions.isEmpty())
        assertNull(TmuxRemote.parseObservation(observation("KIND|NO_SERVER"), "request_1"))
        assertNull(TmuxRemote.parseObservation(good.replace("KIND|NO_SERVER", "SERVER|$serverRow\n${p}KIND|NO_SERVER"), "request_1"))
        for (kind in listOf("PENDING", "UNKNOWN", "ERROR", "NOT_INSTALLED")) {
            assertEquals(kind, TmuxRemote.parseObservation(observation("PEER|$boot", "KIND|$kind"), "request_1")!!.kind.name)
        }
        assertNull(TmuxRemote.parseObservation(observation("OWNER|$nonce|321|1000|44|/dev/pts/8", "KIND|PENDING"), "request_1"))
    }

    @Test fun `ownerless SSH observations have no fabricated current owner`() {
        val output = ready().lineSequence().filterNot { it.startsWith(p + "OWNER|") }.joinToString("\n")
        assertNull(TmuxRemote.parseObservation(output, "request_1")!!.owner)
    }

    @Test fun `operations require explicit complete result and created reference`() {
        for (code in TmuxOperationCode.entries) {
            assertEquals(code, TmuxRemote.parseOperation(operation("RESULT|${code.name}"))!!.code)
        }
        val result = TmuxRemote.parseOperation(operation("SERVER|$serverRow", "CREATED|$sessionRow", "RESULT|OK"))!!
        assertTrue(result.ok)
        assertEquals(target, result.created)
        assertNull(TmuxRemote.parseOperation(""))
        assertNull(TmuxRemote.parseOperation("OK\n"))
        assertNull(TmuxRemote.parseOperation(operation("RESULT|OK").trimEnd('\n')))
        assertNull(TmuxRemote.parseOperation(operation("SERVER|$serverRow", "RESULT|OK")))
        assertNull(TmuxRemote.parseOperation(operation("CREATED|$sessionRow", "RESULT|OK")))
        assertNull(TmuxRemote.parseOperation(operation("SERVER|$serverRow", "CREATED|$sessionRow", "RESULT|FAILED")))
        assertNull(TmuxRemote.parseOperation(operation("RESULT|OK", "RESULT|OK")))
        assertNull(TmuxRemote.parseOperation(operation("RESULT|OK") + operation("RESULT|OK")))
        assertNull(TmuxRemote.parseOperation(operation("RESULT|OK").replace("OP_END|0", "OP_END|1")))
        assertNull(TmuxRemote.parseOperation(operation("RESULT|bad")))
        assertNull(TmuxRemote.parseOperation(operation("RESULT|OK", "DETAIL|bad\u001b")))
        assertEquals("a|b\n中文", TmuxRemote.parseOperation(operation("DETAIL|a|b", "DETAIL|中文", "RESULT|FAILED"))!!.output)
    }

    @Test fun `pane cwd parser requires one complete unambiguous absolute path frame`() {
        fun cwd(vararg rows: String) = p + "CWD_BEGIN\n" + rows.joinToString("") { "$p$it\n" } + p + "CWD_END|0\n"
        val path = "/home/中文 | it's #work/ folder"
        val good = cwd("SKIP", "PATH|$path", "SKIP")
        assertEquals(path, TmuxRemote.parsePaneCwd(good))
        assertEquals(path, TmuxRemote.parsePaneCwd("banner\n" + good))
        for (bad in listOf(
            "", "just a path\n", cwd("SKIP"), cwd("UNAVAILABLE"), cwd("INVALID"),
            cwd("PATH|"), cwd("PATH|relative/path"), cwd("PATH|$path", "PATH|$path"),
            cwd("PATH|/bad\tpath"), cwd("PATH|/bad\u001bpath"), cwd("PATH|/bad\npath"),
            cwd("PATH|$path", "STRANGER|x"), good + good, good.trimEnd('\n'),
            good.substringBefore(p + "CWD_END"), good.replace("CWD_END|0", "CWD_END|1"),
        )) assertNull(bad, TmuxRemote.parsePaneCwd(bad))
    }

    @Test fun `joint pane protocol preserves pipes percent Unicode shell and format literals`() {
        fun encode(value: String) = value.replace("%", "%25").replace("|", "%7C")
        val title = "default-host | 中文 %7C #{session_name} #(touch bad) ' ; $(bad)"
        val path = "/home/中文 | percent%7C/' folder"
        val row = "CLIENT_PANE|456|1700000002|\$7|1700000001|/dev/pts/8|%9|${encode(title)}|${encode(path)}|1|${encode("-bash")}|1"
        val good = ready().replace("CLIENT|456|1700000002|\$7|/dev/pts/8", row)
        val actual = TmuxRemote.parseObservation(good, "request_1")!!.clients.single()
        assertEquals(TmuxPane("%9", title, path, "-bash", inMode = true, windowPanes = 1), actual.pane)
        assertEquals(1700000001L, actual.sessionCreated)
        assertEquals(TmuxClientId(456, 1700000002, "/dev/pts/8"), actual.identity)
        val empty = good.replace(row, "CLIENT_PANE|456|1700000002|\$7|1700000001|/dev/pts/8|%9|||0||3")
        assertEquals(TmuxPane("%9", "", null, windowPanes = 3), TmuxRemote.parseObservation(empty, "request_1")!!.clients.single().pane)
    }

    @Test fun `joint pane rows still reject malformed escaping wire controls identity mismatch and frame splicing`() {
        val prefix = "CLIENT_PANE|456|1700000002|\$7|1700000001|/dev/pts/8|%9|"
        fun withRow(row: String) = ready().replace("CLIENT|456|1700000002|\$7|/dev/pts/8", row)
        val good = withRow(prefix + "title|/cwd|0|bash|1")
        val badRows = listOf(
            prefix + "title|/cwd|extra", prefix + "raw|pipe|/cwd",
            prefix + "bad%|/cwd", prefix + "bad%0A|/cwd", prefix + "bad%7c|/cwd", prefix + "bad%20|/cwd",
            prefix + "bad\u001btitle|/cwd", prefix + "bad\u0085title|/cwd",
            prefix + "bad\ntitle|/cwd", prefix + "title|/bad\tpath", prefix + "title|/bad\u007fpath",
            (prefix + "title|/cwd").replace("|1700000001|", "|1700000003|"),
            (prefix + "title|/cwd").replace("|%9|", "|9|"),
            (prefix + "title|/cwd").replace("|%9|", "|%12345678901|"),
        ).map { "$it|0|bash|1" } + listOf(prefix + "title|/cwd|2|bash|1", prefix + "title|/cwd|0|ba%sh|1", prefix + "title|/cwd|0",
            prefix + "title|/cwd|0|bash", prefix + "title|/cwd|0|bash|0", prefix + "title|/cwd|0|bash|x", prefix + "title|/cwd|0|bash|1|1")
        assertNotNull(TmuxRemote.parseObservation(good, "request_1"))
        badRows.forEach { assertNull(it, TmuxRemote.parseObservation(withRow(it), "request_1")) }
        assertNull(TmuxRemote.parseObservation(good + good, "request_1"))
        assertNull(TmuxRemote.parseObservation(good.trimEnd('\n'), "request_1"))
        assertNull(TmuxRemote.parseObservation(good.substringBefore(p + "END"), "request_1"))
        assertNull(TmuxRemote.parseObservation(good, "request_2"))
        assertNull(TmuxRemote.parseObservation(good.replace("KIND|READY", "CLIENT|456|1700000002|\$7|/dev/pts/8\n${p}KIND|READY"), "request_1"))
    }

    @Test fun `unsafe optional pane text degrades only that client and preserves exact identities`() {
        val ours = "CLIENT_PANE|456|1700000002|\$7|1700000001|/dev/pts/8|%9|current title|/current|0|bash|1"
        val unrelated = "CLIENT_PANE|457|1700000003|\$7|1700000001|/dev/pts/9|%10|"
        val invalidFields = listOf(
            "bad title|/other", "bad title|/other", "other title|/bad path", "other title|/bad path",
            "other title|relative", "x".repeat(SESSION_TITLE_LIMIT + 1) + "|/other",
            "%25".repeat(SESSION_TITLE_LIMIT + 1) + "|/other", "other title|/" + "x".repeat(SESSION_PATH_LIMIT),
        ).map { "$it|0|bash|1" } + "other title|/other|0|bad\u2028command|1"
        for (fields in invalidFields) {
            val output = ready().replace("CLIENT|456|1700000002|\$7|/dev/pts/8", "$ours\n$p$unrelated$fields")
            val actual = TmuxRemote.parseObservation(output, "request_1")
            assertNotNull("Optional pane must not invalidate observation", actual)
            assertEquals(server, actual!!.server)
            assertEquals(target, actual.sessions.single().ref(server))
            assertEquals(TmuxPane("%9", "current title", "/current", "bash", windowPanes = 1), actual.clients[0].pane)
            assertEquals(TmuxClientId(457, 1700000003, "/dev/pts/9"), actual.clients[1].identity)
            assertEquals("\$7", actual.clients[1].sessionId)
            assertEquals(1700000001L, actual.clients[1].sessionCreated)
            assertNull("No half-valid pane title or cwd may escape", actual.clients[1].pane)
        }
    }

    @Test fun `unsafe optional metadata cannot hide strong identity errors duplicate clients or broken framing`() {
        val client = "CLIENT_PANE|456|1700000002|\$7|1700000001|/dev/pts/8|%9|bad title|/other|0|bash"
        fun output(row: String) = ready().replace("CLIENT|456|1700000002|\$7|/dev/pts/8", row)
        val malformed = listOf(
            client.replace("CLIENT_PANE|456|", "CLIENT_PANE|1|"),
            client.replace("|1700000002|", "|0|"), client.replace("|1700000001|", "|0|"),
            client.replace("|1700000001|", "|1700000009|"), client.replace("|\$7|", "|\$99|"),
            client.replace("|/dev/pts/8|", "|not-a-tty|"), client.replace("|%9|", "|invalid-pane-id|"),
            "$client\n$p$client", "$client\n${p}CLIENT|456|1700000002|\$7|/dev/pts/8",
            "$client|extra", client.substringBeforeLast('|'), client.replace("title", "title%0A"),
        )
        malformed.forEach { assertNull(it, TmuxRemote.parseObservation(output(it), "request_1")) }
        val good = output(client)
        assertNull(TmuxRemote.parseObservation(good + good, "request_1"))
        assertNull(TmuxRemote.parseObservation(good.trimEnd('\n'), "request_1"))
        assertNull(TmuxRemote.parseObservation(good.substringBefore(p + "END"), "request_1"))
        assertNull(TmuxRemote.parseObservation(good, "another-request"))
    }
}
