package com.briqt.moke.move

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.briqt.moke.BuildConfig
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.ReadState
import com.briqt.moke.data.CredentialCrypto
import com.briqt.moke.data.kernel.records
import com.briqt.moke.net.outOfSpace
import com.briqt.moke.terminal.sftp.busy
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Takes over what the app with the other package name has. */
internal class Mover(private val app: MokeApplication, scope: CoroutineScope) {
    private val scope = scope + Dispatchers.IO

    enum class Failure {
        /** The system did not let us reach the other app. */
        UNREACHABLE,
        UNREADABLE,
        /** The content was another one each time it was compared. */
        CHANGING,
        /** The other app still uses a tailnet, whose identity cannot serve both. */
        BUSY,
        NO_SPACE,
        NEWER,
    }

    sealed interface State {
        data object Idle : State
        data object Taking : State
        /** Everything is here, and the next process puts it in place. */
        data object Arrived : State
        data class Failed(val reason: Failure) : State
    }

    private val delivery = Delivery(app.dataDir, CredentialCrypto::encrypt)
    private val one = Mutex()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Set once something was taken over, which is before this process opened anything. */
    @Volatile var moved: Moved? = delivery.moved
        private set

    private val _resultUnseen = MutableStateFlow(moved?.seen == false)
    /** Until the user has been told what was taken over. */
    val resultUnseen: StateFlow<Boolean> = _resultUnseen.asStateFlow()

    fun resultSeen() {
        if (_resultUnseen.compareAndSet(true, false)) scope.launch { runCatching { moved = delivery.seen() } }
    }

    enum class Other { NONE, TOO_OLD, READY }

    /** An app that only took the name after the other was removed counts as none. */
    fun other(): Other {
        val packages = app.packageManager
        if (app.legacy || !app.otherAppInstalled()) return Other.NONE
        val provider = packages.resolveContentProvider(Exchange.authority(BuildConfig.OTHER_PACKAGE), 0)
        return if (provider?.packageName == BuildConfig.OTHER_PACKAGE) Other.READY else Other.TOO_OLD
    }

    private val _work = MutableStateFlow(0 to 0)
    /** Sessions and transfers that go on in the other app, as of the last time it was asked. */
    val work: StateFlow<Pair<Int, Int>> = _work.asStateFlow()

    private val declined = File(app.noBackupFilesDir, "move-remind")
    private val _offered = MutableStateFlow(false)
    /** The user is asked whether to move, as the other app cannot be used any more after that. */
    val offered: StateFlow<Boolean> = _offered.asStateFlow()

    private val _allHere = MutableStateFlow<Boolean?>(null)
    /**
     * Whether the other app can go: what is in place here is what it handed over last, and nothing was missing. That app may
     * have been installed anew since and have something else, so it is asked. Null until then.
     */
    val allHere: StateFlow<Boolean?> = _allHere.asStateFlow()

    /** Asks about [allHere]. */
    fun look() {
        scope.launch { if (moved?.unreadable?.isEmpty() == true) tell() }
    }

    /** Asks once more before it goes. */
    fun ifAllHere(then: () -> Unit) {
        scope.launch { if (tell() && moved?.unreadable?.isEmpty() == true) withContext(Dispatchers.Main) { then() } }
    }

    /** With each start: tells the other app what is in place, and asks the user of an app that has nothing yet, once. */
    fun begin() {
        scope.launch {
            if (moved?.run { told && seen } == false) tell()
            if (moved == null && !declined.exists() && other() != Other.NONE && empty()) _offered.value = true
        }
    }

    /** The user wants to, for the first time or once more. */
    fun offer() {
        scope.launch { if (other() != Other.NONE) _offered.value = true }
    }

    /** The user comes from the other app. Nothing is asked if what that one handed over last is in place. */
    fun sent() {
        scope.launch { if (!tell() && other() != Other.NONE) _offered.value = true }
    }

    /** From then on only the user brings it up again. */
    fun decline() {
        _offered.value = false
        scope.launch { runCatching { declined.createNewFile() } }
    }

    /**
     * Takes what the other app has, to put it in place of what this one has once it is started anew. Goes on when the
     * page that asked is gone. While it runs the user changes nothing, as the next process would replace that. Without
     * [replace] it is looked again whether there is anything, when nothing is on its way any longer.
     */
    fun take(replace: Boolean) {
        scope.launch {
            if (!one.tryLock()) return@launch
            try {
                // It waits for the next process, which someone has asked for already.
                if (_state.value == State.Arrived) return@launch
                _state.value = State.Taking
                _state.value = when {
                    !app.changes.seal(app.kernelStores::settled) -> State.Failed(Failure.CHANGING)
                    working() || !replace && !empty() -> State.Idle
                    else -> attempt()
                }
            } finally {
                // From then on there is only the next process.
                if (delivery.waiting) _state.value = State.Arrived
                else {
                    if (_state.value == State.Taking) _state.value = State.Failed(Failure.UNREADABLE)
                    app.changes.reopen()
                }
                one.unlock()
            }
        }
    }

    private fun working() = app.sessions.sessions.value.any { it.alive.value } || app.transfers.busy

    private suspend fun empty(): Boolean {
        val lists = app.kernelStores.view(Block.HOSTS, Block.NETWORKS, Block.KEYS)?.blocks ?: return false
        return lists.size == 3 && lists.all { it.records { entry -> entry }?.isEmpty() ?: (it.state == ReadState.MISSING) }
    }

    /**
     * Until the other app knows that everything is in place here, it is used again if this one is removed. If it cannot be
     * reached, the next start tries again. False if what is in place here is not what it handed over last.
     */
    private fun tell(): Boolean {
        val here = moved ?: return false
        val reply = if (other() == Other.READY) ask(Exchange.ARRIVED, here.id) else null
        _work.value = (reply?.getInt(Exchange.SESSIONS) ?: 0) to (reply?.getInt(Exchange.TRANSFERS) ?: 0)
        val answer = reply?.getString(Exchange.ANSWER)
        if (answer != null) runCatching { moved = delivery.told() }
        val last = answer == Exchange.DONE
        _allHere.value = last && here.unreadable.isEmpty()
        return last
    }

    /** Null if there is no answer. An ordinary client would be ended by the system together with the app it asks. */
    private fun ask(method: String, arg: String, more: Bundle? = null): Bundle? = runCatching {
        app.contentResolver.acquireUnstableContentProviderClient(Exchange.authority(BuildConfig.OTHER_PACKAGE))
            ?.use { it.call(method, arg, more) }
    }.getOrNull()

    /**
     * Whether the other app hands over what [arrived]. It does not any more once it is later than [until]. If the answer
     * gets lost, it is asked once more: it knows by the id what it did.
     */
    private suspend fun handedOver(arrived: Delivery.Arrived, until: Long): String? {
        val more = Bundle().apply { putString(Exchange.ID, arrived.id); putLong(Exchange.UNTIL, until) }
        repeat(2) {
            val answer = scope.async { ask(Exchange.DONE, arrived.sum, more)?.getString(Exchange.ANSWER) }
            val left = (until - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            withTimeoutOrNull(left + GRACE_MS) { answer.await() }?.let { return it }
        }
        return null
    }

    private suspend fun attempt(): State {
        if (other() != Other.READY) return State.Failed(Failure.UNREACHABLE)
        val sender = BuildConfig.OTHER_PACKAGE
        try {
            repeat(ATTEMPTS) {
                val began = SystemClock.elapsedRealtime()
                val client = app.contentResolver.acquireUnstableContentProviderClient(Exchange.authority(sender))
                    ?: return State.Failed(Failure.UNREACHABLE)
                val arrived = client.use {
                    val pipe = it.openFile(Exchange.everything(sender), "r") ?: return State.Failed(Failure.UNREADABLE)
                    Arriving(pipe).use(delivery::receive)
                }
                // The other app goes through everything once more, which takes no longer than it took to get here.
                val now = SystemClock.elapsedRealtime()
                val until = now + ANSWER_MS + 2 * (now - began)
                when (handedOver(arrived, until)) {
                    Exchange.DONE -> {
                        delivery.accept(arrived)
                        return State.Arrived
                    }
                    Exchange.BUSY -> return State.Failed(Failure.BUSY)
                    null -> return State.Failed(Failure.CHANGING)
                }
                if (SystemClock.elapsedRealtime() >= until) return State.Failed(Failure.CHANGING)
            }
            return State.Failed(Failure.CHANGING)
        } catch (_: NewerParcel) {
            return State.Failed(Failure.NEWER)
        } catch (e: Exception) {
            // The cause may quote what was read, so only its kind goes on.
            return State.Failed(if (e.outOfSpace()) Failure.NO_SPACE else Failure.UNREADABLE)
        } finally {
            if (!delivery.waiting) runCatching { delivery.discard() }
        }
    }

    private companion object {
        const val ATTEMPTS = 3
        /** For all that does not depend on how much there is. */
        const val ANSWER_MS = 120_000L
        /** For an answer that was given in time. */
        const val GRACE_MS = 10_000L
    }
}

/** Fails if nothing comes for a while, as a reader would wait for ever. */
private class Arriving(private val pipe: ParcelFileDescriptor) : FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe)) {
    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        val coming = StructPollfd().apply { fd = pipe.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        if (Os.poll(arrayOf(coming), STALL_MS) == 0) throw IOException("Nothing comes")
        return super.read(buffer, offset, count)
    }

    private companion object { const val STALL_MS = 30_000 }
}

/** Starts the app anew, which only an app in sight may do. */
internal fun Context.restartApp() {
    startActivity(Intent.makeRestartActivityTask(ComponentName(this, MainActivity::class.java)))
    Runtime.getRuntime().exit(0)
}
