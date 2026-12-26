package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.briqt.moke.ui.theme.Tone
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TerminalThemes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal val Context.settingsDataStore: DataStore<Preferences> by recoverablePreferences("moke_settings")

/**
 * Leaves out what only holds for the installation the settings come from: a folder only that one may write to, when it
 * looked for updates and what it found, and the notice of a damaged file it has put aside.
 */
internal fun MutablePreferences.settingsOfThisInstallation() {
    for (name in listOf("download_tree_uri", "latest_seen_tag", "latest_seen_url")) remove(stringPreferencesKey(name))
    remove(androidx.datastore.preferences.core.longPreferencesKey("last_update_check_at"))
    clearStartedOver()
}

/** 用户上传的本地字体记录（文件存于 filesDir/fonts/<id>.ttf）。 */
data class UserFont(val id: String, val name: String)

/** 应用设置持久化：配色方案 + 终端主字体/回退字体。 */
class SettingsStore internal constructor(
    private val fontsRoot: File,
    private val preferencesStore: DataStore<Preferences>,
) {
    constructor(
        context: Context,
        preferencesStore: DataStore<Preferences> = context.settingsDataStore,
    ) : this(context.filesDir, preferencesStore)

    private val colorSchemeKey = stringPreferencesKey("color_scheme_id")
    // 配色随明暗联动：开关 + 浅色模式专用方案（深色模式沿用 colorSchemeKey，保持老数据语义不变）。
    private val lightColorSchemeKey = stringPreferencesKey("color_scheme_id_light")
    private val schemeFollowsThemeKey = booleanPreferencesKey("scheme_follows_theme")
    private val primaryFontKey = stringPreferencesKey("primary_font_id")
    private val fallbackFontKey = stringPreferencesKey("fallback_font_id")
    private val fontSizeKeyInt = intPreferencesKey("font_size_sp")     // 旧键（Int），仅用于迁移读取
    private val fontSizeKey = floatPreferencesKey("font_size_sp_f")    // 新键（Float，支持 0.5 步进）
    private val cursorStyleKey = intPreferencesKey("cursor_style")
    private val cursorBlinkKey = booleanPreferencesKey("cursor_blink")
    // 连接页：固定按项目分组（不再有维度选择），仅持久化「分组顺序」与「已折叠的分组」。
    private val hostGroupOrderKey = stringPreferencesKey("host_group_order")
    private val hostCollapsedGroupsKey = stringPreferencesKey("host_collapsed_groups")
    // 会话页：仍是分组 / 排序两个正交维度。
    private val sessionGroupByKey = stringPreferencesKey("session_group_by")
    private val sessionSortByKey = stringPreferencesKey("session_sort_by")
    private val lineSpacingKey = floatPreferencesKey("line_spacing_mul")
    private val letterSpacingKey = floatPreferencesKey("letter_spacing_mul")
    private val userFontsKey = stringPreferencesKey("user_fonts")
    private val extraKeysVisibleKey = booleanPreferencesKey("extra_keys_visible")
    // 底部两排可换的 6+6 格，见 ExtraKeyLayout。空 = 默认。
    private val extraKeysLayoutKey = stringPreferencesKey("extra_keys_layout")
    // 外观（应用层，与终端配色相互独立）：明暗模式 + 是否取系统壁纸动态色（Android 12+）。
    private val themeModeKey = stringPreferencesKey("theme_mode")
    private val toneKey = stringPreferencesKey("tone")
    // Read where no tone was chosen yet, and kept up to date for a backup that goes to an older version.
    private val dynamicColorKey = booleanPreferencesKey("dynamic_color")
    // Whether the list stays open beside a terminal in a wide window. Not part of a backup: it is about this device.
    private val listKeptKey = booleanPreferencesKey("list_kept")
    // 终端软键盘模式（厂商安全键盘/中文输入的逃生口，见 KeyboardMode）。
    private val keyboardModeKey = stringPreferencesKey("keyboard_mode")
    // 旧全局滑动值仍可解码，但终端不再应用；每个连接从自动开始。
    private val scrollModeKey = stringPreferencesKey("scroll_mode")
    // 为已确认的 tmux 会话设置鼠标支持，并有限修正已知旧滚轮规则。
    private val tmuxScrollSetupKey = booleanPreferencesKey("tmux_scroll_setup")
    // 关闭会话前二次确认（误触保护）。
    private val confirmCloseKey = booleanPreferencesKey("confirm_close_session")
    // Default action when closing a session attached to a remote tmux session.
    private val remoteCloseActionKey = stringPreferencesKey("remote_close_action")
    // 终端页是否保持屏幕常亮（看长任务输出方便，但耗电）。
    private val keepScreenOnKey = booleanPreferencesKey("keep_screen_on")
    // 退到后台后是否持有唤醒锁（及 Android 11–13 的高性能 Wi-Fi 锁）。
    private val backgroundWakeLockKey = booleanPreferencesKey("background_wake_lock")
    // 首次连接一台新主机时，是否直接信任它的主机密钥（不弹确认）。
    private val autoTrustNewHostKeyKey = booleanPreferencesKey("auto_trust_new_host_key")
    private val terminalAlertsKey = booleanPreferencesKey("terminal_alerts")
    // 静默检查更新：上次检查时间戳 + 已知的最新版本 tag 与其发布页地址（用于跨启动保留"有更新"小圆点与跳转目标）。
    private val lastUpdateCheckKey = androidx.datastore.preferences.core.longPreferencesKey("last_update_check_at")
    private val latestSeenTagKey = stringPreferencesKey("latest_seen_tag")
    private val latestSeenUrlKey = stringPreferencesKey("latest_seen_url")
    // 检查更新时是否把预发布版（rc）算进来。
    private val includePrereleaseKey = booleanPreferencesKey("include_prerelease")
    // 下载目录（SAF 目录树 URI，已持久化读写授权）；空=还没选过，首次下载时问一次。
    private val downloadTreeKey = stringPreferencesKey("download_tree_uri")
    // 文件页：是否显示隐藏文件 + 排序方式。
    private val filesShowHiddenKey = booleanPreferencesKey("files_show_hidden")
    private val filesSortKey = stringPreferencesKey("files_sort")

    companion object {
        // 字号（sp）：默认 11，0.5 步进；范围 8–24（上限收窄，24sp 在手机上已很大，避免滑轨大半落在不可用大字号）。
        const val DEFAULT_FONT_SIZE_SP = 11.5f
        const val MIN_FONT_SIZE_SP = 8f
        const val MAX_FONT_SIZE_SP = 24f
        const val FONT_SIZE_STEP = 0.5f
        // 行距/字间距：1.0=默认；范围绕 1.0 对称（0.7–1.3），默认落在滑轨正中；以 0.1 步进微调。
        const val DEFAULT_SPACING = 1.0f
        const val MIN_SPACING = 0.7f
        const val MAX_SPACING = 1.3f
        // 空回退沿用系统字体；主字体默认值由 FontCatalog.DEFAULT_ID 定义。
        const val DEFAULT_FALLBACK_FONT_ID = ""
        const val DEFAULT_BACKGROUND_WAKE_LOCK = true
        val DEFAULT_SESSION_GROUP_BY = GroupBy.HOST

        /** 把任意字号规整到 0.5 网格并夹到范围内（避免浮点漂移）。 */
        fun snapFontSize(v: Float): Float =
            (Math.round(v / FONT_SIZE_STEP) * FONT_SIZE_STEP).coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)

        /** 保留当前支持的间距；旧越界值、缺失及非有限值读取为默认，不改写存储。 */
        fun sanitizeSpacing(v: Float?): Float =
            if (v != null && v in MIN_SPACING..MAX_SPACING) v else DEFAULT_SPACING
    }

    private val safeData: Flow<Preferences> = preferencesStore.data.catch { e ->
        if (e is IOException) emit(emptyPreferences()) else throw e
    }

    /** 设置文件损坏后回到了默认值，用户还没有确认。 */
    val startedOver: Flow<Boolean> = safeData.map { it.startedOver }

    /** 没写成（如空间不足）返回 false，提示还在，可以再确认。 */
    suspend fun confirmStartedOver(): Boolean = try {
        preferencesStore.edit { it.clearStartedOver() }
        true
    } catch (_: IOException) {
        false
    }

    /** 终端配色（关闭联动时的唯一选择；开启联动后作为「深色模式用」那一套）。 */
    val colorSchemeId: Flow<String> = safeData.map { prefs ->
        prefs[colorSchemeKey] ?: TerminalThemes.DEFAULT_ID
    }

    /** 浅色模式专用终端配色（仅在联动开启时生效）。 */
    val lightColorSchemeId: Flow<String> = safeData.map { prefs ->
        prefs[lightColorSchemeKey] ?: TerminalThemes.DEFAULT_LIGHT_ID
    }

    /** 终端配色是否随应用明暗自动切换（默认关，老用户行为不变）。 */
    val schemeFollowsTheme: Flow<Boolean> = safeData.map { prefs ->
        // 默认联动：界面跟随系统明暗，终端也跟着走（手机浅色进来就是浅色终端）。用户显式关过的保留 false。
        prefs[schemeFollowsThemeKey] ?: true
    }

    private fun localFontExists(id: String): Boolean = File(fontsRoot, "fonts/$id.ttf").isFile

    /** 主字体 id；失效旧选择在迁移完成前也只暴露应用默认值。 */
    val primaryFontId: Flow<String> = safeData.map { prefs ->
        FontCatalog.primaryId(prefs[primaryFontKey], ::localFontExists)
    }

    /** 空串表示系统回退；不存在的旧字体不能继续显示为有效选择。 */
    val fallbackFontId: Flow<String> = safeData.map { prefs ->
        FontCatalog.fallbackId(prefs[fallbackFontKey], ::localFontExists)
    }

    private fun normalizeFonts(prefs: MutablePreferences) {
        prefs[primaryFontKey]?.let { stored ->
            val effective = FontCatalog.primaryId(stored, ::localFontExists)
            if (stored != effective) prefs[primaryFontKey] = effective
        }
        prefs[fallbackFontKey]?.let { stored ->
            val effective = FontCatalog.fallbackId(stored, ::localFontExists)
            if (stored != effective) prefs[fallbackFontKey] = effective
        }
    }

    /** 只修正失效的显式字体选择，不触碰本地文件、其他偏好或尚未设置的默认键。 */
    suspend fun repairUnavailableFontSelections(): Preferences = try {
        preferencesStore.edit(::normalizeFonts)
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        emptyPreferences()
    }

    /** 终端字号（sp，Float 支持 0.5 步进）。新键缺失时迁移旧 Int 键。 */
    val fontSizeSp: Flow<Float> = safeData.map { prefs ->
        val v = prefs[fontSizeKey] ?: prefs[fontSizeKeyInt]?.toFloat() ?: DEFAULT_FONT_SIZE_SP
        snapFontSize(v)
    }

    /** 光标样式：0=方块 1=下划线 2=竖线。 */
    val cursorStyle: Flow<Int> = safeData.map { prefs ->
        (prefs[cursorStyleKey] ?: 0).coerceIn(0, 2)
    }

    /** 光标是否闪烁。 */
    val cursorBlink: Flow<Boolean> = safeData.map { prefs ->
        prefs[cursorBlinkKey] ?: false
    }

    /** 终端底部附加键是否显示（默认显示）。 */
    val extraKeysVisible: Flow<Boolean> = safeData.map { prefs ->
        prefs[extraKeysVisibleKey] ?: true
    }

    /** 底部快捷键布局。空字符串表示默认两排。 */
    val extraKeysLayout: Flow<String> = safeData.map { prefs ->
        prefs[extraKeysLayoutKey] ?: ""
    }

    /** 应用明暗主题（默认跟随系统）。 */
    val themeMode: Flow<ThemeMode> = safeData.map { prefs ->
        ThemeMode.fromName(prefs[themeModeKey], ThemeMode.SYSTEM)
    }

    /** 是否使用系统壁纸动态取色（Android 12+ 才生效；默认关，保留墨客品牌色）。 */
    val listKept: Flow<Boolean> = safeData.map { it[listKeptKey] ?: true }

    val tone: Flow<String> = safeData.map { prefs ->
        prefs[toneKey] ?: if (prefs[dynamicColorKey] == true) Tone.WALLPAPER else Tone.INK.id
    }

    /** 终端软键盘模式（默认字符模式，与历史行为一致）。 */
    val keyboardMode: Flow<KeyboardMode> = safeData.map { prefs ->
        KeyboardMode.fromName(prefs[keyboardModeKey], KeyboardMode.SECURE)
    }

    /** 旧记录的读取兼容，不作为当前连接的滑动设置。 */
    val scrollMode: Flow<ScrollMode> = safeData.map { prefs ->
        ScrollMode.fromName(prefs[scrollModeKey], ScrollMode.SMART)
    }

    /** 附加 tmux 后是否下发滚动绑定（默认开；关掉则完全不动远端 tmux 配置）。 */
    val tmuxScrollSetup: Flow<Boolean> = safeData.map { prefs ->
        prefs[tmuxScrollSetupKey] ?: true
    }

    /** 关闭会话前是否二次确认（默认开）。 */
    val confirmCloseSession: Flow<Boolean> = safeData.map { prefs ->
        prefs[confirmCloseKey] ?: true
    }

    /** Action when closing a session attached to a remote tmux session (defaults to asking). */
    val remoteCloseAction: Flow<RemoteCloseAction> = safeData.map { prefs ->
        RemoteCloseAction.fromName(prefs[remoteCloseActionKey], RemoteCloseAction.ASK)
    }

    /** 终端页保持屏幕常亮（默认开——与历史行为一致；关掉更省电）。 */
    val keepScreenOn: Flow<Boolean> = safeData.map { prefs ->
        prefs[keepScreenOnKey] ?: true
    }

    /** 退到后台后持有唤醒锁（默认关；开启会增加耗电）。 */
    val backgroundWakeLock: Flow<Boolean> = safeData.map { prefs ->
        prefs[backgroundWakeLockKey] ?: DEFAULT_BACKGROUND_WAKE_LOCK
    }

    /**
     * 首次连接新主机时是否直接信任其主机密钥（默认**关**=先问一次）。
     *
     * TOFU 的全部安全性都押在"第一次连的是真主机"上：这一刻若被中间人截住，指纹一入库，
     * 后面每次校验都只会确认那把假密钥。所以默认要让用户看一眼指纹再点信任；打开这个开关
     * 就回到静默记录（省事，但首连被劫持不会有任何提示）。
     */
    val autoTrustNewHostKey: Flow<Boolean> = safeData.map { prefs ->
        prefs[autoTrustNewHostKeyKey] ?: false
    }

    /** 上次静默检查更新的时间（毫秒；0=从未）。 */
    val lastUpdateCheckAt: Flow<Long> = safeData.map { prefs ->
        prefs[lastUpdateCheckKey] ?: 0L
    }

    /** 静默检查发现的最新版本 tag（空=无新版；跨启动保留，用于小圆点）。 */
    val latestSeenTag: Flow<String> = safeData.map { prefs ->
        prefs[latestSeenTagKey] ?: ""
    }

    /** 与 latestSeenTag 配对的发布页地址（rc 指向 rc 页，正式版指向正式版页；空=无记录）。 */
    val latestSeenUrl: Flow<String> = safeData.map { prefs ->
        prefs[latestSeenUrlKey] ?: ""
    }

    /** 是否把预发布版算进"有更新"（默认关：正式用户不该被 rc 打扰）。 */
    val includePrerelease: Flow<Boolean> = safeData.map { prefs ->
        prefs[includePrereleaseKey] ?: false
    }

    /** 下载目录（SAF 目录树 URI 字符串；空=未选）。 */
    val downloadTreeUri: Flow<String> = safeData.map { prefs ->
        prefs[downloadTreeKey] ?: ""
    }

    val filesShowHidden: Flow<Boolean> = safeData.map { prefs ->
        prefs[filesShowHiddenKey] ?: false
    }

    val filesSort: Flow<FilesSort> = safeData.map { prefs ->
        runCatching { FilesSort.valueOf(prefs[filesSortKey] ?: FilesSort.NAME.name) }
            .getOrDefault(FilesSort.NAME)
    }

    suspend fun setDownloadTreeUri(uri: String) {
        preferencesStore.edit { it[downloadTreeKey] = uri }
    }

    suspend fun setFilesShowHidden(on: Boolean) {
        preferencesStore.edit { it[filesShowHiddenKey] = on }
    }

    suspend fun setFilesSort(s: FilesSort) {
        preferencesStore.edit { it[filesSortKey] = s.name }
    }

    /** 连接页分组显示顺序（组名列表；空=按主机首次出现序）。 */
    val hostGroupOrder: Flow<List<String>> = safeData.map { prefs ->
        decodeStringList(prefs[hostGroupOrderKey])
    }
    /** 连接页已折叠的分组（组名集合）。 */
    val hostCollapsedGroups: Flow<Set<String>> = safeData.map { prefs ->
        decodeStringList(prefs[hostCollapsedGroupsKey]).toSet()
    }
    /** Session list grouping mode (defaults to grouping by host). */
    val sessionGroupBy: Flow<GroupBy> = safeData.map { prefs ->
        GroupBy.fromName(prefs[sessionGroupByKey], DEFAULT_SESSION_GROUP_BY)
    }
    /** 会话页排序维度（默认按创建时间）。 */
    val sessionSortBy: Flow<SortBy> = safeData.map { prefs ->
        SortBy.fromName(prefs[sessionSortByKey], SortBy.CREATED)
    }

    /** 行距倍数（1.0=字体自然行距）。 */
    val lineSpacing: Flow<Float> = safeData.map { prefs ->
        sanitizeSpacing(prefs[lineSpacingKey])
    }

    /** 字间距倍数（1.0=正常）。 */
    val letterSpacing: Flow<Float> = safeData.map { prefs ->
        sanitizeSpacing(prefs[letterSpacingKey])
    }

    suspend fun setColorScheme(id: String) {
        preferencesStore.edit { it[colorSchemeKey] = id }
    }

    suspend fun setLightColorScheme(id: String) {
        preferencesStore.edit { it[lightColorSchemeKey] = id }
    }

    suspend fun setSchemeFollowsTheme(on: Boolean) {
        preferencesStore.edit { it[schemeFollowsThemeKey] = on }
    }

    suspend fun setPrimaryFont(id: String) {
        preferencesStore.edit { it[primaryFontKey] = id }
    }

    suspend fun setFallbackFont(id: String) {
        preferencesStore.edit { it[fallbackFontKey] = id }
    }

    suspend fun setFontSize(sp: Float) {
        preferencesStore.edit { it[fontSizeKey] = snapFontSize(sp) }
    }

    suspend fun setCursorStyle(style: Int) {
        preferencesStore.edit { it[cursorStyleKey] = style.coerceIn(0, 2) }
    }

    suspend fun setCursorBlink(blink: Boolean) {
        preferencesStore.edit { it[cursorBlinkKey] = blink }
    }

    suspend fun setSessionGroupBy(g: GroupBy) {
        preferencesStore.edit { it[sessionGroupByKey] = g.name }
    }
    suspend fun setSessionSortBy(s: SortBy) {
        preferencesStore.edit { it[sessionSortByKey] = s.name }
    }

    suspend fun setLineSpacing(v: Float) {
        preferencesStore.edit { it[lineSpacingKey] = v.coerceIn(MIN_SPACING, MAX_SPACING) }
    }

    suspend fun setLetterSpacing(v: Float) {
        preferencesStore.edit { it[letterSpacingKey] = v.coerceIn(MIN_SPACING, MAX_SPACING) }
    }

    suspend fun setExtraKeysVisible(visible: Boolean) {
        preferencesStore.edit { it[extraKeysVisibleKey] = visible }
    }

    suspend fun setExtraKeysLayout(layout: String) {
        preferencesStore.edit { it[extraKeysLayoutKey] = layout }
    }

    suspend fun setThemeMode(m: ThemeMode) {
        preferencesStore.edit { it[themeModeKey] = m.name }
    }

    suspend fun setListKept(kept: Boolean) {
        preferencesStore.edit { it[listKeptKey] = kept }
    }

    suspend fun setTone(id: String) {
        preferencesStore.edit {
            it[toneKey] = id
            it[dynamicColorKey] = id == Tone.WALLPAPER
        }
    }

    suspend fun setKeyboardMode(m: KeyboardMode) {
        preferencesStore.edit { it[keyboardModeKey] = m.name }
    }

    suspend fun setTmuxScrollSetup(on: Boolean) {
        preferencesStore.edit { it[tmuxScrollSetupKey] = on }
    }

    suspend fun setConfirmCloseSession(on: Boolean) {
        preferencesStore.edit { it[confirmCloseKey] = on }
    }

    suspend fun setRemoteCloseAction(action: RemoteCloseAction) {
        preferencesStore.edit { it[remoteCloseActionKey] = action.name }
    }

    suspend fun setKeepScreenOn(on: Boolean) {
        preferencesStore.edit { it[keepScreenOnKey] = on }
    }

    suspend fun setBackgroundWakeLock(on: Boolean) {
        preferencesStore.edit { it[backgroundWakeLockKey] = on }
    }

    suspend fun setAutoTrustNewHostKey(on: Boolean) {
        preferencesStore.edit { it[autoTrustNewHostKeyKey] = on }
    }

    /** Notifications for sessions that want the user. On until turned off. */
    val terminalAlerts: Flow<Boolean> = safeData.map { prefs -> prefs[terminalAlertsKey] ?: true }

    suspend fun setTerminalAlerts(on: Boolean) {
        preferencesStore.edit { it[terminalAlertsKey] = on }
    }

    /** 记录一次静默检查的结果（[tag] 为空表示已是最新）。 */
    /**
     * 切换"包含预发布"时**一并清掉已记住的 tag 与检查节流**：否则关掉开关后，小圆点还会继续
     * 替一个用户已经不想要的 rc 版本亮着，而 6 小时节流内又不会重查来纠正它。
     */
    suspend fun setIncludePrerelease(enabled: Boolean) {
        preferencesStore.edit {
            it[includePrereleaseKey] = enabled
            it[latestSeenTagKey] = ""
            it[latestSeenUrlKey] = ""
            it[lastUpdateCheckKey] = 0L
        }
    }

    suspend fun recordUpdateCheck(at: Long, tag: String, url: String = "") {
        preferencesStore.edit {
            it[lastUpdateCheckKey] = at
            it[latestSeenTagKey] = tag
            it[latestSeenUrlKey] = url
        }
    }

    /** 恢复外观默认：配色 / 主字体 / 回退字体 / 字号 / 行距 / 字间距 / 光标（单次事务）。 */
    suspend fun resetAppearanceDefaults() {
        preferencesStore.edit { prefs ->
            prefs[colorSchemeKey] = TerminalThemes.DEFAULT_ID
            prefs[lightColorSchemeKey] = TerminalThemes.DEFAULT_LIGHT_ID
            prefs[schemeFollowsThemeKey] = true
            prefs[primaryFontKey] = FontCatalog.DEFAULT_ID
            prefs[fallbackFontKey] = DEFAULT_FALLBACK_FONT_ID
            prefs[fontSizeKey] = DEFAULT_FONT_SIZE_SP
            prefs[lineSpacingKey] = DEFAULT_SPACING
            prefs[letterSpacingKey] = DEFAULT_SPACING
            prefs[cursorStyleKey] = 0
            prefs[cursorBlinkKey] = false
        }
    }

    /*
     * 可随同步备份走的偏好：白名单，按类型分开列。以后新增的键默认**不**同步，必须在这里显式归类，
     * 防止设备专属状态（下载目录授权、更新检查记录、导入字体清单、迁移标记、已废弃的滚动键）被误带走。
     */
    private val syncableStrings = listOf(colorSchemeKey, lightColorSchemeKey, primaryFontKey, fallbackFontKey,
        sessionGroupByKey, sessionSortByKey, extraKeysLayoutKey, themeModeKey, toneKey, keyboardModeKey,
        remoteCloseActionKey, filesSortKey)
    private val syncableBooleans = listOf(schemeFollowsThemeKey, cursorBlinkKey, extraKeysVisibleKey, dynamicColorKey,
        tmuxScrollSetupKey, confirmCloseKey, keepScreenOnKey, backgroundWakeLockKey, autoTrustNewHostKeyKey, terminalAlertsKey,
        includePrereleaseKey, filesShowHiddenKey)
    private val syncableFloats = listOf(fontSizeKey, lineSpacingKey, letterSpacingKey)
    private val syncableInts = listOf(fontSizeKeyInt, cursorStyleKey)

    /** 本机已设置过的可同步偏好（没设过的不导出，恢复时据此回到默认）。 */
    suspend fun exportSyncable(): Map<String, com.briqt.moke.sync.PrefValue> {
        return syncable(safeData.first())
    }

    internal suspend fun exportChecked() = syncable(preferencesStore.data.first())

    private fun syncable(prefs: Preferences): Map<String, com.briqt.moke.sync.PrefValue> {
        val out = mutableMapOf<String, com.briqt.moke.sync.PrefValue>()
        syncableStrings.forEach { k -> prefs[k]?.let { out[k.name] = com.briqt.moke.sync.PrefValue.S(it) } }
        syncableBooleans.forEach { k -> prefs[k]?.let { out[k.name] = com.briqt.moke.sync.PrefValue.B(it) } }
        syncableFloats.forEach { k -> prefs[k]?.let { out[k.name] = com.briqt.moke.sync.PrefValue.F(it) } }
        syncableInts.forEach { k -> prefs[k]?.let { out[k.name] = com.briqt.moke.sync.PrefValue.I(it) } }
        return out
    }

    /**
     * 按备份恢复偏好（单次事务）：文件里有的写入；文件里没有的（来源设备没设过）移除，回到默认；
     * 类型对不上的视为损坏，保留本机值。字体选择指向本机不存在的字体时在同一事务内修正。
     */
    suspend fun importSyncable(values: Map<String, com.briqt.moke.sync.PrefValue>) {
        importChecked(values, null)
    }

    internal suspend fun importChecked(
        values: Map<String, com.briqt.moke.sync.PrefValue>,
        expected: Map<String, com.briqt.moke.sync.PrefValue>?,
    ): Map<String, com.briqt.moke.sync.PrefValue>? {
        var accepted = false
        val committed = preferencesStore.edit { prefs ->
            if (expected != null && syncable(prefs) != expected) return@edit
            accepted = true
            val prereleaseBefore = prefs[includePrereleaseKey]
            syncableStrings.forEach { k ->
                when (val v = values[k.name]) {
                    null -> prefs.remove(k)
                    is com.briqt.moke.sync.PrefValue.S -> prefs[k] = v.v
                    else -> Unit
                }
            }
            syncableBooleans.forEach { k ->
                when (val v = values[k.name]) {
                    null -> prefs.remove(k)
                    is com.briqt.moke.sync.PrefValue.B -> prefs[k] = v.v
                    else -> Unit
                }
            }
            syncableFloats.forEach { k ->
                when (val v = values[k.name]) {
                    null -> prefs.remove(k)
                    is com.briqt.moke.sync.PrefValue.F -> if (v.v.isFinite()) prefs[k] = v.v
                    else -> Unit
                }
            }
            syncableInts.forEach { k ->
                when (val v = values[k.name]) {
                    null -> prefs.remove(k)
                    is com.briqt.moke.sync.PrefValue.I -> prefs[k] = v.v
                    else -> Unit
                }
            }
            prefs[fontSizeKey]?.let { prefs[fontSizeKey] = snapFontSize(it) }
            // 与 setIncludePrerelease 相同：口径变了就清掉已记住的版本与节流。
            if (prefs[includePrereleaseKey] != prereleaseBefore) {
                prefs[latestSeenTagKey] = ""
                prefs[latestSeenUrlKey] = ""
                prefs[lastUpdateCheckKey] = 0L
            }
            normalizeFonts(prefs)
        }
        return if (accepted) syncable(committed) else null
    }

    /** 用户上传字体清单。 */
    val userFonts: Flow<List<UserFont>> = safeData.map { prefs ->
        parseUserFonts(prefs[userFontsKey])
    }

    suspend fun addUserFont(font: UserFont) {
        preferencesStore.edit { prefs ->
            val list = parseUserFonts(prefs[userFontsKey]).toMutableList()
            if (list.none { it.id == font.id }) list.add(font)
            prefs[userFontsKey] = encodeUserFonts(list)
        }
    }

    suspend fun removeUserFont(id: String) {
        preferencesStore.edit { prefs ->
            prefs[userFontsKey] = encodeUserFonts(parseUserFonts(prefs[userFontsKey]).filterNot { it.id == id })
        }
    }

    private fun parseUserFonts(s: String?): List<UserFont> {
        if (s.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                UserFont(o.getString("id"), o.getString("name"))
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeUserFonts(list: List<UserFont>): String {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
        return arr.toString()
    }

    /** 字符串列表 JSON 解码（分组顺序 / 折叠集合用）。 */
    private fun decodeStringList(s: String?): List<String> {
        if (s.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).map { arr.getString(it) }
        }.getOrDefault(emptyList())
    }
}
