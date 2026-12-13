package com.briqt.moke.ui

import android.app.Application
import android.net.Uri
import com.briqt.moke.R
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
