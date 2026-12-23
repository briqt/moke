package com.briqt.moke.ui

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.attachmentDirectory
import com.briqt.moke.terminal.SessionManager
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.terminal.attach.Attachments
import com.briqt.moke.terminal.attach.knownTotalBytes
import com.briqt.moke.ui.theme.MokeDimens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Identity is intentional, even when a second share contains precisely the same URIs. */
internal class ShareUpload(val uris: List<Uri>)

internal fun safeAttachmentName(name: String?): String? {
    val leaf = name?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
    val clean = buildString {
        var index = 0
        while (index < leaf.length) {
            val point = leaf.codePointAt(index)
            index += Character.charCount(point)
            when (Character.getType(point)) {
                Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
                Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> continue
                else -> appendCodePoint(point)
            }
        }
    }.trim().takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: return null
    if (clean.codePointCount(0, clean.length) <= 96) return clean
    val head = clean.offsetByCodePoints(0, 64)
    val tail = clean.offsetByCodePoints(clean.length, -30)
    return clean.substring(0, head) + "…" + clean.substring(tail)
}

internal data class ShareSummary(val name: String?, val bytes: Long?)

// Serial within a request, also bounded across replacements in case a provider blocks.
private val summaryIO = Dispatchers.IO.limitedParallelism(2)
private const val MAX_SUMMARY_ITEMS = 32

internal suspend fun describeShare(uris: List<Uri>, describe: (Uri) -> Pair<String?, Long?>): ShareSummary =
    withContext(summaryIO) {
        val items = uris.take(MAX_SUMMARY_ITEMS).map {
            currentCoroutineContext().ensureActive()
            runCatching { describe(it) }.getOrNull()
        }
        ShareSummary(
            safeAttachmentName(items.firstOrNull()?.first),
            if (items.size == uris.size) knownTotalBytes(items.map { it?.second }) else null,
        )
    }

@Composable
private fun ShareFileSummary(request: ShareUpload) {
    val context = LocalContext.current
    val count = request.uris.size
    var summary by remember(request) { mutableStateOf<ShareSummary?>(null) }
    LaunchedEffect(request) {
        summary = withTimeoutOrNull(3_000) {
            describeShare(request.uris) { uri ->
                val item = Attachments.describe(context, uri)
                item.displayName to item.size
            }
        }
    }
    val files = pluralStringResource(R.plurals.share_title, count, count)
    val name = summary?.name
    val label = when {
        name == null -> files
        count == 1 -> name
        else -> stringResource(R.string.share_files_named, name, files)
    }
    val size = summary?.bytes?.let { " · " + Formatter.formatShortFileSize(context, it) }.orEmpty()
    Text(label + size, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
}

@Composable
internal fun AttachmentHint(text: String, maxLines: Int = Int.MAX_VALUE) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AttachmentSheet(
    onDismiss: () -> Unit,
    titleRes: Int = R.string.share_target_label,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        sheetMaxWidth = MokeDimens.contentMaxWidth,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(titleRes), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                )
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, stringResource(R.string.action_close)) }
            }
            content()
        }
    }
}

internal fun attachmentBlocker(username: String, busy: Boolean, ready: Boolean): Int? = when {
    busy -> R.string.attach_upload_in_progress
    !ready -> R.string.attach_connecting
    attachmentDirectory(username) == null -> R.string.attach_missing_user
    else -> null
}

internal fun AttachmentUploads.blocker(ts: TermSession): Int? =
    if (!canTake(ts)) R.string.attach_session_gone
    else attachmentBlocker(ts.host.username, ts.attachments.value is AttachmentStatus.Uploading, ts.dataReady.value)

@Composable
internal fun observeAttachmentBlocker(ts: TermSession, uploads: AttachmentUploads): Int? {
    val alive by ts.alive.collectAsState()
    val failed by ts.connectFailed.collectAsState()
    val ready by ts.dataReady.collectAsState()
    val status by ts.attachments.collectAsState()
    if (!alive || failed || !uploads.canTake(ts)) return R.string.attach_session_gone
    return attachmentBlocker(ts.host.username, status is AttachmentStatus.Uploading, ready)
}

internal suspend fun SessionManager.checkAttachmentTarget(ts: TermSession): Int? {
    val saved = storedRouteOf(ts.host.id)
    if (!routeMatches(ts, saved) || get(ts.id) !== ts || ts.tmuxState.value.targetChanged) return R.string.attach_changed
    return attachmentUploads.blocker(ts)
}

private data class ShareTarget(val session: TermSession, val reason: Int?)

@Composable
internal fun ShareTargetSheet(
    request: ShareUpload,
    sessions: List<TermSession>,
    manager: SessionManager,
    isCurrent: () -> Boolean,
    onAccepted: (TermSession) -> Unit,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val uploads = manager.attachmentUploads
    val targets = sessions.mapNotNull { ts ->
        key(ts) {
            val reason = observeAttachmentBlocker(ts, uploads)
            if (reason == R.string.attach_session_gone) null else ShareTarget(ts, reason)
        }
    }.sortedBy { it.reason != null }
    val available = targets.filter { it.reason == null }.map { it.session }
    var selection by remember(request) { mutableStateOf(available.singleOrNull()) }
    // Keep a choice even while unavailable. A disappearing session must never redirect a share.
    val initialSingle = remember(request) { targets.singleOrNull()?.session }
    val single = targets.size == 1
    val selected = (selection ?: initialSingle)?.takeIf { it in available }
    var submitting by remember(request) { mutableStateOf(false) }
    var error by remember(request) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    AttachmentSheet(onDismiss) {
        ShareFileSummary(request)
        if (targets.isEmpty()) {
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            Text(stringResource(R.string.share_no_session))
            Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.share_connect)) }
        } else {
            val list = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
            SettingsGroup(if (single) list else list.selectableGroup()) {
                targets.forEach { target ->
                    key(target.session) {
                        ShareTargetRow(target, selected === target.session, !submitting, single) {
                            selection = target.session
                            error = null
                        }
                    }
                }
            }
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            Button(
                enabled = selected != null && !submitting,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (selected == null || submitting || !isCurrent()) return@Button
                    submitting = true
                    scope.launch {
                        try {
                            error = manager.checkAttachmentTarget(selected)
                            if (error == null && isCurrent() &&
                                uploads.start(selected, request.uris, onRejected = { error = it }, opening = true)
                            ) onAccepted(selected)
                        } finally {
                            submitting = false
                        }
                    }
                },
            ) { Text(pluralStringResource(R.plurals.share_submit, request.uris.size)) }
        }
    }
}

@Composable
private fun ShareTargetRow(target: ShareTarget, selected: Boolean, enabled: Boolean, single: Boolean, onSelect: () -> Unit) {
    val ts = target.session
    val title by ts.displayTitle.collectAsState()
    val via = ts.jumpHost?.let { stringResource(R.string.tmux_via_jump, it.displayName) }.orEmpty()
    val canSelect = enabled && target.reason == null
    val colors = MaterialTheme.colorScheme
    val action = when {
        !single -> Modifier.selectable(selected, enabled = canSelect, role = Role.RadioButton, onClick = onSelect)
        !selected && canSelect -> Modifier.clickable(onClick = onSelect)
        else -> Modifier
    }
    Row(
        Modifier.fillMaxWidth().background(if (selected) colors.surfaceContainerHighest else colors.surface)
            .then(action)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                title, color = if (canSelect) colors.onSurface else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            AttachmentHint(tmuxTargetLabel(ts.protocol, ts.host.username, ts.host.host, ts.host.port, via), maxLines = 2)
            target.reason?.let { AttachmentHint(stringResource(it)) }
            if (single && !selected && canSelect) AttachmentHint(stringResource(R.string.attach_changed))
        }
        if (!single) RadioButton(selected = selected, onClick = null, enabled = canSelect)
    }
}
