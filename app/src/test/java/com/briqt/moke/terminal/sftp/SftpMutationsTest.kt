package com.briqt.moke.terminal.sftp

import java.io.IOException
import net.schmizz.sshj.sftp.FileMode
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
}
