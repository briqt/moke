package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.briqt.moke.core.uniffi.ReorderList
import com.briqt.moke.core.uniffi.commitListOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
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
        raw.isNullOrBlank() -> "[]"
        // 旧版明文（以 '[' 开头），下次 save 自动加密。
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
    private val encrypt: (String) -> String,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(context.dataStore, CredentialCrypto::encrypt, CredentialCrypto::decrypt)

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
     * UI 据此给出说明，[save] 据此拒绝写入。
     */
    val unreadable: Flow<Boolean> = decoded.map { it.unreadable }

    /** 同一份读取的三态视图（初值由订阅方给 [ListState.Loading]）。 */
    val state: Flow<ListState<Host>> = decoded.map { d ->
        if (d.unreadable) ListState.Unreadable else ListState.Ready(parse(d.json))
    }

    private fun decode(raw: String?): DecodedHosts = decodeHosts(raw, decrypt)

    /**
     * 写回主机列表。两条硬规则：
     *
     * 1. 存量密文解不开时**绝不写**——那一刻内存里的列表必然是空的，写下去就是把用户的连接抹掉。
     * 2. 加密失败时**绝不退回明文**——凭据明文落盘是安全事故，宁可这次改动不生效。
     *
     * @return 是否真的落盘；false = 被上面两条规则挡下。
     */
    suspend fun save(list: List<Host>): Boolean = withContext(Dispatchers.IO) {
        val encrypted = encode(list) ?: return@withContext false
        try {
            var written = false
            dataStore.edit { prefs ->
                // 在同一个事务里重新判定，避免「读到空 → 用户操作 → 写空」这条竞态。
                if (decode(prefs[key]).unreadable) return@edit
                prefs[key] = encrypted
                written = true
            }
            written
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun upsert(host: Host, current: List<Host>): Boolean =
        commit(host, editing = current.any { it.id == host.id }) is StoreResult.Saved

    suspend fun commit(host: Host, editing: Boolean, original: Host? = null): StoreResult<Host> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<Host> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val current = decode(prefs[key])
                if (current.unreadable) return@edit
                val records = parse(current.json)
                val live = records.firstOrNull { it.id == host.id }
                val draft = if (original != null && live != null) {
                    reconcileHostCredentials(original, host, live) ?: run {
                        result = StoreResult.Failed(StoreFailure.CONFLICT)
                        return@edit
                    }
                } else host
                when (val prepared = prepareHostEdit(records, draft, editing)) {
                    is StoreResult.Failed -> result = prepared
                    is StoreResult.Saved -> {
                        val encrypted = encode(prepared.value.items)
                        if (encrypted == null) result = StoreResult.Failed(StoreFailure.ENCRYPTION) else {
                            prefs[key] = encrypted
                            result = StoreResult.Saved(prepared.value.saved)
                        }
                    }
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    /** Remember a verified selection only while the captured connection still targets this record. */
    suspend fun rememberTmux(
        host: HostSummary,
        name: String,
        stamp: String,
        authorize: ((HostSummary, List<HostSummary>) -> Boolean)? = null,
    ): StoreResult<Unit> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<Unit> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val decoded = decode(prefs[key])
                if (decoded.unreadable) return@edit
                val current = parse(decoded.json)
                val old = current.firstOrNull { it.id == host.id }
                if (old == null) { result = StoreResult.Failed(StoreFailure.MISSING); return@edit }
                if (!sameTmuxTarget(old.summary(), host) || old.persistence != SessionPersistence.TMUX || host.persistence != SessionPersistence.TMUX) {
                    result = StoreResult.Failed(StoreFailure.CONFLICT)
                    return@edit
                }
                if (name.isEmpty() || stamp.isBlank()) { result = StoreResult.Failed(StoreFailure.INVALID); return@edit }
                val saved = old.copy(tmuxSessionName = name, tmuxTargetStamp = stamp)
                val encrypted = encode(current.map { if (it.id == saved.id) saved else it })
                if (encrypted == null) {
                    result = StoreResult.Failed(StoreFailure.ENCRYPTION)
                    return@edit
                }
                // All preparation precedes the synchronous authorization and assignment.
                if (authorize != null && !authorize(old.summary(), current.map { it.summary() })) {
                    result = StoreResult.Failed(StoreFailure.CONFLICT)
                    return@edit
                }
                prefs[key] = encrypted
                result = StoreResult.Saved(Unit)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    /** Clear memory only for routes whose current first hop actually uses this network. */
    suspend fun clearTmuxMemoryForNetwork(networkId: String): StoreResult<Unit> = withContext(Dispatchers.IO) {
        if (networkId.isBlank()) return@withContext StoreResult.Failed(StoreFailure.INVALID)
        try {
            var result: StoreResult<Unit> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val decoded = decode(prefs[key])
                if (decoded.unreadable) return@edit
                val current = parse(decoded.json)
                val byId = current.associateBy { it.id }
                var changed = false
                val next = current.map { host ->
                    val firstHop = if (host.jumpHostId.isBlank()) host else {
                        byId[host.jumpHostId]?.takeIf { it.id != host.id && it.jumpHostId.isBlank() }
                    }
                    if (firstHop?.networkId == networkId && (host.tmuxSessionName.isNotEmpty() || host.tmuxTargetStamp.isNotEmpty())) {
                        changed = true
                        host.copy(tmuxSessionName = "", tmuxTargetStamp = "")
                    } else host
                }
                if (!changed) { result = StoreResult.Saved(Unit); return@edit }
                val encrypted = encode(next)
                if (encrypted == null) result = StoreResult.Failed(StoreFailure.ENCRYPTION) else {
                    prefs[key] = encrypted
                    result = StoreResult.Saved(Unit)
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    suspend fun reorder(ids: List<String>): Boolean = updateAll { current ->
        commitListOrder(ReorderList.HOSTS, current.map { it.id }, ids).map { current[it.toInt()] }
    }

    /**
     * 只改一条记录的若干字段，**读-改-写在同一个 DataStore 事务里完成**。
     *
     * [upsert] 需要调用方交出"整张表 + 整条记录"，于是有两种丢改动的方式：调用方手里的记录是旧快照
     * （会话持有的 Host 是打开那一刻的），或两个写入并发各拿到旧列表。最近连接时间、tmux 会话名
     * 这类"顺手记一下"的字段一律走这里，避免顺手把用户的编辑抹掉。
     *
     * @return 是否真的落盘；false = 记录不存在，或被 [save] 的两条硬规则挡下。
     */
    suspend fun update(id: String, transform: (Host) -> Host): Boolean = withContext(Dispatchers.IO) {
        try {
            var written = false
            dataStore.edit { prefs ->
                val current = decode(prefs[key])
                if (current.unreadable) return@edit
                val next = updateHostIn(parse(current.json), id, transform) ?: return@edit
                prefs[key] = encode(next) ?: return@edit
                written = true
            }
            written
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 整表读-改-写在同一事务里完成；[transform] 返回 null 表示无需修改。
     * @return 存储可读（无论改没改）；false = 解不开或加密失败，什么也没写。
     */
    suspend fun updateAll(transform: (List<Host>) -> List<Host>?): Boolean = withContext(Dispatchers.IO) {
        try {
            var ok = false
            dataStore.edit { prefs ->
                val current = decode(prefs[key])
                if (current.unreadable) return@edit
                val next = transform(parse(current.json))
                if (next != null) prefs[key] = encode(next) ?: return@edit
                ok = true
            }
            ok
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun delete(host: Host, current: List<Host>): Boolean = remove(host.id) is StoreResult.Saved

    suspend fun remove(id: String): StoreResult<Unit> = withContext(Dispatchers.IO) {
        try {
            var result: StoreResult<Unit> = StoreResult.Failed(StoreFailure.UNREADABLE)
            dataStore.edit { prefs ->
                val decoded = decode(prefs[key])
                if (decoded.unreadable) return@edit
                val current = parse(decoded.json)
                if (current.none { it.id == id }) { result = StoreResult.Saved(Unit); return@edit }
                val encrypted = encode(current.filterNot { it.id == id })
                if (encrypted == null) result = StoreResult.Failed(StoreFailure.ENCRYPTION) else {
                    prefs[key] = encrypted
                    result = StoreResult.Saved(Unit)
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    private fun parse(json: String): List<Host> = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).map { Host.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** 序列化 + 加密；加密失败返回 null（调用方据此放弃写入，绝不退回明文）。 */
    private fun encode(list: List<Host>): String? {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        return runCatching { encrypt(arr.toString()) }.getOrNull()
    }
}

/** 按 id 改一条、其余原样返回；找不到返回 null（纯逻辑，便于单测）。 */
internal fun updateHostIn(list: List<Host>, id: String, transform: (Host) -> Host): List<Host>? {
    val idx = list.indexOfFirst { it.id == id }
    if (idx < 0) return null
    return list.toMutableList().also { it[idx] = transform(it[idx]) }
}

internal fun reconcileHostCredentials(base: Host, draft: Host, live: Host): Host? {
    if (base.id != draft.id || live.id != draft.id || base.hostProtocol != live.hostProtocol) return null
    fun sameAuth(a: Host, b: Host) = a.hostProtocol == b.hostProtocol && a.authType == b.authType &&
        a.keyId == b.keyId && a.privateKeyPem == b.privateKeyPem && a.passphrase == b.passphrase
    if (!sameAuth(base, draft) && !sameAuth(base, live) && !sameAuth(live, draft)) return null
    if (draft.password != base.password && live.password != base.password && draft.password != live.password) return null
    val auth = if (sameAuth(draft, base)) live else draft
    return draft.copy(hostProtocol = auth.hostProtocol, authType = auth.authType, keyId = auth.keyId,
        privateKeyPem = auth.privateKeyPem, passphrase = auth.passphrase,
        password = if (auth.isTelnet) "" else if (draft.password == base.password) live.password else draft.password)
}
