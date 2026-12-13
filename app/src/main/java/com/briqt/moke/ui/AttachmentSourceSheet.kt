package com.briqt.moke.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.briqt.moke.R
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.terminal.attach.attachmentInput
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun AttachmentSourceSheet(
    ts: TermSession,
    uploads: AttachmentUploads,
    targetLabel: String,
    onChoose: (images: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val reason = observeAttachmentBlocker(ts, uploads)
    val status by ts.attachments.collectAsState()
    AttachmentSheet(onDismiss) {
        Text(targetLabel, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val progress = status as? AttachmentStatus.Uploading
            val receipt = status as? AttachmentStatus.Uploaded
            if (receipt != null) {
                AttachmentHint(attachmentMessage(receipt))
                if (!receipt.inserted) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = {
                            if (ts.attachments.value === receipt) uploads.insert(ts)
                            if (ts.attachments.value == null) onDismiss()
                        }) { Text(stringResource(R.string.attach_insert)) }
                        TextButton(onClick = {
                            if (ts.attachments.value === receipt) uploads.copy(ts)
                            if (ts.attachments.value == null) onDismiss()
                        }) { Text(stringResource(R.string.attach_copy)) }
                    }
                }
            }
            when {
                progress != null -> AttachmentHint(attachmentMessage(progress))
                reason != null -> AttachmentHint(stringResource(reason))
                else -> {
                    AttachmentHint(stringResource(R.string.attach_source_hint))
                    if (receipt?.inserted == false) AttachmentHint(stringResource(R.string.attach_replace_receipt))
                    SettingsGroup {
                        NavRow(Icons.Filled.Image, stringResource(R.string.attach_images), onClick = { onChoose(true) })
                        NavRow(Icons.Filled.Description, stringResource(R.string.attach_documents), onClick = { onChoose(false) })
                    }
                }
            }
        }
    }
}

internal enum class PickerDecision { REJECT, UPLOAD_ONLY, INSERT_IF_UNCHANGED }

/** A visit survives the system picker pause. Navigating to even the same ID creates another visit. */
internal class AttachmentPick(val session: TermSession, val visit: Screen.Terminal, val imagesOnly: Boolean = false) {
    val token = UUID.randomUUID().toString()
    private val route = session.scopeKey
    val input = session.attachmentInput()
    private var launched = false
    private var handlingResult = false

    fun decision(current: TermSession?, page: Screen.Terminal?, routeMatches: Boolean, paneVerified: Boolean): PickerDecision {
        if (page !== visit || visit.sessionId != session.id || current !== session || !routeMatches ||
            current.scopeKey != route || !current.alive.value || !current.dataReady.value || current.connectFailed.value
        ) return PickerDecision.REJECT
        return if (paneVerified && input != null && input == current.attachmentInput()) PickerDecision.INSERT_IF_UNCHANGED
        else PickerDecision.UPLOAD_ONLY
    }

    /** Only a successful handoff may leave a request waiting for a result across recreation. */
    suspend fun launchOnce(
        pending: MutableStateFlow<AttachmentPick?>,
        validate: suspend () -> Boolean,
        launch: () -> Unit,
    ) {
        if (launched || pending.value !== this) return
        try {
            if (!validate() || pending.value !== this) return
            currentCoroutineContext().ensureActive()
            launch()
            launched = true
        } finally {
            if (!launched) pending.compareAndSet(this, null)
        }
    }

    /** The expected picker pause ends at resume. Losing foreground during either check is sticky. */
    suspend fun finish(
        pending: MutableStateFlow<AttachmentPick?>,
        lifecycle: Lifecycle,
        verifyPane: suspend () -> Boolean,
        checkTarget: suspend () -> Int?,
        deliver: (reason: Int?, allowInsertion: Boolean) -> Unit,
    ) {
        if (handlingResult || pending.value !== this) return
        handlingResult = true
        var paused = false
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) paused = true }
        try {
            lifecycle.withResumed { lifecycle.addObserver(observer) }
            if (pending.value !== this) return
            val verified = verifyPane()
            if (pending.value !== this) return
            val reason = checkTarget()
            currentCoroutineContext().ensureActive()
            if (pending.value !== this) return
            deliver(reason, verified && !paused && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        } finally {
            lifecycle.removeObserver(observer)
            pending.compareAndSet(this, null)
        }
    }
}

/** Both launchers belong to the app composition, independent of any terminal, menu or sheet. */
@Composable
internal fun rememberAttachmentPicker(
    vm: MokeViewModel,
    currentPage: () -> Screen.Terminal?,
): (TermSession, Boolean) -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val manager = vm.sessions
    val pending = vm.pendingAttachmentPick
    val active by pending.collectAsState()
    var launching by remember { mutableStateOf(false) }
    fun notice(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    // A distinct registry key keeps a late result from a superseded picker out of a newer request.
    val request = active
    key(request?.token) {
        val scope = rememberCoroutineScope()
        fun result(uris: List<Uri>) {
            if (request == null || pending.value !== request) return
            if (uris.isEmpty()) {
                pending.compareAndSet(request, null)
                return
            }
            val ts = request.session
            if (currentPage() !== request.visit || manager.get(ts.id) !== ts || vm.shareUpload.value != null) {
                pending.compareAndSet(request, null)
                return notice(R.string.attach_changed)
            }
            scope.launch {
                request.finish(
                    pending, lifecycle,
                    verifyPane = {
                        // Polling pauses while the picker is foreground. Require a fresh managed pane.
                        request.input?.managed != true || withTimeoutOrNull(5_000) {
                            ts.tmuxCoordinator.freshPane()
                        } != null
                    },
                    checkTarget = { manager.checkAttachmentTarget(ts) },
                ) { reason, allowInsertion ->
                    if (reason == R.string.attach_upload_in_progress) return@finish notice(reason)
                    val decision = request.decision(manager.get(ts.id), currentPage(), reason == null, allowInsertion)
                    if (decision == PickerDecision.REJECT || vm.shareUpload.value != null) return@finish notice(R.string.attach_changed)
                    manager.attachmentUploads.start(
                        ts, uris.distinct(), onRejected = ::notice,
                        input = request.input.takeIf { decision == PickerDecision.INSERT_IF_UNCHANGED },
                    )
                }
            }
        }
        val images = rememberLauncherForActivityResult(PickMultipleVisualMedia(), ::result)
        val files = rememberLauncherForActivityResult(OpenMultipleDocuments(), ::result)
        LaunchedEffect(request) {
            if (request == null) return@LaunchedEffect
            try {
                request.launchOnce(pending, validate = {
                    val reason = manager.checkAttachmentTarget(request.session)
                    if (pending.value !== request) return@launchOnce false
                    val valid = reason == null && currentPage() === request.visit && vm.shareUpload.value == null &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    if (!valid) notice(reason ?: R.string.attach_changed)
                    valid
                }) {
                    if (request.imagesOnly) images.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                    else files.launch(arrayOf("*/*"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                notice(R.string.attach_picker_failed)
            } finally {
                launching = false
            }
        }
    }
    return choose@{ ts, imagesOnly ->
        if (launching) return@choose
        val page = currentPage()
        if (page?.sessionId != ts.id) return@choose notice(R.string.attach_changed)
        launching = true
        pending.value = AttachmentPick(ts, page, imagesOnly)
    }
}
