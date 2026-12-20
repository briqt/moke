package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.CreateKind
import com.briqt.moke.core.uniffi.PreviewFormat
import java.io.File
import java.util.UUID

/**
 * Private copies the kernel writes for the reads of file owners. Each copy is named by a token, belongs to one
 * read of one root and lives in that root's own directory. Once a read is released, only the copy it received
 * survives, and a copy asked for after the release is refused. A received copy is its receiver's to [discard].
 */
internal class ViewerFiles(private val cacheDir: File) {
    private class Copy(val file: File, val dir: File?)
    private data class Read(val root: ULong, val read: ULong)

    private var next = 0uL
    private var swept = false
    private val copies = HashMap<Read, MutableMap<ULong, Copy>>()
    private val released = HashSet<Read>()

    /** A new private copy for [read] of [root], or null once that read was released. */
    @Synchronized
    fun create(root: ULong, read: ULong, kind: CreateKind): Pair<ULong, File>? {
        val key = Read(root, read)
        if (key in released) return null
        // What earlier processes left goes before this process writes its first copy.
        if (!swept) {
            swept = true
            AREAS.forEach { File(cacheDir, it).deleteRecursively() }
        }
        val copy = when (kind) {
            is CreateKind.Cache -> {
                val dir = File(cacheDir, "${if (kind.format == PreviewFormat.PDF) PDF else CACHE}/$root")
                Copy(File(dir, "${UUID.randomUUID()}.${extension(kind.format)}"), null)
            }
            is CreateKind.Shared -> {
                val dir = File(cacheDir, "$SHARED/$root/${UUID.randomUUID()}")
                Copy(File(dir, safeName(kind.name)), dir)
            }
            is CreateKind.Download -> return null
        }
        copy.file.parentFile?.mkdirs()
        val token = ++next
        copies.getOrPut(key) { HashMap() }[token] = copy
        return token to copy.file
    }

    /** Whether [token] is still a copy of [read] of [root] that nobody received. */
    @Synchronized
    fun holds(root: ULong, read: ULong, token: ULong): Boolean = copies[Read(root, read)]?.containsKey(token) == true

    /** Takes the copy [token] out of [read] of [root]; from then on the caller deletes it with [discard]. */
    @Synchronized
    fun accept(root: ULong, read: ULong, token: ULong): File? =
        copies[Read(root, read)]?.remove(token)?.file

    /** Deletes every copy of [read] of [root] that was not accepted, and refuses later ones. */
    fun release(root: ULong, read: ULong) {
        val left = synchronized(this) {
            val key = Read(root, read)
            released.add(key)
            copies.remove(key)?.values.orEmpty()
        }
        left.forEach { discard(it.file) }
    }

    /** Releases every read of [root] once it is gone, and forgets their releases. Received copies stay. */
    fun close(root: ULong) {
        val left = synchronized(this) {
            released.removeAll { it.root == root }
            val reads = copies.keys.filter { it.root == root }
            reads.flatMap { copies.remove(it)?.values.orEmpty() }
        }
        left.forEach { discard(it.file) }
        AREAS.forEach { File(cacheDir, "$it/$root").delete() }
    }

    /** Deletes a copy and the directories it alone kept. */
    fun discard(file: File) {
        file.delete()
        val areas = AREAS.map { File(cacheDir, it).absoluteFile }
        var dir: File? = file.absoluteFile.parentFile
        while (true) {
            val current = dir ?: break
            if (current in areas || areas.none { current.startsWith(it) } || !current.delete()) break
            dir = current.parentFile
        }
    }

    private companion object {
        const val PDF = "pdf_viewer"
        const val CACHE = "viewer_cache"
        const val SHARED = "shared_readonly"
        val AREAS = listOf(PDF, CACHE, SHARED)

        fun extension(format: PreviewFormat) = when (format) {
            PreviewFormat.PDF -> "pdf"
            PreviewFormat.SVG -> "svg"
            PreviewFormat.BITMAP_IMAGE -> "img"
            else -> "txt"
        }

        fun safeName(name: String): String {
            val safe = name.replace(Regex("[/\\\\\\u0000]"), "_").trim()
            return if (safe.isEmpty() || safe == "." || safe == "..") "file" else safe
        }
    }
}
