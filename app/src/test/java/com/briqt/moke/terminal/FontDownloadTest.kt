// Copyright (C) 2026 Moke contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package com.briqt.moke.terminal

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.localized
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class FontDownloadTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val folder = File(app.filesDir, "fonts")
    private val fonts = FontRepository(app)

    /** Downloads what a server on this machine answers with: the headers after the status, and the body. */
    private fun download(headers: String, body: ByteArray, archive: Boolean = false, onProgress: (Float) -> Unit = {}): Result<Unit> =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        socket.getInputStream().bufferedReader().run { while (!readLine().isNullOrEmpty()) Unit }
                        socket.getOutputStream().run {
                            write("HTTP/1.1 200 OK\r\nConnection: close\r\n$headers\r\n\r\n".toByteArray())
                            write(body)
                            flush()
                        }
                    }
                }
            }
            download("http://127.0.0.1:${server.localPort}/font", archive, onProgress)
        }

    private fun download(url: String, archive: Boolean = false, onProgress: (Float) -> Unit = {}): Result<Unit> = runBlocking {
        fonts.download(FontSpec(id = "font", name = "Font", nameZh = "Font", license = "", cjk = false, bundled = false,
            url = url, archive = archive, entryHint = "Font", approxBytes = 1), onProgress)
    }

    private fun assertFailed(reason: Int, result: Result<*>) = assertEquals(app.localized(reason), result.exceptionOrNull()?.message)

    @Test fun onlyTheRequestIsBlamedOnTheNetwork() {
        val closed = ServerSocket(0).use { it.localPort }
        assertFailed(R.string.sync_err_network, download("http://127.0.0.1:$closed/font"))
        // The answer breaks off.
        assertFailed(R.string.sync_err_network, download("Transfer-Encoding: chunked", "ff\r\nabc".toByteArray()))
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { it.putNextEntry(ZipEntry("Font-Regular.ttf")); it.write(ByteArray(50_000) { i -> (i * i / 7).toByte() }) }
        }.toByteArray()
        assertFailed(R.string.font_unpack_failed, download("Content-Length: ${zip.size / 2}", zip.copyOf(zip.size / 2), archive = true))
        // Nothing can be written where the fonts go.
        folder.deleteRecursively()
        folder.writeText("")
        assertFailed(R.string.font_save_failed, download("Content-Length: 3", "abc".toByteArray()))
        val picked = File(app.cacheDir, "picked.ttf").apply { writeText("abc") }
        assertFailed(R.string.font_save_failed, runBlocking { fonts.importFont(Uri.fromFile(picked)) })
        assertFailed(R.string.font_read_failed, runBlocking { fonts.importFont(Uri.fromFile(File(app.cacheDir, "missing.ttf"))) })
    }

    @Test fun cancellingIsNotAFailureAndLeavesNothingBehind() {
        assertThrows(CancellationException::class.java) {
            download("Content-Length: 3", "abc".toByteArray()) { throw CancellationException("closed") }
        }
        assertFalse(File(app.cacheDir, "font.dl").exists())
        assertFalse(fonts.fileFor("font").exists())
    }
}
