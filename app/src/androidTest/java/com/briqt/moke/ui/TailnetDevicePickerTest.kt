package com.briqt.moke.ui

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.TailnetDevice
import com.briqt.moke.ui.theme.MokeTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Production Compose controls with a controlled metadata source; no network or saved user data. */
@RunWith(AndroidJUnit4::class)
class TailnetDevicePickerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val network = NetworkEntry(id = "picker-test-network", name = "Test network", kind = NetworkKind.TAILSCALE)
    private val peer = TailnetDevice("picker-peer", "build-device", "build-device.tailnet.example", listOf("100.64.0.2"), "linux", true, true)

    @Test fun selectingDeviceInHostFormPreservesUsernameAndOnlySavesOnExplicitSave() {
        val saved = AtomicReference<Host?>()
        MokeActivityFixture.open().use { fixture ->
            fixture.onActivity { activity ->
                activity.setContent {
                    MokeTheme {
                        HostEditScreen(
                            initial = Host(username = "operator", networkId = network.id), allHosts = emptyList(),
                            onSave = { saved.set(it); StoreResult.Saved(it) }, onCancel = {}, networks = listOf(network).map { it.summary() },
                            loadDevices = { listOf(peer) },
                        )
                    }
                }
            }
            click(text(R.string.tailnet_choose_device), description = true, phase = "hostForm")
            await("hostForm: visible peer") { hasText(peer.name) }
            assertNull("hostForm: opening picker must not save", saved.get())
            click(peer.name, phase = "hostForm")
            await("hostForm: selected target") { hasText(peer.address) }
            assertNull("hostForm: Selecting a peer must not save or connect", saved.get())
            // The username may be below the IME-clipped viewport; the saved value is the contract.
            click(text(R.string.action_save), phase = "hostForm")
            await("hostForm: explicit save callback") { saved.get() != null }
            assertEquals("hostForm: saved host", peer.address, saved.get()!!.host)
            assertEquals("hostForm: saved networkId", network.id, saved.get()!!.networkId)
            assertEquals("hostForm: saved username", "operator", saved.get()!!.username)
        }
    }

    @Test fun pickerStatesRecoveryCancellationSearchAndLargeFontSelection() {
        val emptyNet = network.copy(id = "picker-empty-network", name = "Empty network")
        val loginNet = network.copy(id = "picker-login-network", name = "Login network")
        val refreshNet = network.copy(id = "picker-refresh-network", name = "Refresh network")
        val cancelFirstNet = network.copy(id = "picker-cancel-first", name = "First network")
        val cancelNextNet = network.copy(id = "picker-cancel-next", name = "Other network")
        val searchNet = network.copy(id = "picker-search-network", name = "Search network")
        val offlineNet = network.copy(id = "picker-offline-network", name = "Offline network")
        val other = peer.copy(id = "other-peer", hostname = "other-device", dnsName = "other.tailnet.example")
        val offline = peer.copy(online = false)

        val currentNetwork = mutableStateOf(emptyNet)
        val fontScale = mutableFloatStateOf(1f)
        val shown = mutableStateOf(true)
        val opened = AtomicInteger()
        val refreshCalls = AtomicInteger()
        val refreshSelected = AtomicReference<TailnetDevice?>()
        val searchSelected = AtomicReference<TailnetDevice?>()
        val offlineSelected = AtomicReference<TailnetDevice?>()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstCompleted = CountDownLatch(1)
        val firstProducedResult = AtomicBoolean(false)

        MokeActivityFixture.open().use { fixture ->
            fixture.onActivity { activity ->
                activity.setContent {
                    val density = LocalDensity.current
                    val activeNetwork = currentNetwork.value
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale.floatValue)) {
                        MokeTheme {
                            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                if (shown.value) {
                                    TailnetDevicePicker(
                                        network = activeNetwork.summary(),
                                        load = { selected ->
                                            when (selected.id) {
                                                emptyNet.id -> emptyList()
                                                loginNet.id -> throw NetworkException("NEEDS_LOGIN", selected, "controlled missing login")
                                                refreshNet.id -> {
                                                    if (refreshCalls.incrementAndGet() == 2) {
                                                        throw NetworkException("INTERNAL", selected, "controlled failure")
                                                    }
                                                    listOf(peer)
                                                }
                                                cancelFirstNet.id -> {
                                                    currentCoroutineContext().job.invokeOnCompletion { firstCompleted.countDown() }
                                                    withContext(Dispatchers.IO) {
                                                        firstStarted.countDown()
                                                        check(releaseFirst.await(15, TimeUnit.SECONDS))
                                                        firstProducedResult.set(true)
                                                        listOf(peer)
                                                    }
                                                }
                                                cancelNextNet.id -> withContext(Dispatchers.IO) { listOf(other) }
                                                searchNet.id -> listOf(peer)
                                                offlineNet.id -> listOf(offline)
                                                else -> error("Unexpected network load: ${selected.id}")
                                            }
                                        },
                                        onSelect = { device ->
                                            when (activeNetwork.id) {
                                                emptyNet.id -> fail("emptyNetwork: Empty network cannot select a device")
                                                loginNet.id -> fail("unregisteredLogin: Unregistered network cannot select a device")
                                                refreshNet.id -> refreshSelected.set(device)
                                                searchNet.id -> searchSelected.set(device)
                                                offlineNet.id -> offlineSelected.set(device)
                                                else -> fail("Unexpected device selection for ${activeNetwork.id}: ${device.id}")
                                            }
                                        },
                                        onOpenNetwork = {
                                            if (activeNetwork.id == loginNet.id) opened.incrementAndGet()
                                            else fail("Unexpected network recovery action for ${activeNetwork.id}")
                                        },
                                        onDismiss = { shown.value = false },
                                    )
                                } else {
                                    Text(PICKER_CLOSED_SENTINEL)
                                }
                            }
                        }
                    }
                }
            }

            try {
                // Phase 1: Empty network still explains manual address entry.
                await("emptyNetwork: honest empty state") { names(emptyNet) && hasText(text(R.string.tailnet_devices_empty)) }
                assertNotNull("emptyNetwork: search field must remain available", find(text(R.string.tailnet_search_devices)))

                // Phase 2: Unregistered network offers its existing login recovery.
                fixture.onActivity { currentNetwork.value = loginNet }
                val action = text(recoveryActionLabel(RecoveryKind.LOGIN_NETWORK))
                await("unregisteredLogin: login recovery action") { names(loginNet) && hasText(action) }
                click(action, phase = "unregisteredLogin")
                assertEquals("unregisteredLogin: login recovery callback count", 1, opened.get())

                // Phase 3: Failed refresh cannot select stale results and retry recovers.
                fixture.onActivity { currentNetwork.value = refreshNet }
                await("failedRefreshAndRetry: initial peer") { refreshCalls.get() == 1 && names(refreshNet) && hasText(peer.name) }
                click(text(R.string.action_refresh), description = true, phase = "failedRefreshAndRetry")
                val staleNotice = text(R.string.tailnet_devices_stale)
                var lastState = "not polled"
                await("failedRefreshAndRetry: failed refresh with disabled stale row", detail = { lastState }) {
                    val root = inst.uiAutomation.rootInActiveWindow
                    if (root == null) {
                        lastState = "calls=${refreshCalls.get()}, activeWindow=null"
                        return@await false
                    }
                    val staleNode = findIn(root, staleNotice)
                    val staleVisible = staleNode?.isVisibleToUser == true
                    val staleState = when {
                        staleNode == null -> "missing"
                        staleVisible -> "visible"
                        else -> "present(visible=false)"
                    }
                    val row = findIn(root, peer.name)
                    if (row == null) {
                        lastState = "calls=${refreshCalls.get()}, staleNotice=$staleState, row=missing"
                        return@await false
                    }
                    val chain = ancestorStates(row)
                    val clickableAncestor = chain.firstOrNull { it.clickable }
                    lastState = "calls=${refreshCalls.get()}, staleNotice=$staleState, row=${formatAncestorStates(chain)}"
                    staleVisible && clickableAncestor != null && !clickableAncestor.enabled
                }
                assertNull("failedRefreshAndRetry: Stale refresh must not trigger selection", refreshSelected.get())
                click(text(R.string.action_retry), phase = "failedRefreshAndRetry")
                await("failedRefreshAndRetry: retry succeeded") { refreshCalls.get() == 3 && !hasText(staleNotice) }
                click(peer.name, phase = "failedRefreshAndRetry")
                await("failedRefreshAndRetry: fresh peer selected") { refreshSelected.get() == peer }

                // Phase 4: Cancelled load cannot populate the next network.
                fixture.onActivity { currentNetwork.value = cancelFirstNet }
                assertTrue("cancelledLoad: first load started", firstStarted.await(5, TimeUnit.SECONDS))
                fixture.onActivity { currentNetwork.value = cancelNextNet }
                await("cancelledLoad: new network result") { names(cancelNextNet) && hasText(other.name) }
                releaseFirst.countDown()
                assertTrue("cancelledLoad: cancelled loader coroutine completed", firstCompleted.await(5, TimeUnit.SECONDS))
                assertTrue("cancelledLoad: cancelled loader timed out before producing late result", firstProducedResult.get())
                inst.waitForIdleSync()
                assertTrue("cancelledLoad: new network row must remain visible", names(cancelNextNet) && hasText(other.name))
                assertFalse("cancelledLoad: Cancelled request must not replace the new network", hasText(peer.name))

                // Phase 5: Search empty state and cancel do not select a device.
                fixture.onActivity { currentNetwork.value = searchNet }
                await("searchEmptyAndCancel: visible peer") { names(searchNet) && hasText(peer.name) }
                setSearch("not-a-device", phase = "searchEmptyAndCancel")
                await("searchEmptyAndCancel: search empty state") { hasText(text(R.string.tailnet_devices_no_matches)) }
                assertNull("searchEmptyAndCancel: empty search must not select", searchSelected.get())
                click(text(R.string.tailnet_devices_clear_search), description = true, phase = "searchEmptyAndCancel")
                await("searchEmptyAndCancel: cleared search") { hasText(peer.name) }
                assertTrue("searchEmptyAndCancel: back", inst.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                await("searchEmptyAndCancel: picker dismissed") {
                    !shown.value && inst.uiAutomation.rootInActiveWindow?.let { root ->
                        findIn(root, PICKER_CLOSED_SENTINEL) != null && findIn(root, searchNet.name) == null
                    } == true
                }
                assertNull("searchEmptyAndCancel: close must not select", searchSelected.get())

                // Phase 6: Offline devices remain selectable at large font without claiming login access.
                fixture.onActivity {
                    fontScale.floatValue = 2f
                    currentNetwork.value = offlineNet
                    shown.value = true
                }
                await("offlineLargeFont: offline status") { names(offlineNet) && hasText(text(R.string.tailnet_device_offline)) }
                assertTrue("offlineLargeFont: offline peer name must be visible", hasText(peer.name))
                click(peer.name, phase = "offlineLargeFont")
                await("offlineLargeFont: offline selected") { offlineSelected.get() == offline }
            } finally {
                releaseFirst.countDown()
            }
        }
    }

    private data class NodeState(val depth: Int, val enabled: Boolean, val clickable: Boolean)

    private fun text(id: Int) = context.getString(id)
    private fun find(value: String, description: Boolean = false, actionable: Boolean = false): AccessibilityNodeInfo? {
        val root = inst.uiAutomation.rootInActiveWindow ?: return null
        return findIn(root, value, description, actionable)
    }
    private fun findIn(
        root: AccessibilityNodeInfo,
        value: String,
        description: Boolean = false,
        actionable: Boolean = false,
    ): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo, exact: Boolean): AccessibilityNodeInfo? {
            val content = (if (description) node.contentDescription else node.text)?.toString()
            val matches = if (description || exact) content == value else content?.contains(value) == true
            if (matches && (!actionable || clickable(node))) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, exact)?.let { found -> return found } }
            return null
        }
        return visit(root, true) ?: if (description) null else visit(root, false)
    }
    private fun hasText(value: String) = find(value) != null
    /** The line below the title is read as a whole. */
    private fun names(network: NetworkEntry) = find(network.name, description = true) != null
    private fun ancestorStates(node: AccessibilityNodeInfo): List<NodeState> {
        val states = mutableListOf<NodeState>()
        var current: AccessibilityNodeInfo? = node
        repeat(6) { depth ->
            val target = current ?: return states
            states += NodeState(depth = depth, enabled = target.isEnabled, clickable = target.isClickable)
            current = target.parent
        }
        return states
    }
    private fun formatAncestorStates(states: List<NodeState>): String =
        states.joinToString(" -> ", prefix = "[", postfix = "]") {
            "d${it.depth}(enabled=${it.enabled},clickable=${it.clickable})"
        }
    private fun clickable(node: AccessibilityNodeInfo): Boolean =
        ancestorStates(node).firstOrNull { it.clickable }?.enabled == true
    private fun click(value: String, description: Boolean = false, phase: String) {
        var target: AccessibilityNodeInfo? = null
        await("$phase: actionable control: $value") {
            target = find(value, description, actionable = true)
            target != null
        }
        var node = checkNotNull(target)
        repeat(6) {
            if (node.isClickable) {
                assertTrue("$phase: Control must be enabled: $value", node.isEnabled)
                assertTrue("$phase: Click rejected: $value", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                inst.waitForIdleSync()
                return
            }
            node = node.parent ?: throw AssertionError("$phase: No actionable parent: $value")
        }
        fail("$phase: No actionable parent: $value")
    }
    private fun setSearch(value: String, phase: String) {
        fun editable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isEditable) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { editable(it)?.let { found -> return found } }
            return null
        }
        var field: AccessibilityNodeInfo? = null
        await("$phase: search editor") {
            field = inst.uiAutomation.rootInActiveWindow?.let(::editable)
            field != null
        }
        assertTrue("$phase: failed to set search text", checkNotNull(field).performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) },
        ))
        inst.waitForIdleSync()
    }
    private fun await(label: String, detail: () -> String? = { null }, predicate: () -> Boolean) {
        MokeActivityFixture.await(label = label, detail = detail, predicate = predicate)
    }

    private companion object {
        const val PICKER_CLOSED_SENTINEL = "picker-closed"
    }
}
