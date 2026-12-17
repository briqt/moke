package com.briqt.moke.ui

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.terminal.sftp.EnqueueResult
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.KeySummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.summaries
import com.briqt.moke.data.summary
import com.briqt.moke.data.readyItems
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.HostKeyChangePrompt
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.MokeTransferService
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxLaunchPolicy
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.terminal.TmuxSessionRef
import com.briqt.moke.terminal.selectionFor
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.SortBy
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.ThemeMode
import com.briqt.moke.data.UserFont
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.hostsUsingKey
import com.briqt.moke.data.hostsUsingNetwork
import com.briqt.moke.data.migrateInlineKeysIfNeeded
import com.briqt.moke.data.migrateInlineKeysLocked
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.NetworkManager
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.recovery
import com.briqt.moke.net.describe
import com.briqt.moke.net.refusalText
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.FontInstallState
import com.briqt.moke.terminal.FontRepository
import com.briqt.moke.terminal.FontSpec
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.diag.CrashReport
import com.briqt.moke.diag.CrashStorage
import com.briqt.moke.diag.CrashUploader
import com.briqt.moke.diag.ExitInfoCollector
import com.briqt.moke.update.UpdateChecker
import com.briqt.moke.update.UpdateInfo
import com.briqt.moke.update.UpdateStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class MokeViewModel(app: Application) : AndroidViewModel(app) {

    private val application = app as MokeApplication
    private val storeMutex = application.storeMutex
    private val store = application.hostStore
    private val settings = application.settingsStore
    private val networkStore = application.networkStore
    private val keyStore = application.keyStore
    private val syncConfigStore = application.syncConfigStore
    private val knownHosts = application.knownHosts
    val sessions = application.sessions
    val transfers = application.transfers
    val fonts = FontRepository(app)

    /** 本机版本号（versionName）：必须在所有依赖它的 StateFlow（如 [updateInfo]）之前完成初始化。 */
    private val appVersion: String =
        runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0" }.getOrDefault("0")

    private val crashStorage = CrashStorage(File(app.filesDir, CrashStorage.DIR_NAME))
    private val crashStorageMutex = Mutex()
    private val _crashReports = MutableStateFlow<List<CrashReport>>(emptyList())
    val crashReports: StateFlow<List<CrashReport>> = _crashReports.asStateFlow()
    private val _pendingExitPrompt = MutableStateFlow<CrashReport?>(null)
    val pendingExitPrompt: StateFlow<CrashReport?> = _pendingExitPrompt.asStateFlow()

    fun refreshCrashReports() = launchStartupTask {
        _crashReports.value = crashStorageMutex.withLock { crashStorage.list() }
    }

    fun dismissExitPrompt() {
        val current = _pendingExitPrompt.value ?: return
        _pendingExitPrompt.value = null
        launchStartupTask {
            val updated = crashStorageMutex.withLock {
                crashStorage.markPrompted(current.reportId)
                crashStorage.list()
            }
            _crashReports.value = updated
        }
    }

    suspend fun uploadCrashReport(reportId: String): CrashUploader.UploadResult = withContext(Dispatchers.IO) {
        val report = crashStorageMutex.withLock { crashStorage.get(reportId) }
            ?: return@withContext CrashUploader.UploadResult.NetworkError("Report missing")
        val result = CrashUploader.upload(report)
        if (result is CrashUploader.UploadResult.Success) {
            val updated = crashStorageMutex.withLock {
                crashStorage.markUploaded(reportId, result.eventId)
                crashStorage.list()
            }
            _crashReports.value = updated
        }
        result
    }

    fun clearCrashReports() = launchStartupTask {
        crashStorageMutex.withLock { crashStorage.clearAll() }
        _pendingExitPrompt.value = null
        _crashReports.value = emptyList()
    }

    private fun collectExitDiagnostics() = launchStartupTask {
        val (newlyHarvested, all) = crashStorageMutex.withLock {
            val harvested = ExitInfoCollector.collect(getApplication())
            harvested to crashStorage.list()
        }
        _crashReports.value = all
        val survivingIds = all.mapTo(hashSetOf()) { it.reportId }
        val promptTarget = newlyHarvested.firstOrNull { !it.prompted && it.reportId in survivingIds }
            ?: all.firstOrNull { !it.prompted && (it.kind == com.briqt.moke.diag.CrashKind.NATIVE_CRASH || it.kind == com.briqt.moke.diag.CrashKind.ANR) }
        if (promptTarget != null) {
            _pendingExitPrompt.value = promptTarget
        }
    }

    /** 取本地化字符串（随**应用内**语言，而非系统语言——ViewModel 手里只有 Application context）。 */
    private fun str(id: Int, vararg args: Any): String = getApplication<Application>().localized(id, *args)

    /**
     * 待处理的"回到会话"请求（点后台保活通知时由 MainActivity 发出）。存成状态而不是一次性事件：
     * 冷启动时请求先于界面组合到达，事件会丢；界面处理完调 [consumeOpenSessions] 清掉，避免重建时重跳。
     */
    private val _openSessionsRequest = MutableStateFlow<OpenSessionsRequest?>(null)
    val openSessionsRequest: StateFlow<OpenSessionsRequest?> = _openSessionsRequest.asStateFlow()
    fun requestOpenSessions(sessionId: String? = null) { _openSessionsRequest.value = OpenSessionsRequest(sessionId) }

    internal val pendingAttachmentPick = MutableStateFlow<AttachmentPick?>(null)

    /** Files shared from another app, waiting for the user to pick the session they go to. */
    private val _shareUpload = MutableStateFlow<ShareUpload?>(null)
    internal val shareUpload = _shareUpload.asStateFlow()
    fun requestShareUpload(uris: List<android.net.Uri>) { _shareUpload.value = ShareUpload(uris.toList()) }
    internal fun consumeShareUpload(request: ShareUpload): Boolean = _shareUpload.compareAndSet(request, null)
    fun consumeOpenSessions() { _openSessionsRequest.value = null }

    /** [sessionId] 非空 = 指明要回到哪个会话（终端提醒）；为空 = 按会话数决定落点（保活通知）。 */
    data class OpenSessionsRequest(val sessionId: String?)

    /** 主机 / 网络列表的三态（加载中、解不开、已读到）。 */
    val hostsState: StateFlow<ListState<HostSummary>> = store.summaries
        .stateIn(viewModelScope, SharingStarted.Eagerly, ListState.Loading)
    val hosts: StateFlow<List<HostSummary>> = hostsState
        .map { (it as? ListState.Ready)?.items.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val networksState: StateFlow<ListState<NetworkSummary>> = networkStore.summaries
        .stateIn(viewModelScope, SharingStarted.Eagerly, ListState.Loading)
    val keysState: StateFlow<ListState<KeySummary>> = keyStore.summaries
        .stateIn(viewModelScope, SharingStarted.Eagerly, ListState.Loading)
    val keys: StateFlow<List<KeySummary>> = keysState
        .map { (it as? ListState.Ready)?.items.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * 存量凭据解不开（Keystore 密钥失效，典型是整机备份恢复到新机）。
     * 连接页据此说清原因——否则用户只看到一个空列表，会以为数据自己没了。
     */
    val credentialsUnreadable: StateFlow<Boolean> = hostsState.map { it is ListState.Unreadable }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 用户选的配色：关闭联动时即最终生效者；开启联动后是「深色模式用」那一套。 */
    val colorSchemeId: StateFlow<String> = settings.colorSchemeId
        .stateIn(viewModelScope, SharingStarted.Eagerly, TerminalThemes.DEFAULT_ID)

    /** 「浅色模式用」配色（仅联动开启时参与）。 */
    val lightColorSchemeId: StateFlow<String> = settings.lightColorSchemeId
        .stateIn(viewModelScope, SharingStarted.Eagerly, TerminalThemes.DEFAULT_LIGHT_ID)

    /** 配色是否随应用明暗联动。 */
    val schemeFollowsTheme: StateFlow<Boolean> = settings.schemeFollowsTheme
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /**
     * 应用当前是否深色。由 UI 层（已把「跟随系统/浅色/深色」解析成布尔）回灌——
     * `isSystemInDarkTheme()` 只能在 Compose 里读，故不在 VM 内自行判断。
     */
    private val _appIsDark = MutableStateFlow(true)
    fun setAppIsDark(dark: Boolean) { _appIsDark.value = dark }

    /**
     * 最终生效的配色 id：联动开启且当前浅色 → 用浅色那套，否则用主选择。
     * **全局终端调色板只在这里注入**（含启动首值），避免两处各写一遍打架。
     */
    val effectiveSchemeId: StateFlow<String> =
        combine(settings.colorSchemeId, settings.lightColorSchemeId, settings.schemeFollowsTheme, _appIsDark) { dark, light, follows, isDark ->
            if (follows && !isDark) light else dark
        }
            .onEach { id -> TerminalThemes.byId(id).applyToTerminal() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, TerminalThemes.DEFAULT_ID)

    val primaryFontId: StateFlow<String> = settings.primaryFontId
        .stateIn(viewModelScope, SharingStarted.Eagerly, FontCatalog.DEFAULT_ID)

    val fallbackFontId: StateFlow<String> = settings.fallbackFontId
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_FALLBACK_FONT_ID)

    val fontSizeSp: StateFlow<Float> = settings.fontSizeSp
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_FONT_SIZE_SP)

    val cursorStyle: StateFlow<Int> = settings.cursorStyle
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val cursorBlink: StateFlow<Boolean> = settings.cursorBlink
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val extraKeysVisible: StateFlow<Boolean> = settings.extraKeysVisible
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val extraKeysLayout: StateFlow<String> = settings.extraKeysLayout
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** 应用明暗主题 / 动态取色 / 键盘模式 / 关闭会话二次确认。 */
    val themeMode: StateFlow<ThemeMode> = settings.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.SYSTEM)
    val dynamicColor: StateFlow<Boolean> = settings.dynamicColor
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val keyboardMode: StateFlow<KeyboardMode> = settings.keyboardMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, KeyboardMode.SECURE)
    val tmuxScrollSetup: StateFlow<Boolean> = settings.tmuxScrollSetup
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val confirmCloseSession: StateFlow<Boolean> = settings.confirmCloseSession
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val keepScreenOn: StateFlow<Boolean> = settings.keepScreenOn
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val backgroundWakeLock: StateFlow<Boolean> = settings.backgroundWakeLock
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_BACKGROUND_WAKE_LOCK)

    /**
     * 首连是否自动信任主机密钥（默认关=先问一次）。
     *
     * 值的镜像（[HostKeyPrompt.autoTrust]）由 `MokeApplication` 在进程作用域维护：校验发生在
     * 连接线程上、必须同步返回，不能在那儿读 DataStore；也不能只依赖 ViewModel 活着。
     */
    val autoTrustNewHostKey: StateFlow<Boolean> = settings.autoTrustNewHostKey
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 待确认的首连指纹（非空=显示确认弹窗）。 */
    val hostKeyRequest: StateFlow<HostKeyPrompt.Request?> = HostKeyPrompt.pending

    fun resolveHostKey(id: String, trusted: Boolean) = HostKeyPrompt.resolve(id, trusted)

    /** 主机密钥变更（非空=询问是否清除已保存的指纹）。 */
    val hostKeyChange: StateFlow<HostKeyChangePrompt.Request?> = HostKeyChangePrompt.pending

    /** Clears only the fingerprint the dialog showed; a record changed meanwhile is left alone. */
    fun clearChangedFingerprint(request: HostKeyChangePrompt.Request) = viewModelScope.launch {
        val claimed = HostKeyChangePrompt.claim(request.id) ?: return@launch
        when (val commit = withContext(Dispatchers.IO) { knownHosts.compareAndSet(claimed.target, claimed.saved, null) }) {
            KnownHosts.Commit.Written, KnownHosts.Commit.AlreadyDone -> Unit
            // Show what is stored now; if that is already the server's current key there is nothing to clear.
            is KnownHosts.Commit.Conflict -> commit.current?.takeIf { it != claimed.current }
                ?.let { HostKeyChangePrompt.offerIfIdle(claimed.target, it, claimed.current) }
            KnownHosts.Commit.NotSaved, KnownHosts.Commit.Cancelled -> _networkNotice.value = str(R.string.hostkey_clear_failed)
        }
    }

    fun dismissHostKeyChange(request: HostKeyChangePrompt.Request) = HostKeyChangePrompt.dismiss(request.id)
    /** 检查更新是否包含预发布版（关于页开关）。 */
    val includePrerelease: StateFlow<Boolean> = settings.includePrerelease
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setIncludePrerelease(enabled: Boolean) = viewModelScope.launch {
        settings.setIncludePrerelease(enabled)
        checkUpdateSilently()   // 节流已被清零，这里立刻按新口径重查一次
    }

    /**
     * 静默检查更新的结果：非空 = 远端有更新（值为 tag，如 v0.1.16），UI 据此点一个主题色小圆点。
     * 跨启动保留（存在 DataStore），所以离线打开也还看得见上次发现的新版。
     */
    val updateInfo: StateFlow<UpdateInfo?> = observeUpdateInfo(settings, viewModelScope, appVersion)

    private inline fun launchStartupTask(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
        crossinline block: suspend () -> Unit,
    ) = viewModelScope.launch(dispatcher) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            android.util.Log.w("moke", "Startup background task failed", t)
        }
    }

    /**
     * 启动时静默查一次更新：不打扰、失败静默丢弃；6 小时内不重复查（避免每次冷启都打网络）。
     * 查到的 tag 落库，UI 只以小圆点提示。
     */
    private fun checkUpdateSilently() = launchStartupTask {
        val last = settings.lastUpdateCheckAt.first()
        val now = System.currentTimeMillis()
        if (now - last < 6 * 60 * 60 * 1000L) return@launchStartupTask
        val includeRc = settings.includePrerelease.first()
        when (val r = UpdateChecker.check(appVersion, getApplication(), includeRc)) {
            is UpdateStatus.Available -> settings.recordUpdateCheck(now, r.latest, r.url)
            is UpdateStatus.UpToDate -> settings.recordUpdateCheck(now, "")
            else -> Unit   // 失败/超时：不记时间戳，下次启动再试；绝不打扰用户
        }
    }

    private fun <T> ListState<T>.forEditing(matches: (T) -> Boolean): StoreResult<T> =
        if (this !is ListState.Ready) StoreResult.Failed(StoreFailure.UNREADABLE)
        else items.firstOrNull(matches)?.let { StoreResult.Saved(it) } ?: StoreResult.Failed(StoreFailure.MISSING)

    internal suspend fun hostForEditing(id: String) = store.state.first().forEditing { it.id == id }
    internal suspend fun networkForEditing(id: String) = networkStore.state.first().forEditing { it.id == id }
    internal suspend fun keyForEditing(id: String) = keyStore.state.first().forEditing { it.id == id }

    suspend fun saveKey(entry: KeyEntry, editing: Boolean, original: KeyEntry? = null): StoreResult<KeyEntry> = storeMutex.withLock {
        keyStore.commit(entry, editing, original)
    }

    suspend fun deleteKey(entry: KeySummary): StoreResult<Unit> = storeMutex.withLock {
        keyStore.remove(entry.id)
    }

    fun hostsUsingKey(keyId: String): Int = hostsUsingKey(keyId, hostsState.value)

    // 连接页：固定按项目分组，仅持久化「分组顺序」与「已折叠分组」。
    val hostGroupOrder: StateFlow<List<String>> = settings.hostGroupOrder
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val hostCollapsedGroups: StateFlow<Set<String>> = settings.hostCollapsedGroups
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    // 会话页：分组 / 排序两个正交维度，均持久化。
    val sessionGroupBy: StateFlow<GroupBy> = settings.sessionGroupBy
        .stateIn(viewModelScope, SharingStarted.Eagerly, GroupBy.PROJECT)
    val sessionSortBy: StateFlow<SortBy> = settings.sessionSortBy
        .stateIn(viewModelScope, SharingStarted.Eagerly, SortBy.CREATED)

    // 会话分组的顺序/折叠：会话本身是内存态（重启即清空），故这两项也只放内存、不持久化。
    private val _sessionGroupOrder = MutableStateFlow<List<String>>(emptyList())
    val sessionGroupOrder: StateFlow<List<String>> = _sessionGroupOrder.asStateFlow()
    private val _sessionCollapsedGroups = MutableStateFlow<Set<String>>(emptySet())
    val sessionCollapsedGroups: StateFlow<Set<String>> = _sessionCollapsedGroups.asStateFlow()

    val lineSpacing: StateFlow<Float> = settings.lineSpacing
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_SPACING)

    val letterSpacing: StateFlow<Float> = settings.letterSpacing
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_SPACING)

    /** 内置目录 + 用户上传字体的合并列表（供外观/字体页展示与选择）。 */
    val fontCatalog: StateFlow<List<FontSpec>> = settings.userFonts
        .map { users ->
            FontCatalog.visibleFonts { fonts.fileFor(it).isFile } + users.map { uf ->
                FontSpec(
                    id = uf.id, name = uf.name, nameZh = uf.name, license = str(R.string.license_local),
                    cjk = false, bundled = false, url = null, archive = false,
                    entryHint = "", approxBytes = 0, userUploaded = true, noteRes = R.string.note_local_import,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, FontCatalog.visibleFonts { fonts.fileFor(it).isFile })

    /** 仅承载「下载中 / 失败」这类瞬时状态；已装/未装由字体文件是否存在推导。 */
    private val _downloadStates = MutableStateFlow<Map<String, FontInstallState>>(emptyMap())

    /** 每个字体的安装状态：下载中/失败取瞬时态，否则按文件是否存在给已装/未装。 */
    val fontStates: StateFlow<Map<String, FontInstallState>> =
        combine(fontCatalog, _downloadStates) { catalog, dl ->
            catalog.associate { spec ->
                spec.id to (dl[spec.id] ?: if (fonts.isInstalled(spec)) FontInstallState.Installed else FontInstallState.Absent)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** 字体导入的错误提示（一次性，供 UI 展示后清除）。 */
    private val _importError = MutableStateFlow<String?>(null)
    val importError: StateFlow<String?> = _importError.asStateFlow()
    fun clearImportError() { _importError.value = null }

    /** 字体导入进行中（UI 显示 loading、禁用按钮）。 */
    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    /** 导入成功提示（字体名，一次性）。 */
    private val _importSuccess = MutableStateFlow<String?>(null)
    val importSuccess: StateFlow<String?> = _importSuccess.asStateFlow()
    fun clearImportSuccess() { _importSuccess.value = null }

    suspend fun saveHost(host: Host, editing: Boolean, original: Host? = null): StoreResult<Host> = storeMutex.withLock {
        val committed = store.commit(host, editing, original)
        if (committed is StoreResult.Saved && (committed.value.privateKeyPem.isNotEmpty() || committed.value.passphrase.isNotEmpty())) {
            migrateInlineKeysLocked(store, keyStore)
            val migrated = (store.state.first() as? ListState.Ready)?.items?.firstOrNull { it.id == committed.value.id }
            if (migrated != null) return@withLock StoreResult.Saved(migrated)
        }
        committed
    }

    fun save(host: Host) = viewModelScope.launch {
        val result = saveHost(host, hosts.value.any { it.id == host.id })
        if (result is StoreResult.Failed) _networkNotice.value = str(storeFailureMessage(result.reason))
    }

    fun delete(host: HostSummary) = viewModelScope.launch {
        val removed = storeMutex.withLock {
            val res = store.remove(host.id)
            if (res is StoreResult.Saved && !host.isTelnet) {
                // 同时忘记指纹：否则服务器换密钥后"删除重建连接"依然连不上（指纹按 host:port 存，与条目无关）。
                val remaining = (store.summaries.first() as? ListState.Ready)?.items ?: hosts.value
                if (remaining.none {
                        !it.isTelnet && it.id != host.id && it.host == host.host && it.port == host.port && it.fingerprintNamespace == host.fingerprintNamespace
                    }
                ) {
                    withContext(Dispatchers.IO) { knownHosts.forget(KnownHosts.idOf(host.host, host.port, host.fingerprintNamespace)) }
                }
            }
            res
        }
        if (removed is StoreResult.Failed) {
            _networkNotice.value = str(storeFailureMessage(removed.reason))
        }
    }


    // ---------- 网络（tailnet / 代理） ----------

    private val networkManager get() = application.networks

    /** 已保存的网络（读不出来或还在读时为空；那两种情况由 [networksState] 区分）。 */
    val networks: StateFlow<List<NetworkSummary>> = networksState
        .map { (it as? ListState.Ready)?.items.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * 网络的运行时快照：本地是否登录过（看节点状态文件，不启动任何东西），运行中的 tailnet 再加
     * 实时状态。只在有网络页面可见时轮询（[watchNetworks]），平时按需刷新一次。
     */
    data class NetworkLive(
        val loggedIn: Map<String, Boolean> = emptyMap(),
        val status: Map<String, NetworkManager.NodeStatus> = emptyMap(),
        val leases: Map<String, Int> = emptyMap(),
        /** 本次运行中已得知登录失效的 tailnet（节点停了也记得）。 */
        val expired: Set<String> = emptySet(),
    )

    private val _networkLive = MutableStateFlow(NetworkLive())
    val networkLive: StateFlow<NetworkLive> = _networkLive.asStateFlow()

    data class LoginFlow(val url: String = "", val error: String? = null, val busy: Boolean = true, val attempt: Long = 0)
    data class LoginUrlRequest(val networkId: String, val attempt: Long, val url: String)

    private val networkLogins by lazy {
        NetworkLoginController(viewModelScope, ::saveNetwork, object : NetworkLoginBackend {
            override suspend fun prepare(entry: NetworkSummary): StoreResult<NetworkSummary> = prepareTmuxNetworkIdentity(entry)
            override fun hold(entry: NetworkSummary, attempt: Long) = networkManager.holdLogin(entry, attempt)
            override fun begin(entry: NetworkSummary, authKey: String, attempt: Long): String = networkManager.beginLogin(entry, authKey, attempt)
            override fun end(entry: NetworkSummary, attempt: Long) = networkManager.endLogin(entry, attempt)
        }) { t -> when (t) {
            is NetworkLoginPreparationException -> str(storeFailureMessage(t.reason))
            is NetworkException -> t.describe(getApplication())
            else -> str(R.string.store_failure_io)
        } }
    }
    val loginFlows: StateFlow<Map<String, LoginFlow>> get() = networkLogins.flows
    val loginUrl: StateFlow<LoginUrlRequest?> get() = networkLogins.url
    fun consumeLoginUrl(request: LoginUrlRequest): String? = networkLogins.consume(request)

    /** 网络操作的一次性提示（如「已退出，但没能通知控制服务器」）。 */
    private val _networkNotice = MutableStateFlow<String?>(null)
    val networkNotice: StateFlow<String?> = _networkNotice.asStateFlow()
    fun consumeNetworkNotice() { _networkNotice.value = null }

    suspend fun tailnetDevices(entry: NetworkSummary): List<com.briqt.moke.net.TailnetDevice> = withContext(Dispatchers.IO) {
        networkManager.devices(entry)
    }

    private var watchers = 0
    private var watchJob: kotlinx.coroutines.Job? = null

    /** 网络页面可见时开（离开时关）：每 2 秒刷新一次快照。 */
    fun watchNetworks(on: Boolean) {
        watchers = (watchers + if (on) 1 else -1).coerceAtLeast(0)
        if (watchers > 0 && watchJob == null) {
            watchJob = viewModelScope.launch(Dispatchers.IO) {
                while (currentCoroutineContext().isActive) {
                    refreshNetworkLive()
                    delay(2_000)
                }
            }
        } else if (watchers == 0) {
            watchJob?.cancel()
            watchJob = null
        }
    }

    /** 不在网络页面时也要知道「未登录」（设置行、主机卡片、连接前检查）：刷新一次本地状态。 */
    fun refreshNetworksOnce() = viewModelScope.launch(Dispatchers.IO) { refreshNetworkLive() }

    fun retryNetworkReads() {
        networkStore.refresh()
        keyStore.refresh()
        store.refresh()
        launchStartupTask { migrateInlineKeysIfNeeded(store, keyStore, storeMutex) }
        refreshNetworksOnce()
    }

    private suspend fun refreshNetworkLive() = coroutineScope {
        val list = (networksState.value as? ListState.Ready)?.items ?: return@coroutineScope
        val ids = list.map { it.id }.toSet()
        _networkLive.update { live -> live.copy(
            loggedIn = live.loggedIn.filterKeys { it in ids },
            status = live.status.filterKeys { it in ids },
            leases = live.leases.filterKeys { it in ids },
            expired = live.expired.intersect(ids),
        ) }
        // Each entry publishes independently: one slow node must not delay another entry's local marker.
        for (entry in list) launch(Dispatchers.IO) {
            val nm = networkManager
            val loggedIn = if (entry.kind == NetworkKind.TAILSCALE) runCatching { nm.hasLoggedIn(entry) }.getOrNull() else null
            val status = if (nm.isRunning(entry)) runCatching { nm.status(entry) }.getOrNull() else null
            val leases = if (nm.isRunning(entry)) runCatching { nm.refreshLeases(entry) }.getOrDefault(0) else 0
            if ((networksState.value as? ListState.Ready)?.items?.firstOrNull { it.id == entry.id } != entry) return@launch
            val currentMarker = nm.loggedInSnapshot(entry) ?: loggedIn
            val currentStatus = status?.takeUnless { it.state == "Running" && currentMarker == false }
            _networkLive.update { live -> live.copy(
                loggedIn = if (currentMarker == null) live.loggedIn - entry.id else live.loggedIn + (entry.id to currentMarker),
                status = if (currentStatus == null) live.status - entry.id else live.status + (entry.id to currentStatus),
                leases = live.leases + (entry.id to leases),
                expired = if (nm.isKnownExpired(entry)) live.expired + entry.id else live.expired - entry.id,
            ) }
            val flow = loginFlows.value[entry.id]
            if (flow != null && currentStatus?.let { it.state == "Running" && !it.expired } == true) {
                networkLogins.complete(entry, flow.attempt)
            }
        }
    }

    /**
     * 保存网络。代理的连接参数变了就升版本：之后的新连接用新实例，已连着的留在旧实例上直到结束。
     * @return 保存后的条目（版本可能已加一）。
     */
    suspend fun saveNetwork(entry: NetworkEntry, editing: Boolean): StoreResult<NetworkEntry> {
        val old = networks.value.firstOrNull { it.id == entry.id }
        val result = storeMutex.withLock { networkStore.commit(entry, editing) }
        if (result is StoreResult.Saved) {
            if (old != null && result.value.revision != old.revision && networkManager.leases(old) > 0) {
                _networkNotice.value = str(R.string.network_saved_sessions_unaffected)
            }
            if (old != null && old.kind == NetworkKind.TAILSCALE && old.deviceName != entry.deviceName && networkManager.isRunning(old)) {
                _networkNotice.value = str(R.string.network_saved_device_name_next_start)
            }
            refreshNetworksOnce()
        }
        return result
    }

    suspend fun loginTailnet(entry: NetworkEntry, authKey: String, editing: Boolean): StoreResult<NetworkEntry> =
        if (entry.kind != NetworkKind.TAILSCALE || entry.summary().invalidControl) StoreResult.Failed(StoreFailure.INVALID)
        else networkLogins.login(entry, authKey, editing)

    fun reopenLoginUrl(id: String) = networkLogins.reopen(id)
    fun cancelLogin(entry: NetworkEntry) = networkLogins.cancel(entry.summary())

    /** Durable revision + preference invalidation precede any replacement of a tailnet identity. */
    private suspend fun prepareTmuxNetworkIdentity(entry: NetworkSummary): StoreResult<NetworkSummary> =
        storeMutex.withLock {
            val state = networkStore.state.first()
            if (state !is ListState.Ready) return@withLock StoreResult.Failed(StoreFailure.UNREADABLE)
            val current = state.items.singleOrNull { it.id == entry.id }
                ?: return@withLock StoreResult.Failed(StoreFailure.MISSING)
            if (current.kind != entry.kind || current.summary().let { it.controlUrl != entry.controlUrl || it.invalidControl != entry.invalidControl }) {
                return@withLock StoreResult.Failed(StoreFailure.CONFLICT)
            }
            sessions.invalidateTmuxNetwork(entry.id)
            val advanced = if (current.kind == NetworkKind.TAILSCALE) networkStore.advanceTailnetIdentity(entry.id)
                else StoreResult.Saved(current)
            val updated = when (advanced) {
                is StoreResult.Failed -> return@withLock advanced
                is StoreResult.Saved -> advanced.value.summary()
            }
            when (val cleared = store.clearTmuxMemoryForNetwork(entry.id)) {
                is StoreResult.Failed -> cleared
                is StoreResult.Saved -> StoreResult.Saved(updated)
            }
        }

    suspend fun logoutTailnet(entry: NetworkEntry): StoreResult<Unit> = viewModelScope.async {
        cancelLogin(entry)
        when (val prepared = prepareTmuxNetworkIdentity(entry.summary())) {
            is StoreResult.Failed -> prepared
            is StoreResult.Saved -> {
                closeSessionsUsing(entry.id)
                forgetNetwork(prepared.value)
            }
        }
    }.await()

    suspend fun deleteNetwork(entry: NetworkEntry): StoreResult<Unit> = viewModelScope.async {
        cancelLogin(entry)
        when (val prepared = prepareTmuxNetworkIdentity(entry.summary())) {
            is StoreResult.Failed -> prepared
            is StoreResult.Saved -> {
                when (val removed = storeMutex.withLock { networkStore.remove(entry.id) }) {
                    is StoreResult.Failed -> removed
                    is StoreResult.Saved -> {
                        closeSessionsUsing(entry.id)
                        forgetNetwork(prepared.value)
                    }
                }
            }
        }
    }.await()

    // ---------- 同步（WebDAV 配置网盘） ----------

    val sync: com.briqt.moke.sync.SyncController by lazy {
        com.briqt.moke.sync.SyncController(
            getApplication(), syncConfigStore, store, keyStore, networkStore, settings, knownHosts,
            object : com.briqt.moke.sync.SyncController.Ops {
                override suspend fun <T> withStoreLock(block: suspend () -> T): T = storeMutex.withLock { block() }
                // Restore commits the removal after the runtime cleanup succeeds.
                override suspend fun deleteNetwork(entry: NetworkEntry) = logoutTailnet(entry)
                override suspend fun resetTailnetIdentity(entry: NetworkEntry) = logoutTailnet(entry)
                override suspend fun hasLoggedIn(entry: NetworkEntry): Boolean = withContext(Dispatchers.IO) { networkManager.hasLoggedIn(entry.summary()) }
                override fun refreshNetworks() { refreshNetworksOnce() }
                override fun defaultDeviceName(): String = NetworkManager.defaultDeviceName()
            },
        )
    }

    /** 同步设置：null = 还在读；Ready(null) = 未配置。 */
    val syncSettings: StateFlow<SyncSettingsState> = sync.settings
        .map<com.briqt.moke.sync.SyncSettings?, SyncSettingsState> { SyncSettingsState.Ready(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SyncSettingsState.Loading)

    sealed interface SyncSettingsState {
        data object Loading : SyncSettingsState
        data class Ready(val settings: com.briqt.moke.sync.SyncSettings?) : SyncSettingsState
    }

    /**
     * 一次恢复：属于 ViewModel，页面离开、旋转都不影响它跑完。[visit] 是打开详情页的那一次访问，
     * 结果只给同一次访问看（去登录网络再回来仍是同一次；从列表重新进入就是新的访问）。
     */
    data class RestoreRun(val visit: String, val result: com.briqt.moke.sync.ApplyResult?)

    enum class BackupOp { RESTORE, DELETE }

    private val _restoreRun = MutableStateFlow<RestoreRun?>(null)
    val restoreRun: StateFlow<RestoreRun?> = _restoreRun.asStateFlow()

    /** 恢复与删除互斥，同一时间只允许一个。 */
    private val _backupOp = MutableStateFlow<BackupOp?>(null)
    val backupOp: StateFlow<BackupOp?> = _backupOp.asStateFlow()

    fun startRestore(visit: String, plan: com.briqt.moke.sync.RestorePlan, bundle: com.briqt.moke.sync.SyncBundle): Boolean {
        if (!_backupOp.compareAndSet(null, BackupOp.RESTORE)) return false
        _restoreRun.value = RestoreRun(visit, null)
        viewModelScope.launch {
            var result: com.briqt.moke.sync.ApplyResult? = null
            try {
                result = sync.apply(plan, bundle)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Reported below as failed.
            } finally {
                // Never leave the page on "restoring": an interrupted run is reported as failed.
                _restoreRun.value = RestoreRun(visit, result
                    ?: com.briqt.moke.sync.ApplyResult(plan.categories.associateWith { com.briqt.moke.sync.StepOutcome.Failed }, emptyList(), false))
                if (result?.languageChanged == true) _restoredLanguagePending.value = true
                _backupOp.value = null
            }
        }
        return true
    }

    /** null：另一项恢复或删除正在进行。 */
    suspend fun deleteBackup(name: String): com.briqt.moke.sync.SyncOutcome<Unit>? {
        if (!_backupOp.compareAndSet(null, BackupOp.DELETE)) return null
        return viewModelScope.async {
            try { sync.delete(name) } finally { _backupOp.value = null }
        }.await()
    }

    /** A restored language waits until the backup page is left, so the result stays readable. */
    private val _restoredLanguagePending = MutableStateFlow(false)
    val restoredLanguagePending: StateFlow<Boolean> = _restoredLanguagePending.asStateFlow()

    fun consumeRestoredLanguage(): Boolean = _restoredLanguagePending.getAndUpdate { false }

    fun clearRestore(visit: String) = _restoreRun.update { if (it?.visit == visit && it.result != null) null else it }

    private suspend fun forgetNetwork(entry: NetworkSummary): StoreResult<Unit> = withContext(Dispatchers.IO) {
        try {
            val ok = networkManager.forget(entry)
            if (!ok) _networkNotice.value = str(R.string.network_logout_offline, entry.name)
            refreshNetworkLive()
            StoreResult.Saved(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreResult.Failed(StoreFailure.IO)
        }
    }

    private fun closeSessionsUsing(networkId: String) {
        sessions.sessions.value.filter { it.network?.id == networkId }.forEach { sessions.close(it.id) }
    }

    /** 当前连接路径依赖此网络的主机数，包含跳板依赖，不把被覆盖的配置引用当作断连。 */
    fun hostsUsing(networkId: String): Int = hostsUsingNetwork(networkId, hostsState.value, networksState.value)

    /** 选用它、且确实会经它跑 mosh 的主机数（不经跳板机）。 */
    fun moshHostsUsing(networkId: String): Int =
        hosts.value.count { !it.isTelnet && it.networkId == networkId && it.useMosh && it.jumpHostId.isBlank() }

    /** 正在经它连接的会话数（删除时会断开）。 */
    fun liveSessionsUsing(networkId: String): Int =
        sessions.sessions.value.count { it.network?.id == networkId && it.alive.value }

    /** 点主机连接之前、本地就能知道的问题（不必开一个注定失败的会话）。 */
    sealed interface Preflight {
        data object Ok : Preflight
        data class NeedsLogin(val network: NetworkSummary, val expired: Boolean) : Preflight
        data class Refused(val reason: String, val recovery: NetworkRecovery? = null) : Preflight
    }

    fun preflight(host: HostSummary): Preflight {
        val route = routeOf(host.id)
        if (route !is Route.Ok) return Preflight.Refused(route.refusalText(getApplication()).orEmpty(), route.recovery)
        val net = route.network ?: return Preflight.Ok
        if (net.kind == NetworkKind.TAILSCALE) {
            val expired = networkManager.isKnownExpired(net)
            if (expired) return Preflight.NeedsLogin(net, expired = true)
            if (!networkManager.isRunning(net)) {
                when (networkManager.loggedInSnapshot(net)) {
                    false -> return Preflight.NeedsLogin(net, expired = false)
                    null -> {
                        refreshNetworksOnce()
                        return Preflight.Refused(str(R.string.net_state_checking), NetworkRecovery(RecoveryKind.RETRY))
                    }
                    true -> Unit
                }
            }
        }
        return Preflight.Ok
    }

    /** 该主机已记录的指纹（null=还没记录）。 */
    fun savedFingerprint(host: HostSummary): String? =
        if (host.isTelnet) null else knownHosts.stored(KnownHosts.idOf(host.host, host.port, host.fingerprintNamespace))

    /**
     * 显式忘记指纹：服务器换过密钥时的自救路径（编辑页动作）。只清除页面显示的 [expected]；
     * 返回 false 表示记录已被改过或未能保存，页面应重新读取。
     */
    suspend fun clearFingerprint(host: HostSummary, expected: String): Boolean {
        if (host.isTelnet) return false
        val id = KnownHosts.idOf(host.host, host.port, host.fingerprintNamespace)
        val commit = withContext(Dispatchers.IO) { knownHosts.compareAndSet(id, expected, null) }
        return commit == KnownHosts.Commit.Written || commit == KnownHosts.Commit.AlreadyDone
    }

    /** 复制主机为新条目（label 加「副本」，新 id，清空最近连接时间与 tmux 绑定记忆）。 */
    fun duplicate(host: HostSummary) = viewModelScope.launch {
        val result = storeMutex.withLock {
            val source = when (val record = hostForEditing(host.id)) {
                is StoreResult.Failed -> return@withLock record
                is StoreResult.Saved -> record.value
            }
            val copy = source.copy(
                id = java.util.UUID.randomUUID().toString(),
                label = (source.label.ifBlank { source.displayName }) + " " + str(R.string.duplicate_suffix),
                lastConnectedAt = 0L,
                tmuxSessionName = "",
                tmuxTargetStamp = "",
            )
            val committed = store.commit(copy, editing = false)
            if (committed is StoreResult.Saved && (committed.value.privateKeyPem.isNotEmpty() || committed.value.passphrase.isNotEmpty())) {
                migrateInlineKeysLocked(store, keyStore)
            }
            committed
        }
        if (result is StoreResult.Failed) {
            _networkNotice.value = str(storeFailureMessage(result.reason))
        }
    }

    fun setSessionGroupBy(g: GroupBy) = viewModelScope.launch { settings.setSessionGroupBy(g) }
    fun setSessionSortBy(s: SortBy) = viewModelScope.launch { settings.setSessionSortBy(s) }

    /** 会话分组之间顺序（长按分组头拖动，内存态）。 */
    fun setSessionGroupOrder(order: List<String>) { _sessionGroupOrder.value = order }

    /** 折叠/展开某个会话分组（内存态）。 */
    fun toggleSessionGroupCollapsed(group: String) =
        _sessionCollapsedGroups.update { if (group in it) it - group else it + group }

    /** 连接页分组之间的顺序（长按分组头拖动后持久化）。 */
    fun setHostGroupOrder(order: List<String>) = viewModelScope.launch { settings.setHostGroupOrder(order) }

    /** 折叠/展开某个连接分组（跨重启记忆）。 */
    fun toggleHostGroupCollapsed(group: String) = viewModelScope.launch {
        val cur = hostCollapsedGroups.value
        settings.setHostCollapsedGroups(if (group in cur) cur - group else cur + group)
    }

    /** 手动拖动重排：持久化新的连接顺序（组内拖动 / 无分组平铺拖动均走此处）。 */
    fun reorderHosts(newOrder: List<HostSummary>) = viewModelScope.launch {
        if (!runCatching { storeMutex.withLock { store.reorder(newOrder.map { it.id }) } }.getOrDefault(false)) {
            _networkNotice.value = str(R.string.store_failure_io)
        }
    }

    /** 拖动重排会话（仅内存，无持久化）。 */
    fun reorderSessions(orderedIds: List<String>) = sessions.reorder(orderedIds)

    // ---------- tmux：管理动作永远使用来源连接；新连接另行校验最新持久化 Route。 ----------
    private val sheetEndJobs = mutableMapOf<String, kotlinx.coroutines.Job>()
    private val tmuxOpening = mutableMapOf<String, kotlinx.coroutines.sync.Mutex>()
    private val tmuxSheets = TmuxSheetController()
    internal val tmuxSheet: StateFlow<TmuxSheetRequest?> = tmuxSheets.request

    /** A connection finishing in the background consumes, rather than defers, its automatic sheet. */
    internal fun tmuxSessionOpened(id: String, visit: Any?) {
        sessions.get(id)?.let {
            tmuxSheets.opened(it.scopeKey, visit)
            if (!it.alive.value || it.connectFailed.value) tmuxSheets.dataEnded(it.scopeKey)
        }
    }

    internal fun enterTmuxVisit(ts: TermSession, visit: Any) {
        if (sessions.get(ts.id) === ts) tmuxSheets.enter(ts.scopeKey, visit)
    }

    internal fun leaveTmuxVisit(ts: TermSession, visit: Any) = tmuxSheets.leave(ts.scopeKey, visit)
    internal fun backgroundTmuxVisit(ts: TermSession, visit: Any) = tmuxSheets.background(ts.scopeKey, visit)
    internal fun tmuxSheetPresented(request: TmuxSheetRequest) = tmuxSheets.presented(request)

    internal fun openTmuxManagement(ts: TermSession, visit: Any) {
        if (sessions.get(ts.id) !== ts || ts.connectFailed.value) return
        tmuxSheets.manage(ts.scopeKey, visit)
        refreshTmux(ts)
    }

    internal fun dismissTmuxSheet(request: TmuxSheetRequest) = tmuxSheets.dismiss(request)

    fun refreshTmux(ts: TermSession) = viewModelScope.launch {
        if (sessions.get(ts.id) !== ts || !ts.dataReady.value) return@launch
        sessions.updateTmuxRoute(ts, sessions.storedRouteOf(ts.host.id))
        ts.tmuxCoordinator.refresh()
        ts.negotiatedTerm.value = ts.tmuxState.value.snapshot?.observation?.term
    }

    /** A newly edited target must never inherit an old list, even when its host ID is unchanged. */
    private suspend fun routeForTmuxOpen(ts: TermSession): Route.Ok? {
        val route = sessions.storedRouteOf(ts.host.id)
        sessions.updateTmuxRoute(ts, route)
        if (route !is Route.Ok || !sessions.routeMatches(ts, route) || ts.tmuxState.value.targetChanged) {
            ts.tmuxState.update { it.copy(message = route.refusalText(getApplication()) ?: str(R.string.tmux_target_changed)) }
            return null
        }
        return route
    }

    suspend fun tmuxRename(ts: TermSession, selection: TmuxSelection, name: String): Boolean {
        if (sessions.get(ts.id) !== ts || !ts.tmuxCoordinator.rename(selection, name)) return false
        sessions.renamed(ts.scopeKey.targetStamp, selection.session, name)
        // A non-current row may be the saved preference, but must not replace a newer selection.
        storeMutex.withLock {
            if (sessions.isCurrentTmuxChoice(ts) && sessions.routeMatches(ts, sessions.storedRouteOf(ts.host.id))) store.update(ts.host.id) { host ->
                if (host.tmuxTargetStamp == ts.scopeKey.targetStamp && host.tmuxSessionName == selection.session.name)
                    host.copy(tmuxSessionName = name) else host
            }
        }
        return true
    }

    suspend fun tmuxDetach(ts: TermSession, selection: TmuxSelection): Boolean =
        sessions.get(ts.id) === ts && ts.tmuxCoordinator.detach(selection)

    suspend fun tmuxKill(ts: TermSession, selection: TmuxSelection): Boolean =
        sessions.get(ts.id) === ts && ts.tmuxCoordinator.kill(selection)

    suspend fun tmuxEndCurrent(ts: TermSession, selection: TmuxSelection): Boolean {
        if (selection.expectedClient == null || sessions.get(ts.id) !== ts ||
            !ts.tmuxCoordinator.validateSelection(selection, requireCurrent = true)) return false
        return ts.tmuxCoordinator.kill(selection)
    }

    private suspend fun <T> withTmuxOpening(ts: TermSession, action: suspend () -> T?): T? {
        if (sessions.get(ts.id) !== ts) return null
        val lock = tmuxOpening.getOrPut(ts.id) { kotlinx.coroutines.sync.Mutex() }
        if (!lock.tryLock()) return null
        try { return action() } finally { lock.unlock() }
    }

    suspend fun openTmuxSession(source: TermSession, target: TmuxSelection, detachOthers: Boolean = false): String? =
        withTmuxOpening(source) {
            val epoch = sessions.nextTmuxChoice(source.host.id)
            val route = routeForTmuxOpen(source) ?: return@withTmuxOpening null
            if (!source.tmuxCoordinator.validateSelection(target)) return@withTmuxOpening null
            if (!detachOthers) {
                val candidate = sessions.findReusable(source.host.id, source.scopeKey.targetStamp, target.session)
                val state = candidate?.tmuxState?.value
                val row = state?.sessions?.singleOrNull { it.id == target.session.id && it.created == target.session.created }
                val selection = row?.let { state.selectionFor(it) }
                if (candidate != null && selection != null &&
                    candidate.tmuxCoordinator.validateSelection(selection, requireCurrent = true)) {
                    val accepted = storeMutex.withLock {
                        if (sessions.get(source.id) !== source || sessions.get(candidate.id) !== candidate ||
                            routeForTmuxOpen(source) == null) false else {
                            sessions.claimTmuxChoice(candidate, epoch)
                            true
                        }
                    }
                    if (!accepted) return@withTmuxOpening null
                    rememberCurrentTmux(candidate)
                    return@withTmuxOpening candidate.id
                }
            }
            openTmuxTarget(source, route, target.session, epoch, detachOthers)?.id
        }

    private suspend fun openTmuxTarget(source: TermSession, route: Route.Ok, target: TmuxSessionRef,
        epoch: Long, detachOthers: Boolean = false): TermSession? = storeMutex.withLock {
        if (sessions.get(source.id) !== source || routeForTmuxOpen(source) == null) return@withLock null
        sessions.openTmux(
            source, target, route.jump, route.network, detachOthers = detachOthers,
            host = route.host, rememberEpoch = epoch,
        )
    }

    private suspend fun rememberCurrentTmux(ts: TermSession) {
        val binding = ts.tmuxState.value.currentBinding ?: return
        storeMutex.withLock {
            if (sessions.get(ts.id) === ts && sessions.isCurrentTmuxChoice(ts) && sessions.routeMatches(ts, sessions.storedRouteOf(ts.host.id)) &&
                ts.tmuxState.value.snapshot?.verified == true && ts.tmuxState.value.currentBinding == binding &&
                ts.host.persistence == SessionPersistence.TMUX) {
                store.rememberTmux(ts.host, binding.session.name, ts.scopeKey.targetStamp)
            }
        }
    }

    /** Strict creation and attachment share one frozen Route; a concurrent edit cannot redirect it. */
    suspend fun tmuxNew(source: TermSession, name: String): String? = withTmuxOpening(source) {
        val epoch = sessions.nextTmuxChoice(source.host.id)
        val route = routeForTmuxOpen(source) ?: return@withTmuxOpening null
        val sourceState = source.tmuxState.value
        val ended = !source.alive.value || sourceState.restoreMissing || sourceState.presence is TmuxPresence.Ended
        var temporary: TermSession? = null
        try {
            val creator = if (!ended) source else storeMutex.withLock {
                if (sessions.get(source.id) !== source || routeForTmuxOpen(source) == null) return@withTmuxOpening null
                sessions.open(
                    host = route.host.copy(persistence = SessionPersistence.NONE, forwardPorts = ""),
                    jumpHost = route.jump, network = route.network, observeTmux = true, ephemeral = true,
                    sshInsteadOfMosh = source.sshInsteadOfMosh,
                    startupCommand = "sh -c 'while IFS= read -r moke_unused; do :; done'",
                ).also { temporary = it; it.session.updateSize(80, 24, 0, 0) }
            }
            if (!awaitTmuxReady(creator)) {
                source.tmuxState.update { it.copy(message = creator.tmuxState.value.message ?: str(R.string.tmux_control_unavailable)) }
                return@withTmuxOpening null
            }
            val created = creator.tmuxCoordinator.create(name)
            if (created == null) {
                source.tmuxState.update { it.copy(message = creator.tmuxState.value.message) }
                return@withTmuxOpening null
            }
            openTmuxTarget(source, route, created, epoch)?.id
        } finally {
            temporary?.let { sessions.close(it.id) }
        }
    }

    private suspend fun awaitTmuxReady(ts: TermSession): Boolean {
        val ready = kotlinx.coroutines.withTimeoutOrNull(180_000) {
            combine(ts.dataReady, ts.alive, sessions.sessions) { up, alive, list ->
                up || !alive || list.none { it === ts }
            }.first { it }
            ts.dataReady.value && ts.alive.value && sessions.get(ts.id) === ts
        } == true
        if (!ready) return false
        for (wait in listOf(0L, 1_000L, 2_000L, 4_000L, 8_000L)) {
            if (wait > 0) delay(wait)
            if (sessions.get(ts.id) !== ts || !ts.alive.value) return false
            val state = ts.tmuxCoordinator.refresh()
            if (state.snapshot?.verified == true || state.currentBinding != null) return true
            if (state.phase == TmuxPhase.NOT_INSTALLED || state.restoreMissing || state.targetChanged) return false
        }
        return false
    }

    /** [useSsh]: open this time over SSH because the server has no mosh-server; saved host settings stay as they are. */
    suspend fun reconnectSession(source: TermSession, useSsh: Boolean = false): String {
        tmuxSheets.invalidate(source.scopeKey)
        val epoch = sessions.nextTmuxChoice(source.host.id)
        return storeMutex.withLock {
            val route = sessions.storedRouteOf(source.host.id)
            val ok = route as? Route.Ok
            if (ok != null && !sessions.routeMatches(source, ok)) return@withLock openSessionLocked(ok.host, epoch)
            touchHost(source.host)
            val intent = source.tmuxCoordinator.reconnectIntent()
            val picker = intent == TmuxIntent.None && ok?.host?.persistence == SessionPersistence.TMUX
            val host = ok?.host ?: source.host
            val session = sessions.open(
                host = host, suppressLogin = picker,
                jumpHost = ok?.jump, network = ok?.network,
                refusal = route.refusalText(getApplication()),
                tmuxIntent = intent, rememberEpoch = epoch, observeTmux = picker || intent != TmuxIntent.None,
                sshInsteadOfMosh = useSsh || source.sshInsteadOfMosh,
            ).also {
                it.recovery.value = route.recovery
                it.setTitleOverrides(source.customPrefix.value, source.customTitle.value)
            }
            if (picker) tmuxSheets.prepareSelection(session.scopeKey)
            session.id
        }
    }

    /** Only update the timestamp, never overwrite an edited profile with a terminal's old snapshot. */
    fun touchHost(host: HostSummary) = viewModelScope.launch {
        store.update(host.id) { it.copy(lastConnectedAt = System.currentTimeMillis()) }
    }

    suspend fun openSession(host: HostSummary): String {
        val epoch = sessions.nextTmuxChoice(host.id)
        // Wait for the local preference before the first connection, outside the store lock.
        useLegacyTerminalEngine.first { it != null }
        return storeMutex.withLock { openSessionLocked(host, epoch) }
    }

    private suspend fun openSessionLocked(host: HostSummary, epoch: Long): String {
        val route = sessions.storedRouteOf(host.id)
        val ok = route as? Route.Ok
        val current = ok?.host ?: host
        touchHost(current)
        // A host-card action starts a new choice, not an implicit attachment to saved memory.
        val intent = TmuxIntent.None
        val picker = TmuxLaunchPolicy.requestsPicker(route)
        val ts = sessions.open(
            host = current, suppressLogin = picker,
            jumpHost = ok?.jump, network = ok?.network, refusal = route.refusalText(getApplication()),
            tmuxIntent = intent,
            rememberEpoch = epoch, observeTmux = picker,
        ).also { it.recovery.value = route.recovery }
        if (picker) tmuxSheets.prepareSelection(ts.scopeKey)
        return ts.id
    }

    private fun tmuxSheetSource(request: TmuxSheetRequest): TermSession? =
        sessions.get(request.source.connectionId)?.takeIf { tmuxSheets.owns(request) && it.scopeKey == request.source }

    private fun finishTmuxSheet(request: TmuxSheetRequest, newId: String) {
        val disposable = tmuxSheets.finish(request, newId) ?: return
        // A late completion from an abandoned visit cannot dispose a source now used independently.
        sessions.get(disposable.connectionId)?.takeIf { it.scopeKey == disposable }?.let { closeSession(it.id) }
    }

    internal suspend fun pickTmuxSession(request: TmuxSheetRequest, target: TmuxSelection, detachOthers: Boolean = false): String? {
        val source = tmuxSheetSource(request) ?: return null
        val id = openTmuxSession(source, target, detachOthers) ?: return null
        finishTmuxSheet(request, id)
        return id
    }

    internal suspend fun createPickedTmuxSession(request: TmuxSheetRequest, name: String): String? {
        val source = tmuxSheetSource(request) ?: return null
        val id = tmuxNew(source, name) ?: return null
        finishTmuxSheet(request, id)
        return id
    }

    suspend fun duplicateSession(id: String): String? = storeMutex.withLock {
        val source = sessions.get(id) ?: return@withLock null
        val route = sessions.storedRouteOf(source.host.id)
        val ok = route as? Route.Ok
        touchHost(source.host)
        val ts = sessions.open(
            host = ok?.host ?: source.host, jumpHost = ok?.jump, network = ok?.network,
            refusal = route.refusalText(getApplication()), carryFrom = source.takeIf { sessions.routeMatches(it, route) },
            sshInsteadOfMosh = sessions.keepsSshFallback(source, route),
        ).also { it.recovery.value = route.recovery }
        ts.id
    }

    /**
     * 这台主机现在怎么连（唯一入口，见 [resolveRouteSummaries]）：失效的跳板机或网络一律拒连，
     * 不再像过去那样把被删除的跳板机静默当成直连。
     */
    private fun routeOf(hostId: String): Route = resolveRouteSummaries(hostId, hostsState.value, networksState.value, keysState.value)

    fun closeSession(id: String) {
        sessions.get(id)?.let { tmuxSheets.invalidate(it.scopeKey) }
        sheetEndJobs.remove(id)?.cancel()
        sessions.close(id)
    }

    /** 一次清掉列表里所有已结束的会话（保留活着的）。 */
    fun closeEndedSessions() {
        sessions.sessions.value.filterNot { it.alive.value }.forEach { closeSession(it.id) }
    }

    // ---------- 文件（SFTP） ----------

    private val filesController = FilesController(app, viewModelScope)
    val filesState: StateFlow<FilesUiState> = filesController.state
    val fileViewerState: StateFlow<FileViewerUiState> = filesController.viewerState

    val downloadTreeUri: StateFlow<String> = settings.downloadTreeUri
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val filesShowHidden: StateFlow<Boolean> = settings.filesShowHidden
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val filesSort: StateFlow<FilesSort> = settings.filesSort
        .stateIn(viewModelScope, SharingStarted.Eagerly, FilesSort.NAME)

    /** 打开文件页；[from] 非空时尝试以该会话当前目录为起点。 */
    fun openFiles(host: HostSummary, from: TermSession? = null) {
        if (host.isTelnet) return
        invalidateUploadSelection()
        val route = routeOf(host.id)
        val ok = route as? Route.Ok
        val epoch = sessions.networkEpoch(ok?.network?.id)
        filesController.open(ok?.host ?: host, ok?.jump, ok?.network, from, route.refusalText(getApplication()), route.recovery, epoch)
    }

    internal fun canPreviewPath(ts: TermSession): Boolean = sessions.previewRoute(ts, routeOf(ts.host.id)) != null

    /** Working directory for relative paths in this session's output, from evidence already on the device. */
    internal fun terminalDirectory(ts: TermSession): com.briqt.moke.terminal.TerminalDirectory? {
        val route = sessions.previewRoute(ts, routeOf(ts.host.id)) ?: return null
        return localDirectoryEvidence(ts, com.briqt.moke.data.TmuxTargetStamp.of(route.host, route.jump, route.network))
    }

    /**
     * Re-observes the evidence a relative path was resolved against; false when it no longer holds. A pane
     * directory needs a new tmux read, started after this call and successful, that still shows the same server,
     * session, client and pane with the same directory, alone in its window with its shell showing.
     */
    internal suspend fun confirmTerminalDirectory(ts: TermSession, source: com.briqt.moke.terminal.TerminalDirectory): Boolean {
        if (source.pane) {
            val frozen = source.observed ?: return false
            val fresh = try {
                ts.tmuxCoordinator.freshPane()
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (_: Exception) {
                null
            } ?: return false
            if (fresh.generation <= frozen.generation || !TerminalPathProbe.stillCurrentPane(frozen, fresh) ||
                !fresh.pane.vouchesForOutput) return false
        }
        return terminalDirectory(ts)?.takeIf { it.ready }?.key == source.key
    }

    /** What a terminal preview reads from: the connection target the Files page would use, as the app labels it. */
    internal fun terminalPreviewTarget(ts: TermSession): String? {
        val route = sessions.previewRoute(ts, routeOf(ts.host.id)) ?: return null
        val via = route.jump?.let { str(R.string.tmux_via_jump, it.displayName) }.orEmpty()
        return tmuxTargetLabel("SFTP", route.host.username, route.host.host, route.host.port, via)
    }

    internal suspend fun openTerminalPreview(
        ts: TermSession, path: String, retry: Boolean = false, stillVisible: () -> Boolean,
    ): Boolean {
        if (!path.startsWith('/') || path.startsWith("//")) return false
        val route = sessions.previewRoute(ts, sessions.storedRouteOf(ts.host.id)) ?: return false
        if (!stillVisible()) return false
        if (retry) {
            val viewer = fileViewerState.value
            if (!viewer.active || viewer.path != path || viewer.loading || viewer.saving ||
                filesController.terminalPreviewSessionId != ts.id) return false
            filesController.resume(route.host, route.jump, route.network, networkEpoch = ts.scopeKey.networkEpoch)
            filesController.retryViewer()
        } else {
            invalidateUploadSelection()
            filesController.openTerminalViewer(ts, route, path)
        }
        return true
    }

    /** 从连接列表打开文件页：自动从同目标存活会话选取最近活动目录提示，不绑定终端回写入口。 */
    fun openHostFiles(host: HostSummary) {
        if (host.isTelnet) return
        invalidateUploadSelection()
        val route = routeOf(host.id)
        val ok = route as? Route.Ok
        val epoch = sessions.networkEpoch(ok?.network?.id)
        val cwdFrom = if (ok != null) {
            val stamp = com.briqt.moke.data.TmuxTargetStamp.of(ok.host, ok.jump, ok.network)
            selectHostCwdSession(sessions.sessions.value, stamp, epoch)
        } else null
        filesController.open(ok?.host ?: host, ok?.jump, ok?.network, cwdFrom, route.refusalText(getApplication()), route.recovery, epoch)
    }

    private fun invalidateUploadSelection() {
        pendingUploadTarget = null
        _uploadConflict.value = null
    }
    fun closeFiles() { invalidateUploadSelection(); filesController.close() }
    suspend fun filesPauseForRecovery() { invalidateUploadSelection(); filesController.pauseForRecovery() }
    fun filesNavigate(path: String) { invalidateUploadSelection(); filesController.navigate(path) }
    fun filesUp() { invalidateUploadSelection(); filesController.up() }
    fun filesRefresh() { invalidateUploadSelection(); refreshFiles(auto = false) }

    private fun refreshFiles(auto: Boolean) = viewModelScope.launch {
        val before = filesState.value
        val host = before.host ?: return@launch
        if (auto && !filesController.canAutoRefresh) return@launch
        val target = if (auto) filesController.captureUploadTarget() else null
        val route = sessions.storedRouteOf(host.id)
        if (filesState.value !== before) return@launch
        if (auto && (target == null || route !is Route.Ok || !target.destination.matches(route))) return@launch
        val ok = route as? Route.Ok
        val epoch = sessions.networkEpoch(ok?.network?.id)
        filesController.retry(ok?.host ?: host, ok?.jump, ok?.network, route.refusalText(getApplication()), route.recovery, epoch)
    }

    suspend fun filesResumeForRecovery(hostId: String): Boolean {
        if (filesController.terminalPreviewSessionId != null) return false
        val before = filesState.value
        val host = before.host?.takeIf { it.id == hostId } ?: return false
        val route = sessions.storedRouteOf(hostId)
        currentCoroutineContext().ensureActive()
        if (filesState.value !== before) return false
        val ok = route as? Route.Ok
        val epoch = sessions.networkEpoch(ok?.network?.id)
        filesController.resume(ok?.host ?: host, ok?.jump, ok?.network, route.refusalText(getApplication()), route.recovery, epoch)
        return true
    }

    suspend fun filesGoto(path: String): Boolean { invalidateUploadSelection(); return filesController.goto(path) }
    suspend fun filesMkdir(name: String): Boolean { invalidateUploadSelection(); return filesController.mkdir(name) }
    suspend fun filesCreateFile(name: String): Boolean {
        invalidateUploadSelection()
        return filesController.createFile(name)
    }
    suspend fun filesRename(entry: com.briqt.moke.terminal.sftp.RemoteEntry, newName: String): Boolean {
        invalidateUploadSelection()
        return filesController.rename(entry, newName)
    }
    suspend fun filesDelete(entry: com.briqt.moke.terminal.sftp.RemoteEntry): Boolean {
        invalidateUploadSelection()
        return filesController.delete(entry)
    }
    fun openFileViewer(entry: com.briqt.moke.terminal.sftp.RemoteEntry) {
        invalidateUploadSelection()
        filesController.openViewer(entry)
    }
    fun closeFileViewer() = filesController.closeViewer()
    suspend fun retryFileViewer(hostId: String) {
        val viewer = fileViewerState.value
        if (!viewer.active || viewer.loading || viewer.saving || filesController.terminalPreviewSessionId != null) return
        if (filesResumeForRecovery(hostId) && fileViewerState.value === viewer) filesController.retryViewer()
    }

    fun refreshFileViewer() = filesController.refreshViewer()
    fun continueFileViewerPreview() = filesController.continueLargePreview()
    fun cancelFileViewerLargePreview(): Boolean = filesController.cancelLargePreview()
    fun loadFileViewerTail() = filesController.loadViewerTail()
    fun setFileViewerDocMode(mode: DocViewMode) = filesController.setViewerDocMode(mode)
    fun toggleFileViewerWrap() = filesController.toggleViewerWrap()
    fun updateFileViewerEditorState(dirty: Boolean, canUndo: Boolean, canRedo: Boolean) =
        filesController.updateViewerEditorState(dirty, canUndo, canRedo)
    fun saveFileViewerText(content: String) = filesController.saveViewerText(content)
    fun confirmFileViewerConflictOverwrite(requestId: Long) = filesController.confirmViewerConflictOverwrite(requestId)
    fun dismissFileViewerConflict(requestId: Long) = filesController.dismissViewerConflict(requestId)
    fun clearFileViewerSaveError() = filesController.clearViewerSaveError()
    suspend fun downloadFileForExternalApp(remotePath: String, fileName: String): java.io.File? =
        filesController.downloadForExternalApp(remotePath, fileName)
    fun filesClearError() = filesController.clearError()
    fun setFilesSort(s: FilesSort) = viewModelScope.launch { settings.setFilesSort(s) }
    fun setFilesShowHidden(on: Boolean) = viewModelScope.launch { settings.setFilesShowHidden(on) }

    /** 记住下载目录（已在 UI 侧取得持久化读写授权）。 */
    fun setDownloadTree(uri: String) = viewModelScope.launch { settings.setDownloadTreeUri(uri) }

    /** 待确认覆盖的上传（非空=显示确认弹窗）。 */
    private val _uploadConflict = MutableStateFlow<UploadConflict?>(null)
    val uploadConflict: StateFlow<UploadConflict?> = _uploadConflict.asStateFlow()

    private var pendingUploadTarget: UploadTarget? = null

    /** Capture before the document picker: its result cannot choose a different page or directory. */
    fun prepareUpload(): Boolean {
        _uploadConflict.value = null
        pendingUploadTarget = filesController.captureUploadTarget()
        return pendingUploadTarget != null
    }

    fun uploadHere(uris: List<android.net.Uri>) {
        val target = pendingUploadTarget
        pendingUploadTarget = null
        if (uris.isEmpty() || target == null) return
        viewModelScope.launch {
            val names = withContext(Dispatchers.IO) { uris.map { displayNameOfUri(it) } }
            if (!filesController.isUploadTargetCurrent(target)) {
                _networkNotice.value = str(R.string.files_upload_location_changed)
                return@launch
            }
            if (names.distinct().size != names.size) {
                _networkNotice.value = str(R.string.files_upload_duplicate_name)
                return@launch
            }
            val inspection = filesController.inspectUpload(target, names) ?: return@launch
            if (inspection.clashes.isEmpty()) startUpload(uris, inspection, confirmed = false)
            else _uploadConflict.value = UploadConflict(uris, inspection.clashes, inspection)
        }
    }

    fun confirmUploadOverwrite(pending: UploadConflict) {
        if (!_uploadConflict.compareAndSet(pending, null)) return
        val inspection = pending.inspection ?: return
        viewModelScope.launch { startUpload(pending.uris, inspection, confirmed = true) }
    }

    fun dismissUploadConflict(pending: UploadConflict) { _uploadConflict.compareAndSet(pending, null) }

    private suspend fun startUpload(uris: List<android.net.Uri>, inspection: UploadInspection, confirmed: Boolean) {
        val target = inspection.target
        val route = sessions.storedRouteOf(target.hostId)
        if (route is Route.InvalidNetwork) {
            if (filesState.value.host?.id == target.hostId) refreshFiles(auto = false)
            return
        }
        if (!filesController.isUploadTargetCurrent(target) || route !is Route.Ok || !target.destination.matches(route)) {
            _networkNotice.value = str(R.string.files_upload_location_changed)
            return
        }
        val added = transfers.enqueueUpload(
            route.host, uris, target.directory, names = inspection.names, destination = target.destination,
            confirmed = if (confirmed) inspection.confirmedTargets else emptyMap(),
            current = { filesController.isUploadTargetCurrent(target) },
        )
        handleEnqueue(target.hostId, added)
    }

    private fun handleEnqueue(hostId: String, result: EnqueueResult) {
        when (result) {
            EnqueueResult.Added -> ensureTransferService()
            EnqueueResult.InvalidNames -> _networkNotice.value = str(R.string.files_upload_name_invalid)
            EnqueueResult.TargetChanged -> _networkNotice.value = str(R.string.files_upload_location_changed)
            is EnqueueResult.Refused -> {
                if (filesState.value.host?.id == hostId) refreshFiles(auto = false)
            }
        }
    }

    /** SAF URI 的显示名（拿不到就退回最后一段路径，与传输层同一口径）。 */
    private fun displayNameOfUri(uri: android.net.Uri): String {
        val ctx = getApplication<Application>()
        val fromCursor = runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
        }.getOrNull()
        return fromCursor ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    /** [treeUri] 为 null=用默认落点（下载/Moke）。 */
    fun download(entry: com.briqt.moke.terminal.sftp.RemoteEntry, treeUri: android.net.Uri?) {
        val host = filesState.value.host ?: return
        val destination = filesController.captureDownloadTarget() ?: return
        viewModelScope.launch {
            handleEnqueue(host.id, transfers.enqueueDownload(host, entry, treeUri, destination))
        }
    }

    fun resumeTransfer(id: String, restartId: Long?) {
        transfers.retry(id, restartId)
        ensureTransferService()
    }

    fun cancelTransfer(id: String) = transfers.cancel(id)
    fun removeTransfer(id: String) = transfers.remove(id)
    fun clearFinishedTransfers() = transfers.clearFinished()

    /** 把远端路径写进终端输入行（已 shell 转义），省掉在手机上手打长路径。 */
    fun sendToTerminal(sessionId: String, text: String) {
        val ts = sessions.get(sessionId) ?: return
        if (!ts.alive.value || !ts.dataReady.value || ts.tmuxState.value.targetChanged) return
        ts.session.write(text)
    }

    private fun ensureTransferService() {
        val ctx = getApplication<Application>()
        runCatching {
            ContextCompat.startForegroundService(ctx, Intent(ctx, MokeTransferService::class.java))
        }
    }

    fun setColorScheme(id: String) = viewModelScope.launch { settings.setColorScheme(id) }

    fun setLightColorScheme(id: String) = viewModelScope.launch { settings.setLightColorScheme(id) }

    fun setSchemeFollowsTheme(on: Boolean) = viewModelScope.launch { settings.setSchemeFollowsTheme(on) }

    fun setPrimaryFont(id: String) = viewModelScope.launch { settings.setPrimaryFont(id) }

    fun setFallbackFont(id: String) = viewModelScope.launch { settings.setFallbackFont(id) }

    fun setFontSize(sp: Float) = viewModelScope.launch { settings.setFontSize(sp) }

    fun setCursorStyle(style: Int) = viewModelScope.launch { settings.setCursorStyle(style) }

    fun setCursorBlink(blink: Boolean) = viewModelScope.launch { settings.setCursorBlink(blink) }

    fun setLineSpacing(v: Float) = viewModelScope.launch { settings.setLineSpacing(v) }

    fun setLetterSpacing(v: Float) = viewModelScope.launch { settings.setLetterSpacing(v) }

    fun setExtraKeysVisible(visible: Boolean) = viewModelScope.launch { settings.setExtraKeysVisible(visible) }

    fun setExtraKeysLayout(layout: String) = viewModelScope.launch { settings.setExtraKeysLayout(layout) }

    fun setThemeMode(m: ThemeMode) = viewModelScope.launch { settings.setThemeMode(m) }

    fun setDynamicColor(on: Boolean) = viewModelScope.launch { settings.setDynamicColor(on) }

    fun setKeyboardMode(m: KeyboardMode) = viewModelScope.launch { settings.setKeyboardMode(m) }

    fun setTmuxScrollSetup(on: Boolean) = viewModelScope.launch { settings.setTmuxScrollSetup(on) }

    // Remove with the legacy terminal engine.
    val useLegacyTerminalEngine = com.briqt.moke.terminal.legacyTerminalEngine.asStateFlow()
    fun setUseLegacyTerminalEngine(on: Boolean) = viewModelScope.launch { settings.setUseLegacyTerminalEngine(on) }

    fun setConfirmCloseSession(on: Boolean) = viewModelScope.launch { settings.setConfirmCloseSession(on) }

    fun setAutoTrustNewHostKey(on: Boolean) = viewModelScope.launch { settings.setAutoTrustNewHostKey(on) }

    /** 「响铃与通知提醒」（默认关闭）；镜像到 TerminalAlerts.enabled 由 MokeApplication 维护。 */
    val terminalAlerts: StateFlow<Boolean> = settings.terminalAlerts
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun setTerminalAlerts(on: Boolean) = viewModelScope.launch { settings.setTerminalAlerts(on) }

    fun setKeepScreenOn(on: Boolean) = viewModelScope.launch { settings.setKeepScreenOn(on) }

    fun setBackgroundWakeLock(on: Boolean) = viewModelScope.launch { settings.setBackgroundWakeLock(on) }

    /** 恢复外观默认（配色/字体/字号/行距/字距/光标）。 */
    fun resetAppearanceDefaults() = viewModelScope.launch { settings.resetAppearanceDefaults() }

    fun downloadFont(id: String) {
        val spec = FontCatalog.byId(id)
        if (spec.bundled || spec.url == null) return
        if (_downloadStates.value[id] is FontInstallState.Downloading) return
        viewModelScope.launch(Dispatchers.IO) {
            _downloadStates.update { it + (id to FontInstallState.Downloading(0f)) }
            val result = fonts.download(spec) { p -> _downloadStates.update { it + (id to FontInstallState.Downloading(p)) } }
            _downloadStates.update { m ->
                result.fold(
                    onSuccess = { m - id },   // 装好后移除瞬时态 → 由文件存在推导为「已装」
                    onFailure = { m + (id to FontInstallState.Failed(it.message ?: str(R.string.download_failed))) },
                )
            }
        }
    }

    /** 从系统文件选择器导入本地 TTF/OTF 字体。 */
    fun importFont(uri: android.net.Uri) = viewModelScope.launch {
        val name = displayNameOf(uri)
        _importing.value = true
        _importError.value = null
        fonts.importFont(uri).fold(
            onSuccess = { id -> settings.addUserFont(UserFont(id, name)); _importSuccess.value = name },
            onFailure = { _importError.value = it.message ?: str(R.string.import_failed) },
        )
        _importing.value = false
    }

    private fun displayNameOf(uri: android.net.Uri): String {
        val ctx = getApplication<Application>()
        val fromCursor = runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        val raw = fromCursor ?: uri.lastPathSegment ?: str(R.string.font_default_name)
        return raw.substringAfterLast('/').substringBeforeLast('.').ifBlank { str(R.string.font_default_name) }
    }

    fun deleteFont(id: String) = viewModelScope.launch {
        fonts.delete(id)
        settings.removeUserFont(id)              // 若是用户字体则移除记录（对内置无副作用）
        _downloadStates.update { it - id }
        // 若被删字体正被使用，回退到默认/无
        if (primaryFontId.value == id) settings.setPrimaryFont(FontCatalog.DEFAULT_ID)
        if (fallbackFontId.value == id) settings.setFallbackFont("")
    }

    // 放在类末尾：init 里要用到上面声明的 settings / appVersion / filesController，Kotlin 按声明顺序初始化，提前放会 NPE。
    init {
        transfers.uploadCompletions.onEach { (hostId, dir) ->
            val state = filesState.value
            if (state.host?.id == hostId && state.path == dir && filesController.canAutoRefresh &&
                pendingUploadTarget == null && _uploadConflict.value == null) refreshFiles(auto = true)
        }.launchIn(viewModelScope)
        sessions.sessions.onEach { current ->
            val ids = current.map { it.id }.toSet()
            tmuxOpening.keys.retainAll(ids)
            sheetEndJobs.keys.filterNot { it in ids }.forEach { sheetEndJobs.remove(it)?.cancel() }
            tmuxSheets.retainSources(current.map { it.scopeKey }.toSet())
            for (ts in current) {
                sheetEndJobs.getOrPut(ts.id) {
                    viewModelScope.launch {
                        combine(ts.alive, ts.connectFailed) { alive, failed -> !alive || failed }.first { it }
                        tmuxSheets.dataEnded(ts.scopeKey)
                    }
                }
            }
        }.launchIn(viewModelScope)
        collectExitDiagnostics()
        checkUpdateSilently()
    }

}

internal fun observeUpdateInfo(
    settings: SettingsStore,
    scope: kotlinx.coroutines.CoroutineScope,
    currentVersion: String?,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
): StateFlow<UpdateInfo?> = combine(settings.latestSeenTag, settings.latestSeenUrl) { tag, url ->
    tag to url
}
    .map { (tag, url) ->
        tag.takeIf { it.isNotBlank() && UpdateChecker.isNewer(it.removePrefix("v").removePrefix("V"), currentVersion) }
            ?.let { UpdateInfo(it, url) }
    }
    .flowOn(computeDispatcher)
    .stateIn(scope, SharingStarted.Eagerly, null)
