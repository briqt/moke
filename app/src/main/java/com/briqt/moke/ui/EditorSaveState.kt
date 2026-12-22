package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.freeze

/** The operation ID belongs to a single FilesWork page and is never reused. */
class EditorSave internal constructor(
    val id: Long,
    internal val path: String,
    internal val documentRevision: Int,
    internal val editRevision: Long,
    internal val body: String,
    internal val expected: FileEvidence,
    internal val reviewOnly: Boolean,
)

/** [count] is the save the editor compared its text with. That nothing differs from an earlier one says nothing about the file as it is now. */
internal fun FileViewerUiState.editorChanged(count: Int, dirty: Boolean, undo: Boolean, redo: Boolean) =
    if (!active) this else copy(
        dirty = dirty || this.dirty && count != savedCount, canUndo = undo, canRedo = redo, editRevision = editRevision + 1, pendingSave = null,
    )

internal fun FileViewerUiState.confirmation(id: Long, operation: Long?): EditorSave? =
    pendingSave?.takeIf {
        active && !saving && !loading && !refreshing && dirty && docMode == DocViewMode.EDIT &&
            it.id == id && id == operation && it.path == path &&
            it.documentRevision == documentRevision && it.editRevision == editRevision
    }

/** Editing goes on after a write: only the editor knows whether more was typed, see [savedShown]. */
internal fun FileViewerUiState.finishSave(request: EditorSave, result: SaveResult, message: String, draftChanged: String = ""): FileViewerUiState {
    val text = content as? RemoteFileContent.Text ?: return this
    if (!active || savingId != request.id || path != request.path || documentRevision != request.documentRevision) return this
    val sameDraft = editRevision == request.editRevision && docMode == DocViewMode.EDIT
    val finished = copy(savingId = null, pendingSave = null, saveError = message)
    return when (result) {
        is SaveResult.Conflict -> if (!sameDraft) finished.copy(
            saveError = "$draftChanged $message".trim(),
        ) else finished.copy(
            pendingSave = EditorSave(
                request.id, path, documentRevision, editRevision, request.body, result.observed.freeze(), request.reviewOnly,
            ),
        )
        is SaveResult.NotWritten -> finished
        is SaveResult.PossiblyPartial, is SaveResult.Unknown -> finished.copy(reviewRequired = true)
        is SaveResult.Committed, is SaveResult.CommittedNeedsRefresh -> {
            val updated = if (result is SaveResult.Committed) result.snapshot.freeze().snapshot()
            else text.snapshot.copy(size = -1, mtime = -1, permissionsMask = null, permissions = "", evidence = null)
            finished.copy(
                content = text.copy(snapshot = updated, decoded = text.decoded.copy(text = request.body)),
                dirty = true,
                reviewRequired = false,
                savedCount = savedCount + 1,
            )
        }
    }
}

/** The editor holds exactly what save number [count] wrote and has stopped taking input. That does not settle a later save in doubt. */
internal fun FileViewerUiState.savedShown(count: Int) =
    if (!active || saving || savedCount != count || docMode != DocViewMode.EDIT || reviewRequired) this
    else copy(docMode = modeBeforeEdit, dirty = false)
