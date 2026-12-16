package com.briqt.moke.terminal

import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal fun awaitHostKeyPrompt(): HostKeyPrompt.Request = runBlocking {
    withTimeout(5_000) { HostKeyPrompt.pending.filterNotNull().first() }
}

internal fun <T> awaitHostKeyWait(joined: Boolean, start: () -> T): T {
    val events = ArrayBlockingQueue<Boolean>(1)
    HostKeyPrompt.onWaitForTest = { events.offer(it) }
    try {
        val result = start()
        assertEquals(joined, events.poll(5, TimeUnit.SECONDS))
        return result
    } finally {
        HostKeyPrompt.onWaitForTest = null
    }
}

/**
 * 首连指纹确认的等待/回答契约。
 *
 * 校验在连接线程上必须**同步**给出 true/false，答案却只能来自 UI，所以这套握手是安全边界的一部分：
 * 答错一次（比如过期弹窗的答案落到新请求上、或者没人回答时默认放行）都等于静默信任一把陌生密钥。
 */
class HostKeyPromptTest {

    @After
    fun tearDown() {
        HostKeyPrompt.pending.value?.let { HostKeyPrompt.dismiss(it.id) }
        HostKeyPrompt.autoTrust = false
    }

    /** 在后台线程发起一次 ask，返回取答案用的队列。 */
    private fun askAsync(target: String = "example.com:22"): ArrayBlockingQueue<Boolean> {
        val result = ArrayBlockingQueue<Boolean>(1)
        Thread { result.put(HostKeyPrompt.ask(target, "SHA256:abc", "ssh-ed25519").approvedAndReleased()) }.start()
        return result
    }

    private fun HostKeyPrompt.Answer.approvedAndReleased(): Boolean = when (this) {
        is HostKeyPrompt.Answer.Approved -> { close(); true }
        else -> false
    }

    @Test
    fun `信任的回答让校验放行，并清掉待确认状态`() {
        val result = askAsync()
        val req = awaitHostKeyPrompt()
        assertEquals("example.com:22", req.target)
        assertEquals("SHA256:abc", req.fingerprint)

        HostKeyPrompt.resolve(req.id, true)

        assertEquals(true, result.poll(2, TimeUnit.SECONDS))
        assertNull(HostKeyPrompt.pending.value)
    }

    @Test
    fun `取消等于拒绝`() {
        val result = askAsync()
        val req = awaitHostKeyPrompt()
        HostKeyPrompt.dismiss(req.id)
        assertEquals(false, result.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun `过期弹窗的回答不会落到当前请求上`() {
        val result = askAsync()
        val req = awaitHostKeyPrompt()

        // 上一次请求（或任何伪造）的 id：必须被忽略，否则一次陈旧的"信任"就能替新主机放行。
        HostKeyPrompt.resolve(req.id + "-stale", true)
        assertEquals(req, HostKeyPrompt.pending.value)

        HostKeyPrompt.resolve(req.id, false)
        assertEquals(false, result.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun `同一台主机的并发首连共用一次弹窗和同一个答案`() {
        val first = askAsync("same.example:22")
        val req = awaitHostKeyPrompt()
        val second = awaitHostKeyWait(joined = true) { askAsync("same.example:22") }
        // 还是那一个请求，没有第二个弹窗。
        assertEquals(req.id, HostKeyPrompt.pending.value?.id)

        HostKeyPrompt.resolve(req.id, true)

        assertEquals(true, first.poll(2, TimeUnit.SECONDS))
        assertEquals(true, second.poll(2, TimeUnit.SECONDS))
        assertNull(HostKeyPrompt.pending.value)
    }

    @Test
    fun cancellingOneWaiterDoesNotDismissAnotherHandshakesPrompt() {
        val first = askAsync()
        val request = awaitHostKeyPrompt()
        val owner = TailscaleSshAuth.Owner()
        val answer = ArrayBlockingQueue<Boolean>(1)
        try {
            awaitHostKeyWait(joined = true) {
                Thread {
                    answer.put(HostKeyPrompt.ask(request.target, request.fingerprint, request.keyType, owner).approvedAndReleased())
                }.start()
            }
            owner.cancel()
            assertEquals(false, answer.poll(2, TimeUnit.SECONDS))
            assertEquals(request, HostKeyPrompt.pending.value)
            HostKeyPrompt.resolve(request.id, true)
            assertEquals(true, first.poll(2, TimeUnit.SECONDS))
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun `不同主机的首连排队，各自拿到自己的答案`() {
        val first = askAsync("a.example:22")
        val firstReq = awaitHostKeyPrompt()
        // 第二条连接在锁上等着，此时不该抢占弹窗。
        val second = awaitHostKeyWait(joined = false) { askAsync("b.example:22") }
        assertEquals(firstReq.id, HostKeyPrompt.pending.value?.id)

        HostKeyPrompt.resolve(firstReq.id, false)
        assertEquals(false, first.poll(2, TimeUnit.SECONDS))

        val secondReq = awaitHostKeyPrompt()
        assertTrue(secondReq.id != firstReq.id)
        assertEquals("b.example:22", secondReq.target)
        HostKeyPrompt.resolve(secondReq.id, true)
        assertEquals(true, second.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun approvedTargetStaysReservedUntilTheApprovalIsClosed() {
        val approvals = ArrayBlockingQueue<HostKeyPrompt.Answer>(1)
        Thread { approvals.put(HostKeyPrompt.ask("same.example:22", "SHA256:a", "ssh-ed25519")) }.start()
        val request = awaitHostKeyPrompt()
        HostKeyPrompt.resolve(request.id, true)
        val approval = approvals.poll(2, TimeUnit.SECONDS) as HostKeyPrompt.Answer.Approved
        assertNull(HostKeyPrompt.pending.value)

        val committed = java.util.concurrent.atomic.AtomicBoolean(false)
        val later = ArrayBlockingQueue<HostKeyPrompt.Answer>(1)
        try {
            awaitHostKeyWait(joined = false) {
                Thread {
                    val answer = HostKeyPrompt.ask("same.example:22", "SHA256:b", "ssh-ed25519") { !committed.get() }
                    if (answer is HostKeyPrompt.Answer.Approved) answer.close()
                    later.put(answer)
                }.start()
            }
            assertNull(later.poll())
            assertNull(HostKeyPrompt.pending.value)
            committed.set(true)
        } finally {
            approval.close()
        }
        assertEquals(HostKeyPrompt.Answer.Superseded, later.poll(2, TimeUnit.SECONDS))
        assertNull(HostKeyPrompt.pending.value)
    }

}
