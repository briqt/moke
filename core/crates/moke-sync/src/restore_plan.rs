// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Configuration restore planning and reconciliation against the current stored state.

use crate::restore_apply::blocked_in_preview;
use std::collections::{HashMap, HashSet};
use zeroize::Zeroize;

impl std::fmt::Debug for RestoreKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RestoreKey").finish_non_exhaustive()
    }
}

impl std::fmt::Debug for RestoreHost {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RestoreHost").finish_non_exhaustive()
    }
}

impl std::fmt::Debug for RestoreNetwork {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RestoreNetwork").finish_non_exhaustive()
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreHostProtocol {
    Ssh,
    Telnet,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreAuthType {
    Password,
    Key,
    TailscaleSsh,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreSessionPersistence {
    None,
    Tmux,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreTelnetCharset {
    Utf8,
    Gb18030,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreTelnetBackspace {
    Del,
    CtrlH,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreNetworkKind {
    Proxy,
    Tailscale,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestoreProxyType {
    Socks5,
    Socks4,
    Http,
    Https,
}

/// Where a connection leads.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ConfigPlace {
    pub address: String,
    pub port: i32,
    pub username: String,
}

/// What an SSH configuration said of a host when it was last imported from there.
#[derive(Clone, PartialEq, Eq)]
pub struct ConfigOrigin {
    /// The names on its `Host` line. None for a jump host that is only named by others.
    pub names: Vec<String>,
    pub place: ConfigPlace,
    /// The jump hosts on the way, the first one first.
    pub via: Vec<ConfigPlace>,
    /// The private key file, empty if there was none.
    pub key_path: String,
    pub imported_at: i64,
}

#[derive(Clone, PartialEq, Eq)]
pub struct RestoreHost {
    pub id: String,
    pub label: String,
    pub host_protocol: RestoreHostProtocol,
    pub host: String,
    pub port: i32,
    pub username: String,
    pub auth_type: RestoreAuthType,
    pub password: String,
    pub key_id: String,
    pub private_key_pem: String,
    pub passphrase: String,
    pub use_mosh: bool,
    pub jump_host_id: String,
    pub network_id: String,
    pub startup_command: String,
    pub login_command: String,
    pub group: String,
    pub last_connected_at: i64,
    pub persistence: RestoreSessionPersistence,
    pub tmux_session_name: String,
    pub forward_ports: String,
    pub tmux_target_stamp: String,
    pub telnet_charset: RestoreTelnetCharset,
    pub telnet_backspace: RestoreTelnetBackspace,
    pub ssh_config: Option<ConfigOrigin>,
}

#[derive(Clone, PartialEq, Eq)]
pub struct RestoreNetwork {
    pub id: String,
    pub name: String,
    pub kind: RestoreNetworkKind,
    pub revision: i32,
    pub control_url: String,
    pub device_name: String,
    pub proxy_type: RestoreProxyType,
    pub proxy_host: String,
    pub proxy_port: i32,
    pub username: String,
    pub password: String,
    pub extra_ca_pem: String,
}

#[derive(Clone, PartialEq, Eq)]
pub struct RestoreKey {
    pub id: String,
    pub name: String,
    pub private_key_pem: String,
    pub passphrase: String,
    pub public_key: String,
    pub fingerprint: String,
    pub algorithm_label: String,
    pub created_at: i64,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreFingerprint {
    pub key: String,
    pub value: String,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreSnapshot {
    pub hosts: Vec<RestoreHost>,
    pub networks: Vec<RestoreNetwork>,
    pub keys: Vec<RestoreKey>,
    pub fingerprints: Vec<RestoreFingerprint>,
    pub group_order: Vec<String>,
    pub collapsed_groups: Vec<String>,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreOptions {
    pub replace: bool,
    pub hosts: bool,
    pub networks: bool,
    pub keys: bool,
    pub fingerprints: bool,
    pub default_device_name: String,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreHostPlan {
    pub result: Vec<RestoreHost>,
    pub added: Vec<RestoreHost>,
    pub updated: Vec<RestoreHost>,
    pub removed: Vec<RestoreHost>,
    /// Hosts of the backup that stay out because the network or key they use would not be the
    /// one they were saved with. What this device has under the same ID is kept.
    pub skipped: Vec<RestoreHost>,
    pub group_order: Vec<String>,
    pub collapsed_groups: Vec<String>,
    pub layout_changed: bool,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreKeyPlan {
    pub result: Vec<RestoreKey>,
    pub added: Vec<RestoreKey>,
    pub updated: Vec<RestoreKey>,
    pub removed: Vec<RestoreKey>,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreNetworkPlan {
    pub result: Vec<RestoreNetwork>,
    pub added: Vec<RestoreNetwork>,
    pub updated: Vec<RestoreNetwork>,
    pub removed: Vec<RestoreNetwork>,
    pub identity_reset: Vec<RestoreNetwork>,
    pub skipped: Vec<RestoreNetwork>,
}

impl RestoreNetworkPlan {
    /// Networks as they are on this device whose use ends: what is connected
    /// through them is closed first.
    pub fn ended(&self) -> impl Iterator<Item = &RestoreNetwork> {
        self.identity_reset.iter().chain(&self.removed)
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct RestoreFingerprintPlan {
    pub result: HashMap<String, String>,
    pub upserts: HashMap<String, String>,
    pub added: i32,
    pub updated: i32,
    /// Records of the backup that would change something here but stay out, because the network
    /// they were made in would not be the one on this device.
    pub skipped: i32,
    pub removed_keys: Vec<String>,
}

#[derive(Clone, PartialEq, Eq, Debug, Default)]
pub struct RestoreChanges {
    pub hosts: Option<RestoreHostPlan>,
    pub keys: Option<RestoreKeyPlan>,
    pub networks: Option<RestoreNetworkPlan>,
    pub fingerprints: Option<RestoreFingerprintPlan>,
    pub dangling_keys: i32,
    pub dangling_networks: i32,
    /// Some of what is skipped would be restored along with the networks and keys of the backup.
    pub selectable: bool,
}

fn wipe_hosts(rows: &mut [RestoreHost]) {
    for row in rows {
        row.username.zeroize();
        row.password.zeroize();
        row.private_key_pem.zeroize();
        row.passphrase.zeroize();
        row.startup_command.zeroize();
        row.login_command.zeroize();
        row.forward_ports.zeroize();
        if let Some(origin) = &mut row.ssh_config {
            for place in origin.via.iter_mut().chain([&mut origin.place]) {
                place.username.zeroize();
            }
        }
    }
}

fn wipe_keys(rows: &mut [RestoreKey]) {
    for row in rows {
        row.private_key_pem.zeroize();
        row.passphrase.zeroize();
        row.public_key.zeroize();
    }
}

fn wipe_networks(rows: &mut [RestoreNetwork]) {
    for row in rows {
        row.username.zeroize();
        row.password.zeroize();
        row.control_url.zeroize();
        row.extra_ca_pem.zeroize();
    }
}

/// Only the fields that hold credentials.
impl Zeroize for RestoreSnapshot {
    fn zeroize(&mut self) {
        wipe_hosts(&mut self.hosts);
        wipe_networks(&mut self.networks);
        wipe_keys(&mut self.keys);
    }
}

impl RestoreChanges {
    /// How many hosts and fingerprints stay out for what they rely on.
    fn skipped(&self) -> usize {
        self.hosts.as_ref().map_or(0, |p| p.skipped.len())
            + self.fingerprints.as_ref().map_or(0, |p| p.skipped as usize)
    }
}

/// Only the fields that hold credentials, including the copies in the change lists.
impl Zeroize for RestoreChanges {
    fn zeroize(&mut self) {
        if let Some(p) = &mut self.hosts {
            for rows in [
                &mut p.result,
                &mut p.added,
                &mut p.updated,
                &mut p.removed,
                &mut p.skipped,
            ] {
                wipe_hosts(rows);
            }
        }
        if let Some(p) = &mut self.keys {
            for rows in [&mut p.result, &mut p.added, &mut p.updated, &mut p.removed] {
                wipe_keys(rows);
            }
        }
        if let Some(p) = &mut self.networks {
            for rows in [
                &mut p.result,
                &mut p.added,
                &mut p.updated,
                &mut p.removed,
                &mut p.identity_reset,
                &mut p.skipped,
            ] {
                wipe_networks(rows);
            }
        }
    }
}

const MAX_TAILNET_ENTRIES: usize = 8;
type Mapping = HashMap<String, String>;

fn equivalent_mapping<T>(
    file: &[T],
    local: &[T],
    id: impl Fn(&T) -> &str,
    equivalent: impl Fn(&T, &T) -> bool,
) -> Mapping {
    let file_ids: HashSet<_> = file.iter().map(&id).collect();
    let mut taken: HashSet<_> = local
        .iter()
        .map(&id)
        .filter(|key| file_ids.contains(key))
        .collect();
    let mut mapping: Mapping = taken
        .iter()
        .map(|&key| (key.to_owned(), key.to_owned()))
        .collect();
    for item in file {
        if mapping.contains_key(id(item)) {
            continue;
        }
        if let Some(target) = local
            .iter()
            .find(|v| !taken.contains(id(v)) && equivalent(item, v))
        {
            taken.insert(id(target));
            mapping.insert(id(item).to_owned(), id(target).to_owned());
        }
    }
    mapping
}

pub(crate) fn normalize_pem(pem: &str) -> String {
    pem.strip_prefix('\u{feff}')
        .unwrap_or(pem)
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .trim()
        .to_owned()
}

pub fn restore_key_mapping(file: &[RestoreKey], local: &[RestoreKey]) -> Mapping {
    equivalent_mapping(
        file,
        local,
        |k| &k.id,
        |a, b| {
            a.passphrase == b.passphrase
                && normalize_pem(&a.private_key_pem) == normalize_pem(&b.private_key_pem)
        },
    )
}

/// Whether both lead to the same place. A proxy may serve each account another private network,
/// so the same server with another account does not. The password only proves the account.
pub(crate) fn same_network_identity(a: &RestoreNetwork, b: &RestoreNetwork) -> bool {
    a.kind == b.kind
        && match a.kind {
            RestoreNetworkKind::Tailscale => a.control_url == b.control_url,
            RestoreNetworkKind::Proxy => {
                a.proxy_type == b.proxy_type
                    && a.proxy_host == b.proxy_host
                    && a.proxy_port == b.proxy_port
                    && a.username == b.username
            }
        }
}

pub fn restore_network_mapping(file: &[RestoreNetwork], local: &[RestoreNetwork]) -> Mapping {
    equivalent_mapping(
        file,
        local,
        |n| &n.id,
        |a, b| same_name(a.name.trim(), b.name.trim()) && same_network_identity(a, b),
    )
}

// Match the simple, locale-independent case folding used for key and network identity.
fn same_name(a: &str, b: &str) -> bool {
    fn fold(c: char) -> char {
        let mut upper = c.to_uppercase();
        let first = upper.next().unwrap_or(c);
        let single = if upper.next().is_none() { first } else { c };
        single.to_lowercase().next().unwrap_or(single)
    }
    a.chars().map(fold).eq(b.chars().map(fold))
}

fn mapped<'a>(id: &'a str, mapping: &'a Mapping) -> &'a str {
    mapping.get(id).map_or(id, String::as_str)
}

fn uses_key(h: &RestoreHost) -> bool {
    h.host_protocol != RestoreHostProtocol::Telnet
        && h.auth_type == RestoreAuthType::Key
        && (!h.key_id.trim().is_empty() || h.private_key_pem.trim().is_empty())
}

fn host_or_jump(
    h: &RestoreHost,
    hosts: &HashMap<&str, &RestoreHost>,
    check: impl Fn(&RestoreHost) -> bool,
) -> bool {
    check(h)
        || (!h.jump_host_id.trim().is_empty()
            && h.jump_host_id != h.id
            && hosts.get(h.jump_host_id.as_str()).is_some_and(|j| {
                j.host_protocol != RestoreHostProtocol::Telnet
                    && j.jump_host_id.trim().is_empty()
                    && check(j)
            }))
}

fn key_ids(keys: &[RestoreKey]) -> HashSet<&str> {
    keys.iter()
        .filter(|k| !k.private_key_pem.trim().is_empty())
        .map(|k| k.id.as_str())
        .collect()
}

pub fn restore_keys_required(file: &RestoreSnapshot, local: &RestoreSnapshot) -> bool {
    let mapping = restore_key_mapping(&file.keys, &local.keys);
    let local_ids = key_ids(&local.keys);
    let file_ids = key_ids(&file.keys);
    let hosts = local
        .hosts
        .iter()
        .chain(&file.hosts)
        .map(|h| (h.id.as_str(), h))
        .collect();
    file.hosts.iter().any(|host| {
        host_or_jump(host, &hosts, |h| {
            uses_key(h)
                && !h.key_id.trim().is_empty()
                && file_ids.contains(h.key_id.as_str())
                && !local_ids.contains(mapped(&h.key_id, &mapping))
        })
    })
}

pub fn restore_networks_required(file: &RestoreSnapshot, local: &RestoreSnapshot) -> bool {
    let mapping = restore_network_mapping(&file.networks, &local.networks);
    let local_ids: HashSet<_> = local.networks.iter().map(|n| n.id.as_str()).collect();
    let file_ids: HashSet<_> = file.networks.iter().map(|n| n.id.as_str()).collect();
    file.hosts.iter().any(|h| {
        !h.network_id.trim().is_empty()
            && file_ids.contains(h.network_id.as_str())
            && !local_ids.contains(mapped(&h.network_id, &mapping))
    })
}

fn unique_name(base: &str, taken: impl Fn(&str) -> bool) -> String {
    if !taken(base) {
        return base.to_owned();
    }
    for i in 2.. {
        let candidate = format!("{base} ({i})");
        if !taken(&candidate) {
            return candidate;
        }
    }
    unreachable!()
}

fn unique_key_name(key: &RestoreKey, pool: &[RestoreKey]) -> String {
    let base = key.name.trim();
    unique_name(if base.is_empty() { "SSH" } else { base }, |s| {
        pool.iter()
            .any(|k| k.id != key.id && same_name(k.name.trim(), s))
    })
}

fn upsert<T>(list: &mut Vec<T>, value: T, id: impl Fn(&T) -> &str) {
    if let Some(i) = list.iter().position(|item| id(item) == id(&value)) {
        list[i] = value;
    } else {
        list.push(value);
    }
}

fn removed<T: Clone>(local: &[T], result: &[T], id: impl Fn(&T) -> &str) -> Vec<T> {
    let kept: HashSet<_> = result.iter().map(&id).collect();
    local
        .iter()
        .filter(|v| !kept.contains(id(v)))
        .cloned()
        .collect()
}

pub fn same_synced_host(a: &RestoreHost, b: &RestoreHost) -> bool {
    let mut comparable = a.clone();
    comparable.last_connected_at = b.last_connected_at;
    comparable
        .tmux_session_name
        .clone_from(&b.tmux_session_name);
    comparable
        .tmux_target_stamp
        .clone_from(&b.tmux_target_stamp);
    &comparable == b
}

pub fn same_synced_key(a: &RestoreKey, b: &RestoreKey) -> bool {
    a.id == b.id
        && a.name == b.name
        && a.passphrase == b.passphrase
        && a.public_key == b.public_key
        && a.fingerprint == b.fingerprint
        && a.algorithm_label == b.algorithm_label
        && normalize_pem(&a.private_key_pem) == normalize_pem(&b.private_key_pem)
}

pub fn same_synced_network(a: &RestoreNetwork, b: &RestoreNetwork) -> bool {
    if a.kind != b.kind {
        return false;
    }
    if a.kind == RestoreNetworkKind::Tailscale {
        return a.id == b.id && a.name == b.name && a.control_url == b.control_url;
    }
    let mut comparable = a.clone();
    comparable.revision = b.revision;
    &comparable == b
}

fn plan_keys(
    file: &[RestoreKey],
    local: &[RestoreKey],
    mapping: &Mapping,
    replace: bool,
) -> RestoreKeyPlan {
    let mapped_ids: HashSet<_> = mapping.values().collect();
    let mut pool: Vec<_> = local
        .iter()
        .filter(|k| !replace && !mapped_ids.contains(&k.id))
        .cloned()
        .collect();
    let mut result = if replace { vec![] } else { local.to_vec() };
    let mut added = vec![];
    let mut updated = vec![];
    for k in file {
        let target = local.iter().find(|v| Some(&v.id) == mapping.get(&k.id));
        let mut next = k.clone();
        next.private_key_pem = normalize_pem(&k.private_key_pem);
        if let Some(old) = target {
            next.id.clone_from(&old.id);
            next.created_at = old.created_at;
        }
        next.name = unique_key_name(&next, &pool);
        pool.push(next.clone());
        match target {
            None => added.push(next.clone()),
            Some(old) if !same_synced_key(old, &next) => updated.push(next.clone()),
            Some(_) => {}
        }
        if target.is_some() {
            upsert(&mut result, next, |v| &v.id);
        } else {
            result.push(next);
        }
    }
    RestoreKeyPlan {
        removed: removed(local, &result, |v| &v.id),
        result,
        added,
        updated,
    }
}

fn unique_network_name(network: &RestoreNetwork, occupied: &[RestoreNetwork]) -> String {
    unique_name(network.name.trim(), |name| {
        occupied
            .iter()
            .any(|v| v.kind == network.kind && v.id != network.id && same_name(v.name.trim(), name))
    })
}

fn plan_networks(
    file: &[RestoreNetwork],
    local: &[RestoreNetwork],
    mapping: &Mapping,
    opts: &RestoreOptions,
) -> RestoreNetworkPlan {
    let mut result = if opts.replace { vec![] } else { local.to_vec() };
    let (mut added, mut updated, mut identity_reset, mut skipped) =
        (vec![], vec![], vec![], vec![]);
    for n in file {
        let tailnet = n.kind == RestoreNetworkKind::Tailscale;
        let target = local.iter().find(|v| Some(&v.id) == mapping.get(&n.id));
        let mut next = n.clone();
        if let Some(old) = target {
            if tailnet {
                next = old.clone();
                next.name.clone_from(&n.name);
                next.control_url.clone_from(&n.control_url);
                if old.control_url != n.control_url {
                    identity_reset.push(old.clone());
                }
            } else {
                next.id.clone_from(&old.id);
                next.revision = old.revision;
            }
            if !same_synced_network(old, &next) {
                updated.push(next.clone());
            }
        } else {
            if tailnet && result.iter().filter(|v| v.kind == n.kind).count() >= MAX_TAILNET_ENTRIES
            {
                skipped.push(n.clone());
                continue;
            }
            next.name = unique_network_name(n, &result);
            next.revision = 1;
            if tailnet {
                next.device_name.clone_from(&opts.default_device_name);
            }
            added.push(next.clone());
        }
        if target.is_some() {
            upsert(&mut result, next, |v| &v.id);
        } else {
            result.push(next);
        }
    }
    RestoreNetworkPlan {
        removed: removed(local, &result, |n| &n.id),
        result,
        added,
        updated,
        identity_reset,
        skipped,
    }
}

fn update_host_memory(host: &mut RestoreHost, old: Option<&RestoreHost>) {
    host.last_connected_at = old.map_or(0, |h| h.last_connected_at);
    let same = old.filter(|v| {
        v.persistence == RestoreSessionPersistence::Tmux
            && host.persistence == v.persistence
            && host.id == v.id
            && host.host == v.host
            && host.port == v.port
            && host.username == v.username
            && host.jump_host_id == v.jump_host_id
            && (!host.jump_host_id.trim().is_empty() || host.network_id == v.network_id)
    });
    host.tmux_session_name = same
        .map(|h| h.tmux_session_name.clone())
        .unwrap_or_default();
    host.tmux_target_stamp = same
        .map(|h| h.tmux_target_stamp.clone())
        .unwrap_or_default();
}

// A replacement may still reference a local jump omitted from the file.
// Walk from retained rows only so unrelated local chains remain removable.
fn retain_referenced_jumps(local: &[RestoreHost], result: &mut Vec<RestoreHost>) {
    let by_id: HashMap<_, _> = local.iter().map(|h| (h.id.as_str(), h)).collect();
    let mut retained: HashSet<_> = result.iter().map(|h| h.id.clone()).collect();
    let mut index = 0;
    while index < result.len() {
        let id = &result[index].jump_host_id;
        if !id.trim().is_empty()
            && let Some(&jump) = by_id.get(id.as_str())
            && retained.insert(id.clone())
        {
            result.push(jump.clone());
        }
        index += 1;
    }
}

fn plan_hosts(
    file: &RestoreSnapshot,
    local: &RestoreSnapshot,
    keys: &Mapping,
    networks: &Mapping,
    replace: bool,
    skipped_ids: &[String],
) -> RestoreHostPlan {
    let mut result = if replace { vec![] } else { local.hosts.clone() };
    let (mut added, mut updated, mut skipped) = (vec![], vec![], vec![]);
    for h in &file.hosts {
        let old = local.hosts.iter().find(|v| v.id == h.id);
        if skipped_ids.contains(&h.id) {
            skipped.push(h.clone());
            if replace {
                result.extend(old.cloned());
            }
            continue;
        }
        let mut next = h.clone();
        if !h.key_id.trim().is_empty() {
            next.key_id = mapped(&h.key_id, keys).to_owned();
        }
        if !h.network_id.trim().is_empty() {
            next.network_id = mapped(&h.network_id, networks).to_owned();
        }
        update_host_memory(&mut next, old);
        // A version that does not know the import leaves it out of its backups.
        if next.ssh_config.is_none() {
            next.ssh_config = old.and_then(|h| h.ssh_config.clone());
        }
        if let Some(v) = old {
            if !same_synced_host(v, &next) {
                updated.push(next.clone());
            }
        } else {
            added.push(next.clone());
        }
        if old.is_some() {
            upsert(&mut result, next, |v| &v.id);
        } else {
            result.push(next);
        }
    }
    if replace {
        retain_referenced_jumps(&local.hosts, &mut result);
    }
    let (group_order, collapsed_groups) = if replace {
        (file.group_order.clone(), file.collapsed_groups.clone())
    } else {
        let mut order = local.group_order.clone();
        order.extend(
            file.group_order
                .iter()
                .filter(|g| !local.group_order.contains(g))
                .cloned(),
        );
        (order, local.collapsed_groups.clone())
    };
    let layout_changed = group_order != local.group_order
        || collapsed_groups.iter().collect::<HashSet<_>>()
            != local.collapsed_groups.iter().collect()
        || result
            .iter()
            .map(|h| &h.id)
            .ne(local.hosts.iter().map(|h| &h.id));
    RestoreHostPlan {
        removed: removed(&local.hosts, &result, |h| &h.id),
        result,
        added,
        updated,
        skipped,
        group_order,
        collapsed_groups,
        layout_changed,
    }
}

pub fn restore_remap_key(key: &str, mapping: &Mapping) -> String {
    if let Some((id, path)) = key.split_once('/')
        && !id.is_empty()
        && let Some(target) = mapping.get(id)
    {
        return format!("{target}/{path}");
    }
    key.to_owned()
}

fn plan_fingerprints(
    file: &[RestoreFingerprint],
    local: &Mapping,
    networks: &Mapping,
    replace: bool,
) -> RestoreFingerprintPlan {
    let remapped: Mapping = file
        .iter()
        .map(|f| (restore_remap_key(&f.key, networks), f.value.clone()))
        .collect();
    let mut removed_keys: Vec<_> = local
        .keys()
        .filter(|k| replace && !remapped.contains_key(*k))
        .cloned()
        .collect();
    removed_keys.sort_unstable();
    let result = reconcile_fingerprints(local, &remapped, &removed_keys);
    let mut plan = RestoreFingerprintPlan {
        result,
        upserts: remapped,
        added: 0,
        updated: 0,
        skipped: 0,
        removed_keys,
    };
    count_fingerprints(&mut plan, local, &[]);
    plan
}

/// The records in `blocked` stay in the plan, or a replacement would take them for ones the backup
/// does not have and remove them. Applying it holds them back.
fn count_fingerprints(plan: &mut RestoreFingerprintPlan, local: &Mapping, blocked: &[String]) {
    (plan.added, plan.updated, plan.skipped) = (0, 0, 0);
    for (key, value) in &plan.upserts {
        let old = local.get(key);
        if old == Some(value) {
            continue;
        }
        *(if blocked.contains(key) {
            &mut plan.skipped
        } else if old.is_some() {
            &mut plan.updated
        } else {
            &mut plan.added
        }) += 1;
    }
}

pub fn restore_plan(
    file: &RestoreSnapshot,
    local: &RestoreSnapshot,
    opts: &RestoreOptions,
) -> RestoreChanges {
    let km = restore_key_mapping(&file.keys, &local.keys);
    let nm = restore_network_mapping(&file.networks, &local.networks);
    let keys = opts
        .keys
        .then(|| plan_keys(&file.keys, &local.keys, &km, opts.replace));
    let networks = opts
        .networks
        .then(|| plan_networks(&file.networks, &local.networks, &nm, opts));
    let hosts = opts
        .hosts
        .then(|| plan_hosts(file, local, &km, &nm, opts.replace, &[]));
    let trusted: Mapping = local
        .fingerprints
        .iter()
        .map(|f| (f.key.clone(), f.value.clone()))
        .collect();
    let fingerprints = opts
        .fingerprints
        .then(|| plan_fingerprints(&file.fingerprints, &trusted, &nm, opts.replace));
    let mut changes = RestoreChanges {
        hosts,
        keys,
        networks,
        fingerprints,
        dangling_keys: 0,
        dangling_networks: 0,
        selectable: false,
    };
    // Applying the plan holds these back in any case. The preview says so instead of counting them.
    let blocked = blocked_in_preview(&changes, file, local);
    if !blocked.host_ids.is_empty() {
        let next = plan_hosts(file, local, &km, &nm, opts.replace, &blocked.host_ids);
        let mut first = RestoreChanges {
            hosts: changes.hosts.replace(next),
            ..Default::default()
        };
        first.zeroize();
    }
    if let Some(plan) = &mut changes.fingerprints {
        count_fingerprints(plan, &trusted, &blocked.fingerprint_keys);
    }
    if changes.skipped() > 0 && !(opts.networks && opts.keys) {
        let wider = RestoreOptions {
            networks: true,
            keys: true,
            ..opts.clone()
        };
        let mut wider = restore_plan(file, local, &wider);
        changes.selectable = wider.skipped() < changes.skipped();
        wider.zeroize();
    }
    let RestoreChanges {
        hosts,
        keys,
        networks,
        ..
    } = &changes;
    let final_keys = key_ids(keys.as_ref().map_or(&local.keys, |p| &p.result));
    let final_networks: HashSet<_> = networks
        .as_ref()
        .map_or(&local.networks, |p| &p.result)
        .iter()
        .map(|n| &n.id)
        .collect();
    let final_hosts = hosts.as_ref().map_or(&local.hosts, |p| &p.result);
    let by_id = final_hosts.iter().map(|h| (h.id.as_str(), h)).collect();
    let dangling_keys = final_hosts
        .iter()
        .filter(|h| {
            host_or_jump(h, &by_id, |v| {
                uses_key(v)
                    && (v.key_id.trim().is_empty() || !final_keys.contains(v.key_id.as_str()))
            })
        })
        .count() as i32;
    let dangling_networks = final_hosts
        .iter()
        .filter(|h| !h.network_id.trim().is_empty() && !final_networks.contains(&h.network_id))
        .count() as i32;
    RestoreChanges {
        dangling_keys,
        dangling_networks,
        ..changes
    }
}

pub fn reconcile_keys(
    current: &[RestoreKey],
    planned: &[RestoreKey],
    removed_ids: &[String],
) -> Vec<RestoreKey> {
    let mut result = vec![];
    for k in planned.iter().chain(
        current
            .iter()
            .filter(|c| !planned.iter().any(|v| v.id == c.id) && !removed_ids.contains(&c.id)),
    ) {
        let mut next = k.clone();
        if let Some(old) = current.iter().find(|v| v.id == k.id) {
            next.created_at = old.created_at;
        }
        next.name = unique_key_name(&next, &result);
        result.push(next);
    }
    result
}

pub fn reconcile_hosts(
    current: &[RestoreHost],
    planned: &[RestoreHost],
    removed_ids: &[String],
) -> Vec<RestoreHost> {
    let mut result = planned.to_vec();
    for h in &mut result {
        if let Some(old) = current.iter().find(|v| v.id == h.id) {
            update_host_memory(h, Some(old));
        }
    }
    result.extend(
        current
            .iter()
            .filter(|v| !removed_ids.contains(&v.id) && !planned.iter().any(|h| h.id == v.id))
            .cloned(),
    );
    // Failed dependencies may have restored a different jump reference.
    retain_referenced_jumps(current, &mut result);
    result
}

fn merge_network(current: &RestoreNetwork, planned: &RestoreNetwork) -> RestoreNetwork {
    if planned.kind == RestoreNetworkKind::Tailscale {
        let mut next = current.clone();
        next.name.clone_from(&planned.name);
        next.control_url.clone_from(&planned.control_url);
        next
    } else {
        let changed = current.proxy_type != planned.proxy_type
            || current.proxy_host != planned.proxy_host
            || current.proxy_port != planned.proxy_port
            || current.username != planned.username
            || current.password != planned.password
            || current.extra_ca_pem != planned.extra_ca_pem;
        let mut next = planned.clone();
        next.revision = current.revision.wrapping_add(i32::from(changed));
        next
    }
}

// Keep local identities and their capacity before admitting new entries, then restore display order.
#[derive(Clone, Copy, PartialOrd, Ord, PartialEq, Eq)]
enum NetworkPriority {
    KeepLocal,
    UpdateExisting,
    Add,
}

pub fn reconcile_networks(
    current: &[RestoreNetwork],
    planned: &[RestoreNetwork],
    removed_ids: &[String],
    failed_reset_ids: &[String],
    failed_remove_ids: &[String],
) -> Option<Vec<RestoreNetwork>> {
    let local: HashMap<_, _> = current.iter().map(|n| (&n.id, n)).collect();
    let planned_ids: HashSet<_> = planned.iter().map(|n| &n.id).collect();
    if local.len() != current.len() || planned_ids.len() != planned.len() {
        return None;
    }

    let cleanup_failed =
        |id: &String| failed_reset_ids.contains(id) || failed_remove_ids.contains(id);
    let mut candidates = Vec::new();
    for p in planned {
        let entry = match local.get(&p.id).copied() {
            Some(c) if cleanup_failed(&p.id) => (NetworkPriority::KeepLocal, c.clone()),
            None if cleanup_failed(&p.id) => continue,
            Some(c) => {
                if c.kind != p.kind {
                    return None;
                }
                let priority = if same_name(c.name.trim(), p.name.trim()) {
                    NetworkPriority::KeepLocal
                } else {
                    NetworkPriority::UpdateExisting
                };
                (priority, merge_network(c, p))
            }
            None => (NetworkPriority::Add, p.clone()),
        };
        candidates.push(entry);
    }
    for c in current {
        if !planned_ids.contains(&c.id) && (!removed_ids.contains(&c.id) || cleanup_failed(&c.id)) {
            candidates.push((NetworkPriority::KeepLocal, c.clone()));
        }
    }
    let order: HashMap<_, _> = candidates
        .iter()
        .enumerate()
        .map(|(index, (_, entry))| (entry.id.clone(), index))
        .collect();
    candidates.sort_by_key(|(priority, _)| *priority);
    let mut tailnets = 0;
    let mut result = Vec::new();
    for (priority, mut entry) in candidates {
        if entry.kind == RestoreNetworkKind::Tailscale {
            if tailnets == MAX_TAILNET_ENTRIES {
                if priority == NetworkPriority::Add {
                    continue;
                }
                return None;
            }
            tailnets += 1;
        }
        let name = unique_network_name(&entry, &result);
        if priority == NetworkPriority::KeepLocal {
            // Existing protected records can only be kept together when their names are valid.
            if name != entry.name.trim() {
                return None;
            }
        } else {
            entry.name = name;
        }
        result.push(entry);
    }
    result.sort_by_key(|entry| order[&entry.id]);
    Some(result)
}

pub fn reconcile_fingerprints(
    current: &Mapping,
    planned: &Mapping,
    removed_keys: &[String],
) -> Mapping {
    let mut result = current.clone();
    for key in removed_keys {
        result.remove(key);
    }
    result.extend(planned.clone());
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn snapshot() -> RestoreSnapshot {
        RestoreSnapshot {
            hosts: vec![],
            keys: vec![],
            networks: vec![],
            fingerprints: vec![],
            group_order: vec![],
            collapsed_groups: vec![],
        }
    }

    #[test]
    fn layout_changes_without_any_entity_edits() {
        let mut file = snapshot();
        file.group_order.push("work".into());
        let plan = plan_hosts(
            &file,
            &snapshot(),
            &Mapping::new(),
            &Mapping::new(),
            false,
            &[],
        );
        assert!(plan.layout_changed);
        assert!(plan.added.is_empty() && plan.updated.is_empty() && plan.removed.is_empty());
    }

    #[test]
    fn confirmed_removals_do_not_include_later_fingerprints() {
        let local = Mapping::from([("old".into(), "one".into())]);
        let mut current = local.clone();
        current.insert("late".into(), "two".into());
        for replace in [false, true] {
            let plan = plan_fingerprints(&[], &local, &Mapping::new(), replace);
            let result = reconcile_fingerprints(&current, &plan.upserts, &plan.removed_keys);
            assert_eq!(result.contains_key("old"), !replace);
            assert_eq!(result["late"], "two");
        }
    }

    #[test]
    fn fingerprint_upserts_only_include_remapped_backup_entries() {
        let preview = Mapping::from([
            ("updated".into(), "old".into()),
            ("forgotten".into(), "old".into()),
        ]);
        let file = [RestoreFingerprint {
            key: "remote/server".into(),
            value: "trusted".into(),
        }];
        let mapping = Mapping::from([("remote".into(), "local".into())]);
        let plan = plan_fingerprints(&file, &preview, &mapping, false);
        assert_eq!(plan.result.len(), 3);
        assert_eq!(
            plan.upserts,
            Mapping::from([("local/server".into(), "trusted".into())])
        );
        let current = Mapping::from([("updated".into(), "new".into())]);
        let after = reconcile_fingerprints(&current, &plan.upserts, &plan.removed_keys);
        assert_eq!(after["updated"], "new");
        assert!(!after.contains_key("forgotten"));
    }

    fn tailnet(id: &str, name: &str) -> RestoreNetwork {
        RestoreNetwork {
            id: id.into(),
            name: name.into(),
            kind: RestoreNetworkKind::Tailscale,
            revision: 1,
            control_url: id.into(),
            device_name: String::new(),
            proxy_type: RestoreProxyType::Socks5,
            proxy_host: String::new(),
            proxy_port: 1080,
            username: String::new(),
            password: String::new(),
            extra_ca_pem: String::new(),
        }
    }

    #[test]
    fn reserved_networks_win_name_collisions_without_changing_display_order() {
        let remove = tailnet("remove", "Σ");
        let reset = tailnet("reset", "Σ (2)");
        let late = tailnet("late", "Σ (3)");
        let imported = tailnet("imported", "ς");
        let edited = tailnet("edited", "existing");
        let current = [remove.clone(), reset.clone(), edited.clone(), late.clone()];
        let planned = [
            imported.clone(),
            tailnet("reset", "other"),
            tailnet("edited", "ς"),
        ];
        let result = reconcile_networks(
            &current,
            &planned,
            std::slice::from_ref(&remove.id),
            std::slice::from_ref(&reset.id),
            std::slice::from_ref(&remove.id),
        )
        .unwrap();
        assert_eq!(
            result.iter().map(|n| n.name.as_str()).collect::<Vec<_>>(),
            ["ς (5)", "Σ (2)", "ς (4)", "Σ", "Σ (3)"]
        );
        assert_eq!(result[1], reset);
        assert_eq!(result[3], remove);
        assert_eq!(result[4], late);
        let opts = RestoreOptions {
            replace: false,
            hosts: false,
            networks: true,
            keys: false,
            fingerprints: false,
            default_device_name: String::new(),
        };
        let preview = plan_networks(&[imported], &current, &Mapping::new(), &opts);
        assert_eq!(preview.added[0].name, "ς (4)");
    }

    fn proxy(id: &str, account: &str) -> RestoreNetwork {
        RestoreNetwork {
            kind: RestoreNetworkKind::Proxy,
            proxy_host: "proxy.example".into(),
            username: account.into(),
            password: format!("secret of {id}"),
            ..tailnet(id, "Office")
        }
    }

    fn telnet(id: &str, network: &str, jump: &str) -> RestoreHost {
        RestoreHost {
            id: id.into(),
            label: id.into(),
            host_protocol: RestoreHostProtocol::Telnet,
            host: "10.0.0.5".into(),
            port: 23,
            username: String::new(),
            auth_type: RestoreAuthType::Password,
            password: String::new(),
            key_id: String::new(),
            private_key_pem: String::new(),
            passphrase: String::new(),
            use_mosh: false,
            jump_host_id: jump.into(),
            network_id: network.into(),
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

    #[test]
    fn hosts_do_not_move_to_the_same_proxy_with_another_account() {
        let ids = |rows: &[RestoreHost]| rows.iter().map(|h| h.id.clone()).collect::<Vec<_>>();
        for replace in [false, true] {
            // The ID and account on this device, and whether networks are restored too.
            for (id, account, selected) in [
                ("theirs", "alice", false),
                ("theirs", "alice", true),
                ("theirs", "bob", false),
                ("theirs", "bob", true),
                ("ours", "bob", false),
                ("ours", "bob", true),
            ] {
                let case = format!("{id} {account} {selected} {replace}");
                let mut file = snapshot();
                file.networks = vec![proxy("ours", "alice")];
                file.hosts = vec![
                    telnet("new", "ours", ""),
                    telnet("behind", "", "new"),
                    telnet("changed", "ours", ""),
                    telnet("direct", "", ""),
                ];
                let mut local = snapshot();
                local.networks = vec![proxy(id, account)];
                local.hosts = vec![telnet("changed", id, "")];
                local.hosts[0].host = "10.0.0.9".into();
                let opts = RestoreOptions {
                    replace,
                    hosts: true,
                    networks: selected,
                    keys: false,
                    fingerprints: false,
                    default_device_name: String::new(),
                };
                let plan = restore_plan(&file, &local, &opts);
                let hosts = plan.hosts.unwrap();
                assert!(hosts.removed.is_empty(), "{case}");
                assert_eq!(plan.dangling_networks, 0, "{case}");
                assert_eq!(plan.selectable, !hosts.skipped.is_empty(), "{case}");
                // One more entry only for another account, however often it was made.
                if let Some(networks) = &plan.networks {
                    let added = networks.added.iter().map(|n| n.name.as_str());
                    let name = if replace { "Office" } else { "Office (2)" };
                    let expected = (id != "ours" && account == "bob").then_some(name);
                    assert_eq!(
                        added.collect::<Vec<_>>(),
                        Vec::from_iter(expected),
                        "{case}"
                    );
                }
                if account == "alice" || selected {
                    assert!(hosts.skipped.is_empty(), "{case}");
                    let network = if account == "alice" { id } else { "ours" };
                    for host in hosts.result.iter().filter(|h| !h.network_id.is_empty()) {
                        assert_eq!(host.network_id, network, "{case}");
                    }
                    assert_eq!(hosts.result.len(), 4, "{case}");
                } else {
                    assert_eq!(ids(&hosts.skipped), ["new", "behind", "changed"], "{case}");
                    assert_eq!(ids(&hosts.added), ["direct"], "{case}");
                    assert!(hosts.updated.is_empty(), "{case}");
                    // The one of this device stays as it is.
                    assert!(hosts.result.contains(&local.hosts[0]), "{case}");
                    assert_eq!(hosts.result.len(), 2, "{case}");
                    // A network this device lacks can be selected along with the hosts.
                    assert_eq!(restore_networks_required(&file, &local), id != "ours");
                }
            }
        }
    }

    #[test]
    fn fingerprints_of_another_account_are_neither_counted_nor_removed() {
        let trust = |rows: &[(&str, &str)]| {
            rows.iter()
                .map(|(key, value)| RestoreFingerprint {
                    key: (*key).into(),
                    value: (*value).into(),
                })
                .collect::<Vec<_>>()
        };
        for (id, replace) in [("ours", false), ("ours", true), ("theirs", false)] {
            let mut file = snapshot();
            file.networks = vec![proxy("ours", "alice")];
            file.fingerprints = trust(&[
                ("ours/new:22", "a"),
                ("ours/changed:22", "a"),
                ("ours/same:22", "a"),
                ("direct:22", "a"),
            ]);
            let mut local = snapshot();
            local.networks = vec![proxy(id, "bob")];
            local.fingerprints = trust(&[
                ("ours/changed:22", "b"),
                ("ours/same:22", "a"),
                ("ours/gone:22", "b"),
            ]);
            let plan = |networks| {
                let opts = RestoreOptions {
                    replace,
                    hosts: false,
                    networks,
                    keys: false,
                    fingerprints: true,
                    default_device_name: String::new(),
                };
                restore_plan(&file, &local, &opts)
            };
            let counts = |plan: &RestoreChanges| {
                let p = plan.fingerprints.as_ref().unwrap();
                (p.added, p.updated, p.skipped)
            };
            let alone = plan(false);
            assert_eq!(counts(&alone), (1, 0, 2), "{id} {replace}");
            assert!(alone.selectable);
            let both = plan(true);
            assert_eq!(counts(&both), (2, 1, 0), "{id} {replace}");
            assert!(!both.selectable);
            // Only what the backup does not have goes, and a record held back keeps its value.
            let p = alone.fingerprints.unwrap();
            let removed: &[&str] = if replace { &["ours/gone:22"] } else { &[] };
            assert_eq!(p.removed_keys, removed);
            let blocked = ["ours/new:22".into(), "ours/changed:22".into()];
            let map: Mapping = local
                .fingerprints
                .iter()
                .map(|f| (f.key.clone(), f.value.clone()))
                .collect();
            let next = crate::restore_apply::apply_fingerprint_plan(
                &map,
                &map,
                &p.upserts,
                &p.removed_keys,
                &blocked,
            );
            assert_eq!(next.result["ours/changed:22"], "b");
            assert!(!next.result.contains_key("ours/new:22"));
            assert_eq!(next.result.contains_key("ours/gone:22"), !replace);
        }
    }

    #[test]
    fn selecting_more_is_only_suggested_where_it_helps() {
        let options = RestoreOptions {
            replace: false,
            hosts: true,
            networks: false,
            keys: false,
            fingerprints: false,
            default_device_name: String::new(),
        };
        let full: Vec<_> = (0..8)
            .map(|i| tailnet(&i.to_string(), &format!("group{i}")))
            .collect();
        for (network, jump, local, helps) in [
            ("ours", "", vec![], true),
            // The jump host is in neither place.
            ("ours", "nowhere", vec![], false),
            // The backup does not have the network either.
            ("lost", "", vec![], false),
            // There is no room for one more.
            ("extra", "", full, false),
        ] {
            let mut file = snapshot();
            file.networks = vec![proxy("ours", "alice"), tailnet("extra", "extra")];
            file.hosts = vec![telnet("h", network, jump)];
            let mut here = snapshot();
            here.networks = local;
            let plan = restore_plan(&file, &here, &options);
            assert_eq!(plan.hosts.unwrap().skipped.len(), 1);
            assert_eq!(plan.selectable, helps, "{network} {jump}");
        }
    }

    #[test]
    fn local_tailnets_reserve_capacity_before_new_entries() {
        let current: Vec<_> = (0..8)
            .map(|i| tailnet(&i.to_string(), &format!("group{i}")))
            .collect();
        let mut planned = vec![tailnet("new", "new")];
        planned.extend_from_slice(&current[..6]);
        planned[1].name = "renamed".into();
        let removed = [current[6].id.clone()];
        // The deletion failed; the eighth entry was added locally after preview.
        let result = reconcile_networks(&current, &planned, &removed, &[], &removed).unwrap();
        assert_eq!(result.len(), 8);
        assert_eq!(result[0].name, "renamed");
        assert!(current.iter().all(|c| result.iter().any(|n| n.id == c.id)));

        // Successful deletion frees exactly one slot.
        let result = reconcile_networks(&current, &planned, &removed, &[], &[]).unwrap();
        assert_eq!(result.len(), 8);
        assert_eq!(result[0].id, "new");
        assert!(result.contains(&current[7]));
    }

    #[test]
    fn conflicting_protected_legacy_records_abort_the_write() {
        assert!(
            reconcile_networks(
                &[tailnet("a", "same"), tailnet("b", "Same")],
                &[],
                &[],
                &[],
                &[]
            )
            .is_none()
        );
        let too_many: Vec<_> = (0..9)
            .map(|i| tailnet(&i.to_string(), &i.to_string()))
            .collect();
        assert!(reconcile_networks(&too_many, &[], &[], &[], &[]).is_none());
    }

    #[test]
    fn normalized_keys_keep_local_identity_and_creation_time() {
        let original = RestoreKey {
            id: "local".into(),
            name: "Original".into(),
            private_key_pem: "\u{feff} key\r\n".into(),
            passphrase: "pass".into(),
            public_key: String::new(),
            fingerprint: String::new(),
            algorithm_label: String::new(),
            created_at: 3,
        };
        let file = [RestoreKey {
            id: "file".into(),
            name: "New".into(),
            private_key_pem: "key".into(),
            created_at: 77,
            ..original.clone()
        }];
        let local = [original];
        let mapping = restore_key_mapping(&file, &local);
        let plan = plan_keys(&file, &local, &mapping, false);
        assert_eq!(plan.updated.len(), 1);
        assert_eq!(plan.result[0].created_at, 3);
        assert_eq!(plan.result[0].id, "local");
        assert_eq!(plan.result[0].private_key_pem, "key");
    }
}
