package com.briqt.moke.move

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class MovedOutTest {
    @get:Rule val temporary = TemporaryFolder()

    private var asked = 0
    private val marker by lazy { File(temporary.root, "moved-out") }
    private val shareable = mutableListOf<Boolean>()

    private inner class Side(timeoutMs: Long = 5_000L) : Identities {
        val changes = Changes(timeoutMs)
        val movedOut = MovedOut(marker, changes) { shareable += it; error("whatever comes of it") }
        var busy = false
        var ours = !movedOut.moved
        override suspend fun giveAway(): Boolean {
            check(ours)
            if (!busy) ours = false
            return !busy
        }
        override fun keep() { ours = true }
        /** By another parcel each time, unless [id] says otherwise. */
        suspend fun leave(sum: String, id: String = "${asked++}", inTime: () -> Boolean = { true }, quiet: suspend () -> Boolean = { true },
            now: suspend () -> String) = movedOut.leave(this, id, sum, inTime, quiet) {
            assertFalse("no node writes any more", ours)
            assertFalse("and no change begins", changes.open)
            now()
        }
        val leaving get() = movedOut.state.value

        fun assertAsBefore() {
            assertEquals(Leaving.NOT, leaving)
            assertTrue(ours)
            assertTrue(changes.open)
            assertFalse(marker.exists())
        }
    }

    @Test(timeout = 30_000) fun onlyWhatArrivedAsItIsNowIsHandedOver(): Unit = runBlocking {
        var side = Side()
        side.busy = true
        assertEquals(Exchange.BUSY, side.leave("one") { "one" })
        side.assertAsBefore()
        side.busy = false
        assertEquals(Exchange.CHANGED, side.leave("another") { "one" })
        side.assertAsBefore()
        assertTrue(runCatching { side.leave("one") { throw IOException() } }.isFailure)
        side.assertAsBefore()
        repeat(2) {
            assertEquals(Exchange.DONE, side.leave("one") { "one" })
            assertFalse(side.ours)
            assertFalse(side.changes.open)
            // The next process knows, and a question asked twice is answered twice.
            side = Side()
            assertEquals(Leaving.HANDED_OVER, side.leaving)
            assertFalse(side.changes.open)
        }
        assertEquals(Exchange.CHANGED, side.leave("another") { "one" })
        assertEquals("it stays the other app's", Leaving.HANDED_OVER, side.leaving)
        assertFalse(side.ours)
        assertFalse(side.changes.open)
    }

    @Test(timeout = 30_000) fun oneQuestionIsAnsweredAfterTheOther(): Unit = runBlocking {
        val side = Side()
        val first = CompletableDeferred<String>()
        val order = mutableListOf<String>()
        // Each runs until it has to wait.
        val a = async(start = UNDISPATCHED) { side.leave("one") { order += "a"; first.await() } }
        val b = async(start = UNDISPATCHED) { side.leave("one") { order += "b"; "one" } }
        val gone = launch(start = UNDISPATCHED) { side.movedOut.recover(side) { order += "looked"; true } }
        assertEquals(listOf("a"), order)
        first.complete("changed since")
        assertEquals(Exchange.CHANGED, a.await())
        assertEquals(Exchange.DONE, b.await())
        gone.join()
        assertEquals(listOf("a", "b", "looked"), order)
        side.assertAsBefore()
    }

    @Test(timeout = 30_000) fun noChangeFallsBetweenTheTwoApps(): Unit = runBlocking {
        val side = Side()
        val saved = mutableListOf<String>()
        val save = CompletableDeferred<Unit>()
        launch(start = UNDISPATCHED) { side.changes.ask(Unit) { save.await(); side.changes.follow { saved += "begun before" } } }
        val decide = CompletableDeferred<Unit>()
        val done = async(start = UNDISPATCHED) { side.leave("sum") { saved += "compared"; decide.await(); "sum" } }
        assertEquals("the page is gone at once", Leaving.DECIDING, side.leaving)
        assertEquals("refused", side.changes.ask("refused") { saved += "too late"; "saved" })
        assertEquals(emptyList<String>(), saved)
        save.complete(Unit)
        while (saved.size < 2) kotlinx.coroutines.yield()
        launch(start = UNDISPATCHED) { side.changes.follow { saved += "of a session" } }
        assertEquals(listOf("begun before", "compared"), saved)
        decide.complete(Unit)
        assertEquals(Exchange.DONE, done.await())
        assertEquals("refused", side.changes.ask("refused") { "saved" })
        while (saved.size < 3) kotlinx.coroutines.yield()
        assertEquals("of a session", saved.last())
    }

    @Test(timeout = 30_000) fun aChangeThatDoesNotEndLeavesEverythingAsItWas(): Unit = runBlocking {
        val side = Side(timeoutMs = 50)
        val save = CompletableDeferred<Unit>()
        val change = async(start = UNDISPATCHED) { side.changes.ask("refused") { save.await(); "saved" } }
        assertEquals(Exchange.CHANGED, side.leave("sum") { "sum" })
        side.assertAsBefore()
        save.complete(Unit)
        assertEquals("saved", change.await())
        // Nobody can tell whether something is saved, or nobody answers.
        assertEquals(Exchange.CHANGED, side.leave("sum", quiet = { false }) { "sum" })
        side.assertAsBefore()
        assertEquals(Exchange.CHANGED, side.leave("sum", quiet = { awaitCancellation() }) { "sum" })
        side.assertAsBefore()
        assertEquals("saved", side.changes.ask("refused") { "saved" })
        side.changes.follow { }
        assertEquals(Exchange.DONE, side.leave("sum") { "sum" })
    }

    @Test(timeout = 30_000) fun nothingIsHandedOverOnceNobodyWaitsAnyMore(): Unit = runBlocking {
        val side = Side()
        var inTime = true
        assertEquals("it took too long", Exchange.CHANGED, side.leave("sum", inTime = { inTime }) { inTime = false; "sum" })
        side.assertAsBefore()
        assertEquals("nor is it begun", Exchange.CHANGED, side.leave("sum", inTime = { inTime }) { error("compared") })
        side.assertAsBefore()
        assertEquals("saved", side.changes.ask("refused") { "saved" })
        inTime = true
        assertEquals(Exchange.DONE, side.leave("sum", inTime = { inTime }) { "sum" })
    }

    @Test(timeout = 30_000) fun anAnswerThatGotLostIsGivenOnceMore(): Unit = runBlocking {
        val side = Side()
        assertEquals(Exchange.DONE, side.leave("sum", id = "a") { "sum" })
        // In the next process, and when it is too late for anything else.
        for (again in listOf(side, Side())) assertEquals(Exchange.DONE, again.leave("sum", id = "a", inTime = { false }) { error("compared") })
        assertEquals("another one is", Exchange.CHANGED, side.leave("sum", id = "b", inTime = { false }) { "sum" })
        assertTrue(side.movedOut.arrived("a"))
        assertEquals(Exchange.DONE, side.leave("sum", id = "a", inTime = { false }) { error("compared") })
        assertEquals(Leaving.ARRIVED, Side().leaving)
    }

    @Test(timeout = 30_000) fun onlyWhatWasHandedOverLastArrives(): Unit = runBlocking {
        val side = Side()
        assertFalse("nothing was", side.movedOut.arrived("a"))
        side.assertAsBefore()
        side.leave("one", id = "a") { "one" }
        assertFalse(side.movedOut.arrived("of another time"))
        assertEquals(Leaving.HANDED_OVER, side.leaving)
        repeat(2) { assertTrue(side.movedOut.arrived("a")) }
        assertEquals(Leaving.ARRIVED, Side().leaving)
        side.leave("two", id = "b") { "two" }
        assertEquals("that one is not in place yet", Leaving.HANDED_OVER, Side().leaving)
        assertFalse(side.movedOut.arrived("a"))
        assertEquals(Leaving.HANDED_OVER, Side().leaving)
        assertTrue(Side().movedOut.arrived("b"))
        assertEquals(Leaving.ARRIVED, Side().leaving)
    }

    @Test(timeout = 30_000) fun withoutTheOtherAppThisOneIsUsedAgainUnlessThatOneHadEverything(): Unit = runBlocking {
        var gone = false
        suspend fun Side.recover() = movedOut.recover(this) { gone }
        val side = Side()
        side.recover()
        side.assertAsBefore()
        side.leave("one") { "one" }
        side.recover()
        assertEquals("it may still put it in place", Leaving.HANDED_OVER, side.leaving)
        gone = true
        // The app was closed meanwhile, and finds the other one gone.
        val later = Side()
        later.recover()
        later.assertAsBefore()

        later.leave("two", id = "a") { "two" }
        assertTrue(later.movedOut.arrived("a"))
        later.recover()
        assertEquals(Leaving.ARRIVED, Side().leaving)
        // Installed anew, taken over again and again, and gone before that was in place once more.
        repeat(2) { assertEquals(Exchange.DONE, later.leave("two") { "two" }) }
        Side().run { recover(); assertEquals(Leaving.HANDED_OVER, leaving) }
        assertFalse(later.ours)
        assertFalse(later.changes.open)
    }

    @Test(timeout = 30_000) fun sharingFollowsWhatIsNoted(): Unit = runBlocking {
        val side = Side()
        side.leave("one") { "one" }
        side.movedOut.recover(side) { true }
        assertEquals(listOf(false, true), shareable)
        // A process that ended in between has it made up for by the next one.
        Side().movedOut.matchSharing()
        side.leave("one") { "one" }
        Side().movedOut.matchSharing()
        assertEquals(listOf(false, true, true, false, false), shareable)
    }
}
