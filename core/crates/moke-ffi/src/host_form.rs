// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Enum)]
pub enum LoadState {
    Loading,
    Unreadable,
    Ready,
}

#[uniffi::remote(Enum)]
pub enum DraftAuth {
    Password,
    Key,
    TailscaleSsh,
}

#[uniffi::remote(Enum)]
pub enum DraftNetworkKind {
    Tailscale,
    Proxy,
}

#[uniffi::remote(Record)]
pub struct DraftJump {
    pub telnet: bool,
    pub chained: bool,
    pub uses_key_store: bool,
    pub key_usable: bool,
}

#[uniffi::remote(Record)]
pub struct DraftNetwork {
    pub kind: DraftNetworkKind,
    pub carries_udp: bool,
}

#[uniffi::remote(Record)]
pub struct HostDraft {
    pub telnet: bool,
    pub host: String,
    pub port: String,
    pub username: String,
    pub auth: DraftAuth,
    pub key_id: String,
    pub authentication_chosen: bool,
    pub saved_auth: DraftAuth,
    pub saved_key_id: String,
    pub saved_inline_key: bool,
    pub use_mosh: bool,
    pub jump_host_id: String,
    pub network_id: String,
    pub forward_ports: String,
    pub hosts: LoadState,
    pub keys: LoadState,
    pub networks: LoadState,
    pub key_available: Option<bool>,
    pub jump: Option<DraftJump>,
    pub network: Option<DraftNetwork>,
}

#[uniffi::remote(Enum)]
pub enum HostDraftError {
    HostInvalid,
    PortInvalid,
    UsernameInvalid,
    KeysLoading,
    KeysUnreadable,
    KeyMissing,
    KeyRequired,
    TailnetSshRoute,
    RouteLoading,
    HostsUnreadable,
    JumpMissing,
    JumpChain,
    JumpKeyMissing,
    NetworksLoading,
    NetworksUnreadable,
    NetworkMissing,
    MoshNeedsUdp,
    ForwardPortsInvalid,
}

#[uniffi::remote(Record)]
pub struct ForwardPorts {
    pub ports: Vec<i32>,
    pub invalid: Vec<String>,
}

#[uniffi::remote(Record)]
pub struct HostDraftCheck {
    pub port: Option<i32>,
    pub keep_legacy_inline: bool,
    pub key_missing: bool,
    pub forward: ForwardPorts,
    pub errors: Vec<Option<HostDraftError>>,
}

/// One call per draft change; the editor maps each error to its own text.
#[uniffi::export]
pub fn check_host_draft(draft: HostDraft) -> HostDraftCheck {
    domain::check_host_draft(&draft)
}

#[uniffi::export]
pub fn form_port(text: String, minimum: i32) -> Option<i32> {
    domain::form_port(&text, minimum)
}

#[uniffi::export]
pub fn form_host(text: String) -> bool {
    domain::form_host(&text)
}

#[uniffi::export]
pub fn form_username(text: String) -> bool {
    domain::form_username(&text)
}

#[uniffi::export]
pub fn parse_forward_ports(text: String) -> ForwardPorts {
    domain::parse_forward_ports(&text)
}
