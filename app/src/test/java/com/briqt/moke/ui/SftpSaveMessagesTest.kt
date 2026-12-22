package com.briqt.moke.ui

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveField
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import java.util.Locale
import org.junit.Assert.assertEquals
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
            )) {
                val message = context.saveMessage(result)
                assertTrue(message, word in message && evidence.path !in message)
            }
        }
    }
}
