// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Local port forwards owned by one terminal session. Forwarding is granted
//! while the session's link is ready and revoked on every exit from it.
// Not used by the executor yet.
#[cfg_attr(not(test), allow(dead_code))]
mod rules;
#[cfg_attr(not(test), allow(dead_code))]
mod table;

use crate::session::Lender;
use std::sync::{Arc, Mutex};
use tokio::sync::Semaphore;

/// A destination as the remote side resolves it.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Target {
    pub host: String,
    pub port: u16,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    Active,
    Failed,
}

/// One shown forward. `generation` identifies the listener behind an active
/// entry; a failed entry keeps the one that failed, or 0.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Entry {
    pub target: Target,
    pub generation: u64,
    pub local_port: u16,
    pub state: State,
}

/// The forwards of a session in the order they were first requested,
/// automatic ones first. Revisions only increase; the closed view is final.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct View {
    pub revision: u64,
    pub entries: Vec<Entry>,
    /// Remote streams shed so far for buffering too much.
    pub evictions: u64,
    /// The first automatic port beyond the limit, shown once granted.
    pub auto_overflow: Option<u16>,
    pub closed: bool,
}

/// How an admitted request ended. A started forward is only usable while a
/// view at least as new as `revision` still shows it active with the same
/// generation and port.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Conclusion {
    Started {
        generation: u64,
        local_port: u16,
        revision: u64,
    },
    Failed {
        revision: u64,
    },
    /// The forward is gone and its port is free.
    Removed {
        revision: u64,
    },
}

struct Shell {
    closed: bool,
    grant: Option<u64>,
    epochs: u64,
    #[allow(dead_code)]
    auto: Vec<u16>,
}

/// The forwards of one session, created with its admission.
pub(crate) struct Registry {
    state: Mutex<Shell>,
}

impl Registry {
    pub(crate) fn new(_handle: tokio::runtime::Handle, auto: Vec<u16>) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(Shell {
                closed: false,
                grant: None,
                epochs: 0,
                auto,
            }),
        })
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Shell> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Withdraws admission at once. Later grants are ignored.
    pub(crate) fn close(&self) {
        let mut state = self.lock();
        state.closed = true;
        state.grant = None;
    }

    /// Grants forwarding through `lender` until the returned token drops.
    pub(crate) fn grant(self: &Arc<Self>, _lender: &Lender, _openings: Arc<Semaphore>) -> Grant {
        let mut state = self.lock();
        state.epochs += 1;
        let epoch = state.epochs;
        if !state.closed {
            state.grant = Some(epoch);
        }
        Grant {
            registry: self.clone(),
            epoch,
        }
    }

    fn revoke(&self, epoch: u64) {
        let mut state = self.lock();
        if state.grant == Some(epoch) {
            state.grant = None;
        }
    }

    #[cfg(test)]
    pub(crate) fn granted(&self) -> bool {
        self.lock().grant.is_some()
    }

    #[cfg(test)]
    pub(crate) fn closed(&self) -> bool {
        self.lock().closed
    }
}

/// Permission to forward through one ready link. Dropping it revokes that
/// permission, on every exit path including unwinding.
pub(crate) struct Grant {
    registry: Arc<Registry>,
    epoch: u64,
}
impl Drop for Grant {
    fn drop(&mut self) {
        self.registry.revoke(self.epoch);
    }
}
