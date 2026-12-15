package com.briqt.moke.terminal.sftp

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.PreviewRead
import com.briqt.moke.core.uniffi.planPreview
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.data.Route
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.causeChain
import com.briqt.moke.net.recovery
import com.briqt.moke.terminal.RustSshConnection
import com.briqt.moke.terminal.SshConnector
import com.briqt.moke.terminal.SshIdentityException
import com.briqt.moke.terminal.TailscaleSshAuth
import com.briqt.moke.terminal.TailscaleSshAuthException
import com.briqt.moke.terminal.TmuxOwnerProof
import com.briqt.moke.terminal.TmuxRemote
import com.briqt.moke.terminal.TmuxScripts
import com.briqt.moke.terminal.execTmuxChannel
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

internal class DirectoryPreviewException : IOException()

/** A rejected identity, approval or route needs explicit recovery. */
internal fun shouldRetrySftpBrowse(failure: Throwable): Boolean =
    failure.causeChain().none {
        it is SshIdentityException || it is TailscaleSshAuthException || it is RouteUnavailable ||
            it is CancellationException || it is DirectoryPreviewException ||
            (it is NetworkException && it.recovery?.kind != RecoveryKind.RETRY)
    }

/** True when an SFTP status error came from a live server response rather than a broken transport. */
internal fun isMissingSftpPath(t: Throwable): Boolean =
    generateSequence(t) { it.cause }.take(8).any { it is SftpStatusException && it.statusCode == SftpStatus.NO_SUCH_FILE }

internal fun isLiveServerSftpStatus(t: Throwable): Boolean =
    t is SftpStatusException &&
        t.statusCode != SftpStatus.NO_CONNECTION &&
        t.statusCode != SftpStatus.CONNECTION_LOST

/** 远端目录里的一项。[mtime] 是 epoch 秒（SFTP 协议口径）。 */
data class RemoteEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val isLink: Boolean,
    val size: Long,
    val mtime: Long,
    /** rwxr-xr-x 形式；解析不出时为空串。 */
    val permissions: String,
)

/** 续传判定用的远端文件身份。 */
data class RemoteStat(val size: Long, val mtime: Long, val isDir: Boolean)

/**
 * 一条独立的 SFTP 连接。
 *
 * **为什么不复用终端那条连接**：大文件传输会吃满 SSH 窗口，共用时打字会卡；独立连接还让
 * "终端重连不打断传输"成立。mosh 主机本来就没有长连接可复用。代价是打开文件页要多一次握手，
 * 换来的是行为在 SSH / mosh / 无会话三种情况下完全一致。
 *
 * 除 [abort] 与取消认证外，所有操作都由调用方切到 IO 线程阻塞执行。
 * 每个 [SftpSession] 同一时刻只应有一个使用者（浏览一个、每条传输各自一个）。
 */
class SftpSession(
    host: HostSummary,
    jumpHost: HostSummary?,
    context: Context,
    /** 第一跳的网络（见 `resolveRoute`）；null = 直连。 */
    network: NetworkSummary? = null,
    expectedEpoch: Long? = null,
) : Closeable {

    private val appContext = context.applicationContext
    private val access = (appContext as MokeApplication).connectionAccess
    private val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    internal val authenticationOwner = TailscaleSshAuth.Owner()

    /**
     * 连接期间收到的 TOFU 等提示；没有终端可写，由调用方接到 UI（失败原因/横幅）。
     * **一次性**：读取即清空——否则连接时那句"已记录主机指纹"会一直粘在后面每一条错误上，
     * 把无关的失败说成像是主机密钥出了问题。
     */
    @Volatile private var notice: String? = null

    fun consumeNotice(): String? {
        val n = notice
        notice = null
        return n
    }

    private val conn = AtomicReference<RustSshConnection?>()
    private val sftp = AtomicReference<RustSftpClient?>()
    @Volatile private var closed = false

    /** Publish each resource before the next blocking operation. Close also wins a late acquisition. */
    private fun client(): RustSftpClient {
        if (closed) throw IOException("session closed")
        sftp.get()?.let { return it }
        val connector = SshConnector(appContext, access) { notice = it }
        val connected = connector.connect(binding, heartbeat = true, authOwner = authenticationOwner)
        conn.set(connected)
        try {
            if (closed) throw IOException("session closed")
            val opened = connected.openSftp()
            sftp.set(opened)
            if (closed) throw IOException("session closed")
            return opened
        } catch (failure: Throwable) {
            resetConnection()
            throw failure
        }
    }

    /** Ensures the underlying SSH + SFTP session is connected once without retrying failed handshakes. */
    fun ensureConnected() {
        client()
    }

    /** Probes the witnessed non-tmux shell working directory over the already-open SSH connection. */
    internal fun probeWitnessedShellCwd(
        scripts: TmuxScripts,
        nonce: String,
        expectedOwner: TmuxOwnerProof?,
    ): String? {
        client()
        val exec = conn.get()?.exec ?: return null
        val output = runCatching { execTmuxChannel(exec, TmuxRemote.shellCwd(scripts, nonce)) }.getOrNull() ?: return null
        return TmuxRemote.parseShellCwd(output, nonce, expectedOwner)
    }

    /**
     * 浏览类操作的执行包装：连接已死时**重连一次再试**。
     *
     * 文件页会长时间停在那里（用户去看别的、传输在跑），连接被掐断是常态而不是异常；
     * 让用户对着"Software caused connection abort"点刷新是把实现细节甩给用户。
     * 只重试一次、且只对浏览类操作——传输有自己的断点与重试语义，不能在这里偷偷重来。
     */
    private fun <T> withReconnect(cancelled: () -> Boolean = { false }, block: (RustSftpClient) -> T): T = try {
        block(client())
    } catch (t: Throwable) {
        if (closed || cancelled() || !shouldRetrySftpBrowse(t) || isLiveServerSftpStatus(t)) throw t
        resetConnection()
        block(client())
    }

    private fun resetConnection(abort: Boolean = false) {
        val channel = sftp.getAndSet(null)
        val connection = conn.getAndSet(null)
        // Both operations only signal the native runtime. Always release the route, even on a late open.
        try {
            if (abort) channel?.abort() else channel?.close()
        } finally {
            connection?.close()
        }
    }

    /** 远端家目录的绝对路径（`.` 的规范化结果）。 */
    fun homePath(): String = withReconnect { it.canonicalize(".") }

    /** 把可能含 `~`、`..`、相对段的路径变成绝对路径。 */
    fun canonicalize(path: String): String = withReconnect { it.canonicalize(path) }

    fun list(path: String): List<RemoteEntry> = withReconnect { it.ls(path) }
        .filter { isSafeWireEntryName(it.name) }
        .map { entry ->
            val attrs = entry.attributes
            val child = RemotePath.join(path, entry.name)
            val link = attrs.type == SftpFileType.SYMLINK
            RemoteEntry(
                name = entry.name,
                path = child,
                // Listing reports the link itself. Only navigation needs to know whether it targets a directory.
                isDir = attrs.type == SftpFileType.DIRECTORY ||
                    (link && runCatching { client().stat(child).type == SftpFileType.DIRECTORY }.getOrDefault(false)),
                isLink = link,
                size = attrs.size ?: -1,
                mtime = attrs.mtime ?: -1,
                permissions = permissionsOf(attrs),
            )
        }

    fun stat(path: String): RemoteStat? = withReconnect { readSftpStat(path, it::lstat, it::stat) }

    private fun <T> mutateAfter(precheck: (RustSftpClient) -> Unit, mutate: (RustSftpClient) -> T): T =
        runMutationWithPrecheck(::client, { closed }, { resetConnection() }, precheck, mutate)

    fun mkdir(path: String) {
        val parent = if (path.startsWith("/")) RemotePath.parent(path) else "."
        mutateAfter({ it.lstat(parent) }) { it.mkdir(path) }
    }

    /** Creates an empty 0-byte file exclusively (`WRITE | CREAT | EXCL`), failing if any entry/symlink exists. */
    fun createEmptyFile(dirPath: String, rawName: String): RemoteFileSnapshot {
        val cleaned = rawName.trim()
        require(isValidEntryName(rawName) && validUploadName(cleaned)) { "Invalid entry name" }
        val existsMsg = appContext.localized(R.string.files_create_exists)
        return mutateAfter({ it.lstat(dirPath) }) { performCreateEmptyFile(createFileOps(it), dirPath, cleaned, existsMsg) }
    }

    /** Renames an entry without `OVERWRITE` so an existing target fails instead of silently replacing it. */
    fun renameEntry(parentDir: String, currentName: String, newName: String): String {
        val (oldPath, newPath) = renamePaths(parentDir, currentName, newName)
        if (oldPath == newPath) return newPath
        return mutateAfter({ it.lstat(oldPath) }) { performRename(mutationOps(it), parentDir, currentName, newName) }
    }

    /** Deletes a file, symlink (never following symlinks), or directory tree post-order. */
    fun deleteEntry(path: String, isDir: Boolean, isLink: Boolean) {
        mutateAfter({ it.lstat(path) }) { performDelete(mutationOps(it), path, isDir, isLink) }
    }

    fun inspectSnapshot(path: String, cancelled: () -> Boolean = { false }): RemoteFileSnapshot = withReconnect(cancelled) { s ->
        readSnapshotFromClient(s, path)
    }

    /**
     * Inspects and loads a file for the built-in viewer under the soft/hard preview limits.
     * [confirmed] lets a file between the soft and hard limit load; [onProgress] receives
     * `(loadedBytes, totalBytes)` from the IO thread and must be cheap.
     */
    fun inspectAndRead(
        path: String,
        cacheDir: File,
        cancelled: () -> Boolean = { false },
        confirmed: Boolean = false,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): RemoteFileContent {
        checkPreviewActive(cancelled)
        val snapshot = inspectSnapshot(path, cancelled)
        val source = object : PreviewSource {
            override fun <T> withFile(block: (PreviewFile) -> T): T = withReconnect(cancelled) { s ->
                checkPreviewActive(cancelled)
                s.open(path, EnumSet.of(SftpOpenMode.READ)).use { file -> block(previewFile(file::read)) }
            }
        }
        return source.readPreview(snapshot, cacheDir, cancelled, confirmed, onProgress)
    }

    fun readTail(
        path: String,
        cancelled: () -> Boolean = { false },
    ): RemoteFileContent.TailText = withReconnect(cancelled) { s ->
        checkPreviewActive(cancelled)
        val snapshot = readSnapshotFromClient(s, path)
        if (snapshot.isDir) throw DirectoryPreviewException()
        s.open(path, EnumSet.of(SftpOpenMode.READ)).use { file ->
            readPreviewTail(snapshot, cancelled, previewFile(file::read))
        }
    }

    fun saveTextFile(
        snapshot: RemoteFileSnapshot,
        content: String,
        decodedMeta: DecodedText,
        forceOverwrite: Boolean,
    ): SaveOutcome {
        val bytes = TextCodec.encodeText(
            text = content,
            charset = decodedMeta.charset,
            hasBom = decodedMeta.hasBom,
            lineEnding = decodedMeta.lineEnding,
        )
        return mutateAfter({ readSftpStat(snapshot.path, it::lstat, it::stat) }) {
            saveRemoteFile(saveOps(it), snapshot, bytes, forceOverwrite)
        }
    }

    /** Downloads a remote file to a private local file (used for read-only external app viewing). */
    fun downloadToFile(
        remotePath: String,
        destFile: File,
        cancelled: () -> Boolean = { false },
    ) {
        destFile.parentFile?.mkdirs()
        try {
            FileOutputStream(destFile).use { out ->
                download(remotePath, out, offset = 0L, onProgress = {}, cancelled = cancelled)
            }
            if (cancelled()) {
                destFile.delete()
                throw IOException("Cancelled")
            }
        } catch (t: Throwable) {
            destFile.delete()
            throw t
        }
    }

    private fun readSnapshotFromClient(s: RustSftpClient, path: String): RemoteFileSnapshot {
        val linkAttrs = s.lstat(path)
        val isSymlink = linkAttrs.type == SftpFileType.SYMLINK
        val targetAttrs = if (isSymlink) s.stat(path) else linkAttrs
        return RemoteFileSnapshot(
            path = path,
            name = RemotePath.name(path),
            attributes = targetAttrs,
            size = targetAttrs.size ?: -1,
            mtime = targetAttrs.mtime ?: -1,
            isDir = targetAttrs.type == SftpFileType.DIRECTORY,
            isSymlink = isSymlink,
            permissionsMask = targetAttrs.permissionsMask,
            permissions = permissionsOf(targetAttrs, isLinkOverride = isSymlink),
        )
    }

    private fun createFileOps(s: RustSftpClient): SftpCreateFileOps = object : SftpCreateFileOps {
        override fun lstatExists(path: String): Boolean = lstatOrNull(s, path) != null

        override fun createExclusiveEmpty(path: String, modes: EnumSet<SftpOpenMode>) {
            s.open(path, modes).close()
        }

        override fun statSnapshot(path: String): RemoteFileSnapshot =
            readSnapshotFromClient(s, path)
    }

    private fun mutationOps(s: RustSftpClient): SftpMutationOps = object : SftpMutationOps {
        override fun renameNoOverwrite(oldPath: String, newPath: String) {
            s.rename(oldPath, newPath)
        }
        override fun rm(path: String) {
            s.rm(path)
        }
        override fun rmdir(path: String) {
            s.rmdir(path)
        }
        override fun listRaw(dir: String): List<RawDirEntry> =
            s.ls(dir).map { r -> RawDirEntry(r.name, r.attributes.type) }
    }

    private fun saveOps(s: RustSftpClient): SftpSaveOps = object : SftpSaveOps {
        override fun statExistence(path: String): RemoteStat? = readSftpStat(path, s::lstat, s::stat)

        override fun isSymlinkNow(path: String): Boolean =
            runCatching { s.lstat(path).type == SftpFileType.SYMLINK }.getOrDefault(false)

        override fun statSnapshot(path: String): RemoteFileSnapshot =
            readSnapshotFromClient(s, path)

        override fun writeExclusiveNew(path: String, bytes: ByteArray) {
            val remoteFile = try {
                s.open(path, EnumSet.of(SftpOpenMode.WRITE, SftpOpenMode.CREAT, SftpOpenMode.EXCL))
            } catch (e: Exception) {
                throw TempOpenFailedException(e)
            }
            remoteFile.use { writeContent(bytes, it::write) }
        }

        override fun chmod(path: String, permissionsMask: Int) {
            s.chmod(path, permissionsMask)
        }

        override fun renameOverwrite(tmpPath: String, targetPath: String) {
            s.rename(tmpPath, targetPath, overwrite = true)
        }

        override fun writeInPlaceTruncate(path: String, bytes: ByteArray) {
            s.open(path, EnumSet.of(SftpOpenMode.WRITE, SftpOpenMode.CREAT, SftpOpenMode.TRUNC)).use { file ->
                if (bytes.isEmpty()) {
                    // TRUNC is already set. Some servers also accept an explicit size update.
                    runCatching { file.setLength(0L) }
                } else {
                    writeContent(bytes, file::write)
                }
            }
        }

        override fun rm(path: String) {
            s.rm(path)
        }
    }

    /**
     * 下载 [remote] 到 [sink]，从 [offset] 字节处开始（续传）。
     * [onProgress] 收已完成总字节数（含 [offset]），[cancelled] 每块检查一次。
     */
    fun download(
        remote: String,
        sink: OutputStream,
        offset: Long,
        onProgress: (Long) -> Unit,
        cancelled: () -> Boolean,
    ): Long {
        return client().open(remote, EnumSet.of(SftpOpenMode.READ)).use { file ->
            downloadBlocks(sink, offset, onProgress, cancelled, file::read)
        }
    }

    /**
     * 上传 [source] 到 [remote]，从 [offset] 字节处续写。
     *
     * 续传只打开已存在文件，不截断、不重建；新上传默认排他创建，只有明确确认过覆盖才允许截断。
     */
    fun upload(
        source: InputStream,
        remote: String,
        offset: Long,
        onProgress: (Long) -> Unit,
        cancelled: () -> Boolean,
        allowOverwrite: Boolean = false,
    ): Long = uploadPlanned(source, remote, offset, onProgress, cancelled, allowOverwrite, null, UploadBatch())

    internal fun uploadPlanned(
        source: InputStream,
        remote: String,
        offset: Long,
        onProgress: (Long) -> Unit,
        cancelled: () -> Boolean,
        allowOverwrite: Boolean,
        rewindFrom: Long?,
        batch: UploadBatch,
        confirmedTail: ByteArray? = null,
    ): Long {
        if (cancelled()) return offset
        val modes = uploadOpenModes(offset, allowOverwrite)
        val s = client()
        if (rewindFrom != null) {
            if (offset <= 0L || confirmedTail == null || !batch.canRewind(offset, rewindFrom) ||
                lstatOrNull(s, remote)?.type != SftpFileType.REGULAR
            ) throw UploadTargetChanged()
            modes.add(SftpOpenMode.READ)
        }
        val opened = openUpload(modes, { lstatOrNull(s, remote) != null }) { s.open(remote, modes) }
        return opened.use { file ->
            if (rewindFrom != null) {
                val attrs = file.fetchAttributes()
                if (cancelled()) return offset
                batch.rewind(offset, rewindFrom, attrs) {
                    if (!file.rewindUpload(it, rewindFrom, checkNotNull(confirmedTail))) throw UploadTargetChanged()
                }
            }
            uploadBlocks(source, offset, onProgress, cancelled) { pos, bytes ->
                batch.write(pos, bytes, file::write)
            }
        }
    }

    /**
     * 终端附件目录：不存在时以 0700 创建；随后必须是真实目录（`lstat`，不跟随符号链接），且组和其他用户
     * 没有任何权限位。这一步只是预检：目录属主要等 [uploadNewPrivate] 建出第一个文件、拿到当前账户的 uid
     * 后才能核实。核对不过抛 [UnsafeAttachmentDirectory]，由调用方明确报错，不改投别的目录。
     */
    fun ensurePrivateDirectory(path: String) {
        val s = client()
        if (lstatOrNull(s, path) == null) {
            try {
                s.mkdir(path, PRIVATE_DIRECTORY_MODE)
            } catch (e: SftpStatusException) {
                // Another upload may have created it first; the checks below decide either way.
                if (lstatOrNull(s, path) == null) throw e
            }
        }
        val attrs = verifyAttachmentPath(path) { s.lstat(path) }
        if (!attrs.isPrivate(SftpFileType.DIRECTORY)) throw UnsafeAttachmentDirectory(path)
    }

    /**
     * 在 [directory] 下以 0600 排他创建 [path] 并写入 [open] 给出的内容。名字已被占用时返回 false，且不读来源、
     * 不写字节。
     *
     * 建出文件后先用它的属主（即本连接的账户）核对目录：仍是真实目录、属于同一账户、组和其他用户无权限。
     * 别人的目录在预检和创建之间可能被换掉，核对不过就抛 [UnsafeAttachmentDirectory]，且不按路径删除，
     * 因为那个路径已不可信。核对通过后目录只有本账户能改，取消（[cancelled] 为真时抛
     * [CancellationException]）或写入失败时才删除本次创建的这个文件再抛出。
     */
    fun uploadNewPrivate(
        directory: String,
        path: String,
        open: () -> InputStream,
        onProgress: (Long) -> Unit,
        cancelled: () -> Boolean,
    ): Boolean {
        val s = client()
        val modes = EnumSet.of(SftpOpenMode.WRITE, SftpOpenMode.CREAT, SftpOpenMode.EXCL)
        val remote = try {
            s.open(path, modes, PRIVATE_FILE_MODE)
        } catch (e: SftpStatusException) {
            // SFTP v3 servers report an existing name as a generic failure; look before deciding.
            if (verifyAttachmentPath(directory) { lstatOrNull(s, path) } != null) return false
            throw e
        }
        remote.writePrivateAttachment(
            directory,
            fileAttributes = remote::fetchAttributes,
            directoryAttributes = { s.lstat(directory) },
            remove = { s.rm(path) },
        ) {
            open().use { source ->
                val buf = ByteArray(BUFFER)
                var pos = 0L
                while (true) {
                    if (cancelled()) throw CancellationException("upload cancelled")
                    val n = source.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    if (cancelled()) throw CancellationException("upload cancelled")
                    remote.write(pos, if (n == buf.size) buf else buf.copyOf(n))
                    pos += n
                    onProgress(pos)
                }
            }
        }
        return true
    }

    /** Removes a file this batch created in its verified private directory; failures are left to the caller. */
    fun removeOwned(path: String) {
        client().rm(path)
    }

    private fun lstatOrNull(s: RustSftpClient, path: String): SftpAttributes? = sftpStatOrNull { s.lstat(path) }

    /** Metadata only: page retirement must not wait for its IO cleanup job. */
    internal fun cancelAuthentication() = authenticationOwner.cancel()

    /** Non-blocking abort from any thread, including while starting the subsystem. */
    fun abort() {
        closed = true
        cancelAuthentication()
        resetConnection(abort = true)
    }

    override fun close() {
        closed = true
        cancelAuthentication()
        resetConnection()
    }

    private fun permissionsOf(attrs: SftpAttributes, isLinkOverride: Boolean = false): String {
        val m = attrs.permissionsMask ?: return ""
        return buildString {
            append(
                when {
                    isLinkOverride || attrs.type == SftpFileType.SYMLINK -> 'l'
                    attrs.type == SftpFileType.DIRECTORY -> 'd'
                    else -> '-'
                }
            )
            val bits = "rwxrwxrwx"
            for (i in 0 until 9) {
                append(if (m and (1 shl (8 - i)) != 0) bits[i] else '-')
            }
        }
    }

    companion object {
        /** Small reads and attachment uploads keep a short cooperative cancellation interval. */
        const val BUFFER = 32 * 1024
        private const val PRIVATE_DIRECTORY_MODE = 0b111_000_000 // 0700
        private const val PRIVATE_FILE_MODE = 0b110_000_000 // 0600
    }
}

private fun previewFile(read: (Long, Int) -> ByteArray) = PreviewFile { offset, buffer, start, length ->
    val bytes = read(offset, length)
    if (bytes.size > length) throw IOException("Unexpected read length")
    bytes.copyInto(buffer, start)
    bytes.size
}

internal fun interface PreviewFile {
    fun read(offset: Long, buffer: ByteArray, start: Int, length: Int): Int
}

/** Each pass owns one handle. A reconnect restarts the entire pass. */
internal interface PreviewSource {
    fun <T> withFile(block: (PreviewFile) -> T): T
}

private fun checkPreviewActive(cancelled: () -> Boolean) {
    if (cancelled()) throw IOException("Cancelled")
}

internal fun PreviewSource.readPreview(
    snapshot: RemoteFileSnapshot,
    cacheDir: File,
    cancelled: () -> Boolean,
    confirmed: Boolean,
    onProgress: (Long, Long) -> Unit,
): RemoteFileContent {
    if (snapshot.isDir) throw DirectoryPreviewException()
    checkPreviewActive(cancelled)
    val plan = planPreview(snapshot.name, snapshot.size, confirmed, null)
    val text = when (plan.read) {
        PreviewRead.CONFIRM -> return RemoteFileContent.ConfirmLargePreview(snapshot, plan.format, plan.softBytes, isText = false)
        PreviewRead.OVERSIZED_MEDIA -> return RemoteFileContent.OversizedMedia(snapshot, plan.format, plan.hardBytes)
        PreviewRead.STREAM_MEDIA -> false
        PreviewRead.PROBE -> {
            withFile { file ->
                file.readProbedText(snapshot, plan.probeBytes, confirmed, cancelled, onProgress)
            }?.let { return it }
            true
        }
        else -> error("Unexpected initial preview plan")
    }

    checkPreviewActive(cancelled)
    val dir = File(cacheDir, if (plan.format == ViewerFormat.PDF) "pdf_viewer" else "viewer_cache").apply { mkdirs() }
    val ext = when (plan.format) {
        ViewerFormat.PDF -> "pdf"
        ViewerFormat.SVG -> "svg"
        ViewerFormat.BITMAP_IMAGE -> "img"
        else -> "txt"
    }
    val dest = File(dir, "${UUID.randomUUID()}.$ext")
    try {
        val written = withFile { file ->
            file.streamToFile(dest, plan.hardBytes, cancelled) { onProgress(it, snapshot.size) }
        }
        checkPreviewActive(cancelled)
        if (written == null) {
            dest.delete()
            return if (text) RemoteFileContent.OversizedText(snapshot, plan.hardBytes)
            else RemoteFileContent.OversizedMedia(snapshot, plan.format, plan.hardBytes)
        }
        val sized = snapshot.copy(size = written)
        return when (plan.format) {
            ViewerFormat.PDF -> RemoteFileContent.PdfDocument(sized, dest)
            ViewerFormat.SVG -> RemoteFileContent.SvgImage(sized, dest)
            ViewerFormat.BITMAP_IMAGE -> RemoteFileContent.BitmapImage(sized, dest)
            else -> {
                val charset = TextCodec.detectFileEncoding(dest, cancelled)
                checkPreviewActive(cancelled)
                val lineEnding = TextCodec.sampleLineEnding(dest, charset)
                checkPreviewActive(cancelled)
                RemoteFileContent.LargeText(sized, plan.format, dest, charset, lineEnding)
            }
        }
    } catch (t: Throwable) {
        dest.delete()
        throw t
    }
}

/** Null switches to a fresh, disk-backed pass, including when the file grew while reading. */
private fun PreviewFile.readProbedText(
    snapshot: RemoteFileSnapshot,
    probeBytes: Int,
    confirmed: Boolean,
    cancelled: () -> Boolean,
    onProgress: (Long, Long) -> Unit,
): RemoteFileContent? {
    val buffer = ByteArray(probeBytes)
    var count = 0
    while (count < buffer.size) {
        checkPreviewActive(cancelled)
        val n = read(count.toLong(), buffer, count, buffer.size - count)
        if (n <= 0) break
        count += n
    }
    checkPreviewActive(cancelled)
    val probe = if (count == buffer.size) buffer else buffer.copyOf(count)
    val plan = planPreview(snapshot.name, snapshot.size, confirmed, probe)
    when (plan.read) {
        PreviewRead.BINARY -> return RemoteFileContent.Binary(snapshot)
        PreviewRead.CONFIRM -> return RemoteFileContent.ConfirmLargePreview(snapshot, plan.format, plan.softBytes, isText = true)
        PreviewRead.OVERSIZED_TEXT -> return RemoteFileContent.OversizedText(snapshot, plan.hardBytes)
        PreviewRead.STREAM_TEXT -> return null
        PreviewRead.MEMORY_TEXT -> Unit
        else -> error("Unexpected text preview plan")
    }

    val out = ByteArrayOutputStream(snapshot.size.toInt().coerceIn(count, plan.editableTextBytes.toInt()))
    out.write(probe)
    val buf = ByteArray(SftpSession.BUFFER)
    var pos = count.toLong()
    onProgress(pos, snapshot.size)
    while (true) {
        checkPreviewActive(cancelled)
        val n = read(pos, buf, 0, buf.size)
        if (n <= 0) break
        pos += n
        if (pos > plan.editableTextBytes) return null
        out.write(buf, 0, n)
        onProgress(pos, snapshot.size)
    }
    checkPreviewActive(cancelled)
    return RemoteFileContent.Text(snapshot.copy(size = pos), plan.format, TextCodec.decodeText(out.toByteArray()))
}

/** Null means the file grew beyond the hard limit during streaming. */
private fun PreviewFile.streamToFile(
    dest: File,
    limit: Long,
    cancelled: () -> Boolean,
    onProgress: (Long) -> Unit,
): Long? = FileOutputStream(dest).use { out ->
    val buf = ByteArray(SftpSession.BUFFER)
    var pos = 0L
    onProgress(pos)
    while (true) {
        checkPreviewActive(cancelled)
        val n = read(pos, buf, 0, buf.size)
        if (n <= 0) break
        pos += n
        if (pos > limit) return null
        out.write(buf, 0, n)
        onProgress(pos)
    }
    out.flush()
    pos
}

internal fun readPreviewTail(
    snapshot: RemoteFileSnapshot,
    cancelled: () -> Boolean,
    file: PreviewFile,
): RemoteFileContent.TailText {
    val limit = planPreview(snapshot.name, snapshot.size, false, null).tailReadBytes
    val offset = (snapshot.size - limit).coerceAtLeast(0L)
    val out = ByteArrayOutputStream(snapshot.size.coerceIn(0, limit.toLong()).toInt())
    val buf = ByteArray(SftpSession.BUFFER)
    var remaining = limit
    while (remaining > 0) {
        checkPreviewActive(cancelled)
        val n = file.read(offset + out.size(), buf, 0, minOf(buf.size, remaining))
        if (n <= 0) break
        out.write(buf, 0, n)
        remaining -= n
    }
    checkPreviewActive(cancelled)
    return RemoteFileContent.TailText(snapshot, TextCodec.sliceTailText(out.toByteArray(), offset > 0), offset)
}
