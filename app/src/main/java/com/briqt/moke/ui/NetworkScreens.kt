package com.briqt.moke.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.ListState
import com.briqt.moke.data.MAX_TAILNET_ENTRIES
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.summary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.ProxyType
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.core.uniffi.NetworkNode
import com.briqt.moke.net.NetworkManager
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Compatibility alias; the data transaction owns the single limit.
const val MAX_TAILNETS = MAX_TAILNET_ENTRIES

/** What can be done to a saved network besides saving it. */
internal enum class StoredAction {
    LOGOUT, DELETE;

    /**
     * What to say after it failed. This device's login is removed before the entry changes, so a failure does not mean
     * that nothing happened: the network and its login have to be looked at again.
     */
    fun failure(reason: StoreFailure, kind: NetworkKind): List<Int> = when {
        reason == StoreFailure.MISSING -> listOf(R.string.store_failure_missing)
        this == LOGOUT -> listOf(R.string.network_logout_unconfirmed)
        kind == NetworkKind.TAILSCALE -> listOf(R.string.network_delete_unconfirmed, R.string.network_delete_check_login)
        else -> listOf(R.string.network_delete_unconfirmed)
    }
}

enum class TailnetPhase { CHECKING, NOT_LOGGED_IN, CONNECTING, WAITING_BROWSER, WAITING_APPROVAL, EXPIRED, LOGGED_IN, ACTIVE }

@Composable
fun tailnetPhaseLabel(p: TailnetPhase, leases: Int = 0): String {
    val label = stringResource(tailnetPhaseLabelRes(p, leases))
    return label + if (p == TailnetPhase.ACTIVE && leases > 0) {
        " · " + pluralStringResource(R.plurals.net_connections, leases, leases)
    } else ""
}

@Composable
fun tailnetPhaseColor(p: TailnetPhase): Color = when (p) {
    TailnetPhase.EXPIRED -> MaterialTheme.colorScheme.error
    // 进行中不新增颜色：正文墨色，配合转圈表达。
    TailnetPhase.CONNECTING, TailnetPhase.WAITING_BROWSER, TailnetPhase.WAITING_APPROVAL -> MaterialTheme.colorScheme.onSurface
    TailnetPhase.NOT_LOGGED_IN, TailnetPhase.CHECKING, TailnetPhase.LOGGED_IN -> MaterialTheme.colorScheme.onSurfaceVariant
    TailnetPhase.ACTIVE -> MaterialTheme.extra.ok
}

@Composable
fun networkSubtitle(e: NetworkSummary): String = when (e.kind) {
    NetworkKind.TAILSCALE -> if (e.isOfficialControl) {
        "Tailscale · " + stringResource(R.string.control_official)
    } else {
        stringResource(R.string.control_self_hosted) + " · " + (e.controlUrl.toUri().host ?: e.controlUrl)
    }
    NetworkKind.PROXY -> "${proxyTypeLabel(e.proxyType)} · ${proxyAddressLabel(e.proxyHost, e.proxyPort)}"
}

fun proxyTypeLabel(t: ProxyType): String = when (t) {
    ProxyType.SOCKS5 -> "SOCKS5"
    ProxyType.SOCKS4 -> "SOCKS4"
    ProxyType.HTTP -> "HTTP"
    ProxyType.HTTPS -> "HTTPS"
}

/** Authorization URLs go only to the browser, never to logs or the clipboard. */
fun openLoginPage(context: Context, url: String): Boolean {
    val uri = url.toUri()
    return try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
        true
    } catch (_: ActivityNotFoundException) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    } catch (_: SecurityException) {
        false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubPageTopBar(title: String, onBack: (() -> Unit)?) {
    TopAppBar(
        title = { TopBarTitle(title) },
        navigationIcon = { BackButton(onBack) },
        expandedHeight = MokeDimens.topBarHeight,
        colors = mokeTopBarColors(),
    )
}

@Composable
fun NetworksScreen(
    networks: List<NetworkSummary>,
    live: MokeViewModel.NetworkLive,
    loginFlows: Map<String, MokeViewModel.LoginFlow>,
    onWatch: (Boolean) -> Unit,
    onAdd: (NetworkKind) -> Unit,
    onOpen: (NetworkSummary) -> Unit,
    onBack: (() -> Unit)?,
    networkState: ListState<NetworkSummary> = ListState.Ready(networks),
    onRetry: () -> Unit = {},
) {
    DisposableEffect(Unit) { onWatch(true); onDispose { onWatch(false) } }
    val entries = (networkState as? ListState.Ready)?.items.orEmpty()
    val tailnets = entries.filter { it.kind == NetworkKind.TAILSCALE }
    val proxies = entries.filter { it.kind == NetworkKind.PROXY }
    Scaffold(topBar = { SubPageTopBar(stringResource(R.string.menu_network), onBack) }) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
        ) {
            when (networkState) {
                ListState.Loading -> RowsNote(stringResource(R.string.networks_loading))
                ListState.Unreadable -> {
                    InfoNote(stringResource(R.string.networks_unreadable), Modifier.padding(horizontal = RowPad), error = true)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                }
                is ListState.Ready -> {
                    SectionHeader(stringResource(R.string.section_tailscale))
                    tailnets.forEach { e ->
                        val phase = live.phase(e.id)
                        NetworkRow(e, tailnetPhaseLabel(phase, live.leases[e.id] ?: 0), tailnetPhaseColor(phase)) { onOpen(e) }
                    }
                    if (tailnets.size >= MAX_TAILNET_ENTRIES) RowsNote(stringResource(R.string.tailnet_limit, MAX_TAILNET_ENTRIES))
                    else NavRow(MokeIcons.Add, stringResource(R.string.add_tailnet), if (tailnets.isEmpty()) stringResource(R.string.tailscale_empty) else "", { onAdd(NetworkKind.TAILSCALE) })
                    SectionHeader(stringResource(R.string.section_proxy))
                    proxies.forEach { e ->
                        val leases = live.leases[e.id] ?: 0
                        NetworkRow(e, if (leases > 0) activeLabel(leases) else null, MaterialTheme.extra.ok) { onOpen(e) }
                    }
                    NavRow(MokeIcons.Add, stringResource(R.string.add_proxy), if (proxies.isEmpty()) stringResource(R.string.proxy_empty) else "", { onAdd(NetworkKind.PROXY) })
                    RowsNote(stringResource(R.string.network_usage_hint), Modifier.padding(top = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun activeLabel(leases: Int): String = stringResource(R.string.net_state_active) +
    if (leases > 0) " · " + pluralStringResource(R.plurals.net_connections, leases, leases) else ""

@Composable
private fun NetworkRow(e: NetworkSummary, status: String?, statusColor: Color, onClick: () -> Unit) {
    ListRow(
        mark = { RowGlyph(MokeIcons.Hub) },
        title = e.name,
        subtitle = buildAnnotatedString {
            when (e.kind) {
                NetworkKind.TAILSCALE -> if (e.isOfficialControl) {
                    append(stringResource(R.string.control_official))
                } else {
                    append(stringResource(R.string.control_self_hosted))
                    append(" · ")
                    append(dataText(e.controlUrl.toUri().host ?: e.controlUrl))
                }
                NetworkKind.PROXY -> append(dataText(networkSubtitle(e)))
            }
            if (status != null) {
                append(" · ")
                pushStyle(SpanStyle(color = statusColor))
                append(status)
                pop()
            }
        },
        maxLines = 2,
        onClick = onClick,
    )
}

/** Save and login both await durable storage; only login stays on this page after success. */
@Composable
fun NetworkEditScreen(
    kind: NetworkKind,
    initial: NetworkEntry?,
    networks: List<NetworkSummary>,
    live: MokeViewModel.NetworkLive,
    loginFlows: Map<String, MokeViewModel.LoginFlow>,
    hostsUsing: (String) -> Int,
    moshHostsUsing: (String) -> Int,
    liveSessionsUsing: (String) -> Int,
    fileNetworks: Set<String>,
    onWatch: (Boolean) -> Unit,
    onSave: suspend (NetworkEntry, Boolean) -> StoreResult<NetworkEntry>,
    onLogin: suspend (NetworkEntry, String, Boolean) -> StoreResult<NetworkEntry>,
    onReopenLogin: (String) -> Unit,
    onCancelLogin: (NetworkEntry) -> Unit,
    onLogout: suspend (NetworkEntry) -> StoreResult<Unit>,
    onDelete: suspend (NetworkEntry) -> StoreResult<Unit>,
    onClose: (savedId: String?) -> Unit,
    networkState: ListState<NetworkSummary> = ListState.Ready(networks),
    onRetryNetworks: () -> Unit = {},
) {
    DisposableEffect(Unit) { onWatch(true); onDispose { onWatch(false) } }
    val base = remember { initial ?: NetworkEntry(kind = kind) }
    val id = base.id
    var savedEntry by remember(id) { mutableStateOf(initial) }
    var name by remember(id) { mutableStateOf(base.name) }
    var official by remember(id) { mutableStateOf(base.kind != NetworkKind.TAILSCALE || base.isOfficialControl) }
    var controlUrl by remember(id) { mutableStateOf(if (base.isOfficialControl) "" else base.controlUrl) }
    val defaultDeviceName = remember(id) { NetworkManager.defaultDeviceName() }
    var deviceName by remember(id) { mutableStateOf(base.deviceName.ifBlank { if (initial == null) defaultDeviceName else "" }) }
    var useAuthKey by remember(id) { mutableStateOf(false) }
    var authKey by remember(id) { mutableStateOf("") }
    /** The key last sent to log in, and the control server it was for. */
    var sentKey by remember(id) { mutableStateOf<Pair<String, String>?>(null) }
    var proxyType by remember(id) { mutableStateOf(base.proxyType) }
    var proxyHost by remember(id) { mutableStateOf(base.proxyHost) }
    var proxyPort by remember(id) { mutableStateOf(if (initial == null) defaultPort(base.proxyType).toString() else base.proxyPort.toString()) }
    var username by remember(id) { mutableStateOf(base.username) }
    var password by remember(id) { mutableStateOf(base.password) }
    var showPassword by remember(id) { mutableStateOf(false) }
    var extraCa by remember(id) { mutableStateOf(base.extraCaPem) }
    var confirmDelete by remember(id) { mutableStateOf(false) }
    var confirmLogout by remember(id) { mutableStateOf(false) }
    var submitted by remember(id) { mutableStateOf(false) }
    var authSubmitted by remember(id) { mutableStateOf(false) }
    var submitting by remember(id) { mutableStateOf(false) }
    var failure by remember(id) { mutableStateOf<StoreFailure?>(null) }
    var action by remember(id) { mutableStateOf<StoredAction?>(null) }
    val scope = rememberCoroutineScope()
    val targets = remember(id) { List(10) { EditorTarget() } }
    val entries = (networkState as? ListState.Ready)?.items.orEmpty()
    val atLimit = savedEntry == null && kind == NetworkKind.TAILSCALE && entries.count { it.kind == NetworkKind.TAILSCALE } >= MAX_TAILNET_ENTRIES
    val nameError = when {
        name.isBlank() -> stringResource(R.string.form_name_required)
        FormValidation.duplicateName(name, id, kind, entries) -> stringResource(R.string.network_name_duplicate)
        else -> null
    }
    val urlError = if (kind == NetworkKind.TAILSCALE && !official && !FormValidation.controlUrl(controlUrl)) stringResource(R.string.control_url_invalid) else null
    val deviceError = if (kind == NetworkKind.TAILSCALE && !FormValidation.deviceName(deviceName, defaultDeviceName)) stringResource(R.string.device_name_invalid) else null
    val hostError = if (kind == NetworkKind.PROXY && !FormValidation.proxyHost(proxyHost)) stringResource(R.string.form_host_invalid) else null
    val portValue = FormValidation.port(proxyPort)
    val portError = if (kind == NetworkKind.PROXY && portValue == null) stringResource(R.string.form_port_invalid) else null
    val userError = if (kind == NetworkKind.PROXY && !FormValidation.proxyCredential(username, proxyType, true)) stringResource(R.string.proxy_username_invalid) else null
    val passwordError = if (kind == NetworkKind.PROXY && proxyType != ProxyType.SOCKS4 && !FormValidation.proxyCredential(password, proxyType, false)) stringResource(R.string.proxy_password_invalid) else null
    val caValid = remember(extraCa, proxyType, kind) { kind != NetworkKind.PROXY || proxyType != ProxyType.HTTPS || FormValidation.extraCa(extraCa) }
    val caError = if (!caValid) stringResource(R.string.extra_ca_invalid) else null
    val authError = if (authKey.isBlank() || !FormValidation.authKey(authKey)) stringResource(R.string.auth_key_invalid) else null
    val errors = listOf(nameError, urlError, deviceError, hostError, portError, userError, passwordError, caError)
    // The key comes last.
    fun rawDraft() = listOf<Any>(name, official, controlUrl, deviceName, proxyType, proxyHost, proxyPort, username, password, extraCa, authKey)
    var baseline by remember(id) { mutableStateOf(rawDraft()) }
    fun control() = if (official) NetworkEntry.OFFICIAL_CONTROL_URL else controlUrl.trim()
    fun clearKey() {
        baseline = baseline.dropLast(1) + ""
        authKey = ""
        sentKey = null
    }
    /** A key goes to the one server it was sent to. One that was not sent yet may still be for any. */
    fun controlEdited() {
        val (key, server) = sentKey ?: return
        if (server == control()) return
        val typed = authKey
        clearKey()
        if (typed.trim() != key) authKey = typed
    }
    fun current(): NetworkEntry = when (kind) {
        NetworkKind.TAILSCALE -> (savedEntry ?: base).copy(name = name.trim(), kind = kind,
            controlUrl = control(), deviceName = deviceName.trim())
        NetworkKind.PROXY -> (savedEntry ?: base).copy(name = name.trim(), kind = kind, proxyType = proxyType,
            proxyHost = proxyHost.trim(), proxyPort = requireNotNull(portValue), username = username,
            password = if (proxyType == ProxyType.SOCKS4) "" else password,
            extraCaPem = if (proxyType == ProxyType.HTTPS) extraCa.trim() else "")
    }
    fun submit(login: Boolean = false, useKey: Boolean = false) {
        if (submitting) return
        submitted = true
        authSubmitted = useKey
        if (networkState !is ListState.Ready || atLimit) {
            scope.launch { targets[9].reveal(false) }
            return
        }
        val first = errors.indexOfFirst { it != null }.let { if (it < 0 && useKey && authError != null) 8 else it }
        if (first >= 0) { scope.launch { targets[first].reveal() }; return }
        val draft = current()
        action = null
        val editing = savedEntry != null
        val key = if (useKey) authKey.trim() else ""
        val sentBefore = sentKey
        if (useKey) sentKey = key to draft.controlUrl
        submitting = true
        failure = null
        scope.launch {
            try {
                val result = if (login) onLogin(draft, key, editing) else onSave(draft, editing)
                currentCoroutineContext().ensureActive()
                when (result) {
                    is StoreResult.Saved -> {
                        savedEntry = result.value
                        // The key stays until it logged in: a login that failed is tried again with it.
                        if (login) { authSubmitted = false; baseline = rawDraft() }
                        else onClose(result.value.id)
                    }
                    // Not saved, so not sent either.
                    is StoreResult.Failed -> { sentKey = sentBefore; failure = result.reason; targets[9].reveal(false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failure = StoreFailure.IO; targets[9].reveal(false)
            } finally { submitting = false }
        }
    }
    fun storedAction(chosen: StoredAction) {
        val entry = savedEntry ?: return
        if (submitting) return
        action = chosen
        submitting = true
        failure = null
        scope.launch {
            try {
                val result = if (chosen == StoredAction.DELETE) onDelete(entry) else onLogout(entry)
                currentCoroutineContext().ensureActive()
                when (result) {
                    is StoreResult.Saved -> if (chosen == StoredAction.DELETE) onClose(null) else clearKey()
                    is StoreResult.Failed -> { failure = result.reason; targets[9].reveal(false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failure = StoreFailure.IO; targets[9].reveal(false)
            } finally { submitting = false }
        }
    }
    val flow = loginFlows[id]
    val phase = if (kind == NetworkKind.TAILSCALE) live.phase(id, saved = savedEntry != null) else null
    LaunchedEffect(phase) {
        // The key did its work. The node may have stopped again before this page saw it running.
        if (phase == TailnetPhase.ACTIVE || phase == TailnetPhase.LOGGED_IN) clearKey()
    }
    val controlLocked = !base.summary().invalidControl && phase != null && phase != TailnetPhase.NOT_LOGGED_IN
    val title = stringResource(when {
        savedEntry != null && kind == NetworkKind.TAILSCALE -> R.string.network_edit_tailnet
        savedEntry != null -> R.string.network_edit_proxy
        kind == NetworkKind.TAILSCALE -> R.string.network_new_tailnet
        else -> R.string.network_new_proxy
    })
    EditorScaffold(title, { rawDraft() != baseline }, submitting, onLeave = { onClose(savedEntry?.id) }, onSave = { submit() },
        submittingLabel = if (action != null) R.string.action_working else R.string.action_saving) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = FormPadding,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.editorTarget(targets[9])) {
                failure?.let {
                    val lines = action?.failure(it, kind) ?: listOf(R.string.store_save_failed, storeFailureMessage(it))
                    FormNote(lines.map { line -> stringResource(line) }.joinToString("\n"), error = true)
                }
                when (networkState) {
                    ListState.Loading -> FormNote(stringResource(R.string.networks_loading))
                    ListState.Unreadable -> {
                        FormNote(stringResource(R.string.networks_unreadable), error = true)
                        TextButton(onClick = onRetryNetworks, enabled = !submitting) { Text(stringResource(R.string.action_retry)) }
                    }
                    is ListState.Ready -> if (atLimit) FormNote(stringResource(R.string.tailnet_limit, MAX_TAILNET_ENTRIES), error = true)
                }
            }
            FormTextField(name, { name = it }, stringResource(R.string.field_name_required), error = nameError, submitted = submitted,
                enabled = !submitting, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[0]))
            when (kind) {
                NetworkKind.TAILSCALE -> {
                    if (controlLocked) {
                        FormSectionHeader(stringResource(R.string.field_control))
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = RowPad, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RowGlyph(MokeIcons.Hub)
                            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                Text(
                                    buildAnnotatedString {
                                        if (official) {
                                            append(stringResource(R.string.control_official))
                                        } else {
                                            append(stringResource(R.string.control_self_hosted))
                                            append(" · ")
                                            append(dataText(controlUrl.toUri().host ?: controlUrl))
                                        }
                                    },
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    stringResource(R.string.control_locked_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        FormTextField(deviceName, { deviceName = it }, stringResource(R.string.field_device_name), error = deviceError, submitted = submitted,
                            hint = stringResource(R.string.device_name_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[2]))
                    } else {
                        LabeledChoices(stringResource(R.string.field_control), listOf(stringResource(R.string.control_official), stringResource(R.string.control_self_hosted)),
                            if (official) 0 else 1, { official = it == 0; controlEdited() }, enabled = !submitting)
                        if (!official) {
                            FieldGroup {
                                FormTextField(controlUrl, { controlUrl = it; controlEdited() }, stringResource(R.string.field_control_url), error = urlError,
                                    submitted = submitted, enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[1]))
                                FormTextField(deviceName, { deviceName = it }, stringResource(R.string.field_device_name), error = deviceError, submitted = submitted,
                                    hint = stringResource(R.string.device_name_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[2]))
                            }
                        } else {
                            FormTextField(deviceName, { deviceName = it }, stringResource(R.string.field_device_name), error = deviceError, submitted = submitted,
                                hint = stringResource(R.string.device_name_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[2]))
                        }
                    }
                    TailnetLoginPanel(phase!!, live.nodes[id], live.leases[id] ?: 0, flow, official, !submitting,
                        useAuthKey, authKey, { authKey = it }, { useAuthKey = it },
                        saveBeforeLogin = tailnetLoginRequiresSave(savedEntry, current()),
                        authError = authError, authSubmitted = authSubmitted, authTarget = targets[8],
                        onLogin = { useKey -> submit(login = true, useKey = useKey) }, onReopen = { onReopenLogin(id) },
                        onCancel = { onCancelLogin(savedEntry ?: base) }, onLogout = { confirmLogout = true })
                }
                NetworkKind.PROXY -> {
                    LabeledChoices(stringResource(R.string.field_proxy_type), ProxyType.entries.map(::proxyTypeLabel), proxyType.ordinal, {
                        val next = ProxyType.entries[it]
                        proxyPort = changedProxyPort(proxyPort, proxyType, next)
                        proxyType = next
                    }, enabled = !submitting)
                    FieldGroup {
                    FieldPair({ FormTextField(proxyHost, { proxyHost = it }, stringResource(R.string.field_proxy_host), error = hostError, submitted = submitted,
                        enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = it.editorTarget(targets[3]))
                    }, secondWidth = 96.dp) { FormTextField(proxyPort, { proxyPort = it }, stringResource(R.string.field_port), error = portError, submitted = submitted,
                        enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), modifier = it.editorTarget(targets[4])) }
                    FormTextField(username, { username = it }, stringResource(if (proxyType == ProxyType.SOCKS4) R.string.field_user_id_optional else R.string.field_proxy_username),
                        error = userError, submitted = submitted, enabled = !submitting, modifier = Modifier.editorTarget(targets[5]))
                    if (proxyType != ProxyType.SOCKS4) FormTextField(password, { password = it }, stringResource(R.string.field_proxy_password),
                        error = passwordError, submitted = submitted, enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.editorTarget(targets[6]),
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { RevealToggle(showPassword) { showPassword = !showPassword } })
                    }
                    if (proxyType == ProxyType.HTTP && (username.isNotEmpty() || password.isNotEmpty())) FormNote(stringResource(R.string.proxy_http_plaintext_note))
                    if (proxyType == ProxyType.HTTPS) FormTextField(extraCa, { extraCa = it }, stringResource(R.string.field_extra_ca),
                        error = caError, submitted = submitted, hint = stringResource(R.string.extra_ca_hint), singleLine = false, minLines = 2, maxLines = 6,
                        enabled = !submitting, modifier = Modifier.editorTarget(targets[7]))
                    if (!proxyType.carriesUdp) {
                        val mosh = moshHostsUsing(id)
                        FormNote(if (mosh > 0) pluralStringResource(R.plurals.proxy_no_udp_mosh_hosts, mosh, mosh) else stringResource(R.string.proxy_no_udp_note), error = mosh > 0)
                    } else FormNote(stringResource(R.string.proxy_socks5_udp_note))
                }
            }
            if (savedEntry != null) RemoveRow(stringResource(R.string.network_delete), !submitting) { confirmDelete = true }
        }
    }
    savedEntry?.let { stored ->
        if (confirmDelete) {
            val hosts = hostsUsing(id)
            val sessions = liveSessionsUsing(id)
            val parts = buildList {
                if (hosts > 0) add(pluralStringResource(R.plurals.network_delete_hosts, hosts, hosts))
                if (sessions > 0) add(pluralStringResource(R.plurals.network_close_sessions, sessions, sessions))
                if (id in fileNetworks) add(stringResource(R.string.network_stops_files))
                if (kind == NetworkKind.TAILSCALE && phase != TailnetPhase.NOT_LOGGED_IN) add(stringResource(R.string.network_delete_tailnet))
                add(stringResource(R.string.network_delete_plain))
            }
            ConfirmDialog(stringResource(R.string.network_delete_title, stored.name), parts.joinToString("\n"), stringResource(R.string.action_delete),
                destructive = true, onConfirm = { confirmDelete = false; storedAction(StoredAction.DELETE) }, onDismiss = { confirmDelete = false })
        }
        if (confirmLogout) {
            val sessions = liveSessionsUsing(id)
            ConfirmDialog(stringResource(R.string.logout_title, stored.name), listOfNotNull(stringResource(R.string.logout_message),
                if (sessions > 0) pluralStringResource(R.plurals.network_close_sessions, sessions, sessions) else null,
                if (id in fileNetworks) stringResource(R.string.network_stops_files) else null).joinToString("\n"), stringResource(R.string.action_logout),
                destructive = true, onConfirm = { confirmLogout = false; storedAction(StoredAction.LOGOUT) }, onDismiss = { confirmLogout = false })
        }
    }
}

/** Unified segmented choices for 2–4 option network settings. */
@Composable
private fun LabeledChoices(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit, enabled: Boolean = true) {
    Column {
        FormSectionHeader(label)
        MokeSegmentedChoices(
            options = options,
            selectedIndex = selected,
            onSelect = onSelect,
            enabled = enabled,
        )
    }
}

@Composable
private fun TailnetLoginPanel(
    phase: TailnetPhase,
    status: NetworkNode?,
    leases: Int,
    flow: MokeViewModel.LoginFlow?,
    official: Boolean,
    enabled: Boolean,
    useAuthKey: Boolean,
    authKey: String,
    onAuthKey: (String) -> Unit,
    onUseAuthKey: (Boolean) -> Unit,
    saveBeforeLogin: Boolean,
    authError: String?,
    authSubmitted: Boolean,
    authTarget: EditorTarget,
    onLogin: (useKey: Boolean) -> Unit,
    onReopen: () -> Unit,
    onCancel: () -> Unit,
    onLogout: () -> Unit,
) {
    var showAuthKey by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (phase) {
            TailnetPhase.CHECKING -> {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = RowPad, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(RowIcon), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(tailnetPhaseLabel(phase, leases), Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge, color = tailnetPhaseColor(phase))
                }
                flow?.error?.let { FormNote(it, error = true) }
            }
            TailnetPhase.NOT_LOGGED_IN, TailnetPhase.EXPIRED -> {
                if (phase == TailnetPhase.EXPIRED) {
                    FormNote(tailnetPhaseLabel(phase, leases), error = true)
                }
                if (!official) {
                    LabeledChoices(stringResource(R.string.field_login_method),
                        listOf(stringResource(R.string.login_method_browser), stringResource(R.string.field_auth_key)),
                        if (useAuthKey) 1 else 0, { onUseAuthKey(it == 1) }, enabled = enabled)
                }
                val loginWithKey = !official && useAuthKey
                if (loginWithKey) {
                    FormTextField(
                        authKey, onAuthKey, stringResource(R.string.field_auth_key),
                        error = authError, submitted = authSubmitted,
                        hint = stringResource(R.string.auth_key_hint), enabled = enabled,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (showAuthKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { RevealToggle(showAuthKey, enabled = enabled) { showAuthKey = !showAuthKey } },
                        modifier = Modifier.editorTarget(authTarget),
                    )
                }
                flow?.error?.let { FormNote(it, error = true) }
                MokeButton(onClick = { onLogin(loginWithKey) }, enabled = enabled, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(if (saveBeforeLogin) R.string.action_save_and_login else R.string.action_login))
                }
            }
            TailnetPhase.CONNECTING, TailnetPhase.WAITING_APPROVAL -> {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = RowPad, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (phase == TailnetPhase.CONNECTING) {
                        CircularProgressIndicator(modifier = Modifier.size(RowIcon), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurface)
                    } else {
                        RowGlyph(MokeIcons.Hub, tailnetPhaseColor(phase))
                    }
                    Text(tailnetPhaseLabel(phase, leases), Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge, color = tailnetPhaseColor(phase))
                }
                flow?.error?.let { FormNote(it, error = true) }
                if (phase == TailnetPhase.WAITING_APPROVAL) FormNote(stringResource(R.string.net_waiting_approval_hint))
                TextButton(onClick = onCancel, enabled = enabled) { Text(stringResource(R.string.action_cancel_login)) }
            }
            TailnetPhase.WAITING_BROWSER -> {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = RowPad, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowGlyph(MokeIcons.Hub, tailnetPhaseColor(phase))
                    Text(tailnetPhaseLabel(phase, leases), Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge, color = tailnetPhaseColor(phase))
                }
                flow?.error?.let { FormNote(it, error = true) }
                FormNote(stringResource(R.string.net_return_after_login))
                MokeButton(tonal = true, onClick = onReopen, enabled = enabled) { Text(stringResource(R.string.action_reopen_login)) }
                TextButton(onClick = onCancel, enabled = enabled) { Text(stringResource(R.string.action_cancel_login)) }
            }
            TailnetPhase.LOGGED_IN, TailnetPhase.ACTIVE -> {
                FormSectionHeader(stringResource(R.string.action_login))
                val detail = status?.let { listOf(it.loginName, it.tailnet).filter { s -> s.isNotBlank() }.distinct().joinToString(" · ") }.orEmpty()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = if (detail.isNotEmpty()) 56.dp else 48.dp).padding(horizontal = RowPad, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowGlyph(MokeIcons.Check, tailnetPhaseColor(phase))
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(tailnetPhaseLabel(phase, leases), style = MaterialTheme.typography.bodyLarge, color = tailnetPhaseColor(phase))
                        if (detail.isNotEmpty()) {
                            Text(dataText(detail), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (status != null && status.ips.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = RowPad, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RowGlyph(MokeIcons.Hub)
                        Text(
                            dataText(status.ips.joinToString("  ")),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f).padding(start = 14.dp),
                        )
                    }
                }
                flow?.error?.let { FormNote(it, error = true) }
                FormNote(stringResource(R.string.net_logged_in_hint))
                val logoutColor = MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 1f else 0.38f)
                Row(
                    Modifier.fillMaxWidth().clip(MokeShapes.card)
                        .clickable(enabled, role = Role.Button, onClick = onLogout)
                        .heightIn(min = 48.dp).padding(horizontal = RowPad),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowGlyph(MokeIcons.Close, logoutColor)
                    Text(stringResource(R.string.action_logout), Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge, color = logoutColor)
                }
            }
        }
    }
}
