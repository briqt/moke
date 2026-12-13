package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.DownloadWrite
import com.briqt.moke.core.uniffi.UploadWrite
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TransferPlanTest {
    private val task = TransferTask(hostId = "a", hostLabel = "", direction = TransferDirection.DOWNLOAD,
        remotePath = "", name = "")
    private val target = Host(id = "a").summary()
    private val jump = Host(id = "b", port = 23).summary()
    private val proxy = NetworkEntry(id = "n").summary()

    private fun authorized(case: String): Boolean {
        val route = Route.Ok(target, jump, proxy)
        val saved = UploadDestination.from(target, jump, proxy)
        val current = when (case) {
            "same", "missing" -> route
            "telnet" -> route.copy(host = target.copy(hostProtocol = HostProtocol.TELNET))
            "port" -> route.copy(host = target.copy(port = 24))
            "revision" -> route.copy(network = proxy.copy(revision = 2))
            "jump" -> route.copy(jump = null)
            "invalid" -> route.copy(network = proxy.copy(invalidControl = true))
            else -> error(case)
        }
        return uploadDestinationMatches(saved.takeUnless { case == "missing" }, current)
    }

    @Test fun partialJumpCannotAuthorizeDirectTransfer() {
        val direct = UploadDestination.from(target, null, null)
        val json = direct.toJson().put("jumpPort", 23)
        assertFalse(uploadDestinationMatches(UploadDestination.fromJson(json), Route.Ok(target, null, null)))
    }

    @Test fun transferPlansMatchSavedContract() {
        val tasks = mutableListOf<TransferTask>()
        val keep = mutableListOf<TransferTask>()
        val restore = mutableListOf<TransferTask>()
        val lines = checkNotNull(javaClass.getResource("/transfer/transfer.tsv")).readText().lines()
        for (line in lines.drop(1).filter(String::isNotEmpty)) {
            val f = line.split('\t')
            fun flag(i: Int) = f[i].toBooleanStrict()
            fun number(i: Int) = f[i].toLong()
            when (f[0]) {
                "download" -> {
                    val initial = task.copy(done = number(1), remoteSize = number(3), remoteMtime = number(4),
                        appendSupported = flag(5))
                    val remote = RemoteStat(number(6), number(7), flag(8))
                    val calls = mutableListOf<DownloadWrite>()
                    var append = initial.appendSupported
                    val result = openDownloadTarget(initial, remote, number(2), { append = false }) { write ->
                        calls += write
                        if (write == DownloadWrite.APPEND && !flag(9)) null else ByteArrayOutputStream()
                    }
                    assertEquals(line, flag(10), calls.first() == DownloadWrite.APPEND)
                    assertEquals(line, number(11), checkNotNull(result).first)
                    assertEquals(line, f[12], calls.last().name)
                    assertEquals(line, flag(13), append)
                    assertEquals(line, if (flag(10) && !flag(9)) 2 else 1, calls.size)
                }
                "upload" -> {
                    val transfer = task.copy(direction = TransferDirection.UPLOAD, done = number(1), total = number(2))
                    val plan = transfer.uploadPlan(number(3), f[4].takeUnless { it == "-" }?.toLong(), flag(5))
                    assertEquals(line, number(6), plan.offset)
                    assertEquals(line, f.getOrNull(8)?.toLong(), plan.rewindFrom)
                    assertEquals(line, f[7], plan.write?.name ?: "CONFIRM")
                    val expected = when (plan.write) {
                        null -> continue
                        UploadWrite.RESUME -> setOf(SftpOpenMode.WRITE)
                        UploadWrite.EXCLUSIVE -> setOf(SftpOpenMode.WRITE, SftpOpenMode.CREAT, SftpOpenMode.EXCL)
                        UploadWrite.REPLACE -> setOf(SftpOpenMode.WRITE, SftpOpenMode.CREAT, SftpOpenMode.TRUNC)
                    }
                    assertEquals(line, expected, uploadOpenModes(plan.offset, plan.write == UploadWrite.REPLACE))
                }
                "checkpoint" -> {
                    val row = task.copy(id = tasks.size.toString(), direction = TransferDirection.valueOf(f[1]),
                        state = TransferState.valueOf(f[2]), error = "old")
                    tasks += row
                    if (flag(3)) keep += row
                    if (f[4] != "-") restore += row.copy(state = TransferState.valueOf(f[4]), error = f[5])
                }
                "authorize" -> assertEquals(line, flag(2), authorized(f[1]))
                else -> error(line)
            }
        }
        assertEquals(keep, filterPersistableTransfers(tasks))
        assertEquals(restore, restorePersistedTransfers(tasks, "interrupted"))
    }
}
