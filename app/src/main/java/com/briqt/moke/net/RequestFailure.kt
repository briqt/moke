package com.briqt.moke.net

import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.StringRes
import com.briqt.moke.R
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLPeerUnverifiedException

private fun Throwable.causes() = generateSequence(this) { it.cause }.take(8)

internal fun Throwable.outOfSpace(): Boolean = causes().any { it is ErrnoException && it.errno == OsConstants.ENOSPC }

/** A system call on this device failed. Connections run in the kernel and never raise this type. */
internal fun Throwable.localFile(): Boolean = causes().any { it is ErrnoException }

/** Why a request to a public server failed, by kind rather than in the words of the exception; null for anything else. */
@StringRes
internal fun Throwable.requestFailure(): Int? = when {
    // An interrupted call raises the same type; only a timeout says so.
    causes().any { it is SocketTimeoutException || it is InterruptedIOException && it.message == "timeout" } -> R.string.update_timeout
    // A handshake that only broke off says nothing about the certificate.
    causes().any { it is CertificateException || it is SSLPeerUnverifiedException } -> R.string.sync_err_certificate
    this is IOException -> R.string.sync_err_network
    else -> null
}
