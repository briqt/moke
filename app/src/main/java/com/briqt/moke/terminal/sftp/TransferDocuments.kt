package com.briqt.moke.terminal.sftp

import android.content.ContentResolver
import android.content.ContentValues
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.LocalRefusal
import com.briqt.moke.core.uniffi.TransferSource
import kotlinx.coroutines.CancellationException
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.FileDescriptor

internal class TransferDocuments(
    private val resolver: ContentResolver,
    private val strings: TransferStrings,
    private val modified: (FileDescriptor) -> Long = { Os.fstat(it).st_mtim.run { tv_sec * 1_000_000_000 + tv_nsec } },
    private val onTreeUnusable: () -> Unit,
) {
    data class DownloadTarget(val uri: Uri, val tree: String)

    fun createTarget(name: String, tree: String?): DownloadTarget {
        if (!tree.isNullOrBlank()) {
            val uri = runCatching { createInTree(Uri.parse(tree), name) }.getOrNull()
            if (uri != null) return DownloadTarget(uri, tree)
            onTreeUnusable()
        }
        return DownloadTarget(createInDownloads(name), "")
    }

    // A viewer hint such as text/plain can make a provider append an unrelated extension.
    private fun downloadMime(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    private fun createInTree(tree: Uri, name: String): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return DocumentsContract.createDocument(resolver, parent, downloadMime(name), name)
            ?: throw IllegalStateException(strings.createFailed())
    }

    /**
     * 默认落点：系统「下载」下的 `Moke` 子目录，经 MediaStore 写入——**零存储权限、零选择器**。
     * 同名由 MediaStore 自己让位（`name (1).ext`），不覆盖。
     */
    private fun createInDownloads(name: String): Uri {
        // 先试子目录；部分系统不会为 RELATIVE_PATH 里不存在的子目录自动建文件夹，
        // 故插入后立即探一次写入：不通就删掉无效记录，退回「下载」根目录。
        insertDownload(name, "${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_SUBDIR")?.let { uri ->
            if (touchable(uri)) return uri
            runCatching { resolver.delete(uri, null, null) }
        }
        val fallback = insertDownload(name, Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException(strings.createFailed())
        if (!touchable(fallback)) {
            runCatching { resolver.delete(fallback, null, null) }
            throw IllegalStateException(strings.createFailed())
        }
        return fallback
    }

    private fun insertDownload(name: String, relativePath: String): Uri? = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, downloadMime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
        }
        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    }.getOrNull()

    /** 探一次能否真的写入（同时把 0 字节文件落地，后续的截断/追加模式才有对象）。 */
    private fun touchable(uri: Uri): Boolean =
        runCatching { resolver.openOutputStream(uri)?.use { } != null }.getOrDefault(false)

    /**
     * The length of an entry of system downloads and when it last changed, in nanoseconds, read from its file since
     * the index may lag behind.
     */
    fun measure(uri: String): HostAnswer {
        val target = Uri.parse(uri)
        if (target.authority != MediaStore.AUTHORITY) return HostAnswer.Refused(LocalRefusal.DENIED)
        if (exists(target) == false) return HostAnswer.Refused(LocalRefusal.MISSING)
        val (length, changed) = runCatching {
            resolver.openFileDescriptor(target, "r")?.use { it.statSize.knownLength() to modified(it.fileDescriptor) }
        }.getOrNull() ?: (null to null)
        return HostAnswer.Stat(null, changed, length?.toULong())
    }

    /**
     * Deletes an entry this app inserted into system downloads if its file still has [length], last
     * changed at [modified] and the request is still [live]; otherwise answers what it found. The provider
     * cannot delete on a condition, so a program writing between this check and the deletion still loses
     * its bytes. Without storage permissions the collection shows and deletes only the app's own entries.
     * Deleting an absent entry may throw, so success means the entry is no longer there afterwards.
     */
    fun discard(uri: String, length: ULong, modified: Long, live: () -> Boolean): HostAnswer {
        val now = measure(uri)
        if (now != HostAnswer.Stat(null, modified, length)) return now
        if (!live()) return HostAnswer.Failed
        val target = Uri.parse(uri)
        runCatching { resolver.delete(target, null, null) }
        return if (exists(target) == false) HostAnswer.Done else HostAnswer.Refused(LocalRefusal.DENIED)
    }

    /** Null when the provider gives no answer. */
    private fun exists(target: Uri): Boolean? = runCatching {
        resolver.query(target, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count > 0 }
    }.getOrNull()

    /** The name a document is stored under, which its provider may have changed. Never a guess. */
    fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 从 SAF URI 取显示名与大小；取不到大小返回 -1（进度显示为不确定）。 */
    fun queryNameSize(uri: Uri): Pair<String, Long> {
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val n = if (!c.isNull(0)) c.getString(0) else fallback
                        val s = if (!c.isNull(1)) c.getLong(1) else -1L
                        n to s
                    } else null
                }
        }.getOrNull() ?: (fallback to -1L)
    }

    companion object {
        /** 默认下载子目录（系统「下载」之下）。 */
        const val DEFAULT_SUBDIR = "Moke Terminal"

        /** The URI prefix of entries in system downloads. */
        fun systemDownloads(): String = "${MediaStore.Downloads.EXTERNAL_CONTENT_URI}/"
    }
}

internal fun ContentResolver.uploadSource(uri: Uri): TransferSource {
    val source = TransferSource(uri.toString(), null, null, null, null)
    try {
        query(uri, arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    fun field(name: String) = c.getColumnIndex(name).takeIf { it >= 0 && !c.isNull(it) }
                        ?.let { c.getLong(it).knownLength() }
                    source.size = field(OpenableColumns.SIZE)
                    source.modified = field(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                }
            }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Some providers support streams but no metadata.
    }
    return source
}
