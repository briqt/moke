package com.briqt.moke.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTest {
    private val columns = 80 * 6.9f
    private fun room(width: Int, height: Int = 800, columns: Float = this.columns) = WorkspaceRoom.of(width, height, columns)
    private val phone = room(411, 914)
    private val fold = room(841, 674)
    private val small = room(1024, 768)
    private val large = room(1280)

    /** Two sessions, the second in front, on a window of [room]. */
    private fun open(room: WorkspaceRoom, tab: HomeTab = HomeTab.Sessions) =
        Workspace().fit(room).copy(tab = tab).show("a").show("b")

    private fun Workspace.places(room: WorkspaceRoom) = arrange(room, wide = true).let { Triple(it.list, it.middle, it.side) }

    @Test
    fun roomFollowsFromEightyColumns() {
        assertFalse(phone.panes)
        assertFalse("a phone on its side", room(914, 411).panes)
        assertEquals(listOf(false, false, false), listOf(fold.list, fold.side, fold.both))
        assertEquals(listOf(true, true, false), listOf(small.list, small.side, small.both))
        assertEquals(listOf(true, true, true), listOf(large.list, large.side, large.both))
        assertFalse("a larger font needs more", room(1280, columns = 80 * 9f).both)
    }

    @Test
    fun aPanelOpensBesideTheListWhereBothFit() {
        val w = open(large).open(SidePanel.FILES, large)
        assertEquals(Triple(Place.BESIDE, true, Place.BESIDE), w.places(large))
        assertEquals(Triple(Place.BESIDE, true, Place.NONE), w.closePanel(large).places(large))
    }

    @Test
    fun theListGivesWayToAPanelAndComesBack() {
        val w = open(small).open(SidePanel.FORWARDS, small)
        assertEquals(Triple(Place.NONE, true, Place.BESIDE), w.places(small))
        assertTrue("still what the user chose", w.list.kept)
        assertEquals(Place.BESIDE, w.closePanel(small).places(small).first)
    }

    @Test
    fun aListTheUserClosedDoesNotComeBackWithThePanel() {
        val w = open(small).toggleList(small).open(SidePanel.FILES, small).closePanel(small)
        assertEquals(Place.NONE, w.places(small).first)
    }

    @Test
    fun withoutRoomBothAreLaidOverOneAtATime() {
        val w = open(fold)
        assertEquals(Triple(Place.NONE, true, Place.NONE), w.places(fold))
        val list = w.select(HomeTab.Connections, fold)
        assertEquals(Triple(Place.OVER, true, Place.NONE), list.places(fold))
        assertEquals("picking puts it away", Place.NONE, list.show("a").places(fold).first)
        assertEquals("so does the same entry again", Place.NONE, list.select(HomeTab.Connections, fold).places(fold).first)
        assertEquals("there is no room to keep it", Place.NONE, list.toggleList(fold).places(fold).first)
        val beside = open(small).open(SidePanel.FILES, small).toggleList(small)
        assertEquals(Triple(Place.OVER, true, Place.BESIDE), beside.places(small))
        assertEquals(Triple(Place.NONE, true, Place.BESIDE), beside.toggleList(small).places(small))
        assertEquals("with room, the button keeps it", Place.BESIDE, open(large).toggleList(large).select(HomeTab.Connections, large).toggleList(large).places(large).first)
        assertEquals(Triple(Place.NONE, true, Place.OVER), list.open(SidePanel.FILES, fold).places(fold))
    }

    @Test
    fun theListComesOverTheFilesOfAHost() {
        val files = open(large).go(Screen.Files("host"))
        assertEquals(Place.NONE, files.places(large).first)
        val list = files.select(HomeTab.Sessions, large)
        assertEquals(Triple(Place.OVER, true, Place.NONE), list.places(large))
        assertEquals("one step back closes it", files.screen, list.back(large)!!.screen)
        assertEquals(Place.NONE, list.back(large)!!.places(large).first)
    }

    @Test
    fun navigationTurnsTheListAndLeavesTheMiddle() {
        val w = open(large).open(SidePanel.FILES, large).select(HomeTab.Connections, large)
        assertEquals("b", w.screen.sessionId)
        assertEquals(Triple(Place.BESIDE, true, Place.BESIDE), w.places(large))
        assertEquals("connecting several hosts in a row", HomeTab.Connections, w.show("c").tab)
    }

    @Test
    fun theSettingsPutEverythingBackWhenLeft() {
        val w = open(small).open(SidePanel.FILES, small)
        val settings = w.select(HomeTab.Settings, small)
        assertEquals(Screen.Appearance, settings.screen)
        assertEquals(Triple(Place.BESIDE, true, Place.NONE), settings.places(small))
        val left = settings.go(Screen.About).select(HomeTab.Sessions, small)
        assertEquals(listOf(w.work, w.side, w.list, w.tab), listOf(left.work, left.side, left.list, left.tab))
        assertEquals(w.places(small), settings.back(small)!!.places(small))
    }

    @Test
    fun leavingSettingsForAnotherTabOpensTheListWhenNotDocked() {
        val narrow = open(fold).select(HomeTab.Settings, fold)
        val narrowOther = narrow.select(HomeTab.Connections, fold)
        assertEquals(Triple(Place.OVER, true, Place.NONE), narrowOther.places(fold))
        assertEquals(HomeTab.Connections, narrowOther.tab)
        assertEquals("back dismisses the overlaid list first", Triple(Place.NONE, true, Place.NONE), narrowOther.back(fold)!!.places(fold))
        assertEquals("same tab restores without overlay", Triple(Place.NONE, true, Place.NONE), narrow.select(HomeTab.Sessions, fold).places(fold))

        val yielded = open(small).open(SidePanel.FILES, small).select(HomeTab.Settings, small)
        val yieldedOther = yielded.select(HomeTab.Connections, small)
        assertEquals(Triple(Place.OVER, true, Place.BESIDE), yieldedOther.places(small))
        assertEquals(Triple(Place.NONE, true, Place.BESIDE), yieldedOther.back(small)!!.places(small))

        val docked = open(large).select(HomeTab.Settings, large).select(HomeTab.Connections, large)
        assertEquals("docked list turns in place", Triple(Place.BESIDE, true, Place.NONE), docked.places(large))

        val collapsed = open(large).toggleList(large).select(HomeTab.Settings, large)
        val collapsedOther = collapsed.select(HomeTab.Connections, large)
        assertEquals("collapsed list opens over the terminal", Triple(Place.OVER, true, Place.NONE), collapsedOther.places(large))
        assertEquals(Triple(Place.NONE, true, Place.NONE), collapsedOther.back(large)!!.places(large))
        assertEquals(Triple(Place.NONE, true, Place.NONE), collapsed.select(HomeTab.Sessions, large).places(large))
    }

    @Test
    fun eachSessionKeepsWhatItShows() {
        val terminal = Screen.Terminal("b")
        val document = Screen.FileViewer.FromPanel("host", terminal)
        val w = open(large).go(document)
        assertEquals("a", w.show("a").screen.sessionId)
        assertEquals(document, w.show("a").show("b").screen)
        assertTrue("left, it is the terminal again", w.back(large)!!.show("a").show("b").screen is Screen.Terminal)
    }

    @Test
    fun theLastSessionTakesThePanelWithIt() {
        val w = open(large).open(SidePanel.FILES, large)
        val one = w.retain(listOf("a"), large)
        assertEquals("a", one.screen.sessionId)
        assertEquals(Place.BESIDE, one.places(large).third)
        val none = one.retain(emptyList(), large)
        assertEquals(Triple(Place.WHOLE, false, Place.NONE), none.places(large))
        assertEquals(HomeTab.Connections, none.tab)
        assertFalse(none.side.kept)
    }

    @Test
    fun aClosedSessionLeadsBackToWhereItWasOpenedFrom() {
        val fromHosts = Workspace().show("a").show("b").retain(listOf("a"), phone)
        assertEquals(Screen.Home to HomeTab.Connections, fromHosts.screen to fromHosts.tab)
        val fromSessions = open(phone).retain(listOf("a"), phone)
        assertEquals(Screen.Home to HomeTab.Sessions, fromSessions.screen to fromSessions.tab)
        assertEquals("none left", HomeTab.Connections, fromSessions.show("a").retain(emptyList(), phone).tab)
    }

    @Test
    fun backGoesFromTheTopDown() {
        val document = Screen.FileViewer.FromPanel("host", Screen.Terminal("b"))
        var w = open(small).open(SidePanel.FILES, small).go(document).select(HomeTab.Connections, small)
        val steps = generateSequence(w.back(small)) { it.back(small) }.map { it.places(small) to (it.screen is Screen.Terminal) }.toList()
        assertEquals(listOf(
            Triple(Place.NONE, true, Place.BESIDE) to false,
            Triple(Place.NONE, true, Place.BESIDE) to true,
            Triple(Place.BESIDE, true, Place.NONE) to true,
        ), steps)
        w = open(phone).open(SidePanel.FILES, phone).go(document)
        assertEquals(
            listOf(Place.WHOLE to true, Place.NONE to true, Place.NONE to false, Place.NONE to false),
            generateSequence(w.back(phone)) { it.back(phone) }.map { it.places(phone).third to (it.screen is Screen.Terminal) }.toList(),
        )
    }

    @Test
    fun foldingLeavesTheTerminalAndUnfoldingRestoresTheRest() {
        val w = open(large).open(SidePanel.FILES, large)
        for (narrow in listOf(phone, room(800, 1280))) {
            val folded = w.fit(narrow, large)
            assertEquals(Triple(Place.NONE, true, Place.NONE), folded.places(narrow))
            assertEquals(w, folded.fit(large, narrow))
        }
    }

    @Test
    fun filesOpenOnAPhoneStayInSightWhenItUnfolds() {
        val w = open(phone).open(SidePanel.FILES, phone)
        assertEquals(Place.WHOLE, w.places(phone).third)
        assertEquals(Place.OVER, w.fit(fold, phone).places(fold).third)
        assertEquals(Place.BESIDE, w.fit(large, phone).places(large).third)
        assertEquals("closed, they do not come back", Place.NONE, w.closePanel(phone).fit(large, phone).places(large).third)
    }

    @Test
    fun aWiderWindowShowsTheSessionThatWasLeftForTheList() {
        val home = open(phone).back(phone)!!
        assertEquals(Screen.Home, home.screen)
        assertEquals("b", home.fit(large, phone).screen.sessionId)
        assertEquals(Screen.Home, Workspace().fit(large, phone).screen)
    }

    @Test
    fun onAPhoneOnePageShowsAtATime() {
        assertEquals(Nav.BAR, Workspace().arrange(phone, wide = false).nav)
        assertEquals(Nav.RAIL, Workspace().arrange(phone, wide = true).nav)
        assertEquals(Nav.NONE, open(phone).arrange(phone, wide = false).nav)
        assertNull(Workspace().back(phone))
        assertEquals(HomeTab.Connections, Workspace(tab = HomeTab.Sessions).back(phone)!!.tab)
        assertEquals("a sheet over the terminal", Triple(Place.NONE, true, Place.OVER), open(phone).open(SidePanel.FORWARDS, phone).places(phone))
    }

    /** The files of a host take the place of another's, and a form leads back to whatever it was opened over. */
    @Test
    fun whatIsOpenedFromTheListLeadsBackToWhatIsStillThere() {
        val terminal = Screen.Terminal("s")
        val files = Screen.Files("a", terminal)
        val document = Screen.FileViewer.FromFiles(files)
        assertEquals(document, landing(document))
        assertEquals(files, landing(files))
        assertEquals(files, landing(Screen.Edit("b", files)))
        for (page in listOf(terminal, files, document, Screen.Edit("b", document))) assertEquals(terminal, behindFiles(page))
        assertEquals(Screen.Home, behindFiles(Screen.Files("a")))
    }

    @Test
    fun hostsAreImportedFromTheFormAndShownInTheListAfterwards() {
        val form = Screen.Edit(null, landing(open(phone).work))
        val from = open(phone).go(form).go(Screen.SshImport(form))
        assertEquals("back to an empty form", form, from.back(phone)?.work)
        val keys = from.go(Screen.SshImportKeys(1, emptyList()))
        for (room in listOf(phone, large)) {
            val after = checkNotNull(keys.back(room))
            assertEquals(HomeTab.Connections to (Screen.Home as Screen), after.tab to after.work)
        }
    }
}
