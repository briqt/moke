package com.briqt.moke.terminal

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.ui.FilesController
import com.briqt.moke.ui.FilesWork
import com.briqt.moke.ui.MokeActivityFixture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise each transport's owner and the actual approval dialog without a remote login. */
@RunWith(AndroidJUnit4::class)
class AuthenticationOwnerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val host = Host(host = "owner-check.example.test", username = "tester", authType = AuthType.TAILSCALE_SSH)

    private inline fun withApproval(owner: TailscaleSshAuth.Owner, block: (TailscaleSshAuth.Approval) -> Unit) {
        TailscaleSshAuth.approval(host.summary().displayName) { error("Unexpected dialog cancellation") }.use { approval ->
            val release = owner.onCancel(approval::close)
            try {
                block(approval)
            } finally {
                release()
            }
        }
    }

    @Test fun closingSshOwnerBeforeBannerPreventsLatePrompt() {
        assertTrue(TailscaleSshAuth.pending.value.isEmpty())
        val transport = KernelSshTransport(host.summary(), context)
        try {
            withApproval(transport.authenticationOwner) {
                inst.runOnMainSync { transport.close() }
                it.banner("Late approval")
                assertTrue(TailscaleSshAuth.pending.value.isEmpty())
            }
        } finally { transport.close() }
    }

    @Test fun closingFileBrowserDoesNotCancelIndependentConnectionAtSameHost() {
        assertTrue(TailscaleSshAuth.pending.value.isEmpty())
        val browser = KernelFiles(host.summary(), null, context)
        val app = context.applicationContext as com.briqt.moke.MokeApplication
        val access = app.connectionAccess
        val transfer = HostAttempt(app, access, access.bind(com.briqt.moke.data.Route.Ok(host.summary(), null, null))) {}
        try {
            withApproval(browser.authenticationOwner) { browsing ->
                browsing.banner("Browsing")
                val old = TailscaleSshAuth.pending.value.single()
                withApproval(transfer.owner) { independent ->
                    independent.banner("Transferring")
                    assertEquals(2, TailscaleSshAuth.pending.value.size)
                    browser.close()
                    val remaining = TailscaleSshAuth.pending.value.single()
                    assertNotEquals(old.id, remaining.id)
                    assertEquals("Transferring", remaining.message)
                    independent.banner("Still pending")
                    assertEquals("Still pending", TailscaleSshAuth.pending.value.single().message)
                }
            }
        } finally {
            browser.close()
            transfer.cancel()
        }
        assertTrue(TailscaleSshAuth.pending.value.isEmpty())
    }

    @Test fun closingMoshOwnerCancelsEveryPendingCheck() {
        assertTrue(TailscaleSshAuth.pending.value.isEmpty())
        val transport = KernelMoshTransport(host.summary(), context)
        try {
            withApproval(transport.authenticationOwner) { first ->
                first.banner("First")
                withApproval(transport.authenticationOwner) { second ->
                    second.banner("Second")
                    assertEquals(2, TailscaleSshAuth.pending.value.size)
                    inst.runOnMainSync { transport.close() }
                    assertTrue(TailscaleSshAuth.pending.value.isEmpty())
                }
            }
        } finally { transport.close() }
    }

    @Test fun closingOwnerDismissesRealDialog() {
        assertTrue(TailscaleSshAuth.pending.value.isEmpty())
        val transport = KernelSshTransport(host.summary(), context)
        try {
            MokeActivityFixture.open().use { fixture ->
                withApproval(transport.authenticationOwner) { approval ->
                    approval.banner("Check https://login.example.test/check")
                    await("visible authentication target") { hasTarget() }
                    fixture.onActivity { transport.close() }
                    assertTrue(TailscaleSshAuth.pending.value.isEmpty())
                    await("dismissed authentication target") { !hasTarget() }
                }
            }
        } finally { transport.close() }
    }

    @Test fun closingPageCancelsPromptBeforeQueuedIoCleanupCanRun() {
        assertTrue(TailscaleSshAuth.pending.value.isEmpty())
        val pool = Executors.newSingleThreadExecutor()
        val dispatcher = pool.asCoroutineDispatcher()
        val job = SupervisorJob()
        val controller = FilesController(context, CoroutineScope(job + dispatcher))
        val browser = KernelFiles(host.summary(), null, context)
        val field = FilesController::class.java.getDeclaredField("work").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val work = field.get(controller) as FilesWork<KernelFiles>
        work.attach(browser)
        val occupied = CountDownLatch(1)
        val releaseIo = CountDownLatch(1)
        pool.execute { occupied.countDown(); releaseIo.await(10, TimeUnit.SECONDS) }
        try {
            assertTrue(occupied.await(3, TimeUnit.SECONDS))
            // The prompt the page's own dial shows, not a listener of this test's.
            val prompt = browser.authentication.prompt(1uL, host.summary().displayName) {
                error("Unexpected dialog cancellation")
            }
            checkNotNull(prompt).use { approval ->
                approval.banner("Check")
                assertEquals(1, TailscaleSshAuth.pending.value.size)
                inst.runOnMainSync { controller.close() }
                assertTrue("page retirement waited for IO cleanup", TailscaleSshAuth.pending.value.isEmpty())
            }
        } finally {
            releaseIo.countDown()
            controller.close()
            browser.close()
            job.cancel()
            dispatcher.close()
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    private fun hasTarget(): Boolean {
        val root = inst.uiAutomation.rootInActiveWindow ?: return false
        fun visit(node: AccessibilityNodeInfo): Boolean {
            if (node.text?.toString()?.contains(host.host) == true) return true
            for (i in 0 until node.childCount) if (node.getChild(i)?.let(::visit) == true) return true
            return false
        }
        return visit(root)
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out waiting for $label")
    }
}
