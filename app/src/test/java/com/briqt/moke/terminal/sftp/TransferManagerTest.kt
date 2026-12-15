package com.briqt.moke.terminal.sftp

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.briqt.moke.data.summary
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.ui.TransferBarVisitState
import com.briqt.moke.ui.selectTransferBarTask
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferManagerTest {

    private val host = Host(id = "h1", label = "prod", host = "server.example", port = 22, username = "user")
    private val okRoute = Route.Ok(host.summary(), null, null)

    private class MemoryStore : TransferManager.BackingStore {
        val saves = Collections.synchronizedList(mutableListOf<List<TransferTask>>())
        override suspend fun load() = LoadedTransfers(emptyList())
        override suspend fun save(list: List<TransferTask>) {
            saves.add(list)
        }
    }

    private object TestStrings : TransferManager.Strings {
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

    @Test fun rejectedRouteCannotCreateOrStartATransfer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val invalid = com.briqt.moke.data.NetworkEntry(kind = com.briqt.moke.data.NetworkKind.TAILSCALE,
                controlUrl = "https://control.example/?private").summary()
            val manager = TransferManager(null, scope, MemoryStore(), { Route.InvalidNetwork(invalid) }, TestStrings)
            val expected = EnqueueResult.Refused(Route.InvalidNetwork(invalid))
            val old = UploadDestination.from(host.summary(), null, null)
            val item = RemoteEntry("file", "/file", false, false, 1L, 0L, "")
            assertEquals(expected, manager.enqueueDownload(host.summary(), item, null, old))
            assertEquals(expected, manager.enqueueUpload(host.summary(), emptyList(), "/", emptyList(), old))
            assertTrue(manager.tasks.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelledNativeCallPreservesLastAcknowledgedOffsetAndDoesNotStopTheQueue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = TransferManager(
                appContext = null,
                scope = scope,
                backingStore = MemoryStore(),
                routeResolver = { okRoute },
                strings = TestStrings,
                customExecutor = { task, _, _, callbacks ->
                    if (task.id == "first") {
                        callbacks.reportProgress(524_288L)
                        callbacks.reportProgress(589_824L)
                        throw CancellationException("connection closed")
                    }
                    task.total to null
                },
            )
            val first = TransferTask(
                id = "first", hostId = host.id, hostLabel = host.displayName,
                direction = TransferDirection.UPLOAD, remotePath = "/a", name = "a", total = 1_000_000L,
            )
            val second = first.copy(id = "second", remotePath = "/b", name = "b")
            manager.enqueueTasksForTest(listOf(first, second), UploadDestination.from(host.summary(), null, null))
            val failed = withTimeout(2_000) {
                manager.tasks.first { it.lastOrNull()?.state == TransferState.DONE }.first()
            }
            assertEquals(TransferState.FAILED, failed.state)
            assertEquals(589_824L, failed.done)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `interruptActive pauses running upload and download preserving exact done offset and upload resume permission`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = MemoryStore()
            val enteredRunning = CompletableDeferred<Unit>()
            val resourceAborted = CountDownLatch(1)
            val attemptCount = AtomicInteger(0)

            val manager = TransferManager(
                appContext = null,
                scope = scope,
                backingStore = store,
                routeResolver = { okRoute },
                strings = TestStrings,
                customExecutor = { task, _, _, callbacks ->
                    val runNumber = attemptCount.incrementAndGet()
                    if (runNumber == 1) {
                        val closed = AtomicBoolean(false)
                        val fakeSession = AutoCloseable {
                            if (closed.compareAndSet(false, true)) {
                                resourceAborted.countDown()
                            }
                        }
                        callbacks.attachCloseable(fakeSession) { it.close() }
                        callbacks.reportProgress(65_536L)
                        enteredRunning.complete(Unit)
                        assertTrue("Active session must be aborted promptly", resourceAborted.await(2, TimeUnit.SECONDS))
                        assertTrue(callbacks.isAborted)
                        90_000L to null
                    } else {
                        // Second attempt (after retry) must inherit preserved done=65536 and upload permission.
                        assertEquals(65_536L, task.done)
                        task.total to null
                    }
                },
            )

            val uploadTask = TransferTask(
                id = "up-1",
                hostId = host.id,
                hostLabel = host.displayName,
                direction = TransferDirection.UPLOAD,
                remotePath = "/srv/archive.tar",
                name = "archive.tar",
                total = 262_144L,
                done = 0L,
            )
            manager.enqueueTasksForTest(
                listOf(uploadTask),
                uploadDestination = UploadDestination.from(host.summary(), null, null),
            )

            withTimeout(2_000) { enteredRunning.await() }
            manager.interruptActive()

            assertTrue("Session closeable must be aborted by interruptActive()", resourceAborted.await(2, TimeUnit.SECONDS))
            val interrupted = withTimeout(2_000) {
                manager.tasks.first { list ->
                    list.singleOrNull()?.let { it.state == TransferState.FAILED && it.done == 65_536L } == true
                }.single()
            }
            assertEquals("interrupted", interrupted.error)

            // Retry must keep upload destination permission and complete cleanly from offset 65536.
            manager.retry(uploadTask.id)
            val finished = withTimeout(2_000) {
                manager.tasks.first { list -> list.singleOrNull()?.state == TransferState.DONE }.single()
            }
            assertEquals(262_144L, finished.done)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `interruptActive while QUEUED task is resolving route prevents resurrection to RUNNING`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val inRouteLookup = CompletableDeferred<Unit>()
            val releaseRouteLookup = CompletableDeferred<Unit>()
            val executorCalled = AtomicBoolean(false)

            val manager = TransferManager(
                appContext = null,
                scope = scope,
                backingStore = MemoryStore(),
                routeResolver = {
                    inRouteLookup.complete(Unit)
                    releaseRouteLookup.await()
                    okRoute
                },
                strings = TestStrings,
                customExecutor = { row, _, _, _ ->
                    if (row.id == "dl-queued") executorCalled.set(true)
                    100L to null
                },
            )

            val task = TransferTask(
                id = "dl-queued",
                hostId = host.id,
                hostLabel = host.displayName,
                direction = TransferDirection.DOWNLOAD,
                destination = UploadDestination.from(host.summary(), null, null),
                remotePath = "/srv/data.bin",
                name = "data.bin",
                total = 100L,
            )
            manager.enqueueTasksForTest(listOf(task))

            withTimeout(2_000) { inRouteLookup.await() }
            manager.interruptActive()
            assertEquals(TransferState.FAILED, manager.tasks.value.single().state)
            assertEquals("interrupted", manager.tasks.value.single().error)

            // Unblock route resolution: runOne must NOT resurrect the interrupted task to RUNNING or run executor.
            releaseRouteLookup.complete(Unit)
            manager.enqueueTasksForTest(listOf(task.copy(id = "barrier")))
            val after = withTimeout(3_000) { manager.tasks.first { it.last().finished }.first() }
            assertEquals(TransferState.FAILED, after.state)
            assertEquals("interrupted", after.error)
            assertTrue("Interrupted QUEUED task must never enter executor", !executorCalled.get())
        } finally {
            scope.cancel()
        }
    }

    @Test fun cancellationWinsBeforeCloseAndLateResultsCannotConsumePermission() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val lateClosed = AtomicInteger()
        val runs = AtomicInteger()
        val event = CompletableDeferred<UploadCompletion>()
        try {
            val manager = TransferManager(null, scope, MemoryStore(), { okRoute }, TestStrings) { task, _, allowed, cb ->
                if (runs.incrementAndGet() == 1) {
                    check(allowed)
                    cb.attachCloseable(AutoCloseable {
                        closing.complete(Unit)
                        release.await(5, TimeUnit.SECONDS)
                    }) { it.close() }
                    cb.reportProgress(10)
                    cb.reportProgress(11)
                    entered.complete(Unit)
                    closing.await()
                    cb.attachCloseable(AutoCloseable { lateClosed.incrementAndGet() }) { it.close() }
                    cb.reportProgress(99)
                } else {
                    check(!allowed && task.done == 11L)
                }
                100L to null
            }
            val collect = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                manager.uploadCompletions.collect { event.complete(it) }
            }
            val task = checkpoint().copy(direction = TransferDirection.UPLOAD, state = TransferState.QUEUED, done = 0)
            manager.enqueueTasksForTest(listOf(task), task.destination, true)
            withTimeout(3_000) { entered.await() }
            manager.cancel(task.id)
            val cancelled = manager.tasks.value.single()
            assertEquals(TransferState.CANCELLED, cancelled.state)
            assertEquals(11, cancelled.done)
            withTimeout(3_000) { closing.await() }
            manager.retry(task.id)
            withTimeout(3_000) { event.await() }
            manager.cancel(task.id)
            assertEquals(2, runs.get())
            assertEquals(1, lateClosed.get())
            assertEquals(TransferState.DONE, manager.tasks.value.single().state)
            collect.cancel()
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `TransferStore filter and TransferManager init discard finished cancelled and dead uploads while keeping resumable downloads`() = runBlocking {
        val dlActive = TransferTask(
            id = "dl-active",
            hostId = "h1",
            hostLabel = "prod",
            direction = TransferDirection.DOWNLOAD,
            remotePath = "/srv/a.tar.gz",
            name = "a.tar.gz",
            localUri = "content://downloads/1",
            total = 1_000_000L,
            done = 512_000L,
            remoteSize = 1_000_000L,
            remoteMtime = 1_700_000_000L,
            state = TransferState.RUNNING,
        )
        val dlFailed = dlActive.copy(id = "dl-failed", state = TransferState.FAILED, error = "timeout", done = 256_000L)
        val dlDone = dlActive.copy(id = "dl-done", state = TransferState.DONE, done = 1_000_000L)
        val dlCancelled = dlActive.copy(id = "dl-cancelled", state = TransferState.CANCELLED)
        val upActive = dlActive.copy(id = "up-active", direction = TransferDirection.UPLOAD, state = TransferState.RUNNING)
        val upFailed = dlActive.copy(id = "up-failed", direction = TransferDirection.UPLOAD, state = TransferState.FAILED)
        val upDone = dlActive.copy(id = "up-done", direction = TransferDirection.UPLOAD, state = TransferState.DONE)

        val all = listOf(dlActive, dlFailed, dlDone, dlCancelled, upActive, upFailed, upDone)
        val persisted = filterPersistableTransfers(all)
        assertEquals(listOf("dl-active", "dl-failed"), persisted.map { it.id })

        val savedSnapshots = CompletableDeferred<List<TransferTask>>()
        val legacyStore = object : TransferManager.BackingStore {
            override suspend fun load() = LoadedTransfers(all)
            override suspend fun save(list: List<TransferTask>) {
                savedSnapshots.complete(filterPersistableTransfers(list))
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = TransferManager(
                appContext = null,
                scope = scope,
                backingStore = legacyStore,
                routeResolver = { okRoute },
                strings = TestStrings,
                customExecutor = { task, _, _, _ -> task.total to null },
            )
            val restored = withTimeout(2_000) {
                manager.tasks.first { it.size == 2 }
            }
            assertEquals(listOf("dl-active", "dl-failed"), restored.map { it.id })
            assertEquals(TransferState.FAILED, restored[0].state)
            assertEquals("interrupted", restored[0].error)
            assertEquals(512_000L, restored[0].done)
            assertEquals(TransferState.FAILED, restored[1].state)
            assertEquals("timeout", restored[1].error)
            assertEquals(256_000L, restored[1].done)

            // Legacy clutter must also trigger an immediate cleaned persist.
            assertEquals(listOf("dl-active", "dl-failed"), withTimeout(2_000) { savedSnapshots.await() }.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `TransferBar eligibility hides stale DONE cancelled and foreign FAILED while showing active same-host FAILED and fresh DONE`() {
        fun task(id: String, hostId: String, state: TransferState, createdAt: Long): TransferTask = TransferTask(
            id = id,
            hostId = hostId,
            hostLabel = hostId,
            direction = TransferDirection.DOWNLOAD,
            remotePath = "/srv/$id",
            name = id,
            state = state,
            createdAt = createdAt,
        )

        val staleDone = task("stale-done", "h1", TransferState.DONE, 10L)
        val cancelled = task("cancelled", "h1", TransferState.CANCELLED, 20L)
        val foreignFailed = task("foreign-failed", "h2", TransferState.FAILED, 30L)

        // Re-entering FilesScreen on h1 with stale DONE, CANCELLED, and foreign-host FAILED shows nothing.
        assertNull(
            selectTransferBarTask(
                tasks = listOf(staleDone, cancelled, foreignFailed),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = emptySet(),
            )
        )

        // Same-host FAILED is shown on h1, hidden on h2, and hidden when dismissed.
        val sameHostFailed = task("same-failed", "h1", TransferState.FAILED, 40L)
        assertEquals(
            "same-failed",
            selectTransferBarTask(
                tasks = listOf(staleDone, foreignFailed, sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        assertNull(
            selectTransferBarTask(
                tasks = listOf(sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = setOf("same-failed"),
            )
        )

        // Fresh DONE (finished during this visit) shows while in recentDoneVisibleIds, then disappears after 3s expiry.
        val freshDone = task("fresh-done", "h1", TransferState.DONE, 50L)
        assertEquals(
            "fresh-done",
            selectTransferBarTask(
                tasks = listOf(staleDone, freshDone),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        assertNull(
            selectTransferBarTask(
                tasks = listOf(staleDone, freshDone),
                currentHostId = "h1",
                initialDoneIds = setOf("stale-done"),
                recentDoneVisibleIds = emptySet(), // 3s timer expired
                dismissedBarIds = emptySet(),
            )
        )

        // Active RUNNING / QUEUED tasks take priority over everything.
        val running = task("running-now", "h2", TransferState.RUNNING, 60L)
        assertEquals(
            "running-now",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed, freshDone, running),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Newer freshDone (createdAt >= hostFailed.createdAt) shows during 3s window, then falls back to hostFailed.
        assertEquals(
            "fresh-done",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed, freshDone),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        assertEquals(
            "same-failed",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed, freshDone),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = emptySet(), // 3s receipt expired -> falls back to older hostFailed
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Newer hostFailed (createdAt > freshDone.createdAt) wins over older freshDone.
        val newerFailed = task("newer-failed", "h1", TransferState.FAILED, 70L)
        assertEquals(
            "newer-failed",
            selectTransferBarTask(
                tasks = listOf(freshDone, newerFailed),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("fresh-done"),
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Ties in createdAt break in favor of the later list element.
        val tieFailEarly = task("tie-fail-1", "h1", TransferState.FAILED, 100L)
        val tieFailLate = task("tie-fail-2", "h1", TransferState.FAILED, 100L)
        assertEquals(
            "tie-fail-2",
            selectTransferBarTask(
                tasks = listOf(tieFailEarly, tieFailLate),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = emptySet(),
            )?.id,
        )
        val tieDoneEarly = task("tie-done-1", "h1", TransferState.DONE, 100L)
        val tieDoneLate = task("tie-done-2", "h1", TransferState.DONE, 100L)
        assertEquals(
            "tie-done-2",
            selectTransferBarTask(
                tasks = listOf(tieFailEarly, tieDoneEarly, tieDoneLate),
                currentHostId = "h1",
                initialDoneIds = emptySet(),
                recentDoneVisibleIds = setOf("tie-done-1", "tie-done-2"),
                dismissedBarIds = emptySet(),
            )?.id,
        )

        // Hoisted TransferBarVisitState keeps dismissals across Files <-> FileViewer and clears synchronously on resume.
        val visit = TransferBarVisitState(initialDoneIds = setOf("stale-done"))
        visit.dismiss(listOf("same-failed"))
        assertNull(
            selectTransferBarTask(
                tasks = listOf(sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = visit.initialDoneIds,
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = visit.dismissedBarIds,
            )
        )
        visit.clearDismissedAndExpired("same-failed")
        assertEquals(
            "same-failed",
            selectTransferBarTask(
                tasks = listOf(sameHostFailed),
                currentHostId = "h1",
                initialDoneIds = visit.initialDoneIds,
                recentDoneVisibleIds = emptySet(),
                dismissedBarIds = visit.dismissedBarIds,
            )?.id,
        )
    }

    @Test fun uploadRequiresCurrentPermissionAndExplicitReplacement() = runBlocking {
        val destination = UploadDestination.from(okRoute.host, null, null)
        val changed = UploadDestination.from(okRoute.host.copy(port = 23), null, null)
        for ((permission, overwrite, expected) in listOf(
            Triple(null, false, "unverified"),
            Triple(changed, true, "changed"),
            Triple(destination, false, "overwrite"),
            Triple(destination, true, ""),
        )) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val calls = AtomicInteger()
                val writes = AtomicInteger()
                val manager = TransferManager(null, scope, MemoryStore(), { okRoute }, TestStrings) { task, _, allowed, _ ->
                    calls.incrementAndGet()
                    if (!allowed) throw IOException(TestStrings.overwriteRequired())
                    writes.incrementAndGet()
                    100L to null
                }
                // Even a serialized destination cannot grant an upload permission.
                val task = checkpoint().copy(direction = TransferDirection.UPLOAD, state = TransferState.QUEUED)
                manager.enqueueTasksForTest(listOf(task), permission, overwrite)
                val final = withTimeout(3_000) { manager.tasks.first {
                    it.singleOrNull()?.let { row -> row.finished || row.state == TransferState.FAILED } == true
                }.single() }
                assertEquals(expected, final.error)
                assertEquals(if (permission == destination) 1 else 0, calls.get())
                assertEquals(if (expected.isEmpty()) 1 else 0, writes.get())
            } finally {
                scope.cancel()
            }
        }
    }

    private fun checkpoint() = TransferTask(
        hostId = host.id, hostLabel = host.displayName, direction = TransferDirection.DOWNLOAD,
        remotePath = "/file", name = "file", done = 45, total = 100, remoteSize = 100, remoteMtime = 12,
        localUri = "content://downloads/1", destination = UploadDestination.from(host.summary(), null, null),
        state = TransferState.RUNNING,
    )

    @Test
    fun `retry verifies a restored download source before running the executor`() = runBlocking {
        val changed = listOf(
            okRoute.copy(host = host.copy(host = "other").summary()),
            okRoute.copy(host = host.copy(port = 2222).summary()),
            okRoute.copy(host = host.copy(username = "other").summary()),
            okRoute.copy(network = com.briqt.moke.data.NetworkEntry().summary()),
        )
        val task = checkpoint()
        for ((route, saved, expected) in changed.map { Triple(it, task, "download_changed") } + listOf(
            Triple(okRoute, task.copy(destination = null), "download_unverified"),
            Triple(okRoute, task, ""),
        )) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val executed = AtomicInteger()
                val store = object : TransferManager.BackingStore {
                    override suspend fun load() = LoadedTransfers(listOf(TransferTask.fromJson(saved.toJson())))
                    override suspend fun save(list: List<TransferTask>) {}
                }
                val manager = TransferManager(null, scope, store, { route }, TestStrings) { resumed, _, _, _ ->
                    executed.incrementAndGet()
                    assertEquals(45L, resumed.done)
                    assertEquals(saved.localUri, resumed.localUri)
                    resumed.total to null
                }
                withTimeout(3_000) { manager.tasks.first { it.singleOrNull()?.state == TransferState.FAILED } }
                manager.retry(saved.id)
                val final = withTimeout(3_000) {
                    manager.tasks.first { list -> list.single().let { it.finished || it.error == expected && it.state == TransferState.FAILED } }.single()
                }
                assertEquals(expected, final.error)
                assertEquals(if (expected.isEmpty()) 1 else 0, executed.get())
                if (expected.isEmpty()) assertEquals(100L, final.done)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `load merges early tasks and one writer drains changes made during a blocked save`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val loaded = checkpoint()
        val early = loaded.copy(id = "early", state = TransferState.QUEUED)
        val allowLoad = CompletableDeferred<Unit>()
        val firstSave = CompletableDeferred<List<TransferTask>>()
        val releaseSave = CompletableDeferred<Unit>()
        val releaseExecutor = CompletableDeferred<Unit>()
        val finalSave = CompletableDeferred<List<TransferTask>>()
        val concurrent = AtomicInteger()
        val peak = AtomicInteger()
        val store = object : TransferManager.BackingStore {
            override suspend fun load(): LoadedTransfers {
                allowLoad.await()
                return LoadedTransfers(listOf(loaded))
            }
            override suspend fun save(list: List<TransferTask>) {
                peak.accumulateAndGet(concurrent.incrementAndGet(), ::maxOf)
                try {
                    if (firstSave.complete(list)) releaseSave.await()
                    if (list.none { it.id == loaded.id } && list.singleOrNull()?.finished == true) finalSave.complete(list)
                } finally {
                    concurrent.decrementAndGet()
                }
            }
        }
        try {
            val manager = TransferManager(null, scope, store, { okRoute }, TestStrings) { task, _, _, _ ->
                releaseExecutor.await()
                task.total to null
            }
            manager.enqueueTasksForTest(listOf(early))
            assertFalse(firstSave.isCompleted)
            allowLoad.complete(Unit)
            assertEquals(setOf(loaded.id, early.id), withTimeout(3_000) { firstSave.await() }.map { it.id }.toSet())
            manager.remove(loaded.id)
            releaseExecutor.complete(Unit)
            withTimeout(3_000) { manager.tasks.first { it.singleOrNull()?.finished == true } }
            releaseSave.complete(Unit)
            val latest = withTimeout(3_000) { finalSave.await() }
            assertEquals(manager.tasks.value, latest)
            assertTrue(filterPersistableTransfers(latest).isEmpty())
            assertEquals(1, peak.get())
        } finally {
            scope.cancel()
        }
    }

    @Test fun readFailureGatesWritesAndTheLastEmptySnapshotRetriesWithoutAnotherMutation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val loaded = checkpoint()
        val early = loaded.copy(id = "early", state = TransferState.QUEUED)
        val calls = AtomicInteger()
        val loads = AtomicInteger()
        val saves = AtomicInteger()
        val allowRecovery = CompletableDeferred<Unit>()
        val emptySaved = CompletableDeferred<Unit>()
        val store = object : TransferManager.BackingStore {
            override suspend fun load(): LoadedTransfers {
                if (loads.incrementAndGet() == 1) throw IOException()
                allowRecovery.await()
                return LoadedTransfers(listOf(loaded, early.copy(done = 1)))
            }
            override suspend fun save(list: List<TransferTask>) {
                when (saves.incrementAndGet()) {
                    1 -> {
                        check(list.first().id == loaded.id && list.last().finished)
                        check(list.size == 2)
                    }
                    2 -> throw IOException()
                    else -> {
                        check(filterPersistableTransfers(list).isEmpty())
                        emptySaved.complete(Unit)
                    }
                }
            }
        }
        try {
            val manager = TransferManager(null, scope, store, { okRoute }, TestStrings) { task, _, _, _ ->
                calls.incrementAndGet()
                task.total to null
            }
            withTimeout(5_000) {
                manager.storage.first { it == TransferStorage.ReadFailed }
                manager.enqueueTasksForTest(listOf(early))
                manager.tasks.first { it.singleOrNull()?.finished == true }
                assertEquals(0, saves.get())
                allowRecovery.complete(Unit)
                val ready = manager.storage.first { it is TransferStorage.Ready && it.savedSeq > 0 } as TransferStorage.Ready
                manager.remove(loaded.id)
                val pending = manager.storage.first { it is TransferStorage.WritePending } as TransferStorage.WritePending
                assertTrue(pending.seq > ready.savedSeq)
                emptySaved.await()
                manager.storage.first { it == TransferStorage.Ready(pending.seq) }
                assertEquals(1, calls.get())
                assertEquals(3, saves.get())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun damagedRowsDoNotBlockRecoveryOrLaterWrites() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dir = java.nio.file.Files.createTempDirectory("transfer-rows").toFile()
        try {
            val file = dir.resolve("tasks.preferences_pb")
            val data = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            val store = TransferStore(data, file)
            val first = checkpoint().copy(state = TransferState.FAILED)
            val second = first.copy(id = "second")
            val bad = second.toJson().put("done", -2)
            data.edit {
                it[stringPreferencesKey("tasks_json")] =
                    "[${first.toJson()},null,{},$bad,${first.toJson()},${second.toJson()}]"
            }
            val manager = TransferManager(null, scope, store, { okRoute }, TestStrings)
            withTimeout(5_000) {
                val ready = manager.storage.first { it is TransferStorage.Ready && it.savedSeq > 0 } as TransferStorage.Ready
                val notice = checkNotNull(ready.recovery)
                assertEquals(4, notice.discarded)
                assertTrue(notice.claim())
                assertEquals(listOf(first, second), manager.tasks.value)
                assertNull(store.load().recovery)
                manager.remove(first.id)
                val newer = manager.storage.first { it is TransferStorage.Ready && it.savedSeq > ready.savedSeq }
                assertFalse(checkNotNull((newer as TransferStorage.Ready).recovery).claim())
                assertEquals(listOf(second), store.load().tasks)
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
