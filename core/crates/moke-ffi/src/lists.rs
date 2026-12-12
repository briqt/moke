// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Enum)]
pub enum SessionGrouping {
    None,
    Host,
    Project,
    Connection,
}

#[uniffi::remote(Enum)]
pub enum SessionSort {
    Created,
    Updated,
    Manual,
}

#[uniffi::remote(Record)]
pub struct SessionListRow {
    pub display_name: String,
    pub group: String,
    pub target_key: String,
    pub path: Option<String>,
    pub directory_key: Option<String>,
    pub directory_label: Option<String>,
    pub started_at: i64,
    pub last_activity_at: i64,
}

#[uniffi::remote(Record)]
pub struct ListSection {
    pub key: String,
    pub label: String,
    pub rows: Vec<u32>,
}

#[uniffi::remote(Record)]
pub struct ListProjection {
    pub grouped: bool,
    pub sections: Vec<ListSection>,
    /// A grouped drag replaces slots in this order, including collapsed groups.
    pub drag_base: Vec<u32>,
}

#[uniffi::remote(Enum)]
pub enum ReorderList {
    Hosts,
    Sessions,
}

#[uniffi::export]
pub fn project_hosts(groups: Vec<String>, order: Vec<String>) -> ListProjection {
    domain::project_hosts(&groups, &order)
}

#[uniffi::export]
pub fn project_sessions(
    rows: Vec<SessionListRow>,
    grouping: SessionGrouping,
    sort: SessionSort,
    order: Vec<String>,
) -> ListProjection {
    domain::project_sessions(&rows, grouping, sort, &order)
}

#[uniffi::export]
pub fn merge_group_drag(
    base: Vec<String>,
    members: Vec<String>,
    requested: Vec<String>,
) -> Vec<String> {
    domain::merge_group_drag(&base, &members, &requested)
}

#[uniffi::export]
pub fn commit_list_order(
    list: ReorderList,
    current: Vec<String>,
    requested: Vec<String>,
) -> Vec<u32> {
    domain::commit_list_order(list, &current, &requested)
}
