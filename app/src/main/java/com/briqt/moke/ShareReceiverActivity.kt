package com.briqt.moke

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.IntentCompat
import com.briqt.moke.terminal.attach.Attachments
import java.util.UUID

internal object ShareHandoff {
    val token: String = UUID.randomUUID().toString()
}

/**
 * Receives files shared from other apps and hands them to the main screen, which asks the user to pick
 * the session to upload to. It shows nothing itself, so sharing never opens a second copy of the app.
 */
class ShareReceiverActivity : Activity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleManager.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val share = intent ?: return
            if (share.action != Intent.ACTION_SEND && share.action != Intent.ACTION_SEND_MULTIPLE) return
            runCatching {
                val incoming = sharedUris(share)
                if (incoming.isEmpty()) {
                    Toast.makeText(this, R.string.share_no_files, Toast.LENGTH_SHORT).show()
                    return
                }
                val uris = requireNotNull(Attachments.acceptAll(this, incoming))
                val clip = ClipData.newRawUri(null, uris.first())
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                val forward = Intent(this, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_UPLOAD_FILES)
                    .putExtra(MainActivity.EXTRA_HANDOFF_TOKEN, ShareHandoff.token)
                    .addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                forward.clipData = clip
                startActivity(forward)
            }.getOrElse {
                Toast.makeText(this, R.string.attach_unreadable, Toast.LENGTH_SHORT).show()
            }
        } finally {
            finish()
        }
    }

    private fun sharedUris(intent: Intent): List<Uri> = buildList {
        if (intent.hasExtra(Intent.EXTRA_STREAM)) {
            if (intent.action == Intent.ACTION_SEND) {
                add(requireNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)))
            } else {
                val streams: List<*> = requireNotNull(
                    IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java),
                )
                streams.forEach { stream ->
                    require(stream is Uri)
                    add(stream)
                }
            }
        }
        intent.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let { add(it) }
            }
        }
    }
}
