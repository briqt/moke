package com.briqt.moke.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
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

/**
 * Opens web links inside an in-app Custom Tab when the URL is `http`/`https` and an Activity
 * context is available, falling back to standard `ACTION_VIEW` when Custom Tabs cannot handle it.
 */
fun openWebUrl(context: Context, url: String) {
    val uri = runCatching { url.toUri() }.getOrNull()
    val scheme = uri?.scheme?.lowercase()
    if (uri == null || (scheme != "http" && scheme != "https")) {
        Toast.makeText(context, context.getString(R.string.link_open_failed), Toast.LENGTH_SHORT).show()
        return
    }
    val activity = context.findActivity()
    if (activity != null) {
        val launched = runCatching {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(activity, uri)
        }.isSuccess
        if (launched) return
    }
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, uri)
        if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (activity ?: context).startActivity(intent)
    }.onFailure {
        Toast.makeText(context, context.getString(R.string.link_open_failed), Toast.LENGTH_SHORT).show()
    }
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
