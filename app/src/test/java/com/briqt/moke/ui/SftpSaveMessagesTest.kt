package com.briqt.moke.ui

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveField
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.terminal.sftp.FileEvidence
import java.io.IOException
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SftpSaveMessagesTest {
    @Test fun localizedOutcomesIdentifyMissingFieldsAndNeverShowPaths() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val evidence = SaveEvidence("/private", null, null, 0u)
        for (zh in listOf(false, true)) {
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                setLocale(if (zh) Locale.CHINESE else Locale.ENGLISH)
            })
            fun missing(vararg fields: SaveField) = context.saveMessage(
                SaveResult.NotWritten(SaveStage.VERIFY, SaveReason.MissingAttributes(fields.toList()), false),
            )
            fun text(id: Int, vararg args: Any) = context.getString(id, *args)
            assertEquals(text(R.string.sftp_save_stopped, text(R.string.sftp_save_missing, text(R.string.sftp_save_mtime))),
                missing(SaveField.MTIME))
            assertTrue(missing(SaveField.SIZE, SaveField.MODE).contains(
                if (zh) "文件大小、类型和权限" else "file size, file type and permissions",
            ))
            assertEquals("", context.saveMessage(SaveResult.Committed(evidence)))
            for ((result, word) in listOf(
                SaveResult.CommittedNeedsRefresh(SaveReason.Failed) to text(R.string.sftp_save_refresh),
                SaveResult.Unknown(SaveStage.RENAME, true) to text(R.string.sftp_save_unknown),
                SaveResult.PossiblyPartial(SaveStage.WRITE) to text(R.string.sftp_save_partial),
                SaveResult.Conflict(evidence, true) to text(R.string.sftp_save_residue),
                SaveResult.NotWritten(SaveStage.PERMISSIONS, SaveReason.Failed, false) to
                    text(R.string.sftp_save_permissions),
                SaveResult.NotWritten(SaveStage.PERMISSIONS, SaveReason.Ownership, false) to
                    text(R.string.sftp_save_stopped, text(R.string.sftp_save_owner)),
            )) {
                val message = context.saveMessage(result)
                assertTrue(message, word in message && evidence.path !in message)
            }
            // With an earlier save in doubt, the text may be in the file. Nothing claims that it is not.
            val stopped = SaveResult.NotWritten(SaveStage.VERIFY, SaveReason.Failed, false)
            val denied = SaveResult.NotWritten(SaveStage.VERIFY, SaveReason.Denied, false)
            val others = SaveResult.NotWritten(SaveStage.PERMISSIONS, SaveReason.Ownership, false)
            for (written in listOf(true, false)) {
                val before = UnsettledSave(written, null, FileEvidence("/private", null, null, null, 0u))
                val known = text(if (written) R.string.sftp_save_unread else R.string.sftp_save_unanswered)
                val checks = listOf(
                    context.saveMessage(stopped, IOException("offline"), before, check = true) to "offline",
                    context.saveMessage(denied, null, before, check = true) to text(R.string.sftp_permission_denied),
                    context.saveMessage(stopped, null, before, check = true) to text(R.string.sftp_save_unchecked, known, "").trim(),
                    context.saveMessage(stopped, IOException("offline"), before) to text(R.string.sftp_save_unwritten, known, "").trim(),
                    context.saveMessage(others, null, before) to text(R.string.sftp_save_owner),
                    context.saveAgain(before, R.string.sftp_save_again) to text(R.string.sftp_save_recheck, known),
                )
                for ((message, word) in checks) {
                    assertTrue(message, known in message && word in message)
                    assertFalse(message, listOf("未保存", "尚未", "Not saved", "not saved").any { it in message })
                }
            }
            assertEquals(text(R.string.sftp_save_stopped, "offline"), context.saveMessage(stopped, IOException("offline")))
        }
    }
}
