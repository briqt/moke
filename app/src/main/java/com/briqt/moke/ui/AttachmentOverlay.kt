package com.briqt.moke.ui

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.R
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Keep the bottom controls out of the attachment measurement and draw them behind the receipt. */
@Composable
internal fun TerminalViewport(
    modifier: Modifier,
    hasAttachment: Boolean,
    terminal: @Composable BoxScope.() -> Unit,
    search: @Composable BoxScope.() -> Unit,
    attachment: @Composable BoxScope.() -> Unit,
    bottom: @Composable BoxScope.() -> Unit,
) {
    TerminalViewport(
        modifier = modifier,
        hasAttachment = hasAttachment,
        terminal = terminal,
        search = search,
        attachment = attachment,
        entity = {},
        bottom = bottom,
    )
}

@Composable
internal fun TerminalViewport(
    modifier: Modifier,
    hasAttachment: Boolean,
    terminal: @Composable BoxScope.() -> Unit,
    search: @Composable BoxScope.() -> Unit,
    attachment: @Composable BoxScope.() -> Unit,
    entity: @Composable BoxScope.() -> Unit,
    bottom: @Composable BoxScope.() -> Unit,
) {
    Box(modifier) {
        terminal()
        Box(Modifier.matchParentSize(), content = bottom)
        BoxWithConstraints(Modifier.matchParentSize()) {
            // Even a very short viewport needs a scrollable strip below the search field.
            val reserve = if (hasAttachment) minOf(48.dp, maxHeight / 2) else 0.dp
            val searchLimit = maxHeight - reserve
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().heightIn(max = searchLimit), content = search)
                Box(Modifier.fillMaxWidth().weight(1f), content = attachment)
            }
        }
        Box(Modifier.matchParentSize(), content = entity)
    }
}

/** Scrolling into history leaves the bottom edge free for the jump button, even for a persistent receipt. */
internal fun attachmentAtTop(
    status: AttachmentStatus,
    bottomOccupied: Boolean,
    topRow: Int,
    cursorAtBottom: Boolean,
    entityAnchorsTop: Boolean? = null,
) = when {
    entityAnchorsTop == true && !bottomOccupied -> false
    entityAnchorsTop == false -> true
    else -> bottomOccupied || topRow < 0 || cursorAtBottom || (status is AttachmentStatus.Uploaded && status.inserted)
}

@Composable
internal fun AttachmentOverlay(
    ts: TermSession,
    uploads: AttachmentUploads,
    status: AttachmentStatus,
    canInsert: Boolean,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    if (status is AttachmentStatus.Uploaded && status.inserted && !status.copyFailed && focused) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle, ts, status.batchId) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                withContext(Dispatchers.Main.immediate) { delay(3_000) }
                uploads.dismiss(ts, status)
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shape = MokeShapes.card,
        shadowElevation = 4.dp,
        modifier = modifier.widthIn(max = MokeDimens.terminalControlsMaxWidth).fillMaxWidth(),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 14.dp, end = 4.dp)) {
            val manual = status is AttachmentStatus.Uploaded && !status.inserted
            val separateActions = manual || status is AttachmentStatus.Confirm
            val message = attachmentMessage(status)
            if (separateActions) Text(message, Modifier.padding(top = 10.dp, end = 10.dp), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (status is AttachmentStatus.Failed) {
                    Icon(Icons.Filled.Error, null, Modifier.padding(end = 8.dp), tint = colors.error)
                }
                if (!separateActions) {
                    Text(
                        message, Modifier.weight(1f).padding(vertical = 6.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (status is AttachmentStatus.Failed) colors.error else colors.onSurface,
                    )
                }
                FlowRow(
                    modifier = if (separateActions) Modifier.fillMaxWidth() else Modifier,
                    horizontalArrangement = Arrangement.End,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    when (status) {
                        is AttachmentStatus.Confirm -> {
                            TextButton(onClick = { uploads.dismiss(ts, status) }) { Text(stringResource(R.string.action_cancel)) }
                            TextButton(onClick = { uploads.confirm(ts) }) { Text(stringResource(R.string.attach_upload)) }
                        }
                        is AttachmentStatus.Uploading ->
                            TextButton(onClick = { uploads.cancel(ts) }) { Text(stringResource(R.string.action_cancel)) }
                        is AttachmentStatus.Uploaded -> {
                            if (manual && canInsert) {
                                TextButton(onClick = { uploads.insert(ts) }) { Text(stringResource(R.string.attach_insert)) }
                            }
                            TextButton(onClick = { uploads.copy(ts) }) { Text(stringResource(R.string.files_copy_path)) }
                        }
                        is AttachmentStatus.Failed -> if (status.canRetry && canInsert) {
                            TextButton(onClick = { uploads.retry(ts) }) { Text(stringResource(R.string.action_retry)) }
                        }
                    }
                    if (status is AttachmentStatus.Uploaded || status is AttachmentStatus.Failed) {
                        IconButton(onClick = { uploads.dismiss(ts, status) }) {
                            Icon(Icons.Filled.Close, stringResource(R.string.action_close))
                        }
                    }
                }
            }
            if (status is AttachmentStatus.Uploading) {
                val bar = Modifier.fillMaxWidth().padding(end = 10.dp, bottom = 5.dp).height(2.dp)
                val total = status.totalBytes
                if (total == null || total <= 0) LinearProgressIndicator(modifier = bar)
                else LinearProgressIndicator(progress = { (status.bytes.toFloat() / total).coerceIn(0f, 1f) }, modifier = bar)
            }
        }
    }
}

@Composable
internal fun attachmentMessage(status: AttachmentStatus): String {
    val context = LocalContext.current
    val resources = LocalResources.current
    return when (status) {
        is AttachmentStatus.Confirm -> resources.getQuantityString(R.plurals.attach_confirm, status.files, status.files)
        is AttachmentStatus.Uploading -> {
            val done = Formatter.formatShortFileSize(context, status.bytes)
            val progress = status.totalBytes?.let { "$done / " + Formatter.formatShortFileSize(context, it) } ?: done
            resources.getQuantityString(R.plurals.attach_uploading, status.files, status.files, progress)
        }
        is AttachmentStatus.Uploaded -> if (status.inserted) {
            resources.getQuantityString(R.plurals.attach_uploaded_inserted, status.paths.size, status.paths.size)
        } else {
            resources.getQuantityString(R.plurals.attach_uploaded, status.paths.size, status.paths.size, status.directory)
        }
        is AttachmentStatus.Failed -> status.message
    }
}
