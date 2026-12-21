package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test

class TransferFacadeTest {
    @Test(timeout = 15_000)
    fun aSlowCollectorRefreshesTheCurrentDirectoryOnceAfterOverflow(): Unit = runBlocking {
        withTimeout(10_000) {
            val commands = TransferCommands(TransferTestStrings)
            val paused = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            var refreshes = 0
            val reader = launch(start = CoroutineStart.UNDISPATCHED) {
                commands.completions.collect { (host, directory) ->
                    if (directory == "/pause") {
                        paused.complete(Unit)
                        release.await()
                    }
                    if (host.isEmpty() || host == "peer" && directory == "/visible") refreshes++
                    if (directory == "/last") drained.complete(Unit)
                }
            }
            suspend fun publish(sequence: ULong, directory: String) {
                commands.publish(TransferUpdate(sequence, CheckpointStorage.Loading, emptyList(), emptyMap(), null, false,
                    sequence, listOf(TransferCompletion(sequence, "peer", directory))))
            }
            try {
                publish(1u, "/pause")
                paused.await()
                publish(2u, "/visible")
                for (n in 3uL..65uL) publish(n, "/other")
                publish(66u, "/last")
                release.complete(Unit)
                drained.await()
                assertEquals(1, refreshes)
            } finally {
                release.complete(Unit)
                reader.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 15_000)
    fun aReplyFollowsItsProjectionAndCommandsKeepTheirOrder(): Unit = runBlocking {
        withTimeout(10_000) {
            val commands = TransferCommands(TransferTestStrings)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val seen = mutableListOf<String>()
            val queue = object : TransferQueueInterface {
                var revision = 1uL
                var rows = emptyList<TransferRow>()
                override suspend fun after(revision: ULong): TransferUpdate? = awaitCancellation()
                override suspend fun snapshot(): TransferUpdate {
                    if (rows.isNotEmpty()) { entered.complete(Unit); release.await() }
                    return TransferUpdate(revision, CheckpointStorage.Loading, rows, emptyMap(), null, false, 0u, emptyList())
                }
                override suspend fun enqueue(items: List<TransferItem>, stamp: TransferStamp?) {
                    rows = items.map { it.row }
                    seen += "enqueue"
                    revision++
                }
                override suspend fun command(command: TransferCommand) {
                    seen += if (command is TransferCommand.Cancel) "cancel" else "interrupt"
                    revision++
                }
                override suspend fun retry(id: String, restart: ULong?, stamp: TransferStamp?) { seen += "retry"; revision++ }
                override suspend fun discard(id: String): TransferDiscard = error("Unexpected discard")
                override suspend fun stop() {}
            }
            val worker = launch(start = CoroutineStart.UNDISPATCHED) { commands.serve(queue) }
            try {
                val enqueue = async {
                    commands.call { it.enqueue(listOf("one", "two").map { id ->
                        TransferItem(testRow(id).copy(state = TransferState.QUEUED).row(), null)
                    }, null) }
                }
                entered.await()
                assertFalse(enqueue.isCompleted)
                release.complete(Unit)
                enqueue.await()
                assertEquals(2, commands.tasks.value.count { it.active })
                commands.post(TransferCommand.Cancel("one"))
                commands.call { it.retry("one", null, null) }
                commands.post(TransferCommand.Interrupt)
            } finally {
                release.complete(Unit)
                commands.close()
                worker.join()
            }
            assertEquals(listOf("enqueue", "cancel", "retry", "interrupt"), seen)
        }
    }
}
