package com.briqt.moke.update

import android.content.Context
import android.content.Intent
import com.briqt.moke.R
import com.briqt.moke.net.outOfSpace
import com.briqt.moke.net.requestFailure
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/** The release an update is taken from. */
data class UpdateRelease(val tag: String, val pageUrl: String) {
    val version: String get() = tag.removePrefix("v").removePrefix("V")
}

/**
 * Downloads the package of one release, checks it and hands it to the system installer.
 *
 * The UI observes [state] and [panel]. A confirmation the system asks for is kept in [State.Installing]
 * so that only a foreground activity starts it, and only while the panel is open. Nothing that is downloaded
 * outlasts the process.
 */
internal class UpdateInstaller(
    private val app: Context,
    private val scope: CoroutineScope,
    /** Whether replacing this app now would cut a session or a transfer. */
    private val interrupts: () -> Boolean,
    private val downloadUrl: (UpdateRelease) -> String = { releasePackageUrl(it.tag) },
    private val readApk: (File) -> ApkIdentity? = { readApkIdentity(app.packageManager, it) },
    private val readOwnSigners: () -> List<String> = { readOwnSignerDigests(app.packageManager, app.packageName) },
    /** Whether [TERMINAL_PACKAGE] is installed beside this app, signed as this app is. */
    private val otherInstalled: () -> Boolean = { isOtherInstalled(app.packageManager, app.packageName) },
    private val canInstallPackages: () -> Boolean = { runCatching { app.packageManager.canRequestPackageInstalls() }.getOrDefault(false) },
    private val sessionInstaller: ApkSessionInstaller = PlatformApkSessionInstaller(app),
    private val writeChunk: (RandomAccessFile, ByteArray, Int) -> Unit = { raf, buf, len -> raf.write(buf, 0, len) },
    /** The only package that may be installed, when it is neither of the two an update can be. */
    private val target: String? = null,
    /** Where this one keeps its files; another one beside it has its own. */
    private val place: () -> File = { File(app.noBackupFilesDir, "update") },
    private val marker: () -> File = { File(app.noBackupFilesDir, "update-resume.json") },
) {
    enum class Failure { NETWORK, TIMEOUT, CERTIFICATE, HTTP, MISSING, VERIFY, NO_SPACE, OTHER }

    sealed interface State {
        data object Idle : State
        data object NeedsPermission : State
        data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : State
        data object Verifying : State
        /** Checked and on disk, waiting to be told to install. */
        data class Ready(val replacesThisApp: Boolean) : State
        data class Installing(val confirmIntent: Intent? = null) : State
        /** The other package was installed; this one goes on running. */
        data object Installed : State
        data class Failed(val reason: Failure, val code: Int = 0, val installing: Boolean = false) : State
    }

    /** Built for the first download: most launches never make one. */
    private val client by lazy(::defaultClient)
    private val dir by lazy(place)
    private val partial by lazy { File(dir, "update.apk.part") }
    private val verified by lazy { File(dir, "update.apk") }
    /** Outlasts the process: Android 11 ends it when the permission to install is granted. */
    private val resumeMarker by lazy(marker)

    /** What the files hold, kept in memory only: a download is continued within one run of the app. */
    private data class Kept(val tag: String, val validator: String?, val total: Long)
    @Volatile private var kept: Kept? = null
    private var openedSettings = false

    private val lock = Any()
    private var generation = 0L
    /** The download or installation under way. */
    private var active: Job? = null
    /** The last piece of work on the files; the next one starts when it has ended. */
    private var tail: Job? = null
    @Volatile private var call: Call? = null
    private var sessionId: Int? = null
    private var replacingThisApp = false

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** The release [state] is about. */
    @Volatile var release: UpdateRelease? = null
        private set

    private val _panel = MutableStateFlow<UpdateRelease?>(null)
    /** The release whose panel is open. */
    val panel: StateFlow<UpdateRelease?> = _panel.asStateFlow()

    fun openPanel(of: UpdateRelease) {
        synchronized(lock) {
            // However it got there, the new app is not downloaded over.
            val installed = otherInstalled()
            if (installed || release?.tag != of.tag) discard()
            release = of
            if (installed) {
                _state.value = State.Installed
            } else if (_state.value == State.Installed) {
                _state.value = State.Idle
            }
            _panel.value = of
        }
    }

    /** Closes the panel. A download goes on. */
    fun closePanel() {
        synchronized(lock) {
            _panel.value = null
            if (_state.value == State.NeedsPermission) {
                openedSettings = false
                queue { resumeMarker.delete() }
                _state.value = State.Idle
            }
        }
    }

    /** Downloads, or continues downloading, the package of [of] and installs it. */
    fun start(of: UpdateRelease) {
        synchronized(lock) {
            val current = _state.value
            val busy = current is State.Downloading || current == State.Verifying || current is State.Installing
            if (busy && release?.tag == of.tag) return
            release = of
            if (!canInstallPackages()) {
                stop()
                _state.value = State.NeedsPermission
            } else {
                begin(of, confirmed = false)
            }
        }
    }

    /** Installs what [State.Ready] holds, whatever is in use. */
    fun install() {
        synchronized(lock) {
            val of = release ?: return
            if (_state.value is State.Ready) begin(of, confirmed = true)
        }
    }

    /** Gives up and deletes what was downloaded. */
    fun cancel() {
        synchronized(lock) { discard() }
    }

    /** The system's question was not answered or did not come up: the checked package waits for another try. */
    fun declined() {
        synchronized(lock) {
            if (_state.value !is State.Installing) return
            stop()
            _state.value = State.Ready(replacingThisApp)
        }
    }

    /** The release that is on offer is now [tag]; what was being fetched for another one is dropped. */
    fun offered(tag: String) {
        synchronized(lock) { if (release != null && release?.tag != tag) discard() }
    }

    suspend fun markOpeningPermissionSettings() {
        val written = synchronized(lock) {
            val of = release
            if (of == null || _state.value != State.NeedsPermission) return
            openedSettings = true
            queue { runCatching { resumeMarker.writeText(JSONObject().put("tag", of.tag).put("page", of.pageUrl).toString()) } }
        }
        written.join()
    }

    /** Called when the app comes to the front: goes on once the permission has been given in system settings. */
    fun onForeground() {
        synchronized(lock) {
            val of = release
            if (openedSettings && _state.value == State.NeedsPermission && of != null && canInstallPackages()) {
                openedSettings = false
                queue { resumeMarker.delete() }
                begin(of, confirmed = false)
            }
            _panel.value?.let(::openPanel)
        }
    }

    /**
     * Called once in every run, before anything else: removes what an earlier run left, and takes up the
     * download it was asking the permission for.
     */
    fun startUp() {
        synchronized(lock) {
            queue {
                runCatching { sessionInstaller.abandonLeftovers() }
                val marked = readMarker()
                resumeMarker.delete()
                clearDownloads()
                if (marked != null && canInstallPackages()) {
                    synchronized(lock) {
                        // Whatever the user has opened in the meantime goes first.
                        if (release == null && _state.value == State.Idle) {
                            openPanel(marked)
                            if (_state.value == State.Idle) start(marked)
                        }
                    }
                }
            }
        }
    }

    /** Clears [intent] once the foreground activity has started the system's confirmation. */
    fun consumeConfirmIntent(intent: Intent) {
        synchronized(lock) {
            val current = _state.value
            if (current is State.Installing && current.confirmIntent === intent) _state.value = State.Installing()
        }
    }

    private fun stop() {
        generation++
        active?.cancel()
        active = null
        call?.cancel()
        sessionId?.let(sessionInstaller::abandon)
        sessionId = null
    }

    private fun discard() {
        stop()
        _state.value = State.Idle
        queue { clearDownloads() }
    }

    // ATOMIC: a piece cancelled before it started still waits for the one before it, so the order holds.
    @OptIn(DelicateCoroutinesApi::class)
    private fun queue(work: suspend () -> Unit): Job {
        val before = tail
        return scope.launch(Dispatchers.IO, CoroutineStart.ATOMIC) {
            withContext(NonCancellable) { before?.join() }
            work()
        }.also { tail = it }
    }

    private fun begin(of: UpdateRelease, confirmed: Boolean) {
        stop()
        val gen = generation
        _state.value = if (confirmed) State.Verifying else State.Downloading(0L, -1L)
        active = queue { run(gen, of, confirmed) }
    }

    private suspend fun run(gen: Long, of: UpdateRelease, confirmed: Boolean) {
        try {
            coroutineContext.ensureActive()
            if (kept?.tag != of.tag) clearDownloads()
            // What was kept from an earlier try is checked again; a fresh download once.
            val apk = if (verified.isFile) check(verified, of) else {
                download(gen, of)
                coroutineContext.ensureActive()
                updateIfCurrent(gen, State.Verifying)
                check(partial, of)?.also { Files.move(partial.toPath(), verified.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            }
            proceed(gen, apk ?: throw UpdateFailure(Failure.VERIFY), confirmed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            coroutineContext.ensureActive()
            val failed = if (t is UpdateFailure) State.Failed(t.reason, t.code, t.reason == Failure.VERIFY)
            else State.Failed(classify(t))
            // Only a transfer that broke off is worth continuing.
            if (failed.reason !in RESUMABLE) clearDownloads()
            updateIfCurrent(gen, failed)
        }
    }

    /** The identity of [file] if it may be installed as [of]. */
    private fun check(file: File, of: UpdateRelease): ApkIdentity? = readApk(file)?.takeIf {
        isInstallableUpdate(it, app.packageName, of.version, readOwnSigners(), target)
    }

    private suspend fun download(gen: Long, of: UpdateRelease) {
        val url = downloadUrl(of)
        dir.mkdirs()
        var restarted = false
        while (true) {
            coroutineContext.ensureActive()
            val saved = kept?.takeIf { it.validator != null && partial.length() > 0L }
            val offset = if (saved != null) partial.length() else 0L
            updateIfCurrent(gen, State.Downloading(offset, saved?.total ?: -1L))

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "moke-terminal")
                .header("Accept-Encoding", "identity")
            if (saved != null) {
                request.header("Range", "bytes=$offset-")
                request.header("If-Range", checkNotNull(saved.validator))
            }
            val attempt = client.newCall(request.build())
            call = attempt
            // A cancel between the check above and here found no call to end.
            coroutineContext.ensureActive()
            val complete = try {
                attempt.execute().use { receive(gen, it, of, offset, saved) }
            } finally {
                call = null
            }
            if (complete) return
            clearDownloads()
            dir.mkdirs()
            if (restarted) throw UpdateFailure(Failure.HTTP)
            restarted = true
        }
    }

    /** Writes what [response] carries. False when the kept part does not fit it and the download starts over. */
    private suspend fun receive(gen: Long, response: Response, of: UpdateRelease, offset: Long, saved: Kept?): Boolean {
        val code = response.code
        if (code == 416 && offset > 0L) return false
        if (code == 404) throw UpdateFailure(Failure.MISSING)
        if (code != 200 && code != 206) throw UpdateFailure(Failure.HTTP, code)

        val validator = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
            ?: response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
        val from: Long
        val total: Long
        if (code == 206) {
            if (saved == null || response.header("Content-Range")?.startsWith("bytes $offset-") != true) return false
            if (validator != null && validator != saved.validator) return false
            from = offset
            total = saved.total
        } else {
            // The server does not support ranges, or the file changed: write from the start.
            from = 0L
            total = response.body.contentLength().let { if (it > 0L) it else -1L }
            partial.delete()
        }
        kept = Kept(of.tag, validator ?: saved?.validator.takeIf { from > 0L }, total)

        val input = response.body.byteStream()
        var downloaded = from
        updateIfCurrent(gen, State.Downloading(downloaded, total))
        try {
            RandomAccessFile(partial, "rw").use { raf ->
                raf.seek(from)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val read = try {
                        input.read(buffer)
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        throw UpdateFailure(classify(e))
                    }
                    if (read < 0) break
                    writeChunk(raf, buffer, read)
                    downloaded += read
                    if ((total > 0L && downloaded > total) || downloaded > MAX_APK_BYTES) throw UpdateFailure(Failure.VERIFY)
                    updateIfCurrent(gen, State.Downloading(downloaded, total))
                }
                raf.fd.sync()
            }
        } catch (e: IOException) {
            throw UpdateFailure(if (e.outOfSpace()) Failure.NO_SPACE else Failure.OTHER)
        }
        if (total > 0L && downloaded < total) throw UpdateFailure(Failure.NETWORK)
        return true
    }

    private fun proceed(gen: Long, apk: ApkIdentity, confirmed: Boolean) {
        val replacesThisApp = apk.packageName == app.packageName
        synchronized(lock) {
            if (gen != generation) return
            if (!canInstallPackages()) {
                _state.value = State.NeedsPermission
                return
            }
            // The system's question never comes up with the panel closed, nor over work that was not mentioned.
            if (_panel.value == null || (!confirmed && replacesThisApp && interrupts())) {
                _state.value = State.Ready(replacesThisApp)
                return
            }
            replacingThisApp = replacesThisApp
        }
        val committed = try {
            sessionInstaller.commit(verified, apk.packageName) { id, event -> onInstallEvent(gen, id, event) }
        } catch (t: Throwable) {
            clearDownloads()
            val reason = if (t.outOfSpace()) Failure.NO_SPACE else Failure.OTHER
            updateIfCurrent(gen, State.Failed(reason, installing = true))
            return
        }
        synchronized(lock) {
            if (gen != generation) {
                sessionInstaller.abandon(committed)
            } else if (_state.value == State.Verifying || _state.value is State.Installing) {
                sessionId = committed
                if (_panel.value == null) {
                    stop()
                    _state.value = State.Ready(replacingThisApp)
                } else if (_state.value == State.Verifying) {
                    _state.value = State.Installing()
                }
            }
        }
    }

    private fun onInstallEvent(gen: Long, id: Int, event: InstallEvent) {
        synchronized(lock) {
            if (gen != generation) return
            if (sessionId.let { it != null && it != id }) return
            if (event !is InstallEvent.PendingUserAction) sessionId = null
            when (event) {
                is InstallEvent.PendingUserAction -> if (_panel.value != null) {
                    _state.value = State.Installing(event.intent)
                } else {
                    sessionId = id
                    stop()
                    _state.value = State.Ready(replacingThisApp)
                }
                InstallEvent.Success -> {
                    _state.value = State.Installed
                    queue { clearDownloads() }
                }
                // Declined at the system's question: the checked package stays for another try.
                InstallEvent.Aborted -> _state.value = State.Ready(replacingThisApp)
                is InstallEvent.Failed -> {
                    _state.value = State.Failed(event.reason, installing = true)
                    queue { clearDownloads() }
                }
            }
        }
    }

    /** Returns when the work on the files that is queued by now has ended. */
    internal suspend fun settled() { synchronized(lock) { tail }?.join() }

    private fun updateIfCurrent(gen: Long, next: State) {
        synchronized(lock) { if (gen == generation) _state.value = next }
    }

    private fun clearDownloads() {
        kept = null
        dir.deleteRecursively()
    }

    private fun readMarker(): UpdateRelease? = runCatching {
        if (!resumeMarker.isFile) return null
        val json = JSONObject(resumeMarker.readText())
        UpdateRelease(json.getString("tag"), json.getString("page"))
    }.getOrNull()

    private fun classify(t: Throwable): Failure = when {
        t.outOfSpace() -> Failure.NO_SPACE
        else -> when (t.requestFailure()) {
            R.string.update_timeout -> Failure.TIMEOUT
            R.string.sync_err_certificate -> Failure.CERTIFICATE
            R.string.sync_err_network -> Failure.NETWORK
            else -> Failure.OTHER
        }
    }

    private class UpdateFailure(val reason: Failure, val code: Int = 0) : Exception()

    companion object {
        private const val MAX_APK_BYTES = 256L * 1024 * 1024
        private val RESUMABLE = setOf(Failure.NETWORK, Failure.TIMEOUT, Failure.HTTP)

        // This client follows the system's proxy settings, as the update check does.
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
}
