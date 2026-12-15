package com.briqt.moke.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.terminal.sftp.TransferDirection
import com.briqt.moke.terminal.sftp.TransferState
import com.briqt.moke.terminal.sftp.TransferStore
import com.briqt.moke.terminal.sftp.TransferTask
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreResilienceTest {

    private class FailingPreferencesDataStore(
        private val failure: () -> Throwable,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw failure() }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            throw failure()
        }
    }

    @Test
    fun `SettingsStore falls back to safe defaults on IOException and CorruptionException`() = runBlocking {
        val tempDir = Files.createTempDirectory("moke-settings-test").toFile()
        try {
            for (err in listOf(
                { IOException("disk read error") },
                { CorruptionException("truncated proto") },
            )) {
                val store = SettingsStore(tempDir, FailingPreferencesDataStore(err))
                assertEquals(TerminalThemes.DEFAULT_ID, store.colorSchemeId.first())
                assertEquals(FontCatalog.DEFAULT_ID, store.primaryFontId.first())
                assertEquals(SettingsStore.DEFAULT_FONT_SIZE_SP, store.fontSizeSp.first())
                assertEquals(false, store.autoTrustNewHostKey.first())
                assertTrue(store.exportSyncable().isEmpty())
                assertEquals(emptyPreferences(), store.repairUnavailableFontSelections())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ReplaceFileCorruptionHandler recovers corrupted preferences file on disk`() = runBlocking {
        val tempDir = Files.createTempDirectory("moke-corrupt-pb").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val pbFile = File(tempDir, "moke_settings.preferences_pb").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x7F, 0x13))
            }
            val dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { pbFile },
            )
            val store = SettingsStore(tempDir, dataStore)
            assertEquals(TerminalThemes.DEFAULT_ID, store.colorSchemeId.first())
            store.setFontSize(14f)
            assertEquals(14f, store.fontSizeSp.first())
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun transferStoragePropagatesIoFailuresAndBacksUpUnreadableDocuments() = runBlocking {
        val store = TransferStore(FailingPreferencesDataStore { IOException("locked preferences") })
        assertTrue(runCatching { store.load() }.exceptionOrNull() is IOException)
        val task = TransferTask(
            id = "t1",
            hostId = "h1",
            hostLabel = "prod",
            direction = TransferDirection.DOWNLOAD,
            name = "dump.sql",
            remotePath = "/tmp/dump.sql",
            localUri = "content://downloads/1",
            total = 1024L,
            done = 512L,
            state = TransferState.FAILED,
        )
        assertTrue(runCatching { store.save(listOf(task)) }.exceptionOrNull() is IOException)
        val key = androidx.datastore.preferences.core.stringPreferencesKey("tasks_json")
        val dir = Files.createTempDirectory("transfer-store").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = dir.resolve("tasks.preferences_pb")
            val data = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            val recovering = TransferStore(data, file)
            for (raw in listOf("[", "[] garbage")) {
                data.edit { it[key] = raw }
                val result = recovering.load()
                assertTrue(result.tasks.isEmpty())
                assertEquals(null, checkNotNull(result.recovery).discarded)
                assertEquals(raw, dir.resolve("transfer-recovery/moke_transfers.corrupt").readText())
                recovering.save(listOf(task))
                assertEquals(listOf(task), recovering.load().tasks)
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
