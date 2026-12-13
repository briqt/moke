package com.briqt.moke.terminal.attach

import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Html

/** One readable item from the clipboard or a share, described once before upload. */
data class AttachmentSource(val uri: Uri, val displayName: String?, val mime: String?, val size: Long?)

/** What a paste would deliver: plain text, files to upload, or files this app will not read. */
sealed interface ClipPaste {
    data object Text : ClipPaste
    data class Files(val uris: List<Uri>) : ClipPaste
    data object Unsupported : ClipPaste
}

object Attachments {
    private val TEXT_TYPES = setOf(
        ClipDescription.MIMETYPE_TEXT_PLAIN,
        ClipDescription.MIMETYPE_TEXT_HTML,
        ClipDescription.MIMETYPE_TEXT_URILIST,
        ClipDescription.MIMETYPE_TEXT_INTENT,
    )

    /**
     * Whether the clipboard looks like files rather than text, from its description only: reading the
     * description does not trigger the system's "pasted from clipboard" notice, reading the clip does.
     */
    fun clipLooksLikeFiles(description: ClipDescription?): Boolean {
        description ?: return false
        val types = (0 until description.mimeTypeCount).map { description.getMimeType(it) }
        return types.isNotEmpty() && types.none { it in TEXT_TYPES }
    }

    /**
     * Files only when every item is a `content://` URI without text: a clip that carries any text, or a
     * copied link, is pasted as text. An unacceptable file rejects the entire batch.
     */
    fun fromClip(context: Context, clip: ClipData): ClipPaste {
        if (clip.itemCount == 0) return ClipPaste.Text
        val uris = (0 until clip.itemCount).map { i ->
            val item = clip.getItemAt(i)
            // A raw http(s) URI is a copied link: it still pastes as its text.
            item.uri?.takeIf {
                it.scheme == ContentResolver.SCHEME_CONTENT && item.text.isNullOrEmpty() && item.htmlText.isNullOrEmpty()
            } ?: return ClipPaste.Text
        }
        return acceptAll(context, uris)?.let(ClipPaste::Files) ?: ClipPaste.Unsupported
    }

    @Suppress("UNUSED_PARAMETER")
    fun clipText(context: Context, clip: ClipData): String? {
        for (index in 0 until clip.itemCount) {
            val item = clip.getItemAt(index)
            item.text?.toString()?.takeIf { it.isNotEmpty() }?.let { return it }
            item.htmlText?.let { html ->
                val text = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString()
                if (text.isNotEmpty()) return text
            }
            val uri = item.uri ?: continue
            if (!uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) && uri != Uri.EMPTY) {
                return uri.toString()
            }
        }
        return null
    }

    /**
     * Only `content://` from other apps. A URI served by this app's own providers is refused: another app
     * could otherwise place one on the clipboard and have this app upload its own private files.
     */
    fun acceptable(context: Context, uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val authority = uri.authority?.substringAfterLast('@')?.takeIf { it.isNotEmpty() } ?: return false
        val owner = runCatching { context.packageManager.resolveContentProvider(authority, 0)?.packageName }
            .getOrNull() ?: return false
        return owner != context.packageName
    }

    fun acceptAll(context: Context, uris: List<Uri>): List<Uri>? =
        uris.distinct().takeIf { it.isNotEmpty() && it.all { uri -> acceptable(context, uri) } }

    /** Name, type and size as the providing app reports them; blocking, call off the main thread. */
    fun describe(context: Context, uri: Uri): AttachmentSource {
        val resolver = context.contentResolver
        var name: String? = null
        var size: Long? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it).takeIf { s -> s >= 0 } }
            }
        }
        return AttachmentSource(uri, name, runCatching { resolver.getType(uri) }.getOrNull(), size)
    }
}

/** Provider sizes are optional and untrusted. A partial or overflowing total is unknown. */
internal fun knownTotalBytes(sizes: List<Long?>): Long? {
    var total = 0L
    for (size in sizes) {
        if (size == null || size < 0L || size > Long.MAX_VALUE - total) return null
        total += size
    }
    return total
}
