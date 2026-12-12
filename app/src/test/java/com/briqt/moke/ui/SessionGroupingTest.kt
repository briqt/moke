package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.SessionListRow
import com.briqt.moke.core.uniffi.mergeGroupDrag
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.SortBy
import com.briqt.moke.data.summary
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.Host
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
}
