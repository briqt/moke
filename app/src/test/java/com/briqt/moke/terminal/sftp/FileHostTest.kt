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
        assertEquals("pdf_viewer", descriptors.opened[0].parentFile!!.name)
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
}
