package com.briqt.moke.sync

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.briqt.moke.data.CredentialCrypto
import com.briqt.moke.data.discardDamaged
import com.briqt.moke.data.recoverablePreferences
import com.briqt.moke.data.startedOver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONObject

private const val FILE = "moke_sync"

internal val Context.syncDataStore: DataStore<Preferences> by recoverablePreferences(FILE)

/** 本机保存的同步设置：WebDAV 服务与同步密码。只在本机，不进备份文件。 */
data class SyncSettings(
    val webDav: WebDavConfig,
    val syncPassword: String,
    val lastBackupMillis: Long? = null,
)

/** 「没设置过」与「设置过但读不出来」必须分开：后者要提示用户找回原来的备份密码。 */
sealed interface SyncConfig {
    data object None : SyncConfig
    data class Saved(val settings: SyncSettings) : SyncConfig

    /** [damaged]：文件已损坏并重置（原文件另存），重试没有用；否则是暂时读不到或解不开，数据还在。 */
    data class Unreadable(val damaged: Boolean) : SyncConfig
}

/**
 * 同步设置的持久化：整条 JSON 经 Keystore 加密后存 DataStore（规则同主机库；系统备份已排除）。
 * 其中的备份密码可能没有别处记着，丢了以前的备份就打不开。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncConfigStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(context.syncDataStore, CredentialCrypto::decrypt)

    private val key = stringPreferencesKey("config")

    private val reads = MutableStateFlow(0)

    private fun read(prefs: Preferences): SyncConfig {
        val raw = prefs[key] ?: return if (prefs.startedOver) SyncConfig.Unreadable(damaged = true) else SyncConfig.None
        return runCatching { parse(decrypt(raw)) }.getOrNull()?.let(SyncConfig::Saved)
            ?: SyncConfig.Unreadable(damaged = false)
    }

    val config: Flow<SyncConfig> = reads.flatMapLatest {
        dataStore.data.map(::read).catch { emit(SyncConfig.Unreadable(damaged = false)) }
    }.flowOn(Dispatchers.IO)

    val settings: Flow<SyncSettings?> = config.map { (it as? SyncConfig.Saved)?.settings }

    fun refresh() { reads.update { it + 1 } }

    private fun parse(json: String): SyncSettings? {
        val o = JSONObject(json)
        val url = o.optString("url")
        if (url.isBlank()) return null
        return SyncSettings(
            WebDavConfig(url, o.optString("username"), o.optString("password"),
                o.optString("directory").takeUnless { it.isEmpty() || it == WebDavConfig.EARLIER_DIRECTORY } ?: WebDavConfig.DEFAULT_DIRECTORY),
            o.optString("syncPassword"),
            o.optLong("lastBackupMillis", 0L).takeIf { it > 0L },
        )
    }
}

/** 用户移除配置时，损坏时另存的文件也不再留着；删不掉就抛出。 */
internal fun Context.discardDamagedSync() = discardDamaged(FILE)

internal fun SyncSettings.configJson(): String = JSONObject().apply {
    put("url", webDav.url)
    put("username", webDav.username)
    put("password", webDav.password)
    put("directory", webDav.directory)
    put("syncPassword", syncPassword)
    lastBackupMillis?.let { put("lastBackupMillis", it) }
}.toString()
