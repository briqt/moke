package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshApprovalKind
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshIoKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkException
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/** A new handshake cannot resolve a rejected host key or invalid credentials. */
internal class SshIdentityException(message: String) : IOException(message)

internal fun Context.sshFailure(error: SshException, network: NetworkSummary?): Throwable {
    fun failed() = IOException(localized(R.string.session_connect_failed))
    return when (error) {
        is SshException.Callback -> failed()
        is SshException.Dial -> network?.let { NetworkException(error.code, it, "") } ?: failed()
        is SshException.Io -> when (error.kind) {
            SshIoKind.TIMEOUT -> SocketTimeoutException(localized(R.string.net_err_timeout))
            SshIoKind.REFUSED -> ConnectException(localized(R.string.net_err_target_refused))
            SshIoKind.UNREACHABLE -> NoRouteToHostException(localized(R.string.net_err_target_unreachable))
            SshIoKind.UNKNOWN_HOST -> UnknownHostException(localized(R.string.ssh_unknown_host))
            SshIoKind.RESET -> SocketException(localized(R.string.ssh_connection_reset))
            SshIoKind.OTHER -> failed()
        }
        is SshException.HostKeyRejected, is SshException.HostKeyChanged ->
            SshIdentityException(localized(R.string.hostkey_changed_rejected))
        is SshException.AuthFailed -> SshIdentityException(localized(R.string.ssh_auth_failed))
        is SshException.AuthInput -> SshIdentityException(localized(R.string.ssh_auth_input))
        is SshException.TailscaleAuth -> {
            val kind = when (error.kind) {
                SshApprovalKind.CANCELLED -> TailscaleSshAuthFailureKind.CANCELLED
                SshApprovalKind.TIMED_OUT -> TailscaleSshAuthFailureKind.TIMED_OUT
                SshApprovalKind.REJECTED -> TailscaleSshAuthFailureKind.REJECTED
            }
            approvalFailure(kind, TailscaleSshAuthText.banner(error.detail).message)
        }
        is SshException.Sftp -> {
            val message = when (error.status) {
                SftpStatus.NO_SUCH_FILE -> R.string.transfer_remote_missing
                SftpStatus.PERMISSION_DENIED -> R.string.sftp_permission_denied
                SftpStatus.NO_CONNECTION, SftpStatus.CONNECTION_LOST -> R.string.ssh_connection_reset
                SftpStatus.FILE_ALREADY_EXISTS -> R.string.files_create_exists
                SftpStatus.OP_UNSUPPORTED -> R.string.sftp_unsupported
                else -> R.string.sftp_operation_failed
            }
            SftpStatusException(error.status, localized(message))
        }
        // The server answered: it serves no files, so another connection would not help.
        is SshException.NoSftp -> SftpStatusException(SftpStatus.OP_UNSUPPORTED, localized(R.string.sftp_missing))
        is SshException.Cancelled -> CancellationException()
        is SshException.Protocol -> IOException(localized(R.string.ssh_protocol_error))
    }
}
