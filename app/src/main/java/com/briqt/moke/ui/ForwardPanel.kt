package com.briqt.moke.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.PortForwards
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 端口转发面板（终端 ⋮「端口转发」、顶栏转发图标都打开它——转发的唯一主入口）。
 * 形态与 tmux 面板一致：标题行 + 主操作「添加」+ 说明 + 列表。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForwardPanel(
    forwards: PortForwards,
    hostLabel: String,
    /** Without it the list fills the side of the window, which names it already. */
    sheet: Boolean,
    onOpen: (String) -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val entries by forwards.entries.collectAsState()
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    val pending = remember { mutableStateMapOf<Any, PortForwards.Target>() }

    suspend fun start(target: PortForwards.Target, local: Int?): Boolean {
        val request = Any()
        pending[request] = target
        return try {
            withContext(Dispatchers.IO) { forwards.start(target, local) != null }
        } finally {
            pending.remove(request)
        }
    }

    val list: @Composable (Modifier) -> Unit = { modifier ->
        LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(start = RowSide, end = RowSide, bottom = if (sheet) 0.dp else listEnd())) {
                if (entries.isEmpty() && pending.isEmpty()) {
                    item("empty") {
                        Text(
                            stringResource(R.string.fwd_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = RowPad, vertical = 16.dp),
                        )
                    }
                }
                items(
                    pending.values.distinct().filter { target -> entries.none { it.target == target && it.state == PortForwards.State.ACTIVE } },
                    key = { "pending:${it.address}" },
                ) { target ->
                    Text(
                        stringResource(R.string.fwd_connecting, target.address),
                        fontFamily = MokeMono,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = RowPad, vertical = 12.dp),
                    )
                }
                items(entries, key = { "forward:${it.target.address}" }) { e ->
                    ForwardRow(
                        entry = e,
                        onOpen = { onOpen(e.localUrl) },
                        onCopy = { onCopy(e.localUrl) },
                        onRetry = { scope.launch { start(e.target, e.localPort.takeIf { it > 0 }) } },
                        onStop = { scope.launch(Dispatchers.IO) { forwards.stop(e.target) } },
                    )
                }
        }
    }
    val add: @Composable () -> Unit = { PanelFoot { PanelAction(MokeIcons.Add, stringResource(R.string.fwd_add_title)) { adding = true } } }
    if (sheet) MokeSheet(onDismissRequest = onDismiss) {
        SheetTitle(stringResource(R.string.fwd_title), hostLabel)
        list(Modifier.weight(1f, fill = false))
        add()
    } else Column(Modifier.fillMaxSize()) {
        val low = lowWindow()
        PanelLine(AnnotatedString(hostLabel)) {
            if (low) IconButton(onClick = { adding = true }) { Icon(MokeIcons.Add, contentDescription = stringResource(R.string.fwd_add_title)) }
        }
        list(Modifier.weight(1f))
        if (!low) add()
    }

    if (adding) {
        AddForwardDialog(
            onConfirm = { remote, local ->
                val success = start(PortForwards.Target(remote), local)
                if (success) adding = false
                success
            },
            elsewhere = { forwards.elsewhere(PortForwards.Target(it)) },
            onDismiss = { adding = false },
        )
    }
}

@Composable
private fun ForwardRow(
    entry: PortForwards.Entry,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onStop: () -> Unit,
) {
    val active = entry.state == PortForwards.State.ACTIVE
    val address = entry.target.address
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = RowPad), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(RowIcon), contentAlignment = Alignment.Center) {
            if (active) StateDot(true) else Icon(MokeIcons.Error, contentDescription = null, Modifier.size(RowIcon), tint = MaterialTheme.colorScheme.error)
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp, vertical = 6.dp)) {
            Text(stringResource(R.string.fwd_row_remote, address), style = MaterialTheme.typography.bodyLarge)
            Text(
                when (entry.state) {
                    PortForwards.State.ACTIVE -> dataText("→ 127.0.0.1:${entry.localPort}")
                    PortForwards.State.FAILED -> AnnotatedString(stringResource(R.string.fwd_failed))
                    PortForwards.State.OTHER_SERVER -> AnnotatedString(stringResource(R.string.session_other_server))
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (active) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
        }
        if (active) {
            RowAction(MokeIcons.OpenInNew, stringResource(R.string.link_open), address, onOpen)
            RowAction(MokeIcons.ContentCopy, stringResource(R.string.fwd_copy_address), address, onCopy)
        } else RowAction(MokeIcons.Refresh, stringResource(R.string.action_retry), address, onRetry)
        RowAction(MokeIcons.Close, stringResource(R.string.fwd_stop), address, onStop)
    }
}

/** One of several things to do with a row; [what] tells rows apart where only the action is read aloud. */
@Composable
private fun RowAction(icon: ImageVector, label: String, what: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.width(40.dp).heightIn(min = 48.dp)) {
        Icon(icon, contentDescription = stringResource(R.string.action_of, what, label), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AddForwardDialog(onConfirm: suspend (Int, Int?) -> Boolean, elsewhere: (Int) -> Boolean, onDismiss: () -> Unit) {
    var remote by remember { mutableStateOf("") }
    var local by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val remoteTarget = remember { EditorTarget() }
    val localTarget = remember { EditorTarget() }
    val remotePort = FormValidation.port(remote)
    val localPort = FormValidation.port(local, 1024)
    val localOk = local.isBlank() || localPort != null
    fun submit() {
        if (submitting) return
        submitted = true
        if (remotePort == null || !localOk) {
            scope.launch { (if (remotePort == null) remoteTarget else localTarget).reveal() }
            return
        }
        submitting = true
        failed = false
        scope.launch {
            try { failed = !onConfirm(remotePort, localPort)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failed = true
            } finally { submitting = false }
        }
    }
    val focus = remember { FocusRequester() }
    MokeDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(stringResource(R.string.fwd_add_title)) },
        text = {
            LaunchedEffect(Unit) { focus.requestFocus() }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormTextField(remote, { remote = it; failed = false }, stringResource(R.string.fwd_remote_port),
                    error = if (remotePort == null) stringResource(R.string.form_port_invalid) else null, submitted = submitted,
                    enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    modifier = Modifier.editorTarget(remoteTarget).focusRequester(focus))
                FormTextField(local, { local = it; failed = false }, stringResource(R.string.fwd_local_port),
                    error = if (!localOk) stringResource(R.string.fwd_local_port_invalid) else null, submitted = submitted,
                    hint = stringResource(R.string.fwd_local_port_hint), enabled = !submitting,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }), modifier = Modifier.editorTarget(localTarget))
                if (failed) InfoNote(
                    if (remotePort != null && elsewhere(remotePort)) stringResource(R.string.session_other_server)
                    else stringResource(R.string.fwd_open_failed, remotePort ?: 0),
                    error = true,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !submitting, onClick = { submit() }) {
                Text(stringResource(if (submitting) R.string.action_working else R.string.action_add))
            }
        },
        dismissButton = { TextButton(enabled = !submitting, onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
