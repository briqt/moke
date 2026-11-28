package com.briqt.moke.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.briqt.moke.R
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.ListState
import com.briqt.moke.data.MAX_TAILNET_ENTRIES
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.data.usesKeyStore
import com.briqt.moke.net.TailnetDevice
import com.briqt.moke.net.selectTailnetDevice
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.PortForwards
import com.briqt.moke.ui.theme.MokeMono
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostEditScreen(
    initial: Host?,
    allHosts: List<Host>,
    onSave: suspend (Host) -> StoreResult<Host>,
    onCancel: () -> Unit,
    savedFingerprint: (Host) -> String? = { null },
    onClearFingerprint: (Host) -> Unit = {},
    networks: List<NetworkEntry> = emptyList(),
    networkLive: MokeViewModel.NetworkLive = MokeViewModel.NetworkLive(),
    networkEditor: @Composable (kind: NetworkKind, initial: NetworkEntry?, onClose: (String?) -> Unit) -> Unit = { _, _, _ -> },
    keys: List<KeyEntry> = emptyList(),
    keyState: ListState<KeyEntry> = ListState.Ready(keys),
    keyEditor: @Composable (initial: KeyEntry?, mode: KeyCreateMode, onClose: (String?) -> Unit) -> Unit = { _, _, _ -> },
    loadDevices: suspend (NetworkEntry) -> List<TailnetDevice> = { emptyList() },
    onSaved: () -> Unit = {},
    networkState: ListState<NetworkEntry> = ListState.Ready(networks),
    hostStoreState: ListState<Host> = ListState.Ready(allHosts),
    onRetryNetworks: () -> Unit = {},
) {
    val context = LocalContext.current
    // In-memory only: stable IDs survive recomposition, not process recreation or saved-state serialization.
    val base = remember(initial?.id) { initial ?: Host() }
    var label by remember(base.id) { mutableStateOf(base.label) }
    var hostProtocol by remember(base.id) { mutableStateOf(base.hostProtocol) }
    var host by remember(base.id) { mutableStateOf(base.host) }
    var port by remember(base.id) { mutableStateOf(base.port.toString()) }
    var username by remember(base.id) { mutableStateOf(base.username) }
    var authType by remember(base.id) { mutableStateOf(base.authType) }
    var password by remember(base.id) { mutableStateOf(base.password) }
    var keyId by remember(base.id) { mutableStateOf(base.keyId) }
    var creatingKeyMode by remember(base.id) { mutableStateOf<KeyCreateMode?>(null) }
    var showPassword by remember(base.id) { mutableStateOf(false) }
    var useMosh by remember(base.id) { mutableStateOf(base.useMosh) }
    var jumpHostId by remember(base.id) { mutableStateOf(base.jumpHostId) }
    var networkId by remember(base.id) { mutableStateOf(base.networkId) }
    var creatingNetwork by remember(base.id) { mutableStateOf<NetworkKind?>(null) }
    var editingNetwork by remember(base.id) { mutableStateOf<NetworkEntry?>(null) }
    var choosingDevice by remember(base.id) { mutableStateOf(false) }
    var automaticLabel by remember(base.id) { mutableStateOf<String?>(null) }
    var authenticationChosen by remember(base.id) { mutableStateOf(false) }
    var startupCommand by remember(base.id) { mutableStateOf(base.startupCommand) }
    var loginCommand by remember(base.id) { mutableStateOf(base.loginCommand) }
    var forwardPorts by remember(base.id) { mutableStateOf(base.forwardPorts) }
    var group by remember(base.id) { mutableStateOf(base.group) }
    var persistence by remember(base.id) { mutableStateOf(base.persistence) }
    var telnetCharset by remember(base.id) { mutableStateOf(base.telnetCharset) }
    var telnetBackspace by remember(base.id) { mutableStateOf(base.telnetBackspace) }
    val isTelnet = hostProtocol == HostProtocol.TELNET
    var submitted by remember(base.id) { mutableStateOf(false) }
    var submitting by remember(base.id) { mutableStateOf(false) }
    var failure by remember(base.id) { mutableStateOf<StoreFailure?>(null) }
    val scope = rememberCoroutineScope()
    val targets = remember(base.id) { List(8) { EditorTarget() } }

    val loadedHosts = (hostStoreState as? ListState.Ready)?.items ?: allHosts
    val loadedNetworks = (networkState as? ListState.Ready)?.items ?: networks
    val loadedKeys = (keyState as? ListState.Ready)?.items ?: keys
    var adoptedMigratedKeyId by remember(base.id) { mutableStateOf("") }
    LaunchedEffect(loadedHosts, loadedKeys) {
        if (initial != null && !authenticationChosen && keyId.isEmpty() && base.privateKeyPem.isNotBlank()) {
            val migratedId = loadedHosts.firstOrNull { it.id == base.id }?.keyId.orEmpty()
            if (migratedId.isNotEmpty() && loadedKeys.any { it.id == migratedId }) {
                keyId = migratedId
                adoptedMigratedKeyId = migratedId
            }
        }
    }
    val jumpHost = loadedHosts.firstOrNull { it.id == jumpHostId && it.id != base.id }
    val selectedNetwork = loadedNetworks.firstOrNull { it.id == networkId }
    val selectedKey = loadedKeys.firstOrNull { it.id == keyId }
    val jumpMissing = hostStoreState is ListState.Ready && jumpHostId.isNotEmpty() && (jumpHost == null || jumpHost.isTelnet)
    val networkMissing = networkState is ListState.Ready && networkId.isNotEmpty() && selectedNetwork == null && jumpHostId.isEmpty()
    val keyMissing = !isTelnet && keyState is ListState.Ready && keyId.isNotEmpty() && (selectedKey == null || selectedKey.privateKeyPem.isBlank())
    val keepLegacyInline = !isTelnet && authType == AuthType.KEY && keyId.isEmpty()
    val legacyPem = if (keepLegacyInline) base.privateKeyPem else ""
    val legacyPass = if (keepLegacyInline) base.passphrase else ""
    val moshNoUdp = !isTelnet && useMosh && jumpHostId.isEmpty() && selectedNetwork?.kind == NetworkKind.PROXY && !selectedNetwork.proxyType.carriesUdp
    val validPort = FormValidation.port(port)
    val forwardInvalid = if (isTelnet) emptyList() else PortForwards.parsePorts(forwardPorts).invalid
    val hostError = if (!FormValidation.host(host)) stringResource(R.string.form_host_invalid) else null
    val portError = if (validPort == null) stringResource(R.string.form_port_invalid) else null
    val usernameError = if (isTelnet) null else if (username.isBlank() || username.any { it.isISOControl() }) stringResource(R.string.form_username_invalid) else null
    val keyError = if (isTelnet) null else when {
        authType == AuthType.KEY && keyState == ListState.Loading -> stringResource(R.string.keys_loading)
        authType == AuthType.KEY && keyState == ListState.Unreadable -> stringResource(R.string.keys_unreadable)
        authType == AuthType.KEY && keyMissing -> stringResource(R.string.key_missing_error)
        authType == AuthType.KEY && keyId.isBlank() && legacyPem.isBlank() -> stringResource(R.string.form_key_required)
        authType == AuthType.TAILSCALE_SSH && (jumpHostId.isNotEmpty() || selectedNetwork?.kind != NetworkKind.TAILSCALE || validPort != 22) ->
            stringResource(R.string.tailnet_ssh_route_hint)
        else -> null
    }
    val showKeyDropdownError = keyError != null && keyState is ListState.Ready && (submitted || keyMissing)
    val jumpNeedsKey = jumpHost != null && !jumpHost.isTelnet && jumpHost.jumpHostId.isEmpty() && jumpHost.usesKeyStore()
    val jumpKeyMissing = jumpNeedsKey && keyState is ListState.Ready &&
        (jumpHost.keyId.isBlank() || loadedKeys.none { it.id == jumpHost.keyId && it.privateKeyPem.isNotBlank() })
    val jumpError = when {
        jumpHostId.isNotEmpty() && hostStoreState == ListState.Loading -> stringResource(R.string.route_loading)
        jumpHostId.isNotEmpty() && hostStoreState == ListState.Unreadable -> stringResource(R.string.hosts_unreadable_title)
        jumpMissing -> stringResource(R.string.route_missing_jump)
        jumpHost?.jumpHostId?.isNotEmpty() == true -> stringResource(R.string.route_jump_chain)
        jumpNeedsKey && keyState == ListState.Loading -> stringResource(R.string.keys_loading)
        jumpNeedsKey && keyState == ListState.Unreadable -> stringResource(R.string.keys_unreadable)
        jumpKeyMissing -> stringResource(R.string.route_missing_jump_key)
        else -> null
    }
    val networkError = when {
        jumpHostId.isNotEmpty() -> null
        networkId.isNotEmpty() && networkState == ListState.Loading -> stringResource(R.string.networks_loading)
        networkId.isNotEmpty() && networkState == ListState.Unreadable -> stringResource(R.string.networks_unreadable)
        networkMissing -> stringResource(R.string.network_missing_error)
        moshNoUdp -> stringResource(R.string.mosh_needs_udp_network, selectedNetwork.name)
        else -> null
    }
    val errors = listOf(hostError, portError, usernameError, keyError, jumpError, networkError,
        if (forwardInvalid.isNotEmpty()) stringResource(R.string.field_forward_ports_invalid, forwardInvalid.joinToString(", ")) else null)
    fun rawDraft(): List<Any?> {
        val draftKeyId = if (adoptedMigratedKeyId.isNotEmpty() && keyId == adoptedMigratedKeyId) base.keyId else keyId
        return listOf(label, hostProtocol, host, port, username, authType, password, draftKeyId, useMosh,
            jumpHostId, networkId, startupCommand, loginCommand, forwardPorts, group, persistence, telnetCharset, telnetBackspace)
    }
    val baseline = remember(base.id) { rawDraft() }
    fun current(): Host = if (isTelnet) {
        base.copy(
            label = label.trim(),
            hostProtocol = HostProtocol.TELNET,
            host = host.trim(),
            port = requireNotNull(validPort),
            username = "",
            authType = AuthType.PASSWORD,
            password = "",
            keyId = "",
            privateKeyPem = "",
            passphrase = "",
            useMosh = false,
            jumpHostId = jumpHostId,
            networkId = networkId,
            startupCommand = "",
            loginCommand = loginCommand.trim(),
            forwardPorts = "",
            group = group.trim(),
            persistence = SessionPersistence.NONE,
            tmuxSessionName = "",
            tmuxTargetStamp = "",
            telnetCharset = telnetCharset,
            telnetBackspace = telnetBackspace,
        )
    } else {
        base.copy(
            label = label.trim(), hostProtocol = HostProtocol.SSH, host = host.trim(), port = requireNotNull(validPort), username = username.trim(),
            authType = authType, password = password, keyId = keyId, privateKeyPem = legacyPem, passphrase = legacyPass,
            useMosh = useMosh, jumpHostId = jumpHostId, networkId = networkId, startupCommand = startupCommand.trim(),
            loginCommand = loginCommand.trim(), forwardPorts = PortForwards.parsePorts(forwardPorts).ports.joinToString(", "),
            group = group.trim(), persistence = persistence,
            tmuxSessionName = if (persistence == SessionPersistence.TMUX) base.tmuxSessionName else "",
            telnetCharset = telnetCharset, telnetBackspace = telnetBackspace,
        )
    }
    fun save() {
        if (submitting) return
        submitted = true
        val first = errors.indexOfFirst { it != null }
        if (first >= 0) {
            scope.launch { targets[first].reveal(first !in 3..5) }
            return
        }
        val draft = current()
        submitting = true
        failure = null
        scope.launch {
            try {
                val result = onSave(draft)
                currentCoroutineContext().ensureActive()
                when (result) {
                    is StoreResult.Saved -> onSaved()
                    is StoreResult.Failed -> { failure = result.reason; targets[7].reveal(false) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failure = StoreFailure.IO
                targets[7].reveal(false)
            } finally { submitting = false }
        }
    }
    val fingerprintTarget = if (!isTelnet && validPort != null && FormValidation.host(host)) current() else null
    val fingerprint = fingerprintTarget?.let(savedFingerprint)
    var confirmFingerprint by remember(base.id) { mutableStateOf<Host?>(null) }
    var fingerprintCleared by remember(fingerprintTarget?.host, fingerprintTarget?.port, fingerprintTarget?.fingerprintNamespace) { mutableStateOf(false) }
    val notLoggedIn = stringResource(R.string.net_state_not_logged_in)
    val errorColor = MaterialTheme.colorScheme.error
    val jumpOptions = listOf(DropdownOption("", stringResource(R.string.jump_none))) +
        loadedHosts.filter { it.id != base.id && !it.isTelnet }.map {
            DropdownOption(it.id, it.displayName, "${it.username}@${it.host}:${it.port}")
        }
    val networkOptions = listOf(DropdownOption("", stringResource(R.string.network_direct), stringResource(R.string.network_direct_desc))) + loadedNetworks.sortedBy { it.kind }.map {
        DropdownOption(it.id, it.name, networkSubtitle(it), tags = if (it.kind == NetworkKind.TAILSCALE && networkLive.loggedIn[it.id] == false) listOf(BadgeSpec(notLoggedIn, errorColor)) else emptyList())
    }
    val keyOptions = loadedKeys.map { k ->
        val sub = buildAnnotatedString {
            if (k.algorithmLabel.isNotBlank()) append(k.algorithmLabel)
            if (k.fingerprint.isNotBlank()) {
                if (length > 0) append(" · ")
                pushStyle(SpanStyle(fontFamily = MokeMono))
                append(k.fingerprint)
                pop()
            }
        }
        DropdownOption(
            id = k.id,
            title = k.name,
            subtitle = sub.text.ifEmpty { null },
            annotatedSubtitle = sub.takeIf { it.isNotEmpty() },
        )
    }
    EditorScaffold(
        title = stringResource(if (initial == null) R.string.add_host else R.string.host_edit_title),
        dirty = rawDraft() != baseline, submitting = submitting, onLeave = onCancel, onSave = ::save,
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.editorTarget(targets[7])) {
                failure?.let { InfoNote(stringResource(R.string.store_save_failed) + "\n" + stringResource(storeFailureMessage(it)), error = true) }
                if (hostStoreState == ListState.Unreadable) InfoNote(stringResource(R.string.hosts_unreadable_title), error = true)
            }
            // 名称与分组都短，并排放一行（同类表单的通行做法），省出一整行。
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FormTextField(label, { label = it }, stringResource(R.string.field_name), enabled = !submitting, modifier = Modifier.weight(1f))
                EditableDropdownField(
                    label = stringResource(R.string.field_group), value = group, onValueChange = { if (!submitting) group = it },
                    options = loadedHosts.mapNotNull { it.group.trim().ifEmpty { null } }.distinct().sorted(), modifier = Modifier.weight(1f),
                )
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !isTelnet,
                    onClick = {
                        if (isTelnet) {
                            hostProtocol = HostProtocol.SSH
                            if (port.trim() == "23") port = "22"
                        }
                    },
                    enabled = !submitting,
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                ) { Text("SSH") }
                SegmentedButton(
                    selected = isTelnet,
                    onClick = {
                        if (!isTelnet) {
                            hostProtocol = HostProtocol.TELNET
                            if (port.trim() == "22") port = "23"
                            choosingDevice = false
                        }
                    },
                    enabled = !submitting,
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                ) { Text("Telnet") }
            }
            if (isTelnet) {
                InfoNote(stringResource(R.string.telnet_cleartext_hint))
            }
            if (jumpOptions.size > 1 || jumpHostId.isNotEmpty()) {
                Column(modifier = Modifier.editorTarget(targets[4])) {
                    RichDropdown(label = stringResource(R.string.field_jump_host), options = jumpOptions, selectedId = jumpHostId,
                        onSelect = { jumpHostId = it; choosingDevice = false }, enabled = !submitting && hostStoreState is ListState.Ready,
                        isError = jumpError != null, missingTitle = if (hostStoreState is ListState.Ready) stringResource(R.string.badge_jump_deleted) else stringResource(R.string.field_jump_host), supportingText = jumpError)
                    if (!isTelnet && useMosh && jumpHostId.isNotEmpty()) InfoNote(stringResource(R.string.mosh_jump_hint))
                }
            }
            Column(modifier = Modifier.editorTarget(targets[5])) {
                RichDropdown(
                    label = stringResource(R.string.field_network), options = networkOptions, selectedId = networkId,
                    onSelect = { networkId = it; choosingDevice = false }, enabled = !submitting && jumpHostId.isEmpty() && networkState is ListState.Ready,
                    isError = networkError != null, missingTitle = if (networkState is ListState.Ready) stringResource(R.string.network_missing_option) else stringResource(R.string.field_network), supportingText = networkError,
                    footer = { dismiss ->
                        val limit = loadedNetworks.count { it.kind == NetworkKind.TAILSCALE } >= MAX_TAILNET_ENTRIES
                        DropdownMenuItem(text = { Text(stringResource(R.string.network_new_tailnet_item)) }, enabled = !limit,
                            onClick = { dismiss(); editingNetwork = null; creatingNetwork = NetworkKind.TAILSCALE })
                        if (limit) Text(stringResource(R.string.tailnet_limit, MAX_TAILNET_ENTRIES), modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                        DropdownMenuItem(text = { Text(stringResource(R.string.network_new_proxy_item)) }, onClick = { dismiss(); editingNetwork = null; creatingNetwork = NetworkKind.PROXY })
                    },
                )
                if (networkState == ListState.Loading) InfoNote(stringResource(R.string.networks_loading))
                if (networkState == ListState.Unreadable) {
                    InfoNote(stringResource(R.string.networks_unreadable), error = true)
                    TextButton(onClick = onRetryNetworks) { Text(stringResource(R.string.action_retry)) }
                }
                if (selectedNetwork?.kind == NetworkKind.TAILSCALE && jumpHostId.isEmpty()) {
                    TextButton(onClick = { choosingDevice = true }, enabled = !submitting && networkState is ListState.Ready, contentPadding = PaddingValues(horizontal = 0.dp)) {
                        Text(stringResource(R.string.tailnet_choose_device))
                    }
                }
            }
            if (jumpHost != null && !jumpHost.isTelnet) {
                val via = when {
                    jumpHost.networkId.isEmpty() -> stringResource(R.string.network_direct)
                    networkState == ListState.Loading -> stringResource(R.string.networks_loading)
                    networkState == ListState.Unreadable -> stringResource(R.string.networks_unreadable)
                    else -> loadedNetworks.firstOrNull { it.id == jumpHost.networkId }?.name ?: stringResource(R.string.network_missing_option)
                }
                InfoNote(stringResource(R.string.network_via_jump, jumpHost.displayName, via))
            }
            // 地址与端口并排：端口只有几位数，独占一行是浪费。
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FormTextField(host, { host = it }, stringResource(R.string.field_host), error = hostError, submitted = submitted,
                    enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = Modifier.weight(1f).editorTarget(targets[0]))
                FormTextField(port, { port = it }, stringResource(R.string.field_port), error = portError, submitted = submitted,
                    enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), modifier = Modifier.width(96.dp).editorTarget(targets[1]))
            }
            if (!isTelnet) {
                FormTextField(username, { username = it }, stringResource(R.string.field_username), error = usernameError, submitted = submitted,
                    enabled = !submitting, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[2]))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = authType == AuthType.PASSWORD, onClick = { authType = AuthType.PASSWORD; authenticationChosen = true }, enabled = !submitting, label = { Text(stringResource(R.string.field_password)) })
                    FilterChip(selected = authType == AuthType.KEY, onClick = { authType = AuthType.KEY; authenticationChosen = true }, enabled = !submitting, label = { Text(stringResource(R.string.auth_key)) })
                    FilterChip(selected = authType == AuthType.TAILSCALE_SSH, onClick = { authType = AuthType.TAILSCALE_SSH; authenticationChosen = true }, enabled = !submitting, label = { Text(stringResource(R.string.auth_tailscale_ssh)) })
                }
                if (authType == AuthType.PASSWORD) {
                    FormTextField(password, { password = it; authenticationChosen = true }, stringResource(R.string.field_password), enabled = !submitting,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { RevealToggle(showPassword) { showPassword = !showPassword } })
                } else if (authType == AuthType.KEY) {
                    Column(modifier = Modifier.editorTarget(targets[3])) {
                        RichDropdown(
                            label = stringResource(R.string.field_private_key),
                            options = keyOptions,
                            selectedId = keyId,
                            onSelect = { keyId = it; authenticationChosen = true },
                            enabled = !submitting && keyState is ListState.Ready,
                            isError = showKeyDropdownError,
                            missingTitle = when {
                                keyMissing -> stringResource(R.string.badge_key_deleted)
                                else -> stringResource(R.string.key_select_placeholder)
                            },
                            supportingText = keyError.takeIf { showKeyDropdownError },
                            footer = { dismiss ->
                                if (keyOptions.isNotEmpty()) androidx.compose.material3.HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.key_new_generate_item)) },
                                    onClick = { dismiss(); creatingKeyMode = KeyCreateMode.GENERATE },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.key_new_import_item)) },
                                    onClick = { dismiss(); creatingKeyMode = KeyCreateMode.IMPORT },
                                )
                            },
                        )
                        if (keyState == ListState.Loading) InfoNote(stringResource(R.string.keys_loading))
                        if (keyState == ListState.Unreadable) {
                            InfoNote(stringResource(R.string.keys_unreadable), error = true)
                            TextButton(onClick = onRetryNetworks) { Text(stringResource(R.string.action_retry)) }
                        }
                        if (selectedKey != null && selectedKey.publicKey.isNotBlank()) {
                            TextButton(
                                onClick = { copyPublicKey(context, selectedKey.publicKey) },
                                enabled = !submitting,
                                contentPadding = PaddingValues(horizontal = 0.dp),
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text(stringResource(R.string.key_copy_public), modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                } else {
                    Column(Modifier.editorTarget(targets[3])) {
                        InfoNote(keyError ?: stringResource(R.string.tailnet_ssh_hint), error = keyError != null && submitted)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.label_protocol), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(selected = !useMosh, onClick = { useMosh = false }, enabled = !submitting, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("SSH") }
                        SegmentedButton(selected = useMosh, onClick = { useMosh = true }, enabled = !submitting, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("mosh") }
                    }
                }
                RichDropdown(label = stringResource(R.string.host_persistence), options = listOf(
                    DropdownOption(SessionPersistence.NONE.name, stringResource(R.string.persistence_none)),
                    DropdownOption(SessionPersistence.TMUX.name, stringResource(R.string.persistence_tmux))),
                    selectedId = persistence.name, onSelect = { persistence = SessionPersistence.valueOf(it) }, enabled = !submitting)
            }
            // 不常用的放进「更多选项」：默认收起，填过内容或有待改的错误时自动展开。
            var moreOpen by remember(base.id) {
                mutableStateOf(
                    startupCommand.isNotBlank() || loginCommand.isNotBlank() || forwardPorts.isNotBlank() ||
                        telnetCharset != TelnetCharset.UTF_8 || telnetBackspace != TelnetBackspace.DEL
                )
            }
            val showMore = moreOpen || (submitted && errors[6] != null)
            TextButton(onClick = { moreOpen = !showMore }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Text(stringResource(R.string.host_more_options))
                Icon(if (showMore) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            if (showMore) {
                if (isTelnet) {
                    RichDropdown(
                        label = stringResource(R.string.field_telnet_charset),
                        options = listOf(
                            DropdownOption(TelnetCharset.UTF_8.name, stringResource(R.string.telnet_charset_utf8)),
                            DropdownOption(TelnetCharset.GB18030.name, stringResource(R.string.telnet_charset_gb18030)),
                        ),
                        selectedId = telnetCharset.name,
                        onSelect = { telnetCharset = TelnetCharset.valueOf(it) },
                        enabled = !submitting,
                    )
                    RichDropdown(
                        label = stringResource(R.string.field_telnet_backspace),
                        options = listOf(
                            DropdownOption(TelnetBackspace.DEL.name, stringResource(R.string.telnet_backspace_del), stringResource(R.string.telnet_backspace_del_desc)),
                            DropdownOption(TelnetBackspace.CTRL_H.name, stringResource(R.string.telnet_backspace_ctrl_h), stringResource(R.string.telnet_backspace_ctrl_h_desc)),
                        ),
                        selectedId = telnetBackspace.name,
                        onSelect = { telnetBackspace = TelnetBackspace.valueOf(it) },
                        enabled = !submitting,
                    )
                    FormTextField(loginCommand, { loginCommand = it }, stringResource(R.string.field_login_command), enabled = !submitting,
                        hint = stringResource(R.string.login_command_hint), singleLine = false, maxLines = 6)
                } else {
                    FormTextField(startupCommand, { startupCommand = it }, stringResource(R.string.field_startup_command),
                        enabled = !submitting && persistence != SessionPersistence.TMUX,
                        hint = stringResource(if (persistence == SessionPersistence.TMUX) R.string.startup_command_tmux_note else R.string.startup_command_hint))
                    FormTextField(loginCommand, { loginCommand = it }, stringResource(R.string.field_login_command), enabled = !submitting,
                        hint = stringResource(R.string.login_command_hint), singleLine = false, maxLines = 6)
                    FormTextField(forwardPorts, { forwardPorts = it }, stringResource(R.string.field_forward_ports), enabled = !submitting,
                        error = errors[6], submitted = submitted, hint = stringResource(R.string.field_forward_ports_hint), modifier = Modifier.editorTarget(targets[6]))
                }
            }
            if (!isTelnet && host.isNotBlank()) {
                TextButton(onClick = { confirmFingerprint = fingerprintTarget }, enabled = fingerprintTarget != null && fingerprint != null && !fingerprintCleared && !submitting, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.hostkey_clear))
                }
                Text(when {
                    validPort == null -> stringResource(R.string.form_port_invalid)
                    fingerprintCleared -> stringResource(R.string.hostkey_cleared)
                    fingerprint != null -> stringResource(R.string.hostkey_clear_hint, fingerprint)
                    else -> stringResource(R.string.hostkey_none)
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    confirmFingerprint?.let { target ->
        ConfirmDialog(title = stringResource(R.string.hostkey_clear), message = KnownHosts.idOf(target.host, target.port, target.fingerprintNamespace),
            confirmLabel = stringResource(R.string.action_clear_fingerprint), destructive = true,
            onConfirm = { onClearFingerprint(target); confirmFingerprint = null; fingerprintCleared = true }, onDismiss = { confirmFingerprint = null })
    }
    if (choosingDevice && networkState is ListState.Ready && selectedNetwork?.kind == NetworkKind.TAILSCALE && jumpHostId.isEmpty()) {
        val chosenNetwork = selectedNetwork
        TailnetDevicePicker(
            network = chosenNetwork,
            load = loadDevices,
            onSelect = select@{ device ->
                if (!choosingDevice || networkId != chosenNetwork.id || jumpHostId.isNotEmpty()) return@select
                val draft = base.copy(label = label, hostProtocol = hostProtocol, host = host, port = validPort ?: base.port, username = username,
                    authType = authType, password = password, keyId = keyId, privateKeyPem = legacyPem, networkId = networkId)
                val selected = selectTailnetDevice(draft, chosenNetwork.id, device, initial == null, automaticLabel, authenticationChosen)
                val generated = label.isBlank() || label == automaticLabel
                host = selected.host
                label = selected.label
                if (generated) automaticLabel = selected.label
                if (!isTelnet && initial == null && !authenticationChosen && draft.password.isEmpty() && draft.keyId.isBlank() && draft.privateKeyPem.isBlank() && device.tailscaleSsh) {
                    port = selected.port.toString()
                }
                if (!isTelnet) authType = selected.authType
                choosingDevice = false
            },
            onOpenNetwork = { choosingDevice = false; editingNetwork = chosenNetwork; creatingNetwork = chosenNetwork.kind },
            onDismiss = { choosingDevice = false },
        )
    }
    creatingNetwork?.let { kind ->
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnBackPress = false, dismissOnClickOutside = false)) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                networkEditor(kind, editingNetwork) { savedId ->
                    creatingNetwork = null; editingNetwork = null
                    if (savedId != null) networkId = savedId
                }
            }
        }
    }
    creatingKeyMode?.let { mode ->
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnBackPress = false, dismissOnClickOutside = false)) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                keyEditor(null, mode) { savedId ->
                    creatingKeyMode = null
                    if (savedId != null) {
                        keyId = savedId
                        authenticationChosen = true
                    }
                }
            }
        }
    }
}

@Composable
private fun RevealToggle(revealed: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(if (revealed) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = stringResource(if (revealed) R.string.action_hide else R.string.action_reveal))
    }
}
