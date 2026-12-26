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
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FontDownloadTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val folder = File(app.filesDir, "fonts")
    private val fonts = FontRepository(app)
    private val font = "abc".toByteArray()
    private val whole = "Content-Length: ${font.size}"
    private val brokenZip = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { it.putNextEntry(ZipEntry("Font-Regular.ttf")); it.write(ByteArray(50_000) { i -> (i * i / 7).toByte() }) }
    }.toByteArray().let { it.copyOf(it.size / 2) }

    /** Downloads what a server on this machine answers with: the headers after the status, and the body. */
    private fun download(headers: String, body: ByteArray, archive: Boolean = false, sha256: String? = null,
        refused: Boolean = false, onProgress: (Job) -> Unit = {}): Result<Unit> =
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
            download(server.localPort, archive, sha256, refused, onProgress)
        }

    /** [onProgress] gets the job of the download. */
    private fun download(port: Int, archive: Boolean = false, sha256: String? = null, refused: Boolean = false,
        onProgress: (Job) -> Unit = {}): Result<Unit> = runBlocking {
        val job = coroutineContext.job
        fonts.download(FontSpec(id = "font", name = "Font", license = "", cjk = false, bundled = false,
            url = "http://127.0.0.1:$port/font", archive = archive, entryHint = "Font", approxBytes = 1, sha256 = sha256),
            commit = { place -> if (!refused) place(); !refused }) { onProgress(job) }
    }

    private val closedPort get() = ServerSocket(0).use { it.localPort }

    private fun import(name: String) = runBlocking { fonts.importFont(Uri.fromFile(File(app.cacheDir, name))) }

    private fun assertFailed(reason: Int, result: Result<*>) = assertEquals(app.localized(reason), result.exceptionOrNull()?.message)

    /** While the data is being read as a whole, or once another app has it. */
    @Test fun nothingIsPutInPlaceWhenThatIsRefused() {
        folder.deleteRecursively()
        assertFailed(R.string.font_save_failed, download(whole, font, refused = true))
        assertEquals(emptyList<String>(), folder.list().orEmpty().toList())
    }

    @Test fun onlyTheRequestIsBlamedOnTheNetwork() {
        assertFailed(R.string.sync_err_network, download(closedPort))
        // The answer breaks off.
        assertFailed(R.string.sync_err_network, download("Transfer-Encoding: chunked", "ff\r\nabc".toByteArray()))
        assertFailed(R.string.font_unpack_failed, download("Content-Length: ${brokenZip.size}", brokenZip, archive = true))
        assertFailed(R.string.font_read_failed, import("missing.ttf"))
        for (content in listOf(font, ByteArray(2000) { 'x'.code.toByte() })) {
            File(app.cacheDir, "picked.ttf").writeBytes(content)
            assertFailed(R.string.font_invalid, import("picked.ttf"))
        }
        // Nothing can be written where the fonts go.
        folder.deleteRecursively()
        folder.writeText("")
        assertFailed(R.string.font_save_failed, download(whole, font))
        assertFailed(R.string.font_save_failed, import("picked.ttf"))
    }

    @Test fun givingUpAnImportIsNotAnUnreadableFile() {
        val uri = Uri.parse("content://fonts/picked")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { throw CancellationException("closed") }
        assertThrows(CancellationException::class.java) { runBlocking { fonts.importFont(uri) } }
        assertEquals(emptyList<File>(), folder.listFiles().orEmpty().toList())
    }

    @Test fun anInstalledFontStaysUntilTheNextOneIsComplete() {
        val installed = fonts.fileFor("font").apply { parentFile!!.mkdirs(); writeText("installed") }
        fun assertHolds(content: String) {
            assertEquals(content, installed.readText())
            assertEquals(listOf(installed), folder.listFiles()!!.toList())
            assertEquals(emptyList<File>(), app.cacheDir.listFiles().orEmpty().toList())
        }
        assertFailed(R.string.sync_err_network, download(closedPort))
        assertHolds("installed")
        assertFailed(R.string.font_checksum_failed, download(whole, font, sha256 = "00"))
        assertHolds("installed")
        assertFailed(R.string.font_unpack_failed, download("Content-Length: ${brokenZip.size}", brokenZip, archive = true))
        assertHolds("installed")
        for (cancel in listOf<(Job) -> Unit>({ it.cancel() }, { throw CancellationException("closed") })) {
            assertThrows(CancellationException::class.java) { download(whole, font, onProgress = cancel) }
            assertHolds("installed")
        }
        download(whole, font).getOrThrow()
        assertHolds("abc")
    }
}
