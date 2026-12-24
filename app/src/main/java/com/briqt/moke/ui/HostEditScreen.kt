package com.briqt.moke.ui

import androidx.compose.ui.Alignment
import com.briqt.moke.ui.theme.MokeShapes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.DraftAuth
import com.briqt.moke.core.uniffi.DraftJump
import com.briqt.moke.core.uniffi.DraftNetwork
import com.briqt.moke.core.uniffi.DraftNetworkKind
import com.briqt.moke.core.uniffi.HostDraft
import com.briqt.moke.core.uniffi.HostDraftError
import com.briqt.moke.core.uniffi.LoadState
import com.briqt.moke.core.uniffi.checkHostDraft
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.summary
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.KeySummary
import com.briqt.moke.data.ListState
import com.briqt.moke.data.MAX_TAILNET_ENTRIES
import com.briqt.moke.data.NetworkSummary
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
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostEditScreen(
    initial: Host?,
    allHosts: List<HostSummary>,
    onSave: suspend (Host) -> StoreResult<Host>,
    onCancel: () -> Unit,
    savedFingerprint: (Host) -> String? = { null },
    /** Clears the shown fingerprint only; false means it changed meanwhile or was not saved. */
    onClearFingerprint: suspend (Host, String) -> Boolean = { _, _ -> false },
    networks: List<NetworkSummary> = emptyList(),
    networkLive: MokeViewModel.NetworkLive = MokeViewModel.NetworkLive(),
    networkEditor: @Composable (kind: NetworkKind, initial: NetworkSummary?, onClose: (String?) -> Unit) -> Unit = { _, _, _ -> },
    keys: List<KeySummary> = emptyList(),
    keyState: ListState<KeySummary> = ListState.Ready(keys),
    keyEditor: @Composable (initial: KeySummary?, mode: KeyCreateMode, onClose: (String?) -> Unit) -> Unit = { _, _, _ -> },
    loadDevices: suspend (NetworkSummary) -> List<TailnetDevice> = { emptyList() },
    onSaved: () -> Unit = {},
    networkState: ListState<NetworkSummary> = ListState.Ready(networks),
    hostStoreState: ListState<HostSummary> = ListState.Ready(allHosts),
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
    var editingNetwork by remember(base.id) { mutableStateOf<NetworkSummary?>(null) }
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
    val check = checkHostDraft(HostDraft(
        telnet = isTelnet, host = host, port = port, username = username,
        auth = DraftAuth.valueOf(authType.name), keyId = keyId, authenticationChosen = authenticationChosen,
        savedAuth = DraftAuth.valueOf(base.authType.name), savedKeyId = base.keyId, savedInlineKey = base.privateKeyPem.isNotBlank(),
        useMosh = useMosh, jumpHostId = jumpHostId, networkId = networkId, forwardPorts = forwardPorts,
        hosts = hostStoreState.loadState(), keys = keyState.loadState(), networks = networkState.loadState(),
        keyAvailable = selectedKey?.available,
        jump = jumpHost?.let { j ->
            DraftJump(j.isTelnet, j.jumpHostId.isNotEmpty(), j.usesKeyStore(),
                j.keyId.isNotBlank() && loadedKeys.any { it.id == j.keyId && it.available })
        },
        network = selectedNetwork?.let { DraftNetwork(DraftNetworkKind.valueOf(it.kind.name), it.proxyType.carriesUdp) },
    ))
    val keyMissing = check.keyMissing
    val keepLegacyInline = check.keepLegacyInline
    val legacyPem = if (keepLegacyInline) base.privateKeyPem else ""
    val legacyPass = if (keepLegacyInline) base.passphrase else ""
    val validPort = check.port
    // Slots: host, port, username, key, jump host, network, forward ports.
    val errors = check.errors.map { error ->
        error?.let { hostDraftErrorText(it, check.forward.invalid, selectedNetwork?.name.orEmpty()) }
    }
    val hostError = errors[0]
    val portError = errors[1]
    val usernameError = errors[2]
    val keyError = errors[3]
    val jumpError = errors[4]
    val networkError = errors[5]
    val keyFieldVisible = !isTelnet && authType == AuthType.KEY
    val jumpKeyError = check.errors[4] == HostDraftError.KEYS_UNREADABLE || check.errors[4] == HostDraftError.KEYS_LOADING
    val jumpSupport = jumpError.takeUnless {
        check.errors[4] == HostDraftError.HOSTS_UNREADABLE || (jumpKeyError && keyFieldVisible)
    }
    val showKeyDropdownError = keyError != null && keyState is ListState.Ready && (submitted || keyMissing)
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
            loginCommand = loginCommand.trim(), forwardPorts = check.forward.ports.joinToString(", "),
            group = group.trim(), persistence = persistence,
            tmuxSessionName = if (persistence == SessionPersistence.TMUX) base.tmuxSessionName else "",
            telnetCharset = telnetCharset, telnetBackspace = telnetBackspace,
        )
    }
    fun save() {
        if (submitting) return
        submitted = true
        failure = null
        val first = errors.indexOfFirst { it != null }
        if (first >= 0) {
            scope.launch { targets[first].reveal(first !in 3..5) }
            return
        }
        val draft = current()
        submitting = true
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
    var fingerprintReads by remember { mutableIntStateOf(0) }
    var fingerprintClearFailed by remember(fingerprintTarget?.host, fingerprintTarget?.port, fingerprintTarget?.fingerprintNamespace) { mutableStateOf(false) }
    val fingerprint = fingerprintReads.let { fingerprintTarget?.let(savedFingerprint) }
    var confirmFingerprint by remember(base.id) { mutableStateOf<Pair<Host, String>?>(null) }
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
    val tailnets = loadedNetworks.filter { it.kind == NetworkKind.TAILSCALE }
    EditorScaffold(
        title = stringResource(if (initial == null) R.string.add_host else R.string.host_edit_title),
        dirty = rawDraft() != baseline, submitting = submitting, onLeave = onCancel, onSave = ::save,
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 24.dp),
            maxWidth = 960.dp,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.editorTarget(targets[7])) {
                failure?.takeUnless { it == StoreFailure.UNREADABLE && hostStoreState == ListState.Unreadable }
                    ?.let { InfoNote(stringResource(storeFailureMessage(it)), error = true) }
                if (hostStoreState == ListState.Unreadable) InfoNote(stringResource(R.string.hosts_unreadable_title), error = true)
            }
            val main: @Composable ColumnScope.() -> Unit = {
            FormSectionHeader(stringResource(R.string.host_section_connection))
            MokeSegmentedChoices(
                options = listOf("SSH", "mosh", "Telnet"),
                selectedIndex = if (isTelnet) 2 else if (useMosh) 1 else 0,
                onSelect = { index ->
                    if (index < 2) {
                        useMosh = index == 1
                        if (isTelnet && port.trim() == "23") port = "22"
                        hostProtocol = HostProtocol.SSH
                    } else if (!isTelnet) {
                        hostProtocol = HostProtocol.TELNET
                        if (port.trim() == "22") port = "23"
                        choosingDevice = false
                    }
                },
                enabled = !submitting,
            )
            FieldGroup {
                // 地址与端口并排：端口只有几位数，独占一行是浪费。
                FieldPair({
                    FormTextField(host, { host = it }, stringResource(R.string.field_host), error = hostError, submitted = submitted,
                        enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        trailingIcon = if (tailnets.isNotEmpty() && jumpHostId.isEmpty()) { {
                            IconButton(onClick = { choosingDevice = true }, enabled = !submitting) {
                                Icon(MokeIcons.Devices, contentDescription = stringResource(R.string.tailnet_choose_device), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } } else null,
                        modifier = it.editorTarget(targets[0]))
                }, secondWidth = 96.dp) {
                    FormTextField(port, { port = it }, stringResource(R.string.field_port), error = portError, submitted = submitted,
                        enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), modifier = it.editorTarget(targets[1]))
                }
                if (!isTelnet) FormTextField(username, { username = it }, stringResource(R.string.field_username), error = usernameError, submitted = submitted,
                    enabled = !submitting, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[2]))
            }
            if (isTelnet) InfoNote(stringResource(R.string.telnet_cleartext_hint))
            if (!isTelnet) {
                val authOptions = listOf(AuthType.PASSWORD, AuthType.KEY, AuthType.TAILSCALE_SSH)
                MokeSegmentedChoices(
                    options = listOf(
                        stringResource(R.string.field_password),
                        stringResource(R.string.auth_key),
                        stringResource(R.string.auth_tailscale_ssh),
                    ),
                    selectedIndex = authOptions.indexOf(authType).coerceAtLeast(0),
                    onSelect = { authType = authOptions[it]; authenticationChosen = true },
                    enabled = !submitting,
                )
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
                                Icon(MokeIcons.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text(stringResource(R.string.key_copy_public), modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                } else {
                    Column(Modifier.editorTarget(targets[3])) {
                        InfoNote(keyError ?: stringResource(R.string.tailnet_ssh_hint), error = keyError != null && submitted)
                    }
                }
                FormSectionHeader(stringResource(R.string.host_persistence))
                val persistences = listOf(SessionPersistence.NONE, SessionPersistence.TMUX)
                MokeSegmentedChoices(
                    options = listOf(stringResource(R.string.persistence_none), stringResource(R.string.persistence_tmux)),
                    selectedIndex = persistences.indexOf(persistence).coerceAtLeast(0),
                    onSelect = { persistence = persistences[it] },
                    enabled = !submitting,
                )
            }
            }
            val rest: @Composable ColumnScope.() -> Unit = {
            FormSectionHeader(stringResource(R.string.host_section_name))
            // 名称与分组都短，并排放一行（同类表单的通行做法），省出一整行。
            FieldGroup {
                FieldPair({
                    FormTextField(label, { label = it }, stringResource(R.string.field_name), enabled = !submitting, modifier = it)
                }) {
                    EditableDropdownField(
                        label = stringResource(R.string.field_group), value = group, onValueChange = { if (!submitting) group = it },
                        options = loadedHosts.mapNotNull { it.group.trim().ifEmpty { null } }.distinct().sorted(), modifier = it,
                    )
                }
            }
            FormSectionHeader(stringResource(R.string.host_section_route))
            FieldGroup {
                Column(modifier = Modifier.editorTarget(targets[5])) {
                    RichDropdown(
                        label = stringResource(R.string.field_network), options = networkOptions, selectedId = networkId,
                        onSelect = { networkId = it; choosingDevice = false }, enabled = !submitting && jumpHostId.isEmpty() && networkState is ListState.Ready,
                        isError = networkError != null, missingTitle = if (networkState is ListState.Ready) stringResource(R.string.network_missing_option) else stringResource(R.string.field_network),
                        supportingText = networkError.takeIf { networkState is ListState.Ready },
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
                }
                if (jumpOptions.size > 1 || jumpHostId.isNotEmpty()) {
                    Column(modifier = Modifier.editorTarget(targets[4])) {
                        RichDropdown(label = stringResource(R.string.field_jump_host), options = jumpOptions, selectedId = jumpHostId,
                            onSelect = { jumpHostId = it; choosingDevice = false }, enabled = !submitting && hostStoreState is ListState.Ready,
                            isError = jumpError != null, missingTitle = if (hostStoreState is ListState.Ready) stringResource(R.string.badge_jump_deleted) else stringResource(R.string.field_jump_host), supportingText = jumpSupport)
                        if (jumpKeyError && !keyFieldVisible && keyState == ListState.Unreadable) {
                            TextButton(onClick = onRetryNetworks) { Text(stringResource(R.string.action_retry)) }
                        }
                        if (!isTelnet && useMosh && jumpHostId.isNotEmpty()) InfoNote(stringResource(R.string.mosh_jump_hint))
                    }
                }
            }
            if (jumpHost != null && !jumpHost.isTelnet && (jumpHost.networkId.isEmpty() || networkState is ListState.Ready)) {
                val via = when {
                    jumpHost.networkId.isEmpty() -> stringResource(R.string.network_direct)
                    else -> loadedNetworks.firstOrNull { it.id == jumpHost.networkId }?.name ?: stringResource(R.string.network_missing_option)
                }
                InfoNote(stringResource(R.string.network_via_jump, jumpHost.displayName, via))
            }
            // 不常用的放进「更多选项」：默认收起，填过内容或有待改的错误时自动展开。
            var moreOpen by remember(base.id) {
                mutableStateOf(
                    startupCommand.isNotBlank() || loginCommand.isNotBlank() || forwardPorts.isNotBlank() ||
                        telnetCharset != TelnetCharset.UTF_8 || telnetBackspace != TelnetBackspace.DEL
                )
            }
            val showMore = moreOpen || (submitted && errors[6] != null)
            ExpandRow(stringResource(R.string.host_more_options), showMore) { moreOpen = !showMore }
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
                if (!isTelnet && host.isNotBlank()) {
                    TextButton(onClick = { if (fingerprintTarget != null && fingerprint != null) confirmFingerprint = fingerprintTarget to fingerprint }, enabled = fingerprintTarget != null && fingerprint != null && !fingerprintCleared && !submitting, contentPadding = PaddingValues(0.dp)) {
                        Text(stringResource(R.string.hostkey_clear))
                    }
                    Text(when {
                        validPort == null -> stringResource(R.string.form_port_invalid)
                        fingerprintCleared -> stringResource(R.string.hostkey_cleared)
                        fingerprintClearFailed && fingerprint != null -> stringResource(R.string.hostkey_clear_failed) + "\n" + stringResource(R.string.hostkey_clear_hint, fingerprint)
                        fingerprint != null -> stringResource(R.string.hostkey_clear_hint, fingerprint)
                        else -> stringResource(R.string.hostkey_none)
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            }
            // Where both fit next to each other the whole form shows without scrolling.
            BoxWithConstraints {
                val gap = Arrangement.spacedBy(8.dp)
                if (maxWidth >= 640.dp && !largeText()) Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    Column(Modifier.weight(1f), gap, content = main)
                    Column(Modifier.weight(1f), gap, content = rest)
                } else Column(verticalArrangement = gap) { main(); rest() }
            }
        }
    }
    confirmFingerprint?.let { (target, shown) ->
        val network = target.fingerprintNamespace?.let { id ->
            loadedNetworks.firstOrNull { it.id == id }?.name
                ?: stringResource(R.string.network_missing_option).takeIf { networkState is ListState.Ready }
        }
        ConfirmDialog(title = stringResource(R.string.hostkey_clear),
            message = stringResource(R.string.hostkey_clear_confirm, listOfNotNull(KnownHosts.idOf(target.host, target.port), network).joinToString(" · ")),
            confirmLabel = stringResource(R.string.action_clear_fingerprint), destructive = true,
            onConfirm = {
                confirmFingerprint = null
                scope.launch {
                    val cleared = onClearFingerprint(target, shown)
                    fingerprintCleared = cleared
                    fingerprintClearFailed = !cleared
                    if (!cleared) fingerprintReads++
                }
            }, onDismiss = { confirmFingerprint = null })
    }
    if (choosingDevice && networkState is ListState.Ready && tailnets.isNotEmpty() && jumpHostId.isEmpty()) {
        var asked by remember { mutableStateOf<String?>(null) }
        val chosenNetwork = tailnets.firstOrNull { it.id == (asked ?: networkId) } ?: tailnets.first()
        TailnetDevicePicker(
            network = chosenNetwork,
            networks = tailnets,
            onNetwork = { asked = it.id },
            load = loadDevices,
            onSelect = select@{ device ->
                if (!choosingDevice || jumpHostId.isNotEmpty()) return@select
                val draft = base.copy(label = label, hostProtocol = hostProtocol, host = host, port = validPort ?: base.port, username = username,
                    authType = authType, password = password, keyId = keyId, privateKeyPem = legacyPem, networkId = networkId)
                val selected = selectTailnetDevice(draft, chosenNetwork.id, device, initial == null, automaticLabel, authenticationChosen)
                val generated = label.isBlank() || label == automaticLabel
                networkId = chosenNetwork.id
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
        FullScreenLayer {
            networkEditor(kind, editingNetwork) { savedId ->
                creatingNetwork = null; editingNetwork = null
                if (savedId != null) networkId = savedId
            }
        }
    }
    creatingKeyMode?.let { mode ->
        FullScreenLayer {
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

@Composable
private fun ExpandRow(text: String, open: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MokeShapes.card).clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = RowPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Icon(if (open) MokeIcons.KeyboardArrowUp else MokeIcons.KeyboardArrowDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

/** Two short fields share a line, evenly unless [secondWidth] is given; with large text each has its own. */
@Composable
private fun FieldPair(first: @Composable (Modifier) -> Unit, secondWidth: Dp? = null, second: @Composable (Modifier) -> Unit) {
    if (largeText()) {
        first(Modifier)
        second(Modifier)
    } else Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        first(Modifier.weight(1f))
        second(if (secondWidth != null) Modifier.width(secondWidth) else Modifier.weight(1f))
    }
}

@Composable
private fun RevealToggle(revealed: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(if (revealed) MokeIcons.VisibilityOff else MokeIcons.Visibility,
            contentDescription = stringResource(if (revealed) R.string.action_hide else R.string.action_reveal))
    }
}

private fun ListState<*>.loadState(): LoadState = when (this) {
    ListState.Loading -> LoadState.LOADING
    ListState.Unreadable -> LoadState.UNREADABLE
    is ListState.Ready -> LoadState.READY
}

@Composable
private fun hostDraftErrorText(error: HostDraftError, invalidPorts: List<String>, networkName: String): String = when (error) {
    HostDraftError.HOST_INVALID -> stringResource(R.string.form_host_invalid)
    HostDraftError.PORT_INVALID -> stringResource(R.string.form_port_invalid)
    HostDraftError.USERNAME_INVALID -> stringResource(R.string.form_username_invalid)
    HostDraftError.KEYS_LOADING -> stringResource(R.string.keys_loading)
    HostDraftError.KEYS_UNREADABLE -> stringResource(R.string.keys_unreadable)
    HostDraftError.KEY_MISSING -> stringResource(R.string.key_missing_error)
    HostDraftError.KEY_REQUIRED -> stringResource(R.string.form_key_required)
    HostDraftError.TAILNET_SSH_ROUTE -> stringResource(R.string.tailnet_ssh_route_hint)
    HostDraftError.ROUTE_LOADING -> stringResource(R.string.route_loading)
    HostDraftError.HOSTS_UNREADABLE -> stringResource(R.string.hosts_unreadable_title)
    HostDraftError.JUMP_MISSING -> stringResource(R.string.route_missing_jump)
    HostDraftError.JUMP_CHAIN -> stringResource(R.string.route_jump_chain)
    HostDraftError.JUMP_KEY_MISSING -> stringResource(R.string.route_missing_jump_key)
    HostDraftError.NETWORKS_LOADING -> stringResource(R.string.networks_loading)
    HostDraftError.NETWORKS_UNREADABLE -> stringResource(R.string.networks_unreadable)
    HostDraftError.NETWORK_MISSING -> stringResource(R.string.network_missing_error)
    HostDraftError.MOSH_NEEDS_UDP -> stringResource(R.string.mosh_needs_udp_network, networkName)
    HostDraftError.FORWARD_PORTS_INVALID -> stringResource(R.string.field_forward_ports_invalid, invalidPorts.joinToString(", "))
}
