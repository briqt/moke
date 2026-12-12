package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.ListProjection
import com.briqt.moke.core.uniffi.SessionGrouping
import com.briqt.moke.core.uniffi.SessionListRow
import com.briqt.moke.core.uniffi.SessionSort
import com.briqt.moke.core.uniffi.mergeGroupDrag
import com.briqt.moke.core.uniffi.projectSessions
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.SortBy
import com.briqt.moke.terminal.SessionDirectory
import com.briqt.moke.terminal.TermSession

internal fun TermSession.listRow(directory: SessionDirectory?) = SessionListRow(
    host.displayName, host.group, scopeKey.targetStamp,
    directory?.path, directory?.targetKey, directory?.targetLabel,
    startedAt, lastActivityAt,
)

internal fun sessionProjection(
    rows: List<SessionListRow>,
    groupBy: GroupBy,
    sortBy: SortBy,
    groupOrder: List<String>,
): ListProjection = projectSessions(
    rows, SessionGrouping.valueOf(groupBy.name), SessionSort.valueOf(sortBy.name), groupOrder,
)

internal fun <T> ListProjection.groups(items: List<T>): List<ReorderGroup<T>> =
    sections.map { section ->
        ReorderGroup(section.key, section.rows.map { items[it.toInt()] }, section.label)
    }

/** Resolve indices against the same snapshot used to render this list, even if a group disappeared. */
internal fun ListProjection.dragOrder(ids: List<String>, groupKey: String, requested: List<String>): List<String> {
    val members = sections.firstOrNull { it.key == groupKey }?.rows.orEmpty()
    return mergeGroupDrag(dragBase.map { ids[it.toInt()] }, members.map { ids[it.toInt()] }, requested)
}
