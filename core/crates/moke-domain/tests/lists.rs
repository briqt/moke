// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

fn csv(s: &str) -> Vec<String> {
    if s.is_empty() {
        vec![]
    } else {
        s.split(',').map(str::to_owned).collect()
    }
}

fn indices(s: &str) -> Vec<u32> {
    csv(s).iter().map(|v| v.parse().unwrap()).collect()
}

fn expected(fields: &[&str]) -> ListProjection {
    ListProjection {
        grouped: fields[0].parse().unwrap(),
        drag_base: indices(fields[1]),
        sections: fields[2..]
            .iter()
            .map(|field| {
                let mut parts = field.split('=');
                ListSection {
                    key: parts.next().unwrap().into(),
                    label: parts.next().unwrap().into(),
                    rows: indices(parts.next().unwrap()),
                }
            })
            .collect(),
    }
}

#[test]
fn list_snapshots_and_drag_commits() {
    let mut rows = Vec::new();
    for line in include_str!("fixtures/lists/lists.tsv").lines().skip(1) {
        let decoded = line.replace("\\0", "\0");
        let f: Vec<_> = decoded.split('\t').collect();
        match f[0] {
            "row" => {
                let r = csv(f[1]);
                let optional = |i: usize| (r[i] != "-").then(|| r[i].clone());
                rows.push(SessionListRow {
                    display_name: r[0].clone(),
                    group: r[1].clone(),
                    target_key: r[2].clone(),
                    path: optional(3),
                    directory_key: optional(4),
                    directory_label: optional(5),
                    started_at: r[6].parse().unwrap(),
                    last_activity_at: r[7].parse().unwrap(),
                });
            }
            "sessions" => {
                let grouping = match f[1] {
                    "NONE" => SessionGrouping::None,
                    "HOST" => SessionGrouping::Host,
                    "PROJECT" => SessionGrouping::Project,
                    "CONNECTION" => SessionGrouping::Connection,
                    _ => panic!("{line}"),
                };
                let sort = match f[2] {
                    "MANUAL" => SessionSort::Manual,
                    "CREATED" => SessionSort::Created,
                    "UPDATED" => SessionSort::Updated,
                    _ => panic!("{line}"),
                };
                assert_eq!(
                    project_sessions(&rows, grouping, sort, &csv(f[3])),
                    expected(&f[4..]),
                    "{line}"
                );
            }
            "hosts" => assert_eq!(
                project_hosts(&csv(f[1]), &csv(f[2])),
                expected(&f[3..]),
                "{line}"
            ),
            "drag" => assert_eq!(
                merge_group_drag(&csv(f[1]), &csv(f[2]), &csv(f[3])),
                csv(f[4]),
                "{line}"
            ),
            "commit" => {
                for (list, result) in [(ReorderList::Hosts, f[3]), (ReorderList::Sessions, f[4])] {
                    assert_eq!(
                        commit_list_order(list, &csv(f[1]), &csv(f[2])),
                        indices(result),
                        "{line}"
                    );
                }
            }
            _ => panic!("{line}"),
        }
    }
}
