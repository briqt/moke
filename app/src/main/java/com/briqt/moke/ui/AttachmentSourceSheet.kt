package com.briqt.moke.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.briqt.moke.R
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.terminal.attach.attachmentInput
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
        Text(targetLabel)
        val progress = status as? AttachmentStatus.Uploading
        when {
            progress != null -> AttachmentHint(attachmentMessage(progress))
            reason != null -> AttachmentHint(stringResource(reason))
            else -> {
                (status as? AttachmentStatus.Uploaded)?.let { AttachmentHint(attachmentMessage(it)) }
                AttachmentHint(stringResource(R.string.attach_source_hint))
                SettingsGroup {
                    NavRow(Icons.Filled.Image, stringResource(R.string.attach_images), onClick = { onChoose(true) })
                    NavRow(Icons.Filled.Description, stringResource(R.string.attach_documents), onClick = { onChoose(false) })
                }
            }
        }
    }
}

internal enum class PickerDecision { REJECT, UPLOAD_ONLY, INSERT_IF_UNCHANGED }

/** A visit survives the system picker pause. Navigating to even the same ID creates another visit. */
internal class AttachmentPick(val session: TermSession, val visit: Screen.Terminal) {
    private val route = session.scopeKey
    val input = session.attachmentInput()

    fun decision(current: TermSession?, page: Screen.Terminal?, routeMatches: Boolean, paneVerified: Boolean): PickerDecision {
        if (page !== visit || visit.sessionId != session.id || current !== session || !routeMatches ||
            current.scopeKey != route || !current.alive.value || !current.dataReady.value || current.connectFailed.value
        ) return PickerDecision.REJECT
        return if (paneVerified && input != null && input == current.attachmentInput()) PickerDecision.INSERT_IF_UNCHANGED
        else PickerDecision.UPLOAD_ONLY
    }
}

/** Both launchers belong to the app composition, independent of any terminal, menu or sheet. */
@Composable
internal fun rememberAttachmentPicker(
    vm: MokeViewModel,
    currentPage: () -> Screen.Terminal?,
): (TermSession, Boolean) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val manager = vm.sessions
    fun notice(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun result(uris: List<Uri>) {
        val request = vm.pendingAttachmentPick
        vm.pendingAttachmentPick = null
        if (uris.isEmpty()) return
        if (request == null) return notice(R.string.attach_changed)
        scope.launch {
            lifecycle.withResumed { }
            val ts = request.session
            if (currentPage() !== request.visit || manager.get(ts.id) !== ts || vm.shareUpload.value != null) {
                return@launch notice(R.string.attach_changed)
            }
            // Polling pauses while the picker is foreground. Verify a managed pane with a new read.
            val paneVerified = request.input?.managed != true || withTimeoutOrNull(5_000) {
                ts.tmuxCoordinator.freshPane()
            } != null
            val reason = manager.checkAttachmentTarget(ts)
            if (reason == R.string.attach_upload_in_progress) return@launch notice(reason)
            val decision = request.decision(manager.get(ts.id), currentPage(), reason == null, paneVerified)
            if (decision == PickerDecision.REJECT || vm.shareUpload.value != null) return@launch notice(R.string.attach_changed)
            manager.attachmentUploads.start(
                ts, uris.distinct(), onRejected = ::notice,
                input = request.input.takeIf { decision == PickerDecision.INSERT_IF_UNCHANGED },
            )
        }
    }
    val images = rememberLauncherForActivityResult(PickMultipleVisualMedia(), ::result)
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments(), ::result)
    return choose@{ ts, imagesOnly ->
        val page = currentPage()
        if (page?.sessionId != ts.id || vm.pendingAttachmentPick != null) return@choose notice(R.string.attach_changed)
        val request = AttachmentPick(ts, page)
        vm.pendingAttachmentPick = request
        scope.launch {
            val reason = manager.checkAttachmentTarget(ts)
            if (request !== vm.pendingAttachmentPick) return@launch
            if (reason != null || currentPage() !== page || vm.shareUpload.value != null) {
                vm.pendingAttachmentPick = null
                return@launch notice(reason ?: R.string.attach_changed)
            }
            try {
                if (imagesOnly) images.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                else files.launch(arrayOf("*/*"))
            } catch (_: RuntimeException) {
                vm.pendingAttachmentPick = null
                notice(R.string.attach_picker_failed)
            }
        }
    }
}
