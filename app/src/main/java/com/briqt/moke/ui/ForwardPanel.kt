package com.briqt.moke.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.CancellationException
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.PortForwards
import com.briqt.moke.ui.theme.MokeMono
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

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 24.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.fwd_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                TextButton(onClick = { adding = true }) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("  " + stringResource(R.string.fwd_add))
                }
            }
            HorizontalDivider()
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                if (entries.isEmpty() && pending.isEmpty()) {
                    item("empty") {
                        Text(
                            stringResource(R.string.fwd_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(vertical = 16.dp),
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
                        modifier = Modifier.padding(vertical = 12.dp),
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
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(R.string.fwd_row_remote, entry.target.address),
                fontFamily = MokeMono,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                when (entry.state) {
                    PortForwards.State.ACTIVE -> "→ 127.0.0.1:${entry.localPort}"
                    PortForwards.State.FAILED -> stringResource(R.string.fwd_failed)
                    PortForwards.State.OTHER_SERVER -> stringResource(R.string.session_other_server)
                },
                fontFamily = MokeMono.takeIf { entry.state != PortForwards.State.OTHER_SERVER },
                style = MaterialTheme.typography.bodySmall,
                color = if (active) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
        }
        if (active) {
            TextButton(onClick = onOpen) { Text(stringResource(R.string.link_open)) }
            IconButton(onClick = onCopy) {
                Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.fwd_copy_address), modifier = Modifier.size(18.dp))
            }
        } else {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
        }
        IconButton(onClick = onStop) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.fwd_stop), modifier = Modifier.size(18.dp))
        }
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
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(stringResource(R.string.fwd_add_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormTextField(remote, { remote = it; failed = false }, stringResource(R.string.fwd_remote_port),
                    error = if (remotePort == null) stringResource(R.string.form_port_invalid) else null, submitted = submitted,
                    enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    modifier = Modifier.editorTarget(remoteTarget))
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
