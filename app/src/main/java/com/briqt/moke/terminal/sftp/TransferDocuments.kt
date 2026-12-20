package com.briqt.moke.terminal.sftp

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns

internal class TransferDocuments(
    private val resolver: ContentResolver,
    private val strings: TransferManager.Strings,
    private val onTreeUnusable: () -> Unit,
) {
    fun createTarget(name: String, tree: String?): Uri {
        if (tree.isNullOrBlank()) return createInDownloads(name)
        return runCatching { createInTree(Uri.parse(tree), name) }.getOrElse {
            onTreeUnusable()
            createInDownloads(name)
        }
    }

    private fun createInTree(tree: Uri, name: String): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return DocumentsContract.createDocument(resolver, parent, RemotePath.guessMime(name), name)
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
            put(MediaStore.Downloads.MIME_TYPE, RemotePath.guessMime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
        }
        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    }.getOrNull()

    /** 探一次能否真的写入（同时把 0 字节文件落地，后续的截断/追加模式才有对象）。 */
    private fun touchable(uri: Uri): Boolean =
        runCatching { resolver.openOutputStream(uri)?.use { } != null }.getOrDefault(false)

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
        const val DEFAULT_SUBDIR = "Moke"
    }
}
