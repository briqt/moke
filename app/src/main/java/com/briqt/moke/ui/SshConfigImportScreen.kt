package com.briqt.moke.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshConfigAction
import com.briqt.moke.core.uniffi.SshConfigChange
import com.briqt.moke.core.uniffi.SshConfigField
import com.briqt.moke.core.uniffi.SshConfigFile
import com.briqt.moke.core.uniffi.SshConfigGroup
import com.briqt.moke.core.uniffi.SshConfigImport
import com.briqt.moke.core.uniffi.SshConfigImported
import com.briqt.moke.core.uniffi.SshConfigKeyUse
import com.briqt.moke.core.uniffi.SshConfigPreview
import com.briqt.moke.core.uniffi.SshConfigReason
import com.briqt.moke.core.uniffi.SshConfigReply
import com.briqt.moke.core.uniffi.SshConfigRow
import com.briqt.moke.core.uniffi.SshConfigStatus
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.KeySummary
import com.briqt.moke.data.ListState
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.localized
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Files that name hosts without a user name, which has to be known before there is a list. */
private class Unnamed(val files: List<SshConfigFile>, val hosts: List<String>)

/** Takes hosts from an SSH configuration: what is in it, which of them to import. The kernel decides, this only shows it. */
@Composable
internal fun SshImportScreen(
    read: suspend (List<SshConfigFile>, username: String) -> SshConfigReply,
    onImport: suspend (SshConfigImport) -> StoreResult<SshConfigImported>,
    onImported: (SshConfigImported) -> Unit,
    onLeave: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf(emptyList<SshConfigFile>()) }
    var username by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf<ImportChoices?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    val busy = work != null
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var unnamed by remember { mutableStateOf<Unnamed?>(null) }

    suspend fun list(next: List<SshConfigFile>, name: String) {
        when (val reply = read(next, name)) {
            is SshConfigReply.Ready -> {
                val found = reply.preview
                if (name.isEmpty() && found.withoutUsername.isNotEmpty()) unnamed = Unnamed(next, found.withoutUsername)
                else if (found.groups.isEmpty()) error = context.localized(R.string.ssh_import_none)
                else {
                    files = next
                    username = name
                    choices = choices?.on(found) ?: ImportChoices(found)
                }
            }
            SshConfigReply.TooLarge -> error = context.localized(R.string.key_file_too_large)
            SshConfigReply.Unreadable -> error = context.localized(R.string.hosts_unreadable_title)
            SshConfigReply.Unavailable -> error = context.localized(R.string.error_unexpected)
        }
    }
    fun start(step: suspend () -> Unit) {
        if (work != null) return
        error = null
        work = scope.launch {
            try {
                step()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = context.localized(R.string.error_unexpected)
            } finally {
                if (work === coroutineContext.job) work = null
            }
        }
    }
    fun submit(chosen: ImportChoices) = start {
        importing = true
        try {
            val request = SshConfigImport(files, username, chosen.preview.revision, chosen.choices(), System.currentTimeMillis())
            when (val result = onImport(request)) {
                is StoreResult.Saved -> onImported(result.value)
                is StoreResult.Failed -> if (result.reason == StoreFailure.CONFLICT) {
                    list(files, username)
                    if (error == null) error = context.localized(R.string.ssh_import_outdated)
                } else error = context.localized(storeFailureMessage(result.reason))
            }
        } finally {
            importing = false
        }
    }
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) start {
            val found = withContext(Dispatchers.IO) { uris.map { configFileName(context, it) to readConfigFile(context, it) } }
            val failed = found.filter { it.second == null }.map { it.first }
            if (failed.isEmpty()) list(files.adding(found.map { (name, content) -> SshConfigFile(name, checkNotNull(content)) }), username)
            else error = context.localized(R.string.ssh_import_unreadable, failed.joinToString(context.localized(R.string.sync_list_separator)))
        }
    }
    val pick = { picker.launch(arrayOf("*/*")) }
    val shown = choices

    EditorScaffold(
        title = stringResource(R.string.ssh_import_title),
        dirty = { false },
        submitting = importing,
        onLeave = {
            work?.cancel()
            work = null
            if (choices == null) onLeave()
            else { choices = null; files = emptyList(); username = ""; error = null }
        },
        onSave = shown?.let { { submit(it) } },
        saveLabel = stringResource(R.string.ssh_import_action, shown?.taken?.size ?: 0),
        canSave = !busy && shown?.taken?.isNotEmpty() == true,
        submittingLabel = R.string.action_working,
    ) { padding ->
        if (shown == null) CenteredScrollColumn(contentPadding = padding) {
            RowsNote(stringResource(R.string.ssh_import_hint))
            error?.let { FormNote(it, error = true) }
            SettingsGroup(Modifier.padding(top = 6.dp)) {
                NavRow(MokeIcons.InsertDriveFile, stringResource(R.string.ssh_import_choose), stringResource(R.string.ssh_import_choose_hint), onClick = pick, enabled = !busy)
                NavRow(MokeIcons.ContentPaste, stringResource(R.string.ssh_import_paste), onClick = { pasting = true }, enabled = !busy)
            }
        } else ImportList(
            shown, files.size > 1, username, error, enabled = !busy, padding,
            onChange = { choices = it }, onPick = pick, onPaste = { pasting = true },
            onRename = { unnamed = Unnamed(files, shown.preview.withoutUsername) },
        )
    }
    if (pasting) PasteDialog(onRead = { text -> pasting = false; start { list(files.adding(listOf(SshConfigFile("", text.encodeToByteArray()))), username) } }) { pasting = false }
    unnamed?.let { asked ->
        UsernameDialog(asked.hosts, username, onDone = { name -> unnamed = null; start { list(asked.files, name) } }) { unnamed = null }
    }
}

@Composable
private fun ImportList(
    shown: ImportChoices,
    severalFiles: Boolean,
    username: String,
    error: String?,
    enabled: Boolean,
    padding: PaddingValues,
    onChange: (ImportChoices) -> Unit,
    onPick: () -> Unit,
    onPaste: () -> Unit,
    onRename: () -> Unit,
) {
    val preview = shown.preview
    val direction = LocalLayoutDirection.current
    val scroll = rememberLazyListState()
    LaunchedEffect(error) { if (error != null) scroll.animateScrollToItem(0) }
    LazyColumn(
        Modifier.fillMaxSize().padding(padding.calculateStartPadding(direction), padding.calculateTopPadding(), padding.calculateEndPadding(direction)),
        scroll, PaddingValues(bottom = 24.dp + listEnd(padding)),
    ) {
        item {
            ListPart {
                RowsNote(foundText(preview))
                error?.let { FormNote(it, error = true) }
                if (preview.missingIncludes > 0u) FlowRow(Modifier.padding(horizontal = RowPad, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MokeButton(onPick, enabled = enabled, tonal = true) { Text(stringResource(R.string.ssh_import_add_files)) }
                    MokeButton(onPaste, enabled = enabled, tonal = true) { Text(stringResource(R.string.ssh_import_paste)) }
                }
            }
        }
        preview.groups.forEachIndexed { at, group ->
            item(key = "group:$at") { ListPart { GroupRow(group, shown.state(group), enabled) { onChange(shown.toggle(group)) } } }
            itemsIndexed(group.rows, key = { _, row -> row.id.toInt() }) { index, row ->
                ListPart { Segment(index, group.rows.size) { HostRow(row, shown, severalFiles, enabled, onChange) } }
            }
        }
        item { ListPart(Modifier.padding(top = 6.dp)) { ImportNotes(shown, severalFiles, username, enabled, onRename) } }
    }
}

@Composable
private fun ListPart(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    CenteredItem { Column(modifier.fillMaxWidth().padding(horizontal = RowSide), content = content) }

@Composable
private fun foundText(preview: SshConfigPreview): String {
    val count = preview.groups.sumOf { it.rows.size }
    val only = preview.groups.singleOrNull()
    val found = when {
        only == null -> pluralStringResource(R.plurals.ssh_import_found_all, count, count)
        only.name.isEmpty() -> pluralStringResource(R.plurals.ssh_import_found_pasted, count, count)
        else -> pluralStringResource(R.plurals.ssh_import_found, count, only.name, count)
    }
    val hidden = preview.codeHosts.size
    val missing = preview.missingIncludes.toInt()
    return listOfNotNull(
        found,
        if (hidden > 0) pluralStringResource(R.plurals.ssh_import_code_hosts, hidden, hidden) else null,
        if (missing > 0) pluralStringResource(R.plurals.ssh_import_missing, missing, missing) else null,
    ).joinToString("\n")
}

@Composable
private fun ImportNotes(shown: ImportChoices, severalFiles: Boolean, username: String, enabled: Boolean, onRename: () -> Unit) {
    val preview = shown.preview
    val separator = stringResource(R.string.sync_list_separator)
    val unnamed = preview.withoutUsername
    if (unnamed.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
        RowsNote(
            if (unnamed.size <= NAMES) stringResource(R.string.ssh_import_username_used, unnamed.joinToString(separator), username)
            else pluralStringResource(R.plurals.ssh_import_username_used_by, unnamed.size, unnamed.size, username),
            Modifier.weight(1f),
        )
        TextButton(onRename, enabled = enabled) { Text(stringResource(R.string.action_change)) }
    }
    preview.keys.forEach { key ->
        val count = key.rows.count { it in shown.taken }
        if (count > 0) RowsNote(pluralStringResource(R.plurals.ssh_import_key_used, count, count, key.name))
    }
    if (preview.unused.isNotEmpty()) RowsNote(stringResource(R.string.ssh_import_unused, preview.unused.joinToString(separator)))
    preview.skipped.forEach { skipped ->
        val lines = skipped.lines.take(LINES).joinToString(separator) + if (skipped.lines.size > LINES) "…" else ""
        RowsNote(inFile(stringResource(R.string.ssh_import_skipped, lines), skipped.file, severalFiles))
    }
}

/** With one file there is no need to say which. */
@Composable
private fun inFile(text: String, file: String, severalFiles: Boolean): String =
    if (!severalFiles) text else stringResource(R.string.action_of, file.substringAfterLast('/').ifEmpty { stringResource(R.string.ssh_import_pasted) }, text)

@Composable
private fun GroupRow(group: SshConfigGroup, state: ToggleableState?, enabled: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(MokeShapes.card)
            .then(if (state == null) Modifier else Modifier.triStateToggleable(state, enabled, Role.Checkbox, onClick = onToggle))
            .heightIn(min = 48.dp).padding(horizontal = RowPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(RowIcon), contentAlignment = Alignment.Center) {
            if (state != null) CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) { TriStateCheckbox(state, onClick = null, enabled = enabled) }
        }
        Text(group.name.ifEmpty { stringResource(R.string.ssh_import_pasted) }, Modifier.weight(1f, fill = false).padding(start = 14.dp, end = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(group.rows.size.toString(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun HostRow(row: SshConfigRow, shown: ImportChoices, severalFiles: Boolean, enabled: Boolean, onChange: (ImportChoices) -> Unit) {
    val choosable = row.actions.isNotEmpty()
    val open = enabled && shown.open(row) && !shown.held(row)
    val taken = row.id in shown.taken
    // With letters a little larger than usual, what is said of the host needs the width already.
    val below = LocalDensity.current.fontScale > 1.2f
    val picker: (@Composable () -> Unit)? = if (row.actions.size < 2) null else {
        { ActionPicker(shown.action(row), row.actions, enabled, below) { onChange(shown.pick(row, it)) } }
    }
    Row(
        Modifier.fillMaxWidth().segment()
            .then(if (choosable) Modifier.toggleable(taken, open, Role.Checkbox) { onChange(shown.toggle(row)) } else Modifier)
            .heightIn(min = RowTwoLines).padding(start = RowPad, end = if (picker != null) 4.dp else RowPad, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(RowIcon), contentAlignment = Alignment.Center) {
            if (choosable) CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) { Checkbox(taken, onCheckedChange = null, enabled = open) }
        }
        // Where a connection leads has to be read before it is chosen, so nothing of this is cut off.
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(row.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = if (choosable) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(rowText(row, shown, severalFiles), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (below) picker?.invoke()
        }
        if (!below) picker?.invoke()
    }
}

@Composable
private fun ActionPicker(action: SshConfigAction, actions: List<SshConfigAction>, enabled: Boolean, below: Boolean, onPick: (SshConfigAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.clip(MokeShapes.control).clickable(enabled, role = Role.DropdownList) { open = true }.heightIn(min = 48.dp).padding(start = if (below) 0.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(actionText(action), if (below) Modifier else Modifier.widthIn(max = 112.dp), style = MaterialTheme.typography.bodyMedium, textAlign = if (below) null else TextAlign.End)
            Icon(MokeIcons.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        MokeDropdownMenu(open, onDismissRequest = { open = false }) {
            actions.forEach { MenuChoice(it == action, onClick = { open = false; onPick(it) }) { Text(actionText(it)) } }
        }
    }
}

@Composable
private fun actionText(action: SshConfigAction) = stringResource(when (action) {
    SshConfigAction.ADD -> R.string.ssh_import_save_new
    SshConfigAction.UPDATE -> R.string.ssh_import_update
})

/** What will become of a host, or why nothing will. */
@Composable
private fun rowText(row: SshConfigRow, shown: ImportChoices, severalFiles: Boolean): String {
    val separator = stringResource(R.string.sync_list_separator)
    val target = (if (row.username.isEmpty()) "" else "${row.username}@") + when {
        row.port == 22 -> row.address
        ':' in row.address -> "[${row.address}]:${row.port}"
        else -> "${row.address}:${row.port}"
    } + if (row.via.isEmpty()) "" else " · " + stringResource(R.string.ssh_import_via, row.via.joinToString(separator))
    return when (row.status) {
        SshConfigStatus.NEW -> {
            val jump = row.waitsFor?.let(shown::row)
            if (jump == null || shown.open(row)) target
            else stringResource(R.string.ssh_import_jump_same_name, jump.savedName, jump.changes.map { fieldText(it.field) }.joinToString(separator))
        }
        SshConfigStatus.IMPORTED -> stringResource(R.string.ssh_import_imported)
        SshConfigStatus.SAME_AS_SAVED -> stringResource(R.string.ssh_import_same, row.savedName)
        SshConfigStatus.CHANGED -> stringResource(R.string.ssh_import_changed, row.savedName, changesText(row.changes, separator))
        SshConfigStatus.CHANGED_BOTH -> if (shown.action(row) == SshConfigAction.ADD) target
            else stringResource(R.string.ssh_import_changed, row.savedName, changesText(row.changes, separator)) + "\n" + stringResource(R.string.ssh_import_changed_here)
        SshConfigStatus.SAME_NAME -> {
            val direct = stringResource(R.string.ssh_import_direct)
            stringResource(R.string.ssh_import_same_name, row.savedName, row.changes.map { fieldText(it.field) }.joinToString(separator),
                row.changes.joinToString(separator) { it.to.ifEmpty { direct } })
        }
        SshConfigStatus.NEEDS_USERNAME -> stringResource(R.string.form_username_invalid)
        SshConfigStatus.UNSUPPORTED -> problemText(row, severalFiles)
    }
}

@Composable
private fun changesText(changes: List<SshConfigChange>, separator: String): String {
    val direct = stringResource(R.string.ssh_import_direct)
    val gone = stringResource(R.string.badge_jump_deleted)
    fun side(change: SshConfigChange, value: String) = when {
        change.field != SshConfigField.ROUTE -> value
        value.isEmpty() -> direct
        value == "?" -> gone
        else -> value
    }
    return changes.map { "${fieldText(it.field)} ${side(it, it.from)} → ${side(it, it.to)}" }.joinToString(separator)
}

@Composable
private fun fieldText(field: SshConfigField) = stringResource(when (field) {
    SshConfigField.ADDRESS -> R.string.ssh_import_address
    SshConfigField.PORT -> R.string.ssh_import_port
    SshConfigField.USERNAME -> R.string.ssh_import_username
    SshConfigField.ROUTE -> R.string.ssh_import_route
})

@Composable
private fun problemText(row: SshConfigRow, severalFiles: Boolean): String {
    val problem = row.problem ?: return stringResource(R.string.error_unexpected)
    if (problem.jump.isNotEmpty()) return stringResource(R.string.ssh_import_jump_problem, problem.jump)
    return when (val reason = problem.reason) {
        is SshConfigReason.Setting -> stringResource(R.string.ssh_import_setting, reason.name)
        is SshConfigReason.Line -> inFile(stringResource(R.string.ssh_import_line, reason.line.toInt(), reason.name), reason.file, severalFiles)
        is SshConfigReason.JumpChain -> pluralStringResource(R.plurals.ssh_import_jump_chain, reason.count.toInt(), reason.count.toInt())
        SshConfigReason.JumpLoop -> stringResource(R.string.ssh_import_jump_loop)
        is SshConfigReason.Refused -> stringResource(R.string.ssh_import_refused, reason.message)
    }
}

/** As many names as are written out before they are counted. */
private const val NAMES = 2
private const val LINES = 5

@Composable
private fun PasteDialog(onRead: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    MokeDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ssh_import_paste)) },
        text = {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            MokeTextField(
                text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 240.dp).focusRequester(focus),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MokeMono), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            )
        },
        confirmButton = { TextButton({ onRead(text) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.ssh_import_read)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun UsernameDialog(hosts: List<String>, initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val valid = name.isNotEmpty() && name.none { it.isWhitespace() }
    val names = hosts.take(NAMES).joinToString(stringResource(R.string.sync_list_separator))
    MokeDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ssh_import_username_title)) },
        text = {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (hosts.size <= NAMES) stringResource(R.string.ssh_import_username_ask, names)
                    else pluralStringResource(R.plurals.ssh_import_username_ask_many, hosts.size, names, hosts.size),
                )
                MokeTextField(
                    name, { name = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text(stringResource(R.string.ssh_import_username_field)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid) onDone(name) }),
                )
            }
        },
        confirmButton = { TextButton({ onDone(name) }, enabled = valid) { Text(stringResource(R.string.action_continue)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Each private key of the configuration is chosen once for all the hosts that use it, and saved at once. */
@Composable
internal fun SshImportKeysScreen(
    count: Int,
    uses: List<SshConfigKeyUse>,
    hosts: List<HostSummary>,
    keys: List<KeySummary>,
    keyState: ListState<KeySummary>,
    onUse: suspend (hosts: List<String>, key: String) -> StoreResult<Unit>,
    keyEditor: @Composable (mode: KeyCreateMode, onClose: (String?) -> Unit) -> Unit,
    onRetryKeys: () -> Unit,
    onLeave: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved = (keyState as? ListState.Ready)?.items ?: keys
    val chosen = hosts.associate { it.id to it.keyId }
    val separator = stringResource(R.string.sync_list_separator)
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf<Pair<SshConfigKeyUse, KeyCreateMode>?>(null) }

    fun use(of: SshConfigKeyUse, key: String) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                (onUse(of.hosts, key) as? StoreResult.Failed)?.let { error = context.localized(storeFailureMessage(it.reason)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = context.localized(R.string.error_unexpected)
            } finally {
                saving = false
            }
        }
    }
    EditorScaffold(
        title = stringResource(R.string.ssh_import_keys_title), dirty = { false }, submitting = saving, onLeave = onLeave,
        onSave = onLeave, saveLabel = stringResource(R.string.action_done), submittingLabel = R.string.action_done,
    ) { padding ->
        CenteredScrollColumn(contentPadding = padding) {
            RowsNote(pluralStringResource(R.plurals.ssh_import_keys_hint, count, count))
            error?.let { FormNote(it, error = true) }
            if (keyState == ListState.Unreadable) {
                FormNote(stringResource(R.string.keys_unreadable), error = true)
                TextButton(onRetryKeys) { Text(stringResource(R.string.action_retry)) }
            }
            SettingsGroup(Modifier.padding(top = 6.dp)) {
                uses.forEach { of ->
                    DropdownSettingRow(
                        icon = MokeIcons.Key,
                        title = of.name,
                        subtitle = if (of.names.size <= KEY_HOSTS) of.names.joinToString(separator)
                            else stringResource(R.string.sync_preview_more, of.names.take(KEY_HOSTS).joinToString(separator), of.names.size - KEY_HOSTS),
                        options = saved.map { DropdownOption(it.id, it.name) },
                        optionIcon = MokeIcons.Key,
                        selectedId = of.hosts.firstNotNullOfOrNull { chosen[it] }.orEmpty(),
                        onSelect = { use(of, it) },
                        missingTitle = stringResource(R.string.ssh_import_key_none),
                        enabled = !saving && keyState is ListState.Ready,
                    ) { dismiss ->
                        if (saved.isNotEmpty()) MenuLine()
                        listOf(KeyCreateMode.IMPORT to MokeIcons.Download, KeyCreateMode.GENERATE to MokeIcons.Add).forEach { (mode, icon) ->
                            MenuItem(
                                text = { Text(stringResource(if (mode == KeyCreateMode.IMPORT) R.string.key_action_import else R.string.key_action_generate)) },
                                leadingIcon = { Icon(icon, contentDescription = null) },
                                onClick = { dismiss(); creating = of to mode },
                            )
                        }
                    }
                }
            }
        }
    }
    creating?.let { (of, mode) ->
        FullScreenLayer {
            keyEditor(mode) { key ->
                creating = null
                if (key != null) use(of, key)
            }
        }
    }
}

private const val KEY_HOSTS = 5
