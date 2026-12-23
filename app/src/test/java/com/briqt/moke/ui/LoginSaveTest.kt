package com.briqt.moke.ui

import android.content.SharedPreferences
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.sameConnectionTarget
import com.briqt.moke.data.AuthenticationMaterial
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.Host
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.HostKeyChangePrompt
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.Descriptors
import com.briqt.moke.terminal.sftp.FileHost
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.deleteListed
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.terminal.withTrustedHostKey
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import com.sun.jna.NativeLibrary
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Counts what a connection is given to log in with. */
@Implements(ConnectionAccess::class, isInAndroidSdk = false)
internal class CountedAccess {
    companion object { val asked = AtomicInteger() }
    @RealObject private lateinit var access: ConnectionAccess

    @Implementation
    suspend fun <T> authenticate(binding: ConnectionBinding, viaJump: Boolean, perform: (AuthenticationMaterial) -> T): T {
        asked.incrementAndGet()
        return suspendCoroutineUninterceptedOrReturn { rest ->
            Shadow.directlyOn<Any?, ConnectionAccess>(
                access, ConnectionAccess::class.java, "authenticate",
                ClassParameter.from(ConnectionBinding::class.java, binding), ClassParameter.from(Boolean::class.javaPrimitiveType, viaJump),
                ClassParameter.from(Function1::class.java, perform), ClassParameter.from(Continuation::class.java, rest),
            )
        }
    }
}

/**
 * A text that is open while its tailnet is logged out of and in to. The real kernel does both and stores what comes of
 * it, here above all another revision of the network. Only the network bridge is a fake.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, CountedAccess::class])
class LoginSaveTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(name = "Private-" + UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
    private val host = Host(host = "document.example", username = "dev", password = "devpass", networkId = network.id)
    private val home: File = Files.createTempDirectory("moke-login").toFile()
    private val relay = Relay()
    private lateinit var vm: MokeViewModel
    private val state get() = vm.fileViewerState.value
    private val list get() = vm.filesState.value

    @Before fun bridge() {
        HeldSave.reset()
        CountedAccess.asked.set(0)
        val kernel = app.kernelHost
        kernel.netRequests = NetHost(app, kernel.scope, kernel::networkPathChanged, bridge = object : NetHostTest.Bridge() {
            override fun stop(instance: String) = Unit
            override fun leases(instance: String) = 0L
            override fun resolve(instance: String, target: String) = target
            override fun status(instance: String) = """{"state":"Running","keyExpiry":0,"haveNodeKey":true,"leases":0}"""
            override fun openDial(instance: String, fileRoot: String?) = relay.ticket
        }, home = { home }, snapshot = { "{}" }, observe = {}, evicted = kernel::evicted)
        // Stored records outlive a test, and only so many tailnets can be stored.
        runBlocking {
            app.maintenance?.join()
            (app.networkStore.state.first { it is ListState.Ready } as ListState.Ready).items.filter { it.kind == NetworkKind.TAILSCALE }
                .forEach { ended { app.kernelStores.submit(StoreEdit.NetworkDelete(it.summary().routeSpec())) } }
        }
        vm = MokeViewModel(app)
    }

    @After fun finish() {
        vm.closeFiles()
        relay.close()
        finishTerminalApplication(timeoutMs = 20_000L)
        home.deleteRecursively()
    }

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(20_000) {
        while (!done()) { shadowOf(Looper.getMainLooper()).idle(); yield() }
    }
    private suspend fun <T> ended(run: suspend () -> T): T = coroutineScope {
        val running = async(start = CoroutineStart.UNDISPATCHED) { run() }
        until { running.isCompleted }
        running.await()
    }
    private suspend fun target(): EffectiveTarget = checkNotNull(app.fileRoute(host.id).target)
    private suspend fun stored() = network.copy(revision = checkNotNull(target().network).revision)

    private suspend fun login(first: Boolean = false) {
        assertTrue(ended { vm.loginTailnet(if (first) network else stored(), "", editing = !first) } is Saved)
        until { vm.networkLive.value.phase(network.id) in setOf(TailnetPhase.LOGGED_IN, TailnetPhase.ACTIVE) && vm.loginFlows.value.isEmpty() }
    }
    private suspend fun logout() = assertTrue(ended { vm.logoutTailnet(stored()) } is Saved)

    /** Out and in again: the same place by every setting there is, and yet not the same target. */
    private suspend fun loginAgain() {
        val before = target()
        logout()
        login()
        val after = target()
        assertNotEquals(before.network?.revision, after.network?.revision)
        assertEquals(before.copy(network = null), after.copy(network = null))
        assertFalse(sameConnectionTarget(before, after))
    }

    private suspend fun open(on: Host) {
        assertTrue(app.kernelStores.putHost(on, false) is Saved)
        vm.openFiles(on.summary())
        until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
    }
    private suspend fun document(on: Host) {
        open(on)
        vm.openFileViewer(vm.filesState.value.entries.single { it.name == "doc" })
        until { state.content != null }
        vm.setFileViewerDocMode(DocViewMode.EDIT)
    }
    private fun type() = vm.updateFileViewerEditorState(state.savedCount, true, true, false)
    private fun save(body: String) {
        // A save that was shown ends the edit.
        vm.setFileViewerDocMode(DocViewMode.EDIT)
        type()
        vm.saveFileViewerText(body)
    }
    private suspend fun asked(): HeldSave.Asked {
        var asked: HeldSave.Asked? = null
        until { asked = HeldSave.saves.tryReceive().getOrNull(); asked != null }
        return checkNotNull(asked)
    }
    private val elsewhere get() = app.localized(R.string.sftp_save_stopped, app.localized(R.string.sftp_save_other_target))

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun aDraftIsSavedAfterALogin(): Unit = runBlocking {
        login(first = true)
        document(host)
        val opened = HeldSave.reader
        loginAgain()
        until { vm.filesPaused }
        save("B\n")
        val asked = asked()
        assertNotSame(opened, asked.page)
        asked.end.complete(SaveResult.Committed(HeldSave.opened))
        until { !state.saving }
        assertEquals("" to "", state.saveError to state.error)
        assertEquals(1, state.savedCount)
        vm.fileViewerSavedShown(1)

        // The login may be to another account, so what is handed on is taken from its server only as well.
        val shown = checkNotNull(state.content?.origin)
        assertNotNull(ended { vm.downloadFileForExternalApp("/doc", "doc", shown) })
        assertEquals(shown.server, HeldSave.server)
        assertNull(ended { vm.downloadFileForExternalApp("/doc", "doc", FileOrigin(shown.target)) })
        assertEquals(app.localized(R.string.viewer_other_target), state.error)
        vm.clearFileViewerSaveError()
        // The text is read again from its server only. What is read is from where the page leads now.
        vm.setFileViewerDocMode(DocViewMode.SOURCE)
        vm.refreshFileViewer()
        until { !state.refreshing }
        assertEquals("" to "", state.saveError to state.error)
        assertEquals(HostKeys("SHA256:first", null), HeldSave.server)
        assertTrue(sameConnectionTarget(checkNotNull(state.origin).target, target()))

        // The listing is of the login before. Coming back to it loads it again.
        vm.closeFileViewer()
        assertTrue(vm.filesPaused)
        val before = vm.filesState.value.entries
        assertTrue(ended { vm.filesResumeForRecovery(host.id) })
        until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
        assertEquals(app.localized(R.string.files_listing_elsewhere), vm.networkNotice.value)
        assertFalse(vm.filesPaused)
        assertNotEquals(before, vm.filesState.value.entries)
    }

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun anOpenDocumentIsReadAgainAfterALogin(): Unit = runBlocking {
        login(first = true)
        document(host)
        vm.setFileViewerDocMode(DocViewMode.SOURCE)
        // As a text, and as the end of one.
        for (read in listOf({ vm.refreshFileViewer() }, { vm.loadFileViewerTail() }, { vm.refreshFileViewer() })) {
            val shown = state.content
            loginAgain()
            until { vm.filesPaused }
            HeldSave.server = null
            read()
            until { !state.loading && !state.refreshing }
            assertEquals("" to "", state.saveError to state.error)
            assertNotSame(shown, state.content)
            assertEquals(HostKeys("SHA256:first", null), HeldSave.server)
            assertTrue(sameConnectionTarget(checkNotNull(state.origin).target, target()))
        }
        assertNotNull(ended { vm.downloadFileForExternalApp("/doc", "doc", state.content?.origin) })
    }

    /** The page of a large file ended with the login before, while the user was asked whether to read it. */
    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun aLargeFileThatWasAskedAboutIsReadAfterALogin(): Unit = runBlocking {
        login(first = true)
        open(host)
        suspend fun answered(expected: String) {
            HeldSave.large = true
            HeldSave.key = "SHA256:first"
            vm.closeFiles()
            vm.openFiles(host.summary())
            until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
            vm.openFileViewer(vm.filesState.value.entries.single { it.name == "doc" })
            until { state.content != null }
            assertTrue(state.content is RemoteFileContent.ConfirmLargePreview)
            loginAgain()
            until { vm.filesPaused }
            when (expected) {
                "another server" -> HeldSave.key = "SHA256:second"
                elsewhere -> assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
            }
            HeldSave.server = null
            vm.continueFileViewerPreview()
            until { !state.loading }
        }
        answered("")
        assertEquals("" to "", state.saveError to state.error)
        assertTrue(state.content is RemoteFileContent.Text)
        assertEquals(HostKeys("SHA256:first", null), HeldSave.server)
        // Not from another machine, which only the dial tells.
        answered("another server")
        assertNull(state.content)
        assertEquals("another server", state.error)
        assertEquals(HostKeys("SHA256:first", null), HeldSave.server)
        // Without a page to read on, the question stays with what is wrong, and can be answered again.
        answered(elsewhere)
        assertTrue(state.content is RemoteFileContent.ConfirmLargePreview)
        assertEquals("" to app.localized(R.string.viewer_other_target), state.saveError to state.error)
        assertNull(HeldSave.server)
        assertTrue(app.kernelStores.putHost(host, true) is Saved)
        vm.clearFileViewerSaveError()
        vm.continueFileViewerPreview()
        until { !state.loading }
        assertEquals("" to "", state.saveError to state.error)
        assertTrue(state.content is RemoteFileContent.Text)
    }

    /** A document is tried again after a login. The listing under it is of the login before, and waits until it is shown. */
    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun tryingADocumentAgainAfterALoginLeavesTheListingToItsReturn(): Unit = runBlocking {
        login(first = true)
        document(host)
        vm.setFileViewerDocMode(DocViewMode.SOURCE)
        val before = vm.filesState.value
        for (retries in 1..2) {
            loginAgain()
            until { vm.filesPaused }
            ended { vm.retryFileViewer(host.id) }
            until { !state.loading }
            assertEquals("" to "", state.saveError to state.error)
            assertTrue(state.content is RemoteFileContent.Text)
            val under = vm.filesState.value
            assertEquals(before.path to before.entries, under.path to under.entries)
            assertFalse(under.loading)
        }
        vm.closeFileViewer()
        assertTrue("the listing is not taken for one of now", vm.filesPaused)
        assertTrue(ended { vm.filesResumeForRecovery(host.id) })
        until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
        assertEquals("", vm.filesState.value.error)
        assertTrue(sameConnectionTarget(checkNotNull(vm.filesState.value.origin).target, target()))
        assertFalse(vm.filesPaused)
    }

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun nothingElseIsLetPassWithALogin(): Unit = runBlocking {
        login(first = true)
        val proxy = NetworkEntry(name = "Proxy-" + network.name, proxyHost = "proxy.example")
        assertTrue(app.kernelStores.putNetwork(proxy, false) is Saved)
        suspend fun refused(on: Host, change: suspend () -> Unit) {
            document(on)
            change()
            save("B\n")
            until { !state.saving }
            assertEquals(elsewhere, state.saveError)
            assertTrue(state.dirty && HeldSave.saves.tryReceive().isFailure)
            vm.closeFiles()
        }
        refused(host) {
            loginAgain()
            assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
        }
        assertTrue(app.kernelStores.putHost(host, true) is Saved)
        // Its server is not known, so a login is one change too many.
        HeldSave.key = ""
        refused(host.copy(id = host.id + "-2")) { loginAgain() }
        HeldSave.key = "SHA256:first"
        // The revision of a proxy says that the proxy was changed.
        refused(host.copy(id = host.id + "-3", networkId = proxy.id)) {
            assertTrue(ended { app.kernelStores.putNetwork(proxy.copy(password = "another"), true) } is Saved)
        }
        refused(host.copy(id = host.id + "-4")) {
            // The address of the control server can be changed only while nobody is logged in.
            logout()
            val changed = ended { app.kernelStores.putNetwork(stored().copy(controlUrl = "https://control.example"), true) }
            assertTrue(changed.toString(), changed is Saved)
        }
    }

    /** Against disposable servers, reached through the bridge under one address. */
    @Test(timeout = 120_000)
    fun aLoginLeadsBackToTheServerOfTheTextOnly(): Unit = runBlocking {
        val servers = listOf("MOKE_SSH_IT", "MOKE_SSH_IT_JUMP").map { System.getenv(it) }
        assumeTrue(servers.all { it != null })
        val name = "login-${UUID.randomUUID()}.txt"
        login(first = true)
        withTrustedHostKey(KnownHosts.idOf(host.host, host.port, network.id)) {
            relay.server = servers[0]
            open(host)
            assertEquals("", vm.filesState.value.error)
            assertTrue(ended { vm.filesCreateFile(name, vm.filesState.value.origin) })
            suspend fun saved(body: String, count: Int) {
                save(body)
                until { !state.saving }
                assertEquals("" to "", state.saveError to state.error)
                assertEquals(count, state.savedCount)
                vm.fileViewerSavedShown(count)
            }
            saved("first\n", 1)
            loginAgain()
            saved("second\n", 2)

            // Now another machine is at the address, with the same account, file and password.
            loginAgain()
            relay.server = servers[1]
            val other = Host(host = servers[1].substringBeforeLast(':'), port = servers[1].substringAfterLast(':').toInt(), username = "dev", password = "devpass")
            assertTrue(app.kernelStores.putHost(other, false) is Saved)
            withTrustedHostKey(KnownHosts.idOf(other.host, other.port)) {
                KernelFiles(other.summary(), null, app).use { there ->
                    val created = ended { there.createEmptyFile(there.list(there.homePath()).origin, name) }.first
                    val made = created.path
                    try {
                        val asked = CountedAccess.asked.get()
                        val dials = relay.dials.size
                        save("third\n")
                        until { !state.saving }
                        assertEquals(app.localized(R.string.sftp_save_stopped, app.localized(R.string.sftp_save_other_key)), state.saveError)
                        assertTrue(state.dirty)
                        assertEquals(listOf(servers[1]), relay.dials.drop(dials))
                        assertEquals("nothing to log in with was asked for", asked, CountedAccess.asked.get())
                        val content = ended { there.inspectAndRead(made, server = null) } as RemoteFileContent.Text
                        assertEquals("", content.decoded.text)

                        // The right one is back, and so is the way there.
                        relay.server = servers[0]
                        saved("third\n", 3)
                        assertTrue(CountedAccess.asked.get() > asked)
                    } finally {
                        ended { there.deleteListed(made) }
                    }
                }
            }
            vm.setFileViewerDocMode(DocViewMode.SOURCE)
            loginAgain()
            relay.server = servers[1]
            vm.refreshFileViewer()
            until { !state.refreshing }
            assertEquals(app.localized(R.string.sftp_save_other_key), state.saveError)
            relay.server = servers[0]
            vm.refreshFileViewer()
            until { !state.refreshing }
            assertEquals("", state.saveError)
            assertEquals("third\n", (state.content as RemoteFileContent.Text).decoded.text)
            vm.closeFileViewer()
            ended { vm.filesResumeForRecovery(host.id) }
            until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
            assertTrue(ended { vm.filesDelete(vm.filesState.value.entries.single { it.name == name }) })
        }
    }

    /**
     * One address, first with one machine behind it and then with another that holds the same names, as after a server
     * was set up again. What the first one listed is changed on neither.
     */
    @Test(timeout = 180_000)
    fun whatOneMachineListedIsNotChangedOnTheNext() = nextMachine(recorded = true)

    /** The key of the first machine was trusted, but could not be recorded. */
    @Test(timeout = 180_000)
    fun norWithNoRecordOfTheFirstMachine() = nextMachine(recorded = false)

    private fun nextMachine(recorded: Boolean): Unit = runBlocking {
        val servers = listOf("MOKE_SSH_IT", "MOKE_SSH_IT_JUMP").map { System.getenv(it) }
        assumeTrue(servers.all { it != null })
        val id = KnownHosts.idOf(host.host, host.port, network.id)
        val direct = servers.map { Host(host = it.substringBeforeLast(':'), port = it.substringAfterLast(':').toInt(), username = "dev", password = "devpass") }
        for (it in direct) assertTrue(app.kernelStores.putHost(it, false) is Saved)
        login(first = true)
        val questions = CopyOnWriteArrayList<String>()
        val answering = launch(Dispatchers.Default) {
            HostKeyPrompt.pending.collect { if (it != null) { questions += it.target; HostKeyPrompt.resolve(it.id, true) } }
        }
        val pages = direct.map { KernelFiles(it.summary(), null, app) }
        // The write fails, and putting back what was there does not.
        val writes = AtomicInteger()
        if (!recorded) ReflectionHelpers.setField(app.knownHosts, "persist", { edit: SharedPreferences.Editor -> edit.commit() && writes.incrementAndGet() % 2 == 0 })
        suspend fun refresh() {
            val before = list
            vm.filesRefresh()
            until { list !== before && !list.loading }
        }
        try {
            val homes = pages.map { page -> ended { page.homePath() } }
            assertEquals(homes[0], homes[1])
            var opened = false
            for (use in listOf<suspend (RemoteEntry) -> Boolean>({ vm.filesRename(it, it.name + "-renamed") }, { vm.filesDelete(it) })) {
                // Refused before the user cleared the key of the first machine, or after.
                for (cleared in if (recorded) listOf(false, true) else listOf(true)) {
                    val name = "next-${UUID.randomUUID()}.txt"
                    relay.server = servers[0]
                    app.knownHosts.stored(id)?.let { assertTrue(vm.clearFingerprint(host.summary(), it)) }
                    for ((page, home) in pages.zip(homes)) ended { page.createEmptyFile(page.list(home).origin, name) }
                    suspend fun held(by: Int) = ended { pages[by].list(homes[by]) }.entries.map { it.name }.filter { it.startsWith(name) }
                    if (!opened) { open(host); opened = true } else { vm.openFiles(host.summary()) }
                    until { list.path.isNotEmpty() && !list.loading }
                    assertEquals("", list.error)
                    val entry = list.entries.single { it.name == name }
                    val first = app.knownHosts.stored(id)
                    assertEquals(recorded, first != null)

                    relay.lead(servers[1])
                    // As if it was cleared elsewhere. The listing is still there, and any key would do now.
                    if (recorded && cleared) assertEquals(KnownHosts.Commit.Written, app.kernelStores.fingerprint(id, first))
                    questions.clear()
                    val asked = CountedAccess.asked.get()
                    val dials = relay.dials.size
                    assertFalse(ended { use(entry) })
                    assertEquals(app.localized(R.string.files_listing_other_key), list.error)
                    assertEquals("" to emptyList<RemoteEntry>(), list.path to list.entries)
                    assertEquals("it was dialed and turned away", setOf(servers[1]), relay.dials.drop(dials).toSet())
                    assertEquals("nothing to log in with was asked for", asked, CountedAccess.asked.get())
                    assertEquals("nor was the user", emptyList<String>(), questions.toList())
                    assertNull(HostKeyChangePrompt.pending.value)

                    // The user opens it again, and trusts the new key after clearing the old one.
                    if (recorded && !cleared) {
                        refresh()
                        until { HostKeyChangePrompt.pending.value != null }
                        assertEquals(emptyList<RemoteEntry>(), list.entries)
                        ended { vm.clearChangedFingerprint(checkNotNull(HostKeyChangePrompt.pending.value)).join() }
                    }
                    refresh()
                    assertEquals("", list.error)
                    assertEquals(listOf(id), questions.toList())
                    // The new machine is listed now, over a connection that is there, and what is left of before is refused.
                    val now = list.entries.single { it.name == name }
                    assertFalse(ended { use(entry) })
                    assertEquals(app.localized(R.string.files_listing_other_key), list.error)
                    assertEquals(listOf(name), held(0))
                    assertEquals(listOf(name), held(1))
                    // Not so what it listed itself.
                    refresh()
                    assertEquals(now.origin, list.origin)
                    assertTrue(list.error, ended { use(now) })
                    assertEquals(listOf(name), held(0))
                    assertNotEquals(listOf(name), held(1))
                    for ((by, page) in pages.withIndex()) for (left in held(by)) {
                        ended { page.deleteListed(homes[by] + "/" + left) }
                    }
                }
            }
        } finally {
            pages.forEach { it.close() }
            answering.cancel()
        }
    }

    /**
     * What is on show stays there while another machine takes the address over. It is downloaded, and handed to other
     * applications, from where it was read.
     */
    @Test(timeout = 120_000)
    fun aFileOnShowIsDownloadedFromItsServerOnly(): Unit = runBlocking {
        val servers = listOf("MOKE_SSH_IT", "MOKE_SSH_IT_JUMP").map { System.getenv(it) }
        assumeTrue(servers.all { it != null })
        val id = KnownHosts.idOf(host.host, host.port, network.id)
        val direct = servers.map { Host(host = it.substringBeforeLast(':'), port = it.substringAfterLast(':').toInt(), username = "dev", password = "devpass") }
        for (it in direct + host) assertTrue(app.kernelStores.putHost(it, false) is Saved)
        login(first = true)
        val answering = launch(Dispatchers.Default) { HostKeyPrompt.pending.collect { if (it != null) HostKeyPrompt.resolve(it.id, true) } }
        val pages = direct.map { KernelFiles(it.summary(), null, app) }
        val elsewhere = app.localized(R.string.transfer_other_server)
        fun shown() = checkNotNull(state.content)
        suspend fun lead(to: Int) {
            relay.lead(servers[to])
            app.knownHosts.stored(id)?.let { assertTrue(vm.clearFingerprint(host.summary(), it)) }
        }
        suspend fun opened() {
            vm.openFiles(host.summary())
            until { list.path.isNotEmpty() && !list.loading }
        }
        suspend fun read(work: () -> Unit) {
            work()
            until { !state.loading && !state.refreshing && state.content != null }
        }
        suspend fun added(add: () -> Unit): String {
            val before = app.transfers.tasks.value.size
            add()
            until { app.transfers.tasks.value.let { it.size > before && !it.last().active } }
            return app.transfers.tasks.value.last().error
        }
        suspend fun download(content: RemoteFileContent = shown()) = added { vm.downloadViewed(content, null) }
        suspend fun handed(path: String, origin: FileOrigin?) = ended { vm.downloadFileForExternalApp(path, "copy", origin) }
        suspend fun handed(content: RemoteFileContent = shown()) = handed(content.snapshot.path, content.origin)
        val made = mutableListOf<Pair<Int, String>>()
        val requests = app.kernelHost.fileRequests
        app.kernelHost.fileRequests = FileHost(app.viewerFiles, live = { true }, descriptors = NativeDescriptors)
        try {
            val keys = pages.map { page -> ended { page.list(page.homePath()).origin.server } }
            val home = ended { pages[0].homePath() }
            for (body in listOf("text", "\u0000binary")) {
                val name = "shown-${UUID.randomUUID()}"
                for ((at, page) in pages.withIndex()) {
                    val file = ended { page.createEmptyFile(page.list(home).origin, name) }.first
                    made += at to file.path
                    ended { page.saveTextFile(file.path, checkNotNull(file.evidence), "$body $at", DecodedText("", TextCharset.UTF_8, false, LineEnding.LF), false, keys[at]) }
                }
                lead(0)
                opened()
                read { vm.openFileViewer(list.entries.single { it.name == name }) }
                assertEquals(body == "text", shown() is RemoteFileContent.Text)
                assertEquals(keys[0], shown().origin?.server)
                val copy = checkNotNull(handed())
                val entry = list.entries.single { it.name == name }
                lead(1)
                val first = shown()
                assertEquals(elsewhere, download())
                assertNull(handed())
                assertEquals(app.localized(R.string.sftp_save_other_key), state.saveError)
                vm.clearFileViewerSaveError()
                assertSame(first, shown())
                assertEquals("the other application has a file of its own", "$body 0", copy.readText())
                // It is not read again from there either, not even its end.
                for (again in listOf(vm::refreshFileViewer, vm::loadFileViewerTail)) {
                    read { again() }
                    assertEquals(app.localized(R.string.sftp_save_other_key), state.saveError + state.error)
                    assertSame(first, shown())
                    vm.clearFileViewerSaveError()
                }
                // Once it is opened again it is of the next machine.
                opened()
                read { vm.openFileViewer(list.entries.single { it.name == name }) }
                assertEquals(keys[1], shown().origin?.server)
                assertNotEquals(elsewhere, download())
                // A button that was drawn before is still about what was there then.
                assertEquals(elsewhere, download(first))
                assertNull(handed(first))
                vm.clearFileViewerSaveError()
                assertEquals("$body 1", handed()?.readText())
                lead(0)
                assertEquals(elsewhere, download())
                // The first one is back. The page is still with the other one, and lets go of it.
                assertNull(handed(first))
                assertEquals("$body 0", handed(first)?.readText())
                // What is on show is of the other one, and stays.
                read { vm.refreshFileViewer() }
                assertTrue(state.saveError, state.saveError.endsWith(app.localized(R.string.sftp_save_other_key)))
                assertEquals(keys[1], shown().origin?.server)
                // The same goes for what a list shows, and what is open about a list of the other machine goes with it.
                vm.closeFileViewer()
                assertEquals("$body 0", handed(entry.path, entry.origin)?.readText())
                opened()
                relay.lead(servers[1])
                app.knownHosts.stored(id)?.let { assertEquals(KnownHosts.Commit.Written, ended { app.kernelStores.fingerprint(id, it) }) }
                assertNull(handed(entry.path, entry.origin))
                assertEquals(app.localized(R.string.files_listing_other_key), list.error)
                assertEquals("", list.path)
                vm.closeFiles()
            }
            // There are no documents on this side. Whatever gets as far as that was let on to its server.
            // That one is back, and is still the same after a login to the tailnet.
            val waiting = app.transfers.tasks.value.last().id
            loginAgain()
            lead(1)
            ended { app.transfers.retry(waiting) }
            until { app.transfers.tasks.value.none { it.active } }
            assertEquals(app.localized(R.string.transfer_local_unwritable), app.transfers.tasks.value.single { it.id == waiting }.error.lines().last())
            // What is uploaded into a list goes to the server of the list.
            shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
                authority = "documents"
                packageName = "documents"
                name = "documents.Provider"
            })
            opened()
            assertEquals(app.localized(R.string.transfer_local_unreadable), added {
                assertTrue(vm.prepareUpload(list.path, list.origin))
                vm.uploadHere(listOf(Uri.parse("content://documents/upload")))
            }.lines().last())
            // Nothing says where this would be from.
            opened()
            vm.downloadViewed(RemoteFileContent.Binary(RemoteFileSnapshot("/a", "a", 1, 1, false, false, 0, "")), null)
            assertEquals(app.localized(R.string.files_listing_elsewhere), vm.networkNotice.value)
        } finally {
            app.kernelHost.fileRequests = requests
            for ((at, path) in made) runCatching { ended { pages[at].deleteListed(path) } }
            pages.forEach { it.close() }
            answering.cancel()
        }
    }

    /** Descriptors of this process for the kernel to write to: those of the framework are not real here. */
    private object NativeDescriptors : Descriptors {
        private val lib = NativeLibrary.getProcess()
        override fun create(file: File): Int {
            check(file.createNewFile())
            return lib.getFunction("open").invokeInt(arrayOf<Any>(file.path, 1)).also { check(it >= 0) }
        }
        override fun close(fd: Int) { lib.getFunction("close").invokeInt(arrayOf(fd)) }
    }

    /** The local end of a dial: a SOCKS server that leads to [server], whatever address is asked for. */
    private class Relay : AutoCloseable {
        private val local = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val sockets = CopyOnWriteArrayList<Socket>()
        val ticket = """{"addr":"127.0.0.1:${local.localPort}","username":"user","password":"pass"}"""
        val dials = CopyOnWriteArrayList<String>()
        @Volatile var server = ""
        /** Another machine takes the address over. */
        fun lead(to: String) {
            server = to
            sockets.forEach { it.close() }
        }

        init {
            thread(isDaemon = true) {
                while (true) {
                    val peer = try { local.accept() } catch (_: IOException) { return@thread }
                    sockets += peer
                    thread(isDaemon = true) { try { serve(peer) } catch (_: IOException) { peer.close() } }
                }
            }
        }

        private fun serve(peer: Socket) {
            val input = DataInputStream(peer.getInputStream())
            val output = peer.getOutputStream()
            fun skip(bytes: Int) = input.readFully(ByteArray(bytes))
            skip(3)
            output.write(byteArrayOf(5, 2))
            skip(1)
            repeat(2) { skip(input.readUnsignedByte()) }
            output.write(byteArrayOf(1, 0))
            skip(4)
            skip(input.readUnsignedByte())
            skip(2)
            val to = server
            dials += to
            val there = Socket(to.substringBeforeLast(':'), to.substringAfterLast(':').toInt()).also { sockets += it }
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            thread(isDaemon = true) {
                try { there.getInputStream().copyTo(output) } catch (_: IOException) { /* The dial was dropped. */ } finally { peer.close() }
            }
            try { input.copyTo(there.getOutputStream()) } finally { there.close() }
        }

        override fun close() {
            local.close()
            sockets.forEach { it.close() }
        }
    }
}
