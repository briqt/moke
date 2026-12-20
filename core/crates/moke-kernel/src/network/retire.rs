// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Driving a network's retirement: revoke at once, then follow the state
//! machine's plan one settled call at a time. Waiting callers get a result
//! within the foreground budgets; past them the record stays and ticks
//! carry it on.

use super::Retired;
use super::actor::{Actor, Purpose, Timer};
use super::bridge::{NetCall, NetReply, Secret};
use super::{Config, Setup};
use moke_domain::network::due::{Event, Settlement};
use moke_domain::network::machine::{Marker, NetKind, Phase};
use moke_domain::network::retire::{DRAIN_BUDGET, LOGOUT_SETTLE, Outcome, Stage as RStage, Step};
use std::time::Duration;
use tokio::sync::oneshot;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Call {
    WriteMarker,
    CheckState,
    ClearLogin,
    DeleteState,
    ClearMarker,
    /// Before revoking a network with nothing running: is there node state?
    ProbeState,
    /// ... and a login marker?
    ProbeMarker,
}

pub(super) enum Waiter {
    Caller(oneshot::Sender<Retired>),
    /// A login waits for the retirement before it starts a new identity.
    Login,
}

struct Probe {
    pending: usize,
    state: bool,
    marker: bool,
    failed: bool,
    local_only: bool,
    epoch: u64,
}

#[derive(Default)]
pub(super) struct RetireRun {
    pub(super) waiters: Vec<(Waiter, Option<Duration>)>,
    overdue: Option<u64>,
    inflight: Option<u64>,
    /// R3: whether node state exists on disk.
    state: Option<bool>,
    config: Option<Config>,
    /// End of the foreground drain budget, in runnable time.
    drain_until: Option<Duration>,
    settle_until: Option<Duration>,
    draining: bool,
    zero: bool,
    pause: Duration,
    probe: Option<Probe>,
}

impl Actor {
    pub(super) fn retire_pending(&self) -> bool {
        self.retire.probe.is_some() || self.retire.inflight.is_some()
    }

    pub(super) fn begin_retire(
        &mut self,
        config: Option<Config>,
        epoch: u64,
        local_only: bool,
        reply: oneshot::Sender<Retired>,
    ) {
        if !self.rt.listed() || self.rt.closing() {
            let _ = reply.send(Retired::Unfinished);
            return;
        }
        self.retire.waiters.push((Waiter::Caller(reply), None));
        self.retire_budget();
        if let Some(config) = config {
            if self.m.kind != config.kind()
                && self.m.instances.is_empty()
                && self.m.retire.is_none()
                && self.records.is_empty()
            {
                self.m.kind = config.kind();
            }
            self.retire.config = Some(config);
        }
        if let Some(probe) = self.retire.probe.as_mut() {
            probe.local_only &= local_only;
            probe.epoch = probe.epoch.max(epoch);
            return;
        }
        let fresh = self.m.instances.is_empty() && self.m.retire.is_none() && !self.m.fault;
        if fresh && self.m.kind == NetKind::Proxy {
            self.m.revoke(local_only);
            self.m.retire = None;
            self.recheck_waiting();
            return self.retire_reply(Retired::Absent);
        }
        if fresh && self.m.marker != Marker::Present {
            let mut probe = Probe {
                pending: 1,
                state: false,
                marker: false,
                failed: false,
                local_only,
                epoch,
            };
            let network = self.id.clone();
            self.call(
                Purpose::Retire(Call::ProbeState),
                NetCall::StateExists {
                    network: network.clone(),
                },
            );
            if self.m.marker == Marker::Unread {
                probe.pending += 1;
                self.call(
                    Purpose::Retire(Call::ProbeMarker),
                    NetCall::MarkerRead { network },
                );
            }
            self.retire.probe = Some(probe);
            return;
        }
        self.revoke(local_only, epoch);
    }

    /// R0: revoke at once, ask every holder to finish, return what no
    /// holder holds, and tell the host which sessions to put away.
    fn revoke(&mut self, local_only: bool, epoch: u64) {
        let retired = self.m.generation;
        self.m.revoke(local_only);
        self.recheck_waiting();
        self.login_revoked();
        // Records no holder answers for are revoked here; every holder that
        // used the network is asked to finish, and returns what it holds.
        let orphans: Vec<u64> = self
            .records
            .iter()
            .filter(|(_, r)| {
                r.r.outstanding()
                    && r.generation <= retired
                    && r.holder.is_none()
                    && matches!(r.purpose, Purpose::Use { .. })
            })
            .map(|(due, _)| *due)
            .collect();
        for due in orphans {
            self.step(due, Event::Revoke { waiter_left: false }, None, None);
        }
        let revokers = self.rt.table.lock().unwrap().revoke_network(&self.id);
        for (_, revoke) in revokers {
            revoke();
        }
        self.evict = Some((self.evict.map_or(epoch, |(prior, _)| prior.max(epoch)), 0));
        self.send_evicted();
        self.retire.pause = Duration::from_millis(50);
        self.drive_retire();
    }

    /// A new foreground wait begins.
    pub(super) fn retire_budget(&mut self) {
        self.retire.drain_until = Some(self.runnable() + DRAIN_BUDGET);
    }

    /// A shared drain must never lend one caller another caller's budget.
    pub(super) fn expire_drains(&mut self) {
        if !self.m.retire.is_some_and(|r| r.stage == RStage::Drain) {
            return;
        }
        let now = self.runnable();
        let mut login = false;
        let mut next = None;
        for (waiter, deadline) in std::mem::take(&mut self.retire.waiters) {
            let until = deadline.unwrap_or(now + DRAIN_BUDGET);
            if now >= until {
                match waiter {
                    Waiter::Caller(tx) => {
                        let _ = tx.send(Retired::Unfinished);
                    }
                    Waiter::Login => login = true,
                }
            } else {
                next = Some(next.map_or(until, |d: Duration| d.min(until)));
                self.retire.waiters.push((waiter, Some(until)));
            }
        }
        if let Some(until) = next {
            self.after(until - now, Timer::DrainDeadline);
        }
        if login {
            self.login_retire_done(Retired::Unfinished);
        }
    }

    /// Do not reissue a lifecycle or file mutation while its receipt is owed.
    pub(super) fn retire_late(&mut self, due: u64, how: Settlement) {
        if how == Settlement::Overdue {
            self.retire.overdue = Some(due);
            self.stall();
        } else if self.retire.overdue == Some(due) {
            self.retire.overdue = None;
        }
    }

    pub(super) fn send_evicted(&mut self) {
        if let Some((epoch, _)) = self.evict {
            let network = self.id.clone();
            self.call(Purpose::Evicted(epoch), NetCall::Evicted { network, epoch });
        }
    }

    /// A startup marker named this network: only the file steps remain.
    pub(super) fn startup(&mut self) {
        if self.m.retire.is_none() && self.m.instances.is_empty() {
            self.m.kind = NetKind::Tailnet;
            self.m.retire = Some(moke_domain::network::retire::Retire::startup());
            self.m.marker = Marker::Absent;
            self.m.expired = false;
            self.m.hold = None;
            self.drive_retire();
        }
    }

    pub(super) fn retire_tick(&mut self) {
        if self.m.retire.is_some() {
            self.drive_retire();
        }
    }

    /// Plans and sends the next retirement call, moving through every stage
    /// whose condition already holds.
    pub(super) fn drive_retire(&mut self) {
        if self.retire.overdue.is_some() {
            return self.stall();
        }
        if self.retire.probe.is_some() || self.retire.inflight.is_some() || self.m.retire.is_none()
        {
            return;
        }
        if self.retire.drain_until.is_none() {
            self.retire.drain_until = Some(self.runnable() + DRAIN_BUDGET);
        }
        loop {
            let retired = self.m.retire.map_or(0, |r| r.retired);
            let drained = self.retire.zero && !self.outstanding(retired);
            let draining = self.m.retire.is_some_and(|r| r.stage == RStage::Drain);
            let Some(step) = self.m.retire_next(drained, self.retire.state) else {
                return;
            };
            if draining && self.m.retire.is_none_or(|r| r.stage != RStage::Drain) {
                // A later return to R2 samples afresh.
                self.retire.zero = false;
            }
            let network = self.id.clone();
            match step {
                Step::WriteMarker => {
                    let due = self.call(
                        Purpose::Retire(Call::WriteMarker),
                        NetCall::RetireWrite { network },
                    );
                    self.retire.inflight = Some(due);
                }
                Step::Drain => {
                    self.expire_drains();
                    // Records settle on their own and drive again; the
                    // leases are sampled once none is left.
                    if !self.outstanding(retired) && !self.retire.draining {
                        self.drain();
                    }
                }
                Step::CheckState => {
                    let due = self.call(
                        Purpose::Retire(Call::CheckState),
                        NetCall::StateExists { network },
                    );
                    self.retire.inflight = Some(due);
                }
                Step::TempStart => {
                    if !self.rt.listed() {
                        return self.stall();
                    }
                    let config = self
                        .retire
                        .config
                        .clone()
                        .or_else(|| self.config.clone())
                        .filter(|c| matches!(c.setup, Setup::Tailnet { .. }));
                    let Some(config) = config else {
                        self.m.retire_apply(Outcome::TempStartFailed);
                        continue;
                    };
                    let now = self.elapsed();
                    let id = self.id.clone();
                    self.m
                        .temp_start_sent(&id, config.revision, config.control(), now);
                    let call = self.start_call(&id, &config, Secret::default());
                    self.call(
                        Purpose::Start {
                            instance: id,
                            retried: false,
                        },
                        call,
                    );
                }
                Step::Logout(id) => {
                    self.m.logout_sent(&id);
                    self.call(
                        Purpose::Logout {
                            instance: id.clone(),
                        },
                        NetCall::Logout { instance: id },
                    );
                }
                Step::Settle => {
                    let now = self.runnable();
                    let until = *self.retire.settle_until.get_or_insert(now + LOGOUT_SETTLE);
                    let set = self.stop_set();
                    let quiet = set
                        .iter()
                        .all(|id| self.m.instance(id).is_some_and(|i| i.leases == Some(0)));
                    if (quiet && self.retire.zero) || now >= until {
                        self.retire.settle_until = None;
                        self.m.retire_apply(Outcome::Settled);
                        continue;
                    }
                    self.retire.zero = false;
                    self.retire.draining = true;
                    for id in set {
                        self.sample(&id);
                    }
                    self.after(Duration::from_millis(100).min(until - now), Timer::Retire);
                }
                Step::Stop(id) => {
                    self.stop(&id);
                }
                Step::Wait => {}
                Step::ClearLogin => {
                    let due = self.call(
                        Purpose::Retire(Call::ClearLogin),
                        NetCall::MarkerClear { network },
                    );
                    self.retire.inflight = Some(due);
                }
                Step::DeleteState => {
                    let due = self.call(
                        Purpose::Retire(Call::DeleteState),
                        NetCall::StateDelete { network },
                    );
                    self.retire.inflight = Some(due);
                }
                Step::ClearMarker => {
                    let due = self.call(
                        Purpose::Retire(Call::ClearMarker),
                        NetCall::RetireClear { network },
                    );
                    self.retire.inflight = Some(due);
                }
                Step::Fault => {
                    self.retire_reply(Retired::Failed);
                }
                Step::Cleared { logged_out } => {
                    self.retire.state = None;
                    self.m.marker = Marker::Absent;
                    self.m.expired = false;
                    self.state = None;
                    self.retire.zero = false;
                    self.retire.draining = false;
                    self.retire.drain_until = None;
                    self.retire.settle_until = None;
                    self.retire_reply(Retired::Cleared { logged_out });
                }
            }
            return;
        }
    }

    /// Instances that must stop before the files go.
    fn stop_set(&self) -> Vec<String> {
        let Some(record) = self.m.retire else {
            return Vec::new();
        };
        self.m
            .instances
            .iter()
            .filter(|i| record.stops(self.m.kind, i))
            .map(|i| i.id.clone())
            .collect()
    }

    /// R2: sample the stop set; records settle on their own.
    fn drain(&mut self) {
        self.retire.zero = false;
        self.retire.draining = true;
        let set = self.stop_set();
        let mut asked = false;
        for id in &set {
            if self
                .m
                .instance(id)
                .is_some_and(|i| i.phase == Phase::Running)
            {
                self.sample(id);
                asked = true;
            }
        }
        if set.is_empty() {
            self.retire.zero = true;
            self.retire.draining = false;
            return self.drive_retire();
        }
        if !asked {
            self.retire.draining = false;
            self.drain_wait();
        }
    }

    /// Samples returned: drained if every instance of the stop set has no
    /// lease; otherwise try again within the foreground budget.
    pub(super) fn drain_sampled(&mut self) {
        if !self.retire.draining {
            return;
        }
        let set = self.stop_set();
        if set.iter().any(|id| self.sampling.contains_key(id)) {
            return;
        }
        self.retire.draining = false;
        self.retire.zero = set.iter().all(|id| {
            self.m
                .instance(id)
                .is_some_and(|i| i.phase == Phase::Running && i.leases == Some(0))
        });
        let retired = self.m.retire.map_or(0, |r| r.retired);
        if self.retire.zero && !self.outstanding(retired) {
            return self.drive_retire();
        }
        if self.m.retire.is_some_and(|r| r.stage == RStage::Stop) {
            // Settling after a logout has its own wait.
            return;
        }
        self.drain_wait();
    }

    pub(super) fn drain_wait(&mut self) {
        let now = self.runnable();
        match self.retire.drain_until {
            Some(until) if now < until => {
                let pause = self.retire.pause.max(Duration::from_millis(50));
                self.retire.pause = (pause * 2).min(Duration::from_secs(1));
                self.after(pause.min(until - now), Timer::Retire);
            }
            _ => self.stall(),
        }
    }

    /// The retirement goes on in the background; waiting callers learn it
    /// is unfinished.
    pub(super) fn stall(&mut self) {
        let waiters = std::mem::take(&mut self.retire.waiters);
        let mut login = false;
        for (waiter, _) in waiters {
            match waiter {
                Waiter::Caller(tx) => {
                    let _ = tx.send(Retired::Unfinished);
                }
                Waiter::Login => login = true,
            }
        }
        if login {
            self.login_retire_done(Retired::Unfinished);
        }
    }

    fn retire_reply(&mut self, result: Retired) {
        let waiters = std::mem::take(&mut self.retire.waiters);
        let mut login = false;
        for (waiter, _) in waiters {
            match waiter {
                Waiter::Caller(tx) => {
                    let _ = tx.send(result);
                }
                Waiter::Login => login = true,
            }
        }
        if login {
            self.login_retire_done(result);
        }
    }

    pub(super) fn retire_ended(
        &mut self,
        due: u64,
        call: Call,
        how: Settlement,
        reply: Option<NetReply>,
    ) {
        let ok = matches!(how, Settlement::Done(_));
        if matches!(call, Call::ProbeState | Call::ProbeMarker) {
            let Some(probe) = self.retire.probe.as_mut() else {
                return;
            };
            match (ok, reply) {
                (true, Some(NetReply::Exists(b))) if call == Call::ProbeState => probe.state = b,
                (true, Some(NetReply::Exists(b))) => probe.marker = b,
                _ => probe.failed = true,
            }
            probe.pending -= 1;
            if probe.pending > 0 {
                return;
            }
            let probe = self.retire.probe.take().unwrap();
            if !probe.failed && self.m.absent(probe.state, probe.marker) {
                self.m.revoke(probe.local_only);
                self.m.retire = None;
                self.recheck_waiting();
                self.login_revoked();
                return self.retire_reply(Retired::Absent);
            }
            if !probe.failed {
                self.retire.state = Some(probe.state);
            }
            return self.revoke(probe.local_only, probe.epoch);
        }
        if self.retire.inflight != Some(due) {
            return;
        }
        self.retire_late(due, how);
        if how == Settlement::Overdue {
            return;
        }
        self.retire.inflight = None;
        let outcome = match (call, ok, &reply) {
            (Call::WriteMarker, true, _) => Some(Outcome::MarkerWritten),
            (Call::CheckState, true, Some(NetReply::Exists(b))) => {
                self.retire.state = Some(*b);
                None
            }
            (Call::ClearLogin, true, _) => Some(Outcome::LoginCleared),
            (Call::DeleteState, true, _) => Some(Outcome::StateDeleted),
            (Call::ClearMarker, true, _) => Some(Outcome::MarkerCleared),
            _ => {
                // Failed or overdue: ticks try the same step again.
                return self.stall();
            }
        };
        if let Some(outcome) = outcome {
            self.m.retire_apply(outcome);
        }
        self.drive_retire();
    }
}
