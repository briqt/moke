package com.briqt.moke.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.Language
import com.briqt.moke.LocaleManager
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.StoreStatus
import com.briqt.moke.core.uniffi.SyncCall
import com.briqt.moke.core.uniffi.SyncReply
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TailscaleSshAuth
import com.briqt.moke.ui.finishTerminalApplication
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class SyncPreferencesTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val size = floatPreferencesKey("font_size_sp_f")
    private val font = stringPreferencesKey("primary_font_id")
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val snapshot = transform(data.value)
            if (snapshot[font] == FontCatalog.DEFAULT_ID) throw IOException("Font write failed")
            // Another writer wins immediately after the first transaction.
            data.value = snapshot.toMutablePreferences().apply { this[size] = 17f }
            return snapshot
        }
    }

    @After fun finish() = finishTerminalApplication()

    private suspend fun restore(values: String, language: String?): SyncReply.Imported {
        val request = SyncCall.PrefsImport("{}".encodeToByteArray(), values.encodeToByteArray(),
            LocaleManager.currentTag(app), language)
        return SyncHost(app, SettingsStore(app, store)).answer(request, TailscaleSshAuth.Owner()) as SyncReply.Imported
    }

    @Test fun laterUserEditDoesNotCountAsAnImportedChange(): Unit = runBlocking {
        withTimeout(5000) {
            assertEquals(StoreStatus.UNCHANGED, restore("{}", null).preferences)
            assertEquals(17f, store.data.value[size])
        }
    }

    @Test fun failedFontNormalizationCannotCommitPreferencesOrLanguage(): Unit = runBlocking {
        withTimeout(5000) {
            val old = LocaleManager.currentTag(app)
            val next = if (old == Language.ENGLISH.tag) Language.JAPANESE.tag else Language.ENGLISH.tag
            try {
                val result = restore("""{"primary_font_id":{"t":"s","v":"missing"}}""", next)
                assertEquals(StoreStatus.IO, result.preferences)
                assertEquals(emptyPreferences(), store.data.value)
                assertEquals(old, LocaleManager.currentTag(app))
            } finally {
                if (LocaleManager.currentTag(app) != old) LocaleManager.setTag(app, old)
            }
        }
    }
}
