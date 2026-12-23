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
            assertEquals(
                if (zh) "服务器未提供修改时间，无法安全保存。"
                else "Cannot save safely. The server did not report modification time.",
                missing(SaveField.MTIME),
            )
            assertTrue(missing(SaveField.SIZE, SaveField.MODE).contains(
                if (zh) "文件大小、类型和权限" else "file size, file type and permissions",
            ))
            assertEquals("", context.saveMessage(SaveResult.Committed(evidence)))
            for ((result, word) in listOf(
                SaveResult.CommittedNeedsRefresh(SaveReason.Failed) to if (zh) "已保存" else "Saved",
                SaveResult.Unknown(SaveStage.RENAME, true) to if (zh) "没有收到" else "No reply",
                SaveResult.PossiblyPartial(SaveStage.WRITE) to if (zh) "不完整" else "incomplete",
                SaveResult.Conflict(evidence, true) to if (zh) "临时文件" else "temporary file",
                SaveResult.NotWritten(SaveStage.PERMISSIONS, SaveReason.Failed, false) to
                    if (zh) "权限" else "permissions",
                SaveResult.NotWritten(SaveStage.PERMISSIONS, SaveReason.Ownership, false) to
                    if (zh) "未保存。此文件属于其他" else "Not saved. This file belongs to another",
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
                val known = when {
                    written -> if (zh) "上次已保存" else "The last save was written"
                    else -> if (zh) "没有收到上次保存的结果" else "The last save got no reply"
                }
                val checks = listOf(
                    context.saveMessage(stopped, IOException("offline"), before, check = true) to "offline",
                    context.saveMessage(denied, null, before, check = true) to if (zh) "拒绝" else "denied",
                    context.saveMessage(stopped, null, before, check = true) to if (zh) "未能核对" else "could not be checked",
                    context.saveMessage(stopped, IOException("offline"), before) to if (zh) "这次没有写入" else "Nothing was written this time",
                    context.saveMessage(others, null, before) to if (zh) "属于其他" else "belongs to another",
                    context.saveAgain(before, R.string.sftp_save_again) to if (zh) "核对" else "check",
                )
                for ((message, word) in checks) {
                    assertTrue(message, known in message && word in message)
                    assertFalse(message, listOf("未保存", "尚未", "Not saved", "not saved").any { it in message })
                }
            }
            assertEquals(if (zh) "未保存。offline" else "Not saved. offline", context.saveMessage(stopped, IOException("offline")))
        }
    }
}
