package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.CreateKind
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.core.uniffi.LocalRefusal
import com.briqt.moke.core.uniffi.OpenMode
import com.briqt.moke.core.uniffi.PreviewFormat
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileHostTest {
    private val cache: File = Files.createTempDirectory("file-host").toFile()

    @After
    fun cleanUp() {
        cache.deleteRecursively()
    }

    /** Records what it opened and closed instead of using real descriptors. */
    private class Recorded : Descriptors {
        val opened = mutableListOf<File>()
        val closed = mutableListOf<Int>()
        override fun create(file: File): Int {
            file.writeText("")
            opened += file
            return 100 + opened.size
        }
        override fun close(fd: Int) {
            closed += fd
        }
    }

    private fun create(kind: CreateKind, read: ULong) = HostWork(HostRequest.FileCreate(kind, read), ULong.MAX_VALUE)

    @Test
    fun onlyTheCopyAReadReceivedSurvivesIt() = runBlocking {
        val viewer = ViewerFiles(cache)
        val descriptors = Recorded()
        var alive = true
        val host = FileHost(viewer, live = { alive }, descriptors = descriptors)
        val handed = mutableListOf<AutoCloseable>()
        suspend fun ask(job: HostWork, resource: ULong = 9uL) = host.answer(7uL, resource, job) { handed += it }

        // Two passes of one preview read: each is a new copy with its own token.
        val first = ask(create(CreateKind.Cache(PreviewFormat.PDF), 1uL)) as HostAnswer.File
        val second = ask(create(CreateKind.Cache(PreviewFormat.PDF), 1uL)) as HostAnswer.File
        assertEquals(listOf(101, 102), listOf(first.fd, second.fd))
        assertEquals(9uL, second.resource)
        assertTrue(first.token != second.token && second.syncable && !second.adapted)
        assertEquals("pdf_viewer/7", descriptors.opened[0].parentFile!!.relativeTo(cache).path)
        // Each handed descriptor is closed by the host only if the kernel never takes it.
        assertEquals(2, handed.size)
        handed[0].close()
        assertEquals(listOf(101), descriptors.closed)

        // Receiving the second and releasing the read deletes only the first.
        assertEquals(descriptors.opened[1], viewer.accept(7uL, 1uL, second.token))
        viewer.release(7uL, 1uL)
        assertFalse(descriptors.opened[0].exists())
        assertTrue(descriptors.opened[1].exists())
        // A copy asked for after the release is refused and nothing is handed over.
        assertEquals(HostAnswer.Refused(LocalRefusal.OTHER), ask(create(CreateKind.Cache(PreviewFormat.PDF), 1uL)))
        assertEquals(2, handed.size)

        // A shared copy keeps its name in a directory of its own, deleted with it.
        val shared = ask(create(CreateKind.Shared("a/b"), 2uL)) as HostAnswer.File
        val file = descriptors.opened[2]
        assertEquals("a_b", file.name)
        assertTrue(shared.uri.endsWith("/a_b"))
        viewer.close(7uL)
        assertFalse(file.exists() || file.parentFile!!.exists())
        assertNull(viewer.accept(7uL, 2uL, shared.token))

        // Only a live root is served, and only its own copies are created.
        alive = false
        assertEquals(HostAnswer.Refused(LocalRefusal.OTHER), ask(create(CreateKind.Cache(PreviewFormat.PDF), 3uL)))
        alive = true
        assertEquals(HostAnswer.Refused(LocalRefusal.OTHER), ask(HostWork(HostRequest.FileOpen("u", OpenMode.READ), 0uL)))
        assertEquals(3, descriptors.opened.size)
    }

    @Test
    fun aCopyReleasedWhileItOpensIsDeletedAndRefused() = runBlocking {
        val viewer = ViewerFiles(cache)
        val opened = mutableListOf<File>()
        val closed = mutableListOf<Int>()
        // The read is released after its copy was named and before the file exists.
        val racing = object : Descriptors {
            override fun create(file: File): Int {
                viewer.release(7uL, 1uL)
                file.parentFile!!.mkdirs()
                file.writeText("")
                opened += file
                return 42
            }
            override fun close(fd: Int) {
                closed += fd
            }
        }
        val host = FileHost(viewer, live = { true }, descriptors = racing)
        val handed = mutableListOf<AutoCloseable>()
        val answer = host.answer(7uL, 9uL, create(CreateKind.Shared("a"), 1uL)) { handed += it }
        assertEquals(HostAnswer.Refused(LocalRefusal.OTHER), answer)
        assertEquals(listOf(42), closed)
        assertTrue(handed.isEmpty())
        assertFalse(opened.single().exists() || opened.single().parentFile!!.exists())
    }

    @Test
    fun eachRootKeepsItsCopiesApartAndEarlierProcessesLeaveNothing() {
        val stale = File(cache, "viewer_cache/1/old.txt").apply { parentFile!!.mkdirs(); writeText("") }
        val viewer = ViewerFiles(cache)
        val (_, a) = checkNotNull(viewer.create(1uL, 1uL, CreateKind.Cache(PreviewFormat.CODE_OR_TEXT)))
        a.writeText("a")
        // What an earlier process left went before this process wrote its first copy, and only then.
        assertFalse(stale.exists())
        val (_, b) = checkNotNull(viewer.create(2uL, 1uL, CreateKind.Cache(PreviewFormat.CODE_OR_TEXT)))
        b.writeText("b")
        assertTrue(a.exists())
        // Closing one root leaves another root's copies and a copy its receiver took.
        val (token, shared) = checkNotNull(viewer.create(1uL, 2uL, CreateKind.Shared("s")))
        shared.writeText("s")
        val taken = checkNotNull(viewer.accept(1uL, 2uL, token))
        viewer.close(1uL)
        assertFalse(a.exists())
        assertTrue(b.exists() && taken.exists())
        // The receiver deletes it with the directories only it kept.
        viewer.discard(taken)
        assertFalse(taken.parentFile!!.exists() || File(cache, "shared_readonly/1").exists())
        assertTrue(File(cache, "shared_readonly").exists() && b.exists())
    }
}
