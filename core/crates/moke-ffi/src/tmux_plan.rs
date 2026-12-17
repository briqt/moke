// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{TmuxSessionRef, TmuxWireClientId, TmuxWireServer, tmux_plan as plan};

#[uniffi::export]
pub fn tmux_plan_capability() -> String {
    plan::capability()
}

#[uniffi::export]
pub fn tmux_plan_launch(nonce: String, command: Option<String>) -> Option<String> {
    plan::launch(&nonce, command.as_deref())
}

#[uniffi::export]
pub fn tmux_plan_observe(
    request_id: String,
    owner_nonce: Option<String>,
    require_owner: bool,
    socket_path: Option<String>,
    previous_server: Option<TmuxWireServer>,
) -> Option<String> {
    plan::observe(
        &request_id,
        owner_nonce.as_deref(),
        require_owner,
        socket_path.as_deref(),
        previous_server.as_ref(),
    )
}

#[uniffi::export]
pub fn tmux_plan_guard_peer(
    owner_nonce: Option<String>,
    require_owner: bool,
    peer_boot_id: Option<String>,
    command: String,
) -> Option<String> {
    plan::guard_peer(
        owner_nonce.as_deref(),
        require_owner,
        peer_boot_id.as_deref(),
        &command,
    )
}

#[uniffi::export]
pub fn tmux_plan_create(name: String, socket_path: Option<String>) -> Option<String> {
    plan::create(&name, socket_path.as_deref())
}

#[uniffi::export]
pub fn tmux_plan_rename(target: TmuxSessionRef, name: String) -> Option<String> {
    plan::rename(&target, &name)
}

#[uniffi::export]
pub fn tmux_plan_detach(target: TmuxSessionRef) -> Option<String> {
    plan::detach(&target)
}

#[uniffi::export]
pub fn tmux_plan_kill(target: TmuxSessionRef) -> Option<String> {
    plan::kill(&target)
}

#[uniffi::export]
pub fn tmux_plan_scroll_setup(target: TmuxSessionRef) -> Option<String> {
    plan::scroll_setup(&target)
}

#[uniffi::export]
pub fn tmux_plan_pane_cwd(target: TmuxSessionRef, client: TmuxWireClientId) -> Option<String> {
    plan::pane_cwd(&target, &client)
}

#[uniffi::export]
pub fn tmux_plan_shell_cwd(nonce: String) -> Option<String> {
    plan::shell_cwd(&nonce)
}

#[uniffi::export]
pub fn tmux_plan_open(
    target: TmuxSessionRef,
    take_over: bool,
    term: Option<String>,
    clipboard_override: bool,
) -> Option<String> {
    plan::open(&target, take_over, term.as_deref(), clipboard_override)
}

#[uniffi::export]
pub fn tmux_plan_restore(
    name: String,
    term: Option<String>,
    socket_path: Option<String>,
    clipboard_override: bool,
) -> Option<String> {
    plan::restore(
        &name,
        term.as_deref(),
        socket_path.as_deref(),
        clipboard_override,
    )
}
