package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.ptyCloseFd
import com.briqt.moke.core.uniffi.ptySetWindowSize
import com.briqt.moke.core.uniffi.ptySpawnSubprocess
import com.briqt.moke.core.uniffi.ptyWaitFor
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class MoshPtyTest {
    @Test
    fun `treats Android and Linux pty EIO as closed slave`() {
        assertTrue(MoshPty.isClosed(IOException("read failed: EIO (I/O error)")))
        assertTrue(MoshPty.isClosed(IOException("Input/output error")))
    }

    @Test
    fun `finds EIO in wrapped cause`() {
        assertTrue(MoshPty.isClosed(IOException("read failed", IOException("EIO"))))
    }

    @Test
    fun `does not hide unrelated read failures`() {
        assertFalse(MoshPty.isClosed(IOException("bad file descriptor")))
    }

    @Test
    fun `rust pty spawns isolated child resizes window and reaps exit status`() {
        assumeTrue(System.getProperty("os.name").orEmpty().lowercase().contains("linux"))
        val spawned = ptySpawnSubprocess(
            cmd = "/bin/sh",
            cwd = "/tmp",
            args = listOf("sh", "-c", "printf '%s|%s\\n' \"\$CUSTOM_ENV\" \"\$(pwd)\"; exit 7"),
            envVars = listOf("CUSTOM_ENV=hello-rust-pty", "TERM=xterm-256color"),
            rows = 24,
            columns = 80,
            cellWidth = 10,
            cellHeight = 20,
        )
        assertTrue(spawned.pid > 0)
        assertTrue(spawned.masterFd >= 0)
        try {
            ptySetWindowSize(spawned.masterFd, 40, 120, 10, 20)
            val fd = FileDescriptor().also { target ->
                val field = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }
                field.setInt(target, spawned.masterFd)
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(256)
            try {
                val input = FileInputStream(fd)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            } catch (e: IOException) {
                assertTrue("unexpected read error: ${e.message}", MoshPty.isClosed(e))
            }
            assertTrue(out.toString(Charsets.UTF_8).contains("hello-rust-pty|/tmp"))
            assertEquals(7, ptyWaitFor(spawned.pid))
        } finally {
            ptyCloseFd(spawned.masterFd)
        }
    }
}
