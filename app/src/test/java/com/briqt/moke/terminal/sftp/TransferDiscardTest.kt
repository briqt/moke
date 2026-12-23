package com.briqt.moke.terminal.sftp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.FileVersion
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TransferDiscard
import com.briqt.moke.core.uniffi.TransferItem
import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.core.uniffi.TransferQueue
import com.briqt.moke.core.uniffi.TransferStamp
import com.briqt.moke.core.uniffi.startTransfers
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Deletions through the real kernel and host, against a media provider the test controls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class TransferDiscardTest {
    /** Every entry is backed by [file]. The request after the first measurement runs [measured] first. */
    class Media : ContentProvider() {
        lateinit var file: File
        var measured: () -> Unit = {}
        /** Holds every measurement or every deletion until [gate] opens. */
        @Volatile var holds: String? = null
        @Volatile var gate = CountDownLatch(0)
        val entered = Semaphore(0)
        val deletions = AtomicInteger()
        /** When [file] last changed. */
        @Volatile var modified = 7L
        private val opened = AtomicInteger()

        private fun step() { if (opened.compareAndSet(1, 2)) measured() }
        fun again() = opened.set(0)
        private fun hold(stage: String) {
            if (holds != stage) return
            entered.release()
            check(gate.await(60, TimeUnit.SECONDS))
        }
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?,
        ) = MatrixCursor(arrayOf(MediaStore.MediaColumns._ID)).apply {
            step()
            if (deletions.get() == 0) addRow(arrayOf(1))
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            hold("measurement")
            opened.incrementAndGet()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            step()
            hold("deletion")
            return deletions.incrementAndGet()
        }
    }

    @get:Rule val tmp = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val media = Robolectric.buildContentProvider(Media::class.java).create(MediaStore.AUTHORITY).get()

    @Before fun partialFile() { media.file = tmp.newFile().apply { writeBytes(ByteArray(2)) } }
    @After fun finish() = finishTerminalApplication()

    /** A queue with its own checkpoint, whose [failed] rows each left 2 of 4 bytes. */
    private fun withQueue(failed: List<String>, block: suspend CoroutineScope.(TransferQueue) -> Unit): Unit = runBlocking {
        val kernel = app.kernelHost
        val store = SupervisorJob()
        val file = tmp.root.resolve("queue.preferences_pb")
        val requests = kernel.storeRequests
        kernel.storeRequests = app.transferFixture(
            PreferenceDataStoreFactory.create(scope = CoroutineScope(store + Dispatchers.IO)) { file }, file,
        )
        val strings = TransferMessages(app)
        val documents = TransferDocuments(app.contentResolver, strings, { media.modified }) { error("Unexpected tree") }
        val (root, queue) = kernel.submit(TransferOwner(TransferHost(app, documents, strings, null))) { _, op ->
            op to startTransfers(op, TransferDocuments.systemDownloads())
        }
        try {
            // A stamp from another binding fails the rows at admission, before any attempt.
            val stale = TransferStamp(OperationId(root.instance, root.serial + 1000u), "network", 0u)
            val rows = failed.mapIndexed { index, id ->
                TransferItem(testRow(id).copy(
                    localUri = "${TransferDocuments.systemDownloads()}${index + 1}", actualTreeUri = "",
                    done = 2, total = 4, remoteSize = 4,
                ).row(server = anyServer).apply { left = FileVersion(2u, 7) }, null)
            }
            withTimeout(10_000) { queue.enqueue(rows, stale) }
            block(queue)
        } finally {
            media.gate.countDown()
            try {
                withTimeout(10_000) { queue.stop() }
            } finally {
                kernel.forget(root)
                queue.close()
                kernel.storeRequests = requests
                withTimeout(10_000) { store.cancelAndJoin() }
            }
        }
    }

    @Test(timeout = 60_000)
    fun aFileWrittenToAfterItWasMeasuredIsKept() = withQueue(listOf("one", "two", "three")) { queue ->
        suspend fun discard(id: String, outcome: TransferDiscard) {
            assertEquals(outcome, withTimeout(20_000) { queue.discard(id) })
            assertTrue(queue.snapshot()!!.rows.none { it.id == id })
        }
        // It got longer, or only something else.
        media.measured = { media.file.writeBytes(ByteArray(4)) }
        discard("one", TransferDiscard.KEPT)
        media.again()
        media.file.writeBytes(ByteArray(2))
        media.measured = { media.modified++ }
        discard("two", TransferDiscard.KEPT)
        assertEquals(0, media.deletions.get())
        media.modified = 7
        discard("three", TransferDiscard.DELETED)
        assertEquals(1, media.deletions.get())
    }

    @Test(timeout = 60_000)
    fun aRequestPastItsDeadlineDeletesNothingEvenBeforeTheInterruptArrives() = withQueue(listOf("one")) { queue ->
        // Only the host's clock moves, so the kernel sends no interrupt.
        media.measured = { ShadowSystemClock.advanceBy(Duration.ofDays(1)) }
        assertEquals(TransferDiscard.FAILED, withTimeout(20_000) { queue.discard("one") })
        assertEquals(0, media.deletions.get())
        assertEquals(TransferLeftover.OWNED, queue.snapshot()!!.leftovers["one"])
    }

    @Test(timeout = 90_000)
    fun aQueueStopsWhileTheProviderHoldsFourMeasurements() = stopsWhileHeld("measurement")

    @Test(timeout = 90_000)
    fun aQueueStopsWhileTheProviderHoldsFourDeletions() = stopsWhileHeld("deletion")

    private fun stopsWhileHeld(stage: String) {
        val ids = List(4) { "held $it" }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 20_000
            val host = Host(host = "127.0.0.1", port = server.localPort, username = "u", password = "p")
            withQueue(ids) { queue ->
                assertTrue(app.kernelStores.putHost(host, false) is Saved)
                val row = testRow("running").copy(
                    hostId = host.id, localUri = "", done = 0, state = TransferState.QUEUED,
                    destination = UploadDestination.from(host.summary(), null, null),
                ).row(server = anyServer)
                queue.enqueue(listOf(TransferItem(row, null)), app.fileRoute(host.id).stamp)
                // The attempt waits for a greeting that never comes, so stopping has to drain it.
                val peer = runInterruptible(Dispatchers.IO) { server.accept() }
                assertEquals(CheckpointState.RUNNING, queue.snapshot()!!.rows.single { it.id == "running" }.state)
                media.gate = CountDownLatch(1)
                media.holds = stage
                val held = ids.map { id -> async { queue.discard(id) } }
                try {
                    assertTrue(runInterruptible(Dispatchers.IO) { media.entered.tryAcquire(ids.size, 20, TimeUnit.SECONDS) })
                    withTimeout(20_000) { queue.stop() }
                } finally {
                    media.gate.countDown()
                    peer.close()
                }
                withTimeout(20_000) { held.awaitAll() }
            }
        }
    }
}
