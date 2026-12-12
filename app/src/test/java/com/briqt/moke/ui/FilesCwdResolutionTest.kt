package com.briqt.moke.ui

import com.briqt.moke.data.FilesSort
import com.briqt.moke.terminal.TmuxOwnerProof
import com.briqt.moke.terminal.TmuxRemote
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxScripts
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesCwdResolutionTest {

    private val nonce = "a".repeat(32)
    private val owner = TmuxOwnerProof(nonce, pid = 1234, uid = 1000, startedTicks = 98765, tty = "/dev/pts/3")

    private fun framedShellCwd(vararg rows: String): String = buildString {
        append("__MOKE_TMUX_V1__|SHELL_CWD_BEGIN\n")
        for (r in rows) append("__MOKE_TMUX_V1__|$r\n")
        append("__MOKE_TMUX_V1__|SHELL_CWD_END|0\n")
    }

    @Test
    fun `parseShellCwd validates frame witness owner and safe absolute path`() {
        val valid = framedShellCwd(
            "OWNER|$nonce|1234|1000|98765|/dev/pts/3",
            "PATH|/srv/projects/中文 repo",
        )
        assertEquals("/srv/projects/中文 repo", TmuxRemote.parseShellCwd(valid, nonce))
        assertEquals("/srv/projects/中文 repo", TmuxRemote.parseShellCwd(valid, nonce, owner))

        // UNAVAILABLE frame returns null cleanly.
        assertNull(TmuxRemote.parseShellCwd(framedShellCwd("UNAVAILABLE"), nonce))

        // Wrong expected nonce or mismatched owner fields must be rejected.
        assertNull(TmuxRemote.parseShellCwd(valid, "b".repeat(32)))
        assertNull(TmuxRemote.parseShellCwd(valid, nonce, owner.copy(pid = 9999)))
        assertNull(TmuxRemote.parseShellCwd(valid, nonce, owner.copy(startedTicks = 11111)))
        assertNull(TmuxRemote.parseShellCwd(valid, nonce, owner.copy(tty = "/dev/pts/9")))

        // Missing OWNER, relative path, control characters, duplicate PATH, or Darwin negative birth rejected.
        assertNull(TmuxRemote.parseShellCwd(framedShellCwd("PATH|/srv/app"), nonce))
        assertNull(
            TmuxRemote.parseShellCwd(
                framedShellCwd("OWNER|$nonce|1234|1000|98765|/dev/pts/3", "PATH|relative/dir"),
                nonce,
            )
        )
        assertNull(
            TmuxRemote.parseShellCwd(
                framedShellCwd("OWNER|$nonce|1234|1000|-98765|/dev/ttys001", "PATH|/srv/app"),
                nonce,
            )
        )
        assertNull(
            TmuxRemote.parseShellCwd(
                framedShellCwd("OWNER|$nonce|1234|1000|98765|/dev/pts/3", "PATH|/srv/app", "PATH|/srv/two"),
                nonce,
            )
        )
        assertNull(
            TmuxRemote.parseShellCwd(
                "__MOKE_TMUX_V1__|SHELL_CWD_BEGIN\n__MOKE_TMUX_V1__|OWNER|$nonce|1234|1000|98765|/dev/pts/3\n__MOKE_TMUX_V1__|PATH|/bad\u0007path\n__MOKE_TMUX_V1__|SHELL_CWD_END|0\n",
                nonce,
            )
        )
    }

    @Test
    fun `shellCwd reads live witnessed child shell directory on Linux PTY and rejects absent witness`() {
        val scriptBin = System.getenv("PATH").orEmpty()
            .split(File.pathSeparator)
            .map { File(it, "script") }
            .firstOrNull { it.isFile && it.canExecute() }
        if (!File("/proc/sys/kernel/random/boot_id").isFile || scriptBin == null) return

        val assetRoot = listOf(File("src/main/assets/tmux"), File("app/src/main/assets/tmux")).first { it.isDirectory }
        val scripts = TmuxScripts(
            observer = File(assetRoot, "observer.sh").readText(),
            probe = File(assetRoot, "probe.sh").readText(),
        )
        val root = Files.createTempDirectory("moke-shell-cwd-").toFile().canonicalFile
        Files.setPosixFilePermissions(root.toPath(), PosixFilePermissions.fromString("rwx------"))
        val realWorkDir = File(root, "real-project").apply { mkdirs() }
        val symlinkDir = Files.createSymbolicLink(File(root, "link-project").toPath(), realWorkDir.toPath()).toFile()
        val readyMarker = File(root, "ready")

        fun envBuilder(vararg args: String): ProcessBuilder = ProcessBuilder(args.toList()).apply {
            redirectErrorStream(true)
            environment().apply {
                put("TMPDIR", root.path)
                put("HOME", root.path)
                put("LC_ALL", "C")
            }
        }

        fun runSh(command: String): String {
            val proc = envBuilder("/bin/sh", "-c", command).start()
            assertTrue("shellCwd timed out", proc.waitFor(10, TimeUnit.SECONDS))
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(out, 0, proc.exitValue())
            return out
        }

        // Absent witness returns UNAVAILABLE -> null.
        val missingOut = runSh(TmuxRemote.shellCwd(scripts, nonce))
        assertNull(TmuxRemote.parseShellCwd(missingOut, nonce))

        // Launch witnessed observer.sh in a real PTY whose child shell cd's into symlinkDir.
        val qSymlink = "'" + symlinkDir.path.replace("'", "'\\''") + "'"
        val qMarker = "'" + readyMarker.path.replace("'", "'\\''") + "'"
        val launchCmd = TmuxRemote.launch(
            scripts = scripts,
            nonce = nonce,
            originalCommand = "cd $qSymlink && : > $qMarker && sleep 30",
        )
        val ptyProcess = envBuilder(scriptBin.path, "-q", "-f", "-c", launchCmd, "/dev/null")
            .redirectOutput(File(root, "pty.out"))
            .start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!readyMarker.isFile && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertTrue("PTY child shell did not reach ready state", readyMarker.isFile)

            val output = runSh(TmuxRemote.shellCwd(scripts, nonce))
            val resolved = TmuxRemote.parseShellCwd(output, nonce)
            assertEquals(realWorkDir.canonicalPath, resolved)
        } finally {
            ptyProcess.destroyForcibly()
            ptyProcess.waitFor(5, TimeUnit.SECONDS)
            root.deleteRecursively()
        }
    }

    @Test
    fun `selectHostCwdCandidate requires exact targetStamp networkEpoch live ready session and picks latest activity`() {
        data class Candidate(
            val id: String,
            val alive: Boolean = true,
            val ready: Boolean = true,
            val targetChanged: Boolean = false,
            val scope: TmuxScope = TmuxScope("stamp-ok", id, 2L),
            val activity: Long,
        )

        val candidates = listOf(
            Candidate("older-valid", activity = 100L),
            Candidate("newer-valid", activity = 500L),
            Candidate("dead", alive = false, activity = 900L),
            Candidate("not-ready", ready = false, activity = 950L),
            Candidate("target-changed", targetChanged = true, activity = 960L),
            Candidate("wrong-stamp", scope = TmuxScope("other-stamp", "wrong-stamp", 2L), activity = 970L),
            Candidate("wrong-epoch", scope = TmuxScope("stamp-ok", "wrong-epoch", 1L), activity = 980L),
        )

        val picked = selectHostCwdCandidate(
            candidates = candidates,
            targetStamp = "stamp-ok",
            networkEpoch = 2L,
            alive = Candidate::alive,
            dataReady = Candidate::ready,
            targetChanged = Candidate::targetChanged,
            scope = Candidate::scope,
            lastActivityAt = Candidate::activity,
        )
        assertEquals("newer-valid", picked?.id)
    }

    @Test
    fun `resolveInitialDirectory propagates handshake errors once and falls back only on live SFTP status`() {
        // 1. Handshake/auth error must propagate immediately without second connect attempt.
        var connectCalls = 0
        val failingHandshake = object : InitialDirectoryOps<String> {
            override fun ensureConnected() {
                connectCalls++
                throw IOException("Auth fail")
            }
            override fun canonicalize(path: String): String = error("unreachable")
            override fun list(path: String): List<String> = error("unreachable")
            override fun homePath(): String = error("unreachable")
        }
        val authErr = assertThrows(IOException::class.java) {
            resolveInitialDirectory(failingHandshake, "", "") { "/srv/work" to { true } }
        }
        assertEquals("Auth fail", authErr.message)
        assertEquals(1, connectCalls)

        // 2. Deleted/non-directory/container SFTP status falls back to homePath() and clears terminalPath.
        for (code in listOf(SftpStatus.NO_SUCH_FILE, SftpStatus.PERMISSION_DENIED, SftpStatus.FAILURE)) {
            var connects = 0
            val ops = object : InitialDirectoryOps<String> {
                override fun ensureConnected() { connects++ }
                override fun canonicalize(path: String): String = path
                override fun list(path: String): List<String> {
                    if (path == "/container/missing") throw SftpStatusException(code, "status failure")
                    return listOf("home-item")
                }
                override fun homePath(): String = "/home/deploy"
            }
            val res = resolveInitialDirectory(ops, "", "") { "/container/missing" to { true } }
            assertEquals(1, connects)
            assertEquals("/home/deploy", res.path)
            assertEquals(listOf("home-item"), res.entries)
            assertEquals("", res.terminalPath)
        }

        // 3. Broken connection during list propagates instead of pretending homePath succeeded.
        val droppedConn = object : InitialDirectoryOps<String> {
            override fun ensureConnected() {}
            override fun canonicalize(path: String): String = path
            override fun list(path: String): List<String> {
                throw SftpStatusException(SftpStatus.NO_CONNECTION, "connection lost")
            }
            override fun homePath(): String = "/home/deploy"
        }
        assertThrows(SftpStatusException::class.java) {
            resolveInitialDirectory(droppedConn, "", "") { "/srv/app" to { true } }
        }

        // 4. Stale hint invalidated during canonicalize falls back to homePath() with empty terminalPath.
        val staleHintOps = object : InitialDirectoryOps<String> {
            override fun ensureConnected() {}
            override fun canonicalize(path: String): String = "/srv/old"
            override fun list(path: String): List<String> = listOf("in-$path")
            override fun homePath(): String = "/home/deploy"
        }
        val staleRes = resolveInitialDirectory(staleHintOps, "", "") { "/srv/old" to { false } }
        assertEquals("/home/deploy", staleRes.path)
        assertEquals("", staleRes.terminalPath)

        // 5. Valid hint opens canonical directory and sets terminalPath.
        val validRes = resolveInitialDirectory(staleHintOps, "", "") { "/srv/old" to { true } }
        assertEquals("/srv/old", validRes.path)
        assertEquals(listOf("in-/srv/old"), validRes.entries)
        assertEquals("/srv/old", validRes.terminalPath)
    }

    @Test
    fun `editableFormatForNewFile resolveRefreshedDocMode and filterAndSortEntries follow spec`() {
        assertEquals(ViewerFormat.CODE_OR_TEXT, editableFormatForNewFile("nginx.conf"))
        assertEquals(ViewerFormat.CODE_OR_TEXT, editableFormatForNewFile("icon.svg"))
        assertEquals(ViewerFormat.MARKDOWN, editableFormatForNewFile("README.md"))
        assertEquals(ViewerFormat.HTML, editableFormatForNewFile("index.html"))
        assertNull(editableFormatForNewFile("photo.png"))
        assertNull(editableFormatForNewFile("manual.pdf"))

        val snap = RemoteFileSnapshot("/a.md", "a.md", 10L, 1L, false, false, 0b110_100_100, "-rw-r--r--")
        val mdContent = RemoteFileContent.Text(snap, ViewerFormat.MARKDOWN, DecodedText("# hi", TextCharset.UTF_8, false, LineEnding.LF))
        val nextMdContent = RemoteFileContent.Text(snap.copy(size = 20L), ViewerFormat.MARKDOWN, DecodedText("# updated", TextCharset.UTF_8, false, LineEnding.LF))
        assertEquals(DocViewMode.SOURCE, resolveRefreshedDocMode(mdContent, DocViewMode.SOURCE, nextMdContent))
        assertEquals(DocViewMode.PREVIEW, resolveRefreshedDocMode(mdContent, DocViewMode.PREVIEW, nextMdContent))
        assertEquals(DocViewMode.SOURCE, resolveRefreshedDocMode(mdContent, DocViewMode.PREVIEW, RemoteFileContent.Binary(snap)))

        // Large read-only text: HTML opens as the rendered page, everything else (Markdown included) as source.
        val big = java.io.File("unused")
        val largeHtml = RemoteFileContent.LargeText(snap, ViewerFormat.HTML, big, TextCharset.UTF_8, LineEnding.LF)
        val largeMd = RemoteFileContent.LargeText(snap, ViewerFormat.MARKDOWN, big, TextCharset.UTF_8, LineEnding.LF)
        assertEquals(DocViewMode.PREVIEW, defaultDocMode(largeHtml))
        assertEquals(DocViewMode.SOURCE, defaultDocMode(largeMd))
        assertEquals(DocViewMode.SOURCE, resolveRefreshedDocMode(largeHtml, DocViewMode.SOURCE, largeHtml.copy()))
        assertEquals(DocViewMode.PREVIEW, resolveRefreshedDocMode(mdContent, DocViewMode.SOURCE, largeHtml))

        val entries = listOf(
            RemoteEntry(".env", "/app/.env", isDir = false, isLink = false, size = 12, mtime = 2, permissions = "-rw-------"),
            RemoteEntry("src", "/app/src", isDir = true, isLink = false, size = 0, mtime = 3, permissions = "drwxr-xr-x"),
            RemoteEntry("Server.kt", "/app/Server.kt", isDir = false, isLink = false, size = 100, mtime = 1, permissions = "-rw-r--r--"),
        )
        assertEquals(listOf("src", "Server.kt"), filterAndSortEntries(entries, FilesSort.NAME, showHidden = false).map { it.name })
        assertEquals(listOf("Server.kt"), filterAndSortEntries(entries, FilesSort.NAME, showHidden = false, filterQuery = "  serv ").map { it.name })
        assertTrue(filterAndSortEntries(entries, FilesSort.NAME, showHidden = false, filterQuery = "nomatch").isEmpty())
    }
}
