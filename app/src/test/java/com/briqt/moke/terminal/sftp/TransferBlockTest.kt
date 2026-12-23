package com.briqt.moke.terminal.sftp

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.kernel.transferPreferences
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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
        override fun otherServer(): String = "other_server"
        override fun otherFolder(): String = "other_folder"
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class TransferBlockTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val key = stringPreferencesKey("tasks_json")
    private val reset = booleanPreferencesKey("recovered_corruption")
    private val file by lazy { tmp.root.resolve("queue.preferences_pb") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val data by lazy { transferPreferences(file, scope) }

    @After fun finish() {
        finishTerminalApplication()
        runBlocking { withTimeout(5000) { scope.coroutineContext.job.cancelAndJoin() } }
    }

    private class Controlled(val delegate: DataStore<Preferences>) : DataStore<Preferences> by delegate {
        var fail = false
        var writing: suspend () -> Unit = {}
        override val data: Flow<Preferences> get() = flow {
            if (fail) throw IOException()
            emit(delegate.data.first())
        }
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            writing()
            if (fail) throw IOException()
            return delegate.updateData(transform)
        }
    }

    private fun adapter(store: DataStore<Preferences>, path: java.io.File? = file) =
        LegacyBlobs(mapOf(Block.TRANSFERS to store), app.knownHosts, { it }, { it }, path)

    private fun read(run: ULong) = StoreCall.Transfers(1u, run, 0u, TransferBlock.Read)
    private fun seal(run: ULong) = StoreCall.Transfers(1u, run, 0u, TransferBlock.Seal)
    private fun write(run: ULong, seq: ULong, commit: ULong = seq) =
        StoreCall.Transfers(1u, run, commit, TransferBlock.Write(seq, "[$seq]".encodeToByteArray()))

    @Test fun oldWritesCannotCrossTheFirstReadEvenWhenItFails(): Unit = runBlocking {
        withTimeout(10_000) {
            val store = Controlled(data)
            val blobs = adapter(store)
            assertTrue(blobs.answer(read(1u)) is StoreReply.Missing)
            val release = CompletableDeferred<Unit>()
            val late = async(start = CoroutineStart.UNDISPATCHED) { release.await(); blobs.answer(write(1u, 2u)) }
            assertTrue(blobs.answer(write(1u, 1u)) is StoreReply.Durable)
            store.fail = true
            try {
                assertEquals(StoreReply.Io, blobs.answer(read(2u)))
            } finally { release.complete(Unit) }
            assertEquals(StoreReply.Refused, blobs.answer(read(1u)))
            assertEquals(StoreReply.Refused, blobs.answer(write(1u, 1u)))
            assertEquals(StoreReply.Refused, late.await())
            assertEquals(StoreReply.Refused, blobs.answer(write(2u, 2u, 3u)))
            assertEquals("[1]", data.data.first()[key])
            store.fail = false
            assertTrue(blobs.answer(read(2u)) is StoreReply.Present)
            val resume = CompletableDeferred<Unit>()
            store.writing = { resume.await() }
            val writing = async(start = CoroutineStart.UNDISPATCHED) { blobs.answer(write(2u, 3u, 4u)) }
            val reading = async(start = CoroutineStart.UNDISPATCHED) { blobs.answer(read(3u)) }
            try { assertFalse(reading.isCompleted) } finally { resume.complete(Unit) }
            assertTrue(writing.await() is StoreReply.Durable)
            assertEquals("[3]", (reading.await() as StoreReply.Present).bytes.decodeToString())
            val durable = CompletableDeferred<Unit>()
            store.writing = { durable.await() }
            val saving = async(start = CoroutineStart.UNDISPATCHED) { blobs.answer(write(3u, 4u, 5u)) }
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { blobs.answer(seal(3u)) }
            try { assertFalse(stopped.isCompleted) } finally { durable.complete(Unit) }
            assertTrue(saving.await() is StoreReply.Durable)
            assertEquals(StoreReply.Sealed, stopped.await())
            assertEquals(StoreReply.Refused, blobs.answer(write(3u, 5u, 6u)))
            assertEquals("[4]", data.data.first()[key])
        }
    }

    @Test fun aLateReadOrSequenceCannotMoveTheWatermarkBack(): Unit = runBlocking {
        withTimeout(10_000) {
            val blobs = adapter(data)
            val gate = CompletableDeferred<Unit>()
            val delayed = async(start = CoroutineStart.UNDISPATCHED) { gate.await(); blobs.answer(read(1u)) }
            try {
                assertTrue(blobs.answer(read(1u)) is StoreReply.Missing)
                assertTrue(blobs.answer(write(1u, 5u)) is StoreReply.Durable)
            } finally { gate.complete(Unit) }
            assertEquals(StoreReply.Refused, delayed.await())
            assertTrue(blobs.answer(write(1u, 4u, 6u)) is StoreReply.Durable)
            assertEquals("[5]", data.data.first()[key])
            val stop = CompletableDeferred<Unit>()
            val first = async(start = CoroutineStart.UNDISPATCHED) { stop.await(); blobs.answer(read(2u)) }
            try { assertEquals(StoreReply.Sealed, blobs.answer(seal(2u))) } finally { stop.complete(Unit) }
            assertEquals(StoreReply.Refused, first.await())
            assertEquals(StoreReply.Refused, blobs.answer(write(1u, 7u)))
            assertTrue(blobs.answer(read(3u)) is StoreReply.Present)
            assertEquals(StoreReply.Refused, blobs.answer(StoreCall.Read(Block.TRANSFERS, 1u)))
            data.edit { it[key] = "[8]" }
            assertEquals(StoreReply.Conflict, blobs.answer(write(3u, 9u)))
            assertEquals("[8]", data.data.first()[key])
        }
    }

    @Test fun corruptPreferencesAreBackedUpBeforeTheResetIsPublished(): Unit = runBlocking {
        withTimeout(10_000) {
            val original = byteArrayOf(-1, -2, 0, 127)
            file.writeBytes(original)
            val blobs = adapter(data)
            assertEquals(StoreReply.TransferReset, blobs.answer(read(1u)))
            assertArrayEquals(original, tmp.root.resolve("transfer-recovery/moke_transfers.corrupt").readBytes())
            assertEquals(true, data.data.first()[reset])
            assertTrue(blobs.answer(write(1u, 1u)) is StoreReply.Durable)
            assertNull(data.data.first()[reset])
        }
    }

    @Test fun failedBackupAndWriteCannotClearTheOriginal(): Unit = runBlocking {
        withTimeout(10_000) {
            data.edit { it[key] = "[" }
            val controlled = Controlled(data)
            val blobs = adapter(controlled, null)
            val original = blobs.answer(read(1u)) as StoreReply.Present
            val backup = StoreCall.Transfers(1u, 1u, 0u, TransferBlock.Backup(original.version))
            assertEquals(StoreReply.Io, blobs.answer(backup))
            assertEquals(StoreReply.Refused, blobs.answer(write(1u, 1u)))
            assertEquals("[", data.data.first()[key])
            data.edit { it[reset] = true }
            assertEquals(StoreReply.TransferReset, blobs.answer(read(2u)))
            controlled.fail = true
            assertEquals(StoreReply.Io, blobs.answer(write(2u, 2u)))
            assertEquals(true, data.data.first()[reset])
            controlled.fail = false
            controlled.writing = { error("unavailable") }
            assertEquals(StoreReply.Refused, blobs.answer(write(2u, 3u)))
            assertEquals(true, data.data.first()[reset])
            controlled.writing = {}
            assertTrue(blobs.answer(write(2u, 4u)) is StoreReply.Durable)
            assertNull(data.data.first()[reset])
        }
    }

    @Test fun legacyRowsAndRecoveryUseTheQueueWriter(): Unit = runBlocking {
        withTimeout(20_000) {
            val current = """[{"remoteMtime":0,"remotePath":"/item","hostLabel":"name","destination":{"port":22,"host":"","username":""},"hostId":"host","actualTreeUri":"","localUri":"content://documents/item","error":"","done":12,"remoteGid":2,"createdAt":0,"total":35,"treeUri":"selected","remoteSize":35,"name":"item","sourceVerified":true,"remoteUid":0,"appendSupported":true,"id":"one","state":"FAILED","direction":"DOWNLOAD"}]"""
            val old = """[{"remoteMtime":0,"remotePath":"/item","hostLabel":"name","destination":{"port":22,"host":"","username":""},"hostId":"host","localUri":"content://documents/item","error":"","done":12,"remoteGid":2,"createdAt":0,"total":35,"treeUri":"","remoteSize":35,"name":"item","sourceVerified":false,"appendSupported":true,"id":"old","state":"FAILED","direction":"DOWNLOAD"}]"""
            // Captured from the previous Android writer, including both UInt boundaries.
            val android = """[{"id":"legacy","hostId":"host","hostLabel":"name","direction":"DOWNLOAD","remotePath":"\/item","name":"item","localUri":"","treeUri":"","total":-1,"done":0,"state":"FAILED","error":"","remoteSize":-1,"remoteMtime":-1,"sourceVerified":false,"remoteUid":0,"remoteGid":4294967295,"appendSupported":true,"createdAt":0}]"""
            val legacy = org.json.JSONArray(old).getJSONObject(0).apply {
                remove("sourceVerified")
                remove("appendSupported")
            }
            val host = app.kernelHost
            val previous = host.storeRequests
            host.storeRequests = app.transferFixture(data, file)
            val recovery = file.parentFile!!.resolve("transfer-recovery/moke_transfers.corrupt")
            suspend fun put(raw: String) {
                recovery.delete()
                data.edit { it[key] = raw }
            }
            suspend fun restore(raw: String, discarded: Int?, rewritten: String? = null): String {
                put(raw)
                val queue = KernelTransfers(app, {})
                try {
                    val ready = queue.storage.first {
                        it is TransferStorage.Ready && (discarded == 0 || it.savedSeq > 0)
                    } as TransferStorage.Ready
                    if (discarded == 0) {
                        assertNull(ready.recovery)
                        assertEquals(0L, ready.savedSeq)
                    } else {
                        assertEquals(discarded, checkNotNull(ready.recovery).discarded)
                    }
                    // Whatever is not taken over is kept, be it one row or all of them.
                    if (discarded == 0) assertFalse(recovery.exists())
                    else assertArrayEquals(raw.encodeToByteArray(), recovery.readBytes())
                    assertEquals(if (discarded == null) 0 else 1, queue.tasks.value.size)
                    val stored = checkNotNull(data.data.first()[key])
                    if (rewritten != null) assertEquals(rewritten, stored)
                    return stored
                } finally { withContext(NonCancellable) { withTimeout(5000) { queue.stop() } } }
            }
            try {
                restore(current.dropLast(1) + ",null]", 1, current)
                // A record that does not say whether its source was verified still does not.
                restore("[$legacy,null,{},$legacy]", 3, old.replace("\"sourceVerified\":false,", ""))
                restore("\uFEFF$current", 0, "\uFEFF$current")
                val row = current.drop(1).dropLast(1)
                restore("[$row,]", 1, current)
                restore("[ , $row, , ]", 3, current)
                val cleaned = restore(android.dropLast(1) + ",]", 1)
                val saved = org.json.JSONArray(cleaned).getJSONObject(0)
                assertTrue(saved.get("remoteUid") is Number && saved.get("remoteGid") is Number)
                assertEquals(0L, saved.getLong("remoteUid"))
                assertEquals(UInt.MAX_VALUE.toLong(), saved.getLong("remoteGid"))
                val quoted = org.json.JSONObject(row).apply {
                    put("remoteUid", "0")
                    put("remoteGid", "2")
                    put("createdAt", "17")
                    getJSONObject("destination").put("port", "22")
                }
                restore("[$quoted,null]", 1, current.replace("\"createdAt\":0", "\"createdAt\":17"))
                // One field in quotes does not cost the task its file any more.
                val lengths = org.json.JSONObject(row).apply { for (field in listOf("done", "total", "remoteSize", "remoteMtime")) put(field, getString(field)) }
                restore("[$lengths]", 0, "[$lengths]")
                restore("[$lengths,null]", 1, current)
                val invalid = org.json.JSONObject(row)
                invalid.getJSONObject("destination").put("jumpPort", 22).put("proxyPort", "bad")
                restore("[$invalid,$row]", 1, current)
                for (bad in listOf("[", "[] garbage", "\uFEFF[$row,] garbage")) restore(bad, null, "[]")
                // Nothing is written while the original cannot be kept.
                host.storeRequests = app.transferFixture(data, null)
                put("[$row,null]")
                val queue = KernelTransfers(app, {})
                try {
                    queue.storage.first { it is TransferStorage.ReadFailed }
                    assertTrue(queue.tasks.value.isEmpty())
                    assertEquals("[$row,null]", data.data.first()[key])
                } finally { withContext(NonCancellable) { withTimeout(5000) { queue.stop() } } }
            } finally { host.storeRequests = previous }
        }
    }
}
