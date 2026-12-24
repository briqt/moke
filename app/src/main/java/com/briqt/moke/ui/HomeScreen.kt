package com.briqt.moke.ui

import androidx.compose.foundation.layout.heightIn

import android.app.Activity
import android.os.Build
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.WideNavigationRail
import androidx.compose.material3.WideNavigationRailDefaults
import androidx.compose.material3.WideNavigationRailItem
import androidx.compose.material3.WideNavigationRailItemDefaults
import androidx.compose.material3.WideNavigationRailValue
import androidx.compose.material3.rememberWideNavigationRailState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.PaddingValues
import com.briqt.moke.LocaleManager
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.projectHosts
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.KeySummary
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.ListState
import com.briqt.moke.data.usesKeyStore
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.ThemeMode
import com.briqt.moke.data.SortBy
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.update.UpdateInfo

/**
 * 主界面：通过底部导航或侧边导航在「连接 · 会话 · 设置」三分区间点击切换。
 * 终端本体是独立全屏页（不带底栏），由 MokeApp 在此之上导航打开。会话对象常驻 ViewModel，切分区不销毁。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    hosts: List<HostSummary>,
    /** 存量凭据解不开（Keystore 密钥失效）：连接页要说明原因，而不是显示成空列表。 */
    credentialsUnreadable: Boolean,
    sessions: List<TermSession>,
    hostGroupOrder: List<String>,
    hostCollapsedGroups: Set<String>,
    onReorderHostGroups: (List<String>) -> Unit,
    onToggleHostGroupCollapse: (String) -> Unit,
    sessionGroupBy: GroupBy,
    sessionSortBy: SortBy,
    onSessionGroupBy: (GroupBy) -> Unit,
    onSessionSortBy: (SortBy) -> Unit,
    sessionGroupOrder: List<String>,
    sessionCollapsedGroups: Set<String>,
    onReorderSessionGroups: (List<String>) -> Unit,
    onToggleSessionGroupCollapse: (String) -> Unit,
    onAddHost: () -> Unit,
    onEditHost: (HostSummary) -> Unit,
    onOpenHostFiles: (HostSummary) -> Unit,
    onDuplicateHost: (HostSummary) -> Unit,
    onDeleteHost: (HostSummary) -> Unit,
    onConnectHost: (HostSummary) -> Unit,
    onReorderHosts: (List<HostSummary>) -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenSessionFiles: (TermSession) -> Unit = {},
    onCloseSession: (String) -> Unit,
    onCloseEndedSessions: () -> Unit,
    onDuplicateSession: (String) -> Unit,
    onReorderSessions: (List<String>) -> Unit,
    keyboardMode: KeyboardMode,
    confirmClose: Boolean,
    updateInfo: UpdateInfo?,
    onOpenAppearance: () -> Unit,
    onOpenTerminalSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    networks: List<NetworkSummary> = emptyList(),
    networkLive: MokeViewModel.NetworkLive = MokeViewModel.NetworkLive(),
    onOpenNetworks: () -> Unit = {},
    keys: List<KeySummary> = emptyList(),
    keyState: ListState<KeySummary> = ListState.Ready(keys),
    onOpenKeys: () -> Unit = {},
    onOpenSync: () -> Unit = {},
    syncSubtitle: String = "",
    settingsStartedOver: Boolean = false,
    onConfirmStartedOver: () -> Unit = {},
    /** 点主机连接前的本地检查（已删除的网络/跳板机、从没登录的 tailnet），见 [MokeViewModel.preflight]；第二个参数是「重试」。 */
    preflight: suspend (HostSummary, Boolean) -> MokeViewModel.Preflight = { _, _ -> MokeViewModel.Preflight.Ok },
    onLoginNetwork: (NetworkSummary) -> Unit = {},
    hostsState: ListState<HostSummary> = if (credentialsUnreadable) ListState.Unreadable else ListState.Ready(hosts),
    networkState: ListState<NetworkSummary> = ListState.Ready(networks),
    onRetryReads: () -> Unit = {},
    onEndTmux: suspend (String, TmuxSelection) -> Boolean = { _, _ -> false },
    onTmuxRefresh: (String) -> Unit = {},
    onRecover: (HostSummary, NetworkRecovery) -> Unit = { host, recovery ->
        when (recovery.kind) {
            RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> recovery.network?.let(onLoginNetwork)
            RecoveryKind.EDIT_HOST -> onEditHost(recovery.targetHostId?.let { id -> hosts.firstOrNull { it.id == id } } ?: host)
            RecoveryKind.RETRY -> onRetryReads()
            RecoveryKind.USE_SSH -> Unit
        }
    },
) {
    val currentPreflight by rememberUpdatedState(preflight)
    val currentConnect by rememberUpdatedState(onConnectHost)
    val preflightScope = rememberCoroutineScope()
    val connector = remember(preflightScope) {
        HostConnector(preflightScope, { host, again -> currentPreflight(host, again) }) { currentConnect(it) }
    }
    val connect: (HostSummary) -> Unit = { connector.open(it) }
    // 检查和提示只属于发起点击的这次「连接」页：离开就作废，切回来也不重放。
    val switchTab: (HomeTab) -> Unit = { connector.cancel(); onTab(it) }
    LaunchedEffect(tab) { if (tab != HomeTab.Connections) connector.cancel() }
    // Capture the actual current client/session at the request, not a later title or selection.
    val closeResources = LocalResources.current
    var pendingClose by remember { mutableStateOf<Pair<String, SessionCloseTarget>?>(null) }
    val closeRequest: (String) -> Unit = { id ->
        sessions.firstOrNull { it.id == id }?.let { session ->
            val state = session.tmuxState.value
            val observeCurrent = observesCurrentTmux(session.usesMosh,
                session.host.persistence == SessionPersistence.TMUX, session.tmuxIntent)
            if (requiresSessionCloseChoice(state, confirmClose, observeCurrent, session.alive.value)) {
                val viaJump = session.jumpHost?.let { closeResources.getString(R.string.tmux_via_jump, it.displayName) }.orEmpty()
                val label = tmuxTargetLabel(session.protocol, session.host.username, session.host.host, session.host.port, viaJump)
                pendingClose = id to freezeSessionCloseTarget(state, session.displayTitle.value, label, observeCurrent)
            } else onCloseSession(id)
        }
    }
    // 删除主机无法恢复：一律二次确认（危险操作不走"撤销"），连带删掉的东西见 [removedWithHost]。
    var pendingDeleteHost by remember { mutableStateOf<HostSummary?>(null) }
    val showAddHostFab = tab == HomeTab.Connections && hostsState is ListState.Ready
    var addHostFabTop by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(showAddHostFab) {
        if (!showAddHostFab) addHostFabTop = null
    }

    if (tab == HomeTab.Sessions) {
        sessions.forEach { session ->
            key(session.id) {
                TmuxVisibility(session, unknown = pendingClose?.let { it.first == session.id && it.second.unknown } == true)
            }
        }
    }

    // 已结束会话数：驱动会话页顶栏的「清理已结束」图标（按会话 id 收集，列表增减不打乱状态槽位）。
    val endedCount = sessions.map { s -> key(s.id) { s.alive.collectAsState().value } }.count { !it }
    var confirmClearEnded by remember { mutableStateOf(false) }

    // 三维自适应导航：窄屏用矮底栏；平板竖屏/手机横屏用顶置折叠侧栏；大屏横屏展开侧栏。
    val windowSpec = rememberWindowAdaptiveSpec()
    val useRail = windowSpec.homeNavMode != HomeNavMode.Bottom
    val targetRailValue = if (windowSpec.homeNavMode == HomeNavMode.ExpandedRail) {
        WideNavigationRailValue.Expanded
    } else {
        WideNavigationRailValue.Collapsed
    }
    val railState = rememberWideNavigationRailState(initialValue = targetRailValue)
    LaunchedEffect(targetRailValue) {
        railState.snapTo(targetRailValue)
    }
    val navTabs = listOf(
        NavSpec(HomeTab.Connections, Icons.Filled.Dns, stringResource(R.string.nav_connections)),
        NavSpec(HomeTab.Sessions, Icons.Filled.Terminal, stringResource(R.string.nav_sessions), sessions.size.takeIf { it > 0 }),
        // 有新版时给「设置」tab 点一方朱砂小印（顺着分组一路指到「关于」）。
        NavSpec(HomeTab.Settings, Icons.Filled.Settings, stringResource(R.string.nav_settings),
            news = updateInfo?.let { stringResource(R.string.update_found, it.tag) }),
    )
    Row(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
    if (useRail) {
        val railExpanded = targetRailValue == WideNavigationRailValue.Expanded
        WideNavigationRail(
            modifier = Modifier.endHairline(),
            state = railState,
            colors = WideNavigationRailDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
        ) {
            navTabs.forEach { spec ->
                WideNavigationRailItem(
                    selected = tab == spec.tab,
                    onClick = { switchTab(spec.tab) },
                    icon = { NavIcon(spec) },
                    modifier = Modifier.describeNews(spec),
                    label = { Text(spec.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    railExpanded = railExpanded,
                    iconPosition = WideNavigationRailItemDefaults.iconPositionFor(railExpanded),
                )
            }
        }
    }
    Scaffold(
        modifier = Modifier.weight(1f).then(
            if (useRail) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier
        ),
        topBar = {
            TopAppBar(
                title = {
                    TopBarTitle(
                        when (tab) {
                            HomeTab.Connections -> stringResource(R.string.app_name)
                            HomeTab.Sessions -> stringResource(R.string.nav_sessions)
                            HomeTab.Settings -> stringResource(R.string.nav_settings)
                        },
                    )
                },
                // 会话页：有已结束会话时出现「清理已结束」图标，多于一个会话时出现 ⋮（分组 / 排序单选）。
                // 连接页固定按项目分组、手动排序，没有可选项，不放按钮。
                actions = {
                    if (tab == HomeTab.Sessions) {
                        if (endedCount > 0) {
                            IconButton(onClick = { confirmClearEnded = true }) {
                                Icon(
                                    Icons.Filled.DeleteSweep,
                                    contentDescription = stringResource(R.string.sessions_clear_ended, endedCount),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (sessions.size > 1) SessionListMenu(
                            groupBy = sessionGroupBy,
                            onGroupBy = onSessionGroupBy,
                            sortBy = sessionSortBy,
                            onSortBy = onSessionSortBy,
                        )
                    }
                },
                // 44dp（与 iOS 导航栏同高）：一行标题加 48dp 触控按钮已够；标题在栏内垂直居中。
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
        bottomBar = {
            // Material 3 的矮版底栏（64dp，标准 80dp 的上下留白对三个入口是浪费）；仍是官方组件与选中药丸。
            if (!useRail) androidx.compose.material3.ShortNavigationBar(
                modifier = Modifier.topHairline(),
                containerColor = MaterialTheme.colorScheme.background,
            ) {
                navTabs.forEach { spec ->
                    androidx.compose.material3.ShortNavigationBarItem(
                        selected = tab == spec.tab,
                        onClick = { switchTab(spec.tab) },
                        icon = { NavIcon(spec) },
                        modifier = Modifier.describeNews(spec),
                        label = { Text(spec.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        },
        floatingActionButton = {
            if (showAddHostFab) {
                // 一屏唯一的实心按钮：墨色反白，不用阴影。
                FloatingActionButton(
                    onClick = onAddHost,
                    modifier = Modifier.onGloballyPositioned { addHostFabTop = it.boundsInRoot().top },
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.add_host))
                }
            }
        },
    ) { padding ->
        Crossfade(
            targetState = tab,
            animationSpec = tween(150),
            modifier = Modifier.fillMaxSize(),
            label = "homeTab",
        ) { currentTab ->
            when (currentTab) {
                HomeTab.Connections -> ConnectionsContent(padding, (hostsState as? ListState.Ready)?.items ?: hosts, hostGroupOrder, hostCollapsedGroups, onToggleHostGroupCollapse, onReorderHostGroups, onReorderHosts, onEditHost, onOpenHostFiles, onDuplicateHost, { pendingDeleteHost = it }, connect, networks, networkLive, hostsState, networkState, keys, keyState, onRetryReads, addHostFabTop.takeIf { showAddHostFab })
                HomeTab.Sessions -> SessionsContent(padding, sessions, sessionGroupBy, sessionSortBy, onSessionSortBy, sessionGroupOrder, sessionCollapsedGroups, onToggleSessionGroupCollapse, onReorderSessionGroups, onOpenSession, onOpenSessionFiles, closeRequest, onDuplicateSession, onReorderSessions)
                HomeTab.Settings -> SettingsMenuContent(
                    padding, keyboardMode, updateInfo, onOpenAppearance, onOpenTerminalSettings, onOpenAbout,
                    networks, networkLive, onOpenNetworks, networkState, keys, keyState, onOpenKeys, onOpenSync, syncSubtitle,
                    settingsStartedOver, onConfirmStartedOver,
                )
            }
        }
    }
    }

    if (confirmClearEnded && endedCount > 0) {
        ConfirmDialog(
            title = stringResource(R.string.sessions_clear_ended_title),
            message = pluralStringResource(R.plurals.sessions_clear_ended_confirm, endedCount, endedCount),
            confirmLabel = stringResource(R.string.action_clear),
            destructive = true,
            onConfirm = { confirmClearEnded = false; onCloseEndedSessions() },
            onDismiss = { confirmClearEnded = false },
        )
    }

    pendingDeleteHost?.let { host ->
        val jumpUsers = hosts.count { it.id != host.id && it.jumpHostId == host.id }
        ConfirmDialog(
            title = stringResource(R.string.host_delete_title),
            message = listOfNotNull(
                stringResource(R.string.host_delete_confirm, host.displayName),
                removedWithHost(host).map { stringResource(it) }.takeIf { it.isNotEmpty() }
                    ?.let { stringResource(R.string.host_delete_also, it.joinToString(stringResource(R.string.sync_list_separator))) },
                if (host.usesKeyStore() && host.keyId.isNotBlank()) stringResource(R.string.host_delete_key_kept) else null,
                if (jumpUsers > 0) pluralStringResource(R.plurals.host_delete_jump_users, jumpUsers, jumpUsers) else null,
            ).joinToString("\n"),
            confirmLabel = stringResource(R.string.action_delete),
            destructive = true,
            onConfirm = { pendingDeleteHost = null; onDeleteHost(host) },
            onDismiss = { pendingDeleteHost = null },
        )
    }

    connector.prompt?.let { (host, p) ->
        when (p) {
            is MokeViewModel.Preflight.NeedsLogin -> ConfirmDialog(
                title = stringResource(if (p.expired) R.string.preflight_expired_title else R.string.preflight_login_title, p.network.name),
                message = stringResource(if (p.expired) R.string.preflight_expired_message else R.string.preflight_login_message, p.network.name),
                confirmLabel = stringResource(R.string.action_login),
                onConfirm = { connector.recover(host, NetworkRecovery(RecoveryKind.LOGIN_NETWORK, p.network), onRecover) },
                onDismiss = connector::cancel,
            )
            is MokeViewModel.Preflight.Refused -> ConfirmDialog(
                title = stringResource(R.string.preflight_refused_title),
                message = p.reason,
                confirmLabel = stringResource(p.recovery?.let { recoveryActionLabel(it, host.id) } ?: R.string.action_ok),
                onConfirm = { p.recovery?.let { connector.recover(host, it, onRecover) } ?: connector.cancel() },
                onDismiss = connector::cancel,
            )
            MokeViewModel.Preflight.Ok -> Unit
        }
    }

    pendingClose?.let { (id, target) ->
        sessions.firstOrNull { it.id == id }?.let { session ->
            val state by session.tmuxState.collectAsState()
            val observeCurrent = observesCurrentTmux(session.usesMosh,
                session.host.persistence == SessionPersistence.TMUX, session.tmuxIntent)
            SessionCloseDialog(
                target = target,
                state = sessionClosePresentationState(state, target, observeCurrent),
                onDisconnect = { pendingClose = null; onCloseSession(id) },
                onEnd = { selection -> onEndTmux(id, selection) },
                onDismiss = { pendingClose = null },
                onRefresh = { onTmuxRefresh(id) },
            )
        }
    }
}

/** The logins kept in [host] itself, which go with it. Keys on the SSH keys page stay. */
internal fun removedWithHost(host: HostSummary): List<Int> = buildList {
    if (host.isTelnet) return@buildList
    if (host.hasPassword) add(R.string.host_delete_password)
    if (host.hasInlineKey && host.keyId.isBlank()) add(R.string.host_delete_private_key)
}

private data class NavSpec(val tab: HomeTab, val icon: ImageVector, val label: String, val count: Int? = null,
    /** What the dot on the icon stands for; no dot without it. */
    val news: String? = null)

private fun Modifier.describeNews(spec: NavSpec): Modifier =
    if (spec.news == null) this else semantics { stateDescription = spec.news }

/** The label under the icon names it, so that a screen reader does not say it twice. */
@Composable
private fun NavIcon(spec: NavSpec) {
    // 计数用中性小方块；「有新版」用 M3 官方 6dp 朱砂圆点（宽度须 <= 6dp 以锚定图标右上角外缘）。
    BadgedBox(badge = { if (spec.count != null) CountBadge(spec.count.toString()) else if (spec.news != null) Dot() }) {
        Icon(spec.icon, contentDescription = null, modifier = Modifier.size(24.dp))
    }
}

// ---------- 连接 ----------

@Composable
private fun ConnectionsContent(
    padding: PaddingValues,
    hosts: List<HostSummary>,
    groupOrder: List<String>,
    collapsed: Set<String>,
    onToggleCollapse: (String) -> Unit,
    onReorderGroups: (List<String>) -> Unit,
    onReorderHosts: (List<HostSummary>) -> Unit,
    onEdit: (HostSummary) -> Unit,
    onFiles: (HostSummary) -> Unit,
    onDuplicate: (HostSummary) -> Unit,
    onDelete: (HostSummary) -> Unit,
    onConnect: (HostSummary) -> Unit,
    networks: List<NetworkSummary>,
    networkLive: MokeViewModel.NetworkLive,
    hostsState: ListState<HostSummary>,
    networkState: ListState<NetworkSummary>,
    keys: List<KeySummary>,
    keyState: ListState<KeySummary>,
    onRetryReads: () -> Unit,
    fabTop: Float?,
) {
    // 主机卡片上的路由徽标：选了网络显示网络名；本地就能知道的问题（引用已删除、tailnet 从没登录）用错误色。
    val availableNetworks = (networkState as? ListState.Ready)?.items ?: networks
    val availableKeys = (keyState as? ListState.Ready)?.items ?: keys
    val keysById = remember(availableKeys) { availableKeys.associateBy { it.id } }
    val loadingNetworks = stringResource(R.string.networks_loading)
    val unreadableNetworks = stringResource(R.string.networks_unreadable)
    val unreadableKeys = stringResource(R.string.keys_unreadable)
    val loadingHosts = stringResource(R.string.hosts_loading)
    val unreadableHosts = stringResource(R.string.hosts_unreadable_title)
    val deletedNetwork = stringResource(R.string.badge_network_deleted)
    val deletedJump = stringResource(R.string.badge_jump_deleted)
    val deletedKey = stringResource(R.string.badge_key_deleted)
    val notLoggedIn = stringResource(R.string.net_state_not_logged_in)
    val expiredLabel = stringResource(R.string.net_state_expired)
    val errorColor = MaterialTheme.colorScheme.error
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    val routeBadge: (HostSummary) -> BadgeSpec? = { h ->
        // 有跳板机时第一跳实际走的是跳板机的网络（F2），卡片要标真正在用的那个。
        val jump = hosts.firstOrNull { it.id == h.jumpHostId }
        val effective = if (h.jumpHostId.isNotBlank()) jump else h
        val net = availableNetworks.firstOrNull { it.id == effective?.networkId }
        val hostNeedsKey = h.usesKeyStore()
        val jumpNeedsKey = jump != null && jump.jumpHostId.isBlank() && jump.usesKeyStore()
        when {
            h.jumpHostId.isNotBlank() && hostsState == ListState.Loading -> BadgeSpec(loadingHosts, neutral)
            h.jumpHostId.isNotBlank() && hostsState == ListState.Unreadable -> BadgeSpec(unreadableHosts, errorColor)
            h.jumpHostId.isNotBlank() && (jump == null || jump.isTelnet) -> BadgeSpec(deletedJump, errorColor)
            (jumpNeedsKey || hostNeedsKey) && keyState == ListState.Unreadable -> BadgeSpec(unreadableKeys, errorColor)
            jump != null && jumpNeedsKey && keyState is ListState.Ready && (jump.keyId.isBlank() || keysById[jump.keyId]?.available != true) -> BadgeSpec(deletedKey, errorColor)
            hostNeedsKey && keyState is ListState.Ready && (h.keyId.isBlank() || keysById[h.keyId]?.available != true) -> BadgeSpec(deletedKey, errorColor)
            effective == null || effective.networkId.isBlank() -> null
            networkState == ListState.Loading -> BadgeSpec(loadingNetworks, neutral)
            networkState == ListState.Unreadable -> BadgeSpec(unreadableNetworks, errorColor)
            net == null -> BadgeSpec(deletedNetwork, errorColor)
            net.kind == NetworkKind.TAILSCALE && networkLive.loggedIn[net.id] == false -> BadgeSpec("${net.name} · $notLoggedIn", errorColor)
            net.kind == NetworkKind.TAILSCALE && net.id in networkLive.expired -> BadgeSpec("${net.name} · $expiredLabel", errorColor)
            else -> BadgeSpec(net.name, neutral)
        }
    }
    // 「读不出来」不能伪装成「一台都没有」——那会让用户以为数据没了，
    // 转头新建一条连接就把还在磁盘上的密文覆盖掉（写入已在 HostStore 侧挡住，这里负责说清楚）。
    if (hostsState == ListState.Loading) {
        EmptyState(padding, Icons.Filled.Dns, stringResource(R.string.hosts_loading))
        return
    }
    if (hostsState == ListState.Unreadable) {
        EmptyState(
            padding = padding,
            icon = Icons.Filled.Shield,
            title = stringResource(R.string.hosts_unreadable_title),
            error = true,
            onRetry = onRetryReads,
        )
        return
    }
    if (hosts.isEmpty()) {
        EmptyState(
            padding = padding,
            icon = Icons.Filled.Dns,
            title = stringResource(R.string.empty_hosts_title),
            hint = stringResource(R.string.empty_hosts_hint),
        )
        return
    }
    val projection = remember(hosts, groupOrder) { projectHosts(hosts.map { it.group }, groupOrder) }
    var listBottom by remember { mutableStateOf(0f) }
    val density = LocalDensity.current
    // Root coordinates already account for the bottom bar and consumed Scaffold insets.
    val fabOverlap = fabTop?.let { top ->
        with(density) { (listBottom - top).coerceAtLeast(0f).toDp() }
    } ?: 0.dp
    val listPadding = PaddingValues(top = 4.dp, bottom = 12.dp + fabOverlap)
    // 长按主机后原地松手弹出的菜单（与行尾 ⋮ 同一个）：状态提到列表这层，因为长按由重排列表判定。
    var menuFor by remember { mutableStateOf<String?>(null) }
    val listModifier = Modifier.fillMaxSize().onGloballyPositioned { listBottom = it.boundsInRoot().bottom }

    Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
        if (!projection.grouped) {
            // 一台主机都没设分组 → 退化成无分组头的平铺列表，仍可长按拖动重排。
            ReorderableColumn(
                items = hosts,
                key = { it.id },
                onReorder = onReorderHosts,
                modifier = listModifier,
                contentPadding = PaddingValues(top = 12.dp, bottom = 12.dp + fabOverlap),
                spacing = SegmentGap,
                onItemHold = { menuFor = it.id },
            ) { host, dragging, handle ->
                CenteredItem {
                    HostCard(host, { onConnect(host) }, { onEdit(host) }, { onFiles(host) }, { onDuplicate(host) }, { onDelete(host) }, dragHandle = handle, dragging = dragging, routeBadge = routeBadge(host),
                        menuOpen = menuFor == host.id, onMenu = { menuFor = if (it) host.id else null })
                }
            }
        } else {
            val groups = projection.groups(hosts)
            GroupedReorderableList(
                groups = groups,
                itemKey = { it.id },
                collapsed = collapsed,
                onReorderGroups = onReorderGroups,
                onReorderItems = { groupKey, newItems ->
                    val byId = hosts.associateBy { it.id }
                    val order = projection.dragOrder(hosts.map { it.id }, groupKey, newItems.map { it.id })
                    onReorderHosts(order.map { byId.getValue(it) })
                },
                modifier = listModifier,
                contentPadding = listPadding,
                spacing = SegmentGap,
                onItemHold = { menuFor = it.id },
                header = { group, dragging, handle ->
                    val key = group.key
                    CenteredItem {
                        GroupHeaderRow(
                            name = group.label.ifBlank { stringResource(R.string.ungrouped) },
                            count = group.items.size,
                            collapsed = key in collapsed,
                            onToggle = { onToggleCollapse(key) },
                            dragHandle = handle,
                            dragging = dragging,
                        )
                    }
                },
            ) { host, dragging, handle ->
                // 已按项目分组，分组头展示组名 → 卡片副标题尾部不再重复。
                CenteredItem {
                    HostCard(host, { onConnect(host) }, { onEdit(host) }, { onFiles(host) }, { onDuplicate(host) }, { onDelete(host) }, showGroup = false, dragHandle = handle, dragging = dragging, routeBadge = routeBadge(host),
                        menuOpen = menuFor == host.id, onMenu = { menuFor = if (it) host.id else null })
                }
            }
        }
    }
}

/** 会话页顶栏 ⋮：「分组」「排序」两组单选（当前项打勾），与文件页的 ⋮ 菜单同一形态。 */
@Composable
private fun SessionListMenu(
    groupBy: GroupBy,
    onGroupBy: (GroupBy) -> Unit,
    sortBy: SortBy,
    onSortBy: (SortBy) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more))
        }
        MokeDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuSectionLabel(stringResource(R.string.group_menu_hint))
            listOf(GroupBy.PROJECT, GroupBy.HOST, GroupBy.CONNECTION, GroupBy.NONE).forEach { option ->
                CheckedMenuItem(stringResource(option.labelRes), option == groupBy) { open = false; onGroupBy(option) }
            }
            HorizontalDivider()
            MenuSectionLabel(stringResource(R.string.sort_menu_hint))
            listOf(SortBy.CREATED, SortBy.UPDATED, SortBy.MANUAL).forEach { option ->
                CheckedMenuItem(stringResource(option.labelRes), option == sortBy) { open = false; onSortBy(option) }
            }
        }
    }
}

@Composable
private fun MenuSectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 4.dp),
    )
}

@Composable
private fun CheckedMenuItem(text: String, checked: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text, fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal) },
        onClick = onClick,
        trailingIcon = if (checked) {
            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
        } else null,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .clip(MokeShapes.control)
            .background(
                if (checked) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                else Color.Transparent,
            ),
    )
}

/**
 * 连接页 / 会话页共用的分组头：说明字色的小标题 + 本组条数，行尾是折叠箭头；下面紧跟本组的分段列表。
 * 点一下折叠/展开；长按后拖动调整分组顺序（整行就是拖动区，不另画把手）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GroupHeaderRow(
    name: String,
    count: Int,
    collapsed: Boolean,
    onToggle: () -> Unit,
    dragHandle: Modifier,
    dragging: Boolean,
) {
    Row(
        modifier = Modifier
            .padding(top = 12.dp, bottom = 4.dp)
            .fillMaxWidth()
            .clip(MokeShapes.control)
            .background(if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
            // onLongClick 只用来吞掉长按后的单击（长按交给拖动），否则长按松手会顺带折叠。
            .combinedClickable(onClick = onToggle, onLongClick = {})
            .then(dragHandle)
            .heightIn(min = 36.dp)
            .padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                name,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                count.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
                maxLines = 1,
            )
        }
        Icon(
            if (collapsed) Icons.Filled.KeyboardArrowDown else Icons.Filled.KeyboardArrowUp,
            contentDescription = stringResource(if (collapsed) R.string.group_expand else R.string.group_collapse),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun HostCard(
    host: HostSummary,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onFiles: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    // 是否在副标题尾部展示分组名：按项目分组时分组头已展示、置 false 免重复；平铺/不分组时置 true。
    showGroup: Boolean = true,
    dragHandle: Modifier? = null,
    dragging: Boolean = false,
    /** 经网络时的网络名，或本地可知的路由问题（错误色）。 */
    routeBadge: BadgeSpec? = null,
    /** 主机菜单（行尾 ⋮ 与长按原地松手打开的是同一个）。 */
    menuOpen: Boolean,
    onMenu: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    // 副标题一行说清「怎么连」：地址 · 分组 · 协议（SSH 是默认，不标；标 mosh 或 Telnet）· 网络（本地可知的问题用错误色）。
    val subtitle = androidx.compose.ui.text.buildAnnotatedString {
        if (!host.isTelnet && host.username.isNotBlank()) append("${host.username}@")
        append("${host.host}:${host.port}")
        if (host.group.isNotBlank() && showGroup) append(" · ${host.group}")
        if (host.isTelnet) append(" · Telnet") else if (host.useMosh) append(" · mosh")
        routeBadge?.let { route ->
            append(" · ")
            pushStyle(androidx.compose.ui.text.SpanStyle(color = route.color)); append(route.text); pop()
        }
    }
    ListRow(
        icon = Icons.Filled.Dns,
        title = host.displayName.ifBlank { stringResource(R.string.unnamed) },
        subtitle = subtitle,
        onClick = onConnect,
        onLongClick = { onMenu(true) },
        dragHandle = dragHandle,
        dragging = dragging,
    ) {
            Box {
                IconButton(onClick = { onMenu(true) }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { onMenu(false) }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_edit)) },
                        leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onEdit() },
                    )
                    if (!host.isTelnet) {
                        // 文件：无存活会话也能独立进入；若存在同目标存活会话则默认定位到其当前目录。
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_open)) },
                            leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = { onMenu(false); onFiles() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_duplicate)) },
                        leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onDuplicate() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_copy_command)) },
                        leadingIcon = { Icon(Icons.Filled.Terminal, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            onMenu(false)
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Moke Terminal", host.connectCommand))
                            Toast.makeText(context, resources.getString(R.string.host_copied, host.connectCommand), Toast.LENGTH_SHORT).show()
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onDelete() },
                    )
                }
            }
    }
}

/** 协议徽标：mosh / Telnet 用正文墨色、SSH 用说明字色（不上彩色，彩色只留给状态）。背景块紧贴文字（去字体额外行距，收紧内边距），供连接列表 / 会话列表 / 终端顶栏共用。 */
@Composable
fun ProtocolBadge(mosh: Boolean) = ProtocolBadge(if (mosh) "mosh" else "SSH")

@Composable
fun ProtocolBadge(protocol: String) {
    val emphasized = protocol != "SSH"
    val color = if (emphasized) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(color = color.copy(alpha = MokeDimens.badgeAlpha), shape = MokeShapes.pill) {
        Text(
            protocol,
            color = color,
            fontSize = 10.sp,
            lineHeight = 10.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = MokeMono,
            maxLines = 1,
            // 去掉字体自带上下额外行距，让背景高度≈字形本身（约原 3/5）；水平内边距收窄（约原 4/5）。
            style = LocalTextStyle.current.copy(
                platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                    alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                    trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.Both,
                ),
            ),
            modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp),
        )
    }
}

// ---------- 会话 ----------

@Composable
private fun SessionsContent(
    padding: PaddingValues,
    sessions: List<TermSession>,
    groupBy: GroupBy,
    sortBy: SortBy,
    onSortBy: (SortBy) -> Unit,
    groupOrder: List<String>,
    collapsed: Set<String>,
    onToggleCollapse: (String) -> Unit,
    onReorderGroups: (List<String>) -> Unit,
    onOpen: (String) -> Unit,
    onOpenFiles: (TermSession) -> Unit,
    onClose: (String) -> Unit,
    onDuplicate: (String) -> Unit,
    onReorder: (List<String>) -> Unit,
) {
    if (sessions.isEmpty()) {
        EmptyState(
            padding = padding,
            icon = Icons.Filled.Terminal,
            title = stringResource(R.string.empty_sessions_title),
            hint = stringResource(R.string.empty_sessions_hint),
        )
        return
    }
    val context = LocalContext.current
    // Sample activity on each composition. A session object can outlive many activity updates.
    val rows = sessions.map { ts -> ts.listRow(key(ts.id) { ts.directory.collectAsState().value }) }
    var editingTitleId by remember { mutableStateOf<String?>(null) }
    // 长按会话后原地松手弹出的菜单（与行尾 ⋮ 同一个）：长按由重排列表判定，所以状态放在这层。
    var menuFor by remember { mutableStateOf<String?>(null) }
    // 拖动换位后立即按手动顺序显示，不等排序设置写入后回流（否则会闪回时间顺序一帧）。
    var pendingManual by remember { mutableStateOf(false) }
    LaunchedEffect(sortBy) { pendingManual = false }
    val effectiveSort = if (pendingManual) SortBy.MANUAL else sortBy
    val projection = remember(rows, groupBy, effectiveSort, groupOrder) {
        sessionProjection(rows, groupBy, effectiveSort, groupOrder)
    }
    val groups = projection.groups(sessions)
    val switchedToManual = stringResource(R.string.sessions_sorted_manually)

    // 任何排序下手势都一致：长按后拖动 = 换位。非手动排序时换位即切到「手动」，并以当前所见顺序为准保存。
    fun commitOrder(order: List<String>, visible: List<String>) {
        // A long-press with slight finger jitter ends as a "drag" that moved nothing: not a reorder.
        if (order == visible) return
        onReorder(order)
        if (effectiveSort != SortBy.MANUAL) {
            pendingManual = true
            onSortBy(SortBy.MANUAL)
            Toast.makeText(context, switchedToManual, Toast.LENGTH_SHORT).show()
        }
    }

    val card: @Composable (TermSession, Boolean, Modifier) -> Unit = { ts, dragging, handle ->
        CenteredItem {
            SessionCard(
                ts, onOpen = { onOpen(ts.id) }, onOpenFiles = { onOpenFiles(ts) }, onClose = { onClose(ts.id) },
                onDuplicate = { onDuplicate(ts.id) }, onTitle = { editingTitleId = ts.id },
                menuOpen = menuFor == ts.id, onMenu = { menuFor = if (it) ts.id else null },
                dragHandle = handle, dragging = dragging,
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
        if (!projection.grouped) {
            val ordered = groups.single().items
            ReorderableColumn(
                items = ordered,
                key = { it.id },
                onReorder = { list -> commitOrder(list.map { it.id }, ordered.map { it.id }) },
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 12.dp),
                spacing = SegmentGap,
                onItemHold = { menuFor = it.id },
            ) { ts, dragging, handle -> card(ts, dragging, handle) }
        } else {
            GroupedReorderableList(
                groups = groups,
                itemKey = { it.id },
                collapsed = collapsed,
                onReorderGroups = onReorderGroups,
                onReorderItems = { groupKey, newItems ->
                    val ids = sessions.map { it.id }
                    val order = projection.dragOrder(ids, groupKey, newItems.map { it.id })
                    commitOrder(order, projection.dragBase.map { ids[it.toInt()] })
                },
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp),
                spacing = SegmentGap,
                onItemHold = { menuFor = it.id },
                header = { group, dragging, handle ->
                    val key = group.key
                    CenteredItem {
                        GroupHeaderRow(
                            name = group.label.ifBlank { stringResource(R.string.ungrouped) },
                            count = group.items.size,
                            collapsed = key in collapsed,
                            onToggle = { onToggleCollapse(key) },
                            dragHandle = handle,
                            dragging = dragging,
                        )
                    }
                },
            ) { ts, dragging, handle -> card(ts, dragging, handle) }
        }
    }
    sessions.firstOrNull { it.id == editingTitleId }?.let { session ->
        key(session.id) {
            val prefix by session.customPrefix.collectAsState()
            val customTitle by session.customTitle.collectAsState()
            val automaticPrefix by session.automaticPrefix.collectAsState()
            val automaticTitle by session.automaticTitle.collectAsState()
            SessionTitleDialog(
                initialPrefix = prefix.orEmpty(), initialTitle = customTitle.orEmpty(),
                automaticPrefix = automaticPrefix, automaticTitle = automaticTitle,
                onConfirm = { newPrefix, newTitle ->
                    session.setTitleOverrides(newPrefix, newTitle)
                    editingTitleId = null
                },
                onDismiss = { editingTitleId = null },
            )
        }
    }
}

@Composable
private fun SessionCard(
    ts: TermSession,
    onOpen: () -> Unit,
    onOpenFiles: () -> Unit,
    onClose: () -> Unit,
    onDuplicate: () -> Unit,
    onTitle: () -> Unit,
    menuOpen: Boolean,
    onMenu: (Boolean) -> Unit,
    dragHandle: Modifier? = null,
    dragging: Boolean = false,
) {
    val title by ts.displayTitle.collectAsState()
    val alive by ts.alive.collectAsState()
    val ended = stringResource(R.string.session_ended_short)
    // 副标题：连接名 · mosh/Telnet（SSH 是默认，不标）· 已结束。
    val subtitle = androidx.compose.ui.text.AnnotatedString(buildString {
        append(ts.host.displayName)
        if (ts.host.isTelnet) append(" · Telnet") else if (ts.usesMosh) append(" · mosh")
        if (!alive) append(" · ").append(ended)
    })
    // 行尾与主机行一致用 ⋮：点按与长按打开同一份菜单（锚定行尾），破坏性的「关闭会话」放在分隔线后。
    ListRow(
        icon = Icons.Filled.Terminal,
        // 已结束的会话图标退成淡色，一眼区分还连着的。
        iconTint = if (alive) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outline,
        title = title,
        subtitle = subtitle,
        onClick = onOpen,
        onLongClick = { onMenu(true) },
        dragHandle = dragHandle,
        dragging = dragging,
    ) {
        Box {
            IconButton(onClick = { onMenu(true) }) {
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { onMenu(false) }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.session_set_title)) },
                    leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { onMenu(false); onTitle() },
                )
                if (!ts.host.isTelnet) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_open)) },
                        leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onOpenFiles() },
                    )
                }
                // 复制：用同一主机再开一个独立会话（新连接，非克隆 live 状态）；沿用标题并加不重复标记。
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.duplicate_session)) },
                    leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { onMenu(false); onDuplicate() },
                )
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.close_session), color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(Icons.Filled.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
                    onClick = { onMenu(false); onClose() },
                )
            }
        }
    }
}

// ---------- 设置（菜单，二级页承载具体项） ----------

@Composable
private fun SettingsMenuContent(
    padding: PaddingValues,
    keyboardMode: KeyboardMode,
    updateInfo: UpdateInfo?,
    onOpenAppearance: () -> Unit,
    onOpenTerminalSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    networks: List<NetworkSummary>,
    networkLive: MokeViewModel.NetworkLive,
    onOpenNetworks: () -> Unit,
    networkState: ListState<NetworkSummary>,
    keys: List<KeySummary>,
    keyState: ListState<KeySummary>,
    onOpenKeys: () -> Unit,
    onOpenSync: () -> Unit,
    syncSubtitle: String,
    startedOver: Boolean,
    onConfirmStartedOver: () -> Unit,
) {
    val context = LocalContext.current
    var langDialog by remember { mutableStateOf(false) }
    // 设置行副标题：没有网络时说用途；有需要登录的 tailnet 时点名并带小圆点；否则给数量。
    val entries = (networkState as? ListState.Ready)?.items ?: networks
    val tailnets = entries.filter { it.kind == NetworkKind.TAILSCALE }
    val needsLogin = if (networkState is ListState.Ready) tailnets.firstOrNull { networkLive.loggedIn[it.id] == false || it.id in networkLive.expired } else null
    val networkSubtitle = when {
        networkState == ListState.Loading -> stringResource(R.string.networks_loading)
        networkState == ListState.Unreadable -> stringResource(R.string.networks_unreadable)
        entries.isEmpty() -> stringResource(R.string.menu_network_empty)
        needsLogin != null -> stringResource(R.string.menu_network_needs_login, needsLogin.name)
        else -> stringResource(R.string.menu_network_summary, tailnets.size, entries.size - tailnets.size)
    }
    val availableKeys = (keyState as? ListState.Ready)?.items ?: keys
    val keysSubtitle = when {
        keyState == ListState.Loading -> stringResource(R.string.keys_loading)
        keyState == ListState.Unreadable -> stringResource(R.string.keys_unreadable)
        availableKeys.isEmpty() -> stringResource(R.string.menu_keys_empty)
        else -> pluralStringResource(R.plurals.menu_keys_summary, availableKeys.size, availableKeys.size)
    }
    val langTag = LocaleManager.currentTag(context)
    val langLabel = when (langTag) {
        LocaleManager.ZH -> stringResource(R.string.lang_zh)
        LocaleManager.EN -> stringResource(R.string.lang_en)
        else -> stringResource(R.string.lang_system)
    }
    CenteredScrollColumn(contentPadding = padding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (startedOver) {
            Column(horizontalAlignment = Alignment.End) {
                InfoNote(stringResource(R.string.settings_started_over), Modifier.fillMaxWidth(), error = true)
                TextButton(onClick = onConfirmStartedOver) { Text(stringResource(R.string.action_close)) }
            }
        }
        SectionHeader(stringResource(R.string.section_preferences))
        SettingsGroup {
            NavRow(
                Icons.Filled.Palette,
                stringResource(R.string.menu_appearance),
                stringResource(R.string.menu_appearance_subtitle),
                onClick = onOpenAppearance,
            )
            NavRow(
                Icons.Filled.Terminal,
                stringResource(R.string.menu_terminal_input),
                stringResource(R.string.menu_terminal_input_subtitle),
                onClick = onOpenTerminalSettings,
            )
            NavRow(Icons.Filled.Language, stringResource(R.string.menu_language), langLabel, onClick = { langDialog = true })
        }
        SectionHeader(stringResource(R.string.section_connections_data))
        SettingsGroup {
            NavRow(Icons.Filled.Hub, stringResource(R.string.menu_network), networkSubtitle, onClick = onOpenNetworks, showDot = needsLogin != null)
            NavRow(Icons.Filled.Key, stringResource(R.string.menu_keys), keysSubtitle, onClick = onOpenKeys)
            NavRow(Icons.Filled.CloudSync, stringResource(R.string.menu_sync), syncSubtitle, onClick = onOpenSync)
        }
        // 有新版时在「关于」上点一方朱砂小印（静默检查的唯一提示）。
        NavRow(
            Icons.Filled.Info,
            stringResource(R.string.menu_about),
            modifier = Modifier.padding(top = 6.dp),
            subtitle = updateInfo?.let { stringResource(R.string.update_found, it.tag) }.orEmpty(),
            onClick = onOpenAbout,
            showDot = updateInfo != null,
        )
    }

    if (langDialog) {
        LanguageDialog(
            current = langTag,
            onDismiss = { langDialog = false },
            onPick = { tag ->
                langDialog = false
                if (tag != langTag) {
                    LocaleManager.select(context, tag) {
                        (context as? Activity)?.takeUnless { it.isFinishing || it.isDestroyed }?.recreate()
                    }
                }
            },
        )
    }
}

/** 语言选择弹窗：跟随系统 / 中文 / English。 */
@Composable
private fun LanguageDialog(current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val options = listOf(
        LocaleManager.SYSTEM to stringResource(R.string.lang_system),
        LocaleManager.ZH to stringResource(R.string.lang_zh),
        LocaleManager.EN to stringResource(R.string.lang_en),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        // 标题收小（默认 headlineSmall 偏大、留白多），选项占满宽度、字号提到 bodyLarge，减少空旷感。
        title = { Text(stringResource(R.string.menu_language), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { (tag, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(MokeShapes.control).clickable { onPick(tag) }.padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = current == tag, onClick = { onPick(tag) })
                        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

// ---------- 通用空态 ----------

@Composable
private fun EmptyState(
    padding: PaddingValues,
    icon: ImageVector,
    title: String,
    hint: String = "",
    // 出错态（如凭据解不开）用错误色，把「没有内容」和「读不出来」在视觉上分开。
    error: Boolean = false,
    onRetry: (() -> Unit)? = null,
) {
    Box(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(modifier = Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(44.dp),
            )
            Text(
                title,
                fontWeight = FontWeight.SemiBold,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            if (hint.isNotEmpty()) {
                Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
        }
    }
}
