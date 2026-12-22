// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What a person is shown of a tailnet and told before connecting through
//! one: the tailnet's phase, the check before a connection and the recovery
//! a refusal offers. Pure: the kernel fills in the facts, the platform maps
//! the results to its own words.

use super::codes::Recovery;
use super::login::Flow;
use super::machine::{Marker, NodeState, NodeStatus};
use crate::{RouteDecision, RouteNetworkConfig};
use std::time::Duration;

/// While a network page is visible, running nodes are sampled this often.
pub const WATCH_EVERY: Duration = Duration::from_secs(2);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TailnetPhase {
    /// A saved tailnet whose login marker is not read yet.
    Checking,
    NotLoggedIn,
    Connecting,
    WaitingBrowser,
    WaitingApproval,
    Expired,
    LoggedIn,
    Active,
}

/// What the kernel knows of one tailnet.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Facts {
    /// An instance of the current identity runs.
    pub running: bool,
    /// The latest status sample of that instance; `None` before the first
    /// one or when it does not run.
    pub status: Option<NodeStatus>,
    /// An expired login was seen during this run, also after the node stopped.
    pub expired: bool,
    pub marker: Marker,
    /// The identity is bound to a control server other than the stored one:
    /// none of its facts belong to the stored network.
    pub elsewhere: bool,
}

impl Facts {
    fn effective(self) -> Self {
        if self.elsewhere {
            Self {
                running: false,
                status: None,
                expired: false,
                marker: Marker::Absent,
                elsewhere: true,
            }
        } else {
            self
        }
    }

    /// Whether the login has expired at `now` (Unix seconds): seen on a
    /// dial or before the node stopped, or by the latest sample.
    pub fn login_expired(&self, now: i64) -> bool {
        let facts = self.effective();
        facts.expired || facts.status.is_some_and(|s| sample_expired(&s, now))
    }
}

/// The phase shown for a tailnet. A running node's own state comes first,
/// then the login flow, then expiry, then the login marker; an unread marker
/// of a saved network reads as checking, of an unsaved one as not logged in.
/// Expiry is judged as dialing judges it: by the node's flag or by a key
/// expiry already past `now` (Unix seconds).
pub fn phase(facts: &Facts, flow: Option<Flow>, persisted: bool, now: i64) -> TailnetPhase {
    use TailnetPhase::*;
    let facts = facts.effective();
    let status = facts.status;
    match status {
        Some(s) if s.state == NodeState::Running && !s.expired(now) => return Active,
        Some(s) if s.state == NodeState::NeedsMachineAuth => return WaitingApproval,
        _ => {}
    }
    match flow {
        Some(Flow::Browser { .. }) => return WaitingBrowser,
        Some(Flow::Busy) => return Connecting,
        Some(Flow::Failed) | None => {}
    }
    let expired = match status {
        Some(s) => sample_expired(&s, now),
        None => facts.expired,
    };
    if expired {
        return Expired;
    }
    let needs_login = status.is_some_and(|s| s.state == NodeState::NeedsLogin);
    match facts.marker {
        Marker::Present => LoggedIn,
        Marker::Absent => NotLoggedIn,
        Marker::Unread if needs_login || !persisted => NotLoggedIn,
        Marker::Unread => Checking,
    }
}

/// A sample's login has expired at `now`: by the node's flag, by a key
/// expiry already past, or because a node logged in before needs login.
fn sample_expired(status: &NodeStatus, now: i64) -> bool {
    status.expired(now) || (status.state == NodeState::NeedsLogin && status.ever_logged_in)
}

/// The answer to clicking a host to connect, known before any connection is
/// opened.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Preflight {
    Ok,
    /// The route cannot be used; its decision says why.
    Refused(Recovery),
    /// The tailnet has to log in first; `expired` when its login expired.
    NeedsLogin {
        expired: bool,
    },
    /// The login marker is unread: read it, then check again. An unread
    /// marker is neither logged in nor logged out.
    ReadMarker,
    /// The marker could not be read during this check: shown as checking,
    /// and retrying reads it again.
    Checking,
}

impl Preflight {
    pub fn recovery(self) -> Option<Recovery> {
        match self {
            Self::Ok | Self::ReadMarker => None,
            Self::Refused(recovery) => Some(recovery),
            Self::NeedsLogin { .. } => Some(Recovery::LoginNetwork),
            Self::Checking => Some(Recovery::Retry),
        }
    }
}

/// The recovery a route decision offers: `None` for a usable route. A
/// missing reference asks to edit the host (the decision may name another
/// host to edit); data still loading or unreadable asks to retry.
pub fn route_recovery(decision: &RouteDecision) -> Option<Recovery> {
    match decision {
        RouteDecision::Ready { .. } => None,
        RouteDecision::InvalidNetwork { .. } => Some(Recovery::EditNetwork),
        RouteDecision::Missing { .. } => Some(Recovery::EditHost),
        RouteDecision::Loading | RouteDecision::Unreadable { .. } => Some(Recovery::Retry),
    }
}

/// The check before connecting to a host along `decision`. `tailnet` gives
/// the facts of the route's tailnet by network ID; it is asked only for a
/// tailnet. `marker_read`: this check already tried to read the marker.
/// An expiry remembered from a dial or from before the node stopped stops
/// the connection, and so does the latest sample's expiry judged at `now`
/// (Unix seconds) as [phase] judges it.
pub fn preflight(
    decision: &RouteDecision,
    marker_read: bool,
    now: i64,
    tailnet: impl FnOnce(&str) -> Facts,
) -> Preflight {
    let RouteDecision::Ready { target } = decision else {
        return Preflight::Refused(route_recovery(decision).unwrap_or(Recovery::Retry));
    };
    let Some(network) = target
        .network
        .as_ref()
        .filter(|n| !matches!(n.config, RouteNetworkConfig::Proxy { .. }))
    else {
        return Preflight::Ok;
    };
    let facts = tailnet(&network.id).effective();
    if facts.login_expired(now) {
        return Preflight::NeedsLogin { expired: true };
    }
    // An unread marker is no answer, even while an instance runs: read it
    // first. Once read, a running instance goes ahead.
    match facts.marker {
        Marker::Unread if marker_read => Preflight::Checking,
        Marker::Unread => Preflight::ReadMarker,
        _ if facts.running => Preflight::Ok,
        Marker::Present => Preflight::Ok,
        Marker::Absent => Preflight::NeedsLogin { expired: false },
    }
}

/// Whether a tailnet counts as logged in, for the networks a restore asks
/// to log in to: `None` while its marker is unread, which is read first.
pub fn logged_in(facts: &Facts) -> Option<bool> {
    match facts.effective().marker {
        Marker::Unread => None,
        Marker::Absent => Some(false),
        Marker::Present => Some(true),
    }
}
