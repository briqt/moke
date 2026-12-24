package com.briqt.moke.terminal.sftp

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.FileVersion
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TransferCall
import com.briqt.moke.core.uniffi.TransferDiscard
import com.briqt.moke.core.uniffi.TransferItem
import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.core.uniffi.TransferStamp
import com.briqt.moke.core.uniffi.startTransfers
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.KernelOwner
import com.briqt.moke.ui.FilesConfig
import com.briqt.moke.ui.FilesController
import com.briqt.moke.ui.FilesWork
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** File pages against the real kernel, without a server: a first job admits the root and then fails to dial. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class KernelFilesLifecycleTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val host = Host(id = "offline", host = "127.0.0.1", port = 1, username = "u", password = "p").summary()
    private val pages = mutableListOf<KernelFiles>()

    @After fun finish() {
        runBlocking { retire(*pages.toTypedArray()) }
        finishTerminalApplication()
    }

    @Test(timeout = 30_000)
    fun oneBatchAdmitsOnlyOneDownloadPerSourceAndDirectory(): Unit = runBlocking {
        // A single admission keeps the worker from completing a row between requests.
        val kernel = app.kernelHost
        val (root, queue) = kernel.submit(KernelOwner()) { _, op -> op to startTransfers(op, "") }
        try {
            val row = testRow("first").copy(localUri = "", done = 0, state = TransferState.QUEUED).row(server = anyServer)
            val rows = listOf(row, row.copy(id = "duplicate"), row.copy(id = "other", tree = "other"))
            withTimeout(10_000) {
                queue.enqueue(rows.map { TransferItem(it, null) }, null)
                assertEquals(listOf("first", "other"), queue.snapshot()!!.rows.map { it.id })
            }
        } finally {
            try {
                withTimeout(10_000) { queue.stop() }
            } finally {
                kernel.forget(root)
                queue.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun aFailedDownloadLosesItsOwnEntryOnlyAsTheTaskLeftIt(): Unit = runBlocking {
        val kernel = app.kernelHost
        val strings = TransferMessages(app)
        val documents = TransferDocuments(app.contentResolver, strings) { error("Unexpected tree") }
        val transfers = TransferHost(app, documents, strings, null)
        val (root, queue) = kernel.submit(TransferOwner(transfers)) { _, op ->
            op to startTransfers(op, TransferDocuments.systemDownloads())
        }
        try {
            // Both tasks left 2 of 4 bytes. One file has other ones by now.
            val (partial, changed) = listOf("partial" to 2, "changed" to 3).map { (name, length) ->
                documents.createTarget(name, null).uri.also { uri ->
                    assertTrue(uri.toString().startsWith(TransferDocuments.systemDownloads()))
                    checkNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(ByteArray(length)) }
                }
            }
            val left = documents.measure(partial.toString()) as HostAnswer.Stat
            val rows = listOf("partial" to partial, "changed" to changed).map { (id, uri) ->
                val row = testRow(id).copy(localUri = uri.toString(), actualTreeUri = "", done = 2, total = 4, remoteSize = 4).row(server = anyServer)
                TransferItem(row.copy(left = FileVersion(checkNotNull(left.length), checkNotNull(left.modified))), null)
            }
            // A stamp from another binding fails the rows at admission, before any attempt.
            val stale = TransferStamp(OperationId(root.instance, root.serial + 1000u), "network", 0u)
            withTimeout(10_000) {
                queue.enqueue(rows, stale)
                assertEquals(setOf(TransferLeftover.OWNED), queue.snapshot()!!.leftovers.values.toSet())
                // A withdrawn request deletes nothing.
                assertEquals(HostAnswer.Failed, transfers.answer(TransferCall.Discard(partial.toString(), 2u, checkNotNull(left.modified)), { false }) {})
                // The provider chose another name than the one asked for.
                assertEquals("partial.bin", documents.displayName(partial))
                assertEquals(TransferDiscard.DELETED, queue.discard("partial"))
                assertEquals(TransferDiscard.KEPT, queue.discard("changed"))
                assertTrue(queue.snapshot()!!.rows.isEmpty())
            }
            assertEquals(0, app.contentResolver.query(partial, null, null, null, null)?.use { it.count })
            assertEquals(null, documents.displayName(partial))
            assertEquals(3, app.contentResolver.openInputStream(changed)?.use { it.readBytes().size })
        } finally {
            try {
                withTimeout(10_000) { queue.stop() }
            } finally {
                kernel.forget(root)
                queue.close()
            }
        }
    }

    private fun page() = KernelFiles(host, null, app).also { pages += it }

    /** Whether the page's root was admitted: a full quota refuses it before any dial. */
    private suspend fun admits(page: KernelFiles): Boolean {
        val failure = runCatching { page.ensureConnected() }.exceptionOrNull()
        return failure?.message != app.localized(R.string.sftp_operation_failed)
    }

    private suspend fun retire(vararg retired: KernelFiles) = withTimeout(20_000) {
        retired.forEach { it.close() }
        retired.forEach { it.retired.await() }
    }

    @Test(timeout = 60_000)
    fun aPageRefusedForAFullQuotaIsAdmittedOnceASeatFrees(): Unit = runBlocking {
        val full = List(4) { page() }
        full.forEach { assertTrue(admits(it)) }
        val waiting = page()
        assertFalse(admits(waiting))
        retire(full[0])
        // The same page tries again with an attempt of its own, which no earlier refusal retired.
        assertTrue(admits(waiting))
        assertFalse(waiting.authenticationOwner.isCancelled)
    }

    @Test(timeout = 60_000)
    fun aControllerWhoseScopeIsGoneStillGivesAnIdlePageBack(): Unit = runBlocking {
        val idle = page()
        assertTrue(admits(idle))
        controller(idle).close()
        withTimeout(20_000) { idle.retired.await() }
        // Its root is gone: the whole quota is free again.
        val next = List(4) { page() }
        next.forEach { assertTrue(admits(it)) }
        assertEquals(5, pages.size)
    }

    private fun controller(page: KernelFiles, scope: CoroutineScope = CoroutineScope(Job().apply { cancel() })): FilesController {
        val controller = FilesController(app, scope)
        val field = FilesController::class.java.getDeclaredField("work").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(controller) as FilesWork<KernelFiles>).attach(page)
        return controller
    }

    @Test(timeout = 60_000)
    fun recoveryWaitsPastWorkReclamationAndCanRetryAfterTimeout(): Unit = runBlocking {
        val checked = CompletableDeferred<String>()
        val done = CompletableDeferred<Unit>()
        val page = KernelFiles(host, null, app, dialsDrained = { root ->
            if (checked.complete(root)) false else {
                withTimeout(10_000) { done.await() }
                true
            }
        }).also { pages += it }
        assertTrue(admits(page))
        val controller = controller(page)
        try {
            val recovering = async(start = CoroutineStart.UNDISPATCHED) { controller.pauseForRecovery() }
            val root = withTimeout(5_000) { checked.await() }
            assertEquals(page.authentication.fileRoot, root)
            assertTrue(app.kernelHost.idle)
            assertFalse(recovering.isCompleted)
            // A caller that times out cannot enter login or lose the pending page.
            assertFalse(controller.pauseForRecovery(50))
            assertFalse(page.retired.isCompleted)
            done.complete(Unit)
            assertTrue(withTimeout(5_000) { recovering.await() })
            assertTrue(controller.pauseForRecovery())
        } finally {
            done.complete(Unit)
            controller.close()
        }
    }

    @Test(timeout = 60_000)
    @Config(shadows = [PreviewTestStorage::class])
    fun recoveryAfterRefreshWaitsForTheReplacedRootOnItsNetworkOnly(): Unit = runBlocking {
        // A page on a network opens for stored records only.
        val saved = NetworkEntry(name = "files")
        val stored = Host(host = "127.0.0.1", port = 1, username = "u", networkId = saved.id)
        app.maintenance?.join()
        assertTrue(app.kernelStores.putNetwork(saved, false) is Saved)
        assertTrue(app.kernelStores.putHost(stored, false) is Saved)
        val network = saved.summary()
        val target = stored.summary()
        val checking = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val first = KernelFiles(target, null, app, network, dialsDrained = {
            checking.complete(Unit)
            withTimeout(15_000) { done.await() }
            true
        }).also { pages += it }
        assertTrue(admits(first))
        val controller = controller(first)
        try {
            // The replacement has no lease. Its listing cannot start in the cancelled page scope.
            controller.retry(FilesConfig(target, null, network))
            withTimeout(5_000) { checking.await() }
            assertFalse(controller.pauseForRecovery(500))
            assertFalse(first.retired.isCompleted)

            // Another network can recover without waiting for this one.
            val other = NetworkEntry().summary()
            controller.resume(FilesConfig(target.copy(networkId = other.id), null, other))
            assertTrue(controller.pauseForRecovery(2_000))

            // A refused binding has no attached page but still needs the old network for login.
            controller.retry(FilesConfig(target, null, null, "expired", NetworkRecovery(RecoveryKind.LOGIN_NETWORK, network)))
            assertFalse(controller.pauseForRecovery(500))
            val retry = async(start = CoroutineStart.UNDISPATCHED) { controller.pauseForRecovery() }
            assertFalse(retry.isCompleted)
            done.complete(Unit)
            assertTrue(withTimeout(5_000) { retry.await() })
        } finally {
            done.complete(Unit)
            controller.close()
        }
    }

    @Test(timeout = 60_000)
    fun aFailedRetirementBlocksRecoveryUntilTheSameRootIsCheckedAgain(): Unit = runBlocking {
        val checks = mutableListOf<String>()
        val page = KernelFiles(host, null, app, dialsDrained = { root ->
            checks.add(root)
            if (checks.size == 1) throw java.io.IOException("cleanup failed")
            true
        }).also { pages += it }
        assertTrue(admits(page))
        val controller = controller(page)
        try {
            page.authentication.cleanupFailed.set(true)
            assertFalse(controller.pauseForRecovery())
            assertTrue(checks.isEmpty())
            assertFalse(controller.pauseForRecovery())
            assertFalse(page.retired.await())
            assertTrue(controller.pauseForRecovery())
            assertTrue(page.retired.await())
            assertEquals(listOf(page.authentication.fileRoot, page.authentication.fileRoot), checks)
        } finally {
            controller.close()
        }
    }

    @Test(timeout = 30_000)
    fun aSuccessfulRetryAfterTheRecoveryTimeoutReleasesThePage(): Unit = runBlocking {
        val done = CompletableDeferred<Unit>()
        var first = true
        val page = KernelFiles(host, null, app, dialsDrained = {
            if (first) {
                first = false
                throw java.io.IOException("first close failed")
            }
            withTimeout(10_000) { done.await() }
            true
        }).also { pages += it }
        assertTrue(admits(page))
        val controller = controller(page, this)
        val field = FilesController::class.java.getDeclaredField("pendingRecovery").apply { isAccessible = true }
        val pending = field.get(controller) as Set<*>
        try {
            assertFalse(controller.pauseForRecovery())
            assertFalse(controller.pauseForRecovery(200))
            assertEquals(1, pending.size)
            done.complete(Unit)
            withTimeout(5_000) {
                assertTrue(page.retired.await())
                while (pending.isNotEmpty()) kotlinx.coroutines.yield()
            }
        } finally {
            done.complete(Unit)
            controller.close()
        }
    }

    @Test(timeout = 60_000)
    fun concurrentCloseUsesOneRetirementEvenDuringPromptCancellation(): Unit = runBlocking {
        val page = page()
        assertTrue(admits(page))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        page.authenticationOwner.onCancel {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val first = async(Dispatchers.IO) { page.close() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val result = page.retired
            page.close()
            assertSame(result, page.retired)
            assertFalse(result.isCompleted)
        } finally {
            release.countDown()
        }
        withTimeout(10_000) {
            first.await()
            assertTrue(page.retired.await())
        }
    }
}
