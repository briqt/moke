package com.briqt.moke.ui

import android.app.Application
import android.net.Uri
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import java.util.Locale
import com.briqt.moke.terminal.attach.knownTotalBytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ShareTargetTest {
    @Test fun busyAndConnectingHavePriorityOverMissingAccount() {
        assertEquals(R.string.attach_upload_in_progress, attachmentBlocker("", busy = true, ready = false))
        assertEquals(R.string.attach_connecting, attachmentBlocker("", busy = false, ready = false))
        assertEquals(R.string.attach_missing_user, attachmentBlocker("", busy = false, ready = true))
        assertNull(attachmentBlocker("user", busy = false, ready = true))
        assertEquals("SSH · [2001:db8::1]:2222 · via jump", tmuxTargetLabel("SSH", "", "2001:db8::1", 2222, "via jump"))
    }

    @Test fun namesCannotInjectControlsOrFakeExtensions() {
        assertEquals("a.txt", safeAttachmentName("dir/\u202ea\u2066.\nt\u0000xt\u2029"))
        assertNull(safeAttachmentName("\u202b\u2069\u061c\u200f\t"))
        assertTrue(safeAttachmentName("a".repeat(1000) + ".png")!!.endsWith(".png"))
    }

    @Test fun namesKeepSupplementaryCharactersAndTruncateAtCodePointBoundaries() {
        val emoji = "\uD83D\uDE80"
        assertEquals("a$emoji.png", safeAttachmentName("\uD800a$emoji\uDC00.png"))
        assertNull(safeAttachmentName("\uD800\uD800\u2066\uDC00"))
        val head = "a".repeat(63) + emoji
        val tail = emoji + "b".repeat(25) + ".png"
        assertEquals("$head…$tail", safeAttachmentName(head + "middle" + tail))
        assertEquals(emoji.repeat(96), safeAttachmentName(emoji.repeat(96)))
    }

    @Test fun englishSubmissionLabelMatchesTheBatchSize() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.ENGLISH) }
        val resources = app.createConfigurationContext(config).resources
        assertEquals("Upload and insert path", resources.getQuantityString(R.plurals.share_submit, 1))
        assertEquals("Upload and insert paths", resources.getQuantityString(R.plurals.share_submit, 2))
        assertEquals("one.txt (2 files total)", resources.getString(R.string.share_files_named, "one.txt", "2 files"))
    }

    @Test fun countIsIndependentOfBoundedMetadataAndUnknownSizes(): Unit = runBlocking {
        val uris = List(80) { Uri.parse("content://example.org/$it") }
        var reads = 0
        assertEquals(ShareSummary("name", null), describeShare(uris) { reads++; "name" to 2L })
        assertEquals(32, reads)
        assertEquals(ShareSummary("first", 4L), describeShare(uris.take(2)) { "first" to 2L })
        assertEquals(ShareSummary(null, null), describeShare(uris.take(1)) { throw SecurityException() })
        assertNull(knownTotalBytes(listOf(1L, null)))
        assertNull(knownTotalBytes(listOf(Long.MAX_VALUE, 1L)))
    }
}
