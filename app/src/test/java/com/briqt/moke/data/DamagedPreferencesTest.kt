package com.briqt.moke.data

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.sync.SyncConfig
import com.briqt.moke.sync.SyncConfigStore
import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.sync.configJson
import com.briqt.moke.terminal.KnownHosts
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val Context.sample: DataStore<Preferences> by recoverablePreferences("sample")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DamagedPreferencesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val file by lazy { tmp.root.resolve("saved.preferences_pb") }
    private val copies by lazy { tmp.root.resolve("copies") }
    private val key = stringPreferencesKey("config")
    private val open: (String) -> String = { require(it.startsWith("sealed:")); it.removePrefix("sealed:").reversed() }
    private val seal: (String) -> String = { "sealed:" + it.reversed() }
    private val settings = SyncSettings(WebDavConfig("https://example.invalid", "me", "server-secret"), "backup-secret")

    private fun first() = copies.resolve("saved.preferences_pb.first")
    private fun latest() = copies.resolve("saved.preferences_pb.latest")

    /** One run of the process. */
    private suspend fun <T> run(use: suspend (DataStore<Preferences>) -> T): T = withTimeout(10_000) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try { use(recoverablePreferences(file, copies, scope)) } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    private fun damage(extra: Byte = 0): ByteArray {
        file.appendBytes(byteArrayOf(-1, -2, 0, 127, extra))
        return file.readBytes()
    }

    @Test fun damageIsKeptAndToldApartFromNeverConfigured(): Unit = runBlocking {
        run { store ->
            val config = SyncConfigStore(store, open)
            assertEquals(SyncConfig.None, config.config.first())
            store.edit { it[key] = seal(settings.configJson()) }
            assertEquals(SyncConfig.Saved(settings), config.config.first())
            // Still there, so not damaged: it may open the next time.
            var locked = true
            val slow = SyncConfigStore(store) { check(!locked); open(it) }
            assertEquals(SyncConfig.Unreadable(damaged = false), slow.config.first())
            locked = false
            slow.refresh()
            assertEquals(SyncConfig.Saved(settings), slow.config.first())
        }
        val original = damage()
        for (restart in 1..2) run { store ->
            assertEquals(SyncConfig.Unreadable(damaged = true), SyncConfigStore(store, open).config.first())
            assertArrayEquals(original, first().readBytes())
        }
        assertEquals(listOf(first()), copies.listFiles()!!.toList())
        val kept = first().readBytes().toString(Charsets.ISO_8859_1)
        for (secret in listOf("server-secret", "backup-secret")) assertFalse(secret in kept)
        // Connecting again settles it, and the copy stays for the old password.
        run { store ->
            val blobs = LegacyBlobs(mapOf(Block.SYNC to store), KnownHosts(app), seal, open)
            val absent = blobs.answer(StoreCall.Read(Block.SYNC, 1u)) as StoreReply.Missing
            val saved = StoreCall.Write(Block.SYNC, 1u, 1u, absent.version, settings.configJson().encodeToByteArray(), null)
            val written = blobs.answer(saved) as StoreReply.Durable
            assertEquals(SyncConfig.Saved(settings), SyncConfigStore(store, open).config.first())
            assertTrue(blobs.answer(saved.copy(commit = 2u, expected = written.version, bytes = null)) is StoreReply.Durable)
            assertEquals(SyncConfig.None, SyncConfigStore(store, open).config.first())
            assertArrayEquals(original, first().readBytes())
        }
    }

    @Test fun aSetupThatIsNotStoredLeavesTheNotice(): Unit = runBlocking {
        damage()
        run { store ->
            var canSeal = false
            var canDiscard = false
            var discarded = 0
            val blobs = LegacyBlobs(mapOf(Block.SYNC to store), KnownHosts(app), { check(canSeal); seal(it) }, open,
                discardSyncCopies = { if (!canDiscard) throw IOException("in use"); discarded++ })
            val config = SyncConfigStore(store, open).config
            val absent = blobs.answer(StoreCall.Read(Block.SYNC, 1u)) as StoreReply.Missing
            val save = StoreCall.Write(Block.SYNC, 1u, 1u, absent.version, settings.configJson().encodeToByteArray(), null)
            assertEquals(StoreReply.SealFailed, blobs.answer(save))
            assertEquals(SyncConfig.Unreadable(damaged = true), config.first())
            canSeal = true
            val saved = blobs.answer(save.copy(commit = 2u)) as StoreReply.Durable
            assertEquals(SyncConfig.Saved(settings), config.first())
            // The setup is what the page offers to remove, so it outlives a copy that could not be removed.
            val clear = save.copy(commit = 3u, expected = saved.version, bytes = null)
            assertEquals(StoreReply.Io, blobs.answer(clear))
            assertEquals(SyncConfig.Saved(settings), config.first())
            assertEquals(StoreReply.Conflict, blobs.answer(clear.copy(commit = 4u, expected = absent.version)))
            canDiscard = true
            assertTrue(blobs.answer(clear.copy(commit = 5u)) is StoreReply.Durable)
            assertEquals(1, discarded)
            assertEquals(SyncConfig.None, config.first())
        }
    }

    @Test fun theNoticeStaysWhenItsConfirmationIsNotStored(): Unit = runBlocking {
        damage()
        run { store ->
            var full = true
            val settings = SettingsStore(tmp.root, object : DataStore<Preferences> by store {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    if (full) throw IOException("no space") else store.updateData(transform)
            })
            assertFalse(settings.confirmStartedOver())
            assertTrue(settings.startedOver.first())
            full = false
            assertTrue(settings.confirmStartedOver())
            assertFalse(settings.startedOver.first())
        }
    }

    @Test fun nothingIsReplacedWithoutACopy(): Unit = runBlocking {
        val original = damage()
        copies.writeText("in the way")
        run { store ->
            assertTrue(runCatching { store.data.first() }.exceptionOrNull() is IOException)
            assertTrue(runCatching { store.edit { it[key] = "new" } }.exceptionOrNull() is IOException)
            assertEquals(SyncConfig.Unreadable(damaged = false), SyncConfigStore(store, open).config.first())
            assertArrayEquals(original, file.readBytes())
            // Once there is room again, the same process gets on.
            assertTrue(copies.delete())
            assertEquals(true, SettingsStore(tmp.root, store).startedOver.first())
            assertArrayEquals(original, first().readBytes())
        }
    }

    @Test fun anInterruptedReplacementIsRepeatedAndTheFirstCopySurvives(): Unit = runBlocking {
        val original = damage()
        // Ended while writing a copy, then between the copy and the replacement.
        assertTrue(copies.mkdirs())
        copies.resolve("${first().name}.tmp").writeBytes(original.copyOf(2))
        run { store -> assertTrue(store.data.first().startedOver) }
        file.writeBytes(original)
        run { store ->
            val saved = SettingsStore(tmp.root, store)
            assertTrue(saved.startedOver.first())
            saved.confirmStartedOver()
            assertFalse(saved.startedOver.first())
        }
        assertEquals(listOf(first()), copies.listFiles()!!.toList())
        for (extra in listOf<Byte>(1, 2)) {
            val later = damage(extra)
            run { store -> assertTrue(store.data.first().startedOver) }
            assertArrayEquals(original, first().readBytes())
            assertArrayEquals(later, latest().readBytes())
        }
    }

    @Test fun copiesStayOutOfSystemBackupsAndGoWithTheSetup(): Unit = runBlocking {
        withTimeout(10_000) {
            val saved = app.preferencesDataStoreFile("sample").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(-1, -2, 0, 127)) }
            assertTrue(app.sample.data.first().startedOver)
            assertSame(app.sample, app.sample)
            val kept = app.noBackupFilesDir.walk().filter(File::isFile).toList()
            assertEquals(listOf("${saved.name}.first"), kept.map { it.name })
            val unfinished = kept.single().resolveSibling("${saved.name}.latest.tmp").apply { writeText("part") }
            app.discardDamaged("sample")
            assertFalse(kept.single().exists() || unfinished.exists())
            app.discardDamaged("sample")
            assertTrue(kept.single().mkdirs() && kept.single().resolve("child").createNewFile())
            assertTrue(runCatching { app.discardDamaged("sample") }.exceptionOrNull() is IOException)
        }
    }
}
