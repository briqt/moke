package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.ListProjection
import com.briqt.moke.core.uniffi.ListSection
import com.briqt.moke.core.uniffi.ReorderList
import com.briqt.moke.core.uniffi.SessionListRow
import com.briqt.moke.core.uniffi.commitListOrder
import com.briqt.moke.core.uniffi.mergeGroupDrag
import com.briqt.moke.core.uniffi.projectHosts
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.SortBy
import org.junit.Assert.assertEquals
import org.junit.Test

class ListProjectionTest {
    private fun csv(value: String) = if (value.isEmpty()) emptyList() else value.split(',')
    private fun indices(value: String) = csv(value).map { it.toUInt() }

    private fun expected(fields: List<String>) = ListProjection(
        grouped = fields[0].toBooleanStrict(),
        sections = fields.drop(2).map {
            val (key, label, rows) = it.split('=')
            ListSection(key, label, indices(rows))
        },
        dragBase = indices(fields[1]),
    )

    @Test fun listSnapshotsAndDragCommits() {
        val rows = mutableListOf<SessionListRow>()
        val lines = checkNotNull(javaClass.getResource("/lists/lists.tsv")).readText().lines()
        for (line in lines.drop(1).filter(String::isNotEmpty)) {
            val f = line.replace("\\0", "\u0000").split('\t')
            when (f[0]) {
                "row" -> {
                    val r = csv(f[1])
                    fun optional(i: Int) = r[i].takeUnless { it == "-" }
                    rows += SessionListRow(r[0], r[1], r[2], optional(3), optional(4), optional(5), r[6].toLong(), r[7].toLong())
                }
                "sessions" -> assertEquals(line, expected(f.drop(4)),
                    sessionProjection(rows, GroupBy.valueOf(f[1]), SortBy.valueOf(f[2]), csv(f[3])))
                "hosts" -> assertEquals(line, expected(f.drop(3)), projectHosts(csv(f[1]), csv(f[2])))
                "drag" -> assertEquals(line, csv(f[4]), mergeGroupDrag(csv(f[1]), csv(f[2]), csv(f[3])))
                "commit" -> {
                    assertEquals(line, indices(f[3]), commitListOrder(ReorderList.HOSTS, csv(f[1]), csv(f[2])))
                    assertEquals(line, indices(f[4]), commitListOrder(ReorderList.SESSIONS, csv(f[1]), csv(f[2])))
                }
                else -> error(line)
            }
        }
    }

    @Test fun groupedDragUsesCurrentMembersAndDisplayedOrder() {
        val ids = listOf("a", "b", "c", "d")
        val rows = listOf("x", "y", "x", "y").mapIndexed { index, label ->
            SessionListRow(label, "", "", null, null, null, 0, index.toLong())
        }
        val sorted = sessionProjection(rows, GroupBy.HOST, SortBy.UPDATED, emptyList())
        val x = sorted.groups(ids).first()
        assertEquals(listOf("c", "a"), x.items)
        val drag = listOf("d", "a", "gone", "c")
        assertEquals(listOf("a", "c", "d", "b"), sorted.dragOrder(ids, x.key, drag))
        val manual = sessionProjection(rows, GroupBy.HOST, SortBy.MANUAL, emptyList())
        assertEquals(ids, manual.dragOrder(ids, x.key, drag))
        assertEquals(ids, manual.dragOrder(ids, "gone", drag))
    }
}
