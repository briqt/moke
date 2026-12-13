package com.briqt.moke.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.briqt.moke.R
import com.briqt.moke.terminal.sftp.RemotePath
import java.io.File

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** A view intent for an `http`/`https` link that only browsable handlers accept; null for anything else. */
internal fun browserIntent(url: String): Intent? {
    val uri = runCatching { url.toUri() }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()
    if ((scheme != "http" && scheme != "https") || uri.host.isNullOrEmpty()) return null
    return Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
}

/** Opens an `http`/`https` link in the system's default browser (or the app the system picks for it). */
fun openWebUrl(context: Context, url: String) {
    val intent = browserIntent(url)
    if (intent == null) {
        Toast.makeText(context, context.getString(R.string.link_open_failed), Toast.LENGTH_SHORT).show()
        return
    }
    val activity = context.findActivity()
    if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { (activity ?: context).startActivity(intent) }.onFailure {
        Toast.makeText(context, context.getString(R.string.link_open_failed), Toast.LENGTH_SHORT).show()
    }
}

/** System share sheet for plain text. */
internal fun shareTextIntent(text: String): Intent =
    Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)

fun shareText(context: Context, text: String) {
    val intent = shareTextIntent(text)
    val activity = context.findActivity()
    if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { (activity ?: context).startActivity(intent) }
}

/**
 * Shares a temporary cached remote file as strictly read-only (`FLAG_GRANT_READ_URI_PERMISSION`)
 * to another installed viewer app via [FileProvider].
 */
fun openReadOnlyExternalFile(context: Context, localFile: File, displayName: String) {
    val launched = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", localFile)
        val mime = RemotePath.guessMime(displayName)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(viewIntent, displayName)
        val activity = context.findActivity()
        if (activity == null) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (activity ?: context).startActivity(chooser)
    }.isSuccess
    if (!launched) {
        Toast.makeText(context, context.getString(R.string.files_open_external_failed), Toast.LENGTH_SHORT).show()
    }
}

internal fun cleanupSharedViewerCaches(cacheDir: File) {
    listOf("shared_readonly", "pdf_viewer", "viewer_cache").forEach { sub ->
        runCatching { File(cacheDir, sub).takeIf { it.exists() }?.deleteRecursively() }
    }
}
