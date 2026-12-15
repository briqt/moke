// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_sync::restore_plan::{self as domain, *};
use std::collections::HashMap;

#[uniffi::remote(Enum)]
pub enum RestoreHostProtocol {
    Ssh,
    Telnet,
}

#[uniffi::remote(Enum)]
pub enum RestoreAuthType {
    Password,
    Key,
    TailscaleSsh,
}

#[uniffi::remote(Enum)]
pub enum RestoreSessionPersistence {
    None,
    Tmux,
}

#[uniffi::remote(Enum)]
pub enum RestoreTelnetCharset {
    Utf8,
    Gb18030,
}

#[uniffi::remote(Enum)]
pub enum RestoreTelnetBackspace {
    Del,
    CtrlH,
}

#[uniffi::remote(Enum)]
pub enum RestoreNetworkKind {
    Proxy,
    Tailscale,
}

#[uniffi::remote(Enum)]
pub enum RestoreProxyType {
    Socks5,
    Socks4,
    Http,
    Https,
}

#[uniffi::remote(Record)]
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
}

#[uniffi::remote(Record)]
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

#[uniffi::remote(Record)]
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

#[uniffi::remote(Record)]
pub struct RestoreFingerprint {
    pub key: String,
    pub value: String,
}

#[uniffi::remote(Record)]
pub struct RestoreSnapshot {
    pub hosts: Vec<RestoreHost>,
    pub networks: Vec<RestoreNetwork>,
    pub keys: Vec<RestoreKey>,
    pub fingerprints: Vec<RestoreFingerprint>,
    pub group_order: Vec<String>,
    pub collapsed_groups: Vec<String>,
}

#[uniffi::remote(Record)]
pub struct RestoreOptions {
    pub replace: bool,
    pub hosts: bool,
    pub networks: bool,
    pub keys: bool,
    pub fingerprints: bool,
    pub default_device_name: String,
}

#[uniffi::remote(Record)]
pub struct RestoreHostPlan {
    pub result: Vec<RestoreHost>,
    pub added: Vec<RestoreHost>,
    pub updated: Vec<RestoreHost>,
    pub removed: Vec<RestoreHost>,
    pub group_order: Vec<String>,
    pub collapsed_groups: Vec<String>,
    pub layout_changed: bool,
}

#[uniffi::remote(Record)]
pub struct RestoreKeyPlan {
    pub result: Vec<RestoreKey>,
    pub added: Vec<RestoreKey>,
    pub updated: Vec<RestoreKey>,
    pub removed: Vec<RestoreKey>,
}

#[uniffi::remote(Record)]
pub struct RestoreNetworkPlan {
    pub result: Vec<RestoreNetwork>,
    pub added: Vec<RestoreNetwork>,
    pub updated: Vec<RestoreNetwork>,
    pub removed: Vec<RestoreNetwork>,
    pub identity_reset: Vec<RestoreNetwork>,
    pub skipped: Vec<RestoreNetwork>,
}

#[uniffi::remote(Record)]
pub struct RestoreFingerprintPlan {
    pub result: HashMap<String, String>,
    pub upserts: HashMap<String, String>,
    pub added: i32,
    pub updated: i32,
    pub removed_keys: Vec<String>,
}

#[uniffi::remote(Record)]
pub struct RestoreChanges {
    pub hosts: Option<RestoreHostPlan>,
    pub keys: Option<RestoreKeyPlan>,
    pub networks: Option<RestoreNetworkPlan>,
    pub fingerprints: Option<RestoreFingerprintPlan>,
    pub dangling_keys: i32,
    pub dangling_networks: i32,
}

#[uniffi::export]
pub fn restore_plan(
    file: RestoreSnapshot,
    local: RestoreSnapshot,
    options: RestoreOptions,
) -> RestoreChanges {
    domain::restore_plan(&file, &local, &options)
}

#[uniffi::export]
pub fn restore_key_mapping(
    file: Vec<RestoreKey>,
    local: Vec<RestoreKey>,
) -> HashMap<String, String> {
    domain::restore_key_mapping(&file, &local)
}

#[uniffi::export]
pub fn restore_network_mapping(
    file: Vec<RestoreNetwork>,
    local: Vec<RestoreNetwork>,
) -> HashMap<String, String> {
    domain::restore_network_mapping(&file, &local)
}

#[uniffi::export]
pub fn restore_keys_required(file: RestoreSnapshot, local: RestoreSnapshot) -> bool {
    domain::restore_keys_required(&file, &local)
}

#[uniffi::export]
pub fn restore_networks_required(file: RestoreSnapshot, local: RestoreSnapshot) -> bool {
    domain::restore_networks_required(&file, &local)
}

#[uniffi::export]
pub fn restore_remap_key(key: String, mapping: HashMap<String, String>) -> String {
    domain::restore_remap_key(&key, &mapping)
}

#[uniffi::export]
pub fn reconcile_keys(
    current: Vec<RestoreKey>,
    planned: Vec<RestoreKey>,
    removed_ids: Vec<String>,
) -> Vec<RestoreKey> {
    domain::reconcile_keys(&current, &planned, &removed_ids)
}

#[uniffi::export]
pub fn reconcile_hosts(
    current: Vec<RestoreHost>,
    planned: Vec<RestoreHost>,
    removed_ids: Vec<String>,
) -> Vec<RestoreHost> {
    domain::reconcile_hosts(&current, &planned, &removed_ids)
}

#[derive(Debug, uniffi::Error)]
pub enum RestoreNetworkError {
    ConflictingLocalRecords,
}

impl std::fmt::Display for RestoreNetworkError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Conflicting local networks")
    }
}

impl std::error::Error for RestoreNetworkError {}

#[uniffi::export]
pub fn reconcile_networks(
    current: Vec<RestoreNetwork>,
    planned: Vec<RestoreNetwork>,
    removed_ids: Vec<String>,
    failed_reset_ids: Vec<String>,
    failed_remove_ids: Vec<String>,
) -> Result<Vec<RestoreNetwork>, RestoreNetworkError> {
    domain::reconcile_networks(
        &current,
        &planned,
        &removed_ids,
        &failed_reset_ids,
        &failed_remove_ids,
    )
    .ok_or(RestoreNetworkError::ConflictingLocalRecords)
}

#[uniffi::export]
pub fn reconcile_fingerprints(
    current: HashMap<String, String>,
    planned: HashMap<String, String>,
    removed_keys: Vec<String>,
) -> HashMap<String, String> {
    domain::reconcile_fingerprints(&current, &planned, &removed_keys)
}

#[uniffi::export]
pub fn same_synced_host(a: RestoreHost, b: RestoreHost) -> bool {
    domain::same_synced_host(&a, &b)
}

#[uniffi::export]
pub fn same_synced_key(a: RestoreKey, b: RestoreKey) -> bool {
    domain::same_synced_key(&a, &b)
}

#[uniffi::export]
pub fn same_synced_network(a: RestoreNetwork, b: RestoreNetwork) -> bool {
    domain::same_synced_network(&a, &b)
}

use moke_sync::restore_apply::{
    self as apply, RestoreBlocked, RestoreFingerprintApply, RestoreOverall, RestoreStaleness,
    RestoreStep,
};

#[uniffi::remote(Record)]
pub struct RestoreStaleness {
    pub hosts: bool,
    pub layout: bool,
    pub keys: bool,
    pub networks: bool,
}

#[uniffi::remote(Record)]
pub struct RestoreBlocked {
    pub host_ids: Vec<String>,
    pub fingerprint_keys: Vec<String>,
}

#[uniffi::remote(Record)]
pub struct RestoreFingerprintApply {
    pub result: HashMap<String, String>,
    pub written: Vec<String>,
    pub conflicts: Vec<String>,
    pub blocked: Vec<String>,
}

#[uniffi::remote(Enum)]
pub enum RestoreStep {
    Committed,
    Unchanged,
    Partial,
    Skipped,
    Failed,
}

#[uniffi::remote(Enum)]
pub enum RestoreOverall {
    AllSucceeded,
    PartlyRestored,
    Failed,
}

/// Once before any side effect, and again inside each step's store lock.
#[uniffi::export]
pub fn restore_stale(
    preview: RestoreSnapshot,
    current: RestoreSnapshot,
    opts: RestoreOptions,
) -> RestoreStaleness {
    apply::restore_stale(&preview, &current, &opts)
}

#[uniffi::export]
pub fn restore_blocked(
    changes: RestoreChanges,
    file: RestoreSnapshot,
    preview: RestoreSnapshot,
    current: RestoreSnapshot,
) -> RestoreBlocked {
    apply::restore_blocked(&changes, &file, &preview, &current)
}

#[uniffi::export]
pub fn apply_fingerprint_plan(
    current: HashMap<String, String>,
    preview: HashMap<String, String>,
    upserts: HashMap<String, String>,
    removed_keys: Vec<String>,
    blocked_keys: Vec<String>,
) -> RestoreFingerprintApply {
    apply::apply_fingerprint_plan(&current, &preview, &upserts, &removed_keys, &blocked_keys)
}

#[uniffi::export]
pub fn summarize_restore(steps: Vec<RestoreStep>) -> RestoreOverall {
    apply::summarize_restore(&steps)
}
