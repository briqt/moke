package com.briqt.moke.ui

import androidx.compose.runtime.Immutable
import com.briqt.moke.core.uniffi.SshConfigKeyUse
import com.briqt.moke.data.NetworkKind

/** What the list shows, and the entries of the navigation. */
enum class HomeTab { Connections, Sessions, Settings }

/** One page. Several may be on screen at once; which ones is worked out by [Workspace.arrange]. */
sealed interface Screen {
    /** Nothing of its own: the list has the room. */
    data object Home : Screen
    data class Edit(val hostId: String?, val back: Screen = Home) : Screen
    data class Terminal(val sessionId: String, val visit: Any = Any()) : Screen
    data object Appearance : Screen
    data object TerminalSettings : Screen
    data object ExtraKeysSettings : Screen
    data object Fonts : Screen
    data object About : Screen
    data object Licenses : Screen
    data class Diagnostics(val initialReportId: String? = null, val back: Screen = About) : Screen
    data object Networks : Screen
    data object Keys : Screen
    data object Sync : Screen
    data object SyncSetup : Screen
    /** [visit] identifies one opening of the detail page; a restore result is shown only to the same visit. */
    data class SyncBackup(
        val backup: com.briqt.moke.sync.RemoteBackup,
        val visit: String = java.util.UUID.randomUUID().toString(),
    ) : Screen

    /** Resolve the saved row only inside the editor. */
    data class NetworkEdit(val kind: NetworkKind, val entryId: String?, val back: Screen) : Screen
    data class KeyEdit(val entryId: String?, val createMode: KeyCreateMode = KeyCreateMode.GENERATE, val back: Screen = Keys) : Screen

    /** Hosts from an SSH configuration. */
    data class SshImport(val back: Screen) : Screen

    /** The private keys that the [count] hosts just imported still need. */
    data class SshImportKeys(val count: Int, val keys: List<SshConfigKeyUse>) : Screen

    /** The files of a host, looked at without a session. Those of a session are in its [SidePanel]. */
    data class Files(val hostId: String, val back: Screen = Home) : Screen

    /** An open document. Leaving it leads to [back]. */
    sealed interface FileViewer : Screen {
        val hostId: String
        val back: Screen
        val place: FilesPlace

        data class FromFiles(override val back: Files) : FileViewer {
            override val hostId: String get() = back.hostId
            override val place: FilesPlace get() = FilesPlace.OfHost(back.hostId)
        }
        /** Picked from the files beside the terminal of [back]. */
        data class FromPanel(override val hostId: String, override val back: Terminal) : FileViewer {
            override val place: FilesPlace get() = FilesPlace.OfSession(back.sessionId)
        }
        /** A path that was tapped in the terminal of [back]. */
        data class FromTerminal(override val hostId: String, override val back: Terminal, val path: String) : FileViewer {
            override val place: FilesPlace get() = FilesPlace.FromTerminal(back.sessionId)
        }
    }
}

/** The session a page belongs to. */
val Screen.sessionId: String? get() = terminal?.sessionId

/** The terminal a page belongs to, which it may be shown in place of. */
val Screen.terminal: Screen.Terminal? get() = when (this) {
    is Screen.Terminal -> this
    is Screen.FileViewer -> back as? Screen.Terminal
    else -> null
}

/** What can be open beside a terminal, one at a time. */
enum class SidePanel { FILES, FORWARDS }

/** What the window has room for beside a terminal of 80 columns. */
@Immutable
data class WorkspaceRoom(
    /** Without it one page is shown at a time, as on a phone. */
    val panes: Boolean,
    val list: Boolean = false,
    val side: Boolean = false,
    val both: Boolean = false,
    /** For a page that is no terminal, beside its list. */
    val menu: Boolean = false,
) {
    companion object {
        const val RAIL = 72
        const val LIST = 280
        const val SIDE = 300
        const val COLUMNS = 80
        private const val PAGE = 480
        val ONE = WorkspaceRoom(panes = false)

        /** [columns] is the width of 80 columns at the font size in use. */
        fun of(widthDp: Int, heightDp: Int, columns: Float): WorkspaceRoom {
            if (widthDp < 600 || heightDp < 480) return ONE
            val room = widthDp - RAIL
            return WorkspaceRoom(
                panes = true,
                list = room - LIST >= columns,
                side = room - SIDE >= columns,
                both = room - LIST - SIDE >= columns,
                menu = room - LIST >= PAGE,
            )
        }
    }
}

/** One side of the workspace. Only the user decides whether it is [kept]; the rest follows from the room there is. */
@Immutable
data class Edge(
    val kept: Boolean,
    /** Kept, but there is no room for it now. */
    val away: Boolean = false,
    /** Laid over what is in the middle until something is picked or it is dismissed. */
    val over: Boolean = false,
) {
    val docked: Boolean get() = kept && !away
}

enum class Nav { BAR, RAIL, NONE }

/** Where something is: nowhere, beside the others, laid over them, or alone on the page. */
enum class Place { NONE, BESIDE, OVER, WHOLE }

@Immutable
data class PaneLayout(
    val nav: Nav,
    val list: Place,
    val middle: Boolean,
    val side: Place,
    /** The files of a host in the place of the list, beside the document that was picked from them. */
    val filesList: Boolean = false,
    /** Whether the button that opens and closes the list is there. */
    val listButton: Boolean = false,
)

/**
 * What is open, whatever the window shows of it at once. A phone goes through the same state one page at a time.
 * Nothing here touches a session or a connection.
 */
@Immutable
data class Workspace(
    val tab: HomeTab = HomeTab.Connections,
    /** In the middle for hosts and sessions, and the same for the settings. */
    val work: Screen = Screen.Home,
    val settings: Screen = Screen.Home,
    val list: Edge = Edge(kept = true),
    val side: Edge = Edge(kept = false),
    val panel: SidePanel = SidePanel.FILES,
    /** Sessions in the order they were last shown, the latest at the end. */
    val recent: List<String> = emptyList(),
    /** What a session shows in place of its terminal, for when it is shown again. */
    val documents: Map<String, Screen.FileViewer> = emptyMap(),
    /** Where the settings were opened from. */
    private val beforeSettings: HomeTab = HomeTab.Connections,
) {
    val screen: Screen get() = if (tab == HomeTab.Settings) settings else work

    /** Puts [next] in the place of the current page. */
    fun go(next: Screen): Workspace {
        val id = next.sessionId
        if (tab == HomeTab.Settings && id == null) return copy(settings = next)
        return copy(
            tab = if (tab == HomeTab.Settings) beforeSettings else tab,
            settings = if (tab == HomeTab.Settings) Screen.Home else settings,
            work = next,
            recent = if (id == null) recent else recent - id + id,
            documents = when {
                id == null -> documents
                next is Screen.FileViewer -> documents + (id to next)
                else -> documents - id
            },
            list = list.copy(over = false),
            // What lies over one session is not about another.
            side = if (side.over && id != null && id != work.sessionId) Edge(kept = false) else side,
        )
    }

    /** Shows a session as it was left: its terminal, or the document that was open in its place. */
    fun show(sessionId: String): Workspace = go(documents[sessionId] ?: Screen.Terminal(sessionId))

    /** An entry of the navigation. */
    fun select(next: HomeTab, room: WorkspaceRoom): Workspace {
        if (next == HomeTab.Settings) return if (tab == next) this else copy(
            tab = next, beforeSettings = tab, settings = Screen.Home,
            list = list.copy(over = false), side = side.copy(over = false),
        ).fill(room)
        val fromSettings = tab == HomeTab.Settings
        // Back from the settings everything is as it was; another entry opens its list when not docked.
        val base = if (fromSettings) copy(tab = next, settings = Screen.Home).fill(room) else this
        // The files of a host take the place of the list.
        val covers = room.panes && base.work != Screen.Home && !(base.list.docked && hostFiles(base.work) == null)
        return base.copy(
            tab = next,
            list = base.list.copy(over = covers && if (fromSettings) next != beforeSettings else !(list.over && tab == next)),
            side = if (covers) base.side.copy(over = false) else base.side,
        )
    }

    /** The list of hosts, with nothing else open. */
    fun showHosts(room: WorkspaceRoom): Workspace = select(HomeTab.Connections, room).go(Screen.Home)

    /** The button that keeps the list open or closes it. Without room for it, it is only laid over. */
    fun toggleList(room: WorkspaceRoom): Workspace = copy(list = when {
        list.docked -> Edge(kept = false)
        if (side.docked) room.both else room.list -> Edge(kept = true)
        else -> list.copy(over = !list.over)
    })

    /** The choice that was remembered. */
    fun toggleKept(kept: Boolean): Workspace = copy(list = list.copy(kept = kept, away = false, over = false))

    fun dismissList(): Workspace = copy(list = list.copy(over = false))

    /** Opens [next] beside the terminal, or turns to it. The list gives way if the terminal would get too narrow. */
    fun open(next: SidePanel, room: WorkspaceRoom): Workspace {
        if (side.docked || side.over) return copy(panel = next, list = list.copy(over = false))
        val open = copy(panel = next, list = list.copy(over = false))
        return when {
            !room.panes -> open.copy(side = Edge(kept = true, away = true, over = true))
            room.both || room.side && !list.docked -> open.copy(side = Edge(kept = true))
            room.side -> open.copy(side = Edge(kept = true), list = list.copy(away = true, over = false))
            else -> open.copy(side = Edge(kept = true, away = true, over = true))
        }
    }

    /** What had to give way to the panel comes back. */
    fun closePanel(room: WorkspaceRoom): Workspace =
        copy(side = Edge(kept = false), list = if (list.away && room.list) list.copy(away = false) else list)

    /** The window got another size. What is laid over goes, and what has no room goes until there is some again. */
    fun fit(room: WorkspaceRoom, before: WorkspaceRoom? = null): Workspace {
        if (!room.panes) return copy(list = list.copy(over = false), side = side.copy(over = side.over && before?.panes != true))
        val beside = side.kept && room.side
        return copy(
            list = list.copy(away = !(if (beside) room.both else room.list), over = false),
            // On a phone it was all there was to see, so it stays in sight.
            side = side.copy(away = !beside, over = side.over && !beside && before?.panes == false),
        ).fill(room)
    }

    /** With room for several, the middle is not left empty while there is something to put there. */
    private fun fill(room: WorkspaceRoom): Workspace = when {
        !room.panes -> this
        tab == HomeTab.Settings -> if (settings == Screen.Home && room.menu) copy(settings = Screen.Appearance) else this
        work == Screen.Home && recent.isNotEmpty() -> show(recent.last())
        else -> this
    }

    /** [ids] are the sessions there are. A page of one that is gone gives way to where it came from. */
    fun retain(ids: List<String>, room: WorkspaceRoom): Workspace {
        val shown = work.sessionId
        val left = copy(recent = recent.filter { it in ids }, documents = documents.filterKeys { it in ids })
        if (shown == null || shown in ids) return if (ids.isEmpty()) left.copy(side = Edge(kept = false)) else left
        if (ids.isEmpty()) return left.copy(
            tab = if (tab == HomeTab.Settings) tab else HomeTab.Connections,
            beforeSettings = HomeTab.Connections, work = Screen.Home, side = Edge(kept = false),
            list = list.copy(over = false),
        )
        val next = left.copy(work = Screen.Home, side = if (room.panes) side else side.copy(over = false))
        return if (room.panes) next.show(next.recent.lastOrNull() ?: ids.last()).copy(tab = tab, settings = settings) else next
    }

    /**
     * Without the pages that change what the app keeps, once the app with the other package name has taken over.
     * Sessions go on, and so do the files opened from them.
     */
    fun afterMoving(): Workspace = copy(
        settings = Screen.Home,
        work = generateSequence(work, ::openedFrom).firstOrNull {
            it !is Screen.Edit && it !is Screen.NetworkEdit && it !is Screen.KeyEdit && it !is Screen.SshImport && it !is Screen.SshImportKeys
        } ?: Screen.Home,
    )

    /** One step back, or null to leave the app. Pages with a draft ask first, so they never get here. */
    fun back(room: WorkspaceRoom): Workspace? {
        if (list.over) return dismissList()
        if (tab == HomeTab.Settings) {
            settingsParent(settings)?.let { return copy(settings = it) }
            if (settings != Screen.Home && !(room.panes && room.menu)) return copy(settings = Screen.Home)
            return if (room.panes) copy(tab = beforeSettings, settings = Screen.Home) else copy(tab = HomeTab.Connections, settings = Screen.Home)
        }
        return when (val page = work) {
            is Screen.FileViewer -> go(page.back)
            is Screen.Files -> go(page.back)
            is Screen.Edit -> go(page.back)
            is Screen.NetworkEdit -> go(page.back)
            is Screen.KeyEdit -> go(page.back)
            is Screen.SshImport -> go(page.back)
            is Screen.SshImportKeys -> showHosts(room)
            is Screen.Diagnostics -> go(page.back)
            is Screen.Terminal -> when {
                side.over || room.panes && side.docked -> closePanel(room)
                room.panes -> null
                else -> copy(work = Screen.Home)
            }
            else -> if (tab != HomeTab.Connections) copy(tab = HomeTab.Connections) else null
        }
    }

    fun arrange(room: WorkspaceRoom, wide: Boolean): PaneLayout {
        val page = screen
        val session = page.sessionId != null
        if (!room.panes) return when {
            page == Screen.Home -> PaneLayout(if (wide) Nav.RAIL else Nav.BAR, Place.WHOLE, middle = false, side = Place.NONE)
            page is Screen.Terminal && side.over && panel == SidePanel.FILES -> PaneLayout(Nav.NONE, Place.NONE, middle = false, side = Place.WHOLE)
            else -> PaneLayout(Nav.NONE, Place.NONE, middle = true, side = if (page is Screen.Terminal && side.over) Place.OVER else Place.NONE)
        }
        if (page == Screen.Home) return PaneLayout(Nav.RAIL, Place.WHOLE, middle = false, side = Place.NONE)
        if (tab == HomeTab.Settings) return PaneLayout(Nav.RAIL, if (room.menu) Place.BESIDE else Place.NONE, middle = true, side = Place.NONE)
        if (page is Screen.Files || page is Screen.FileViewer.FromFiles) return PaneLayout(
            Nav.RAIL, if (list.over) Place.OVER else Place.NONE, middle = true, side = Place.NONE,
            filesList = page is Screen.FileViewer.FromFiles && room.menu,
        )
        return PaneLayout(
            Nav.RAIL,
            list = if (list.docked) Place.BESIDE else if (list.over) Place.OVER else Place.NONE,
            middle = true,
            side = when {
                !session -> Place.NONE
                side.docked -> Place.BESIDE
                // Under a document that was picked from it, it waits.
                side.over && page is Screen.Terminal -> Place.OVER
                else -> Place.NONE
            },
            listButton = session,
        )
    }
}

/** The files of a host that [screen] is, or was opened from. */
internal fun hostFiles(screen: Screen): Screen.Files? = generateSequence(screen, ::openedFrom).filterIsInstance<Screen.Files>().firstOrNull()

internal fun openedFrom(page: Screen): Screen? = when (page) {
    is Screen.Files -> page.back
    is Screen.FileViewer -> page.back
    is Screen.Edit -> page.back
    is Screen.NetworkEdit -> page.back
    is Screen.KeyEdit -> page.back
    is Screen.SshImport -> page.back
    else -> null
}

/** The settings page [page] belongs under, or null for one that is opened from the menu itself. */
internal fun settingsParent(page: Screen): Screen? = when (page) {
    is Screen.Fonts -> Screen.Appearance
    is Screen.ExtraKeysSettings -> Screen.TerminalSettings
    is Screen.Licenses -> Screen.About
    is Screen.Diagnostics -> page.back
    is Screen.SyncSetup, is Screen.SyncBackup -> Screen.Sync
    is Screen.NetworkEdit -> page.back
    is Screen.KeyEdit -> page.back
    else -> null
}

/** The entry of the settings menu that [page] is under. */
internal fun settingsEntry(page: Screen): Screen = generateSequence(page, ::settingsParent).last()
