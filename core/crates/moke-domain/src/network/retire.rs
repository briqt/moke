// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Retiring a network identity: revoke, write the retire marker, drain,
//! log out once, stop every instance that may still run, delete the files,
//! clear the marker. Each step moves on only when its call settled; a call
//! that failed or is overdue leaves the record where it is, and planning
//! again resumes from that stage. Nothing irreversible happens before the
//! marker is written, and no file is deleted before every instance is known
//! to be stopped.

use super::machine::{Instance, NetKind, Phase};
use std::time::Duration;

/// Foreground wait for leases to drain before the call returns unfinished.
pub const DRAIN_BUDGET: Duration = Duration::from_secs(5);
/// Foreground wait after logging out, before stopping.
pub const LOGOUT_SETTLE: Duration = Duration::from_secs(2);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stage {
    /// R1: write the retire marker (tailnet).
    Marker,
    /// R2: Go leases at zero and the retired generation's records settled.
    Drain,
    /// R3: log out (tailnet, not local only).
    Logout,
    /// R4: stop every instance of the stop set.
    Stop,
    /// R5: clear the login marker and delete the node state (tailnet).
    Delete,
    /// R6: clear the retire marker.
    Clear,
    /// Finished: the record and the control binding go.
    Done,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Logout {
    Pending,
    Done,
    Failed,
    /// Local only, a proxy, or nothing that could log out.
    NotApplicable,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Retire {
    /// Instances of this generation or older are stopped.
    pub retired: u64,
    pub local_only: bool,
    pub logout: Logout,
    pub marker: bool,
    pub stage: Stage,
    /// Recreated from a marker left by an earlier process.
    pub startup: bool,
    /// R5 has cleared the login marker.
    pub login_cleared: bool,
    /// R4 waits once after a logout of this pass before stopping.
    pub settle: bool,
    /// R3 sent a temporary start that has not settled.
    pub temp: bool,
    /// R2 has been left once: whether to log out is decided.
    pub decided: bool,
}

/// The next call to make.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Step {
    WriteMarker,
    /// Sample leases until drained; the record stays in R2 meanwhile.
    Drain,
    /// Ask whether node state exists on disk.
    CheckState,
    /// Start the node only to log it out; it joins the stop set first.
    TempStart,
    Logout(String),
    /// Wait up to [LOGOUT_SETTLE] for leases, then report it.
    Settle,
    Stop(String),
    /// A lifecycle call of the stop set is unsettled.
    Wait,
    ClearLogin,
    DeleteState,
    ClearMarker,
    /// The network's Go state is unknown; the record stays until a restart.
    Fault,
    Cleared {
        logged_out: bool,
    },
}

/// A settled call that moves the record on. A failed or unsettled call is
/// not reported: the record stays and the same step is planned again.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    MarkerWritten,
    Drained,
    /// No node state on disk and nothing running: nothing to log out.
    NoState,
    /// The temporary start certainly created no instance.
    TempStartFailed,
    LoggedOut(bool),
    Settled,
    /// Stop answered BUSY: back to draining; the logout result is kept.
    StopBusy,
    LoginCleared,
    StateDeleted,
    MarkerCleared,
}

impl Retire {
    /// A record made by revocation.
    pub fn new(kind: NetKind, retired: u64, local_only: bool) -> Self {
        let tailnet = kind == NetKind::Tailnet;
        Self {
            retired,
            local_only,
            logout: if tailnet && !local_only {
                Logout::Pending
            } else {
                Logout::NotApplicable
            },
            marker: false,
            stage: if tailnet { Stage::Marker } else { Stage::Drain },
            startup: false,
            login_cleared: false,
            settle: false,
            temp: false,
            decided: false,
        }
    }

    /// Another revocation joins this record: the earlier generation stays,
    /// and a logout asked for now is still done if the record has not yet
    /// left R2. A return to R2 from R4 keeps the decision made the first time.
    pub fn merge(&mut self, kind: NetKind, local_only: bool) {
        if local_only || !self.local_only || self.decided {
            return;
        }
        self.local_only = false;
        if kind == NetKind::Tailnet && self.logout == Logout::NotApplicable {
            self.logout = Logout::Pending;
        }
    }

    /// A marker found at start: the process that wrote it has no Go
    /// instance left, so only the file steps remain.
    pub fn startup() -> Self {
        Self {
            marker: true,
            stage: Stage::Delete,
            startup: true,
            ..Self::new(NetKind::Tailnet, 0, true)
        }
    }

    /// Whether an instance must be stopped before the files go.
    pub fn stops(&self, kind: NetKind, instance: &Instance) -> bool {
        kind == NetKind::Proxy || instance.generation <= self.retired
    }

    /// Plans the next call, moving through stages whose conditions already hold.
    pub fn next(
        &mut self,
        kind: NetKind,
        instances: &[Instance],
        fault: bool,
        drained: bool,
        state: Option<bool>,
    ) -> Step {
        // The marker is still written, so a restart cleans up what this
        // process may no longer touch.
        if fault && self.stage != Stage::Marker {
            return Step::Fault;
        }
        let set: Vec<&Instance> = instances.iter().filter(|i| self.stops(kind, i)).collect();
        loop {
            match self.stage {
                Stage::Marker => return Step::WriteMarker,
                Stage::Drain if !drained => return Step::Drain,
                Stage::Drain => self.apply(Outcome::Drained),
                Stage::Logout if self.logout != Logout::Pending => self.stage = Stage::Stop,
                Stage::Logout => {
                    if set.iter().any(|i| i.phase != Phase::Running || i.logout) {
                        return Step::Wait;
                    }
                    if let Some(i) = set.first() {
                        return Step::Logout(i.id.clone());
                    }
                    match state {
                        None => return Step::CheckState,
                        Some(true) => return Step::TempStart,
                        Some(false) => self.apply(Outcome::NoState),
                    }
                }
                Stage::Stop if self.settle => return Step::Settle,
                Stage::Stop => {
                    // One at a time: an unsettled stop may still answer BUSY.
                    if set.iter().any(|i| i.phase == Phase::Stopping) {
                        return Step::Wait;
                    }
                    if let Some(i) = set.iter().find(|i| i.phase == Phase::Running && !i.logout) {
                        return Step::Stop(i.id.clone());
                    }
                    // A start still in flight could succeed later and
                    // leave an instance nobody stops.
                    if !set.is_empty() || instances.iter().any(|i| i.phase == Phase::Starting) {
                        return Step::Wait;
                    }
                    self.stage = if kind == NetKind::Proxy {
                        Stage::Done
                    } else {
                        Stage::Delete
                    };
                }
                Stage::Delete if !self.login_cleared => return Step::ClearLogin,
                Stage::Delete => return Step::DeleteState,
                Stage::Clear => return Step::ClearMarker,
                Stage::Done => return self.cleared(),
            }
        }
    }

    pub fn apply(&mut self, outcome: Outcome) {
        use Outcome::*;
        match (self.stage, outcome) {
            (Stage::Marker, MarkerWritten) => {
                self.marker = true;
                self.stage = Stage::Drain;
            }
            (Stage::Drain, Drained) => {
                self.decided = true;
                self.stage = if self.logout == Logout::Pending {
                    Stage::Logout
                } else {
                    Stage::Stop
                };
            }
            (Stage::Logout, NoState) => {
                self.logout = Logout::NotApplicable;
                self.stage = Stage::Stop;
            }
            (Stage::Logout, TempStartFailed) => {
                self.logout = Logout::Failed;
                self.stage = Stage::Stop;
            }
            (Stage::Logout, LoggedOut(ok)) => {
                self.logout = if ok { Logout::Done } else { Logout::Failed };
                self.settle = true;
                self.stage = Stage::Stop;
            }
            (Stage::Stop, Settled) => self.settle = false,
            (Stage::Stop, StopBusy) => {
                self.settle = false;
                self.stage = Stage::Drain;
            }
            (Stage::Delete, LoginCleared) => self.login_cleared = true,
            (Stage::Delete, StateDeleted) if self.login_cleared => self.stage = Stage::Clear,
            (Stage::Clear, MarkerCleared) => self.stage = Stage::Done,
            // A result for a stage the record already left changes nothing.
            _ => {}
        }
    }

    fn cleared(&self) -> Step {
        Step::Cleared {
            logged_out: self.logout != Logout::Failed,
        }
    }
}
