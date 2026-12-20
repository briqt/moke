package com.briqt.moke.sync

import android.os.Build
import android.provider.Settings
import com.briqt.moke.LanguageWrite
import com.briqt.moke.LocaleManager
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.TailscaleSshAuth
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun interface SyncRequests {
    suspend fun answer(call: SyncCall, waiter: TailscaleSshAuth.Owner): SyncReply
}

internal class SyncHost(
    private val app: MokeApplication,
    private val settings: SettingsStore = app.settingsStore,
) : SyncRequests {

    override suspend fun answer(call: SyncCall, waiter: TailscaleSshAuth.Owner): SyncReply =
        withContext(Dispatchers.IO) {
            check(!waiter.isCancelled)
            when (call) {
                SyncCall.DeviceInfo -> {
                    val device = runCatching {
                        Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)
                    }.getOrNull()?.takeIf(String::isNotBlank) ?: Build.MODEL.orEmpty()
                    val version = runCatching {
                        app.packageManager.getPackageInfo(app.packageName, 0).versionName
                    }.getOrNull() ?: "0"
                    SyncReply.Device(version, BackupName.PLATFORM_ANDROID, device, OffsetDateTime.now().toString())
                }
                is SyncCall.NetworkRemovalsFinished -> {
                    app.kernelHost.networkActions.end(call.operation)
                    SyncReply.Done
                }
                is SyncCall.NetworkLoggedIn -> {
                    val entry = NetworkEntry.fromJson(call.entry.obj())
                    SyncReply.LoggedIn(app.networks.hasLoggedIn(entry.summary()))
                }
                SyncCall.PrefsExport -> SyncReply.Exported(
                    encodePrefs(settings.exportChecked()).toString().encodeToByteArray(), LocaleManager.currentTag(app),
                )
                is SyncCall.PrefsImport -> restore(call)
                is SyncCall.Dav -> dav(call, waiter)
            }
        }

    private suspend fun restore(call: SyncCall.PrefsImport): SyncReply {
        val expected = decodePrefs(call.expected.obj())
        var preferences = StoreStatus.IO
        return try {
            val committed = settings.importChecked(decodePrefs(call.values.obj()), expected)
                ?: return SyncReply.Imported(StoreStatus.CONFLICT, StoreStatus.UNCHANGED)
            preferences = if (committed == expected) StoreStatus.UNCHANGED else StoreStatus.SAVED
            val language = when (LocaleManager.restore(app, call.language, call.expectedLanguage)) {
                LanguageWrite.CHANGED -> StoreStatus.SAVED
                LanguageWrite.SAME -> StoreStatus.UNCHANGED
                LanguageWrite.STALE -> StoreStatus.CONFLICT
                LanguageWrite.FAILED -> StoreStatus.IO
            }
            SyncReply.Imported(preferences, language)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncReply.Imported(preferences, StoreStatus.IO)
        }
    }

    private suspend fun dav(call: SyncCall.Dav, waiter: TailscaleSshAuth.Owner): SyncReply {
        val exchange = DavExchange()
        val unregister = waiter.onCancel(exchange::cancel)
        try {
            val cfg = call.config.obj()
            val config = WebDavConfig(cfg.getString("url"), cfg.getString("username"),
                cfg.getString("password"), cfg.getString("directory"))
            val client = WebDavClient(config, WebDavClient.sharedClient, exchange)
            return when (val op = call.op) {
                DavOp.Ensure -> { client.ensureDirectory(); SyncReply.Done }
                DavOp.List -> {
                    val files = JSONArray()
                    client.list().forEach { file ->
                        files.put(JSONObject().put("name", file.name).put("size", file.size)
                            .put("modifiedMillis", file.modifiedMillis))
                    }
                    SyncReply.Listed(files.toString().encodeToByteArray())
                }
                is DavOp.Get -> SyncReply.Body(client.download(op.name))
                is DavOp.Create -> if (client.create(op.name, op.bytes)) SyncReply.Created else SyncReply.Exists
                is DavOp.Delete -> { client.delete(op.name); SyncReply.Done }
            }
        } catch (e: WebDavException) {
            return SyncReply.DavFailed(e.failure.name, e.status)
        } finally {
            unregister()
        }
    }
}

private fun ByteArray.obj() = JSONObject(decodeToString(throwOnInvalidSequence = true))

private fun encodePrefs(values: Map<String, PrefValue>) = JSONObject().apply {
    for ((key, value) in values) {
        val pair = when (value) {
            is PrefValue.S -> "s" to value.v
            is PrefValue.B -> "b" to value.v
            is PrefValue.F -> "f" to value.v.toDouble()
            is PrefValue.I -> "i" to value.v
        }
        put(key, JSONObject().put("t", pair.first).put("v", pair.second))
    }
}

private fun decodePrefs(values: JSONObject): Map<String, PrefValue> = buildMap {
    for (key in values.keys()) {
        val item = values.optJSONObject(key) ?: continue
        val value = runCatching {
            when (item.optString("t")) {
                "s" -> PrefValue.S(item.getString("v"))
                "b" -> PrefValue.B(item.getBoolean("v"))
                "i" -> PrefValue.I(item.getInt("v"))
                "f" -> PrefValue.F(item.getDouble("v").toFloat())
                else -> null
            }
        }.getOrNull() ?: continue
        put(key, value)
    }
}
