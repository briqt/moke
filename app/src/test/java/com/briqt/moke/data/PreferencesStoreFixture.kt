package com.briqt.moke.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

/** Real file-backed Preferences DataStores; only the Android Keystore boundary is substituted. */
abstract class PreferencesStoreFixture {
    @get:Rule val temporary = TemporaryFolder()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)
    private var nextFile = 0

    protected suspend fun preferences(key: String, raw: String): DataStore<Preferences> {
        val file = File(temporary.root, "store-${nextFile++}.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        store.edit { it[stringPreferencesKey(key)] = raw }
        return store
    }

    protected suspend fun raw(store: DataStore<Preferences>, key: String): String =
        store.data.first()[stringPreferencesKey(key)]!!

    protected val encrypt: (String) -> String = { "sealed:$it" }
    protected val decrypt: (String) -> String = { require(it.startsWith("sealed:")); it.removePrefix("sealed:") }

    @After fun closeStores() = runBlocking { job.cancelAndJoin() }
}
