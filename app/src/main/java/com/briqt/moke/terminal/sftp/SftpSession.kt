package com.briqt.moke.terminal.sftp

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.data.Route
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.localized
import com.briqt.moke.terminal.SshConnector
import com.briqt.moke.terminal.TailscaleSshAuth
import com.briqt.moke.terminal.TailscaleSshAuthException
import com.briqt.moke.terminal.TmuxOwnerProof
import com.briqt.moke.terminal.TmuxRemote
import com.briqt.moke.terminal.TmuxScripts
import com.briqt.moke.terminal.execTmuxChannel
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RenameFlags
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** An explicit approval failure needs a user retry, not a second hidden authentication. */
internal fun shouldRetrySftpBrowse(failure: Throwable): Boolean = failure !is TailscaleSshAuthException

/** True when an SFTP status error came from a live server response rather than a broken transport. */
internal fun isLiveServerSftpStatus(t: Throwable): Boolean =
    t is SFTPException &&
        t.statusCode != StatusCode.NO_CONNECTION &&
        !t.statusCode.name.startsWith("CONNEC")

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
 * 线程约定：所有方法都是**阻塞**的，调用方自己切到 IO 线程。sshj 的 SFTPClient 不保证并发安全，
 * 因此一个 [SftpSession] 同一时刻只应有一个使用者（浏览一个、每条传输各自一个）。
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

    @Volatile private var conn: SshConnector.Connected? = null
    @Volatile private var sftp: SFTPClient? = null
    @Volatile private var closed = false

    /** 首次使用时才建连（打开文件页即连，失败有明确报错）。 */
    private fun client(): SFTPClient {
        check(!closed) { "session closed" }
        sftp?.let { return it }
        val connector = SshConnector(appContext) { notice = it }
        // heartbeat=true 由 SshConnector 统一为目标与跳板开启心跳，防止停留浏览时连接被静默掐断。
        val c = connector.connect(binding, heartbeat = true, authOwner = authenticationOwner)
        if (closed) {
            c.close()
            throw java.io.IOException("session closed")
        }
        conn = c
        if (closed) {
            conn = null
            c.close()
            throw java.io.IOException("session closed")
        }
        return c.client.newSFTPClient().also { created ->
            sftp = created
            if (closed) {
                sftp = null
                runCatching { created.close() }
                runCatching { c.close() }
                throw java.io.IOException("session closed")
            }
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
        val ssh = conn?.client ?: return null
        val output = runCatching { execTmuxChannel(ssh, TmuxRemote.shellCwd(scripts, nonce)) }.getOrNull() ?: return null
        return TmuxRemote.parseShellCwd(output, nonce, expectedOwner)
    }

    /**
     * 浏览类操作的执行包装：连接已死时**重连一次再试**。
     *
     * 文件页会长时间停在那里（用户去看别的、传输在跑），连接被掐断是常态而不是异常；
     * 让用户对着"Software caused connection abort"点刷新是把实现细节甩给用户。
     * 只重试一次、且只对浏览类操作——传输有自己的断点与重试语义，不能在这里偷偷重来。
     */
    private fun <T> withReconnect(block: (SFTPClient) -> T): T = try {
        block(client())
    } catch (t: Throwable) {
        if (closed || !shouldRetrySftpBrowse(t) || isLiveServerSftpStatus(t)) throw t
        resetConnection()
        block(client())
    }

    private fun resetConnection() {
        runCatching { sftp?.close() }
        runCatching { conn?.close() }
        sftp = null
        conn = null
    }

    /** 远端家目录的绝对路径（`.` 的规范化结果）。 */
    fun homePath(): String = withReconnect { it.canonicalize(".") }

    /** 把可能含 `~`、`..`、相对段的路径变成绝对路径。 */
    fun canonicalize(path: String): String = withReconnect { it.canonicalize(path) }

    fun list(path: String): List<RemoteEntry> = withReconnect { it.ls(path) }
        .filter { r -> isSafeWireEntryName(r.name) }
        .map { r ->
        val a = r.attributes
        val type = a.mode.type
        RemoteEntry(
            name = r.name,
            path = RemotePath.join(path, r.name),
            // 符号链接指向目录时也应能点进去；ls 不跟随链接，故这里对链接单独 stat 一次。
            isDir = type == FileMode.Type.DIRECTORY ||
                (type == FileMode.Type.SYMLINK && runCatching { statType(r.path) }.getOrNull() == true),
            isLink = type == FileMode.Type.SYMLINK,
            size = a.size,
            mtime = a.mtime,
            permissions = permissionsOf(a.mode),
        )
    }

    private fun statType(path: String): Boolean =
        client().stat(path).mode.type == FileMode.Type.DIRECTORY

    fun stat(path: String): RemoteStat? = readSftpStat(path) { target ->
        withReconnect { it.statExistence(target) }
    }

    private fun <T> mutateAfter(precheck: (SFTPClient) -> Unit, mutate: (SFTPClient) -> T): T =
        runMutationWithPrecheck(::client, { closed }, ::resetConnection, precheck, mutate)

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

    fun inspectSnapshot(path: String): RemoteFileSnapshot = withReconnect { s ->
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
        val snapshot = inspectSnapshot(path)
        if (snapshot.isDir) throw IOException("Target is a directory")
        val format = classifyViewerFormat(snapshot.name)
        val limits = previewLimitsFor(format)
        val total = snapshot.size
        if (!format.isTextual) {
            when (previewGate(format, snapshot.size, confirmed)) {
                PreviewGate.TOO_LARGE -> return RemoteFileContent.OversizedMedia(snapshot, format, limits.hardBytes)
                PreviewGate.CONFIRM -> return RemoteFileContent.ConfirmLargePreview(snapshot, format, limits.softBytes)
                PreviewGate.DIRECT -> Unit
            }
            val sub = if (format == ViewerFormat.PDF) "pdf_viewer" else "viewer_cache"
            val dir = File(cacheDir, sub).apply { mkdirs() }
            val ext = when (format) {
                ViewerFormat.PDF -> "pdf"
                ViewerFormat.SVG -> "svg"
                else -> "img"
            }
            val dest = File(dir, "${UUID.randomUUID()}.$ext")
            val written = streamToFile(path, dest, limits.hardBytes, cancelled) { onProgress(it, total) }
                ?: return RemoteFileContent.OversizedMedia(snapshot, format, limits.hardBytes)
            val sized = snapshot.copy(size = written)
            return when (format) {
                ViewerFormat.PDF -> RemoteFileContent.PdfDocument(sized, dest)
                ViewerFormat.SVG -> RemoteFileContent.SvgImage(sized, dest)
                else -> RemoteFileContent.BitmapImage(sized, dest)
            }
        }

        // Textual formats: probe for binary content first, then gate, then load in memory or on disk.
        val inMemory: RemoteFileContent? = withReconnect { s ->
            s.open(path, EnumSet.of(OpenMode.READ)).use { remoteFile ->
                val probeBuf = ByteArray(RemoteFileLimits.PROBE_BYTES)
                var probeRead = 0
                while (probeRead < probeBuf.size) {
                    if (cancelled()) throw IOException("Cancelled")
                    val n = remoteFile.read(probeRead.toLong(), probeBuf, probeRead, probeBuf.size - probeRead)
                    if (n <= 0) break
                    probeRead += n
                }
                val probe = if (probeRead == probeBuf.size) probeBuf else probeBuf.copyOf(probeRead)
                if (TextCodec.isBinaryProbe(probe)) {
                    return@withReconnect RemoteFileContent.Binary(snapshot)
                }
                when (previewGate(format, snapshot.size, confirmed)) {
                    PreviewGate.TOO_LARGE -> return@withReconnect RemoteFileContent.OversizedText(snapshot, limits.hardBytes)
                    PreviewGate.CONFIRM -> return@withReconnect RemoteFileContent.ConfirmLargePreview(snapshot, format, limits.softBytes)
                    PreviewGate.DIRECT -> Unit
                }
                if (snapshot.size > RemoteFileLimits.EDITABLE_TEXT_BYTES) return@withReconnect null
                val cap = RemoteFileLimits.EDITABLE_TEXT_BYTES.toInt()
                val out = ByteArrayOutputStream(snapshot.size.toInt().coerceIn(probe.size, cap))
                out.write(probe)
                val buf = ByteArray(BUFFER)
                var pos = probe.size.toLong()
                onProgress(pos, total)
                while (true) {
                    if (cancelled()) throw IOException("Cancelled")
                    val n = remoteFile.read(pos, buf, 0, buf.size)
                    if (n <= 0) break
                    pos += n
                    // Grew past the editable size while reading: switch to the disk-backed read-only path.
                    if (pos > RemoteFileLimits.EDITABLE_TEXT_BYTES) return@withReconnect null
                    out.write(buf, 0, n)
                    onProgress(pos, total)
                }
                val fullBytes = out.toByteArray()
                val decoded = TextCodec.decodeText(fullBytes)
                RemoteFileContent.Text(snapshot.copy(size = fullBytes.size.toLong()), format, decoded)
            }
        }
        if (inMemory != null) return inMemory

        val dir = File(cacheDir, "viewer_cache").apply { mkdirs() }
        val dest = File(dir, "${UUID.randomUUID()}.txt")
        val written = streamToFile(path, dest, limits.hardBytes, cancelled) { onProgress(it, total) }
            ?: return RemoteFileContent.OversizedText(snapshot, limits.hardBytes)
        return try {
            if (cancelled()) throw IOException("Cancelled")
            val charset = TextCodec.detectFileEncoding(dest, cancelled)
            if (cancelled()) throw IOException("Cancelled")
            val lineEnding = TextCodec.sampleLineEnding(dest, charset)
            RemoteFileContent.LargeText(snapshot.copy(size = written), format, dest, charset, lineEnding)
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
    }

    fun readTail(
        path: String,
        cancelled: () -> Boolean = { false },
    ): RemoteFileContent.TailText = withReconnect { s ->
        val snapshot = readSnapshotFromClient(s, path)
        if (snapshot.isDir) throw IOException("Target is a directory")
        val offset = (snapshot.size - RemoteFileLimits.TAIL_READ_BYTES).coerceAtLeast(0L)
        val out = ByteArrayOutputStream(RemoteFileLimits.TAIL_READ_BYTES.coerceAtMost(snapshot.size.toInt().coerceAtLeast(0)))
        s.open(path, EnumSet.of(OpenMode.READ)).use { remoteFile ->
            val buf = ByteArray(BUFFER)
            var pos = offset
            var remaining = RemoteFileLimits.TAIL_READ_BYTES
            while (remaining > 0) {
                if (cancelled()) throw IOException("Cancelled")
                val toRead = minOf(buf.size, remaining)
                val n = remoteFile.read(pos, buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                pos += n
                remaining -= n
            }
        }
        val raw = out.toByteArray()
        val text = TextCodec.sliceTailText(raw, startedAfterZeroOffset = offset > 0L)
        RemoteFileContent.TailText(snapshot, text, offset)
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
        return mutateAfter({ it.statExistence(snapshot.path) }) {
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

    /** Returns bytes written, or null if the remote file exceeded [maxBytes] during streaming. */
    private fun streamToFile(
        remotePath: String,
        destFile: File,
        maxBytes: Long,
        cancelled: () -> Boolean,
        onProgress: (Long) -> Unit = {},
    ): Long? {
        try {
            return withReconnect { s ->
                s.open(remotePath, EnumSet.of(OpenMode.READ)).use { remoteFile ->
                    FileOutputStream(destFile).use { out ->
                        val buf = ByteArray(BUFFER)
                        var pos = 0L
                        onProgress(0L)
                        while (true) {
                            if (cancelled()) throw IOException("Cancelled")
                            val n = remoteFile.read(pos, buf, 0, buf.size)
                            if (n <= 0) break
                            pos += n
                            if (pos > maxBytes) return@withReconnect null
                            out.write(buf, 0, n)
                            onProgress(pos)
                        }
                        out.flush()
                        pos
                    }
                }
            }.also { result ->
                if (result == null) destFile.delete()
            }
        } catch (t: Throwable) {
            destFile.delete()
            throw t
        }
    }

    private fun readSnapshotFromClient(s: SFTPClient, path: String): RemoteFileSnapshot {
        val linkAttrs = s.lstat(path)
        val isSymlink = linkAttrs.mode.type == FileMode.Type.SYMLINK
        val targetAttrs = if (isSymlink) s.stat(path) else linkAttrs
        return RemoteFileSnapshot(
            path = path,
            name = RemotePath.name(path),
            size = targetAttrs.size,
            mtime = targetAttrs.mtime,
            isDir = targetAttrs.mode.type == FileMode.Type.DIRECTORY,
            isSymlink = isSymlink,
            permissionsMask = targetAttrs.mode.permissionsMask,
            permissions = permissionsOf(targetAttrs.mode, isLinkOverride = isSymlink),
        )
    }

    private fun createFileOps(s: SFTPClient): SftpCreateFileOps = object : SftpCreateFileOps {
        override fun lstatExists(path: String): Boolean = try {
            s.lstat(path)
            true
        } catch (e: SFTPException) {
            if (e.statusCode == StatusCode.NO_SUCH_FILE) false else throw e
        }

        override fun createExclusiveEmpty(path: String, modes: EnumSet<OpenMode>) {
            s.open(path, modes).close()
        }

        override fun statSnapshot(path: String): RemoteFileSnapshot =
            readSnapshotFromClient(s, path)
    }

    private fun mutationOps(s: SFTPClient): SftpMutationOps = object : SftpMutationOps {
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
            s.ls(dir).map { r -> RawDirEntry(r.name, r.attributes.mode.type) }
    }

    private fun saveOps(s: SFTPClient): SftpSaveOps = object : SftpSaveOps {
        override fun statExistence(path: String): RemoteStat? =
            readSftpStat(path) { target -> s.statExistence(target) }

        override fun isSymlinkNow(path: String): Boolean =
            runCatching { s.lstat(path).mode.type == FileMode.Type.SYMLINK }.getOrDefault(false)

        override fun statSnapshot(path: String): RemoteFileSnapshot =
            readSnapshotFromClient(s, path)

        override fun writeExclusiveNew(path: String, bytes: ByteArray) {
            val remoteFile = try {
                s.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL))
            } catch (e: Exception) {
                throw TempOpenFailedException(e)
            }
            remoteFile.use { rf ->
                var pos = 0
                while (pos < bytes.size) {
                    val len = minOf(BUFFER, bytes.size - pos)
                    rf.write(pos.toLong(), bytes, pos, len)
                    pos += len
                }
            }
        }

        override fun chmod(path: String, permissionsMask: Int) {
            s.chmod(path, permissionsMask)
        }

        override fun renameOverwrite(tmpPath: String, targetPath: String) {
            s.rename(tmpPath, targetPath, EnumSet.of(RenameFlags.OVERWRITE))
        }

        override fun writeInPlaceTruncate(path: String, bytes: ByteArray) {
            writeAll(s, path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC), bytes)
        }

        override fun rm(path: String) {
            s.rm(path)
        }
    }

    private fun writeAll(s: SFTPClient, path: String, modes: EnumSet<OpenMode>, bytes: ByteArray) {
        s.open(path, modes).use { remoteFile ->
            if (bytes.isEmpty()) {
                if (OpenMode.TRUNC in modes) {
                    runCatching { remoteFile.setLength(0L) }
                }
                return
            }
            var pos = 0
            while (pos < bytes.size) {
                val len = minOf(BUFFER, bytes.size - pos)
                remoteFile.write(pos.toLong(), bytes, pos, len)
                pos += len
            }
        }
    }

    /**
     * 下载 [remote] 到 [sink]，从 [offset] 字节处开始（续传）。
     *
     * [onProgress] 收"已完成总字节数"（含 [offset]），[cancelled] 每块检查一次——sshj 没有软取消，
     * 靠调用方关流/断连来打断，这里给一个协作式出口以便正常收尾。
     */
    fun download(
        remote: String,
        sink: OutputStream,
        offset: Long,
        onProgress: (Long) -> Unit,
        cancelled: () -> Boolean,
    ): Long {
        client().open(remote, EnumSet.of(OpenMode.READ)).use { file ->
            val buf = ByteArray(BUFFER)
            var pos = offset
            while (true) {
                if (cancelled()) return pos
                val n = file.read(pos, buf, 0, buf.size)
                if (n <= 0) break
                sink.write(buf, 0, n)
                pos += n
                onProgress(pos)
            }
            sink.flush()
            return pos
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
    ): Long {
        if (cancelled()) return offset
        val modes = uploadOpenModes(offset, allowOverwrite)
        client().open(remote, modes).use { file ->
            val buf = ByteArray(BUFFER)
            var pos = offset
            while (true) {
                if (cancelled()) return pos
                val n = source.read(buf)
                if (n <= 0) break
                file.write(pos, buf, 0, n)
                pos += n
                onProgress(pos)
            }
            return pos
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
                s.sftpEngine.makeDir(path, FileAttributes.Builder().withPermissions(PRIVATE_DIRECTORY_MODE).build())
            } catch (e: SFTPException) {
                // Another upload may have created it first; the checks below decide either way.
                if (lstatOrNull(s, path) == null) throw e
            }
        }
        if (!isPrivateDirectory(s.lstat(path), uid = null)) throw UnsafeAttachmentDirectory(path)
    }

    private fun isPrivateDirectory(attrs: FileAttributes, uid: Int?): Boolean =
        attrs.mode.type == FileMode.Type.DIRECTORY && attrs.mode.permissionsMask and OTHERS_MASK == 0 &&
            (uid == null || attrs.uid == uid)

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
        val modes = EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
        val remote = try {
            s.open(path, modes, FileAttributes.Builder().withPermissions(PRIVATE_FILE_MODE).build())
        } catch (e: SFTPException) {
            // SFTP v3 servers report an existing name as a generic failure; look before deciding.
            if (lstatOrNull(s, path) != null) return false
            throw e
        }
        val owner = try {
            remote.fetchAttributes().uid
        } catch (e: Exception) {
            runCatching { remote.close() }
            throw e
        }
        if (!isPrivateDirectory(s.lstat(directory), owner)) {
            runCatching { remote.close() }
            throw UnsafeAttachmentDirectory(directory)
        }
        var complete = false
        try {
            remote.use { file ->
                open().use { source ->
                    val buf = ByteArray(BUFFER)
                    var pos = 0L
                    while (true) {
                        if (cancelled()) throw CancellationException("upload cancelled")
                        val n = source.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        file.write(pos, buf, 0, n)
                        pos += n
                        onProgress(pos)
                    }
                }
            }
            complete = true
            return true
        } finally {
            if (!complete) runCatching { s.rm(path) }
        }
    }

    /** Removes a file this batch created in its verified private directory; failures are left to the caller. */
    fun removeOwned(path: String) {
        client().rm(path)
    }

    private fun lstatOrNull(s: SFTPClient, path: String): FileAttributes? = try {
        s.lstat(path)
    } catch (e: SFTPException) {
        if (e.statusCode == StatusCode.NO_SUCH_FILE) null else throw e
    }

    /** Metadata only: page retirement must not wait for its IO cleanup job. */
    internal fun cancelAuthentication() = authenticationOwner.cancel()

    /** Non-blocking abort safe to invoke from any thread: cancels pending auth and aborts sockets off-thread. */
    fun abort() {
        closed = true
        cancelAuthentication()
        val activeSftp = sftp
        val activeConn = conn
        if (activeSftp != null || activeConn != null) {
            Thread({
                activeConn?.abortSockets()
                runCatching { activeSftp?.close() }
                runCatching { activeConn?.close() }
            }, "moke-sftp-abort").start()
        }
    }

    override fun close() {
        closed = true
        cancelAuthentication()
        runCatching { sftp?.close() }
        runCatching { conn?.close() }
        sftp = null
        conn = null
    }

    private fun permissionsOf(mode: FileMode, isLinkOverride: Boolean = false): String = runCatching {
        val m = mode.permissionsMask
        buildString {
            append(
                when {
                    isLinkOverride || mode.type == FileMode.Type.SYMLINK -> 'l'
                    mode.type == FileMode.Type.DIRECTORY -> 'd'
                    else -> '-'
                }
            )
            val bits = "rwxrwxrwx"
            for (i in 0 until 9) {
                append(if (m and (1 shl (8 - i)) != 0) bits[i] else '-')
            }
        }
    }.getOrDefault("")

    companion object {
        /** 32KB：SFTP 单包上限通常 32KB 附近，再大不会更快，但内存占用要控住（v0.1.16 OOM 的教训）。 */
        const val BUFFER = 32 * 1024
        private const val PRIVATE_DIRECTORY_MODE = 0b111_000_000 // 0700
        private const val PRIVATE_FILE_MODE = 0b110_000_000 // 0600
        private const val OTHERS_MASK = 0b000_111_111 // group and others
    }
}
