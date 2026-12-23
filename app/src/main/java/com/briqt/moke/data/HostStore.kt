package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONArray

internal val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "moke_hosts")

/**
 * 加密列表的一次读取结论。三态必须分开：冷启动还没读完（[Loading]）不能当成「没有」，
 * 密文解不开（[Unreadable]）不能当成「空」——否则引用它的主机会被误判为失效。
 */
sealed interface ListState<out T> {
    data object Loading : ListState<Nothing>
    data object Unreadable : ListState<Nothing>
    data class Ready<T>(val items: List<T>) : ListState<T>
}

/** 一次解码的完整结论：拿到的 JSON，以及「存量密文根本解不开」这个必须区分出来的状态。 */
internal data class DecodedHosts(val json: String, val unreadable: Boolean)

/**
 * 存储字节 → 解码结论的**纯逻辑**（[decrypt] 注入，便于 JVM 单测；线上就是 Keystore 那把）。
 *
 * 抽出来是因为这里出过一个静默毁数据的 bug：解密失败被 `getOrDefault("[]")` 吞掉，和「空列表」
 * 完全无法区分。这个分类必须有测试守着。
 */
internal fun decodeHosts(raw: String?, decrypt: (String) -> String): DecodedHosts = runCatching {
    val json = when {
        // 只有键不存在才是「没有」。已存在的空白串说明不了原来有什么，和坏密文一样解不开；
        // 当成空列表的话，本机的网络身份会被当作没有主人而清掉。
        raw == null -> "[]"
        // 旧版明文（以 '[' 开头），下次写入时自动加密。
        raw.trimStart().startsWith("[") -> raw
        else -> decrypt(raw)
    }
    val array = JSONArray(json)
    repeat(array.length()) { array.getJSONObject(it) }
    DecodedHosts(json, false)
}.getOrElse { DecodedHosts("[]", true) }

/** 主机列表持久化（DataStore Preferences，单个 JSON 字符串键；凭据经 Keystore 加密）。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HostStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(context.dataStore, CredentialCrypto::decrypt)

    private val key = stringPreferencesKey("hosts_json")
    private val reads = MutableStateFlow(0)
    private val decoded: Flow<DecodedHosts> = reads.flatMapLatest {
        dataStore.data.map { prefs -> decode(prefs[key]) }
            .catch { emit(DecodedHosts("[]", true)) }
    }.flowOn(Dispatchers.IO)

    fun refresh() { reads.update { it + 1 } }

    val hosts: Flow<List<Host>> = decoded.map { parse(it.json) }

    /**
     * 存量密文解不开（Keystore 密钥已失效）。
     *
     * 典型场景：整机备份恢复到新设备——DataStore 文件跟着备份过去了，Keystore 里的密钥没有。
     * 此前把这种情况和「空列表」混为一谈：界面显示一台主机都没有，而接下来任何一次写入
     * （连一次、拖一下排序）都会把密文覆盖成空数组，原数据**永久丢失**。现在它是一个显式状态，
     * UI 据此给出说明，写入时据此保护原记录。
     */
    val unreadable: Flow<Boolean> = decoded.map { it.unreadable }

    /** 同一份读取的三态视图（初值由订阅方给 [ListState.Loading]）。 */
    val state: Flow<ListState<Host>> = decoded.map { d ->
        if (d.unreadable) ListState.Unreadable else ListState.Ready(parse(d.json))
    }

    private fun decode(raw: String?): DecodedHosts = decodeHosts(raw, decrypt)

    private fun parse(json: String): List<Host> = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).map { Host.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** 序列化 + 加密；加密失败返回 null（调用方据此放弃写入，绝不退回明文）。 */
}
