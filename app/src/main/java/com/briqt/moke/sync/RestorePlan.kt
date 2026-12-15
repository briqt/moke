package com.briqt.moke.sync

import com.briqt.moke.core.uniffi.RestoreChanges
import com.briqt.moke.core.uniffi.RestoreFingerprint
import com.briqt.moke.core.uniffi.RestoreHost
import com.briqt.moke.core.uniffi.RestoreKey
import com.briqt.moke.core.uniffi.RestoreNetwork
import com.briqt.moke.core.uniffi.RestoreOptions
import com.briqt.moke.core.uniffi.RestoreSnapshot
import com.briqt.moke.core.uniffi.restoreKeyMapping
import com.briqt.moke.core.uniffi.restoreKeysRequired
import com.briqt.moke.core.uniffi.restoreNetworkMapping
import com.briqt.moke.core.uniffi.restoreNetworksRequired
import com.briqt.moke.core.uniffi.restorePlan
import com.briqt.moke.core.uniffi.restoreRemapKey
import com.briqt.moke.data.Host
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry

enum class RestoreCategory { HOSTS, KEYS, NETWORKS, FINGERPRINTS, SETTINGS }

/** 合并：文件里有的新增或覆盖，本机独有的保留。替换：勾上的类别变得和文件完全一致。 */
enum class RestoreMode { MERGE, REPLACE }

/** 恢复前的本机快照（只读）。也是预览基线：应用时与当前值比较，变了就拒绝这份计划。 */
data class LocalState(
    val hosts: List<Host>,
    val networks: List<NetworkEntry>,
    val knownHosts: Map<String, String>,
    val hostGroupOrder: List<String>,
    val hostCollapsedGroups: List<String>,
    val keys: List<KeyEntry> = emptyList(),
    /** 同步白名单里的偏好与界面语言。 */
    val settings: Map<String, PrefValue> = emptyMap(),
    val language: String = "",
)

/** What the preview was computed from; [SyncController.apply] re-checks it before each write. */
class RestoreBaseline internal constructor(
    val local: LocalState,
    internal val options: RestoreOptions,
    internal val changes: RestoreChanges,
    /** The backup itself: what unselected categories are expected to look like. */
    internal val file: RestoreSnapshot,
)

data class Diff<T>(val added: List<T>, val updated: List<T>, val removed: List<T>) {
    val isEmpty: Boolean get() = added.isEmpty() && updated.isEmpty() && removed.isEmpty()
}

data class KeyPlan(
    /** 写入后的完整列表（顺序即最终顺序）。 */
    val result: List<KeyEntry>,
    val diff: Diff<KeyEntry>,
)

data class NetworkPlan(
    /** 写入后的完整列表（顺序即最终顺序）。 */
    val result: List<NetworkEntry>,
    val diff: Diff<NetworkEntry>,
    /** 控制服务器变了的本机 tailnet（旧条目）：要先按退出登录处理，再写新配置。 */
    val identityReset: List<NetworkEntry>,
    /** 超出 tailnet 数量上限、没有写入的文件条目。 */
    val skipped: List<NetworkEntry>,
)

data class HostPlan(
    val result: List<Host>,
    val diff: Diff<Host>,
    val groupOrder: List<String>,
    val collapsedGroups: List<String>,
    val layoutChanged: Boolean = false,
) {
    val hasChanges: Boolean get() = !diff.isEmpty || layoutChanged
}

data class FingerprintPlan(
    val result: Map<String, String>,
    val added: Int,
    val updated: Int,
    val removed: Int,
    val removedKeys: Set<String>,
    val upserts: Map<String, String>,
) {
    val isEmpty: Boolean get() = added == 0 && updated == 0 && removed == 0
}

data class RestorePlan(
    val mode: RestoreMode,
    val hosts: HostPlan?,
    val networks: NetworkPlan?,
    val fingerprints: FingerprintPlan?,
    val settings: Boolean,
    /** 恢复后引用的网络在本机不存在的主机数（用户取消了自动勾选的「网络」时会出现）。 */
    val danglingNetworkRefs: Int,
    val keys: KeyPlan? = null,
    /** 恢复后引用的密钥在本机不存在的主机数（用户取消了自动勾选的「密钥」时会出现）。 */
    val danglingKeyRefs: Int = 0,
    val baseline: RestoreBaseline? = null,
) {
    val categories: Set<RestoreCategory> get() = buildSet {
        if (hosts != null) add(RestoreCategory.HOSTS)
        if (keys != null) add(RestoreCategory.KEYS)
        if (networks != null) add(RestoreCategory.NETWORKS)
        if (fingerprints != null) add(RestoreCategory.FINGERPRINTS)
        if (settings) add(RestoreCategory.SETTINGS)
    }

    val hasRemovals: Boolean get() =
        hosts?.diff?.removed.orEmpty().isNotEmpty() ||
            keys?.diff?.removed.orEmpty().isNotEmpty() ||
            networks?.diff?.removed.orEmpty().isNotEmpty() ||
            (fingerprints?.removed ?: 0) > 0
    val hasChanges: Boolean get() =
        settings || hosts?.hasChanges == true ||
            keys?.diff?.isEmpty == false ||
            networks?.diff?.isEmpty == false ||
            fingerprints?.isEmpty == false
}

/**
 * 计算一次恢复会做什么。纯函数：不读存储、不碰运行时，便于单测守住「不丢数据、不复活、不串号」。
 */
object RestorePlanner {
    private fun SyncBundle.snapshot() = RestoreSnapshot(
        hosts.map(Host::toCore), networks.map(NetworkEntry::toCore), keys.map(KeyEntry::toCore),
        knownHosts.map { (key, value) -> RestoreFingerprint(key, value) }, hostGroupOrder, hostCollapsedGroups,
    )

    internal fun LocalState.snapshot() = RestoreSnapshot(
        hosts.map(Host::toCore), networks.map(NetworkEntry::toCore), keys.map(KeyEntry::toCore),
        knownHosts.map { (key, value) -> RestoreFingerprint(key, value) }, hostGroupOrder, hostCollapsedGroups,
    )

    fun keyMapping(file: List<KeyEntry>, local: List<KeyEntry>): Map<String, String> =
        restoreKeyMapping(file.map(KeyEntry::toCore), local.map(KeyEntry::toCore))

    fun networkMapping(file: List<NetworkEntry>, local: List<NetworkEntry>): Map<String, String> =
        restoreNetworkMapping(file.map(NetworkEntry::toCore), local.map(NetworkEntry::toCore))

    fun keysRequiredByHosts(bundle: SyncBundle, local: LocalState): Boolean =
        restoreKeysRequired(bundle.snapshot(), local.snapshot())

    fun networksRequiredByHosts(bundle: SyncBundle, local: LocalState): Boolean =
        restoreNetworksRequired(bundle.snapshot(), local.snapshot())

    fun plan(
        bundle: SyncBundle,
        local: LocalState,
        categories: Set<RestoreCategory>,
        mode: RestoreMode,
        defaultDeviceName: String,
    ): RestorePlan {
        val options = RestoreOptions(
            replace = mode == RestoreMode.REPLACE,
            hosts = RestoreCategory.HOSTS in categories,
            keys = RestoreCategory.KEYS in categories,
            networks = RestoreCategory.NETWORKS in categories,
            fingerprints = RestoreCategory.FINGERPRINTS in categories,
            defaultDeviceName = defaultDeviceName,
        )
        val changes = restorePlan(bundle.snapshot(), local.snapshot(), options)
        return RestorePlan(
            mode = mode,
            hosts = changes.hosts?.let {
                HostPlan(it.result.map(RestoreHost::toApp),
                    Diff(it.added.map(RestoreHost::toApp), it.updated.map(RestoreHost::toApp), it.removed.map(RestoreHost::toApp)),
                    it.groupOrder, it.collapsedGroups, it.layoutChanged)
            },
            keys = changes.keys?.let {
                KeyPlan(it.result.map(RestoreKey::toApp),
                    Diff(it.added.map(RestoreKey::toApp), it.updated.map(RestoreKey::toApp), it.removed.map(RestoreKey::toApp)))
            },
            networks = changes.networks?.let {
                NetworkPlan(it.result.map(RestoreNetwork::toApp),
                    Diff(it.added.map(RestoreNetwork::toApp), it.updated.map(RestoreNetwork::toApp), it.removed.map(RestoreNetwork::toApp)),
                    it.identityReset.map(RestoreNetwork::toApp), it.skipped.map(RestoreNetwork::toApp))
            },
            fingerprints = changes.fingerprints?.let {
                FingerprintPlan(it.result, it.added, it.updated, it.removedKeys.size, it.removedKeys.toSet(), it.upserts)
            },
            danglingKeyRefs = changes.danglingKeys,
            danglingNetworkRefs = changes.danglingNetworks,
            settings = RestoreCategory.SETTINGS in categories,
            baseline = RestoreBaseline(local, options, changes, bundle.snapshot()),
        )
    }

    internal fun remapKey(key: String, mapping: Map<String, String>): String = restoreRemapKey(key, mapping)
}
