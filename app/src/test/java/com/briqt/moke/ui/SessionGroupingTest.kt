package com.briqt.moke.ui

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import com.briqt.moke.core.uniffi.SessionListRow
import com.briqt.moke.core.uniffi.mergeGroupDrag
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.SortBy
import com.briqt.moke.data.summary
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionGroupingTest {
    private fun sessionGroupLabel(
        groupBy: GroupBy,
        host: HostSummary,
        targetKey: String,
        directoryPath: String? = null,
        directoryTargetKey: String? = null,
        directoryTargetLabel: String? = null,
    ) = sessionProjection(
        listOf(SessionListRow(host.displayName, host.group, targetKey, directoryPath,
            directoryTargetKey, directoryTargetLabel, 0, 0)),
        groupBy, SortBy.MANUAL, emptyList(),
    ).sections.single()

    private fun mergeSessionOrder(current: List<String>, requested: List<String>) =
        mergeGroupDrag(current, current, requested)

    private val host = Host(id = "one", label = "Work", host = "host.example", username = "user", group = "Manual")

    @Test fun `missing directory has only the host label and not the manual group`() {
        val result = sessionGroupLabel(GroupBy.PROJECT, host.summary(), "target")
        assertEquals("Work", result.label)
        assertNotEquals(sessionGroupLabel(GroupBy.CONNECTION, host.summary(), "target").key, result.key)
    }

    @Test fun `project uses the complete directory and target scope`() {
        val first = sessionGroupLabel(GroupBy.PROJECT, host.summary(), "target", "/one/project")
        assertEquals("Work /one/project", first.label)
        assertNotEquals(first.key, sessionGroupLabel(GroupBy.PROJECT, host.summary(), "target", "/two/project").key)
        assertNotEquals(first.key, sessionGroupLabel(GroupBy.PROJECT, host.summary(), "other-account", "/one/project").key)
        assertEquals(first.key, sessionGroupLabel(GroupBy.PROJECT, host.copy(label = "Renamed").summary(), "target", "/one/project").key)
    }

    @Test fun `reported context does not borrow the outer host label or target`() {
        val report = sessionGroupLabel(GroupBy.PROJECT, host.summary(), "outer", "/work", "report-inner", "inner.example")
        assertEquals("inner.example /work", report.label)
        assertNotEquals(report.key, sessionGroupLabel(GroupBy.PROJECT, host.summary(), "outer", "/work").key)
    }

    @Test fun `directory keys cannot collide through punctuation or separators`() {
        assertNotEquals(
            sessionGroupLabel(GroupBy.PROJECT, host.summary(), "one|two", "/path").key,
            sessionGroupLabel(GroupBy.PROJECT, host.summary(), "one", "/two|path").key,
        )
    }

    @Test fun `saved project selection now means directory and manual grouping remains available`() {
        assertEquals(GroupBy.PROJECT, GroupBy.fromName("PROJECT", GroupBy.NONE))
        assertEquals("Manual", sessionGroupLabel(GroupBy.CONNECTION, host.summary(), "target").label)
        assertEquals(GroupBy.HOST, GroupBy.fromName("HOST", GroupBy.PROJECT))
        assertEquals(GroupBy.NONE, GroupBy.fromName("NONE", GroupBy.PROJECT))
    }

    @Test fun `drag snapshot excludes deleted IDs and preserves newly added items`() {
        assertEquals(listOf("c", "new", "a", "other"),
            mergeSessionOrder(listOf("a", "new", "c", "other"), listOf("c", "deleted", "a", "c")))
    }

    @Test fun `empty or unrelated drag snapshot leaves live order unchanged`() {
        assertEquals(listOf("a", "b"), mergeSessionOrder(listOf("a", "b"), listOf("deleted")))
        assertEquals(listOf("a", "b"), mergeSessionOrder(listOf("a", "b"), emptyList()))
    }

    private fun row(name: String, group: String = "", path: String? = null) =
        SessionListRow(name, group, name, path, null, null, 0, 0)

    @Test fun `host grouping omits headers for single-row hosts without footers`() {
        val ids = listOf("s1", "s2", "s3", "s4", "s5")
        val rows = listOf("h1", "h2", "h3", "h4", "h5").map { row(it) }
        val projection = sessionProjection(rows, GroupBy.HOST, SortBy.CREATED, emptyList())
        val groups = projection.sessionGroups(ids, GroupBy.HOST)

        assertEquals(5, groups.size)
        assertTrue(groups.all { !it.showHeader })
        val headers = groups.headerLabels(projection.grouped, "Ungrouped") { it }
        ids.forEach { assertNull(headers[it]) }
    }

    @Test fun `host grouping shows header once a host has two sessions or a footer`() {
        val ids = listOf("a1", "b1", "a2", "c1")
        val rows = listOf(row("web-01"), row("nas"), row("web-01"), row("db-01"))
        val projection = sessionProjection(rows, GroupBy.HOST, SortBy.MANUAL, emptyList())
        val dbKey = projection.sections.first { it.label == "db-01" }.key
        val groups = projection.sessionGroups(ids, GroupBy.HOST, hasFooter = { it == dbKey })

        assertEquals(listOf("web-01", "nas", "db-01"), groups.map { it.label })
        assertTrue(groups[0].showHeader)
        assertFalse(groups[1].showHeader)
        assertTrue(groups[2].showHeader)

        val headers = groups.headerLabels(projection.grouped, "Ungrouped") { it }
        assertEquals("web-01", headers["a1"])
        assertEquals("web-01", headers["a2"])
        assertNull(headers["b1"])
        assertEquals("db-01", headers["c1"])
    }

    @Test fun `project and connection groupings always keep headers for single-row groups`() {
        val ids = listOf("s1", "s2")
        val rows = listOf(row("web-01", group = "Prod", path = "/srv"), row("nas", group = ""))

        val projectProj = sessionProjection(rows, GroupBy.PROJECT, SortBy.MANUAL, emptyList())
        val projectGroups = projectProj.sessionGroups(ids, GroupBy.PROJECT)
        assertTrue(projectGroups.all { it.showHeader })
        assertEquals(
            mapOf("s1" to "web-01 /srv", "s2" to "nas"),
            projectGroups.headerLabels(projectProj.grouped, "Ungrouped") { it },
        )

        val connProj = sessionProjection(rows, GroupBy.CONNECTION, SortBy.MANUAL, emptyList())
        val connGroups = connProj.sessionGroups(ids, GroupBy.CONNECTION)
        assertTrue(connGroups.all { it.showHeader })
        assertEquals(
            mapOf("s1" to "Prod", "s2" to "Ungrouped"),
            connGroups.headerLabels(connProj.grouped, "Ungrouped") { it },
        )

        val noneProj = sessionProjection(rows, GroupBy.NONE, SortBy.MANUAL, emptyList())
        val noneGroups = noneProj.sessionGroups(ids, GroupBy.NONE)
        assertFalse(noneGroups.single().showHeader)
        assertEquals(mapOf("s1" to null, "s2" to null), noneGroups.headerLabels(noneProj.grouped, "Ungrouped") { it })
    }

    @Test fun `headerless single-item groups swap positions with both headered and headerless groups`() {
        val groups = listOf(
            ReorderGroup("web", listOf("a1", "a2"), label = "web-01", showHeader = true),
            ReorderGroup("nas", listOf("b1"), label = "nas", showHeader = false),
            ReorderGroup("db", listOf("c1"), label = "db-01", showHeader = false),
        )
        val anchorOf: (ReorderGroup<String>) -> String? = { it.dragAnchor({ id -> id }, it.showHeader) }
        assertEquals(headerKeyOf("web"), anchorOf(groups[0]))
        assertEquals("b1", anchorOf(groups[1]))
        assertEquals("c1", anchorOf(groups[2]))

        // Drag headerless "nas" above headered "web".
        val nasFirst = groups.moveGroupByAnchor("b1", headerKeyOf("web"), anchorOf)
        assertEquals(listOf("nas", "web", "db"), nasFirst.map { it.key })

        // Drag headered "web" below headerless "db".
        val webLast = nasFirst.moveGroupByAnchor(headerKeyOf("web"), "c1", anchorOf)
        assertEquals(listOf("nas", "db", "web"), webLast.map { it.key })

        // Drag headerless "db" onto headerless "nas".
        val dbFirst = webLast.moveGroupByAnchor("c1", "b1", anchorOf)
        assertEquals(listOf("db", "nas", "web"), dbFirst.map { it.key })
    }

    @Test fun `default session grouping is host while saved selections remain intact`() = runBlocking {
        val tempDir = Files.createTempDirectory("moke-group-default").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { File(tempDir, "settings.preferences_pb") },
            )
            val store = SettingsStore(tempDir, dataStore)
            assertEquals(GroupBy.HOST, SettingsStore.DEFAULT_SESSION_GROUP_BY)
            assertEquals(GroupBy.HOST, store.sessionGroupBy.first())

            store.setSessionGroupBy(GroupBy.PROJECT)
            assertEquals(GroupBy.PROJECT, store.sessionGroupBy.first())

            store.setSessionGroupBy(GroupBy.NONE)
            assertEquals(GroupBy.NONE, store.sessionGroupBy.first())
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
