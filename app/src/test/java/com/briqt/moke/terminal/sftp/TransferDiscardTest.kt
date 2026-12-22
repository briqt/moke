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
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TransferDiscard
import com.briqt.moke.core.uniffi.TransferItem
import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.core.uniffi.TransferQueue
import com.briqt.moke.core.uniffi.TransferStamp
import com.briqt.moke.core.uniffi.startTransfers
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [36], application = MokeApplication::class)
class TransferDiscardTest {
    /** Every entry is backed by [file]. The request after the first measurement runs [measured] first. */
    class Media : ContentProvider() {
        lateinit var file: File
        var measured: () -> Unit = {}
        val deletions = AtomicInteger()
        private val opened = AtomicInteger()

        private fun step() { if (opened.compareAndSet(1, 2)) measured() }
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
            opened.incrementAndGet()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            step()
            return deletions.incrementAndGet()
        }
    }

    @get:Rule val tmp = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val media = Robolectric.buildContentProvider(Media::class.java).create(MediaStore.AUTHORITY).get()

    @Before fun partialFile() { media.file = tmp.newFile().apply { writeBytes(ByteArray(2)) } }
    @After fun finish() = finishTerminalApplication()

    /** A queue with its own checkpoint, whose [failed] rows each recorded 2 of 4 bytes. */
    private fun withQueue(failed: List<String>, block: suspend (TransferQueue) -> Unit): Unit = runBlocking {
        val kernel = app.kernelHost
        val store = SupervisorJob()
        val file = tmp.root.resolve("queue.preferences_pb")
        val requests = kernel.storeRequests
        kernel.storeRequests = app.transferFixture(
            PreferenceDataStoreFactory.create(scope = CoroutineScope(store + Dispatchers.IO)) { file }, file,
        )
        val strings = TransferMessages(app)
        val documents = TransferDocuments(app.contentResolver, strings) { error("Unexpected tree") }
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
                ).row(), null)
            }
            withTimeout(10_000) { queue.enqueue(rows, stale) }
            block(queue)
        } finally {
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
    fun aFileFinishedAfterItWasMeasuredIsKept() = withQueue(listOf("one")) { queue ->
        media.measured = { media.file.writeBytes(ByteArray(4)) }
        assertEquals(TransferDiscard.KEPT, withTimeout(20_000) { queue.discard("one") })
        assertEquals(0, media.deletions.get())
        assertTrue(queue.snapshot()!!.rows.isEmpty())
    }

    @Test(timeout = 60_000)
    fun aRequestPastItsDeadlineDeletesNothingEvenBeforeTheInterruptArrives() = withQueue(listOf("one")) { queue ->
        // Only the host's clock moves, so the kernel sends no interrupt.
        media.measured = { ShadowSystemClock.advanceBy(Duration.ofDays(1)) }
        assertEquals(TransferDiscard.FAILED, withTimeout(20_000) { queue.discard("one") })
        assertEquals(0, media.deletions.get())
        assertEquals(TransferLeftover.OWNED, queue.snapshot()!!.leftovers["one"])
    }
}
