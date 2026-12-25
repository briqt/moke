// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Commit conditions for applying a previewed restore: refuse a plan whose local base changed,
//! hold back records whose dependencies are no longer what the plan assumed, write fingerprints
//! key by key over the previewed value, and summarise what actually happened.

use crate::restore_plan::{
    RestoreAuthType, RestoreChanges, RestoreHost, RestoreKey, RestoreNetwork, RestoreOptions,
    RestoreSnapshot, normalize_pem, restore_key_mapping, restore_network_mapping,
    same_network_identity, same_synced_host, same_synced_key,
};
use std::collections::{HashMap, HashSet};

/// Categories whose local base changed since the preview. Any `true` means the plan is stale.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct RestoreStaleness {
    pub hosts: bool,
    pub layout: bool,
    pub keys: bool,
    pub networks: bool,
}

impl RestoreStaleness {
    pub fn any(&self) -> bool {
        self.hosts || self.layout || self.keys || self.networks
    }
}

fn same_by_id<T>(a: &[T], b: &[T], id: impl Fn(&T) -> &str, same: impl Fn(&T, &T) -> bool) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let index: HashMap<_, _> = b.iter().map(|v| (id(v), v)).collect();
    index.len() == b.len()
        && a.iter()
            .all(|v| index.get(id(v)).is_some_and(|w| same(v, w)))
}

/// Compare the previewed local state with the current one. Runtime fields (last connection,
/// tmux memory) are ignored; networks compare every field because a login moves the revision.
/// Keys and networks are checked whenever the plan maps references to them, even unselected;
/// hosts are checked when a replace may delete keys or networks they could reference.
pub fn restore_stale(
    preview: &RestoreSnapshot,
    current: &RestoreSnapshot,
    opts: &RestoreOptions,
) -> RestoreStaleness {
    let maps_keys = opts.keys || opts.hosts;
    let maps_networks = opts.networks || opts.hosts || opts.fingerprints;
    RestoreStaleness {
        hosts: (opts.hosts || (opts.replace && (opts.keys || opts.networks)))
            && !same_by_id(&preview.hosts, &current.hosts, |h| &h.id, same_synced_host),
        layout: opts.hosts
            && (preview.group_order != current.group_order
                || preview.collapsed_groups.iter().collect::<HashSet<_>>()
                    != current.collapsed_groups.iter().collect()
                || preview
                    .hosts
                    .iter()
                    .map(|h| &h.id)
                    .ne(current.hosts.iter().map(|h| &h.id))),
        keys: maps_keys && !same_by_id(&preview.keys, &current.keys, |k| &k.id, same_synced_key),
        networks: maps_networks
            && !same_by_id(
                &preview.networks,
                &current.networks,
                |n| &n.id,
                |a, b| a == b,
            ),
    }
}

/// Records a step must not write because what they point at is not what the plan assumed.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RestoreBlocked {
    pub host_ids: Vec<String>,
    pub fingerprint_keys: Vec<String>,
}

/// What authentication uses; the ID and name may differ when a backup key maps to a local copy.
fn same_key_material(a: &RestoreKey, b: &RestoreKey) -> bool {
    a.passphrase == b.passphrase
        && normalize_pem(&a.private_key_pem) == normalize_pem(&b.private_key_pem)
}

fn find<'a, T>(items: &'a [T], id: &str, key: impl Fn(&T) -> &str) -> Option<&'a T> {
    items.iter().find(|v| key(v) == id)
}

/// What a record must point at after the restore, by local ID: the plan's result for a category
/// that is part of the plan, otherwise the backup's own record (mapped to its local ID), and the
/// previewed local record when the backup has none.
fn expected<'a, T>(
    planned: Option<&'a [T]>,
    file: &'a [T],
    mapping: &HashMap<String, String>,
    preview: &'a [T],
    id: impl Fn(&T) -> &str + Copy,
    local_id: &str,
) -> Option<&'a T> {
    if let Some(result) = planned {
        return find(result, local_id, id);
    }
    file.iter()
        .find(|v| mapping.get(id(v)).map(String::as_str) == Some(local_id))
        .or_else(|| find(preview, local_id, id))
}

/// Check the dependencies of every record the plan writes against the current stores. Only
/// references a connection actually uses count: the key of key-authenticated hosts, and the
/// network of hosts without a jump (a jump host's own route applies to the target). Jump hosts
/// block transitively, and a jump outside the write must still be the previewed host with its own
/// dependencies intact. Removing a fingerprint is never held back.
pub fn restore_blocked(
    changes: &RestoreChanges,
    file: &RestoreSnapshot,
    preview: &RestoreSnapshot,
    current: &RestoreSnapshot,
) -> RestoreBlocked {
    let stores = (
        current.hosts.as_slice(),
        current.networks.as_slice(),
        current.keys.as_slice(),
    );
    blocked_with(changes, file, preview, stores)
}

/// [restore_blocked] as it will be when the plan is applied, if nothing changes until then: the
/// networks and keys of the plan are stored first.
pub(crate) fn blocked_in_preview(
    changes: &RestoreChanges,
    file: &RestoreSnapshot,
    preview: &RestoreSnapshot,
) -> RestoreBlocked {
    let networks = changes.networks.as_ref();
    let keys = changes.keys.as_ref();
    let stores = (
        preview.hosts.as_slice(),
        networks.map_or(&preview.networks, |p| &p.result).as_slice(),
        keys.map_or(&preview.keys, |p| &p.result).as_slice(),
    );
    blocked_with(changes, file, preview, stores)
}

fn blocked_with(
    changes: &RestoreChanges,
    file: &RestoreSnapshot,
    preview: &RestoreSnapshot,
    (hosts, networks, keys): (&[RestoreHost], &[RestoreNetwork], &[RestoreKey]),
) -> RestoreBlocked {
    let network_map = restore_network_mapping(&file.networks, &preview.networks);
    let key_map = restore_key_mapping(&file.keys, &preview.keys);
    let network_ok = |id: &str| -> bool {
        let planned = changes.networks.as_ref().map(|p| p.result.as_slice());
        let want = expected(
            planned,
            &file.networks,
            &network_map,
            &preview.networks,
            |n| &n.id,
            id,
        );
        match (want, find(networks, id, |n| &n.id)) {
            (Some(e), Some(c)) => same_network_identity(e, c),
            _ => false,
        }
    };
    let key_ok = |id: &str| -> bool {
        let planned = changes.keys.as_ref().map(|p| p.result.as_slice());
        let want = expected(planned, &file.keys, &key_map, &preview.keys, |k| &k.id, id);
        match (want, find(keys, id, |k| &k.id)) {
            (Some(e), Some(c)) => same_key_material(e, c),
            _ => false,
        }
    };
    let own_ok = |h: &RestoreHost| -> bool {
        let uses_network = h.jump_host_id.trim().is_empty() && !h.network_id.trim().is_empty();
        let uses_key = h.auth_type == RestoreAuthType::Key && !h.key_id.trim().is_empty();
        (!uses_network || network_ok(&h.network_id)) && (!uses_key || key_ok(&h.key_id))
    };

    let mut blocked_hosts: Vec<String> = vec![];
    if let Some(plan) = &changes.hosts {
        let writes: Vec<&RestoreHost> = plan.added.iter().chain(&plan.updated).collect();
        let written: HashSet<&str> = writes.iter().map(|h| h.id.as_str()).collect();
        let mut blocked: HashSet<String> = writes
            .iter()
            .filter(|h| !own_ok(h))
            .map(|h| h.id.clone())
            .collect();
        loop {
            let before = blocked.len();
            for h in &writes {
                let jump = h.jump_host_id.trim();
                if jump.is_empty() || blocked.contains(&h.id) {
                    continue;
                }
                let ok = if written.contains(jump) {
                    !blocked.contains(jump)
                } else {
                    match (
                        find(&preview.hosts, jump, |v| &v.id),
                        find(hosts, jump, |v| &v.id),
                    ) {
                        (Some(p), Some(c)) => same_synced_host(p, c) && own_ok(c),
                        _ => false,
                    }
                };
                if !ok {
                    blocked.insert(h.id.clone());
                }
            }
            if blocked.len() == before {
                break;
            }
        }
        blocked_hosts = blocked.into_iter().collect();
        blocked_hosts.sort_unstable();
    }

    let mut blocked_keys: Vec<String> = vec![];
    if let Some(plan) = &changes.fingerprints {
        let mut keys: Vec<&String> = plan.upserts.keys().collect();
        keys.sort_unstable();
        for key in keys {
            if let Some((network, _)) = key.split_once('/')
                && !network.is_empty()
                && !network_ok(network)
            {
                blocked_keys.push(key.clone());
            }
        }
    }
    RestoreBlocked {
        host_ids: blocked_hosts,
        fingerprint_keys: blocked_keys,
    }
}

/// Fingerprints written key by key: a record is changed only while it still holds the
/// previewed value, so anything forgotten or re-trusted after the preview is kept.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RestoreFingerprintApply {
    pub result: HashMap<String, String>,
    pub written: Vec<String>,
    pub conflicts: Vec<String>,
    pub blocked: Vec<String>,
}

pub fn apply_fingerprint_plan(
    current: &HashMap<String, String>,
    preview: &HashMap<String, String>,
    upserts: &HashMap<String, String>,
    removed_keys: &[String],
    blocked_keys: &[String],
) -> RestoreFingerprintApply {
    let blocked_set: HashSet<&str> = blocked_keys.iter().map(String::as_str).collect();
    let mut out = RestoreFingerprintApply {
        result: current.clone(),
        ..Default::default()
    };
    let mut wanted: Vec<(&String, Option<&String>)> =
        upserts.iter().map(|(k, v)| (k, Some(v))).collect();
    wanted.extend(
        removed_keys
            .iter()
            .filter(|k| !upserts.contains_key(*k))
            .map(|k| (k, None)),
    );
    wanted.sort_by(|a, b| a.0.cmp(b.0));
    for (key, next) in wanted {
        let now = current.get(key);
        if now == next {
            continue;
        }
        if blocked_set.contains(key.as_str()) {
            out.blocked.push(key.clone());
        } else if now == preview.get(key) {
            match next {
                Some(v) => out.result.insert(key.clone(), v.clone()),
                None => out.result.remove(key),
            };
            out.written.push(key.clone());
        } else {
            out.conflicts.push(key.clone());
        }
    }
    out
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StepReason {
    Stale,
    Dependency,
    Capacity,
    Cleanup,
    Layout,
}

/// What one restore step did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreStep {
    Committed,
    Unchanged,
    Partial,
    Skipped,
    Failed,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreOverall {
    AllSucceeded,
    PartlyRestored,
    Failed,
}

/// Derived from what was written, never from how many categories were ticked.
pub fn summarize_restore(steps: &[RestoreStep]) -> RestoreOverall {
    let wrote = steps
        .iter()
        .any(|s| matches!(s, RestoreStep::Committed | RestoreStep::Partial));
    let clean = steps
        .iter()
        .all(|s| matches!(s, RestoreStep::Committed | RestoreStep::Unchanged));
    match (clean, wrote) {
        (true, _) => RestoreOverall::AllSucceeded,
        (false, true) => RestoreOverall::PartlyRestored,
        (false, false) => RestoreOverall::Failed,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::restore_plan::*;

    fn host(id: &str) -> RestoreHost {
        RestoreHost {
            id: id.into(),
            label: id.into(),
            host_protocol: RestoreHostProtocol::Ssh,
            host: format!("{id}.example"),
            port: 22,
            username: "u".into(),
            auth_type: RestoreAuthType::Password,
            password: String::new(),
            key_id: String::new(),
            private_key_pem: String::new(),
            passphrase: String::new(),
            use_mosh: false,
            jump_host_id: String::new(),
            network_id: String::new(),
            startup_command: String::new(),
            login_command: String::new(),
            group: String::new(),
            last_connected_at: 0,
            persistence: RestoreSessionPersistence::None,
            tmux_session_name: String::new(),
            forward_ports: String::new(),
            tmux_target_stamp: String::new(),
            telnet_charset: RestoreTelnetCharset::Utf8,
            telnet_backspace: RestoreTelnetBackspace::Del,
            ssh_config: None,
        }
    }

    fn tailnet(id: &str, control: &str) -> RestoreNetwork {
        RestoreNetwork {
            id: id.into(),
            name: id.into(),
            kind: RestoreNetworkKind::Tailscale,
            revision: 1,
            control_url: control.into(),
            device_name: "d".into(),
            proxy_type: RestoreProxyType::Socks5,
            proxy_host: String::new(),
            proxy_port: 0,
            username: String::new(),
            password: String::new(),
            extra_ca_pem: String::new(),
        }
    }

    fn key(id: &str, pem: &str) -> RestoreKey {
        RestoreKey {
            id: id.into(),
            name: id.into(),
            private_key_pem: pem.into(),
            passphrase: String::new(),
            public_key: String::new(),
            fingerprint: String::new(),
            algorithm_label: String::new(),
            created_at: 0,
        }
    }

    fn snapshot(
        hosts: Vec<RestoreHost>,
        networks: Vec<RestoreNetwork>,
        keys: Vec<RestoreKey>,
    ) -> RestoreSnapshot {
        RestoreSnapshot {
            hosts,
            networks,
            keys,
            fingerprints: vec![],
            group_order: vec![],
            collapsed_groups: vec![],
        }
    }

    fn opts(hosts: bool, keys: bool, networks: bool, fingerprints: bool) -> RestoreOptions {
        RestoreOptions {
            replace: false,
            hosts,
            networks,
            keys,
            fingerprints,
            default_device_name: "d".into(),
        }
    }

    fn map(entries: &[(&str, &str)]) -> HashMap<String, String> {
        entries
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect()
    }

    #[test]
    fn runtime_fields_do_not_make_a_plan_stale_but_edits_and_deletions_do() {
        let preview = snapshot(
            vec![host("a")],
            vec![tailnet("n", "https://one")],
            vec![key("k", "pem")],
        );
        let mut touched = preview.clone();
        touched.hosts[0].last_connected_at = 42;
        touched.hosts[0].tmux_session_name = "s".into();
        assert!(!restore_stale(&preview, &touched, &opts(true, true, true, true)).any());

        let mut deleted = preview.clone();
        deleted.keys.clear();
        assert!(restore_stale(&preview, &deleted, &opts(false, true, false, false)).keys);
        // Hosts map key references, so an unselected key category still counts.
        assert!(restore_stale(&preview, &deleted, &opts(true, false, false, false)).keys);
        assert!(!restore_stale(&preview, &deleted, &opts(false, false, true, true)).any());

        let mut relogged = preview.clone();
        relogged.networks[0].revision = 2;
        assert!(restore_stale(&preview, &relogged, &opts(false, false, false, true)).networks);

        let mut edited = preview.clone();
        edited.hosts[0].port = 2222;
        assert!(restore_stale(&preview, &edited, &opts(true, false, false, false)).hosts);
    }

    #[test]
    fn host_order_and_groups_are_layout() {
        let preview = snapshot(vec![host("a"), host("b")], vec![], vec![]);
        let mut moved = preview.clone();
        moved.hosts.reverse();
        let s = restore_stale(&preview, &moved, &opts(true, false, false, false));
        assert!(s.layout && !s.hosts);
    }

    #[test]
    fn hosts_and_fingerprints_behind_a_switched_control_plane_are_held_back() {
        let local = tailnet("n", "https://old");
        let preview = snapshot(vec![], vec![local.clone()], vec![]);
        let mut target = host("h");
        target.network_id = "n".into();
        let mut free = host("free");
        free.network_id = String::new();
        let changes = RestoreChanges {
            hosts: Some(RestoreHostPlan {
                result: vec![target.clone(), free.clone()],
                added: vec![target, free],
                updated: vec![],
                removed: vec![],
                skipped: vec![],
                group_order: vec![],
                collapsed_groups: vec![],
                layout_changed: false,
            }),
            keys: None,
            networks: Some(RestoreNetworkPlan {
                result: vec![tailnet("n", "https://new")],
                added: vec![],
                updated: vec![tailnet("n", "https://new")],
                removed: vec![],
                identity_reset: vec![local.clone()],
                skipped: vec![],
            }),
            fingerprints: Some(RestoreFingerprintPlan {
                result: HashMap::new(),
                upserts: map(&[
                    ("n/h.example:22", "SHA256:x"),
                    ("free.example:22", "SHA256:y"),
                ]),
                added: 2,
                updated: 0,
                skipped: 0,
                removed_keys: vec![],
            }),
            dangling_keys: 0,
            dangling_networks: 0,
            selectable: false,
        };
        // The reset failed: the store still holds the old control plane.
        let current = snapshot(vec![], vec![local], vec![]);
        let blocked = restore_blocked(&changes, &preview, &preview, &current);
        assert_eq!(blocked.host_ids, vec!["h".to_string()]);
        assert_eq!(blocked.fingerprint_keys, vec!["n/h.example:22".to_string()]);
    }

    #[test]
    fn replaced_key_material_and_blocked_jumps_hold_back_their_hosts() {
        let preview = snapshot(vec![host("j")], vec![], vec![key("k", "pem-a")]);
        let mut by_key = host("h1");
        by_key.auth_type = RestoreAuthType::Key;
        by_key.key_id = "k".into();
        let mut via_jump = host("h2");
        via_jump.jump_host_id = "h1".into();
        let mut via_outside_jump = host("h3");
        via_outside_jump.jump_host_id = "j".into();
        let changes = RestoreChanges {
            hosts: Some(RestoreHostPlan {
                result: vec![],
                added: vec![by_key, via_jump, via_outside_jump],
                updated: vec![],
                removed: vec![],
                skipped: vec![],
                group_order: vec![],
                collapsed_groups: vec![],
                layout_changed: false,
            }),
            keys: None,
            networks: None,
            fingerprints: None,
            dangling_keys: 0,
            dangling_networks: 0,
            selectable: false,
        };
        let mut moved_jump = host("j");
        moved_jump.host = "elsewhere.example".into();
        let current = snapshot(vec![moved_jump], vec![], vec![key("k", "pem-b")]);
        let blocked = restore_blocked(&changes, &preview, &preview, &current);
        assert_eq!(
            blocked.host_ids,
            vec!["h1".to_string(), "h2".into(), "h3".into()]
        );
    }

    #[test]
    fn unselected_networks_use_the_backup_identity_and_only_used_references_count() {
        let local = tailnet("n", "https://old");
        let preview = snapshot(vec![host("j")], vec![local.clone()], vec![]);
        let file = snapshot(vec![], vec![tailnet("n", "https://new")], vec![]);
        let mut by_password = host("p");
        by_password.key_id = "gone".into();
        let mut via_jump = host("t");
        via_jump.jump_host_id = "j".into();
        via_jump.network_id = "gone".into();
        let changes = RestoreChanges {
            hosts: Some(RestoreHostPlan {
                result: vec![],
                added: vec![by_password, via_jump],
                updated: vec![],
                removed: vec![],
                skipped: vec![],
                group_order: vec![],
                collapsed_groups: vec![],
                layout_changed: false,
            }),
            keys: None,
            networks: None,
            fingerprints: Some(RestoreFingerprintPlan {
                result: HashMap::new(),
                upserts: map(&[("n/h.example:22", "SHA256:x")]),
                added: 1,
                updated: 0,
                skipped: 0,
                removed_keys: vec!["n/old.example:22".into()],
            }),
            dangling_keys: 0,
            dangling_networks: 0,
            selectable: false,
        };
        let blocked = restore_blocked(&changes, &file, &preview, &preview);
        // The backup's n is another control plane: its trust records must not land in the local n.
        assert_eq!(blocked.fingerprint_keys, vec!["n/h.example:22".to_string()]);
        // A password host's leftover key and a jumped target's own network are not used.
        assert!(blocked.host_ids.is_empty());
    }

    #[test]
    fn fingerprints_change_only_over_the_previewed_value() {
        let preview = map(&[
            ("a:22", "SHA256:A"),
            ("b:22", "SHA256:B"),
            ("c:22", "SHA256:C"),
        ]);
        // After the preview the user forgot a, re-trusted b, and left c alone.
        let current = map(&[("b:22", "SHA256:B2"), ("c:22", "SHA256:C")]);
        let upserts = map(&[
            ("a:22", "SHA256:A"),
            ("b:22", "SHA256:B"),
            ("d:22", "SHA256:D"),
        ]);
        let out = apply_fingerprint_plan(&current, &preview, &upserts, &["c:22".into()], &[]);
        assert_eq!(out.conflicts, vec!["a:22".to_string(), "b:22".into()]);
        assert_eq!(out.written, vec!["c:22".to_string(), "d:22".into()]);
        assert_eq!(
            out.result,
            map(&[("b:22", "SHA256:B2"), ("d:22", "SHA256:D")])
        );
    }

    #[test]
    fn blocked_and_unchanged_fingerprints_are_reported_apart() {
        let current = map(&[("x:22", "SHA256:X")]);
        let upserts = map(&[("x:22", "SHA256:X"), ("n/y:22", "SHA256:Y")]);
        let out =
            apply_fingerprint_plan(&current, &HashMap::new(), &upserts, &[], &["n/y:22".into()]);
        assert!(out.written.is_empty() && out.conflicts.is_empty());
        assert_eq!(out.blocked, vec!["n/y:22".to_string()]);
        assert_eq!(out.result, current);
    }

    #[test]
    fn overall_follows_what_was_written() {
        use RestoreStep::*;
        assert_eq!(
            summarize_restore(&[Committed, Unchanged]),
            RestoreOverall::AllSucceeded
        );
        assert_eq!(
            summarize_restore(&[Committed, Failed]),
            RestoreOverall::PartlyRestored
        );
        assert_eq!(
            summarize_restore(&[Partial]),
            RestoreOverall::PartlyRestored
        );
        assert_eq!(summarize_restore(&[Failed, Failed]), RestoreOverall::Failed);
        assert_eq!(
            summarize_restore(&[Unchanged, Skipped]),
            RestoreOverall::Failed
        );
        assert_eq!(
            summarize_restore(&[Unchanged, Failed]),
            RestoreOverall::Failed
        );
    }
}
