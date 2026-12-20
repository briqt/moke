package com.briqt.moke.terminal.sftp

import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import org.junit.Assert.assertEquals
import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.CheckpointTask
import com.briqt.moke.core.uniffi.transferCheckpoints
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

    @Test fun transferPlansMatchSavedContract() {
        val tasks = mutableListOf<TransferTask>()
        val keep = mutableListOf<TransferTask>()
        val restore = mutableListOf<TransferTask>()
        val lines = checkNotNull(javaClass.getResource("/transfer/transfer.tsv")).readText().lines()
        for (line in lines.drop(1).filter(String::isNotEmpty)) {
            val f = line.split('\t')
            fun flag(i: Int) = f[i].toBooleanStrict()
            when (f[0]) {
                "download", "upload" -> continue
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
        val checkpoints = transferCheckpoints(tasks.map {
            CheckpointTask(it.direction == TransferDirection.DOWNLOAD, CheckpointState.valueOf(it.state.name))
        })
        assertEquals(keep, checkpoints.map { tasks[it.index.toInt()] })
        assertEquals(restore, checkpoints.map {
            val row = tasks[it.index.toInt()]
            if (it.interrupted) row.copy(state = TransferState.FAILED, error = "interrupted") else row
        })
    }
}
