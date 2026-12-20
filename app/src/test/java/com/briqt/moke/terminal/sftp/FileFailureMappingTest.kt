package com.briqt.moke.terminal.sftp

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.FileException
import com.briqt.moke.core.uniffi.LocalRefusal
import com.briqt.moke.core.uniffi.SshApprovalKind
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshIoKind
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkException
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.RustSshHooks
import com.briqt.moke.terminal.SshIdentityException
import com.briqt.moke.terminal.TailscaleSshAuthException
import com.briqt.moke.terminal.TailscaleSshAuthFailureKind
import java.io.File
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The host side of the browse retry rule reads the same table as the kernel's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class FileFailureMappingTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val network = NetworkEntry(id = "network").summary()
    private val route = Route.Ok(Host(id = "target", host = "target.example").summary(), null, network)
    private val access = ConnectionAccess(Mutex(), { 0 }, { null }, { route },
        { error("unexpected read") }, { error("unexpected read") }, { error("unexpected read") })
    private val hooks = RustSshHooks(context, access, access.bind(route), KnownHosts(context)) {}

    private fun ssh(error: JSONObject): SshException = when (val kind = error.getString("kind")) {
        "Dial" -> SshException.Dial(error.getString("code"))
        "Io" -> SshException.Io(SshIoKind.valueOf(error.getString("io").replace(Regex("(?<=.)([A-Z])"), "_$1").uppercase()))
        "HostKeyRejected" -> SshException.HostKeyRejected()
        "HostKeyChanged" -> SshException.HostKeyChanged()
        "AuthFailed" -> SshException.AuthFailed()
        "TailscaleAuth" -> SshException.TailscaleAuth(
            SshApprovalKind.valueOf(error.getString("approval").replace(Regex("(?<=.)([A-Z])"), "_$1").uppercase()), "",
        )
        "Sftp" -> SshException.Sftp(error.getInt("status").toUInt())
        "Cancelled" -> SshException.Cancelled()
        "Callback" -> SshException.Callback()
        "Protocol" -> SshException.Protocol("x")
        else -> error("unknown error $kind")
    }

    /** What the host recorded for the last dial. */
    private fun recorded(host: String?, error: JSONObject?): Throwable? = when (host) {
        null -> null
        "identity" -> SshIdentityException("rejected")
        "network" -> NetworkException(checkNotNull(error).getString("code"), network, "")
        "route" -> RouteUnavailable("target")
        "approval" -> TailscaleSshAuthException(TailscaleSshAuthFailureKind.CANCELLED, "cancelled")
        "other" -> IOException("other")
        else -> error("unknown record $host")
    }

    @Test fun browseRetryMatchesTheSharedGoldenTable() {
        val table = JSONObject(File("../core/crates/moke-kernel/tests/fixtures/files_retry_golden.json").readText())
        val rows = table.getJSONArray("rows")
        assertTrue(rows.length() >= 30)
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val error = row.optJSONObject("error")
            val failure = when (val stage = row.getString("stage")) {
                "connect" -> FileException.Connect(ssh(checkNotNull(error)), null)
                "operation" -> ssh(checkNotNull(error)).let {
                    if (it is SshException.Cancelled) FileException.Cancelled() else FileException.Operation(it)
                }
                "directory" -> FileException.Directory()
                "local" -> FileException.Local(LocalRefusal.OTHER)
                else -> error("unknown stage $stage")
            }
            val host = if (row.isNull("host")) null else row.getString("host")
            val raised = fileFailure(failure, recorded(host, error), "failed", hooks::translate)
            assertEquals(row.toString(), row.getBoolean("retry"), shouldRetrySftpBrowse(raised) && !isLiveServerSftpStatus(raised))
        }
    }
}
