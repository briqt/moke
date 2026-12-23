package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.freeze

/** [id] numbers the saves of a document, which may outlive the page they set out on. It is never reused. */
class EditorSave internal constructor(
    val id: Long,
    internal val path: String,
    internal val documentRevision: Int,
    internal val editRevision: Long,
    internal val body: String,
    internal val expected: FileEvidence,
    internal val reviewOnly: Boolean,
    /** On a question that follows a check: what the check says about the save before it. */
    internal val checked: CheckedSave? = null,
    /** On a question: the connection it was asked on. The answer counts for no other. */
    internal val asked: ULong? = null,
    /** On a question: the path leads to another folder than the text was read in. */
    internal val elsewhere: Boolean = false,
)

/**
 * A save after which the file has to be checked before anything is written again. It outlives failed checks and
 * dismissed questions; only a confirmed write or giving up the edit ends it.
 */
class UnsettledSave internal constructor(
    /** The write itself was confirmed. Only what it left could not be read back. */
    val written: Boolean,
    /** Digest of what was sent. */
    internal val sent: ByteArray?,
    /** What a check starts from. It need not belong to the text shown and never lets a save write. */
    internal val expected: FileEvidence,
)

/** Whose text a check found in the file. */
enum class CheckedFile { DRAFT, SENT, OTHER, UNREAD }

class CheckedSave(val written: Boolean, val file: CheckedFile)

private fun UnsettledSave.checked(reply: SaveReply) = CheckedSave(written, when {
    reply.file == null -> CheckedFile.UNREAD
    reply.file.contentEquals(reply.draft) -> CheckedFile.DRAFT
    reply.file.contentEquals(sent) -> CheckedFile.SENT
    else -> CheckedFile.OTHER
})

/** [count] is the save the editor compared its text with. That nothing differs from an earlier one says nothing about the file as it is now. */
internal fun FileViewerUiState.editorChanged(count: Int, dirty: Boolean, undo: Boolean, redo: Boolean) =
    if (!active) this else copy(
        dirty = dirty || this.dirty && count != savedCount, canUndo = undo, canRedo = redo, editRevision = editRevision + 1, pendingSave = null,
    )

internal fun FileViewerUiState.confirmation(id: Long): EditorSave? =
    pendingSave?.takeIf {
        active && !saving && !loading && !refreshing && unsaved && docMode == DocViewMode.EDIT &&
            it.id == id && it.asked != null && it.path == path &&
            it.documentRevision == documentRevision && it.editRevision == editRevision
    }

/**
 * What the document keeps of a save. [attached] says whether the page that sent it is still the open one: a question
 * belongs to that page and its draft, everything else to the document. Editing goes on: only the editor knows whether
 * more was typed, see [savedShown]. Without an editor the last edit it reported has to do.
 * [again] asks to save once more to be asked, [ahead] says that only an earlier version was saved, [recovery] is what
 * may help a save that was stopped.
 */
internal fun FileViewerUiState.finishSave(
    request: EditorSave, reply: SaveReply, message: String, attached: Boolean = true, again: String = "", ahead: String = "",
    recovery: NetworkRecovery? = null,
): FileViewerUiState {
    val text = content as? RemoteFileContent.Text ?: return this
    if (!active || savingId != request.id || path != request.path || documentRevision != request.documentRevision) return this
    val editing = docMode == DocViewMode.EDIT
    val moved = editRevision != request.editRevision
    val finished = copy(savingId = null, pendingSave = null, saveError = message, recovery = recovery)
    return when (val result = reply.result) {
        is SaveResult.Conflict -> if (!editing || moved || !attached) finished.copy(
            saveError = if (editing) "$again $message".trim() else message,
        ) else finished.copy(
            pendingSave = EditorSave(
                request.id, path, documentRevision, editRevision, request.body, result.observed.freeze(), request.reviewOnly,
                unsettled?.checked(reply), reply.connection,
                elsewhere = request.expected.folder.let { it != null && it != result.observed.folder },
            ),
        )
        is SaveResult.NotWritten -> finished
        is SaveResult.PossiblyPartial, is SaveResult.Unknown ->
            finished.copy(unsettled = UnsettledSave(written = false, reply.draft, request.expected))
        is SaveResult.Committed, is SaveResult.CommittedNeedsRefresh -> {
            val unread = result is SaveResult.CommittedNeedsRefresh
            val updated = if (result is SaveResult.Committed) result.snapshot.freeze().snapshot()
            else text.snapshot.copy(size = -1, mtime = -1, permissionsMask = null, permissions = "", evidence = null)
            finished.copy(
                content = text.copy(snapshot = updated, decoded = text.decoded.copy(text = request.body)),
                dirty = editing || moved,
                unsettled = if (unread && (editing || moved)) UnsettledSave(written = true, reply.draft, request.expected) else null,
                saveError = if (unread && (editing || moved)) ahead else message,
                savedCount = savedCount + 1,
            )
        }
    }
}

/**
 * Shows the document as the host holds it, with nothing left to save. Text whose file could not be read back has no
 * evidence to edit from, which [refresh] says. If a later save is in doubt, the file may not hold that text either, and
 * [look] says so instead.
 */
internal fun FileViewerUiState.leaveEditor(mode: DocViewMode, refresh: String, look: String = "") = copy(
    docMode = mode, dirty = false, pendingSave = null, unsettled = null, recovery = null,
    saveError = when {
        unsettled == null || content?.snapshot?.evidence != null -> ""
        unsettled.written -> refresh
        else -> look
    },
)

/** The editor holds exactly what save number [count] wrote and has stopped taking input. That does not settle a later save in doubt. */
internal fun FileViewerUiState.savedShown(count: Int, refresh: String) =
    if (!active || saving || savedCount != count || docMode != DocViewMode.EDIT || unsettled?.written == false) this
    else leaveEditor(modeBeforeEdit, refresh)

/** The editor crashed with its text. That gives nothing up: what was unsaved or in doubt stays until the user reads the file again or leaves. */
internal fun FileViewerUiState.editorLost() = if (docMode != DocViewMode.EDIT) this else copy(
    docMode = modeBeforeEdit, canUndo = false, canRedo = false, pendingSave = null,
)
