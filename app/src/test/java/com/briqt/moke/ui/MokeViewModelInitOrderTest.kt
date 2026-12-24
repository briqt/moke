package com.briqt.moke.ui

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.update.UpdateInfo
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MokeViewModelInitOrderTest {
    @Test
    fun `observeUpdateInfo emits synchronously on pre-warmed DataStore without throwing`() = runBlocking {
        val tempDir = Files.createTempDirectory("moke-vm-update-test").toFile()
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = dsScope,
                produceFile = { File(tempDir, "moke_settings.preferences_pb") },
            )
            val settings = SettingsStore(tempDir, dataStore)
            settings.recordUpdateCheck(
                1_700_000_000_000L,
                "v0.2.6-rc.4",
                "https://github.com/briqt/moke-terminal/releases/tag/v0.2.6-rc.4",
            )
            // Pre-warm DataStore cache just like MokeApplication.mirrorHostKeyPolicy() does before MokeViewModel.<init>().
            assertEquals("v0.2.6-rc.4", settings.latestSeenTag.first())

            val flowOlder = observeUpdateInfo(
                settings,
                vmScope,
                currentVersion = "0.2.6-rc.3",
                computeDispatcher = Dispatchers.Unconfined,
            )
            assertEquals(
                UpdateInfo("v0.2.6-rc.4", "https://github.com/briqt/moke-terminal/releases/tag/v0.2.6-rc.4"),
                flowOlder.value,
            )

            val flowCurrent = observeUpdateInfo(
                settings,
                vmScope,
                currentVersion = "0.2.6-rc.4",
                computeDispatcher = Dispatchers.Unconfined,
            )
            assertNull(flowCurrent.value)

            val flowNullVersion = observeUpdateInfo(
                settings,
                vmScope,
                currentVersion = null,
                computeDispatcher = Dispatchers.Unconfined,
            )
            assertNull(flowNullVersion.value)
        } finally {
            vmScope.cancel()
            dsScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
