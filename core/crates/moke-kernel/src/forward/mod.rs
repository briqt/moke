// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Local port forwards owned by one terminal session. The kernel listens on
//! the loopback interface itself. Forwarding is granted while the session's
//! link is ready and revoked on every exit from it; a forward is only shown
//! as active once its connection was borrowed and its port bound.
//!
//! Changes are admitted under request numbers the host chooses, in
//! increasing order, and conclude separately; a conclusion can be read
//! again until it is forgotten. The view is the latest state only.
#[cfg(test)]
mod fake;
mod lease;
mod listen;
mod pipe;
mod registry;
mod rules;
mod table;
#[cfg(test)]
mod tests;

use crate::control::Admission;
use crate::session::Session;
pub(crate) use registry::{Grant, Registry};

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
    /// Failed, as the server that answers now is not the one the session is on.
    OtherServer,
}

/// One shown forward. `generation` identifies the listener behind an active
/// entry; an entry that failed keeps the one that failed, or 0.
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

impl Session {
    /// Starts, joins or reuses the forward to `target`. A taken `local` port
    /// falls back to one the system chooses.
    pub fn forward_start(&self, request: u64, target: Target, local: Option<u16>) -> Admission {
        self.forwards.start(request, target, local)
    }
    /// Removes the forward to `target`, also one still starting.
    pub fn forward_stop(&self, request: u64, target: Target) -> Admission {
        self.forwards.stop(request, target)
    }
    /// Waits until `request` concludes. `None` for an unknown request.
    pub async fn forward_outcome(&self, request: u64) -> Option<Conclusion> {
        self.forwards.outcome(request).await
    }
    pub fn forward_forget(&self, request: u64) {
        self.forwards.forget(request);
    }
    /// Stops forwarding for good and returns once every listener and
    /// connection is gone. A pending channel open may still hold its permit.
    pub async fn forward_close(&self) {
        self.forwards.close_and_wait().await;
    }
    /// The first view after revision `after`, or the closed one.
    pub async fn forwards(&self, after: u64) -> View {
        self.forwards.view(after).await
    }
    /// Every listener and connection task has exited.
    #[cfg(test)]
    pub(crate) async fn forwards_idle(&self) {
        self.forwards.idle().await;
    }
    /// A lease under the current grant, for crate tests.
    #[cfg(test)]
    pub(crate) async fn forward_lease(&self) -> Option<lease::Lease> {
        self.forwards.lease().await
    }
}
