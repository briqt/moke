// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Trust rules for tmux observations. A frame is only evidence when every identity in
//! it is strong and self-consistent; a binding is only current when the same frame
//! still proves the owner, its client and the session object it is attached to.

use crate::tmux_wire::{boot, name, nonce, pane_id, session_id, text, tty};
use crate::{
    TMUX_TEXT_LIMIT, TmuxWireClientId, TmuxWireKind, TmuxWireObservation, TmuxWireOwner,
    TmuxWireServer, TmuxWireSession, tmux_birth_matches_tty, tmux_safe_text,
};
use std::collections::HashSet;
use std::hash::Hash;

const MAX_SAFE_NEGATIVE: i64 = -9_007_199_254_740_991;

/// Configuration scope is not proof of a remote server or a live client.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxScope {
    pub target_stamp: String,
    pub connection_id: String,
    pub network_epoch: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxSessionRef {
    pub server: TmuxWireServer,
    pub id: String,
    pub created: i64,
    pub name: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxBinding {
    pub scope: TmuxScope,
    pub owner: TmuxWireOwner,
    pub client: TmuxWireClientId,
    pub session: TmuxSessionRef,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxSnapshot {
    pub scope: TmuxScope,
    pub generation: i64,
    pub observation: TmuxWireObservation,
    pub verified: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxSelection {
    pub scope: TmuxScope,
    pub generation: i64,
    pub session: TmuxSessionRef,
    pub expected_client: Option<TmuxWireClientId>,
}

/// Open and restore never create a replacement for a missing remote session.
#[derive(Clone, Debug, PartialEq, Eq)]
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

impl TmuxIntent {
    /// For a connection in place of the one with this intent. Others may have
    /// come to the session since, and none of them is turned out again.
    pub fn for_reconnect(self) -> Self {
        match self {
            Self::Open { target, .. } => Self::Open {
                target,
                take_over: false,
            },
            other => other,
        }
    }
}

fn session_ref(server: &TmuxWireServer, s: &TmuxWireSession) -> TmuxSessionRef {
    TmuxSessionRef {
        server: server.clone(),
        id: s.id.clone(),
        created: s.created,
        name: s.name.clone(),
    }
}

fn socket(s: &str) -> bool {
    s.starts_with('/') && text(s)
}

fn distinct<T: Eq + Hash>(items: impl Iterator<Item = T>) -> bool {
    let mut seen = HashSet::new();
    items.into_iter().all(|item| seen.insert(item))
}

/// Positive start ticks are Linux, negative epoch microseconds are Darwin.
pub fn tmux_server_witnessed(server: &TmuxWireServer) -> bool {
    !server.boot_id.is_empty()
        && (server.started_ticks > 0 || (MAX_SAFE_NEGATIVE..=-1).contains(&server.started_ticks))
        && server.socket_inode > 0
}

pub fn tmux_strong_server(server: &TmuxWireServer) -> bool {
    tmux_server_witnessed(server)
        && server.pid > 1
        && server.started > 0
        && server.socket_device >= 0
        && boot(&server.boot_id)
        && socket(&server.socket_path)
}

pub fn tmux_valid_ref(r: &TmuxSessionRef) -> bool {
    tmux_strong_server(&r.server) && session_id(&r.id) && r.created > 0 && name(&r.name)
}

/// The same live object: same server identity, id and creation time; names may change.
pub fn tmux_same_object(a: &TmuxSessionRef, b: &TmuxSessionRef) -> bool {
    a.server == b.server && a.id == b.id && a.created == b.created
}

pub fn tmux_valid_nonce(value: &str) -> bool {
    nonce(value)
}

fn owner_ok(owner: &TmuxWireOwner, expected_nonce: Option<&str>) -> bool {
    Some(owner.nonce.as_str()) == expected_nonce
        && nonce(&owner.nonce)
        && owner.pid > 1
        && owner.uid >= 0
        && tmux_birth_matches_tty(owner.started_ticks, &owner.tty)
}

pub fn tmux_verified(
    o: &TmuxWireObservation,
    expected_nonce: Option<&str>,
    require_owner: bool,
    socket_path: Option<&str>,
) -> bool {
    if !o.peer_boot_id.as_deref().is_some_and(boot) {
        return false;
    }
    match &o.owner {
        None if require_owner => return false,
        Some(owner) if !owner_ok(owner, expected_nonce) => return false,
        _ => {}
    }
    match o.kind {
        TmuxWireKind::NoServer => {
            o.server.is_none()
                && o.sessions.is_empty()
                && o.clients.is_empty()
                && o.default_socket_path
                    .as_deref()
                    .is_some_and(|d| socket(d) && socket_path.is_none_or(|s| s == d))
        }
        TmuxWireKind::Ready => {
            let Some(server) = &o.server else {
                return false;
            };
            tmux_strong_server(server)
                && Some(&server.boot_id) == o.peer_boot_id.as_ref()
                && socket_path.is_none_or(|s| s == server.socket_path)
                && o.default_socket_path
                    .as_deref()
                    .is_none_or(|d| d == server.socket_path)
                && !o.sessions.is_empty()
                && o.sessions.iter().all(|s| {
                    tmux_valid_ref(&session_ref(server, s)) && s.windows > 0 && s.clients >= 0
                })
                && distinct(o.sessions.iter().map(|s| &s.id))
                && distinct(o.sessions.iter().map(|s| &s.name))
                && o.owner
                    .as_ref()
                    .is_none_or(|w| (w.started_ticks < 0) == (server.started_ticks < 0))
                && o.clients.iter().all(|c| {
                    c.identity.pid > 1
                        && c.identity.created > 0
                        && tmux_birth_matches_tty(server.started_ticks, &c.identity.tty)
                        && o.sessions
                            .iter()
                            .filter(|s| {
                                s.id == c.session_id
                                    && c.session_created.is_none_or(|created| s.created == created)
                            })
                            .count()
                            == 1
                        && c.pane.as_ref().is_none_or(|p| {
                            c.session_created.is_some()
                                && pane_id(&p.id)
                                && tmux_safe_text(&p.title, TMUX_TEXT_LIMIT)
                                && p.path.as_deref().is_none_or(|path| {
                                    path.starts_with('/') && tmux_safe_text(path, TMUX_TEXT_LIMIT)
                                })
                        })
                })
                && distinct(o.clients.iter().map(|c| c.identity.pid))
                && distinct(o.clients.iter().map(|c| &c.identity.tty))
        }
        _ => false,
    }
}

fn single<T>(mut items: impl Iterator<Item = T>) -> Option<T> {
    let first = items.next()?;
    items.next().is_none().then_some(first)
}

/// The owner's own client and the session it is attached to, if exactly one of each.
pub fn tmux_binding(scope: &TmuxScope, o: &TmuxWireObservation) -> Option<TmuxBinding> {
    let owner = o.owner.as_ref()?;
    let server = o.server.as_ref()?;
    let client = single(o.clients.iter().filter(|c| c.identity.tty == owner.tty))?;
    if client.identity.pid <= 1 || client.identity.created <= 0 || !tty(&client.identity.tty) {
        return None;
    }
    let session = single(o.sessions.iter().filter(|s| s.id == client.session_id))?;
    Some(TmuxBinding {
        scope: scope.clone(),
        owner: owner.clone(),
        client: client.identity.clone(),
        session: session_ref(server, session),
    })
}

/// The frame still proves this exact binding: owner nonce, socket and client all agree.
pub fn tmux_binding_confirmed(o: &TmuxWireObservation, binding: &TmuxBinding) -> bool {
    tmux_verified(
        o,
        Some(&binding.owner.nonce),
        true,
        Some(&binding.session.server.socket_path),
    ) && tmux_binding(&binding.scope, o).as_ref() == Some(binding)
}

pub fn tmux_selection_matches(
    selection: &TmuxSelection,
    scope: &TmuxScope,
    snapshot: &TmuxSnapshot,
    binding: Option<&TmuxBinding>,
    require_current: bool,
) -> bool {
    let server = &selection.session.server;
    if selection.scope != *scope
        || snapshot.scope != *scope
        || !snapshot.verified
        || !(1..=snapshot.generation).contains(&selection.generation)
        || snapshot.observation.server.as_ref() != Some(server)
        || !tmux_valid_ref(&selection.session)
        || single(
            snapshot
                .observation
                .sessions
                .iter()
                .filter(|s| tmux_same_object(&session_ref(server, s), &selection.session)),
        )
        .is_none()
    {
        return false;
    }
    if require_current || selection.expected_client.is_some() {
        let Some(binding) = binding else {
            return false;
        };
        if binding.scope != *scope || !tmux_same_object(&binding.session, &selection.session) {
            return false;
        }
        if selection
            .expected_client
            .as_ref()
            .is_some_and(|c| *c != binding.client)
        {
            return false;
        }
    }
    true
}

/// A frame's actual client binding wins over the launch intent. Once bound, the last
/// binding is only a frozen fallback; it is never reconciled globally by name or $0.
pub fn tmux_target_missing(
    intent: &TmuxIntent,
    last: Option<&TmuxBinding>,
    o: &TmuxWireObservation,
) -> bool {
    let present = |target: &TmuxSessionRef| {
        o.server.as_ref() == Some(&target.server)
            && o.sessions
                .iter()
                .any(|s| tmux_same_object(&session_ref(&target.server, s), target))
    };
    if let Some(last) = last {
        return !present(&last.session);
    }
    match intent {
        TmuxIntent::None => false,
        TmuxIntent::Restore { name, .. } => o.sessions.iter().all(|s| s.name != *name),
        TmuxIntent::Open { target, .. } => !present(target),
    }
}
