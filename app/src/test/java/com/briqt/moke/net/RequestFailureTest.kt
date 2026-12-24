package com.briqt.moke.net

import android.app.Application
import android.system.ErrnoException
import android.system.OsConstants
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RequestFailureTest {
    @Test fun failuresAreToldApartByWhatTheUserCanDo() {
        assertEquals(R.string.update_timeout, SocketTimeoutException("timeout").requestFailure())
        assertEquals(R.string.update_timeout, InterruptedIOException("timeout").requestFailure())
        assertEquals(R.string.sync_err_network, InterruptedIOException("interrupted").requestFailure())
        assertEquals(R.string.sync_err_network, UnknownHostException("Unable to resolve host").requestFailure())
        assertEquals(R.string.sync_err_network, SSLHandshakeException("connection closed").requestFailure())
        val untrusted = SSLHandshakeException("chain").apply { initCause(CertificateException("no trust anchor")) }
        assertEquals(R.string.sync_err_certificate, untrusted.requestFailure())
        assertTrue(IOException("write failed", ErrnoException("write", OsConstants.ENOSPC)).outOfSpace())
        assertNull(IllegalStateException("not a request").requestFailure())
    }

    @Test fun aFailureWithoutATextOfItsOwnIsNeverShownInTheWordsOfTheSystem() {
        val app = RuntimeEnvironment.getApplication()
        fun text(id: Int) = app.localized(id)
        assertEquals(text(R.string.error_unexpected), IOException().connectFailureText(app))
        assertEquals(text(R.string.error_unexpected), IllegalStateException(" ").connectFailureText(app))
        assertEquals(text(R.string.transfer_remote_missing), SftpStatusException(SftpStatus.NO_SUCH_FILE).connectFailureText(app))
        assertEquals(text(R.string.error_local_file),
            IOException("open failed", ErrnoException("open", OsConstants.EACCES)).connectFailureText(app))
        assertEquals(text(R.string.store_failure_io),
            IOException("write failed", ErrnoException("write", OsConstants.ENOSPC)).connectFailureText(app))
    }
}
