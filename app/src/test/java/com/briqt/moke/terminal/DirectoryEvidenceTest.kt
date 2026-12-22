package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.termux.terminal.TerminalEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which rows directory reports vouch for, from the reports' order and rows on one screen. The engine only receives
 * these intervals; pairing reports, another machine's reports and conflicts on one row are decided here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DirectoryEvidenceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun box(path: String) = "file://box$path"
    private fun other(path: String) = "file://other$path"

    /** Intervals the session's own machine vouches for after the reports, each given with its cursor row. */
    private fun vouched(vararg reports: Pair<String, Int>): List<Triple<String, Int, Int>> {
        val controller = TerminalController(app)
        controller.directoryEvidence = { TerminalDirectory.reports("/unused") }
        controller.directoryReportFromTarget = { it.host == "box" }
        val terminal = RecordingTerminal(app)
        val session = HostTerminalSession(terminal, controller)
        try {
            session.updateSize(40, 12, 8, 16)
            val screen = checkNotNull(session.emulator)
            for ((uri, row) in reports) controller.onDirectoryAt(screen, uri, row, 0, false, 0, 0, 0)
            val evidence = TerminalController::class.java.getDeclaredMethod("evidence", TerminalEngine::class.java)
                .apply { isAccessible = true }.invoke(controller, session.emulator) as SelectionEvidence
            return evidence.directories.map { Triple(it.path, it.fromRow, it.untilRow) }
        } finally {
            session.dispose()
        }
    }

    @Test fun reportsPairOnlyWithTheNextReportOfTheSameDirectoryOnTheSameMachine() {
        val conflicts = listOf(other("/projects"), "file://box/%FF", box("/work/b"))
        val cases = listOf(
            // Sealed by two reports of the same directory; output between two directories may belong to either.
            listOf(box("/work/a") to 0, box("/work/a") to 2, box("/work/b") to 4) to listOf(Triple("/work/a", 0, 2)),
            // A later change of directory never reinterprets output already sealed.
            listOf(box("/work/a") to 0, box("/work/a") to 2, box("/work/b") to 4, box("/work/c") to 5) to
                listOf(Triple("/work/a", 0, 2)),
            // Another machine's report is never skipped to pair the reports around it. A login elsewhere that
            // reports nothing, ended before the same directory is reported again, cannot be told apart.
            listOf(box("/w") to 0, other("/w") to 2, box("/w") to 4, box("/w") to 7) to listOf(Triple("/w", 4, 7)),
            // Duplicate identical reports on one prompt row are not a conflict.
            listOf(box("/work/a") to 0, box("/work/a") to 0, box("/work/a") to 2, box("/work/a") to 2) to
                listOf(Triple("/work/a", 0, 2)),
            // A conflict reported on the row that sealed earlier output revokes that interval.
            listOf(box("/work/a") to 0, box("/work/a") to 4, other("/projects") to 4, box("/work/a") to 4) to
                emptyList(),
        ) + conflicts.flatMap { conflict ->
            listOf(
                // A conflict and then the same directory on one row: only output after that row resolves.
                listOf(box("/work/a") to 0, conflict to 4, box("/work/a") to 4, box("/work/a") to 6) to
                    listOf(Triple("/work/a", 4, 6)),
                // Moving the cursor above a conflict never pairs a report before it with a later one.
                listOf(box("/work/a") to 0, conflict to 4, box("/work/a") to 3, box("/work/a") to 5) to
                    listOf(Triple("/work/a", 3, 5)),
            )
        }
        for ((reports, expected) in cases) assertEquals(reports.toString(), expected, vouched(*reports.toTypedArray()))
    }
}
