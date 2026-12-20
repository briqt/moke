package com.briqt.moke.sync

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.briqt.moke.LocaleManager
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.RestoreFingerprintApply
import com.briqt.moke.core.uniffi.RestoreHost
import com.briqt.moke.core.uniffi.RestoreKey
import com.briqt.moke.core.uniffi.RestoreNetwork
import com.briqt.moke.core.uniffi.RestoreOverall
import com.briqt.moke.core.uniffi.RestoreSnapshot
import com.briqt.moke.core.uniffi.RestoreStaleness
import com.briqt.moke.core.uniffi.RestoreStep
import com.briqt.moke.core.uniffi.applyFingerprintPlan
import com.briqt.moke.core.uniffi.restoreBlocked
import com.briqt.moke.core.uniffi.restoreStale
import com.briqt.moke.core.uniffi.summarizeRestore
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.kernel.RecordUpdates
import com.briqt.moke.terminal.KnownHosts
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** 一个远端备份：文件信息 + 从文件名解析出的元数据。 */
data class RemoteBackup(val file: RemoteFile, val parsed: BackupName.Parsed?) {
    val name: String get() = file.name

    /** 列表排序：文件名里的时间优先，解析不了的用服务器修改时间。 */
    val sortKey: Long get() = parsed?.time?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli() ?: file.modifiedMillis ?: 0L
}

sealed interface SyncError {
    data class WebDav(val failure: WebDavFailure, val status: Int = 0) : SyncError
    /** 本机主机、密钥或网络库解不开 / 还没读到。 */
    data object LocalUnreadable : SyncError
    data object NotConfigured : SyncError
    data object Storage : SyncError
}

sealed interface SyncOutcome<out T> {
    data class Ok<T>(val value: T) : SyncOutcome<T>
    data class Failed(val error: SyncError) : SyncOutcome<Nothing>
}

sealed interface DecryptOutcome {
    data class Ok(val bundle: SyncBundle) : DecryptOutcome
    data object WrongPassword : DecryptOutcome
    data object NewerFormat : DecryptOutcome
    data object Corrupt : DecryptOutcome
}

/** Why a restore step did not complete. */
enum class StepReason {
    /** The local data changed after the preview. */
    STALE,
    /** A network or key the step relies on is not what the plan assumed. */
    DEPENDENCY,
    /** The tailnet limit was reached. */
    CAPACITY,
    /** Signing out or removing a network failed; that network was kept. */
    CLEANUP,
    /** Host records were written but the group layout was not. */
    LAYOUT,
}

/** What one restore category actually did. */
sealed interface StepOutcome {
    data object Committed : StepOutcome
    data object Unchanged : StepOutcome
    data class Partial(val reason: StepReason) : StepOutcome
    data class Skipped(val reason: StepReason) : StepOutcome
    data object Failed : StepOutcome
}

data class ApplyResult(
    val outcomes: Map<RestoreCategory, StepOutcome>,
    /** 恢复后需要在本机登录的 tailnet。 */
    val needsLogin: List<NetworkEntry>,
    val languageChanged: Boolean,
) {
    /** Categories that did not fully complete. */
    val failed: Set<RestoreCategory> get() =
        outcomes.filterValues { it != StepOutcome.Committed && it != StepOutcome.Unchanged }.keys

    val overall: RestoreOverall get() = summarizeRestore(outcomes.values.map {
        when (it) {
            StepOutcome.Committed -> RestoreStep.COMMITTED
            StepOutcome.Unchanged -> RestoreStep.UNCHANGED
            is StepOutcome.Partial -> RestoreStep.PARTIAL
            is StepOutcome.Skipped -> RestoreStep.SKIPPED
            StepOutcome.Failed -> RestoreStep.FAILED
        }
    })

    val stale: Boolean get() = outcomes.values.any { (it as? StepOutcome.Skipped)?.reason == StepReason.STALE ||
        (it as? StepOutcome.Partial)?.reason == StepReason.STALE }
}

/**
 * 「配置网盘」的编排：上传本机配置为加密快照、列出/下载/删除远端文件、按 [RestorePlan] 写回本机。
 *
 * 网络的删除与身份重置走 [Ops]（即 ViewModel 现有的删除网络 / 退出登录流程：取消登录、关闭会话、
 * 清 tmux 记忆、忘记节点状态），不在这里另写一套。
 */
class SyncController internal constructor(
    private val context: Context,
    private val configStore: SyncConfigStore,
    private val hostStore: HostStore,
    private val keyStore: KeyStore,
    private val networkStore: NetworkStore,
    private val settingsStore: SettingsStore,
    private val knownHosts: KnownHosts,
    private val updates: RecordUpdates,
    private val ops: Ops,
) {
    interface Ops {
        suspend fun <T> withStoreLock(block: suspend () -> T): T
        suspend fun deleteNetwork(entry: NetworkEntry): StoreResult<Unit>
        suspend fun resetTailnetIdentity(entry: NetworkEntry): StoreResult<Unit>
        suspend fun hasLoggedIn(entry: NetworkEntry): Boolean
        fun refreshNetworks()
        fun defaultDeviceName(): String
    }

    private val writes get() = (context.applicationContext as MokeApplication).kernelStores
    val settings: Flow<SyncSettings?> = configStore.settings

    fun deviceName(): String =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty()

    private val appVersion: String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "0"

    /** 先连上、建好目录，成功后才保存；[syncPassword] 为 null 表示沿用已保存的同步密码。 */
    suspend fun testAndSave(webDav: WebDavConfig, syncPassword: String?): SyncOutcome<Unit> = guard {
        val password = syncPassword ?: configStore.settings.first()?.syncPassword ?: return@guard SyncOutcome.Failed(SyncError.NotConfigured)
        WebDavClient(webDav).ensureDirectory()
        if (writes.saveSync(SyncSettings(webDav, password))) SyncOutcome.Ok(Unit) else SyncOutcome.Failed(SyncError.Storage)
    }

    suspend fun clearSettings() = writes.clearSync()

    suspend fun list(): SyncOutcome<List<RemoteBackup>> = withClient { client ->
        SyncOutcome.Ok(client.list().map { f -> RemoteBackup(f, BackupName.parse(f.name)) }.sortedWith(compareByDescending<RemoteBackup> { it.sortKey }.thenByDescending { it.name }))
    }

    /** One settings snapshot serves both encryption and the upload, so a concurrent edit cannot mix them. */
    suspend fun upload(): SyncOutcome<String> = guard {
        val cfg = configStore.settings.first() ?: return@guard SyncOutcome.Failed(SyncError.NotConfigured)
        val client = WebDavClient(cfg.webDav)
        val bundle = buildBundle() ?: return@guard SyncOutcome.Failed(SyncError.LocalUnreadable)
        val blob = withContext(Dispatchers.Default) { SyncCrypto.encrypt(bundle.encode(), cfg.syncPassword) }
        // Never upload a backup this app would refuse to download.
        if (blob.size > WebDavClient.MAX_FILE_BYTES) return@guard SyncOutcome.Failed(SyncError.WebDav(WebDavFailure.TOO_LARGE))
        val now = LocalDateTime.now()
        for (suffix in 1..9) {
            val name = BackupName.build(now, deviceName(), appVersion, suffix = suffix)
            if (client.create(name, blob)) {
                try {
                    writes.recordBackup(cfg.webDav, System.currentTimeMillis())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A local history write failure cannot undo a successful upload.
                }
                return@guard SyncOutcome.Ok(name)
            }
        }
        SyncOutcome.Failed(SyncError.WebDav(WebDavFailure.PROTOCOL, 412))
    }

    suspend fun download(name: String): SyncOutcome<ByteArray> = withClient { client -> SyncOutcome.Ok(client.download(name)) }

    suspend fun delete(name: String): SyncOutcome<Unit> = withClient { client -> client.delete(name); SyncOutcome.Ok(Unit) }

    /** [password] 为 null 时用已保存的同步密码。 */
    suspend fun decrypt(blob: ByteArray, password: String?): DecryptOutcome = withContext(Dispatchers.Default) {
        val pass = password ?: configStore.settings.first()?.syncPassword.orEmpty()
        try {
            DecryptOutcome.Ok(SyncBundle.decode(SyncCrypto.decrypt(blob, pass)))
        } catch (e: SyncCrypto.CryptoException) {
            when (e.failure) {
                SyncCrypto.Failure.WRONG_PASSWORD -> DecryptOutcome.WrongPassword
                SyncCrypto.Failure.NEWER_FORMAT -> DecryptOutcome.NewerFormat
                SyncCrypto.Failure.NOT_BACKUP, SyncCrypto.Failure.CORRUPT -> DecryptOutcome.Corrupt
            }
        } catch (_: SyncBundle.NewerFormatException) {
            DecryptOutcome.NewerFormat
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            DecryptOutcome.Corrupt
        }
    }

    /** 恢复前的本机快照；主机、密钥或网络库解不开时为 null（此时不能安全写入）。 */
    suspend fun localState(): LocalState? {
        val hosts = hostStore.state.first() as? ListState.Ready ?: return null
        val keys = keyStore.state.first() as? ListState.Ready ?: return null
        val networks = networkStore.state.first() as? ListState.Ready ?: return null
        return LocalState(
            hosts = hosts.items,
            networks = networks.items,
            knownHosts = knownHosts.all(),
            hostGroupOrder = settingsStore.hostGroupOrder.first(),
            hostCollapsedGroups = settingsStore.hostCollapsedGroups.first().toList(),
            keys = keys.items,
            settings = settingsStore.exportSyncable(),
            language = LocaleManager.currentTag(context),
        )
    }

    fun plan(bundle: SyncBundle, local: LocalState, categories: Set<RestoreCategory>, mode: RestoreMode): RestorePlan =
        RestorePlanner.plan(bundle, local, categories, mode, ops.defaultDeviceName())

    private fun StoreResult<Unit>.cleanupFailed(): Boolean = this is StoreResult.Failed && reason != StoreFailure.MISSING

    private fun snapshot(
        hosts: List<Host> = emptyList(),
        networks: List<NetworkEntry> = emptyList(),
        keys: List<KeyEntry> = emptyList(),
        groupOrder: List<String> = emptyList(),
        collapsed: List<String> = emptyList(),
    ) = RestoreSnapshot(hosts.map(Host::toCore), networks.map(NetworkEntry::toCore), keys.map(KeyEntry::toCore),
        emptyList(), groupOrder, collapsed)

    private fun RestoreStaleness.any() = hosts || layout || keys || networks

    /**
     * 按计划写回。顺序：网络（先做身份重置与删除）→ 密钥 → 主机 → 指纹 → 偏好。
     *
     * 写入前先在存储锁内拿当前值与预览基线比较，本机在预览之后改过就整份拒绝（重新预览），不做任何清理。
     * 每一步在自己的锁内再核对一次本类别，并按存储里的实际网络与密钥复核依赖：被阻断的主机和指纹不写，
     * 无关项照常写入。指纹逐键比较，只改仍是预览值的记录。结果按实际变化汇总。
     */
    suspend fun apply(plan: RestorePlan, bundle: SyncBundle): ApplyResult {
        val base = plan.baseline
        val previewStale = base == null || ops.withStoreLock {
            val now = localState() ?: return@withStoreLock true
            with(RestorePlanner) { restoreStale(base.local.snapshot(), now.snapshot(), base.options) }.any() ||
                (plan.settings && (now.settings != base.local.settings || now.language != base.local.language))
        }
        if (base == null || previewStale) {
            return ApplyResult(plan.categories.associateWith { StepOutcome.Skipped(StepReason.STALE) }, emptyList(), false)
        }
        val outcomes = linkedMapOf<RestoreCategory, StepOutcome>()
        plan.networks?.let { np -> outcomes[RestoreCategory.NETWORKS] = applyNetworks(np, base) }
        plan.keys?.let { kp -> outcomes[RestoreCategory.KEYS] = applyKeys(kp, base) }
        plan.hosts?.let { hp -> outcomes[RestoreCategory.HOSTS] = applyHosts(hp, plan.mode, bundle, base) }
        plan.fingerprints?.let { fp -> outcomes[RestoreCategory.FINGERPRINTS] = applyFingerprints(fp, base) }
        var languageChanged = false
        if (plan.settings) {
            outcomes[RestoreCategory.SETTINGS] = try {
                if (settingsStore.exportSyncable() != base.local.settings || LocaleManager.currentTag(context) != base.local.language) {
                    StepOutcome.Skipped(StepReason.STALE)
                } else {
                    val before = base.local.settings
                    settingsStore.importSyncable(bundle.settings)
                    val lang = bundle.language
                    if (lang != null && lang in setOf(LocaleManager.SYSTEM, LocaleManager.ZH, LocaleManager.EN) && lang != LocaleManager.currentTag(context)) {
                        LocaleManager.setTag(context, lang)
                        languageChanged = true
                    }
                    if (languageChanged || settingsStore.exportSyncable() != before) StepOutcome.Committed else StepOutcome.Unchanged
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                StepOutcome.Failed
            }
        }
        ops.refreshNetworks()
        val tailnets = (networkStore.state.first() as? ListState.Ready)?.items.orEmpty().filter { it.kind == NetworkKind.TAILSCALE }
        val needsLogin = tailnets.filter { e -> runCatching { !ops.hasLoggedIn(e) }.getOrDefault(true) }
        return ApplyResult(outcomes, needsLogin, languageChanged)
    }

    private suspend fun applyNetworks(np: NetworkPlan, base: RestoreBaseline): StepOutcome {
        val failedResetIds = np.identityReset.filter { ops.resetTailnetIdentity(it).cleanupFailed() }.map { it.id }.toSet()
        val failedRemoveIds = np.diff.removed.filter { ops.deleteNetwork(it).cleanupFailed() }.map { it.id }.toSet()
        // Cleanup moved these records on purpose; every other network must still be the previewed one.
        val touched = np.identityReset.mapTo(HashSet()) { it.id } + np.diff.removed.map { it.id }
        val removedIds = np.diff.removed.mapTo(HashSet()) { it.id }
        var stale = false
        var skipped = false
        var changed = touched.size > failedResetIds.size + failedRemoveIds.size
        val written = ops.withStoreLock {
            updates.updateNetworks { current ->
                // Others must be untouched; a record being reset or removed may only have moved its revision,
                // and a reset one must still exist, so an edit or deletion during cleanup is never overwritten.
                fun NetworkEntry.content() = copy(revision = 0)
                val previewById = base.local.networks.associateBy { it.id }
                val currentById = current.associateBy { it.id }
                val touchedMoved = touched.any { id ->
                    val now = currentById[id]
                    val was = previewById[id]
                    when {
                        now == null -> id !in removedIds
                        was == null -> true
                        else -> now.content() != was.content()
                    }
                }
                if (touchedMoved || current.filter { it.id !in touched } != base.local.networks.filter { it.id !in touched }) {
                    stale = true
                    return@updateNetworks null
                }
                val next = reconcileNetworks(current, np.result, removedIds, failedResetIds, failedRemoveIds)
                val kept = next.mapTo(HashSet()) { it.id }
                skipped = np.skipped.isNotEmpty() || np.result.any { it.id !in kept }
                if (next != current) changed = true
                next
            }
        }
        val reason = when {
            failedResetIds.isNotEmpty() || failedRemoveIds.isNotEmpty() -> StepReason.CLEANUP
            skipped -> StepReason.CAPACITY
            else -> null
        }
        return when {
            stale -> if (changed) StepOutcome.Partial(StepReason.STALE) else StepOutcome.Skipped(StepReason.STALE)
            !written -> StepOutcome.Failed
            reason != null -> if (changed) StepOutcome.Partial(reason) else StepOutcome.Skipped(reason)
            changed -> StepOutcome.Committed
            else -> StepOutcome.Unchanged
        }
    }

    private suspend fun applyKeys(kp: KeyPlan, base: RestoreBaseline): StepOutcome {
        val removedIds = kp.diff.removed.mapTo(HashSet()) { it.id }
        var stale = false
        var changed = false
        val written = ops.withStoreLock {
            updates.updateKeys { current ->
                if (restoreStale(snapshot(keys = base.local.keys), snapshot(keys = current), base.options).keys) {
                    stale = true
                    return@updateKeys null
                }
                reconcileKeys(current, kp.result, removedIds).takeIf { it != current }?.also { changed = true }
            }
        }
        return when {
            stale -> StepOutcome.Skipped(StepReason.STALE)
            !written -> StepOutcome.Failed
            changed -> StepOutcome.Committed
            else -> StepOutcome.Unchanged
        }
    }

    private suspend fun applyHosts(hp: HostPlan, mode: RestoreMode, bundle: SyncBundle, base: RestoreBaseline): StepOutcome {
        val removedIds = hp.diff.removed.mapTo(HashSet()) { it.id }
        var stale = false
        var changed = false
        var blocked = emptySet<String>()
        val written = ops.withStoreLock {
            val order = settingsStore.hostGroupOrder.first()
            val collapsed = settingsStore.hostCollapsedGroups.first().toList()
            val networks = (networkStore.state.first() as? ListState.Ready)?.items
            val keys = (keyStore.state.first() as? ListState.Ready)?.items
            if (networks == null || keys == null) return@withStoreLock false
            updates.updateHosts { current ->
                val preview = snapshot(hosts = base.local.hosts, groupOrder = base.local.hostGroupOrder, collapsed = base.local.hostCollapsedGroups)
                val now = snapshot(hosts = current, groupOrder = order, collapsed = collapsed)
                if (restoreStale(preview, now, base.options).any()) {
                    stale = true
                    return@updateHosts null
                }
                blocked = restoreBlocked(base.changes, base.file, with(RestorePlanner) { base.local.snapshot() },
                    snapshot(hosts = current, networks = networks, keys = keys)).hostIds.toSet()
                val byId = current.associateBy { it.id }
                val planned = hp.result.mapNotNull { h -> if (h.id in blocked) byId[h.id] else h }
                // A host held back keeps its current version, which may still use a jump the plan meant to remove.
                val stillJumpedTo = planned.filter { it.id in blocked }.mapTo(HashSet()) { it.jumpHostId }
                reconcileHosts(current, planned, removedIds - stillJumpedTo).takeIf { it != current }?.also { changed = true }
            }
        }
        if (stale) return StepOutcome.Skipped(StepReason.STALE)
        if (!written) return StepOutcome.Failed
        suspend fun layout() = settingsStore.hostGroupOrder.first() to settingsStore.hostCollapsedGroups.first()
        val layoutBefore = layout()
        val layoutWritten = try {
            when (mode) {
                RestoreMode.MERGE -> settingsStore.mergeHostGroupOrder(bundle.hostGroupOrder)
                RestoreMode.REPLACE -> {
                    settingsStore.setHostGroupOrder(hp.groupOrder)
                    settingsStore.setHostCollapsedGroups(hp.collapsedGroups.toSet())
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        val layoutMoved = layout() != layoutBefore
        val any = changed || layoutMoved
        return when {
            !layoutWritten -> if (any) StepOutcome.Partial(StepReason.LAYOUT) else StepOutcome.Failed
            blocked.isNotEmpty() -> if (any) StepOutcome.Partial(StepReason.DEPENDENCY) else StepOutcome.Skipped(StepReason.DEPENDENCY)
            any -> StepOutcome.Committed
            else -> StepOutcome.Unchanged
        }
    }

    private suspend fun applyFingerprints(fp: FingerprintPlan, base: RestoreBaseline): StepOutcome {
        val blockedKeys = ops.withStoreLock {
            val networks = (networkStore.state.first() as? ListState.Ready)?.items ?: return@withStoreLock null
            restoreBlocked(base.changes, base.file, with(RestorePlanner) { base.local.snapshot() }, snapshot(networks = networks)).fingerprintKeys
        } ?: return StepOutcome.Failed
        var applied: RestoreFingerprintApply? = null
        val written = knownHosts.restore { current ->
            applyFingerprintPlan(current, base.local.knownHosts, fp.upserts, fp.removedKeys.toList(), blockedKeys)
                .also { applied = it }.result
        }
        val result = applied ?: return StepOutcome.Failed
        val held = when {
            result.conflicts.isNotEmpty() -> StepReason.STALE
            result.blocked.isNotEmpty() -> StepReason.DEPENDENCY
            else -> null
        }
        return when {
            !written -> StepOutcome.Failed
            held != null -> if (result.written.isNotEmpty()) StepOutcome.Partial(held) else StepOutcome.Skipped(held)
            result.written.isNotEmpty() -> StepOutcome.Committed
            else -> StepOutcome.Unchanged
        }
    }

    private suspend fun buildBundle(): SyncBundle? {
        val local = localState() ?: return null
        return SyncBundle(
            meta = BundleMeta(appVersion, BackupName.PLATFORM_ANDROID, deviceName(), OffsetDateTime.now().toString()),
            hosts = local.hosts,
            hostGroupOrder = local.hostGroupOrder,
            hostCollapsedGroups = local.hostCollapsedGroups,
            networks = local.networks,
            knownHosts = local.knownHosts,
            settings = settingsStore.exportSyncable(),
            language = LocaleManager.currentTag(context),
            keys = local.keys,
        )
    }

    private suspend fun <T> withClient(block: suspend (WebDavClient) -> SyncOutcome<T>): SyncOutcome<T> = guard {
        val cfg = configStore.settings.first() ?: return@guard SyncOutcome.Failed(SyncError.NotConfigured)
        block(WebDavClient(cfg.webDav))
    }

    private suspend fun <T> guard(block: suspend () -> SyncOutcome<T>): SyncOutcome<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: WebDavException) {
        SyncOutcome.Failed(SyncError.WebDav(e.failure, e.status))
    } catch (_: Exception) {
        SyncOutcome.Failed(SyncError.WebDav(WebDavFailure.PROTOCOL))
    }

    companion object {
        internal fun reconcileKeys(current: List<KeyEntry>, planned: List<KeyEntry>, removedIds: Set<String>): List<KeyEntry> =
            com.briqt.moke.core.uniffi.reconcileKeys(current.map(KeyEntry::toCore), planned.map(KeyEntry::toCore), removedIds.toList())
                .map(RestoreKey::toApp)

        internal fun reconcileNetworks(
            current: List<NetworkEntry>, planned: List<NetworkEntry>, removedIds: Set<String>,
            failedResetIds: Set<String> = emptySet(), failedRemoveIds: Set<String> = emptySet(),
        ): List<NetworkEntry> = com.briqt.moke.core.uniffi.reconcileNetworks(
            current.map(NetworkEntry::toCore), planned.map(NetworkEntry::toCore),
            removedIds.toList(), failedResetIds.toList(), failedRemoveIds.toList(),
        ).map(RestoreNetwork::toApp)

        internal fun reconcileHosts(current: List<Host>, planned: List<Host>, removedIds: Set<String>): List<Host> =
            com.briqt.moke.core.uniffi.reconcileHosts(current.map(Host::toCore), planned.map(Host::toCore), removedIds.toList())
                .map(RestoreHost::toApp)
    }
}
