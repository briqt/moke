package com.briqt.moke.net

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class NetHostTest {
    @get:Rule val temporary = TemporaryFolder()

    // Use native permission notices, acknowledgements and disposal. Generic
    // submissions have no body, so supply it here and map their operation
    // numbers into the child namespace used by the reader.
    private class Port(val real: Kernel) : Kernel(NoHandle) {
        class Entry(val call: NetCall?, val deadline: ULong) {
            val answer = CompletableDeferred<HostAnswer>()
            val answers = AtomicInteger()
        }
        val entries = ConcurrentHashMap<OperationId, Entry>()
        /** File owners by when their network returns have settled. The first wait for one gives up. */
        val files = ConcurrentHashMap<OperationId, CompletableDeferred<Unit>>()
        private val gaveUp = ConcurrentHashMap.newKeySet<OperationId>()
        val listed = CompletableDeferred<Unit>()
        private val listing = ConcurrentHashMap.newKeySet<OperationId>()
        private fun OperationId.flip(): OperationId {
            val other = copy(serial = serial xor (1uL shl 63))
            return if (entries.containsKey(this) || entries.containsKey(other)) other else this
        }
        private fun RequestId.flip() = copy(owner = owner.flip())

        override suspend fun networkOpen(root: OperationId, facts: NetworkFacts) = real.networkOpen(root, facts)
        override suspend fun networkSeal(root: OperationId) = real.networkSeal(root)
        override suspend fun networkFinish(root: OperationId) = real.networkFinish(root)
        override suspend fun instance() = real.instance()
        override suspend fun storeOpen(root: OperationId, defaultControl: String) =
            real.storeOpen(root, defaultControl)
        override suspend fun storeFinish(root: OperationId) = real.storeFinish(root)
        override suspend fun nextControl(): ControlBatch {
            val batch = real.nextControl()
            return batch.copy(items = batch.items.map { notice ->
                when (notice) {
                    is Notice.Request -> notice.copy(id = notice.id.flip())
                    is Notice.Interrupt -> notice.copy(id = notice.id.flip())
                    is Notice.Result -> notice.copy(op = notice.op.flip())
                    is Notice.Terminal -> notice.copy(op = notice.op.flip())
                    else -> error("unexpected notice")
                }
            })
        }
        override suspend fun ack(instance: ULong, sequence: ULong) = real.ack(instance, sequence)
        override suspend fun dispose(op: OperationId) = real.dispose(op.flip())
        override suspend fun filesLookup(root: OperationId) = files[root]?.let { Phase.REVOKED }
        override suspend fun filesCancel(root: OperationId) = filesLookup(root)
        override suspend fun filesDrain(root: OperationId): Boolean {
            val settled = files[root] ?: return false
            if (gaveUp.add(root)) return false
            settled.await()
            return files.remove(root) != null
        }
        override suspend fun hostWork(id: RequestId): HostWork? {
            val entry = entries[id.owner.flip()] ?: return real.hostWork(id)?.also {
                if ((it.request as? HostRequest.Net)?.call == NetCall.IdentityList) listing.add(id.owner)
            }
            return entry.call?.let { HostWork(HostRequest.Net(it), entry.deadline) }
        }

        override suspend fun answerHost(id: RequestId, value: HostAnswer): Decision {
            val entry = entries[id.owner.flip()] ?: return real.answerHost(id, value).also {
                if (listing.remove(id.owner) && (value as? HostAnswer.Net)?.reply is NetReply.Ids) {
                    listed.complete(Unit)
                }
            }
            entry.answers.incrementAndGet()
            val decision = real.reply(id.flip(), PlatformReply.Permission(true))
            entry.answer.complete(value)
            return decision
        }
    }

    internal open class Bridge : NetworkBridge {
        val calls = ConcurrentHashMap<String, String>()
        val setups = AtomicInteger()
        val watchers = AtomicInteger()
        val starts = CountDownLatch(4)
        val unblock = CountDownLatch(1)
        var changed: (() -> Unit)? = null
        val notices = Channel<String>(Channel.UNLIMITED)
        val raw = """{ "code" : "BUSY", "detail":"hold" }"""
        override fun initialize(snapshot: String) {
            setups.incrementAndGet()
            if (snapshot == "reject") throw SocketException()
            calls["init"] = snapshot
        }
        override fun replaceInterfaces(snapshot: String) { calls["interfaces"] = snapshot }
        override fun startNode(config: String) { calls["node"] = config }
        override fun startProxy(config: String) { calls["proxy"] = config }
        override fun stop(instance: String) { throw Exception(raw) }
        override fun logout(instance: String) { calls["logout"] = instance }
        override fun loginUrl(instance: String) = "url-$instance"
        override fun status(instance: String): String {
            if (instance == "block") {
                starts.countDown()
                check(unblock.await(10, TimeUnit.SECONDS))
            }
            if (instance == "throw") throw CancellationException("interrupted call")
            return """{ "state" : "Running", "id":"$instance" }"""
        }
        override fun peers(instance: String) = """{ "peers" : [], "id":"$instance" }"""
        override fun resolve(instance: String, target: String) = "$instance-$target"
        override fun leases(instance: String) = if (instance == "node") 3L else -1L
        override fun sweepTickets() { calls["sweep"] = "done" }
        override fun dialError(username: String) = "detail-$username"
        override fun openDial(instance: String, fileRoot: String?): String {
            calls["dial"] = "$instance/$fileRoot"
            return """{"addr":"gateway.example:1080","username":"user","password":"pass"}"""
        }
        override fun cancelDial(username: String) { calls["cancel"] = username }
        override fun openRelay(config: String): String {
            calls["open"] = config
            return """{"localPort":61234}"""
        }
        override fun startLocalRelay(relay: String, port: Long, auth: ByteArray) {
            check(auth.size == 32 && auth.all { it == 7.toByte() })
            calls["local"] = "$relay/$port"
        }
        override fun refreshLocalRelay(relay: String, backend: Long, request: Long, needed: Boolean): Long {
            calls["refresh"] = "$relay/$backend/$request/$needed"
            if (relay == "block") {
                starts.countDown()
                check(unblock.await(10, TimeUnit.SECONDS))
            }
            return if (request == 3L) 0 else backend + 1
        }
        override fun closeRelay(relay: String) { calls["close"] = relay }
    }

    private class Reader(val host: KernelHost, val port: Port, val bridge: Bridge, val source: OperationId) {
        suspend fun submit(call: NetCall?, origin: ULong = source.serial, deadline: ULong = ULong.MAX_VALUE): Deferred<HostAnswer> =
            host.admission { _, op ->
                val entry = Port.Entry(call, deadline)
                port.entries[op] = entry
                check(port.real.submit(op, ReplyKind.PERMISSION, origin, 20_000uL) == Admission.ACCEPTED)
                entry.answer
            }

        suspend fun ask(call: NetCall?): NetReply = (submit(call).await() as HostAnswer.Net).reply
    }

    private fun withReader(
        snapshot: (Int) -> String = { "interfaces-$it" },
        networks: String? = null,
        test: suspend Reader.() -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        // There must be only one reader of the process ledger.
        finishTerminalApplication(timeoutMs = 20_000L)
        runBlocking {
            withTimeout(30_000) {
                val testJob = currentCoroutineContext().job
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
                    testJob.cancel(CancellationException("control request failed", t))
                })
                val bridge = Bridge()
                val snapshots = AtomicInteger()
                applicationKernel().use { real ->
                    val port = Port(real)
                    val host = KernelHost(app, scope) { port }
                    if (networks != null) host.storeRequests = object : KernelHost.StoreRequests {
                        override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply =
                            if (request is StoreCall.Read && request.name == Block.NETWORKS) {
                                StoreReply.Present(1uL, networks.encodeToByteArray())
                            } else app.legacyBlobs.answer(request, authorize)
                    }
                    host.netRequests = NetHost(
                        app, scope,
                        pathChanged = { bridge.notices.send(bridge.calls["interfaces"].orEmpty()) },
                        bridge = bridge, home = { temporary.root },
                        snapshot = { snapshot(snapshots.incrementAndGet()) },
                        observe = {
                            bridge.watchers.incrementAndGet()
                            bridge.changed = it
                        },
                        evicted = { id, epoch -> id == "node" && epoch == 3uL },
                    )
                    try {
                        host.start()
                        val source = checkNotNull(host.networkSource)
                        port.listed.await()
                        while (!host.idle) yield()
                        Reader(host, port, bridge, source).test()
                    } finally {
                        bridge.unblock.countDown()
                        withContext(NonCancellable) {
                            try {
                                withTimeout(10_000) {
                                    while (!host.idle) yield()
                                    host.finishApplication()
                                }
                            } finally {
                                scope.cancel()
                            }
                        }
                    }
                    assertTrue(port.entries.isNotEmpty())
                    port.entries.values.forEach { assertEquals(1, it.answers.get()) }
                }
            }
        }
    }

    @Test(timeout = 65_000)
    fun aMissingFirstSnapshotLeavesStartupAvailable() = withReader(snapshot = { attempt ->
        if (attempt == 1) throw SocketException()
        "interfaces-$attempt"
    }) {
        val call = NetCall.StartNode("node", "node", "https://control.example", "device", "key")
        assertEquals(NetReply.NotExecuted, ask(call))
        assertEquals(1, port.entries.values.single().answers.get())
        assertEquals(0, bridge.setups.get())
        // Watching starts first, so that no change is missed after the snapshot.
        assertEquals(1, bridge.watchers.get())
        assertTrue(bridge.calls.isEmpty())

        assertEquals(NetReply.Done, ask(call))
        assertEquals("interfaces-2", bridge.calls["init"])
        assertEquals(1, bridge.setups.get())
        assertEquals(1, bridge.watchers.get())
        assertEquals("node", JSONObject(bridge.calls.getValue("node")).getString("id"))
    }

    @Test(timeout = 65_000)
    fun aNodeWaitsForABridgeThatDidNotInitialize() = withReader(snapshot = { attempt ->
        if (attempt == 1) "reject" else "interfaces-$attempt"
    }) {
        val call = NetCall.StartNode("node", "node", "https://control.example", "device", "key")
        assertEquals(NetReply.NotExecuted, ask(call))
        assertEquals(1, bridge.setups.get())
        assertTrue(bridge.calls.isEmpty())

        assertEquals(NetReply.Done, ask(call))
        assertEquals(2, bridge.setups.get())
        assertEquals("interfaces-2", bridge.calls["init"])
        assertEquals("node", JSONObject(bridge.calls.getValue("node")).getString("id"))
    }

    @Test(timeout = 65_000)
    fun theSameFailureInsideInitializationIsAnError() = withReader(snapshot = { "reject" }) {
        assertEquals(NetReply.Error(NetHost.INTERNAL),
            ask(NetCall.StartProxy("p", "https", "proxy.example", 443u, "u", "p", "")))
        assertEquals(1, bridge.setups.get())
        assertFalse(bridge.calls.containsKey("proxy"))
    }

    @Test(timeout = 65_000)
    fun nodeStartupChecksTheStateCallbackDirectory() = withReader {
        val call = NetCall.StartNode("instance", "network", "https://control.example", "device", "")
        val parent = temporary.newFolder("tailnet-state")
        val state = File(parent, "instance")
        val adjacent = temporary.newFolder("other", "instance")
        val saved = File(adjacent, "state").apply { writeText("unchanged") }

        suspend fun rejected() {
            assertTrue(ask(call) is NetReply.Error)
            assertEquals(0, bridge.setups.get())
            assertFalse(bridge.calls.containsKey("node"))
            assertEquals("unchanged", saved.readText())
        }

        Files.createSymbolicLink(state.toPath(), adjacent.toPath())
        rejected()
        Files.delete(state.toPath())
        state.writeText("not a directory")
        rejected()
        Files.delete(state.toPath())
        Files.delete(parent.toPath())
        Files.createSymbolicLink(parent.toPath(), adjacent.toPath().parent)
        rejected()
        Files.delete(parent.toPath())

        assertTrue(state.mkdirs())
        assertEquals(NetReply.Done, ask(call))
        assertEquals(1, bridge.setups.get())
        assertEquals("unchanged", saved.readText())
    }

    @Test(timeout = 65_000)
    fun requestsPreserveArgumentsRepliesAndFailures() = withReader {
        assertEquals(NetReply.NotExecuted, ask(null))
        assertEquals(HostAnswer.Failed, submit(NetCall.SweepTickets, source.serial + 1uL).await())
        host.networkSource = source.copy(instance = source.instance + 1uL)
        assertEquals(HostAnswer.Failed, submit(NetCall.SweepTickets).await())
        host.networkSource = source
        assertEquals(0, bridge.setups.get())
        assertEquals(NetReply.Done, ask(NetCall.StartNode("node", "node", "https://control.example", "device", "key")))
        val node = JSONObject(bridge.calls.getValue("node"))
        assertEquals("node", node.getString("id"))
        assertEquals(File(temporary.root, "tailnet/node").absolutePath, node.getString("dir"))
        assertEquals("https://control.example", node.getString("controlURL"))
        assertEquals("device", node.getString("hostname"))
        assertEquals("key", node.getString("authKey"))
        assertEquals(NetReply.Done, ask(NetCall.StartProxy("p", "https", "proxy.example", 443u, "u", "p", "ca")))
        val proxy = JSONObject(bridge.calls.getValue("proxy"))
        assertEquals("p", proxy.getString("id"))
        assertEquals("https", proxy.getString("type"))
        assertEquals("proxy.example", proxy.getString("host"))
        assertEquals(443, proxy.getInt("port"))
        assertEquals("u", proxy.getString("username"))
        assertEquals("p", proxy.getString("password"))
        assertEquals("ca", proxy.getString("tlsRootsPEM"))
        assertEquals(NetReply.Json(bridge.status("node")), ask(NetCall.Status("node")))
        assertEquals(NetReply.Json(bridge.peers("node")), ask(NetCall.Peers("node")))
        assertEquals(NetReply.Text("url-node"), ask(NetCall.LoginUrl("node")))
        assertEquals(NetReply.Text("node-target:22"), ask(NetCall.Resolve("node", "target:22")))
        assertEquals(NetReply.Count(3u), ask(NetCall.Leases("node")))
        assertEquals(NetReply.Done, ask(NetCall.SweepTickets))
        assertEquals("done", bridge.calls["sweep"])
        val dial = NetReply.Dial("gateway.example", 1080u, "user", "pass")
        assertEquals(dial, ask(NetCall.OpenDial("node", null)))
        assertEquals("node/null", bridge.calls["dial"])
        assertEquals(dial, ask(NetCall.OpenDial("p", 7uL)))
        assertEquals("p/${source.instance}:7", bridge.calls["dial"])
        assertEquals(NetReply.Text("detail-user"), ask(NetCall.DialError("user")))
        assertEquals(NetReply.Done, ask(NetCall.CancelDial("user")))
        assertEquals("user", bridge.calls["cancel"])
        assertEquals(NetReply.Port(61234u), ask(NetCall.OpenRelay("r", "node", "target")))
        val relay = JSONObject(bridge.calls.getValue("open"))
        assertEquals("r", relay.getString("id"))
        assertEquals("node", relay.getString("networkID"))
        assertEquals("target", relay.getString("targetHost"))
        val auth = ByteArray(32) { 7 }
        val startLocal = NetCall.StartLocalRelay("r", 60123u, LocalRelayMaterial(auth))
        assertFalse(startLocal.toString().contains("7, 7, 7"))
        val expired = ByteArray(32) { 7 }
        val late = submit(startLocal.copy(auth = LocalRelayMaterial(expired)), deadline = 0uL).await()
        assertEquals(NetReply.NotExecuted, (late as HostAnswer.Net).reply)
        assertFalse(bridge.calls.containsKey("local"))
        assertTrue(expired.all { it == 0.toByte() })
        assertEquals(NetReply.Done, ask(startLocal))
        assertTrue(auth.all { it == 0.toByte() })
        assertEquals("r/60123", bridge.calls["local"])
        assertEquals(NetReply.Backend(0u), ask(NetCall.RefreshLocalRelay("r", 1u, 3u, true)))
        assertEquals("r/1/3/true", bridge.calls["refresh"])
        assertEquals(NetReply.Backend(2u), ask(NetCall.RefreshLocalRelay("r", 1u, 4u, false)))
        assertEquals(NetReply.Done, ask(NetCall.CloseRelay("r")))
        assertEquals("r", bridge.calls["close"])
        assertEquals(NetReply.Done, ask(NetCall.Logout("node")))
        assertEquals("node", bridge.calls["logout"])
        assertEquals(NetReply.Done, ask(NetCall.Evicted("node", 3uL)))
        assertEquals(NetReply.Error(bridge.raw), ask(NetCall.Stop("node")))
        assertEquals(NetReply.Error(NetHost.INTERNAL), ask(NetCall.Status("throw")))
        checkNotNull(host.netRequests).watchPaths()
        assertEquals(1, bridge.setups.get())
        assertEquals(1, bridge.watchers.get())
        assertEquals("interfaces-1", bridge.calls["init"])
        checkNotNull(bridge.changed).invoke()
        assertEquals("interfaces-2", bridge.notices.receive())
    }

    @Test(timeout = 65_000)
    fun pathsAreWatchedOnceAndReportedWithoutLoadingTheBridge() = withReader {
        val net = checkNotNull(host.netRequests)
        repeat(2) { net.watchPaths() }
        assertEquals(1, bridge.watchers.get())
        checkNotNull(bridge.changed).invoke()
        assertEquals("", bridge.notices.receive())
        assertEquals(0, bridge.setups.get())
        assertTrue(bridge.calls.isEmpty())
        // The first network loads the bridge with the interfaces of that moment; later changes refresh them first.
        assertEquals(NetReply.Done, ask(NetCall.SweepTickets))
        assertEquals("interfaces-1", bridge.calls["init"])
        assertEquals(1, bridge.watchers.get())
        checkNotNull(bridge.changed).invoke()
        assertEquals("interfaces-2", bridge.notices.receive())
    }

    /** A change behind a failed snapshot still matters to a terminal that needs no bridge. */
    @Test(timeout = 65_000)
    fun aChangeIsReportedEvenWhenItsInterfacesCannotBeRead() = withReader(snapshot = { attempt ->
        if (attempt == 2) throw SocketException()
        "interfaces-$attempt"
    }) {
        assertEquals(NetReply.Done, ask(NetCall.SweepTickets))
        checkNotNull(bridge.changed).invoke()
        assertEquals("", bridge.notices.receive())
        checkNotNull(bridge.changed).invoke()
        assertEquals("interfaces-3", bridge.notices.receive())
    }

    /** The application starts its own kernel, which must not outlive the test. */
    @After fun finishApplication() = finishTerminalApplication(timeoutMs = 20_000L)

    @Test fun onlyChangesAfterTheStartAreReported() {
        val manager = ApplicationProvider.getApplicationContext<MokeApplication>()
            .getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        val before = shadow.networkCallbacks.toSet()
        val (wifi, cell) = ShadowNetwork.newInstance(101) to ShadowNetwork.newInstance(102)
        fun links(name: String) = LinkProperties().apply { interfaceName = name }
        shadow.setLinkProperties(wifi, links("wlan0"))
        var reports = 0
        watchDefaultNetwork(manager, current = { wifi }) { reports++ }
        val callback = (shadow.networkCallbacks - before).single()
        fun expect(count: Int, event: ConnectivityManager.NetworkCallback.() -> Unit) {
            callback.event()
            assertEquals(count, reports)
        }
        fun ConnectivityManager.NetworkCallback.arrive(network: Network, name: String) {
            onAvailable(network)
            onLinkPropertiesChanged(network, links(name))
        }
        // The system repeats the state it was asked about.
        expect(0) { arrive(wifi, "wlan0") }
        expect(1) { onLinkPropertiesChanged(wifi, links("wlan1")) }
        // One switch is one change.
        expect(2) { arrive(cell, "rmnet0") }
        expect(3) { onLost(cell) }
        expect(3) { onLost(cell) }
        expect(4) { arrive(cell, "rmnet0") }
        manager.unregisterNetworkCallback(callback)

        // A change between the look and the registration is one of the changes.
        watchDefaultNetwork(manager, current = { wifi }) { reports++ }
        val late = (shadow.networkCallbacks - before).single()
        late.arrive(cell, "rmnet0")
        assertEquals(5, reports)
        manager.unregisterNetworkCallback(late)
    }

    @Test(timeout = 65_000)
    fun openingADirectMoshTerminalStartsTheWatch(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        finishTerminalApplication(timeoutMs = 20_000L)
        val bridge = Bridge()
        val host = app.kernelHost
        val original = host.netRequests
        host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = bridge, home = { temporary.root },
            snapshot = { "{}" }, observe = { bridge.watchers.incrementAndGet() })
        try {
            app.maintenance?.join()
            // Nothing listens here, so the terminal ends by itself.
            val closed = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val target = Host(host = "127.0.0.1", port = closed, username = "user", useMosh = true)
            assertTrue(app.kernelStores.putHost(target, false) is com.briqt.moke.data.StoreResult.Saved)
            repeat(2) {
                val tab = app.sessions.open(target.summary(), networkEpoch = 0, ephemeral = true)
                tab.session.updateSize(80, 12, 8, 16)
                withTimeout(20_000) {
                    while (tab.alive.value) { shadowOf(Looper.getMainLooper()).idle(); yield() }
                }
                app.sessions.close(tab.id)
            }
            assertEquals(1, bridge.watchers.get())
            assertEquals(0, bridge.setups.get())
        } finally {
            host.netRequests = original
        }
    }

    @Test(timeout = 65_000)
    fun privateFilesStayWithinTheirIdentityAndListingFailsClosed() = withReader {
        assertEquals(NetReply.Ids(emptyList()), ask(NetCall.RetireList))
        assertEquals(NetReply.Exists(false), ask(NetCall.MarkerRead("node")))
        repeat(2) { assertEquals(NetReply.Done, ask(NetCall.MarkerWrite("node"))) }
        assertEquals(NetReply.Exists(true), ask(NetCall.MarkerRead("node")))
        repeat(2) { assertEquals(NetReply.Done, ask(NetCall.MarkerClear("node"))) }
        assertEquals(NetReply.Exists(false), ask(NetCall.MarkerRead("node")))
        assertEquals(NetReply.Exists(false), ask(NetCall.StateExists("node")))
        val state = File(temporary.root, "tailnet-state/node").apply { mkdirs() }
        File(state, "state.tmp").writeText("pending")
        assertEquals(NetReply.Exists(false), ask(NetCall.StateExists("node")))
        File(state, "state").writeText("saved")
        assertEquals(NetReply.Exists(true), ask(NetCall.StateExists("node")))
        assertEquals(NetReply.Done, ask(NetCall.StateDelete("node")))
        assertEquals(NetReply.Exists(false), ask(NetCall.StateExists("node")))
        val dir = File(temporary.root, "tailnet/node").apply { mkdirs() }
        assertEquals(NetReply.Exists(true), ask(NetCall.StateExists("node")))
        File(state, "nested").mkdirs()
        File(dir, "cache").writeText("saved")
        val other = File(temporary.root, "tailnet/other").apply { mkdirs() }
        repeat(2) { assertEquals(NetReply.Done, ask(NetCall.RetireWrite("node"))) }
        assertEquals(NetReply.Ids(listOf("node")), ask(NetCall.RetireList))
        repeat(2) { assertEquals(NetReply.Done, ask(NetCall.StateDelete("node"))) }
        assertFalse(state.exists() || dir.exists())
        assertTrue(other.exists())
        Files.createSymbolicLink(dir.toPath(), other.toPath())
        assertTrue(ask(NetCall.StateDelete("node")) is NetReply.Error)
        assertTrue(other.exists())
        Files.delete(dir.toPath())
        assertEquals(NetReply.Ids(listOf("node")), ask(NetCall.RetireList))
        repeat(2) { assertEquals(NetReply.Done, ask(NetCall.RetireClear("node"))) }
        val markers = File(temporary.root, "tailnet-retire")
        assertTrue(markers.delete())
        markers.writeText("not a directory")
        assertTrue(ask(NetCall.RetireList) is NetReply.Error)
        for (id in listOf("", "..", "...", "../other", "a/b", "a".repeat(65), "ü")) {
            assertTrue(ask(NetCall.StateDelete(id)) is NetReply.Error)
            assertTrue(ask(NetCall.MarkerWrite(id)) is NetReply.Error)
            assertTrue(ask(NetCall.StartNode("node", id, "control", "device", "")) is NetReply.Error)
        }
        assertEquals(0, bridge.setups.get())
    }

    @Test(timeout = 65_000)
    fun startupCleansOnlyUnownedAndRetiringFiles() {
        val login = temporary.newFolder("tailnet-login")
        val state = temporary.newFolder("tailnet-state")
        val legacy = temporary.newFolder("tailnet")
        val retiring = temporary.newFolder("tailnet-retire")
        val names = listOf("registered", "waiting", "retiring", "deleted", "state")
        for (name in names) {
            state.resolve(name).apply { mkdir() }.resolve("value").writeText(name)
        }
        for (name in listOf("registered", "retiring", "deleted")) login.resolve(name).writeText("1")
        retiring.resolve("retiring").writeText("1")
        legacy.resolve("working").mkdir()
        val records = """[{"id":"registered","kind":"TAILSCALE","name":"A"},
            {"id":"waiting","kind":"TAILSCALE","name":"B"},
            {"id":"retiring","kind":"TAILSCALE","name":"C"},
            {"id":"state","kind":"PROXY","name":"D"}]"""
        withReader(networks = records) {
            while (state.resolve("deleted").exists() || state.resolve("state").exists() ||
                state.resolve("retiring").exists() || legacy.resolve("working").exists() ||
                retiring.listFiles()!!.isNotEmpty()) yield()
            assertEquals(NetReply.Ids(listOf("registered", "waiting")), ask(NetCall.IdentityList))
            assertEquals(listOf("registered"), login.list()!!.toList())
            for (id in listOf("registered", "waiting")) {
                assertEquals(id, state.resolve(id).resolve("value").readText())
            }
            assertEquals(0, bridge.setups.get())
        }
    }

    /** Knows its nodes like the real one. */
    private class Nodes : Bridge() {
        val running: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val loggedOut: MutableSet<String> = ConcurrentHashMap.newKeySet()
        var starting: (() -> Unit)? = null
        /** The how manieth stop finds a connection. */
        var busy = 0
        private val stops = AtomicInteger()
        override fun startNode(config: String) {
            starting?.invoke()
            running += JSONObject(config).getString("id")
        }
        override fun stop(instance: String) {
            if (stops.incrementAndGet() == busy) throw Exception(raw)
            running -= instance
        }
        override fun status(instance: String): String {
            if (instance !in running) throw Exception("""{"code":"NOT_STARTED"}""")
            return super.status(instance)
        }
        override fun logout(instance: String) { loggedOut += instance }
    }

    private fun identity(id: String) {
        for (name in listOf("tailnet-state/$id/key", "tailnet-login/$id", "tailnet/$id/log")) {
            File(temporary.root, name).apply { parentFile!!.mkdirs() }.writeText("1")
        }
    }

    private fun nodeHost(bridge: Bridge, givenAway: Boolean = false) = NetHost(
        ApplicationProvider.getApplicationContext(), CoroutineScope(Dispatchers.Default), {}, bridge,
        { temporary.root }, { "interfaces" }, {}, givenAway = givenAway,
    )

    private suspend fun NetHost.startNode(id: String) = answer(1uL, NetCall.StartNode(id, id, "control", "device", ""))
    private suspend fun NetHost.logout(id: String) = answer(1uL, NetCall.Logout(id))

    private suspend fun NetHost.runs(id: String) = answer(1uL, NetCall.Status(id)) is NetReply.Json

    @Test(timeout = 30_000)
    fun identitiesGivenAwayAreNeitherStartedNorLoggedOut(): Unit = runBlocking {
        for (id in listOf("ours", "leaving")) identity(id)
        File(temporary.root, "tailnet-retire/leaving").apply { parentFile!!.mkdirs() }.writeText("1")
        val bridge = Nodes()
        val host = nodeHost(bridge)
        for (id in listOf("ours", "leaving")) assertEquals(NetReply.Done, host.startNode(id))
        assertTrue(host.giveAway())
        assertEquals("the one on its way out finishes that", setOf("leaving"), bridge.running.toSet())
        assertEquals(NetReply.NotExecuted, host.startNode("ours"))
        assertFalse("not even if the kernel counts on it", host.runs("ours"))
        assertTrue(host.logout("ours") is NetReply.Error)
        assertEquals(NetReply.Done, host.logout("leaving"))
        assertEquals(setOf("leaving"), bridge.loggedOut.toSet())
        assertEquals("nothing is gone yet", NetReply.Ids(listOf("leaving", "ours")), host.answer(1uL, NetCall.IdentityList))
        // The next process knows it from the start.
        assertEquals(NetReply.NotExecuted, nodeHost(bridge, givenAway = true).startNode("ours"))
    }

    @Test(timeout = 30_000)
    fun theFilesOfIdentitiesGivenAwayAreLeftAlone(): Unit = runBlocking {
        for (id in listOf("ours", "leaving")) identity(id)
        File(temporary.root, "tailnet-retire/leaving").apply { parentFile!!.mkdirs() }.writeText("1")
        val host = nodeHost(Nodes())
        assertTrue(host.giveAway())
        fun files() = temporary.root.walkTopDown().filter { "ours" in it.path }.map { it.path }.toSet()
        val before = files()
        for (one in listOf(host, nodeHost(Nodes(), givenAway = true))) {
            for (call in listOf(NetCall.MarkerWrite("ours"), NetCall.MarkerClear("ours"), NetCall.StateDelete("ours"),
                NetCall.RetireWrite("ours"), NetCall.RetireClear("ours"))) {
                assertEquals("$call", NetReply.NotExecuted, one.answer(1uL, call))
            }
            assertEquals(NetReply.NotExecuted, one.answer(1uL, NetCall.StartNode("ours", "another", "control", "device", "")))
            assertEquals(before, files())
        }
        for (call in listOf(NetCall.MarkerClear("leaving"), NetCall.StateDelete("leaving"), NetCall.RetireClear("leaving"))) {
            assertEquals("$call", NetReply.Done, host.answer(1uL, call))
        }
        host.keep()
        assertEquals(NetReply.Done, host.answer(1uL, NetCall.RetireWrite("ours")))
    }

    @Test(timeout = 30_000)
    fun aNodeStoppedInVainRunsAgainWhenItIsNeeded(): Unit = runBlocking {
        val bridge = Nodes()
        val host = nodeHost(bridge)
        for (id in listOf("a", "b")) assertEquals(NetReply.Done, host.startNode(id))
        bridge.busy = 2
        assertFalse(host.giveAway())
        val stopped = (setOf("a", "b") - bridge.running).single()
        bridge.starting = { throw Exception("not now") }
        assertFalse(host.runs(stopped))
        bridge.starting = null
        assertTrue("the next one tries again", host.runs(stopped))
        assertEquals(setOf("a", "b"), bridge.running.toSet())

        assertTrue(host.giveAway())
        assertEquals("the kernel does not count on it any more", NetReply.Done, host.answer(1uL, NetCall.Stop("a")))
        host.keep()
        assertFalse(host.runs("a"))
        assertTrue(host.runs("b"))
        assertEquals(NetReply.Done, host.logout("b"))
    }

    @Test(timeout = 30_000)
    fun aNodeThatIsJustStartingIsStoppedBeforeItsIdentityGoes(): Unit = runBlocking {
        val bridge = Nodes()
        val host = nodeHost(bridge)
        val entered = CompletableDeferred<Unit>()
        val go = CountDownLatch(1)
        bridge.starting = { entered.complete(Unit); check(go.await(10, TimeUnit.SECONDS)) }
        val start = async(Dispatchers.IO) { host.startNode("node") }
        entered.await()
        val gone = async(Dispatchers.IO) { host.giveAway() }
        withTimeout(10_000) { while (!host.identities.hasQueuedThreads()) yield() }
        go.countDown()
        assertEquals(NetReply.Done, start.await())
        assertTrue(gone.await())
        assertTrue(bridge.running.isEmpty())
    }

    @Test(timeout = 65_000)
    fun identityListUnitesNamesWithoutChangingLegacyFiles() = withReader {
        assertEquals(NetReply.Ids(emptyList()), ask(NetCall.IdentityList))
        assertTrue(temporary.root.listFiles()!!.isEmpty())
        val login = temporary.newFolder("tailnet-login")
        val marker = File(login, "login-only").apply { writeText("present") }
        val legacy = File(login, "old name").apply { writeText("keep") }
        File(login, "shared").createNewFile()
        assertEquals(NetReply.Ids(listOf("login-only", "shared")), ask(NetCall.IdentityList))

        val state = temporary.newFolder("tailnet-state")
        val saved = File(state, "shared").apply { mkdir() }.resolve("value").apply { writeText("saved") }
        File(state, "state_only").mkdir()
        File(state, "ü").mkdir()
        File(state, "...").mkdir()
        File(state, "x".repeat(65)).mkdir()
        val working = temporary.newFolder("tailnet")
        File(working, "shared").mkdir()
        File(working, "work.only").mkdir()
        temporary.newFolder("tailnet-retire").resolve("retired").createNewFile()
        val expected = NetReply.Ids(listOf("login-only", "shared", "state_only", "work.only"))
        assertEquals(expected, ask(NetCall.IdentityList))

        // A failed third listing must not expose the first two as a complete result.
        val backup = File(temporary.root, "saved-work")
        Files.move(working.toPath(), backup.toPath())
        working.writeText("not a directory")
        assertTrue(ask(NetCall.IdentityList) is NetReply.Error)
        Files.delete(working.toPath())
        Files.createSymbolicLink(working.toPath(), backup.toPath())
        assertTrue(ask(NetCall.IdentityList) is NetReply.Error)
        Files.delete(working.toPath())
        Files.move(backup.toPath(), working.toPath())
        val alias = state.resolve("alias").toPath()
        Files.createSymbolicLink(alias, working.toPath())
        assertTrue(ask(NetCall.IdentityList) is NetReply.Error)
        Files.delete(alias)

        assertEquals(expected, ask(NetCall.IdentityList))
        assertEquals("present", marker.readText())
        assertEquals("keep", legacy.readText())
        assertTrue(state.resolve("ü").isDirectory)
        assertEquals("saved", saved.readText())
        assertEquals(0, bridge.setups.get())
    }

    @Test(timeout = 65_000)
    fun releasesAndFilesPassBlockedCallsAndCancellationCannotLoseAnAnswer() = withReader {
        val parent = host.scope.coroutineContext.job
        val existing = parent.children.toSet()
        val pending = List(4) { submit(NetCall.Status("block")) }
        assertTrue(bridge.starts.await(5, TimeUnit.SECONDS))
        val workers = parent.children.filterNot(existing::contains).toList()
        try {
            assertEquals(4, workers.size)
            workers.forEach { it.cancel() }
            withTimeout(3_000) {
                assertEquals(NetReply.Done, ask(NetCall.CancelDial("release")))
                assertEquals(NetReply.Done, ask(NetCall.MarkerWrite("node")))
                assertEquals(NetReply.Ids(listOf("node")), ask(NetCall.IdentityList))
            }
        } finally {
            bridge.unblock.countDown()
        }
        workers.joinAll()
        assertTrue(pending.all { it.isCompleted })
        pending.forEach {
            assertEquals(HostAnswer.Net(NetReply.Json(bridge.status("block"))), it.await())
        }
    }

    /** A proxy may take long to answer a refresh, which must not hold up what the other networks need. */
    @Test(timeout = 65_000)
    fun refreshesWaitingForTheirProxyLeaveTheOtherCallsAlone() = withReader {
        val waiting = List(4) { submit(NetCall.RefreshLocalRelay("block", 1u, 4u, true)) }
        assertTrue(bridge.starts.await(5, TimeUnit.SECONDS))
        try {
            // The recovery after a wake samples every network, and holds back their terminals until then.
            assertEquals(NetReply.Count(3u), withTimeout(3_000) { ask(NetCall.Leases("node")) })
            assertTrue(waiting.none { it.isCompleted })
        } finally {
            bridge.unblock.countDown()
        }
        waiting.forEach { assertEquals(HostAnswer.Net(NetReply.Backend(2u)), it.await()) }
    }

    /** The network may answer long after a page was closed for good. The page holds one of few places until then. */
    @Test(timeout = 65_000)
    fun aFileOwnerNobodyComesBackToIsGivenBackAfterItsLateAnswers() = withReader {
        assertEquals(NetReply.Done, ask(NetCall.SweepTickets))
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val access = app.connectionAccess
        val late = CompletableDeferred<Unit>()
        suspend fun closed(): Pair<OperationId, HostAttempt> {
            val owner = HostAttempt(app, access, access.bind(Route.Ok(Host().summary(), null, null))) {}
            val root = host.submitOwned(owner) { _, op -> op.also { port.files[it] = late } }
            assertTrue(runCatching { host.closeOwned(root, owner) }.isFailure)
            return root to owner
        }
        closed()
        val (root, owner) = closed()
        // An explicit retry waits for the same end, whoever sees it first.
        val retry = host.scope.async { host.closeOwned(root, owner) }
        assertEquals(2, port.files.size)
        assertFalse(host.idle)
        late.complete(Unit)
        retry.await()
        while (!host.idle) yield()
        assertTrue(port.files.isEmpty())
        host.closeOwned(root, owner)
    }
}
