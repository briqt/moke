// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Record)]
pub struct TmuxWireServer {
    pub pid: i64,
    pub started: i64,
    pub socket_path: String,
    pub boot_id: String,
    pub started_ticks: i64,
    pub socket_device: i64,
    pub socket_inode: i64,
}

#[uniffi::remote(Record)]
pub struct TmuxWireSession {
    pub id: String,
    pub name: String,
    pub windows: i32,
    pub clients: i32,
    pub created: i64,
}

#[uniffi::remote(Record)]
pub struct TmuxWireClientId {
    pub pid: i64,
    pub created: i64,
    pub tty: String,
}

#[uniffi::remote(Record)]
pub struct TmuxWirePane {
    pub id: String,
    pub title: String,
    pub path: Option<String>,
    pub command: Option<String>,
    pub in_mode: bool,
    pub window_panes: u32,
}

#[uniffi::remote(Record)]
pub struct TmuxWireClient {
    pub identity: TmuxWireClientId,
    pub session_id: String,
    pub session_created: Option<i64>,
    pub pane: Option<TmuxWirePane>,
}

#[uniffi::remote(Record)]
pub struct TmuxWireOwner {
    pub nonce: String,
    pub pid: i64,
    pub uid: i64,
    pub started_ticks: i64,
    pub tty: String,
}

#[uniffi::remote(Enum)]
pub enum TmuxWireKind {
    Ready,
    NoServer,
    NotInstalled,
    Pending,
    Unknown,
    Error,
    Unsupported,
}

#[uniffi::remote(Record)]
pub struct TmuxWireObservation {
    pub kind: TmuxWireKind,
    pub owner: Option<TmuxWireOwner>,
    pub server: Option<TmuxWireServer>,
    pub sessions: Vec<TmuxWireSession>,
    pub clients: Vec<TmuxWireClient>,
    pub term: Option<String>,
    pub error: Option<String>,
    pub peer_boot_id: Option<String>,
    pub default_socket_path: Option<String>,
}

#[uniffi::remote(Enum)]
pub enum TmuxWireCode {
    Ok,
    Stale,
    Exists,
    Failed,
    Unknown,
}

#[uniffi::remote(Record)]
pub struct TmuxWireOperation {
    pub code: TmuxWireCode,
    pub output: String,
    pub created: Option<TmuxWireSession>,
    pub server: Option<TmuxWireServer>,
}

/// One call per complete reply frame.
#[uniffi::export]
pub fn tmux_parse_observation(output: String, request_id: String) -> Option<TmuxWireObservation> {
    domain::tmux_parse_observation(&output, &request_id)
}

#[uniffi::export]
pub fn tmux_parse_operation(output: String) -> Option<TmuxWireOperation> {
    domain::tmux_parse_operation(&output)
}

#[uniffi::export]
pub fn tmux_parse_pane_cwd(output: String) -> Option<String> {
    domain::tmux_parse_pane_cwd(&output)
}

#[uniffi::export]
pub fn tmux_parse_shell_cwd(
    output: String,
    expected_nonce: String,
    expected_owner: Option<TmuxWireOwner>,
) -> Option<String> {
    domain::tmux_parse_shell_cwd(&output, &expected_nonce, expected_owner.as_ref())
}
