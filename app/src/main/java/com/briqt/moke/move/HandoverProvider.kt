package com.briqt.moke.move

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.briqt.moke.BuildConfig
import com.briqt.moke.LocaleManager
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.CredentialCrypto
import com.briqt.moke.terminal.BackgroundKeepalive
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The names both apps know the exchange by. */
internal object Exchange {
    /** Asked with the sum of what arrived, the [ID] of the parcel, and [UNTIL] when an answer is of use, by the clock of the device. */
    const val DONE = "done"
    /** Asked with the id of a parcel that is in place: whether it is the one that was handed over last. */
    const val ARRIVED = "arrived"
    const val ID = "id"
    const val UNTIL = "until"
    const val ANSWER = "answer"
    /** With the answer to [ARRIVED]: what goes on in the sender at that moment. */
    const val SESSIONS = "sessions"
    const val TRANSFERS = "transfers"
    const val CHANGED = "changed"
    const val BUSY = "busy"
    const val NOTIFICATIONS = "notifications"
    const val BATTERY = "battery"
    fun authority(sender: String) = "$sender.handover"
    fun everything(sender: String): Uri = Uri.parse("content://${authority(sender)}/all")
}

/**
 * Lets the app with the other package name take over what this one has: read everything, then say that it arrived. The
 * permission keeps others from reaching this at all. Who asks is checked here once more.
 */
class HandoverProvider : ContentProvider() {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val app get() = checkNotNull(context).applicationContext as MokeApplication

    override fun onCreate() = true

    private fun authorize() {
        val same = app.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) == PackageManager.SIGNATURE_MATCH
        if (callingPackage != BuildConfig.OTHER_PACKAGE || !same) throw SecurityException("Not for $callingPackage")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        authorize()
        if (mode != "r" || uri != Exchange.everything(app.packageName)) throw FileNotFoundException()
        val (read, write) = ParcelFileDescriptor.createPipe()
        scope.launch {
            // Whatever goes wrong shows in the missing end of the parcel. The cause may quote what it stumbled over.
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).buffered(PIPE).use {
                    started()
                    pack(it)
                }
            }
        }
        return read
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorize()
        val answer = runBlocking {
            started()
            when (method) {
                Exchange.DONE -> {
                    val until = requireNotNull(extras).getLong(Exchange.UNTIL)
                    val inTime = { SystemClock.elapsedRealtime() < until }
                    app.movedOut.leave(
                        checkNotNull(app.kernelHost.netRequests), checkNotNull(extras.getString(Exchange.ID)), requireNotNull(arg), inTime, ::quiet,
                    ) { runCatching { pack(While(inTime)).sum }.getOrNull() }
                }
                Exchange.ARRIVED -> if (app.movedOut.arrived(requireNotNull(arg))) Exchange.DONE else Exchange.CHANGED
                else -> throw UnsupportedOperationException()
            }
        }
        val work = if (method == Exchange.ARRIVED) runBlocking { withContext(Dispatchers.Main) { app.openWork() } } else null
        return Bundle().apply {
            putString(Exchange.ANSWER, answer)
            work?.let { (sessions, transfers) ->
                putInt(Exchange.SESSIONS, sessions)
                putInt(Exchange.TRANSFERS, transfers)
            }
        }
    }

    /** This can be asked before the application itself has started, which may move keys of an earlier version to another document. */
    private suspend fun started() {
        withContext(Dispatchers.Main) {}
        withTimeoutOrNull(MAINTENANCE_MS) { app.maintenance?.join() }
    }

    /** The main thread, the language and the kernel each finish what they had begun, in the order it came. */
    private suspend fun quiet(): Boolean {
        withContext(Dispatchers.Main) {}
        LocaleManager.settled()
        return app.kernelStores.settled()
    }

    private suspend fun pack(out: OutputStream): Label {
        return Handover(
            app.dataDir, app.legacyBlobs, CredentialCrypto::decrypt, app.knownHosts::all,
            { LocaleManager.currentTag(app) },
            {
                setOfNotNull(
                    Exchange.NOTIFICATIONS.takeIf { BackgroundKeepalive.areAppNotificationsAllowed(app) },
                    Exchange.BATTERY.takeIf { BackgroundKeepalive.isIgnoringBatteryOptimizations(app) },
                )
            },
            app::openWork,
        ).write(out)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = refuse()
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?) = refuse()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = refuse()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = refuse()

    private fun refuse(): Nothing = throw UnsupportedOperationException()

    /** For going through something only to know its sum, as long as that is of use. */
    private class While(private val inTime: () -> Boolean) : OutputStream() {
        override fun write(b: Int) = if (inTime()) Unit else throw IOException("Too late")
        override fun write(b: ByteArray, off: Int, len: Int) = write(0)
    }

    private companion object {
        const val PIPE = 64 * 1024
        const val MAINTENANCE_MS = 10_000L
    }
}
