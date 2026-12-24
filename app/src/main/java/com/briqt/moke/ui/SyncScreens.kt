package com.briqt.moke.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.R
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.core.uniffi.RestoreOverall
import com.briqt.moke.sync.ApplyResult
import com.briqt.moke.sync.StepOutcome
import com.briqt.moke.sync.StepReason
import com.briqt.moke.sync.BackupName
import com.briqt.moke.sync.OpenOutcome
import com.briqt.moke.sync.RemoteBackup
import com.briqt.moke.sync.RemoteFile
import com.briqt.moke.sync.RestoreCategory
import com.briqt.moke.sync.RestoreMode
import com.briqt.moke.sync.BackupPreview
import com.briqt.moke.sync.BackupFile
import com.briqt.moke.sync.Downloaded
import com.briqt.moke.sync.SyncError
import com.briqt.moke.sync.SyncOutcome
import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.sync.WebDavFailure
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.fitting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What to tell about a deletion once the page that asked for it is left, or null when the list says it all. */
internal fun deletionNotice(result: SyncOutcome<RemoteBackup?>): Int? = when (result) {
    is SyncOutcome.Ok -> result.value?.let { if (it.file.etag != null) R.string.sync_delete_replaced else R.string.sync_delete_unverified }
    is SyncOutcome.Failed -> when ((result.error as? SyncError.WebDav)?.failure) {
        WebDavFailure.NETWORK -> R.string.sync_delete_unanswered
        WebDavFailure.CHANGED -> R.string.sync_delete_unverified
        else -> null
    }
}

/** 备份与恢复失败 → 文案。 */
@Composable
fun syncErrorText(error: SyncError): String = when (error) {
    SyncError.LocalUnreadable -> stringResource(R.string.sync_err_local_unreadable)
    SyncError.NotConfigured -> stringResource(R.string.sync_err_not_configured)
    SyncError.Unavailable -> stringResource(R.string.sync_err_unavailable)
    SyncError.Storage -> stringResource(R.string.sync_err_storage)
    SyncError.Unconfirmed -> stringResource(R.string.sync_err_unconfirmed)
    is SyncError.WebDav -> when (error.failure) {
        WebDavFailure.INVALID_URL -> stringResource(R.string.sync_err_invalid_url)
        WebDavFailure.AUTH -> stringResource(R.string.sync_err_auth)
        WebDavFailure.FORBIDDEN -> stringResource(R.string.sync_err_forbidden)
        WebDavFailure.NOT_FOUND -> stringResource(R.string.sync_err_not_found)
        WebDavFailure.QUOTA -> stringResource(R.string.sync_err_quota)
        WebDavFailure.CERTIFICATE -> stringResource(R.string.sync_err_certificate)
        WebDavFailure.NETWORK -> stringResource(R.string.sync_err_network)
        WebDavFailure.SERVER -> stringResource(R.string.sync_err_server, error.status)
        WebDavFailure.PROTOCOL -> stringResource(R.string.sync_err_protocol)
        WebDavFailure.TOO_LARGE -> stringResource(R.string.sync_err_too_large)
        WebDavFailure.CHANGED -> stringResource(R.string.sync_err_changed)
    }
}

/** Only show the server and configured folder. The base URL may contain account details. */
internal fun backupLocation(config: WebDavConfig): String? {
    val server = config.url.toHttpUrlOrNull() ?: return null
    val host = if (':' in server.host) "[${server.host}]" else server.host
    val port = if (server.port == 443) "" else ":${server.port}"
    val folder = config.directory.split('/').filter { it.isNotBlank() }.joinToString("/", prefix = "/")
    return "$host$port · $folder"
}

@Composable
internal fun syncSummary(settings: SyncSettings?): String {
    val location = remember(settings) { settings?.let { backupLocation(it.webDav) } }
        ?: return stringResource(R.string.menu_sync_off)
    val millis = settings?.lastBackupMillis ?: return location
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val time = remember(millis, locale, zone) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale).withZone(zone).format(Instant.ofEpochMilli(millis))
    }
    return stringResource(R.string.menu_sync_last_backup, location, time)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SyncTopBar(
    title: String,
    onBack: (() -> Unit)?,
    subtitle: String? = null,
    actions: @Composable () -> Unit = {},
) {
    TopAppBar(
        title = {
            Column {
                Text(
                    title,
                    style = if (subtitle != null) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    modifier = Modifier.horizontalScroll(rememberScrollState()).semantics { heading() },
                )
                if (subtitle != null) {
                    Text(
                        dataText(subtitle),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    )
                }
            }
        },
        navigationIcon = { BackButton(onBack) },
        actions = { actions() },
        expandedHeight = if (subtitle != null) {
            MokeDimens.topBarHeight.fitting(MaterialTheme.typography.titleSmall, MaterialTheme.typography.labelMedium, around = 4.dp)
        } else {
            MokeDimens.topBarHeight
        },
        colors = mokeTopBarColors(),
    )
}

@Composable
private fun platformLabel(platform: String): String = if (platform == BackupName.PLATFORM_ANDROID) "Android" else platform

/** 「2026年11月15日 14:30 · Android · v0.2.2」（随应用语言）。名字解析不了时为 null：标题已经是文件名。 */
@Composable
fun backupSubtitle(b: RemoteBackup): String? {
    val locale = LocalConfiguration.current.locales[0]
    val p = b.parsed ?: return null
    val time = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale).format(p.time)
    return listOf(time, platformLabel(p.platform), "v" + p.version).joinToString(" · ")
}

private sealed interface Listing {
    data object Loading : Listing
    data class Ready(val items: List<RemoteBackup>) : Listing
    data class Failed(val error: SyncError) : Listing
}

/** 设置 → 配置备份：WebDAV 服务一行、上传按钮、远端备份列表（单击进详情）。 */
@Composable
fun SyncScreen(
    state: MokeViewModel.SyncSettingsState,
    deleting: Boolean,
    onList: suspend () -> SyncOutcome<List<RemoteBackup>>,
    onUpload: suspend () -> SyncOutcome<String>,
    onRetryConfig: () -> Unit,
    onSetup: () -> Unit,
    onOpen: (RemoteBackup) -> Unit,
    onBack: (() -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val settings = (state as? MokeViewModel.SyncSettingsState.Ready)?.settings
    var listing by remember { mutableStateOf<Listing>(Listing.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var uploading by remember { mutableStateOf(false) }
    var uploadNote by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var uploadError by remember { mutableStateOf<SyncError?>(null) }

    // The list is only asked for once a deletion has ended that goes on from a page that was left.
    LaunchedEffect(settings?.webDav, reload, deleting) {
        if (settings == null) return@LaunchedEffect
        listing = Listing.Loading
        if (deleting) return@LaunchedEffect
        listing = when (val r = onList()) {
            is SyncOutcome.Ok -> Listing.Ready(r.value)
            is SyncOutcome.Failed -> Listing.Failed(r.error)
        }
    }

    Scaffold(topBar = {
        SyncTopBar(stringResource(R.string.menu_sync), onBack) {
            if (settings != null) IconButton(onClick = { reload++ }, enabled = !uploading && listing !is Listing.Loading) {
                Icon(MokeIcons.Refresh, contentDescription = stringResource(R.string.action_refresh))
            }
        }
    }) { padding ->
        when {
            state is MokeViewModel.SyncSettingsState.Loading -> Unit
            state is MokeViewModel.SyncSettingsState.Unreadable -> SyncEmpty(
                padding, onSetup,
                title = R.string.sync_config_unreadable,
                hint = if (state.damaged) R.string.sync_config_damaged_hint else R.string.sync_config_unreadable_hint,
                onRetry = onRetryConfig.takeUnless { state.damaged },
            )
            settings == null -> SyncEmpty(padding, onSetup)
            else -> CenteredScrollColumn(
                contentPadding = padding,
            ) {
                val webdavSummary = listOfNotNull(
                    settings.webDav.username.takeIf { it.isNotBlank() },
                    settings.webDav.url.toHttpUrlOrNull()?.host,
                ).joinToString(" · ")
                ListRow(
                    mark = { RowGlyph(MokeIcons.Cloud) },
                    title = "WebDAV",
                    subtitle = webdavSummary.takeIf { it.isNotEmpty() }?.let { dataText(it) },
                    onClick = onSetup,
                )
                val lastBackupSubtitle = settings.lastBackupMillis?.let { millis ->
                    val locale = LocalConfiguration.current.locales[0]
                    val zone = ZoneId.systemDefault()
                    val time = remember(millis, locale, zone) {
                        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                            .withLocale(locale).withZone(zone).format(Instant.ofEpochMilli(millis))
                    }
                    val formatted = stringResource(R.string.sync_last_backup, time)
                    buildAnnotatedString {
                        append(formatted)
                        val start = formatted.indexOf(time)
                        if (start >= 0) {
                            addStyle(SpanStyle(fontFamily = MokeMono, fontSize = 12.sp), start, start + time.length)
                        }
                    }
                }
                fun upload() {
                    if (uploading || listing is Listing.Loading) return
                    uploading = true
                    uploadNote = null
                    uploadError = null
                    scope.launch {
                        when (val r = onUpload()) {
                            is SyncOutcome.Ok -> { uploadNote = r.value to true; reload++ }
                            is SyncOutcome.Failed -> uploadError = r.error
                        }
                        uploading = false
                    }
                }
                ListRow(
                    mark = { if (uploading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else RowGlyph(MokeIcons.Upload) },
                    title = stringResource(if (uploading) R.string.sync_uploading else R.string.sync_upload),
                    subtitle = lastBackupSubtitle,
                    onClick = ::upload,
                )
                uploadError?.let { InfoNote(syncErrorText(it), Modifier.padding(horizontal = RowPad, vertical = 6.dp), error = true) }
                uploadNote?.let { (name, _) ->
                    val parsed = BackupName.parse(name)
                    InfoNote(stringResource(R.string.sync_uploaded, parsed?.let { backupSubtitle(RemoteBackup(com.briqt.moke.sync.RemoteFile(name, 0, null), it)) } ?: name), Modifier.padding(horizontal = RowPad, vertical = 6.dp))
                }
                SectionHeader(stringResource(R.string.sync_backups))
                when (val l = listing) {
                    Listing.Loading -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = RowPad, vertical = 6.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.sync_loading), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp))
                    }
                    is Listing.Failed -> {
                        InfoNote(syncErrorText(l.error), Modifier.padding(horizontal = RowPad, vertical = 6.dp), error = true)
                        TextButton(onClick = { reload++ }) { Text(stringResource(R.string.action_retry)) }
                    }
                    is Listing.Ready -> if (l.items.isEmpty()) {
                        RowsNote(stringResource(R.string.sync_no_backups))
                    } else {
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                            l.items.forEachIndexed { i, b ->
                                CompositionLocalProvider(LocalRowPosition provides RowPosition(i, l.items.size)) {
                                    ListRow(
                                        mark = { RowGlyph(MokeIcons.PhoneAndroid) },
                                        title = b.parsed?.device ?: b.name,
                                        maxLines = Int.MAX_VALUE,
                                        subtitle = backupSubtitle(b)?.let { dataText(it) },
                                        onClick = { onOpen(b) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncEmpty(
    padding: PaddingValues,
    onSetup: () -> Unit,
    title: Int = R.string.sync_empty_title,
    hint: Int = R.string.sync_empty_hint,
    onRetry: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(modifier = Modifier.widthIn(max = 420.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(MokeIcons.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(44.dp))
            Text(stringResource(title), fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            MokeButton(onClick = onRetry ?: onSetup, modifier = Modifier.padding(top = 8.dp).sizeIn(minHeight = 48.dp)) {
                Text(stringResource(if (onRetry != null) R.string.action_retry else R.string.sync_setup_webdav))
            }
            // Connecting again replaces what is stored, so it comes second while that may still open.
            if (onRetry != null) {
                TextButton(onClick = onSetup, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.sync_setup_webdav)) }
            }
        }
    }
}

/** A save that may be asked to stop, and whether it then turned out to have stored nothing. */
private class Saving {
    val stop = Job()
    val unsaved = CompletableDeferred<Boolean>()
}

/** WebDAV 服务与备份密码（草稿页：保存时先连上、建好目录才落盘）。 */
@Composable
fun WebDavEditScreen(
    initial: SyncSettings?,
    onSave: suspend (WebDavConfig, String?, Job) -> SyncOutcome<Unit>,
    onRemove: suspend () -> Boolean,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(initial?.webDav?.url.orEmpty()) }
    var username by remember { mutableStateOf(initial?.webDav?.username.orEmpty()) }
    var password by remember { mutableStateOf(initial?.webDav?.password.orEmpty()) }
    var directory by remember { mutableStateOf(initial?.webDav?.directory ?: WebDavConfig.DEFAULT_DIRECTORY) }
    var syncPassword by remember { mutableStateOf("") }
    var syncConfirm by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<Saving?>(null) }
    var error by remember { mutableStateOf<SyncError?>(null) }
    // Whatever is tried afterwards, only a save that succeeds tells what is stored now.
    var unconfirmed by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val baseline = remember { listOf(url, username, password, directory, "", "") }
    val dirty = { listOf(url, username, password, directory, syncPassword, syncConfirm) != baseline }

    val urlError = if (url.trim().toHttpUrlOrNull()?.isHttps != true) stringResource(R.string.webdav_url_invalid) else null
    val userError = if (username.isBlank()) stringResource(R.string.webdav_required) else null
    val passError = if (password.isEmpty()) stringResource(R.string.webdav_required) else null
    val needSync = initial == null || syncPassword.isNotEmpty() || syncConfirm.isNotEmpty()
    val syncError = when {
        !needSync -> null
        syncPassword.length < 8 -> stringResource(R.string.sync_password_short)
        else -> null
    }
    val confirmError = if (needSync && syncError == null && syncConfirm != syncPassword) stringResource(R.string.sync_password_mismatch) else null

    fun submit() {
        submitted = true
        error = null
        if (listOf(urlError, userError, passError, syncError, confirmError).any { it != null }) return
        submitting = true
        val save = Saving().also { saving = it }
        scope.launch {
            val dir = directory.trim().ifEmpty { WebDavConfig.DEFAULT_DIRECTORY }
            val result = onSave(WebDavConfig(url.trim(), username.trim(), password, dir), syncPassword.takeIf { needSync }, save.stop)
            saving = null
            submitting = false
            val failure = (result as? SyncOutcome.Failed)?.error
            val unsaved = failure != null && failure != SyncError.Unconfirmed
            if (failure == SyncError.Unconfirmed) unconfirmed = true
            if (failure == null) onClose() else if (!unsaved || !save.stop.isCompleted) error = failure
            save.unsaved.complete(unsaved)
        }
    }

    EditorScaffold(
        title = "WebDAV",
        dirty = dirty,
        submitting = submitting,
        onLeave = onClose,
        onSave = ::submit,
        submittingLabel = R.string.sync_connecting,
        unconfirmed = if (unconfirmed) stringResource(R.string.sync_unconfirmed_leave) else null,
        // The server may take long. Once it has answered, the settings are stored, and the page is left as after any save.
        onStop = saving?.let { save -> { save.stop.complete(); save.unsaved.await() } },
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = FormPadding,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FormTextField(url, { url = it }, stringResource(R.string.webdav_url), error = urlError, submitted = submitted,
                hint = stringResource(R.string.webdav_url_hint), enabled = !submitting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            FieldGroup {
            FormTextField(username, { username = it }, stringResource(R.string.webdav_username), error = userError, submitted = submitted,
                enabled = !submitting, modifier = Modifier.fillMaxWidth())
            FormTextField(password, { password = it }, stringResource(R.string.webdav_password), error = passError, submitted = submitted,
                hint = stringResource(R.string.webdav_password_hint), enabled = !submitting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { RevealToggle(showPassword) { showPassword = !showPassword } },
                modifier = Modifier.fillMaxWidth())
            }
            FormTextField(directory, { directory = it }, stringResource(R.string.webdav_directory),
                hint = stringResource(R.string.webdav_directory_hint), enabled = !submitting, modifier = Modifier.fillMaxWidth())
            FormSectionHeader(stringResource(R.string.sync_encryption))
            FormTextField(syncPassword, { syncPassword = it }, stringResource(R.string.sync_password), error = syncError, submitted = submitted,
                hint = if (initial != null) stringResource(R.string.sync_password_keep_hint) else null, enabled = !submitting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            FormTextField(syncConfirm, { syncConfirm = it }, stringResource(R.string.sync_password_confirm), error = confirmError, submitted = submitted,
                enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            FormNote(stringResource(R.string.sync_password_note))
            error?.let { FormNote(syncErrorText(it), error = true) }
            if (initial != null) {
                RemoveRow(stringResource(R.string.webdav_remove), !submitting) { confirmRemove = true }
            }
        }
    }
    if (confirmRemove) {
        ConfirmDialog(
            title = stringResource(R.string.webdav_remove_title),
            message = stringResource(R.string.webdav_remove_message),
            confirmLabel = stringResource(R.string.webdav_remove_action),
            destructive = true,
            onConfirm = {
                confirmRemove = false
                submitting = true
                scope.launch {
                    try {
                        if (onRemove()) onClose() else error = SyncError.Storage
                    } finally {
                        submitting = false
                    }
                }
            },
            onDismiss = { confirmRemove = false },
        )
    }
}

private sealed interface Detail {
    data object Loading : Detail
    data class Failed(val error: SyncError) : Detail
    data class NeedsPassword(val blob: ByteArray, val wrong: Boolean) : Detail
    data object Newer : Detail
    data object Corrupt : Detail
    data class Ready(val bundle: BackupFile) : Detail
}

/** 一个备份的详情：下载解密 → 勾选类别与方式 → 差异预览 → 恢复；删除是这里的上下文动作。 */
@Composable
fun BackupScreen(
    backup: RemoteBackup,
    onDownload: suspend (RemoteFile) -> SyncOutcome<Downloaded>,
    onDecrypt: suspend (ByteArray, String?) -> OpenOutcome,
    onRelease: (BackupFile) -> Unit,
    onPlan: suspend (BackupFile, Set<RestoreCategory>, RestoreMode) -> SyncOutcome<BackupPreview>,
    liveSessionsUsing: (String) -> Int,
    fileNetworks: Set<String>,
    run: MokeViewModel.RestoreRun?,
    busy: MokeViewModel.BackupOp?,
    onStartRestore: (BackupPreview) -> Boolean,
    onClearRun: () -> Unit,
    /** null：另一项恢复或删除正在进行。成功但带回一个备份：没有删除，这是现在用这个名字的文件。 */
    onDelete: suspend (RemoteFile) -> SyncOutcome<RemoteBackup?>?,
    networkLive: MokeViewModel.NetworkLive,
    loginFlows: Map<String, MokeViewModel.LoginFlow>,
    onWatchNetworks: (Boolean) -> Unit,
    onLogin: (NetworkSummary) -> Unit,
    onDone: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // What is shown here, and so what may be deleted.
    var current by remember { mutableStateOf(backup) }
    /** Why the last deletion left the file alone, although it did not fail. */
    var kept by remember { mutableStateOf<Int?>(null) }
    var detail by remember { mutableStateOf<Detail>(Detail.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<SyncOutcome.Failed?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { (detail as? Detail.Ready)?.let { onRelease(it.bundle) } }
    }
    LaunchedEffect(attempt) {
        // Back from signing in to a network: this visit's result is still shown, nothing is downloaded again.
        if (run != null) return@LaunchedEffect
        detail = Detail.Loading
        detail = when (val r = onDownload(current.file)) {
            is SyncOutcome.Failed -> Detail.Failed(r.error)
            is SyncOutcome.Ok -> {
                current = current.copy(file = r.value.file)
                decryptToDetail(r.value.bytes, null, onDecrypt)
            }
        }
    }

    Scaffold(topBar = { SyncTopBar(current.parsed?.device ?: current.name, onBack, subtitle = backupSubtitle(current)) }) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = RowsPadding,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (run != null) {
                val result = run.result
                if (result == null) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = RowPad, vertical = 4.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.sync_restoring), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp))
                    }
                } else {
                    RestoreResultView(result, networkLive, loginFlows, onWatchNetworks, onLogin, onDone,
                        onRepreview = { onClearRun(); attempt++ })
                }
                return@CenteredScrollColumn
            }
            when (val d = detail) {
                Detail.Loading -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = RowPad, vertical = 4.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.sync_backup_loading), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp))
                }
                is Detail.Failed -> {
                    InfoNote(syncErrorText(d.error), Modifier.padding(horizontal = RowPad), error = true)
                    TextButton(onClick = { attempt++ }, modifier = Modifier.padding(horizontal = 6.dp)) { Text(stringResource(R.string.action_retry)) }
                }
                Detail.Newer -> InfoNote(stringResource(R.string.sync_backup_newer), Modifier.padding(horizontal = RowPad), error = true)
                Detail.Corrupt -> InfoNote(stringResource(R.string.sync_backup_corrupt), Modifier.padding(horizontal = RowPad), error = true)
                is Detail.NeedsPassword -> PasswordPrompt(d.wrong) { entered ->
                    detail = Detail.Loading
                    scope.launch { detail = decryptToDetail(d.blob, entered, onDecrypt) }
                }
                is Detail.Ready -> RestoreForm(d.bundle, onPlan, liveSessionsUsing, fileNetworks, busy = busy != null || deleting,
                    onApply = { plan ->
                        // The surviving restore job now owns the open file.
                        if (onStartRestore(plan)) detail = Detail.Loading
                    })
            }
            kept?.let {
                InfoNote(stringResource(it), Modifier.padding(horizontal = RowPad), error = true)
                if (detail is Detail.Ready) InfoNote(stringResource(R.string.sync_delete_check), Modifier.padding(horizontal = RowPad))
            }
            deleteError?.let {
                InfoNote(if (it.unanswered) stringResource(R.string.sync_delete_unanswered) else syncErrorText(it.error), Modifier.padding(horizontal = RowPad), error = true)
            }
            TextButton(onClick = { confirmDelete = true }, enabled = detail !is Detail.Loading && !deleting && busy == null, modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp).sizeIn(minHeight = 48.dp)) {
                Text(stringResource(if (deleting) R.string.sync_deleting else R.string.sync_delete_backup), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.sync_delete_title),
            message = stringResource(R.string.sync_delete_message, current.name) +
                if (current.file.etag == null) "\n\n" + stringResource(R.string.sync_delete_by_name) else "",
            confirmLabel = stringResource(R.string.action_delete),
            destructive = true,
            onConfirm = {
                confirmDelete = false
                deleting = true
                deleteError = null
                kept = null
                scope.launch {
                    when (val r = onDelete(current.file)) {
                        is SyncOutcome.Ok -> r.value?.let { now ->
                            (detail as? Detail.Ready)?.let { onRelease(it.bundle) }
                            detail = Detail.Loading
                            current = now
                            kept = if (now.file.etag != null) R.string.sync_delete_replaced else R.string.sync_delete_unverified
                            attempt++
                        } ?: onBack()
                        is SyncOutcome.Failed -> deleteError = r
                        null -> Unit
                    }
                    deleting = false
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

private suspend fun decryptToDetail(
    blob: ByteArray,
    password: String?,
    onDecrypt: suspend (ByteArray, String?) -> OpenOutcome,
): Detail = when (val r = onDecrypt(blob, password)) {
    is OpenOutcome.Ready -> Detail.Ready(r.file)
    is OpenOutcome.Failed -> Detail.Failed(r.error)
    OpenOutcome.WrongPassword -> Detail.NeedsPassword(blob, wrong = password != null)
    OpenOutcome.NewerFormat -> Detail.Newer
    OpenOutcome.Corrupt -> Detail.Corrupt
}

@Composable
private fun PasswordPrompt(wrong: Boolean, onUnlock: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    Text(stringResource(R.string.sync_backup_password_title), fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = RowPad))
    FormTextField(value, { value = it }, stringResource(R.string.sync_password),
        error = if (wrong) stringResource(R.string.sync_backup_password_wrong) else null, submitted = wrong,
        hint = stringResource(R.string.sync_backup_password_hint),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp))
    MokeButton(onClick = { onUnlock(value) }, enabled = value.isNotEmpty(), modifier = Modifier.padding(horizontal = 6.dp).sizeIn(minHeight = 48.dp)) {
        Text(stringResource(R.string.sync_backup_unlock))
    }
}

@Composable
private fun RestoreForm(
    bundle: BackupFile,
    onPlan: suspend (BackupFile, Set<RestoreCategory>, RestoreMode) -> SyncOutcome<BackupPreview>,
    liveSessionsUsing: (String) -> Int,
    fileNetworks: Set<String>,
    busy: Boolean,
    onApply: (BackupPreview) -> Unit,
) {
    var categories by remember { mutableStateOf(RestoreCategory.entries.toSet()) }
    var mode by remember { mutableStateOf(RestoreMode.MERGE) }
    var autoKeys by remember { mutableStateOf(false) }
    var autoNetworks by remember { mutableStateOf(false) }
    val applying = busy
    var confirm by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var response by remember(bundle, categories, mode, retry) { mutableStateOf<SyncOutcome<BackupPreview>?>(null) }
    LaunchedEffect(bundle, categories, mode, retry) { response = onPlan(bundle, categories, mode) }
    val plan = when (val result = response) {
        null -> {
            CircularProgressIndicator(modifier = Modifier.padding(horizontal = RowPad).size(18.dp), strokeWidth = 2.dp)
            return
        }
        is SyncOutcome.Failed -> {
            InfoNote(syncErrorText(result.error), Modifier.padding(horizontal = RowPad), error = true)
            TextButton(onClick = { retry++ }, modifier = Modifier.padding(horizontal = 6.dp)) { Text(stringResource(R.string.action_retry)) }
            return
        }
        is SyncOutcome.Ok -> result.value
    }

    fun toggle(c: RestoreCategory, on: Boolean) {
        var next = if (on) categories + c else categories - c
        autoKeys = false
        autoNetworks = false
        if (on && c == RestoreCategory.HOSTS) {
            if (RestoreCategory.KEYS !in next && plan.keysRequired) {
                next = next + RestoreCategory.KEYS
                autoKeys = true
            }
            if (RestoreCategory.NETWORKS !in next && plan.networksRequired) {
                next = next + RestoreCategory.NETWORKS
                autoNetworks = true
            }
        }
        categories = next
    }

    SectionHeader(stringResource(R.string.sync_restore_what))
    SettingsGroup {
        CategoryRow(stringResource(R.string.sync_cat_hosts), pluralStringResource(R.plurals.sync_items, bundle.hosts, bundle.hosts),
            RestoreCategory.HOSTS in categories, !applying) { toggle(RestoreCategory.HOSTS, it) }
        CategoryRow(stringResource(R.string.sync_cat_keys), pluralStringResource(R.plurals.sync_items, bundle.keys, bundle.keys),
            RestoreCategory.KEYS in categories, !applying) { toggle(RestoreCategory.KEYS, it) }
        CategoryRow(stringResource(R.string.sync_cat_networks), pluralStringResource(R.plurals.sync_items, bundle.networks, bundle.networks),
            RestoreCategory.NETWORKS in categories, !applying) { toggle(RestoreCategory.NETWORKS, it) }
        CategoryRow(stringResource(R.string.sync_cat_fingerprints), pluralStringResource(R.plurals.sync_items, bundle.fingerprints, bundle.fingerprints),
            RestoreCategory.FINGERPRINTS in categories, !applying) { toggle(RestoreCategory.FINGERPRINTS, it) }
        CategoryRow(stringResource(R.string.sync_cat_settings), pluralStringResource(R.plurals.sync_items, bundle.settings, bundle.settings),
            RestoreCategory.SETTINGS in categories, !applying) { toggle(RestoreCategory.SETTINGS, it) }
    }
    if (autoKeys) InfoNote(stringResource(R.string.sync_auto_keys), Modifier.padding(horizontal = RowPad))
    if (autoNetworks) InfoNote(stringResource(R.string.sync_auto_networks), Modifier.padding(horizontal = RowPad))

    SectionHeader(stringResource(R.string.sync_mode))
    MokeSegmentedChoices(
        options = listOf(stringResource(R.string.sync_mode_merge), stringResource(R.string.sync_mode_replace)),
        selectedIndex = if (mode == RestoreMode.REPLACE) 1 else 0,
        onSelect = { mode = if (it == 1) RestoreMode.REPLACE else RestoreMode.MERGE },
        modifier = Modifier.padding(horizontal = 6.dp),
        enabled = !applying,
    )
    RowsNote(stringResource(if (mode == RestoreMode.MERGE) R.string.sync_mode_merge_hint else R.string.sync_mode_replace_hint))

    SectionHeader(stringResource(R.string.sync_preview))
    PlanPreview(plan)

    MokeButton(onClick = { confirm = true }, enabled = plan.hasChanges && !applying, modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp).sizeIn(minHeight = 48.dp)) {
        if (applying) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.sync_restoring), modifier = Modifier.padding(start = 8.dp))
        } else Text(stringResource(R.string.sync_restore))
    }

    if (confirm) {
        val removedNames = plan.removedNames
        val fpRemoved = plan.fingerprints?.removed ?: 0
        val removalText = (removedNames + if (fpRemoved > 0) listOf(pluralStringResource(R.plurals.sync_fingerprints, fpRemoved, fpRemoved)) else emptyList())
            .joinToString(stringResource(R.string.sync_list_separator))
        val confirmLines = buildList {
            if (plan.hasRemovals) {
                add(stringResource(R.string.sync_restore_confirm_removal, removalText))
            } else {
                add(stringResource(R.string.sync_restore_confirm_message))
            }
            if (plan.hasRemovals && plan.danglingKeyRefs > 0) {
                add(pluralStringResource(R.plurals.sync_preview_dangling_keys, plan.danglingKeyRefs, plan.danglingKeyRefs))
            }
            val sessions = plan.endedNetworks.sumOf(liveSessionsUsing)
            if (sessions > 0) add(pluralStringResource(R.plurals.network_close_sessions, sessions, sessions))
            if (plan.endedNetworks.any { it in fileNetworks }) add(stringResource(R.string.network_stops_files))
        }
        ConfirmDialog(
            title = stringResource(R.string.sync_restore_confirm_title),
            message = confirmLines.joinToString("\n"),
            confirmLabel = stringResource(R.string.sync_restore),
            destructive = plan.hasRemovals,
            onConfirm = {
                confirm = false
                onApply(plan)
            },
            onDismiss = { confirm = false },
        )
    }
}

@Composable
private fun CategoryRow(title: String, detail: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(MokeShapes.card)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp).padding(horizontal = RowPad, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(RowIcon), contentAlignment = Alignment.Center) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            }
        }
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).padding(start = 14.dp, end = 8.dp))
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PlanPreview(plan: BackupPreview) {
    val sep = stringResource(R.string.sync_list_separator)
    @Composable
    fun names(list: List<String>): String =
        if (list.size <= 5) list.joinToString(sep) else stringResource(R.string.sync_preview_more, list.take(5).joinToString(sep), list.size - 5)

    val lines = mutableListOf<Pair<String, Boolean>>()
    @Composable
    fun counts(category: Int, added: Int, updated: Int, removed: Int): String =
        if (added == 0 && updated == 0 && removed == 0) stringResource(R.string.sync_preview_unchanged, stringResource(category))
        else stringResource(R.string.sync_preview_counts, stringResource(category), added, updated, removed)
    plan.keys?.let { kp ->
        lines += counts(R.string.sync_cat_keys, kp.added.size, kp.updated, kp.removed.size) to false
        if (kp.added.isNotEmpty()) lines += stringResource(R.string.sync_preview_added, names(kp.added)) to false
        if (kp.removed.isNotEmpty()) lines += stringResource(R.string.sync_preview_removed, names(kp.removed)) to true
    }
    plan.networks?.let { np ->
        lines += counts(R.string.sync_cat_networks, np.added.size, np.updated, np.removed.size) to false
        if (np.added.isNotEmpty()) lines += stringResource(R.string.sync_preview_added, names(np.added)) to false
        if (np.removed.isNotEmpty()) lines += stringResource(R.string.sync_preview_removed, names(np.removed)) to true
        np.identityReset.forEach { lines += stringResource(R.string.sync_preview_relogin, it) to true }
    }
    plan.hosts?.let { hp ->
        val summary = if (hp.isEmpty && hp.layoutChanged) stringResource(R.string.sync_preview_host_layout)
            else counts(R.string.sync_cat_hosts, hp.added.size, hp.updated, hp.removed.size)
        lines += summary to false
        if (hp.added.isNotEmpty()) lines += stringResource(R.string.sync_preview_added, names(hp.added)) to false
        if (hp.removed.isNotEmpty()) lines += stringResource(R.string.sync_preview_removed, names(hp.removed)) to true
    }
    plan.fingerprints?.let { fp ->
        lines += counts(R.string.sync_cat_fingerprints, fp.added, fp.updated, fp.removed) to false
    }
    val leftOut = listOfNotNull(
        plan.networks?.skipped?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.sync_preview_skipped, names(it)) },
        plan.hosts?.skipped?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.sync_preview_hosts_skipped, names(it)) },
        plan.fingerprints?.skipped?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.sync_preview_fingerprints_skipped, it, it) },
        if (plan.selectable) stringResource(R.string.sync_preview_select_more) else null,
    )
    leftOut.forEach { lines += it to true }
    if (plan.settings) lines += stringResource(R.string.sync_preview_settings) to false
    if (plan.danglingKeyRefs > 0) lines += pluralStringResource(R.plurals.sync_preview_dangling_keys, plan.danglingKeyRefs, plan.danglingKeyRefs) to true
    if (plan.danglingNetworkRefs > 0) lines += pluralStringResource(R.plurals.sync_preview_dangling, plan.danglingNetworkRefs, plan.danglingNetworkRefs) to true
    // Without other changes, keep only the notes about what stays out.
    if (!plan.hasChanges) lines.retainAll { it.first in leftOut }
    if (lines.isEmpty()) {
        Text(stringResource(R.string.sync_preview_none), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = RowPad))
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(horizontal = RowPad)) {
        lines.forEach { (text, warn) ->
            Text(text, style = MaterialTheme.typography.bodyMedium,
                color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun RestoreResultView(
    result: ApplyResult,
    live: MokeViewModel.NetworkLive,
    loginFlows: Map<String, MokeViewModel.LoginFlow>,
    onWatch: (Boolean) -> Unit,
    onLogin: (NetworkSummary) -> Unit,
    onDone: () -> Unit,
    onRepreview: () -> Unit,
) {
    androidx.compose.runtime.DisposableEffect(Unit) { onWatch(true); onDispose { onWatch(false) } }
    Text(stringResource(when (result.overall) {
        RestoreOverall.ALL_SUCCEEDED -> R.string.sync_result_title
        RestoreOverall.PARTLY_RESTORED -> R.string.sync_result_partial
        RestoreOverall.FAILED -> R.string.sync_result_none
    }), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = RowPad).semantics { heading() })
    result.outcomes.forEach { (c, outcome) ->
        val name = stringResource(when (c) {
            RestoreCategory.HOSTS -> R.string.sync_cat_hosts
            RestoreCategory.KEYS -> R.string.sync_cat_keys
            RestoreCategory.NETWORKS -> R.string.sync_cat_networks
            RestoreCategory.FINGERPRINTS -> R.string.sync_cat_fingerprints
            RestoreCategory.SETTINGS -> R.string.sync_cat_settings
        })
        @Composable
        fun reason(r: StepReason) = stringResource(when (r) {
            StepReason.STALE -> R.string.sync_reason_stale
            StepReason.DEPENDENCY -> R.string.sync_reason_dependency
            StepReason.CAPACITY -> R.string.sync_reason_capacity
            StepReason.CLEANUP -> R.string.sync_reason_cleanup
            StepReason.LAYOUT -> R.string.sync_reason_layout
        })
        when (outcome) {
            StepOutcome.Committed, StepOutcome.Unchanged -> Unit
            StepOutcome.NotStarted -> InfoNote(stringResource(R.string.sync_result_line_skipped, name,
                stringResource(R.string.sync_reason_busy)), Modifier.padding(horizontal = RowPad), error = true)
            is StepOutcome.Partial -> {
                val detail = if (c == RestoreCategory.NETWORKS && result.networkListCommitConfirmed == false) {
                    result.clearedNames.filter(String::isNotBlank).takeIf { it.isNotEmpty() }
                        ?.let { stringResource(R.string.sync_reason_network_list, it.joinToString(stringResource(R.string.sync_list_separator))) }
                        ?: stringResource(R.string.sync_reason_busy)
                } else reason(outcome.reason)
                InfoNote(stringResource(R.string.sync_result_line_partial, name, detail), Modifier.padding(horizontal = RowPad), error = true)
            }
            is StepOutcome.Skipped -> InfoNote(stringResource(R.string.sync_result_line_skipped, name, reason(outcome.reason)), Modifier.padding(horizontal = RowPad), error = true)
            StepOutcome.Failed -> InfoNote(stringResource(R.string.sync_result_line_failed, name), Modifier.padding(horizontal = RowPad), error = true)
        }
    }
    if (result.stale || result.abortedAt != null || result.networkListCommitConfirmed == false || StepOutcome.NotStarted in result.outcomes.values) {
        MokeButton(tonal = true, onClick = onRepreview, modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp).sizeIn(minHeight = 48.dp)) {
            Text(stringResource(R.string.sync_result_repreview))
        }
    }
    if (result.needsLogin.isNotEmpty()) {
        SectionHeader(stringResource(R.string.sync_result_login))
        SettingsGroup {
            result.needsLogin.forEach { e ->
                val phase = live.phase(e.id)
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(min = 56.dp).padding(start = RowPad, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowGlyph(MokeIcons.Hub)
                    Column(modifier = Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                        Text(e.name, style = MaterialTheme.typography.bodyLarge)
                        Text(tailnetPhaseLabel(phase), style = MaterialTheme.typography.bodySmall, color = tailnetPhaseColor(phase))
                    }
                    if (phase != TailnetPhase.ACTIVE && phase != TailnetPhase.LOGGED_IN) {
                        MokeButton(tonal = true, onClick = { onLogin(e) }, modifier = Modifier.sizeIn(minHeight = 40.dp)) { Text(stringResource(R.string.action_login)) }
                    }
                }
            }
        }
        InfoNote(stringResource(R.string.sync_result_login_hint), Modifier.padding(horizontal = RowPad))
    }
    MokeButton(onClick = onDone, modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 8.dp).sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.sync_done)) }
}
