package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.SessionListRow
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.SortBy
import org.junit.Assert.assertEquals
import org.junit.Test

class ListProjectionTest {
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
