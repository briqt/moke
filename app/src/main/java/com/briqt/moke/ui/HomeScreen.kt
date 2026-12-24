package com.briqt.moke.ui

import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.LocalWindowInfo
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
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.ShortNavigationBarItemDefaults
import com.briqt.moke.ui.theme.extra
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.unit.Dp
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
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.update.UpdateInfo

/**
 * The hosts, the sessions or the menu of the settings: the whole page, with the navigation at its foot on a phone, or a
 * column beside or over what is open. Sessions live in the ViewModel and do not depend on what is shown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    hosts: List<HostSummary>,
    place: Place = Place.WHOLE,
    /** Whether several pages show at once; then the navigation is elsewhere and there is no floating button. */
    panes: Boolean = false,
    bar: Boolean = true,
    /** The page in the middle, whose entry is marked. */
    shown: Screen = Screen.Home,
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
    val closeRequest = rememberSessionCloser(sessions, confirmClose, onCloseSession, onEndTmux, onTmuxRefresh)
    // 删除主机无法恢复：一律二次确认（危险操作不走"撤销"），连带删掉的东西见 [removedWithHost]。
    var pendingDeleteHost by remember { mutableStateOf<HostSummary?>(null) }
    val canAddHost = tab == HomeTab.Connections && hostsState is ListState.Ready
    val showAddHostFab = canAddHost && bar
    var addHostFabTop by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(showAddHostFab) {
        if (!showAddHostFab) addHostFabTop = null
    }

    if (tab == HomeTab.Sessions) {
        sessions.forEach { session ->
            key(session.id) {
                TmuxVisibility(session)
            }
        }
    }

    // 已结束会话数：驱动会话页顶栏的「清理已结束」图标（按会话 id 收集，列表增减不打乱状态槽位）。
    val endedCount = sessions.map { s -> key(s.id) { s.alive.collectAsState().value } }.count { !it }
    var confirmClearEnded by remember { mutableStateOf(false) }

    // Alone in a wide window a list has all of it; its rows are too short to be read across.
    val widest = if (panes) Dp.Infinity else MokeDimens.contentMaxWidth
    val ground = if (panes) MaterialTheme.extra.ground else MaterialTheme.colorScheme.background
    val navTabs = navEntries(sessions.size, updateInfo)
    Scaffold(
        containerColor = ground,
        topBar = {
            TopAppBar(
                title = {
                    TopBarTitle(
                        when (tab) {
                            HomeTab.Connections -> stringResource(if (panes) R.string.nav_connections else R.string.app_name)
                            HomeTab.Sessions -> stringResource(R.string.nav_sessions)
                            HomeTab.Settings -> stringResource(R.string.nav_settings)
                        },
                    )
                },
                // 会话页：有已结束会话时出现「清理已结束」图标，多于一个会话时出现 ⋮（分组 / 排序单选）。
                // 连接页固定按项目分组、手动排序，没有可选项，不放按钮。
                actions = {
                    if (canAddHost && !bar) {
                        if (panes && place == Place.WHOLE) MokeButton(onClick = onAddHost, tonal = true, modifier = Modifier.padding(end = 12.dp)) {
                            Icon(MokeIcons.Add, contentDescription = null, Modifier.size(18.dp))
                            Text(stringResource(R.string.add_host), Modifier.padding(start = 6.dp))
                        } else IconButton(onClick = onAddHost) { Icon(MokeIcons.Add, contentDescription = stringResource(R.string.add_host)) }
                    }
                    if (tab == HomeTab.Sessions) {
                        if (endedCount > 0) {
                            IconButton(onClick = { confirmClearEnded = true }) {
                                Icon(
                                    MokeIcons.DeleteSweep,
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
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(ground),
            )
        },
        bottomBar = {
            if (bar) ShortNavigationBar(
                modifier = Modifier.topHairline(),
                containerColor = MaterialTheme.colorScheme.background,
            ) {
                navTabs.forEach { entry ->
                    ShortNavigationBarItem(
                        selected = tab == entry.tab,
                        onClick = { switchTab(entry.tab) },
                        icon = { NavIcon(entry, tab == entry.tab) },
                        modifier = Modifier.describeNews(entry),
                        label = { Text(entry.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium) },
                        colors = ShortNavigationBarItemDefaults.colors().copy(
                            selectedIconColor = MaterialTheme.colorScheme.onSurface,
                            selectedTextColorTopIconPosition = MaterialTheme.colorScheme.onSurface,
                            selectedIndicatorColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        ),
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
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(MokeIcons.Add, contentDescription = stringResource(R.string.add_host))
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
                HomeTab.Connections -> ConnectionsContent(padding, (hostsState as? ListState.Ready)?.items ?: hosts, hostGroupOrder, hostCollapsedGroups, onToggleHostGroupCollapse, onReorderHostGroups, onReorderHosts, onEditHost, onOpenHostFiles, onDuplicateHost, { pendingDeleteHost = it }, connect, networks, networkLive, hostsState, networkState, keys, keyState, onRetryReads, addHostFabTop.takeIf { showAddHostFab }, sessions, shown.takeIf { place != Place.WHOLE }, widest)
                HomeTab.Sessions -> SessionsContent(padding, sessions, sessionGroupBy, sessionSortBy, onSessionSortBy, sessionGroupOrder, sessionCollapsedGroups, onToggleSessionGroupCollapse, onReorderSessionGroups, onOpenSession, onOpenSessionFiles, closeRequest, onDuplicateSession, onReorderSessions, shown.sessionId.takeIf { place != Place.WHOLE }, widest)
                HomeTab.Settings -> SettingsMenuContent(
                    padding, keyboardMode, updateInfo, onOpenAppearance, onOpenTerminalSettings, onOpenAbout,
                    networks, networkLive, onOpenNetworks, networkState, keys, keyState, onOpenKeys, onOpenSync, syncSubtitle,
                    settingsStartedOver, onConfirmStartedOver, settingsEntry(shown),
                )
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
}

/** Closes a session, after asking about what would go on without it or, if the user wants that, always. */
@Composable
private fun rememberSessionCloser(
    sessions: List<TermSession>, confirmClose: Boolean, onClose: (String) -> Unit,
    onEndTmux: suspend (String, TmuxSelection) -> Boolean, onTmuxRefresh: (String) -> Unit,
): (String) -> Unit {
    // Capture the actual current client/session at the request, not a later title or selection.
    val resources = LocalResources.current
    var pending by remember { mutableStateOf<Pair<String, SessionCloseTarget>?>(null) }
    fun observes(session: TermSession) =
        observesCurrentTmux(session.usesMosh, session.host.persistence == SessionPersistence.TMUX, session.tmuxIntent)
    pending?.let { (id, target) ->
        sessions.firstOrNull { it.id == id }?.let { session ->
            TmuxVisibility(session, unknown = target.unknown)
            val state by session.tmuxState.collectAsState()
            SessionCloseDialog(
                target = target,
                state = sessionClosePresentationState(state, target, observes(session)),
                onDisconnect = { pending = null; onClose(id) },
                onEnd = { selection -> onEndTmux(id, selection) },
                onDismiss = { pending = null },
                onRefresh = { onTmuxRefresh(id) },
            )
        }
    }
    return { id ->
        sessions.firstOrNull { it.id == id }?.let { session ->
            val state = session.tmuxState.value
            if (requiresSessionCloseChoice(state, confirmClose, observes(session), session.alive.value)) {
                val viaJump = session.jumpHost?.let { resources.getString(R.string.tmux_via_jump, it.displayName) }.orEmpty()
                val label = tmuxTargetLabel(session.protocol, session.host.username, session.host.host, session.host.port, viaJump)
                pending = id to freezeSessionCloseTarget(state, session.displayTitle.value, label, observes(session))
            } else onClose(id)
        }
    }
}

/** The logins kept in [host] itself, which go with it. Keys on the SSH keys page stay. */
internal fun removedWithHost(host: HostSummary): List<Int> = buildList {
    if (host.isTelnet) return@buildList
    if (host.hasPassword) add(R.string.host_delete_password)
    if (host.hasInlineKey && host.keyId.isBlank()) add(R.string.host_delete_private_key)
}

@Composable
internal fun navEntries(sessions: Int, update: UpdateInfo?): List<NavEntry> = listOf(
    NavEntry(HomeTab.Connections, MokeIcons.Dns, MokeIcons.DnsFill, stringResource(R.string.nav_connections)),
    NavEntry(HomeTab.Sessions, MokeIcons.Terminal, MokeIcons.TerminalFill, stringResource(R.string.nav_sessions), sessions.takeIf { it > 0 }),
    // 有新版时给「设置」点一方朱砂小印（顺着分组一路指到「关于」）。
    NavEntry(HomeTab.Settings, MokeIcons.Settings, MokeIcons.SettingsFill, stringResource(R.string.nav_settings),
        news = update?.let { stringResource(R.string.update_found, it.tag) }),
)

/** The label under the icon names it, so that a screen reader does not say it twice. */
@Composable
internal fun NavIcon(entry: NavEntry, selected: Boolean) {
    BadgedBox(badge = { if (entry.count != null) CountBadge(entry.count.toString()) else if (entry.news != null) Dot() }) {
        Icon(if (selected) entry.iconSelected else entry.icon, contentDescription = null, modifier = Modifier.size(22.dp))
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
    sessions: List<TermSession>,
    /** The page beside the list, whose host is marked. */
    beside: Screen?,
    widest: Dp,
) {
    // Its dot says that something is open there.
    val online = sessions.filter { key(it.id) { it.alive.collectAsState().value } }.map { it.host.id }.toSet()
    val marked = (beside as? Screen.Edit)?.hostId ?: beside?.sessionId?.let { id -> sessions.firstOrNull { it.id == id }?.host?.id }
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
        EmptyState(padding, MokeIcons.Dns, stringResource(R.string.hosts_loading))
        return
    }
    if (hostsState == ListState.Unreadable) {
        EmptyState(
            padding = padding,
            icon = MokeIcons.Shield,
            title = stringResource(R.string.hosts_unreadable_title),
            error = true,
            onRetry = onRetryReads,
        )
        return
    }
    if (hosts.isEmpty()) {
        EmptyState(
            padding = padding,
            icon = MokeIcons.Dns,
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

    Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = RowSide)) {
        if (!projection.grouped) {
            // 一台主机都没设分组 → 退化成无分组头的平铺列表，仍可长按拖动重排。
            ReorderableColumn(
                items = hosts,
                key = { it.id },
                onReorder = onReorderHosts,
                modifier = listModifier,
                contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp + fabOverlap),
                spacing = 0.dp,
                onItemHold = { menuFor = it.id },
            ) { host, dragging, handle ->
                CenteredItem(maxWidth = widest) {
                    HostCard(host, { onConnect(host) }, { onEdit(host) }, { onFiles(host) }, { onDuplicate(host) }, { onDelete(host) }, dragHandle = handle, dragging = dragging, routeBadge = routeBadge(host), online = host.id in online, current = host.id == marked,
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
                spacing = 0.dp,
                onItemHold = { menuFor = it.id },
                header = { group, dragging, handle ->
                    val key = group.key
                    CenteredItem(maxWidth = widest) {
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
                CenteredItem(maxWidth = widest) {
                    HostCard(host, { onConnect(host) }, { onEdit(host) }, { onFiles(host) }, { onDuplicate(host) }, { onDelete(host) }, showGroup = false, dragHandle = handle, dragging = dragging, routeBadge = routeBadge(host), online = host.id in online, current = host.id == marked,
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
            Icon(MokeIcons.MoreVert, contentDescription = stringResource(R.string.action_more))
        }
        MokeDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuSectionLabel(stringResource(R.string.group_menu_hint))
            listOf(GroupBy.PROJECT, GroupBy.HOST, GroupBy.CONNECTION, GroupBy.NONE).forEach { option ->
                CheckedMenuItem(stringResource(option.labelRes), option == groupBy) { open = false; onGroupBy(option) }
            }
            MenuGap()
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
            { Icon(MokeIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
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
            .padding(top = 8.dp)
            .fillMaxWidth()
            .clip(MokeShapes.control)
            .background(if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
            // onLongClick 只用来吞掉长按后的单击（长按交给拖动），否则长按松手会顺带折叠。
            .combinedClickable(onClick = onToggle, onLongClick = {})
            .then(dragHandle)
            .heightIn(min = 36.dp)
            .padding(start = RowPad, end = 14.dp),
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
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                count.toString(),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Normal,
                color = MaterialTheme.colorScheme.outline,
                maxLines = 1,
            )
        }
        Icon(
            if (collapsed) MokeIcons.KeyboardArrowDown else MokeIcons.KeyboardArrowUp,
            contentDescription = stringResource(if (collapsed) R.string.group_expand else R.string.group_collapse),
            tint = MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(18.dp),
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
    online: Boolean = false,
    current: Boolean = false,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    // 副标题一行说清「怎么连」：地址 · 分组 · 协议（SSH 是默认，不标；标 mosh 或 Telnet）· 网络（本地可知的问题用错误色）。
    val subtitle = androidx.compose.ui.text.buildAnnotatedString {
        // The port says something only where it is not the usual one.
        val usual = if (host.isTelnet) 23 else 22
        append(dataText((if (!host.isTelnet && host.username.isNotBlank()) "${host.username}@" else "") + host.host + if (host.port == usual) "" else ":${host.port}"))
        if (host.group.isNotBlank() && showGroup) append(" · ${host.group}")
        if (host.isTelnet) append(" · Telnet") else if (host.useMosh) append(" · mosh")
        routeBadge?.let { route ->
            append(" · ")
            pushStyle(androidx.compose.ui.text.SpanStyle(color = route.color)); append(route.text); pop()
        }
    }
    val moreOf = stringResource(R.string.action_more_of, host.displayName)
    ListRow(
        mark = { StateDot(online) },
        current = current,
        title = host.displayName.ifBlank { stringResource(R.string.unnamed) },
        subtitle = subtitle,
        onClick = onConnect,
        onLongClick = { onMenu(true) },
        dragHandle = dragHandle,
        dragging = dragging,
    ) {
            Box {
                IconButton(onClick = { onMenu(true) }) {
                    Icon(MokeIcons.MoreVert, contentDescription = moreOf, tint = MaterialTheme.colorScheme.outline)
                }
                MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { onMenu(false) }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_edit)) },
                        leadingIcon = { Icon(MokeIcons.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onEdit() },
                    )
                    if (!host.isTelnet) {
                        // 文件：无存活会话也能独立进入；若存在同目标存活会话则默认定位到其当前目录。
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_open)) },
                            leadingIcon = { Icon(MokeIcons.Folder, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = { onMenu(false); onFiles() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_duplicate)) },
                        leadingIcon = { Icon(MokeIcons.FileCopy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onDuplicate() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_copy_command)) },
                        leadingIcon = { Icon(MokeIcons.Terminal, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            onMenu(false)
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Moke Terminal", host.connectCommand))
                            Toast.makeText(context, resources.getString(R.string.host_copied, host.connectCommand), Toast.LENGTH_SHORT).show()
                        },
                    )
                    MenuGap()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(MokeIcons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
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

/** The sessions, over the terminal of one of them. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionSwitcher(app: AppPages, onDismiss: () -> Unit) {
    val vm = app.vm
    val nav = app.nav
    val context = LocalContext.current
    val sessions by vm.sessions.sessions.collectAsState()
    val groupBy by vm.sessionGroupBy.collectAsState()
    val sortBy by vm.sessionSortBy.collectAsState()
    val groupOrder by vm.sessionGroupOrder.collectAsState()
    val collapsed by vm.sessionCollapsedGroups.collectAsState()
    val confirmClose by vm.confirmCloseSession.collectAsState()
    val close = rememberSessionCloser(sessions, confirmClose, { vm.closeSession(it) },
        { id, selection -> vm.sessions.get(id)?.let { vm.tmuxEndCurrent(it, selection) } ?: false }, { id -> vm.sessions.get(id)?.let { vm.refreshTmux(it) } })
    val here = nav.screen.sessionId
    val tallest = LocalWindowInfo.current.containerDpSize.height * 0.6f
    MokeSheet(onDismissRequest = onDismiss) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.nav_sessions), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).semantics { heading() })
            TextButton(onClick = { onDismiss(); nav.change { select(HomeTab.Connections, nav.room).go(Screen.Home) } }) {
                Icon(MokeIcons.Dns, contentDescription = null, Modifier.size(20.dp))
                Text(stringResource(R.string.nav_connections), Modifier.padding(start = 6.dp))
            }
        }
        // As high as its rows, which a list that can be reordered does not tell by itself.
        Box(Modifier.fillMaxWidth().height((sessions.size * 56 + 72 + if (groupBy == GroupBy.NONE) 0 else sessions.size.coerceAtMost(4) * 40).dp.coerceAtMost(tallest))) {
            SessionsContent(
                PaddingValues(), sessions, groupBy, sortBy, { vm.setSessionSortBy(it) }, groupOrder, collapsed,
                { vm.toggleSessionGroupCollapsed(it) }, { vm.setSessionGroupOrder(it) },
                onOpen = { id -> onDismiss(); if (id != here) nav.change { show(id) } },
                onOpenFiles = { ts -> onDismiss(); nav.change { (if (ts.id == here) this else show(ts.id)).open(SidePanel.FILES, nav.room) } },
                onClose = close,
                onDuplicate = { id -> onDismiss(); app.launchSessionRequest("duplicate:$id", nav.screen, context) { vm.duplicateSession(id) } },
                onReorder = { vm.reorderSessions(it) },
                marked = here,
            )
        }
    }
}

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
    marked: String?,
    widest: Dp = MokeDimens.contentMaxWidth,
) {
    if (sessions.isEmpty()) {
        EmptyState(
            padding = padding,
            icon = MokeIcons.Terminal,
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
        CenteredItem(maxWidth = widest) {
            SessionCard(
                ts, onOpen = { onOpen(ts.id) }, onOpenFiles = { onOpenFiles(ts) }, onClose = { onClose(ts.id) },
                onDuplicate = { onDuplicate(ts.id) }, onTitle = { editingTitleId = ts.id },
                menuOpen = menuFor == ts.id, onMenu = { menuFor = if (it) ts.id else null },
                dragHandle = handle, dragging = dragging, current = ts.id == marked,
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = RowSide)) {
        if (!projection.grouped) {
            val ordered = groups.single().items
            ReorderableColumn(
                items = ordered,
                key = { it.id },
                onReorder = { list -> commitOrder(list.map { it.id }, ordered.map { it.id }) },
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp),
                spacing = 0.dp,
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
                spacing = 0.dp,
                onItemHold = { menuFor = it.id },
                header = { group, dragging, handle ->
                    val key = group.key
                    CenteredItem(maxWidth = widest) {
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
    current: Boolean = false,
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
    val moreOf = stringResource(R.string.action_more_of, title)
    ListRow(
        mark = { StateDot(alive) },
        current = current,
        title = title,
        subtitle = subtitle,
        onClick = onOpen,
        onLongClick = { onMenu(true) },
        dragHandle = dragHandle,
        dragging = dragging,
    ) {
        Box {
            IconButton(onClick = { onMenu(true) }) {
                Icon(MokeIcons.MoreVert, contentDescription = moreOf, tint = MaterialTheme.colorScheme.outline)
            }
            MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { onMenu(false) }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.session_set_title)) },
                    leadingIcon = { Icon(MokeIcons.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { onMenu(false); onTitle() },
                )
                if (!ts.host.isTelnet) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_open)) },
                        leadingIcon = { Icon(MokeIcons.Folder, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { onMenu(false); onOpenFiles() },
                    )
                }
                // 复制：用同一主机再开一个独立会话（新连接，非克隆 live 状态）；沿用标题并加不重复标记。
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.duplicate_session)) },
                    leadingIcon = { Icon(MokeIcons.FileCopy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { onMenu(false); onDuplicate() },
                )
                MenuGap()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.close_session), color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(MokeIcons.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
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
    entry: Screen,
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
    CenteredScrollColumn(contentPadding = padding, innerPadding = PaddingValues(start = RowSide, end = RowSide, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        if (startedOver) {
            Column(horizontalAlignment = Alignment.End) {
                InfoNote(stringResource(R.string.settings_started_over), Modifier.fillMaxWidth(), error = true)
                TextButton(onClick = onConfirmStartedOver) { Text(stringResource(R.string.action_close)) }
            }
        }
        SectionHeader(stringResource(R.string.section_preferences))
        SettingsGroup {
            NavRow(
                MokeIcons.Palette,
                stringResource(R.string.menu_appearance),
                stringResource(R.string.menu_appearance_subtitle),
                onClick = onOpenAppearance,
                current = entry == Screen.Appearance,
            )
            NavRow(
                MokeIcons.Terminal,
                stringResource(R.string.menu_terminal_input),
                stringResource(R.string.menu_terminal_input_subtitle),
                onClick = onOpenTerminalSettings,
                current = entry == Screen.TerminalSettings,
            )
            NavRow(MokeIcons.Language, stringResource(R.string.menu_language), langLabel, onClick = { langDialog = true })
        }
        SectionHeader(stringResource(R.string.section_connections_data))
        SettingsGroup {
            NavRow(MokeIcons.Hub, stringResource(R.string.menu_network), networkSubtitle, onClick = onOpenNetworks, showDot = needsLogin != null, current = entry == Screen.Networks)
            NavRow(MokeIcons.Key, stringResource(R.string.menu_keys), keysSubtitle, onClick = onOpenKeys, current = entry == Screen.Keys)
            NavRow(MokeIcons.CloudSync, stringResource(R.string.menu_sync), syncSubtitle, onClick = onOpenSync, current = entry == Screen.Sync)
        }
        // 有新版时在「关于」上点一方朱砂小印（静默检查的唯一提示）。
        NavRow(
            MokeIcons.Info,
            stringResource(R.string.menu_about),
            modifier = Modifier.padding(top = 16.dp),
            current = entry == Screen.About,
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
    MokeDialog(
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
