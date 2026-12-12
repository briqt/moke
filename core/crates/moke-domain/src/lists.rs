// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::cmp::Reverse;
use std::collections::{HashMap, HashSet};
use std::fmt::Write;

const UNGROUPED: &str = "\0__ungrouped__";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SessionGrouping {
    None,
    Host,
    Project,
    Connection,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SessionSort {
    Created,
    Updated,
    Manual,
}

#[derive(Clone, Debug)]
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

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ListSection {
    pub key: String,
    pub label: String,
    pub rows: Vec<u32>,
}

#[derive(Debug, Eq, PartialEq)]
pub struct ListProjection {
    pub grouped: bool,
    pub sections: Vec<ListSection>,
    /// A grouped drag replaces slots in this order, including collapsed groups.
    pub drag_base: Vec<u32>,
}

fn group_key(parts: &[&str]) -> String {
    let mut key = String::new();
    for part in parts {
        write!(key, "{}:{part}", part.encode_utf16().count()).unwrap();
    }
    key
}

impl SessionListRow {
    fn section(&self, grouping: SessionGrouping) -> (String, String) {
        match grouping {
            SessionGrouping::None => (String::new(), String::new()),
            SessionGrouping::Host => (
                group_key(&["host", &self.display_name]),
                self.display_name.clone(),
            ),
            SessionGrouping::Connection => {
                (group_key(&["connection", &self.group]), self.group.clone())
            }
            SessionGrouping::Project => {
                let (target, path, label) = match self.path.as_deref() {
                    None | Some("") => (self.target_key.as_str(), "", self.display_name.clone()),
                    Some(path) => (
                        self.directory_key.as_deref().unwrap_or(&self.target_key),
                        path,
                        format!(
                            "{} {path}",
                            self.directory_label.as_ref().unwrap_or(&self.display_name)
                        ),
                    ),
                };
                (group_key(&["directory", target, path]), label)
            }
        }
    }
}

// Keep the first label seen for each key, independently of the eventual row sort.
fn sections(labels: impl Iterator<Item = (String, String)>, order: &[String]) -> Vec<ListSection> {
    let mut buckets: HashMap<String, ListSection> = HashMap::new();
    let mut seen = Vec::new();
    for (index, (key, label)) in labels.enumerate() {
        let section = buckets.entry(key.clone()).or_insert_with(|| {
            seen.push(key.clone());
            ListSection {
                key,
                label,
                rows: Vec::new(),
            }
        });
        section.rows.push(index as u32);
    }
    // Preserve repeated keys in an existing order and append new groups in encounter order.
    let known: HashSet<_> = order.iter().collect();
    order
        .iter()
        .chain(seen.iter().filter(|k| !known.contains(k)))
        .filter_map(|k| buckets.get(k).cloned())
        .collect()
}

pub fn project_hosts(groups: &[String], order: &[String]) -> ListProjection {
    let drag_base: Vec<_> = (0..groups.len() as u32).collect();
    let grouped = groups.iter().any(|g| !super::blank(g) && g != UNGROUPED);
    let sections = if grouped {
        sections(
            groups.iter().map(|g| {
                if super::blank(g) || g == UNGROUPED {
                    (UNGROUPED.to_owned(), String::new())
                } else {
                    (g.clone(), g.clone())
                }
            }),
            order,
        )
    } else {
        vec![ListSection {
            key: String::new(),
            label: String::new(),
            rows: drag_base.clone(),
        }]
    };
    ListProjection {
        grouped,
        sections,
        drag_base,
    }
}

pub fn project_sessions(
    rows: &[SessionListRow],
    grouping: SessionGrouping,
    sort: SessionSort,
    order: &[String],
) -> ListProjection {
    let grouped = grouping != SessionGrouping::None;
    let mut sections = if grouped {
        sections(rows.iter().map(|row| row.section(grouping)), order)
    } else {
        vec![ListSection {
            key: String::new(),
            label: String::new(),
            rows: (0..rows.len() as u32).collect(),
        }]
    };
    // A time-sorted drag switches to manual order using the displayed order as its base.
    let drag_base = if sort == SessionSort::Manual {
        (0..rows.len() as u32).collect()
    } else {
        for section in &mut sections {
            section.rows.sort_by_key(|&i| {
                let row = &rows[i as usize];
                Reverse(if sort == SessionSort::Updated {
                    row.last_activity_at
                } else {
                    row.started_at
                })
            });
        }
        sections
            .iter()
            .flat_map(|g| g.rows.iter().copied())
            .collect()
    };
    ListProjection {
        grouped,
        sections,
        drag_base,
    }
}

/// Replace only the slots of live members named by this drag.
pub fn merge_group_drag(base: &[String], members: &[String], requested: &[String]) -> Vec<String> {
    let live: HashSet<_> = base.iter().collect();
    let mut eligible: HashSet<_> = members.iter().collect();
    let valid: Vec<_> = requested
        .iter()
        .filter(|id| live.contains(id) && eligible.remove(id))
        .collect();
    let moved: HashSet<_> = valid.iter().copied().collect();
    let mut replacements = valid.into_iter();
    base.iter()
        .map(|id| {
            if moved.contains(id) {
                replacements.next().unwrap_or(id)
            } else {
                id
            }
            .clone()
        })
        .collect()
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ReorderList {
    Hosts,
    Sessions,
}

/// Reconcile with current records at commit time. Return indices so records never cross the boundary.
pub fn commit_list_order(list: ReorderList, current: &[String], requested: &[String]) -> Vec<u32> {
    let by_id: HashMap<_, _> = current.iter().zip(0u32..).collect();
    let mut seen = HashSet::new();
    let mut result = Vec::with_capacity(current.len());
    for id in requested {
        if (seen.insert(id) || list == ReorderList::Sessions)
            && let Some(&index) = by_id.get(id)
        {
            result.push(index);
        }
    }
    result.extend(
        current
            .iter()
            .zip(0u32..)
            .filter_map(|(id, i)| (!seen.contains(id)).then_some(i)),
    );
    if list == ReorderList::Sessions && result.len() != current.len() {
        return (0..current.len() as u32).collect();
    }
    result
}
