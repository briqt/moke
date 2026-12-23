// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Port forwards of a kernel terminal. Changes carry request numbers the
//! host allocates in increasing order; each is admitted at once and
//! concludes separately. The view is the latest state only.
use crate::vt::engine::terminal::TerminalHandle;
use moke_kernel::control::Admission;
use moke_kernel::forward::{Conclusion, Entry, State, Target, View};

#[derive(uniffi::Record)]
pub struct ForwardTarget {
    pub host: String,
    pub port: u16,
}

#[derive(uniffi::Enum)]
pub enum ForwardState {
    Active,
    Failed,
    /// Failed, as the server that answers now is not the one the session is on.
    OtherServer,
}

#[derive(uniffi::Record)]
pub struct ForwardEntry {
    pub target: ForwardTarget,
    pub generation: u64,
    pub local_port: u16,
    pub state: ForwardState,
}

#[derive(uniffi::Record)]
pub struct ForwardView {
    pub revision: u64,
    pub entries: Vec<ForwardEntry>,
    pub evictions: u64,
    pub auto_overflow: Option<u16>,
    pub closed: bool,
}

/// A started forward is only usable while a view at least as new as
/// `revision` still shows it active with the same generation and port.
#[derive(uniffi::Enum)]
pub enum ForwardConclusion {
    Started {
        generation: u64,
        local_port: u16,
        revision: u64,
    },
    Failed {
        revision: u64,
    },
    Removed {
        revision: u64,
    },
}

impl From<ForwardTarget> for Target {
    fn from(t: ForwardTarget) -> Self {
        Self {
            host: t.host,
            port: t.port,
        }
    }
}

fn entry(e: Entry) -> ForwardEntry {
    ForwardEntry {
        target: ForwardTarget {
            host: e.target.host,
            port: e.target.port,
        },
        generation: e.generation,
        local_port: e.local_port,
        state: match e.state {
            State::Active => ForwardState::Active,
            State::Failed => ForwardState::Failed,
            State::OtherServer => ForwardState::OtherServer,
        },
    }
}

fn view(v: View) -> ForwardView {
    ForwardView {
        revision: v.revision,
        entries: v.entries.into_iter().map(entry).collect(),
        evictions: v.evictions,
        auto_overflow: v.auto_overflow,
        closed: v.closed,
    }
}

fn conclusion(c: Conclusion) -> ForwardConclusion {
    match c {
        Conclusion::Started {
            generation,
            local_port,
            revision,
        } => ForwardConclusion::Started {
            generation,
            local_port,
            revision,
        },
        Conclusion::Failed { revision } => ForwardConclusion::Failed { revision },
        Conclusion::Removed { revision } => ForwardConclusion::Removed { revision },
    }
}

#[uniffi::export]
impl TerminalHandle {
    /// Starts, joins or reuses the forward to `target`.
    pub async fn forward_start(
        &self,
        request: u64,
        target: ForwardTarget,
        local: Option<u16>,
    ) -> Admission {
        self.0.forward_start(request, target.into(), local)
    }
    pub async fn forward_stop(&self, request: u64, target: ForwardTarget) -> Admission {
        self.0.forward_stop(request, target.into())
    }
    /// Waits until `request` concludes. `None` for an unknown request.
    pub async fn forward_outcome(&self, request: u64) -> Option<ForwardConclusion> {
        self.0.forward_outcome(request).await.map(conclusion)
    }
    pub async fn forward_forget(&self, request: u64) {
        self.0.forward_forget(request);
    }
    /// Stops every forward and returns once all of them have exited.
    pub async fn forward_close(&self) {
        self.0.forward_close().await;
    }
    /// The first view after revision `after`, or the closed one.
    pub async fn forwards(&self, after: u64) -> ForwardView {
        view(self.0.forwards(after).await)
    }
}
