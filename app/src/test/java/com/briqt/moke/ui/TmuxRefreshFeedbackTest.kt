package com.briqt.moke.ui

import com.briqt.moke.terminal.TmuxUiFixture
import com.briqt.moke.terminal.attachedFrame
import com.briqt.moke.terminal.TmuxScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

// type: sheet-local tmux refresh feedback regression tests
class TmuxRefreshFeedbackTest {
    private fun withScope(test: (CoroutineScope) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            test(scope)
        } finally {
            scope.cancel()
        }
    }

    @Test fun pendingExplicitRequestShowsFeedbackImmediatelyAndClearsOnCompletion() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val request = Job()
        feedback.refresh { request }
        assertTrue(feedback.refreshing.value)
        assertTrue(request.isActive)
        request.complete()
        assertFalse(feedback.refreshing.value)
    }

    @Test fun alreadyCompletedAndCancelledRequestsCannotLatchFeedbackOrBlockTheNextRefresh() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        for (request in listOf(Job().apply { complete() }, Job().apply { cancel() })) {
            feedback.refresh { request }
            assertFalse(feedback.refreshing.value)
        }
        val next = Job()
        feedback.refresh { next }
        assertTrue(feedback.refreshing.value)
        next.complete()
        assertFalse(feedback.refreshing.value)
    }

    @Test fun duplicateClicksDoNotStartAnotherRequestWhileTheExplicitOneIsPending() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val request = Job()
        var calls = 0
        repeat(3) { feedback.refresh { calls++; request } }
        assertEquals(1, calls)
        assertTrue(feedback.refreshing.value)
        request.complete()
        feedback.refresh { calls++; Job().apply { complete() } }
        assertEquals(2, calls)
        assertFalse(feedback.refreshing.value)
    }

    @Test fun cancellingTheRequestClearsFeedbackWithoutCancellingTheUiScope() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val request = Job()
        feedback.refresh { request }
        request.cancel()
        assertFalse(feedback.refreshing.value)
        assertTrue(scope.coroutineContext[Job]!!.isActive)
        feedback.refresh { Job().apply { complete() } }
        assertFalse(feedback.refreshing.value)
    }

    @Test fun aFailedRequestClearsFeedbackWithoutTurningTheReadIntoAnActionFailure() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val request = CompletableDeferred<Unit>()
        feedback.refresh { request }
        assertTrue(feedback.refreshing.value)
        request.completeExceptionally(IllegalStateException("Controlled read failure"))
        assertFalse(feedback.refreshing.value)
        assertTrue(scope.coroutineContext[Job]!!.isActive)
    }

    @Test fun disposingTheSheetCancelsOnlyItsWaiterAndRejectsStaleClicks() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val request = Job()
        feedback.refresh { request }
        feedback.dispose()
        assertFalse(feedback.refreshing.value)
        assertTrue("Dismissing a sheet must not cancel its view-model read", request.isActive)
        feedback.refresh { error("A disposed sheet cannot request another read") }
        request.complete()
        assertFalse(feedback.refreshing.value)
    }

    @Test fun cancellingTheUiOwnerDoesNotCancelTheViewModelRequest() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val request = Job()
        feedback.refresh { request }
        scope.cancel()
        assertFalse(feedback.refreshing.value)
        assertTrue(request.isActive)
        request.complete()
    }

    @Test fun aCancelledUiScopeNeverStartsAnExplicitRequest() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        scope.cancel()
        feedback.refresh { error("Cancelled UI must not start a request") }
        assertFalse(feedback.refreshing.value)
    }

    @Test fun anOldSheetsLateCompletionCannotClearANewSheetsFeedback() = withScope { scope ->
        val old = TmuxRefreshFeedback(scope)
        val oldRequest = Job()
        old.refresh { oldRequest }
        old.dispose()
        val current = TmuxRefreshFeedback(scope)
        val currentRequest = Job()
        current.refresh { currentRequest }
        oldRequest.complete()
        assertFalse(old.refreshing.value)
        assertTrue(current.refreshing.value)
        currentRequest.complete()
        assertFalse(current.refreshing.value)
    }

    @Test fun coalescingWithAnExistingReadCompletesWithoutWaitingForAnotherRefreshingEdge() = withScope { scope ->
        val feedback = TmuxRefreshFeedback(scope)
        val terminal = TmuxUiFixture(TmuxScope("target", "connection", 1))
        var reply = CompletableDeferred<Unit>()
        var reads = 0
        suspend fun refresh() = terminal.refresh { request ->
            reads++
            reply.await()
            attachedFrame(request)
        }
        val background = scope.launch { refresh() }
        assertTrue(terminal.state.refreshing)
        assertFalse(feedback.refreshing.value)
        feedback.refresh { scope.launch { refresh() } }
        // The hub coalesces the explicit request: its Job is complete, not a new pending read.
        assertFalse(feedback.refreshing.value)
        assertTrue(terminal.state.refreshing)
        assertEquals(1, reads)
        reply.complete(Unit)
        assertTrue(background.isCompleted)
        assertFalse(terminal.state.refreshing)

        reply = CompletableDeferred()
        feedback.refresh { scope.launch { refresh() } }
        assertTrue(terminal.state.refreshing)
        assertTrue(feedback.refreshing.value)
        reply.complete(Unit)
        assertFalse(feedback.refreshing.value)

        // A later polling read cannot restart the previous user request's feedback.
        reply = CompletableDeferred()
        val nextPoll = scope.launch { refresh() }
        assertTrue(terminal.state.refreshing)
        assertFalse(feedback.refreshing.value)
        reply.complete(Unit)
        assertTrue(nextPoll.isCompleted)
        terminal.close()
        assertEquals(3, reads)
        assertFalse(feedback.refreshing.value)
    }
}
