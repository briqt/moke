// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Record)]
pub struct TmuxScope {
    pub target_stamp: String,
    pub connection_id: String,
    pub network_epoch: i64,
}

#[uniffi::remote(Record)]
pub struct TmuxSessionRef {
    pub server: TmuxWireServer,
    pub id: String,
    pub created: i64,
    pub name: String,
}

#[uniffi::remote(Record)]
pub struct TmuxBinding {
    pub scope: TmuxScope,
    pub owner: TmuxWireOwner,
    pub client: TmuxWireClientId,
    pub session: TmuxSessionRef,
}

#[uniffi::remote(Record)]
pub struct TmuxSnapshot {
    pub scope: TmuxScope,
    pub generation: i64,
    pub observation: TmuxWireObservation,
    pub verified: bool,
}

#[uniffi::remote(Record)]
pub struct TmuxSelection {
    pub scope: TmuxScope,
    pub generation: i64,
    pub session: TmuxSessionRef,
    pub expected_client: Option<TmuxWireClientId>,
}

#[uniffi::remote(Enum)]
pub enum TmuxIntent {
    None,
    Restore {
        name: String,
        socket_path: Option<String>,
    },
    Open {
        target: TmuxSessionRef,
        take_over: bool,
    },
}

#[uniffi::export]
pub fn tmux_server_witnessed(server: TmuxWireServer) -> bool {
    domain::tmux_server_witnessed(&server)
}

#[uniffi::export]
pub fn tmux_strong_server(server: TmuxWireServer) -> bool {
    domain::tmux_strong_server(&server)
}

#[uniffi::export]
pub fn tmux_valid_ref(session: TmuxSessionRef) -> bool {
    domain::tmux_valid_ref(&session)
}

#[uniffi::export]
pub fn tmux_valid_nonce(value: String) -> bool {
    domain::tmux_valid_nonce(&value)
}

#[uniffi::export]
pub fn tmux_verified(
    observation: TmuxWireObservation,
    expected_nonce: Option<String>,
    require_owner: bool,
    socket_path: Option<String>,
) -> bool {
    domain::tmux_verified(
        &observation,
        expected_nonce.as_deref(),
        require_owner,
        socket_path.as_deref(),
    )
}

#[uniffi::export]
pub fn tmux_binding(scope: TmuxScope, observation: TmuxWireObservation) -> Option<TmuxBinding> {
    domain::tmux_binding(&scope, &observation)
}

#[uniffi::export]
pub fn tmux_binding_confirmed(observation: TmuxWireObservation, binding: TmuxBinding) -> bool {
    domain::tmux_binding_confirmed(&observation, &binding)
}

#[uniffi::export]
pub fn tmux_selection_matches(
    selection: TmuxSelection,
    scope: TmuxScope,
    snapshot: TmuxSnapshot,
    binding: Option<TmuxBinding>,
    require_current: bool,
) -> bool {
    domain::tmux_selection_matches(
        &selection,
        &scope,
        &snapshot,
        binding.as_ref(),
        require_current,
    )
}

#[uniffi::export]
pub fn tmux_target_missing(
    intent: TmuxIntent,
    last: Option<TmuxBinding>,
    observation: TmuxWireObservation,
) -> bool {
    domain::tmux_target_missing(&intent, last.as_ref(), &observation)
}
