package com.briqt.moke.ui

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SaveField
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.localized
import com.briqt.moke.net.connectFailureText
import java.io.IOException

/** What there is to say of a save that is still to be checked. */
private fun Context.inDoubt(save: UnsettledSave) =
    localized(if (save.written) R.string.sftp_save_unread else R.string.sftp_save_unanswered)

/** Asks for another tap: to save, in the words of [plain], or to check the save [before]. */
internal fun Context.saveAgain(before: UnsettledSave?, plain: Int): String =
    if (before == null) localized(plain) else localized(R.string.sftp_save_recheck, inDoubt(before))

/**
 * How a save ended. [stopped] is what kept it from being sent at all. While the save [before] it is in doubt the text
 * may well be in the file, so this one only speaks for itself: a [check] that was not made or a write that was not.
 */
internal fun Context.saveMessage(
    result: SaveResult, stopped: Exception? = null, before: UnsettledSave? = null, check: Boolean = false,
): String {
    val reason = if (stopped is IOException) stopped.connectFailureText(this) else ""
    val message = when {
        result is SaveResult.NotWritten && before != null -> localized(
            if (check) R.string.sftp_save_unchecked else R.string.sftp_save_unwritten,
            inDoubt(before), if (stopped != null) reason else refusal(result, plain = false),
        ).trim()
        stopped != null -> if (reason.isBlank()) localized(R.string.sftp_save_failed) else localized(R.string.sftp_save_stopped, reason)
        else -> when (result) {
            is SaveResult.Committed -> ""
            is SaveResult.Conflict -> ""
            is SaveResult.CommittedNeedsRefresh -> localized(R.string.sftp_save_refresh)
            is SaveResult.PossiblyPartial -> localized(R.string.sftp_save_partial)
            is SaveResult.Unknown -> localized(R.string.sftp_save_unknown)
            is SaveResult.NotWritten -> refusal(result, plain = true)
        }
    }
    val residue = when (result) {
        is SaveResult.Conflict -> result.temporaryLeft
        is SaveResult.NotWritten -> result.temporaryLeft
        is SaveResult.Unknown -> result.temporaryLeft
        else -> false
    }
    return if (residue) "$message ${localized(R.string.sftp_save_residue)}".trim() else message
}

/** Why the server's file was left alone. Unless [plain], without saying that the text was not saved. */
private fun Context.refusal(result: SaveResult.NotWritten, plain: Boolean): String {
    fun because(text: String) = if (plain) localized(R.string.sftp_save_stopped, text) else text
    return when (val reason = result.reason) {
        is SaveReason.MissingAttributes -> {
            val fields = reason.fields.joinToString(localized(R.string.sftp_save_separator)) {
                localized(when (it) {
                    SaveField.SIZE -> R.string.sftp_save_size
                    SaveField.MTIME -> R.string.sftp_save_mtime
                    SaveField.MODE -> R.string.sftp_save_mode
                })
            }
            because(localized(R.string.sftp_save_missing, fields))
        }
        SaveReason.Denied -> localized(if (plain) R.string.sftp_save_denied else R.string.sftp_permission_denied)
        SaveReason.Ownership -> because(localized(R.string.sftp_save_owner))
        SaveReason.InvalidTarget -> because(localized(R.string.sftp_save_invalid))
        SaveReason.Failed -> when {
            result.stage == SaveStage.RENAME -> localized(R.string.sftp_save_replace)
            !plain -> ""
            else -> localized(when (result.stage) {
                SaveStage.VERIFY -> R.string.sftp_save_verify
                SaveStage.PERMISSIONS -> R.string.sftp_save_permissions
                else -> R.string.sftp_save_failed
            })
        }
    }
}
