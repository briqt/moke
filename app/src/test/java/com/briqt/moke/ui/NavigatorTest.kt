package com.briqt.moke.ui

import com.briqt.moke.data.NetworkKind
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

    @Test
    fun onceAnotherAppHasTakenOverNoWayLeadsToAChange() {
        val wide = WorkspaceRoom.of(1280, 800, 80 * 6.9f)
        val terminal = Screen.Terminal("a")
        fun forms(back: Screen) = listOf(Screen.Edit("h", back), Screen.NetworkEdit(NetworkKind.PROXY, null, back), Screen.KeyEdit(null, KeyCreateMode.GENERATE, back),
            Screen.SshImport(back))
        for (back in listOf(terminal, Screen.Home)) for (form in forms(back)) {
            nav.moved = false
            nav.change { Workspace() }
            nav.go(form)
            assertEquals(form, nav.screen)
            nav.moved = true
            assertEquals("one that is open is left", back, nav.screen)
            nav.go(form)
            assertEquals("and does not open again", back, nav.screen)
        }
        nav.moved = false
        nav.change { Workspace() }
        nav.go(terminal)
        nav.go(Screen.SshImport(Screen.Edit(null, terminal)))
        nav.moved = true
        assertEquals(terminal, nav.screen)
        // The keys that imported hosts still need are asked for on a page that leads back to no other.
        nav.moved = false
        nav.change { Workspace() }
        nav.go(Screen.SshImportKeys(1, emptyList()))
        nav.moved = true
        assertEquals(Screen.Home, nav.screen)
        // A wide window fills the middle with a page of the settings by itself.
        nav.resize(wide)
        nav.change { select(HomeTab.Settings, wide) }
        assertEquals(HomeTab.Settings to Screen.Home, nav.workspace.tab to nav.screen)
        for (page in listOf(Screen.Networks, Screen.Keys, Screen.Sync, Screen.SyncSetup, Screen.Appearance, Screen.Fonts, Screen.TerminalSettings)) {
            nav.go(page)
            assertEquals(Screen.Home, nav.screen)
        }
        // What was open goes on.
        val document = Screen.FileViewer.FromPanel("h", terminal)
        nav.go(terminal)
        nav.go(document)
        assertEquals(document, nav.screen)
        nav.moved = false
        nav.go(forms(terminal).first())
        assertEquals(forms(terminal).first(), nav.screen)
    }
}
