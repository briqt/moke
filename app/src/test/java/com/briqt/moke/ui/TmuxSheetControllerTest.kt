package com.briqt.moke.ui

import com.briqt.moke.terminal.TmuxUiFixture
import com.briqt.moke.core.uniffi.TmuxPhase as CorePhase
import com.briqt.moke.terminal.TmuxScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

// type: visit-scoped tmux presentation JVM regression tests
class TmuxSheetControllerTest {
    private val source = TmuxScope("target-a", "connection-a", 1)
    private val other = TmuxScope("target-b", "connection-b", 1)
    private val visit = Any()

    private fun automatic(controller: TmuxSheetController = TmuxSheetController()): Pair<TmuxSheetController, TmuxSheetRequest> {
        controller.prepareSelection(source)
        controller.opened(source, visit)
        return controller to controller.request.value!!
    }

    private fun TmuxSheetRequest.visible(
        ready: Boolean = true,
        alive: Boolean = true,
        foreground: Boolean = true,
        source: TmuxScope = this@TmuxSheetControllerTest.source,
        visit: Any = this@TmuxSheetControllerTest.visit,
    ) = visibleFor(source, visit, ready, alive, foreground)

    @Test fun preparedConnectionPresentsCheckingImmediatelyAtDataReady() {
        val controller = TmuxSheetController()
        controller.prepareSelection(source)
        assertNull(controller.request.value)
        controller.opened(source, visit)
        val request = controller.request.value!!
        assertFalse(request.visible(ready = false)) // Includes connection and necessary TOFU.
        assertTrue(request.visible())
        assertFalse(request.visible(alive = false))
    }

    @Test fun readinessDoesNotWaitForFirstObservationAndResultsUpdateInPlace() = runBlocking {
        val (controller, request) = automatic()
        val result = CompletableDeferred<String?>()
        val terminal = TmuxUiFixture(source)
        assertFalse(request.visible(ready = false))
        val read = async(start = CoroutineStart.UNDISPATCHED) { terminal.refresh { result.await() } }
        assertEquals(CorePhase.CHECKING, terminal.state.phase)
        assertNull(terminal.state.snapshot)
        assertTrue(terminal.state.refreshing)
        assertTrue(request.visible(ready = true))
        controller.presented(request)
        val shown = controller.request.value!!
        result.complete(null)
        read.await()
        assertEquals(CorePhase.ERROR, terminal.state.phase)
        assertNull(terminal.state.snapshot)
        assertEquals(shown, controller.request.value)
        assertTrue(shown.visible())
        // A second real read is valid, but neither success nor failure chooses presentation.
        terminal.refresh()
        assertTrue(terminal.state.snapshot?.verified == true)
        assertEquals(shown, controller.request.value)
        controller.dismiss(shown)
        terminal.refresh()
        terminal.close()
        assertNull(controller.request.value)
    }

    @Test fun dismissalBeforeAndAfterReadinessCannotBeReplayed() {
        for (ready in listOf(false, true)) {
            val (controller, request) = automatic()
            assertEquals(ready, request.visible(ready = ready))
            controller.dismiss(request)
            controller.enter(source, visit)
            controller.opened(source, visit)
            assertNull(controller.request.value)
            assertNull(controller.finish(request, other.connectionId))
        }
    }

    @Test fun leavingBeforeOrAfterReadyAndReturningNeverReplays() {
        for (ready in listOf(false, true)) {
            val (controller, request) = automatic()
            assertEquals(ready, request.visible(ready = ready))
            controller.leave(source, visit)
            assertNull(controller.request.value)
            val returning = Any()
            controller.enter(source, returning)
            assertNull(controller.request.value)
            assertFalse(request.visible(visit = returning))
            assertNull(controller.finish(request, other.connectionId))
        }
    }

    @Test fun switchingSessionsRejectsLateResultsAndOldDisposal() {
        val (controller, old) = automatic()
        val otherVisit = Any()
        controller.prepareSelection(other)
        controller.opened(other, otherVisit)
        val current = controller.request.value!!
        controller.leave(source, visit)
        controller.dismiss(old)
        controller.presented(old)
        assertNull(controller.finish(old, other.connectionId))
        assertEquals(current, controller.request.value)
        assertFalse(old.visible(source = other, visit = otherVisit))
        controller.enter(source, Any())
        assertNull(controller.request.value)
    }

    @Test fun equalButDistinctVisitTokensAreDifferentAccessesForTheSameConnection() {
        data class Visit(val id: Int)
        val first = Visit(1)
        val second = Visit(1)
        val controller = TmuxSheetController()
        controller.prepareSelection(source)
        controller.opened(source, first)
        val old = controller.request.value!!
        controller.prepareSelection(source)
        controller.opened(source, second)
        val current = controller.request.value!!
        assertNotEquals(old.serial, current.serial)
        assertFalse(old.visible(visit = second))
        controller.leave(source, first)
        controller.dismiss(old)
        assertNull(controller.finish(old, other.connectionId))
        assertEquals(current, controller.request.value)
        assertNull(controller.finish(current, other.connectionId))
    }

    @Test fun connectionScopeCannotBeSubstitutedByAnEqualIdFromAnotherTargetOrEpoch() {
        val (controller, request) = automatic()
        for (replacement in listOf(source.copy(targetStamp = "edited"), source.copy(networkEpoch = 2))) {
            assertFalse(request.visible(source = replacement))
            controller.invalidate(replacement)
            assertEquals(request, controller.request.value)
        }
    }

    @Test fun lateBackgroundOpeningDoesNotStealCurrentVisitOrReplayOnReturn() {
        val controller = TmuxSheetController()
        controller.prepareSelection(source)
        controller.prepareSelection(other)
        controller.opened(other, visit)
        val current = controller.request.value!!
        controller.opened(source, null)
        assertEquals(current, controller.request.value)
        val returning = Any()
        controller.enter(source, returning)
        assertNull(controller.request.value)
    }

    @Test fun unconsumedOpeningCannotReplayThroughTheSessionList() {
        val controller = TmuxSheetController()
        controller.prepareSelection(source)
        controller.enter(source, visit)
        assertNull(controller.request.value)
        controller.opened(source, visit)
        assertNull(controller.request.value)
    }

    @Test fun backgroundReadinessCannotOpenAPendingSheetAndForegroundDoesNotReplayIt() {
        val (controller, request) = automatic()
        assertFalse(request.visible(foreground = false))
        controller.background(source, visit)
        assertNull(controller.request.value)
        controller.enter(source, visit)
        assertNull(controller.request.value)
        controller.presented(request)
        assertNull(controller.request.value)
    }

    @Test fun backgroundKeepsAnAlreadyVisibleSheetAndItsEditorAlive() {
        val (controller, request) = automatic()
        controller.presented(request)
        val shown = controller.request.value!!
        controller.background(source, visit)
        assertEquals(shown, controller.request.value)
        assertTrue(shown.visible(foreground = false))
        controller.leave(source, visit)
        assertNull(controller.request.value)
    }

    @Test fun presentationReceiptWaitsForActualVisibilityAndCannotReviveBackgroundRequest() = runBlocking {
        val (controller, request) = automatic()
        val visible = MutableStateFlow(false)
        var receipts = 0
        val report = async(start = CoroutineStart.UNDISPATCHED) {
            reportTmuxSheetPresented(visible) { receipts++; controller.presented(request) }
        }
        // Composition/readiness and even an animation target do not establish actual visibility.
        assertTrue(request.visible())
        assertFalse(controller.request.value!!.presented)
        assertEquals(0, receipts)
        controller.background(source, visit)
        assertNull(controller.request.value)
        visible.value = true // A late actual-visibility receipt still has to pass owns().
        report.await()
        assertEquals(1, receipts)
        assertNull(controller.request.value)
        controller.enter(source, visit)
        assertNull(controller.request.value)
    }

    @Test fun cancellingVisibilityObservationBeforeSheetShowsProducesNoReceipt() = runBlocking {
        val (controller, request) = automatic()
        val visible = MutableStateFlow(false)
        var receipts = 0
        val report = async(start = CoroutineStart.UNDISPATCHED) {
            reportTmuxSheetPresented(visible) { receipts++; controller.presented(request) }
        }
        report.cancel()
        report.join()
        visible.value = true
        assertEquals(0, receipts)
        assertFalse(controller.request.value!!.presented)
        controller.background(source, visit)
        assertNull(controller.request.value)
    }

    @Test fun oldVisibilityReceiptCannotMarkANewAccessToTheSameConnectionPresented() = runBlocking {
        val (controller, old) = automatic()
        val visible = MutableStateFlow(false)
        val report = async(start = CoroutineStart.UNDISPATCHED) {
            reportTmuxSheetPresented(visible) { controller.presented(old) }
        }
        controller.leave(source, visit)
        val returning = Any()
        controller.prepareSelection(source)
        controller.opened(source, returning)
        val current = controller.request.value!!
        visible.value = true
        report.await()
        assertSame(current, controller.request.value)
        assertFalse(current.presented)
        controller.background(source, returning)
        assertNull(controller.request.value)
    }

    @Test fun oldVisibilityReceiptCannotUndoAnExplicitDismissal() = runBlocking {
        val (controller, request) = automatic()
        val visible = MutableStateFlow(false)
        val report = async(start = CoroutineStart.UNDISPATCHED) {
            reportTmuxSheetPresented(visible) { controller.presented(request) }
        }
        controller.dismiss(request)
        visible.value = true
        report.await()
        assertNull(controller.request.value)
    }

    @Test fun dataEndRevokesPreparedAndShownChoices() {
        val prepared = TmuxSheetController()
        prepared.prepareSelection(source)
        prepared.dataEnded(source)
        prepared.opened(source, visit)
        assertNull(prepared.request.value)
        for (presented in listOf(false, true)) {
            val (controller, request) = automatic()
            if (presented) controller.presented(request)
            controller.dataEnded(source)
            assertNull(controller.request.value)
            controller.presented(request)
            assertNull(controller.request.value)
        }
    }

    @Test fun reconnectOrCloseInvalidatesPendingAndShownRequests() {
        for (presented in listOf(false, true)) {
            val (controller, request) = automatic()
            if (presented) controller.presented(request)
            controller.invalidate(source)
            controller.opened(source, visit)
            assertNull(controller.request.value)
            assertNull(controller.finish(request, other.connectionId))
            controller.prepareSelection(other)
            val nextVisit = Any()
            controller.opened(other, nextVisit)
            val current = controller.request.value!!
            controller.invalidate(source)
            controller.dismiss(request)
            assertEquals(current, controller.request.value)
        }
    }

    @Test fun connectionFailureRemovesCheckingOverlayAndDoesNotBlockRecovery() {
        val (controller, request) = automatic()
        controller.dataEnded(source)
        assertNull(controller.request.value)
        assertNull(controller.finish(request, other.connectionId))
    }

    @Test fun removedSourcesLoseBothPresentationAndTemporaryOwnership() {
        val (controller, request) = automatic()
        controller.retainSources(setOf(other))
        assertNull(controller.request.value)
        assertNull(controller.finish(request, other.connectionId))
    }

    @Test fun temporarySourceIsDisposedOnlyByItsOwnedSuccessfulChoice() {
        val (controller, request) = automatic()
        assertTrue(controller.owns(request)) // Failure leaves the request/editor untouched.
        assertEquals(source, controller.finish(request, other.connectionId))
        assertNull(controller.finish(request, other.connectionId))
        assertNull(controller.request.value)
    }

    @Test fun selectingTheSourceItselfNeverDisposesIt() {
        val (controller, request) = automatic()
        assertNull(controller.finish(request, source.connectionId))
    }

    @Test fun staleCompletionCannotDisposeAnotherPickersTemporarySource() {
        val (controller, old) = automatic()
        controller.prepareSelection(other)
        val nextVisit = Any()
        controller.opened(other, nextVisit)
        val current = controller.request.value!!
        assertNull(controller.finish(old, other.connectionId))
        controller.dismiss(old)
        assertEquals(current, controller.request.value)
        assertEquals(other, controller.finish(current, "third-connection"))
    }
}
