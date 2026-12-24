package com.briqt.moke.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigatorTest {
    private val nav = Navigator()
    private val asked = mutableListOf<String>()
    private val answers = mutableMapOf<String, (Boolean) -> Unit>()
    private fun draft(name: String) = nav.guard { asked += name; answers[name] = it }

    @Test
    fun everyDraftIsAskedForFromTheTopDown() {
        draft("host")
        val over = draft("network over it")
        var went = 0
        var kept = 0
        nav.ask(kept = { kept++ }) { went++ }
        assertEquals(listOf("network over it"), asked)
        answers.getValue("network over it")(true)
        assertEquals(listOf("network over it", "host"), asked)
        assertEquals(0, went)
        answers.getValue("host")(false)
        assertEquals(0 to 1, went to kept)
        over()
        asked.clear()
        nav.ask { went++ }
        answers.getValue("host")(true)
        assertEquals(1, went)
    }

    @Test
    fun oneQuestionIsOpenAtATimeAndEveryOneIsAnsweredOnce() {
        val said = mutableListOf<String>()
        val end = draft("document")
        nav.ask(kept = { said += "first kept" }) { said += "first" }
        nav.ask(kept = { said += "second kept" }) { said += "second" }
        assertEquals(listOf("document"), asked)
        assertEquals(listOf("second kept"), said)
        val answer = answers.getValue("document")
        end()
        assertEquals("gone before it was answered", listOf("second kept", "first kept"), said)
        answer(true)
        assertEquals(2, said.size)
        nav.ask { said += "third" }
        assertEquals("third", said.last())
    }

    @Test
    fun whatIsUnderWayEndsWhenTheDraftIsKept() = runBlocking {
        nav.clear()
        draft("host")
        val first = async(start = CoroutineStart.UNDISPATCHED) { nav.clear() }
        assertFalse(first.isCompleted)
        answers.getValue("host")(false)
        first.join()
        assertTrue(first.isCancelled)
        val second = async(start = CoroutineStart.UNDISPATCHED) { nav.clear() }
        answers.getValue("host")(true)
        second.join()
        assertFalse(second.isCancelled)
    }

    @Test
    fun onlyAStepThatTakesThePageAwayAsks() {
        nav.go(Screen.Edit(null, Screen.Home))
        draft("host")
        nav.leave { dismissList() }
        assertEquals(emptyList<String>(), asked)
        nav.leave { go(Screen.Home) }
        assertEquals(listOf("host"), asked)
        assertTrue(nav.screen is Screen.Edit)
        answers.getValue("host")(true)
        assertEquals(Screen.Home, nav.screen)
    }
}
