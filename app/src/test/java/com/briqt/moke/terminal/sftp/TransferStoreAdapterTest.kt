package com.briqt.moke.terminal.sftp

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

internal object TransferTestStrings : TransferStrings {
        override fun interrupted(): String = "interrupted"
        override fun hostGone(): String = "host_gone"
        override fun routeRefusal(route: Route): String = "refused"
        override fun destinationUnverified(): String = "unverified"
        override fun downloadDestinationChanged() = "download_changed"
        override fun downloadDestinationUnverified() = "download_unverified"
        override fun destinationChanged(): String = "changed"
        override fun remoteChanged(): String = "remote_changed"
        override fun remoteMissing(): String = "missing"
        override fun localUnwritable(): String = "unwritable"
        override fun overwriteRequired(): String = "overwrite"
        override fun localUnreadable(): String = "unreadable"
        override fun localSeekFailed(): String = "seek"
        override fun createFailed(): String = "create"
        override fun describeFailure(t: Throwable, notice: String?): String = t.message ?: "failed"
    }

internal fun testRow(id: String) = TransferTask(
    id = id, hostId = "host", hostLabel = "name", direction = TransferDirection.DOWNLOAD,
    remotePath = "/item", name = "item", state = TransferState.FAILED, done = 12, total = 35,
    remoteUid = 0u, remoteGid = 2u, remoteSize = 35, remoteMtime = 0, sourceVerified = true,
    localUri = "content://documents/item", destination = UploadDestination.from(Host().summary(), null, null),
)

class TransferStoreAdapterTest {
    private class Store : TransferBacking {
        var rows = listOf(testRow("old"))
        var fail = false
        var saving: suspend () -> Unit = {}
        override suspend fun load(): LoadedTransfers {
            if (fail) throw IOException()
            return LoadedTransfers(rows)
        }
        override suspend fun save(list: List<TransferTask>) {
            saving()
            rows = list
        }
    }

    @Test(timeout = 10_000)
    fun aStoppedWriterDoesNotReopenForALateFirstRead(): Unit = runBlocking {
        withTimeout(5_000) {
            val gate = CompletableDeferred<Unit>()
            val adapter = TransferStoreAdapter(Store(), TransferTestStrings) { gate.await() }
            val late = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(TransferCall.Restore(1u)) }
            try { adapter.seal() } finally { gate.complete(Unit) }
            assertEquals(HostAnswer.Failed, late.await())
        }
    }

    private fun write(run: ULong, seq: ULong) =
        TransferCall.Checkpoint(run, seq, listOf(testRow("row-$seq").row()))

    @Test(timeout = 20_000)
    fun oldWritesCannotCrossTheFirstReadEvenWhenItFails(): Unit = runBlocking {
        withTimeout(10_000) {
            val store = Store()
            val release = CompletableDeferred<Unit>()
            val adapter = TransferStoreAdapter(store, TransferTestStrings) {
                if (it is TransferCall.Checkpoint && it.run == 1uL) release.await()
            }
            adapter.answer(TransferCall.Restore(1u))
            val late = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(write(1u, 1u)) }
            store.fail = true
            try {
                assertEquals(HostAnswer.Failed, adapter.answer(TransferCall.Restore(2u)))
            } finally { release.complete(Unit) }
            assertEquals(HostAnswer.Failed, late.await())
            assertEquals(HostAnswer.Failed, adapter.answer(write(2u, 2u)))
            assertEquals("old", store.rows.single().id)
            store.fail = false
            adapter.answer(TransferCall.Restore(2u))
            val resume = CompletableDeferred<Unit>()
            store.saving = { resume.await() }
            val writing = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(write(2u, 3u)) }
            val read = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(TransferCall.Restore(3u)) }
            try { assertFalse(read.isCompleted) } finally { resume.complete(Unit) }
            assertEquals(HostAnswer.Done, writing.await())
            assertEquals("row-3", (read.await() as HostAnswer.Restored).rows.single().id)
        }
    }

    @Test(timeout = 20_000)
    fun aLateRestoreOrSequenceCannotMoveTheWatermarkBack(): Unit = runBlocking {
        withTimeout(10_000) {
            val store = Store()
            val gate = CompletableDeferred<Unit>()
            var first = true
            val adapter = TransferStoreAdapter(store, TransferTestStrings) {
                if (first) { first = false; gate.await() }
            }
            val delayed = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(TransferCall.Restore(1u)) }
            try {
                assertTrue(adapter.answer(TransferCall.Restore(1u)) is HostAnswer.Restored)
                assertEquals(HostAnswer.Done, adapter.answer(write(1u, 5u)))
            } finally { gate.complete(Unit) }
            assertEquals(HostAnswer.Failed, delayed.await())
            assertEquals(HostAnswer.Done, adapter.answer(write(1u, 4u)))
            assertEquals("row-5", store.rows.single().id)
        }
    }

    @Test(timeout = 20_000)
    fun legacyRowsAndRecoveryUseTheSameCodec(): Unit = runBlocking {
        val job = SupervisorJob()
        val dir = java.nio.file.Files.createTempDirectory("rows").toFile()
        try {
            withTimeout(10_000) {
                val file = dir.resolve("tasks.preferences_pb")
                val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file })
                val store = TransferStore(data, file)
                val key = stringPreferencesKey("tasks_json")
                val adapter = TransferStoreAdapter(store, TransferTestStrings)
                store.save(listOf(testRow("one").copy(treeUri = "selected", actualTreeUri = "")))
                val canonical = data.data.first()[key]
                val first = adapter.answer(TransferCall.Restore(1u)) as HostAnswer.Restored
                assertEquals("selected", first.rows.single().tree)
                assertEquals("", first.rows.single().actualTree)
                assertEquals(HostAnswer.Done, adapter.answer(TransferCall.Checkpoint(1u, 1u, first.rows)))
                assertEquals(canonical, data.data.first()[key])
                val old = testRow("old").toJson().apply { remove("sourceVerified"); remove("remoteUid"); remove("appendSupported") }
                data.edit { it[key] = "[$old,null,{},$old]" }
                val recovered = adapter.answer(TransferCall.Restore(2u)) as HostAnswer.Restored
                assertEquals(3uL, recovered.discarded)
                val expected = store.load().tasks.single().toJson()
                adapter.answer(TransferCall.Checkpoint(2u, 1u, recovered.rows))
                assertEquals("[$expected]", data.data.first()[key])
                assertNull(store.load().recovery)
            }
        } finally {
            withTimeout(5_000) { job.cancelAndJoin() }
            dir.deleteRecursively()
        }
    }
}
