package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.Prepared
import com.briqt.moke.core.uniffi.SshConfigFile
import com.briqt.moke.core.uniffi.SshConfigImport
import com.briqt.moke.core.uniffi.SshConfigImported
import com.briqt.moke.core.uniffi.SshConfigReply
import com.briqt.moke.core.uniffi.TransferDiscard
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.terminal.sftp.TransferTask
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.KeySummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.summaries
import com.briqt.moke.data.summary
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.HostKeyChangePrompt
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxLaunchPolicy
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.RemoteCloseAction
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
import com.briqt.moke.core.uniffi.NetworkLoginReason
import com.briqt.moke.core.uniffi.NetworkNode
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.data.kernel.failure
import com.briqt.moke.net.ConnectCheck
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.connectCheck
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.failure
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.net.settledConnectCheck
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.recovery
import com.briqt.moke.move.Leaving
import com.briqt.moke.move.Mover
import com.briqt.moke.move.restartApp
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
import com.briqt.moke.update.UpdateRelease
import com.briqt.moke.update.WorkInUse
import com.briqt.moke.update.UpdateStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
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

/** How long a tap on a host waits for what is still being read. */
private const val PREFLIGHT_WAIT_MS = 3_000L

class MokeViewModel(app: Application) : AndroidViewModel(app) {

    /** Here so that the user stays where they are when the window is built anew, as after choosing another language. */
    internal val navigator = Navigator()
    private val application = app as MokeApplication
    private val storeMutex = application.storeMutex
    private val writes = application.kernelStores
    private val store = application.hostStore
    private val settings = application.settingsStore
    private val networkStore = application.networkStore
    private val keyStore = application.keyStore
    private val knownHosts = application.knownHosts
    val sessions = application.sessions
    internal val transfers = application.transfers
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
            ?: return@withContext CrashUploader.UploadResult.NetworkError(R.string.diag_report_missing)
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
        combine(settings.colorSchemeId, settings.lightColorSchemeId, settings.schemeFollowsTheme, _appIsDark, settings.tone) { dark, light, follows, isDark, tone ->
            TerminalThemes.inTone(if (follows && !isDark) light else dark, tone)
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

    /** 设置文件损坏后已恢复默认，等用户确认。 */
    val settingsStartedOver: StateFlow<Boolean> = settings.startedOver
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun confirmSettingsStartedOver() = viewModelScope.launch {
        if (!settings.confirmStartedOver()) _networkNotice.value = str(R.string.sync_err_storage)
    }

    /** 应用明暗主题 / 动态取色 / 键盘模式 / 关闭会话二次确认。 */
    val themeMode: StateFlow<ThemeMode> = settings.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.SYSTEM)
    val tone: StateFlow<String> = settings.tone
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.briqt.moke.ui.theme.Tone.INK.id)
    val listKept: StateFlow<Boolean> = settings.listKept
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val keyboardMode: StateFlow<KeyboardMode> = settings.keyboardMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, KeyboardMode.SECURE)
    val tmuxScrollSetup: StateFlow<Boolean> = settings.tmuxScrollSetup
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val confirmCloseSession: StateFlow<Boolean> = settings.confirmCloseSession
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val remoteCloseAction: StateFlow<RemoteCloseAction> = settings.remoteCloseAction
        .stateIn(viewModelScope, SharingStarted.Eagerly, RemoteCloseAction.ASK)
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
        when (val commit = writes.fingerprint(claimed.target, claimed.saved)) {
            KnownHosts.Commit.Written, KnownHosts.Commit.AlreadyDone -> keyCleared(claimed.target)
            // Show what is stored now; if that is already the server's current key there is nothing to clear.
            is KnownHosts.Commit.Conflict -> commit.current?.takeIf { it != claimed.current }
                ?.let { HostKeyChangePrompt.offerIfIdle(claimed.target, it, claimed.current) }
            KnownHosts.Commit.NotSaved, KnownHosts.Commit.Cancelled, KnownHosts.Commit.Unavailable -> _networkNotice.value = str(R.string.hostkey_clear_failed)
        }
    }

    fun dismissHostKeyChange(request: HostKeyChangePrompt.Request) = HostKeyChangePrompt.dismiss(request.id)
    internal val updates get() = getApplication<MokeApplication>().updates

    internal fun workInUse(): WorkInUse = getApplication<MokeApplication>().workInUse()

    internal fun openUpdate(release: UpdateRelease) = updates.openPanel(release)

    /** 检查更新是否包含预发布版（关于页开关）。 */
    val includePrerelease: StateFlow<Boolean> = settings.includePrerelease
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setIncludePrerelease(enabled: Boolean) = viewModelScope.launch {
        settings.setIncludePrerelease(enabled)
        if (!enabled) updates.cancel()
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
            android.util.Log.w("moke-terminal", "Startup background task failed", t)
        }
    }

    /**
     * 启动时静默查一次更新：不打扰、失败静默丢弃；6 小时内不重复查（避免每次冷启都打网络）。
     * 查到的 tag 落库，UI 只以小圆点提示。
     */
    private fun checkUpdateSilently() = launchStartupTask {
        if (application.movedOut.moved) return@launchStartupTask
        val last = settings.lastUpdateCheckAt.first()
        val now = System.currentTimeMillis()
        if (now - last < 6 * 60 * 60 * 1000L) return@launchStartupTask
        val includeRc = settings.includePrerelease.first()
        when (val r = UpdateChecker.check(appVersion, getApplication(), includeRc)) {
            is UpdateStatus.Available -> {
                updates.offered(r.latest)
                settings.recordUpdateCheck(now, r.latest, r.url)
            }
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

    suspend fun saveKey(entry: KeyEntry, editing: Boolean, original: KeyEntry? = null): StoreResult<KeyEntry> =
        writes.putKey(entry, editing, original)

    internal suspend fun previewSshConfig(files: List<SshConfigFile>, username: String): SshConfigReply = writes.previewSshConfig(files, username)
    internal suspend fun importSshConfig(request: SshConfigImport): StoreResult<SshConfigImported> = writes.importSshConfig(request)
    internal suspend fun useKey(hosts: List<String>, key: String): StoreResult<Unit> = writes.useKey(hosts, key)

    suspend fun deleteKey(entry: KeySummary): StoreResult<Unit> = writes.removeKey(entry.id)

    fun hostsUsingKey(keyId: String): Int = hostsUsingKey(keyId, hostsState.value)

    // 连接页：固定按项目分组，仅持久化「分组顺序」与「已折叠分组」。
    val hostGroupOrder: StateFlow<List<String>> = settings.hostGroupOrder
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val hostCollapsedGroups: StateFlow<Set<String>> = settings.hostCollapsedGroups
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    // 会话页：分组 / 排序两个正交维度，均持久化。
    val sessionGroupBy: StateFlow<GroupBy> = settings.sessionGroupBy
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_SESSION_GROUP_BY)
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
                    id = uf.id, name = uf.name, license = str(R.string.license_local),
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

    suspend fun saveHost(host: Host, editing: Boolean, original: Host? = null): StoreResult<Host> {
        val committed = writes.putHost(host, editing, original)
        if (committed is StoreResult.Saved && (committed.value.privateKeyPem.isNotEmpty() || committed.value.passphrase.isNotEmpty())) {
            writes.migrateKeys()
            val migrated = (store.state.first() as? ListState.Ready)?.items?.firstOrNull { it.id == committed.value.id }
            if (migrated != null) return StoreResult.Saved(migrated)
        }
        return committed
    }

    fun save(host: Host) = viewModelScope.launch {
        val result = saveHost(host, hosts.value.any { it.id == host.id })
        if (result is StoreResult.Failed) _networkNotice.value = str(storeFailureMessage(result.reason))
    }

    fun delete(host: HostSummary) = viewModelScope.launch {
        val removed = writes.removeHost(host.id)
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

    /** 网络的运行时快照，来自内核的投影。投影跟着应用走：页面或 ViewModel 重建后直接接上当前状态。 */
    data class NetworkLive(
        val loggedIn: Map<String, Boolean> = emptyMap(),
        val leases: Map<String, Int> = emptyMap(),
        /** 本次运行中已得知登录失效的 tailnet（节点停了也记得）。 */
        val expired: Set<String> = emptySet(),
        val phases: Map<String, TailnetPhase> = emptyMap(),
        /** 运行中的 tailnet 节点最近一次的样子。 */
        val nodes: Map<String, NetworkNode> = emptyMap(),
    )

    private val networkStates = application.networkStates

    val networkLive: StateFlow<NetworkLive> = networkStates.networks.map(::networkLive)
        .stateIn(viewModelScope, SharingStarted.Eagerly, networkLive(networkStates.networks.value))

    data class LoginFlow(val error: String? = null, val busy: Boolean = true, val attempt: Long = 0)

    val loginFlows: StateFlow<Map<String, LoginFlow>> = combine(networkStates.networks, networks) { states, _ ->
        loginFlows(states, ::describeLogin)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, loginFlows(networkStates.networks.value, ::describeLogin))

    private fun describeLogin(id: String, reason: NetworkLoginReason): String = when (reason) {
        is NetworkLoginReason.Store -> str(storeFailureMessage(reason.status.failure().reason))
        // 要先关掉使用它的会话；只有别的占用才是过一会儿就好。
        NetworkLoginReason.InUse -> str(R.string.net_err_in_use, networks.value.firstOrNull { it.id == id }?.name.orEmpty())
        is NetworkLoginReason.Network -> networks.value.firstOrNull { it.id == id }.let { entry ->
            if (reason.code == "BUSY" || entry == null) str(R.string.network_login_paused)
            else NetworkException(reason.code, entry, "").describe(getApplication())
        }
    }

    /** 正在等浏览器的登录。 */
    val loginPages: StateFlow<List<LoginPage>> = networkStates.networks.map(::loginPages)
        .stateIn(viewModelScope, SharingStarted.Eagerly, loginPages(networkStates.networks.value))

    /** 自动打开用的登录页地址：每次登录只给一次，之后为 null。 */
    suspend fun autoLoginUrl(page: LoginPage): String? = networkStates.loginUrl(page.network, page.attempt, auto = true)

    /** 用户要求重新打开登录页。 */
    suspend fun loginUrlAgain(id: String): String? = networkStates.loginUrl(id, auto = false)

    /** 网络操作的一次性提示（如「已退出，但没能通知控制服务器」）。 */
    private val _networkNotice = MutableStateFlow<String?>(null)
    val networkNotice: StateFlow<String?> = _networkNotice.asStateFlow()
    fun consumeNetworkNotice() { _networkNotice.value = null }

    suspend fun tailnetDevices(entry: NetworkSummary): List<com.briqt.moke.net.TailnetDevice> = withContext(Dispatchers.IO) {
        networkManager.devices(entry)
    }

    /** 网络页面可见时开（离开时关）。 */
    fun watchNetworks(on: Boolean) = networkStates.watch(on)

    fun retryNetworkReads() {
        launchStartupTask { refreshNetworkReads() }
    }

    suspend fun refreshNetworkReads() = withContext(Dispatchers.IO) {
        writes.refreshRoutes()
        networkStore.refresh()
        keyStore.refresh()
        store.refresh()
        writes.migrateKeys()
        Unit
    }

    /**
     * 保存网络。代理的连接参数变了就升版本：之后的新连接用新实例，已连着的留在旧实例上直到结束。
     * @return 保存后的条目（版本可能已加一）。
     */
    suspend fun saveNetwork(entry: NetworkEntry, editing: Boolean): StoreResult<NetworkEntry> =
        savingNetwork(entry) { writes.putNetwork(entry, editing) }

    /** 保存并登录：保存有结果就返回，登录由内核接着做，页面离开或重建都不影响它。 */
    suspend fun loginTailnet(entry: NetworkEntry, authKey: String, editing: Boolean): StoreResult<NetworkEntry> =
        if (entry.kind != NetworkKind.TAILSCALE || entry.summary().invalidControl) StoreResult.Failed(StoreFailure.INVALID)
        else savingNetwork(entry) { writes.loginNetwork(entry, editing, authKey) }

    private suspend fun savingNetwork(
        entry: NetworkEntry, save: suspend () -> StoreResult<NetworkEntry>,
    ): StoreResult<NetworkEntry> {
        val old = networks.value.firstOrNull { it.id == entry.id }
        val previous = networkStates.networks.value?.get(entry.id)
        val result = save()
        if (result is StoreResult.Saved && old != null && previous != null) {
            if (result.value.revision != old.revision && previous.leases > 0u) {
                _networkNotice.value = str(R.string.network_saved_sessions_unaffected)
            }
            if (old.kind == NetworkKind.TAILSCALE && old.deviceName != entry.deviceName && previous.running) {
                _networkNotice.value = str(R.string.network_saved_device_name_next_start)
            }
        }
        return result
    }

    fun cancelLogin(entry: NetworkEntry) = networkStates.cancelLogin(entry.id)

    private suspend fun retireNetwork(
        entry: NetworkEntry, delete: Boolean,
    ): StoreResult<Prepared> {
        val result = writes.retireNetwork(entry.summary(), delete)
        return when (result) {
            is StoreResult.Failed -> result
            is StoreResult.Saved -> {
                val (prepared, loggedOut) = result.value
                if (!loggedOut) _networkNotice.value = str(R.string.network_logout_offline, entry.name)
                StoreResult.Saved(prepared)
            }
        }
    }

    private suspend fun changeNetwork(entry: NetworkEntry, delete: Boolean): StoreResult<Unit> = viewModelScope.async {
        when (val result = retireNetwork(entry, delete)) {
            is StoreResult.Failed -> result
            is StoreResult.Saved -> StoreResult.Saved(Unit)
        }
    }.await()

    suspend fun logoutTailnet(entry: NetworkEntry) = changeNetwork(entry, delete = false)

    suspend fun deleteNetwork(entry: NetworkEntry) = changeNetwork(entry, delete = true)

    // ---------- 同步（WebDAV 配置网盘） ----------

    val sync = com.briqt.moke.sync.KernelSync(application)

    /** Ready(null) = 未配置。 */
    val syncSettings: StateFlow<SyncSettingsState> = sync.config.map { config ->
        when (config) {
            com.briqt.moke.sync.SyncConfig.None -> SyncSettingsState.Ready(null)
            is com.briqt.moke.sync.SyncConfig.Saved -> SyncSettingsState.Ready(config.settings)
            is com.briqt.moke.sync.SyncConfig.Unreadable -> SyncSettingsState.Unreadable(config.damaged)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SyncSettingsState.Loading)

    sealed interface SyncSettingsState {
        data object Loading : SyncSettingsState
        data class Ready(val settings: com.briqt.moke.sync.SyncSettings?) : SyncSettingsState
        /** [damaged]：文件损坏后已重置，重试没有用。 */
        data class Unreadable(val damaged: Boolean) : SyncSettingsState
    }

    /**
     * 一次恢复：属于 ViewModel，页面离开、旋转都不影响它跑完。[visit] 是打开详情页的那一次访问，
     * 结果只给同一次访问看（去登录网络再回来仍是同一次；从列表重新进入就是新的访问）。
     */
    data class RestoreRun(val visit: String, val result: com.briqt.moke.sync.ApplyResult?)

    enum class BackupOp { RESTORE, DELETE }

    private val _restoreRun = MutableStateFlow<RestoreRun?>(null)
    val restoreRun: StateFlow<RestoreRun?> = _restoreRun.asStateFlow()

    /** Display state for the current visit. The kernel owns admission. */
    private val _backupOp = MutableStateFlow<BackupOp?>(null)
    val backupOp: StateFlow<BackupOp?> = _backupOp.asStateFlow()

    fun startRestore(visit: String, plan: com.briqt.moke.sync.BackupPreview): Boolean {
        if (_backupOp.value != null) return false
        _backupOp.value = BackupOp.RESTORE
        _restoreRun.value = RestoreRun(visit, null)
        viewModelScope.launch {
            var result: com.briqt.moke.sync.ApplyResult? = null
            try {
                result = sync.apply(plan)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Reported below as failed.
            } finally {
                sync.close(plan.file)
                // Never leave the page on "restoring": an interrupted run is reported as failed.
                _restoreRun.value = RestoreRun(visit, result
                    ?: com.briqt.moke.sync.ApplyResult(plan.categories.associateWith { com.briqt.moke.sync.StepOutcome.Failed }, emptyList(), false))
                if (result?.languageChanged == true) _restoredLanguagePending.value = true
                _backupOp.value = null
            }
        }
        return true
    }

    /** null：另一项恢复或删除正在进行。结果见 [com.briqt.moke.sync.KernelSync.delete]。 */
    suspend fun deleteBackup(file: com.briqt.moke.sync.RemoteFile): com.briqt.moke.sync.SyncOutcome<com.briqt.moke.sync.RemoteBackup?>? {
        if (_backupOp.value != null) return null
        _backupOp.value = BackupOp.DELETE
        var left = false
        val deletion = viewModelScope.async {
            val result = try { sync.delete(file) } finally { _backupOp.value = null }
            // The page that asked would say so itself.
            if (left) deletionNotice(result)?.let { _networkNotice.value = str(it) }
            result
        }
        return try { deletion.await() } catch (e: CancellationException) { left = true; throw e }
    }

    /** A restored language waits until the backup page is left, so the result stays readable. */
    private val _restoredLanguagePending = MutableStateFlow(false)
    val restoredLanguagePending: StateFlow<Boolean> = _restoredLanguagePending.asStateFlow()

    fun consumeRestoredLanguage(): Boolean = _restoredLanguagePending.getAndUpdate { false }

    fun clearRestore(visit: String) = _restoreRun.update { if (it?.visit == visit && it.result != null) null else it }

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

    /** 冷启动时列表和登录状态可能还没读完：先等一等，读到就继续，等不到才提示。[again] 是用户点了「重试」。 */
    suspend fun preflight(host: HostSummary, again: Boolean = false): Preflight {
        if (again) refreshNetworkReads()
        return when (val check = application.settledConnectCheck(host.id, PREFLIGHT_WAIT_MS)) {
            ConnectCheck.Ok -> Preflight.Ok
            is ConnectCheck.NeedsLogin -> Preflight.NeedsLogin(check.network, check.expired)
            is ConnectCheck.Refused -> Preflight.Refused(check.route.refusalText(getApplication()).orEmpty(), check.route.recovery)
            ConnectCheck.Checking -> Preflight.Refused(str(R.string.net_state_checking), NetworkRecovery(RecoveryKind.RETRY))
        }
    }

    /** 不必拨号就知道会失败的原因，和拨号失败时同一套说法与恢复动作；null 表示照常去连。 */
    private suspend fun refusalOf(hostId: String, route: Route): java.io.IOException? =
        if (route is Route.Ok) application.connectCheck(hostId, route).failure(hostId) else RouteUnavailable(hostId, route)

    /** 旧列表连同还没回答的覆盖确认一起结束。 */
    private fun keyCleared(id: String) = places.value.values.forEach { it.keyCleared(id) }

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
        val commit = writes.fingerprint(id, expected)
        return (commit == KnownHosts.Commit.Written || commit == KnownHosts.Commit.AlreadyDone).also { if (it) keyCleared(id) }
    }

    /** 复制主机为新条目（label 加「副本」，新 id，清空最近连接时间与 tmux 绑定记忆）。 */
    fun duplicate(host: HostSummary) = viewModelScope.launch {
        val result = writes.duplicateHost(host.id, str(R.string.duplicate_suffix))
        if (result is StoreResult.Saved && (result.value.privateKeyPem.isNotEmpty() || result.value.passphrase.isNotEmpty())) {
            writes.migrateKeys()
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
    fun setHostGroupOrder(order: List<String>) = viewModelScope.launch { writes.setLayout(order = order) }

    /** 折叠/展开某个连接分组（跨重启记忆）。 */
    fun toggleHostGroupCollapsed(group: String) = viewModelScope.launch {
        val cur = hostCollapsedGroups.value
        writes.setLayout(collapsed = (if (group in cur) cur - group else cur + group).toList())
    }

    /** 手动拖动重排：持久化新的连接顺序（组内拖动 / 无分组平铺拖动均走此处）。 */
    fun reorderHosts(newOrder: List<HostSummary>) = viewModelScope.launch {
        if (!runCatching { writes.reorderHosts(newOrder.map { it.id }) }.getOrDefault(false)) {
            _networkNotice.value = str(R.string.store_failure_io)
        }
    }

    /** 拖动重排会话（仅内存，无持久化）。 */
    fun reorderSessions(orderedIds: List<String>) = sessions.reorder(orderedIds)

    // ---------- tmux：管理动作永远使用来源连接；新连接另行校验最新持久化 Route。 ----------
    private val sheetEndJobs = mutableMapOf<String, kotlinx.coroutines.Job>()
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

    internal fun dismissTmuxSheet(request: TmuxSheetRequest) = tmuxSheets.dismiss(request)

    fun refreshTmux(ts: TermSession) = viewModelScope.launch { sessions.tmux.refresh(ts) }

    /** One look at the other sessions there that were opened for a remote one and not seen in it yet, for a list that comes up. */
    fun lookBeside(ts: TermSession) {
        sessions.sessions.value.viewers().toLookAt(ts.id).forEach { other -> sessions.get(other.id)?.let(::refreshTmux) }
    }

    suspend fun tmuxRename(ts: TermSession, selection: TmuxSelection, name: String): Boolean =
        sessions.tmux.rename(ts, selection, name)

    suspend fun tmuxDetach(ts: TermSession, selection: TmuxSelection): Boolean = sessions.tmux.detach(ts, selection)

    suspend fun tmuxKill(ts: TermSession, selection: TmuxSelection): Boolean = sessions.tmux.kill(ts, selection)

    suspend fun tmuxEndCurrent(ts: TermSession, selection: TmuxSelection, onlyIfAlone: Boolean = false): Boolean =
        sessions.tmux.endCurrent(ts, selection, onlyIfAlone)

    suspend fun openTmuxSession(source: TermSession, target: TmuxSelection, detachOthers: Boolean = false): String? =
        sessions.tmux.select(source, target, detachOthers)

    suspend fun tmuxNew(source: TermSession, name: String): String? = sessions.tmux.create(source, name)

    /** [useSsh]: open this time over SSH because the server has no mosh-server; saved host settings stay as they are. */
    suspend fun reconnectSession(source: TermSession, useSsh: Boolean = false): String {
        tmuxSheets.invalidate(source.scopeKey)
        val epoch = sessions.nextTmuxChoice(source.host.id)
        return storeMutex.withLock {
            val saved = sessions.storedRouteOf(source.host.id)
            val route = saved.route
            val ok = route as? Route.Ok
            if (ok != null && !sessions.routeMatches(source, saved)) return@withLock openSessionLocked(ok.host, epoch)
            touchHost(source.host)
            val intent = source.tmux.reconnectIntent()
            val picker = intent == TmuxIntent.None && ok?.host?.persistence == SessionPersistence.TMUX
            val host = ok?.host ?: source.host
            val refused = refusalOf(source.host.id, route)
            val session = sessions.open(
                networkEpoch = saved.epoch,
                host = host, suppressLogin = picker,
                jumpHost = ok?.jump, network = ok?.network,
                refusal = refused?.connectFailureText(getApplication()),
                tmuxIntent = intent, rememberEpoch = epoch, observeTmux = picker || intent != TmuxIntent.None,
                sshInsteadOfMosh = useSsh || source.sshInsteadOfMosh,
            ).also {
                it.recovery.value = refused?.networkRecovery()
                it.setTitleOverrides(source.customPrefix.value, source.customTitle.value)
            }
            if (picker) tmuxSheets.prepareSelection(session.scopeKey)
            session.id
        }
    }

    /** Only update the timestamp, never overwrite an edited profile with a terminal's old snapshot. */
    fun touchHost(host: HostSummary) = viewModelScope.launch {
        writes.touchHost(host.id, System.currentTimeMillis())
    }

    suspend fun openSession(host: HostSummary): String {
        val epoch = sessions.nextTmuxChoice(host.id)
        return storeMutex.withLock { openSessionLocked(host, epoch) }
    }

    private suspend fun openSessionLocked(host: HostSummary, epoch: Long): String {
        val saved = sessions.storedRouteOf(host.id)
        val route = saved.route
        val ok = route as? Route.Ok
        val current = ok?.host ?: host
        touchHost(current)
        // A host-card action starts a new choice, not an implicit attachment to saved memory.
        val intent = TmuxIntent.None
        val picker = TmuxLaunchPolicy.requestsPicker(route)
        val refused = refusalOf(host.id, route)
        val ts = sessions.open(
            networkEpoch = saved.epoch,
            host = current, suppressLogin = picker,
            jumpHost = ok?.jump, network = ok?.network, refusal = refused?.connectFailureText(getApplication()),
            tmuxIntent = intent,
            rememberEpoch = epoch, observeTmux = picker,
        ).also { it.recovery.value = refused?.networkRecovery() }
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

    internal suspend fun pickTmuxSession(request: TmuxSheetRequest, target: TmuxSelection): String? {
        val source = tmuxSheetSource(request) ?: return null
        val id = openTmuxSession(source, target) ?: return null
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
        val saved = sessions.storedRouteOf(source.host.id)
        val route = saved.route
        val ok = route as? Route.Ok
        touchHost(source.host)
        val refused = refusalOf(source.host.id, route)
        val ts = sessions.open(
            networkEpoch = saved.epoch,
            host = ok?.host ?: source.host, jumpHost = ok?.jump, network = ok?.network,
            refusal = refused?.connectFailureText(getApplication()), carryFrom = source.takeIf { sessions.routeMatches(it, saved) },
            sshInsteadOfMosh = sessions.keepsSshFallback(source, saved),
        ).also { it.recovery.value = refused?.networkRecovery() }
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

    private val places = MutableStateFlow<Map<FilesPlace, FilesModel>>(emptyMap())

    /** The files of [place]; asked for the first time, nothing is open there. */
    fun files(place: FilesPlace): FilesModel = places.value[place]
        ?: FilesModel(application, viewModelScope, sessions, place) { _networkNotice.value = it }.also { made ->
            // A page on its way out may still ask for those of a session that is gone.
            if (place.sessionId.let { it == null || sessions.get(it) != null }) places.update { it + (place to made) }
        }

    /** Ends what is open at [place]. */
    fun closeFiles(place: FilesPlace) {
        places.value[place]?.close()
        places.update { it - place }
    }

    /** [place] is not on screen any more. */
    fun hideFiles(place: FilesPlace, soon: Boolean) {
        places.value[place]?.hide(soon)
        if (place.sessionId.let { it != null && sessions.get(it) == null }) retireFiles(place)
    }

    /** The session of [place] is gone. What is being written is seen through, and a draft stays until its page is left. */
    private fun retireFiles(place: FilesPlace) {
        val files = places.value[place] ?: return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            files.viewer.first { !it.saving }
            if (places.value[place] === files && !(files.visible && files.viewer.value.unsaved)) closeFiles(place)
        }
    }

    /** 各文件页经过的网络。还没连接过的文件页内核不知道，确认提示要另外算上它们。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val filePageNetworks: StateFlow<Set<String>> = places.flatMapLatest { all ->
        if (all.isEmpty()) flowOf(emptySet()) else combine(all.values.map { it.network }) { it.filterNotNull().toSet() }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val downloadTreeUri: StateFlow<String> = settings.downloadTreeUri
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val filesShowHidden: StateFlow<Boolean> = settings.filesShowHidden
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val filesSort: StateFlow<FilesSort> = settings.filesSort
        .stateIn(viewModelScope, SharingStarted.Eagerly, FilesSort.NAME)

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
                ts.tmux.freshPane()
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

    fun setFilesSort(s: FilesSort) = viewModelScope.launch { settings.setFilesSort(s) }
    fun setFilesShowHidden(on: Boolean) = viewModelScope.launch { settings.setFilesShowHidden(on) }

    /** 记住下载目录（已在 UI 侧取得持久化读写授权）。 */
    fun setDownloadTree(uri: String) = viewModelScope.launch { settings.setDownloadTreeUri(uri) }

    fun resumeTransfer(id: String, restartId: Long?) {
        viewModelScope.launch { transfers.retry(id, restartId) }
    }

    fun cancelTransfer(id: String) = transfers.cancel(id)
    fun removeTransfer(id: String) = transfers.remove(id)
    fun discardTransfer(id: String) {
        viewModelScope.launch {
            when (transfers.discard(id)) {
                TransferDiscard.KEPT -> _networkNotice.value = str(R.string.transfer_discard_kept)
                TransferDiscard.FAILED -> _networkNotice.value = str(R.string.transfer_discard_failed)
                TransferDiscard.DELETED, TransferDiscard.UNCHANGED -> Unit
            }
        }
    }
    internal suspend fun transferFileName(task: TransferTask): String? = transfers.fileName(task)
    fun clearFinishedTransfers() = transfers.clearFinished()

    /** 把远端路径写进终端输入行（已 shell 转义），省掉在手机上手打长路径。 */
    fun sendToTerminal(sessionId: String, text: String) {
        val ts = sessions.get(sessionId) ?: return
        if (!ts.alive.value || !ts.dataReady.value || ts.tmuxState.value.targetChanged) return
        ts.session.write(text)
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

    fun setTone(id: String) = viewModelScope.launch { settings.setTone(id) }
    fun setListKept(kept: Boolean) = viewModelScope.launch { settings.setListKept(kept) }

    fun setKeyboardMode(m: KeyboardMode) = viewModelScope.launch { settings.setKeyboardMode(m) }

    fun setTmuxScrollSetup(on: Boolean) = viewModelScope.launch { settings.setTmuxScrollSetup(on) }

    fun setConfirmCloseSession(on: Boolean) = viewModelScope.launch { settings.setConfirmCloseSession(on) }
    fun setRemoteCloseAction(action: RemoteCloseAction) = viewModelScope.launch { settings.setRemoteCloseAction(action) }

    fun setAutoTrustNewHostKey(on: Boolean) = viewModelScope.launch { settings.setAutoTrustNewHostKey(on) }

    /** 「提醒通知」（默认打开）；镜像到 TerminalAlerts.enabled 由 MokeApplication 维护。 */
    val terminalAlerts: StateFlow<Boolean> = settings.terminalAlerts
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    fun setTerminalAlerts(on: Boolean) = viewModelScope.launch { settings.setTerminalAlerts(on) }

    fun setKeepScreenOn(on: Boolean) = viewModelScope.launch { settings.setKeepScreenOn(on) }

    fun setBackgroundWakeLock(on: Boolean) = viewModelScope.launch { settings.setBackgroundWakeLock(on) }

    /** 恢复外观默认（配色/字体/字号/行距/字距/光标）。 */
    fun resetAppearanceDefaults() = viewModelScope.launch { settings.resetAppearanceDefaults() }

    fun downloadFont(id: String) {
        val spec = FontCatalog.byId(id)
        if (spec.url == null || fonts.isInstalled(spec)) return
        // Taken before the work moves to another thread, so that a second request finds it.
        val before = _downloadStates.getAndUpdate { if (it[id] is FontInstallState.Downloading) it else it + (id to FontInstallState.Downloading(0f)) }
        if (before[id] is FontInstallState.Downloading) return
        viewModelScope.launch(Dispatchers.IO) {
            // Only the last step counts as a change: the download itself may take as long as it takes.
            val result = fonts.download(spec, { place -> application.changes.ask(false) { place(); true } }) { p ->
                _downloadStates.update { it + (id to FontInstallState.Downloading(p)) }
            }
            _downloadStates.update { m ->
                result.fold(
                    onSuccess = { m - id },   // 装好后移除瞬时态 → 由文件存在推导为「已装」
                    onFailure = { m + (id to FontInstallState.Failed(it.message ?: str(R.string.download_failed))) },
                )
            }
        }
    }

    /** 从系统文件选择器导入本地 TTF/OTF 字体。 */
    fun importFont(uri: android.net.Uri) = change {
        val name = displayNameOf(uri)
        _importing.value = true
        _importError.value = null
        try {
            fonts.importFont(uri).fold(
                onSuccess = { id -> settings.addUserFont(UserFont(id, name)); _importSuccess.value = name },
                onFailure = { _importError.value = it.message ?: str(R.string.import_failed) },
            )
        } finally {
            _importing.value = false
        }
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

    /** For what is written in several steps. */
    private fun change(steps: suspend () -> Unit) = viewModelScope.launch { application.changes.ask(Unit) { steps() } }

    fun deleteFont(id: String) = change {
        fonts.delete(id)
        settings.removeUserFont(id)              // 若是用户字体则移除记录（对内置无副作用）
        _downloadStates.update { it - id }
        // 若被删字体正被使用，回退到默认/无
        if (primaryFontId.value == id) settings.setPrimaryFont(FontCatalog.DEFAULT_ID)
        if (fallbackFontId.value == id) settings.setFallbackFont("")
    }

    // 放在类末尾：init 里要用到上面声明的 settings / appVersion / places，Kotlin 按声明顺序初始化，提前放会 NPE。
    /** Whether the app with the other package name takes over from this one. */
    internal val leaving: StateFlow<Leaving> = application.movedOut.state

    /** See [com.briqt.moke.move.MovedOut.recover]. */
    internal fun recoverIfAlone() = application.recoverIfAlone()

    /** Only the app with the new package name takes anything over, so the other one has nothing to do it with. */
    internal val moving: StateFlow<Mover.State> = if (application.legacy) MutableStateFlow(Mover.State.Idle) else application.mover.state
    internal fun restartMoved() = application.restartApp()

    init {
        if (!application.legacy) application.mover.begin()
        application.kernelHost.networkActions.register(viewModelScope) { id ->
            networks.value.firstOrNull { it.id == id }?.let {
                _networkNotice.value = str(R.string.network_logout_offline, it.name)
            }
        }
        // A page left open when this model goes still gives its root and quota back.
        addCloseable { places.value.values.forEach { it.close() } }
        viewModelScope.launch { application.kernelHost.networkCuts.collect { cuts -> cuts?.let { places.value.values.forEach { files -> files.cut(it) } } } }
        transfers.uploadCompletions.onEach { (hostId, dir) -> places.value.values.forEach { it.uploaded(hostId, dir) } }.launchIn(viewModelScope)
        sessions.sessions.onEach { current ->
            val ids = current.map { it.id }.toSet()
            places.value.keys.filter { place -> place.sessionId.let { it != null && it !in ids } }.forEach(::retireFiles)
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
