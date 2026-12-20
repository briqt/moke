package com.briqt.moke.terminal.attach

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Parcelable
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.ShareHandoff
import com.briqt.moke.ShareReceiverActivity
import com.briqt.moke.ui.MokeViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttachmentsTest {
    @org.junit.After fun finishApplication() {
        if (ApplicationProvider.getApplicationContext<Application>() is MokeApplication) {
            com.briqt.moke.ui.finishTerminalApplication()
        }
    }
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val photo = Uri.parse("content://media/external/images/media/42")
    private val second = Uri.parse("content://com.example.docs/files/7")
    private val own = Uri.parse("content://${app.packageName}.fileprovider/cache/secret.txt")

    @Before
    fun registerProviders() {
        fun register(uri: Uri, owner: String) {
            shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
                authority = uri.authority
                packageName = owner
                name = "$owner.Provider"
            })
        }
        register(photo, "com.example.media")
        register(second, "com.example.docs")
        register(own, app.packageName)
    }

    private fun clip(vararg items: ClipData.Item, types: Array<String> = arrayOf("image/png")) =
        ClipData(ClipDescription("x", types), items.first()).also { c -> items.drop(1).forEach(c::addItem) }

    @Test
    fun `text and copied links still paste as text`() {
        assertEquals(ClipPaste.Text, Attachments.fromClip(app, ClipData.newPlainText("x", "ls -la")))
        assertEquals(ClipPaste.Text, Attachments.fromClip(app, ClipData.newRawUri("x", Uri.parse("https://example.com/a"))))
        // An item that carries text is text, even if it also names a file.
        assertEquals(ClipPaste.Text, Attachments.fromClip(app, clip(ClipData.Item("caption", null, photo))))
    }

    @Test
    fun `content uris from other apps become files`() {
        assertEquals(ClipPaste.Files(listOf(photo, second)), Attachments.fromClip(app, clip(ClipData.Item(photo), ClipData.Item(second))))
        assertEquals(listOf(second, photo), Attachments.acceptAll(app, listOf(second, photo, second)))
        assertTrue(Attachments.acceptable(app, Uri.parse("content://0@media/file")))
        assertNull(Attachments.acceptAll(app, emptyList()))
    }

    @Test
    fun `this app never uploads its own private files`() {
        assertFalse(Attachments.acceptable(app, own))
        assertFalse(Attachments.acceptable(app, Uri.parse("content://0@${own.authority}/cache/secret.txt")))
        assertFalse(Attachments.acceptable(app, Uri.parse("content://com.example.missing/file")))
        assertEquals(ClipPaste.Unsupported, Attachments.fromClip(app, clip(ClipData.Item(own))))
        assertFalse(Attachments.acceptable(app, Uri.parse("file:///sdcard/a.png")))
        assertTrue(Attachments.acceptable(app, photo))
        assertNull(Attachments.acceptAll(app, listOf(photo, own)))
        assertEquals(ClipPaste.Unsupported, Attachments.fromClip(app, clip(ClipData.Item(photo), ClipData.Item(own))))
    }

    @Test
    fun `mixed clipboard skips file contents and takes the first actual text`() {
        val noReads = object : ContextWrapper(app) {
            override fun getContentResolver(): ContentResolver = error("Unexpected content read")
        }
        val mixed = clip(ClipData.Item(photo), ClipData.Item(""), ClipData.Item("message"), ClipData.Item("later"))
        assertEquals(ClipPaste.Text, Attachments.fromClip(app, mixed))
        assertEquals("message", Attachments.clipText(noReads, mixed))
        assertNull(Attachments.clipText(noReads, clip(ClipData.Item(photo))))
        assertEquals("caption", Attachments.clipText(noReads, clip(ClipData.Item("caption", null, photo))))
        assertEquals("title", Attachments.clipText(noReads, clip(ClipData.Item("", "<b>title</b>"))))
        val link = Uri.parse("https://example.com/a")
        assertEquals(link.toString(), Attachments.clipText(noReads, clip(ClipData.Item(link))))
    }

    @Test
    fun `the paste label follows the clip description without reading the clip`() {
        assertTrue(Attachments.clipLooksLikeFiles(ClipDescription("x", arrayOf("image/png"))))
        assertFalse(Attachments.clipLooksLikeFiles(ClipDescription("x", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN))))
        assertFalse(Attachments.clipLooksLikeFiles(ClipDescription("x", arrayOf("image/png", ClipDescription.MIMETYPE_TEXT_PLAIN))))
        assertFalse(Attachments.clipLooksLikeFiles(null))
    }

    @Test
    fun `a share is handed to the main screen with its files and read grant`() {
        val share = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, photo)
        val activity = Robolectric.buildActivity(ShareReceiverActivity::class.java, share).create().get()
        val forwarded = shadowOf(activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, forwarded.component?.className)
        assertEquals(MainActivity.ACTION_UPLOAD_FILES, forwarded.action)
        assertEquals(ShareHandoff.token, forwarded.getStringExtra(MainActivity.EXTRA_HANDOFF_TOKEN))
        assertEquals(photo, forwarded.clipData?.getItemAt(0)?.uri)
        assertTrue(forwarded.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(activity.isFinishing)
    }

    @Test
    @Config(application = MokeApplication::class)
    fun `main ignores forged uploads and rechecks every item from the receiver`() {
        fun upload() = Intent(MainActivity.ACTION_UPLOAD_FILES).apply { clipData = ClipData.newRawUri(null, photo) }
        val controller = Robolectric.buildActivity(MainActivity::class.java, upload()).create()
        try {
            val vm = ViewModelProvider(controller.get())[MokeViewModel::class.java]
            assertNull(vm.shareUpload.value)
            controller.newIntent(upload().putExtra(MainActivity.EXTRA_HANDOFF_TOKEN, "invalid"))
            assertNull(vm.shareUpload.value)
            val invalid = upload().putExtra(MainActivity.EXTRA_HANDOFF_TOKEN, ShareHandoff.token)
            invalid.clipData!!.addItem(ClipData.Item(own))
            controller.newIntent(invalid)
            assertNull(vm.shareUpload.value)
            assertEquals(controller.get().getString(R.string.attach_unreadable), ShadowToast.getTextOfLatestToast())
            val share = Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(second, photo))
                .apply { clipData = ClipData.newRawUri(null, second) }
            val receiver = Robolectric.buildActivity(ShareReceiverActivity::class.java, share).create().get()
            controller.newIntent(shadowOf(receiver).nextStartedActivity)
            val first = requireNotNull(vm.shareUpload.value)
            assertEquals(listOf(second, photo), first.uris)
            vm.requestShareUpload(first.uris)
            val secondRequest = requireNotNull(vm.shareUpload.value)
            assertFalse(vm.consumeShareUpload(first))
            assertTrue(vm.consumeShareUpload(secondRequest))
            assertNull(vm.shareUpload.value)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `unknown actions cannot forward clip data`() {
        val intent = Intent(Intent.ACTION_VIEW).apply { clipData = ClipData.newRawUri(null, photo) }
        val receiver = Robolectric.buildActivity(ShareReceiverActivity::class.java, intent).create().get()
        assertTrue(receiver.isFinishing)
        assertNull(shadowOf(receiver).nextStartedActivity)
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `invalid shares reject the entire batch even with a valid clip`() {
        val invalid = listOf(
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, own),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///a.png")),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, "invalid"),
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf<Parcelable>(photo, Intent())),
        )
        for (share in invalid) {
            share.clipData = ClipData.newRawUri(null, photo)
            val receiver = Robolectric.buildActivity(ShareReceiverActivity::class.java, share).create().get()
            assertNull(shadowOf(receiver).nextStartedActivity)
            assertTrue(receiver.isFinishing)
            assertEquals(receiver.getString(R.string.attach_unreadable), ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun `a share without files opens nothing`() {
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hello")
        val activity = Robolectric.buildActivity(ShareReceiverActivity::class.java, share).create().get()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(activity.isFinishing)
        assertEquals(activity.getString(R.string.share_no_files), ShadowToast.getTextOfLatestToast())
    }
}
