package com.briqt.moke.terminal.sftp

import java.io.IOException
import java.util.EnumSet
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpMutationsTest {

    private class FakeMutationOps(
        private val tree: MutableMap<String, MutableList<RawDirEntry>> = mutableMapOf(),
        val existingPaths: MutableSet<String> = mutableSetOf(),
    ) : SftpMutationOps {
        val log = mutableListOf<String>()

        override fun renameNoOverwrite(oldPath: String, newPath: String) {
            log += "rename:$oldPath->$newPath"
            if (newPath in existingPaths) {
                throw SFTPException(StatusCode.FAILURE, "File already exists")
            }
            existingPaths.remove(oldPath)
            existingPaths.add(newPath)
        }

        override fun rm(path: String) {
            log += "rm:$path"
            existingPaths.remove(path)
        }

        override fun rmdir(path: String) {
            log += "rmdir:$path"
            tree.remove(path)
            existingPaths.remove(path)
        }

        override fun listRaw(dir: String): List<RawDirEntry> {
            log += "ls:$dir"
            return tree[dir]?.toList() ?: throw IOException("Not a directory: $dir")
        }
    }

    @Test
    fun `rename validation handles unchanged invalid and valid names`() {
        assertEquals(RenameValidation.NoOp, validateEntryRename("nginx.conf", "nginx.conf"))
        assertEquals(RenameValidation.NoOp, validateEntryRename("nginx.conf", "  nginx.conf  "))

        for (bad in listOf("", "   ", ".", "..", "a/b", "/root", "a\nb", "a\rb", "a\u0000b")) {
            assertEquals("Expected Invalid for '$bad'", RenameValidation.Invalid, validateEntryRename("old.txt", bad))
        }

        assertEquals(RenameValidation.Valid("new.conf"), validateEntryRename("old.conf", " new.conf "))
        assertEquals(RenameValidation.Valid(".env.production"), validateEntryRename(".env", ".env.production"))
        assertEquals(RenameValidation.Valid("配置 备份.yaml"), validateEntryRename("a.yaml", "配置 备份.yaml"))
    }

    @Test
    fun `rename calls non-overwrite SFTP rename and fails when sibling exists`() {
        val ops = FakeMutationOps(
            existingPaths = mutableSetOf("/etc/app/a.conf", "/etc/app/b.conf"),
        )
        val failure = assertThrows(SFTPException::class.java) {
            performRename(ops, "/etc/app", "a.conf", "b.conf")
        }
        assertEquals(StatusCode.FAILURE, failure.statusCode)
        assertTrue("/etc/app/b.conf" in ops.existingPaths)

        val renamed = performRename(ops, "/etc/app", "a.conf", "c.conf")
        assertEquals("/etc/app/c.conf", renamed)
        assertTrue("/etc/app/c.conf" in ops.existingPaths)
        assertFalse("/etc/app/a.conf" in ops.existingPaths)
    }

    @Test
    fun `delete regular file and file symlink only calls rm`() {
        val ops = FakeMutationOps()
        performDelete(ops, "/var/log/app.log", isDir = false, isLink = false)
        performDelete(ops, "/var/log/latest.log", isDir = false, isLink = true)
        assertEquals(
            listOf("rm:/var/log/app.log", "rm:/var/log/latest.log"),
            ops.log,
        )
    }

    @Test
    fun `delete symlink pointing to directory removes only symlink and never traverses target`() {
        val targetFiles = mutableListOf(
            RawDirEntry("important.db", FileMode.Type.REGULAR),
            RawDirEntry("secret.key", FileMode.Type.REGULAR),
        )
        val ops = FakeMutationOps(
            tree = mutableMapOf(
                "/srv/shared_data" to targetFiles,
                // Even if someone erroneously tried to ls the symlink path, catch it:
                "/srv/current_release" to targetFiles,
            ),
        )

        // SftpSession.list sets BOTH isDir = true AND isLink = true for a symlink pointing to a directory!
        performDelete(ops, "/srv/current_release", isDir = true, isLink = true)

        assertEquals(listOf("rm:/srv/current_release"), ops.log)
        assertEquals(2, targetFiles.size)
    }

    @Test
    fun `delete real directory recursively removes contents post-order without following child symlinks`() {
        val protectedTarget = mutableListOf(RawDirEntry("keep.txt", FileMode.Type.REGULAR))
        val ops = FakeMutationOps(
            tree = mutableMapOf(
                "/tmp/work" to mutableListOf(
                    RawDirEntry(".", FileMode.Type.DIRECTORY),
                    RawDirEntry("..", FileMode.Type.DIRECTORY),
                    RawDirEntry("readme.md", FileMode.Type.REGULAR),
                    RawDirEntry("linked_dir", FileMode.Type.SYMLINK),
                    RawDirEntry("pipe.sock", FileMode.Type.FIFO_SPECIAL),
                    RawDirEntry("sub", FileMode.Type.DIRECTORY),
                ),
                "/tmp/work/sub" to mutableListOf(
                    RawDirEntry("nested.txt", FileMode.Type.REGULAR),
                ),
                "/tmp/work/linked_dir" to protectedTarget,
            ),
        )

        performDelete(ops, "/tmp/work", isDir = true, isLink = false)

        assertEquals(
            listOf(
                "ls:/tmp/work",
                "rm:/tmp/work/readme.md",
                "rm:/tmp/work/linked_dir",
                "rm:/tmp/work/pipe.sock",
                "ls:/tmp/work/sub",
                "rm:/tmp/work/sub/nested.txt",
                "rmdir:/tmp/work/sub",
                "rmdir:/tmp/work",
            ),
            ops.log,
        )
        assertSame("keep.txt", protectedTarget.single().name)
    }

    @Test
    fun `recursive delete guards against excessive directory depth`() {
        val tree = mutableMapOf<String, MutableList<RawDirEntry>>()
        var cur = "/deep"
        for (i in 0..70) {
            val nextName = "d$i"
            tree[cur] = mutableListOf(RawDirEntry(nextName, FileMode.Type.DIRECTORY))
            cur = "$cur/$nextName"
        }
        val ops = FakeMutationOps(tree = tree)
        assertThrows(IOException::class.java) {
            performDelete(ops, "/deep", isDir = true, isLink = false, maxDepth = 8)
        }
    }

    @Test
    fun `recursive delete and rename reject malicious server path traversal entry names`() {
        for (malicious in listOf("/etc/passwd", "../../outside", "sub/escape", "bad\u0000name", "")) {
            val ops = FakeMutationOps(
                tree = mutableMapOf(
                    "/tmp/victim" to mutableListOf(RawDirEntry(malicious, FileMode.Type.REGULAR)),
                ),
            )
            assertThrows("Expected IOException for '$malicious'", IOException::class.java) {
                performDelete(ops, "/tmp/victim", isDir = true, isLink = false)
            }
            assertFalse(ops.log.any { it.startsWith("rm:") })
        }

        val renameOps = FakeMutationOps()
        assertThrows(IllegalArgumentException::class.java) {
            performRename(renameOps, "/tmp", "../escape", "clean.txt")
        }
    }

    private class FakeCreateFileOps(
        val existingEntries: MutableSet<String> = mutableSetOf(),
        val raceOnOpen: Boolean = false,
    ) : SftpCreateFileOps {
        val log = mutableListOf<String>()
        var lastModes: EnumSet<OpenMode>? = null

        override fun lstatExists(path: String): Boolean {
            log += "lstat:$path"
            return path in existingEntries
        }

        override fun createExclusiveEmpty(path: String, modes: EnumSet<OpenMode>) {
            log += "open:$path"
            lastModes = EnumSet.copyOf(modes)
            if (raceOnOpen) {
                existingEntries += path
                throw SFTPException(StatusCode.FAILURE, "Failure")
            }
            if (path in existingEntries) {
                throw SFTPException(StatusCode.FILE_ALREADY_EXISTS, "File exists")
            }
            existingEntries += path
        }

        override fun statSnapshot(path: String): RemoteFileSnapshot {
            log += "stat:$path"
            return RemoteFileSnapshot(
                path = path,
                name = RemotePath.name(path),
                size = 0L,
                mtime = 1_700_000_000L,
                isDir = false,
                isSymlink = false,
                permissionsMask = 0b110_100_100,
                permissions = "-rw-r--r--",
            )
        }
    }

    @Test
    fun `createEmptyFile uses WRITE CREAT EXCL without TRUNC and validates names`() {
        val modes = createEmptyFileOpenModes()
        assertEquals(EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL), modes)
        assertFalse(OpenMode.TRUNC in modes)

        val ops = FakeCreateFileOps()
        for (bad in listOf("", "   ", ".", "..", "sub/file.txt", "/etc/hosts", "a\nb", "a\rb", "a\u0000b")) {
            assertThrows("Expected IllegalArgumentException for '$bad'", IllegalArgumentException::class.java) {
                performCreateEmptyFile(ops, "/srv/app", bad, "exists")
            }
        }
        assertTrue(ops.log.isEmpty())

        val created = performCreateEmptyFile(ops, "/srv/app", "  config.yaml  ", "exists")
        assertEquals("/srv/app/config.yaml", created.path)
        assertEquals("config.yaml", created.name)
        assertEquals(0L, created.size)
        assertEquals(EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL), ops.lastModes)
        assertEquals(
            listOf("lstat:/srv/app/config.yaml", "open:/srv/app/config.yaml", "stat:/srv/app/config.yaml"),
            ops.log,
        )
    }

    @Test
    fun `createEmptyFile rejects existing file or broken symlink before opening and maps open race`() {
        val existingOps = FakeCreateFileOps(existingEntries = mutableSetOf("/srv/app/broken-link"))
        val conflict = assertThrows(SftpEntryExistsException::class.java) {
            performCreateEmptyFile(existingOps, "/srv/app", "broken-link", "Already exists")
        }
        assertEquals("Already exists", conflict.message)
        assertEquals(listOf("lstat:/srv/app/broken-link"), existingOps.log)

        val racingOps = FakeCreateFileOps(raceOnOpen = true)
        val raceConflict = assertThrows(SftpEntryExistsException::class.java) {
            performCreateEmptyFile(racingOps, "/srv/app", "race.txt", "Already exists")
        }
        assertEquals("Already exists", raceConflict.message)
    }

    @Test
    fun `a dead precheck opens a fresh client and checks again before writing`() {
        for (operation in listOf("mkdir", "rename")) {
            val calls = mutableListOf<String>()
            var generation = 0
            runMutationWithPrecheck({ generation }, { false }, { generation++ }, { client ->
                calls += "lstat-$client"
                if (client == 0) throw IOException("closed")
            }) { client -> calls += "$operation-$client" }
            assertEquals(listOf("lstat-0", "lstat-1", "$operation-1"), calls)
        }
    }

    @Test
    fun `lost mutation replies never repeat the request`() {
        for (operation in listOf("mkdir", "rename")) {
            var writes = 0
            var resets = 0
            val lost = IOException("lost response to $operation")
            val error = assertThrows(IOException::class.java) {
                runMutationWithPrecheck({ Unit }, { false }, { resets++ }, {}) {
                    writes++
                    throw lost
                }
            }
            assertSame(lost, error)
            assertEquals(1, writes)
            assertEquals(0, resets)
        }
    }

    @Test
    fun `server status and authentication errors stop at precheck`() {
        val failures = listOf(
            SFTPException(StatusCode.NO_SUCH_FILE, "missing"),
            SFTPException(StatusCode.PERMISSION_DENIED, "denied"),
            com.briqt.moke.terminal.TailscaleSshAuthException(com.briqt.moke.terminal.TailscaleSshAuthFailureKind.entries.first(), "denied"),
        )
        for (failure in failures) {
            val thrown = assertThrows(Exception::class.java) {
                runMutationWithPrecheck({ Unit }, { false }, { error("unexpected reconnect") }, { throw failure }) {
                    error("unexpected mutation")
                }
            }
            assertSame(failure, thrown)
        }
    }
}
