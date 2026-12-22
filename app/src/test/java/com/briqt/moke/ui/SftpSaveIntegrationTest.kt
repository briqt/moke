package com.briqt.moke.ui

import com.briqt.moke.data.StoreResult.Saved
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.withTrustedHostKey
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.TextCodec
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Optional integration against a disposable server with a writable home directory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class SftpSaveIntegrationTest {
    @org.junit.After fun closeKernel() = finishTerminalApplication()

    @Test fun kernelPageSaveRechecksTheVersion(): Unit = runBlocking {
        val server = System.getenv("MOKE_SSH_IT")
        assumeTrue(server != null)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(
            host = server!!.substringBeforeLast(':').removeSurrounding("[", "]"),
            port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")),
            password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")),
        )
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val files = FilesController(app, this)
        try {
            withTrustedHostKey(KnownHosts.idOf(host.host, host.port)) {
                files.open(host.summary(), null, null, null)
                withTimeout(15_000) { files.state.first { it.path.isNotEmpty() || it.error.isNotEmpty() } }
                assertEquals("", files.state.value.error)
                val name = "save-${UUID.randomUUID()}.txt"
                assertTrue(files.createFile(name, files.state.value.origin))
                val path = files.viewerState.value.path
                // A second writer is a page the kernel runs.
                KernelFiles(host.summary(), null, app).use { other ->
                    suspend fun replace(body: String) {
                        val now = other.inspectAndRead(path, server = null) as RemoteFileContent.Text
                        val expected = checkNotNull(now.snapshot.evidence)
                        val result = other.saveTextFile(
                            path, expected, body, TextCodec.decodeText(byteArrayOf()), false, checkNotNull(now.origin).server,
                        )
                        assertTrue(result.result is SaveResult.Committed)
                    }
                    suspend fun settled() = withTimeout(15_000) { files.viewerState.first { !it.saving } }
                    try {
                        replace("first")
                        files.updateViewerEditorState(files.viewerState.value.savedCount, true, true, false)
                        files.saveViewerText("draft\n")
                        val first = checkNotNull(settled().pendingSave)
                        replace("second version")
                        files.confirmViewerConflictOverwrite(first.id)
                        val next = checkNotNull(settled().pendingSave)
                        files.confirmViewerConflictOverwrite(first.id)
                        files.dismissViewerConflict(first.id)
                        assertSame(next, files.viewerState.value.pendingSave)
                        assertEquals(14L, next.expected.attributes?.size)
                        files.confirmViewerConflictOverwrite(next.id)
                        files.confirmViewerConflictOverwrite(next.id)
                        val saved = settled()
                        assertEquals(1, saved.savedCount)
                        files.viewerSavedShown(1)
                        assertFalse(files.viewerState.value.unsaved)
                        assertEquals(6L, files.state.value.entries.single { it.path == path }.size)
                        val loaded = other.inspectAndRead(path, server = null)
                        assertEquals("draft\n", (loaded as RemoteFileContent.Text).decoded.text)
                        // A check reads what the file holds, asks in any case and writes nothing.
                        val evidence = checkNotNull(loaded.snapshot.evidence)
                        val server = checkNotNull(loaded.origin).server
                        for ((text, same) in listOf("draft\n" to true, "other\n" to false)) {
                            val check = other.saveTextFile(path, evidence, text, loaded.decoded, reviewOnly = true, server)
                            assertTrue(check.result is SaveResult.Conflict)
                            assertEquals(same, checkNotNull(check.file).contentEquals(check.draft))
                        }
                        assertEquals(evidence, other.inspectSnapshot(path).evidence)
                        // Text from another server is not written, neither over a connection that is there nor over one
                        // made for it.
                        suspend fun KernelFiles.send(text: String, to: HostKeys = server, answers: ULong? = null) =
                            runCatching { saveTextFile(path, evidence, text, loaded.decoded, false, to, answers) }
                        KernelFiles(host.summary(), null, app).use { fresh ->
                            // With nothing recorded any key would be trusted on first use. The dial of a save asks nobody.
                            val id = KnownHosts.idOf(host.host, host.port)
                            val record = checkNotNull(app.knownHosts.stored(id))
                            assertEquals(KnownHosts.Commit.Written, app.kernelStores.fingerprint(id, record))
                            assertTrue(fresh.send("other\n", server.copy(target = "SHA256:another")).isFailure)
                            assertNull(app.knownHosts.stored(id))
                            fresh.ensureConnected()
                            assertEquals(record, app.knownHosts.stored(id))
                            for (page in listOf(other, fresh)) assertEquals(
                                app.localized(R.string.sftp_save_other_key),
                                page.send("other\n", server.copy(target = "SHA256:another")).exceptionOrNull()?.message,
                            )
                            // Nor is an answer once the connection its question was asked on is gone.
                            val question = other.saveTextFile(path, evidence, "other\n", loaded.decoded, true, server)
                            other.probe("kill -9 \$PPID")
                            assertEquals(
                                app.localized(R.string.sftp_save_answer_stale),
                                other.send("other\n", answers = checkNotNull(question.connection)).exceptionOrNull()?.message,
                            )
                            assertEquals(evidence, fresh.inspectSnapshot(path).evidence)
                            // An ordinary save connects again.
                            assertTrue(other.send("someone\n").getOrThrow().result is SaveResult.Committed)
                        }
                        // The page of the document ended. The next save connects again, and still asks before it replaces
                        // what was written meanwhile.
                        files.setViewerDocMode(DocViewMode.EDIT)
                        files.updateViewerEditorState(files.viewerState.value.savedCount, true, true, false)
                        assertTrue(files.pauseForRecovery())
                        files.saveViewerText("mine\n")
                        files.confirmViewerConflictOverwrite(checkNotNull(settled().pendingSave).id)
                        assertEquals(2, settled().savedCount)
                        assertEquals("mine\n", (other.inspectAndRead(path, server = null) as RemoteFileContent.Text).decoded.text)
                    } finally {
                        assertTrue(files.delete(files.state.value.entries.single { it.path == path }))
                    }
                }
            }
        } finally {
            files.close()
        }
    }
}
