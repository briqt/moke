package com.briqt.moke.ui

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SaveField
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.localized

internal fun Context.saveMessage(result: SaveResult): String {
    val message = when (result) {
        is SaveResult.Committed -> ""
        is SaveResult.Conflict -> ""
        is SaveResult.CommittedNeedsRefresh -> localized(R.string.sftp_save_refresh)
        is SaveResult.PossiblyPartial -> localized(R.string.sftp_save_partial)
        is SaveResult.Unknown -> localized(R.string.sftp_save_unknown)
        is SaveResult.NotWritten -> when (val reason = result.reason) {
            is SaveReason.MissingAttributes -> {
                val fields = reason.fields.joinToString(localized(R.string.sftp_save_separator)) {
                    localized(when (it) {
                        SaveField.SIZE -> R.string.sftp_save_size
                        SaveField.MTIME -> R.string.sftp_save_mtime
                        SaveField.MODE -> R.string.sftp_save_mode
                    })
                }
                localized(R.string.sftp_save_missing, fields)
            }
            SaveReason.Denied -> localized(R.string.sftp_save_denied)
            SaveReason.InvalidTarget -> localized(R.string.sftp_save_invalid)
            SaveReason.Failed -> localized(when (result.stage) {
                SaveStage.VERIFY -> R.string.sftp_save_verify
                SaveStage.PERMISSIONS -> R.string.sftp_save_permissions
                SaveStage.RENAME -> R.string.sftp_save_replace
                else -> R.string.sftp_save_failed
            })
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
