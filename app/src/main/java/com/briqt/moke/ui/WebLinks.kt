package com.briqt.moke.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.update.UpdateChecker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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

/** How a program is set to say that it waits, in the readme that is nearest to [language]. */
internal fun alertHelpUrl(language: String): String = UpdateChecker.REPO_URL +
    if (language == "zh") "/blob/main/README.zh-CN.md#%E7%A8%8B%E5%BA%8F%E7%AD%89%E4%BD%A0%E6%97%B6%E6%94%B6%E5%88%B0%E6%8F%90%E9%86%92"
    else "/blob/main/README.md#know-when-a-program-is-waiting"

/**
 * Shares a temporary cached remote file as strictly read-only (`FLAG_GRANT_READ_URI_PERMISSION`)
 * to another installed viewer app via [FileProvider]. It is deleted if no application can be asked.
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
        val app = context.applicationContext as MokeApplication
        app.kernelHost.scope.launch(Dispatchers.IO) { app.viewerFiles.discard(localFile) }
        Toast.makeText(context, context.getString(R.string.files_open_external_failed), Toast.LENGTH_SHORT).show()
    }
}

fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Moke Terminal", text))
    android.widget.Toast.makeText(context, context.getString(R.string.link_copied), android.widget.Toast.LENGTH_SHORT).show()
}
