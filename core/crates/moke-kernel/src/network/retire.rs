// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Driving a network's retirement: revoke at once, then follow the state
//! machine's plan one settled call at a time. Waiting callers get a result
//! within the foreground budgets; past them the record stays and ticks
//! carry it on.

use super::Retired;
use super::actor::{Actor, Purpose, Revocation, Timer};
use super::bridge::{NetCall, NetReply, Secret};
use super::{Config, Setup};
use crate::files::registry::NetworkCut;
use crate::identity::SessionNetworkEpoch;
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
    Login(u64),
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
    pub(super) waiters: Vec<(Waiter, Duration)>,
    overdue: Option<u64>,
    inflight: Option<u64>,
    /// R3: whether node state exists on disk.
    state: Option<bool>,
    config: Option<Config>,
    settle_until: Option<Duration>,
    draining: bool,
    zero: bool,
    pause: Duration,
    probe: Option<Probe>,
}

impl Actor {
    pub(super) fn retire_owns(&self, call: Call, due: u64) -> bool {
        let Some(r) = self.m.retire else { return false };
        if matches!(call, Call::ProbeMarker | Call::ProbeState) {
            return self.retire.probe.is_some();
        }
        self.retire.inflight.is_none_or(|d| d == due)
            && match call {
                Call::WriteMarker => r.stage == RStage::Marker,
                Call::CheckState => r.stage == RStage::Logout,
                Call::ClearLogin => r.stage == RStage::Delete && !r.login_cleared,
                Call::DeleteState => r.stage == RStage::Delete && r.login_cleared,
                Call::ClearMarker => r.stage == RStage::Clear,
                _ => false,
            }
    }

    pub(super) fn retire_pending(&self) -> bool {
        self.retire.probe.is_some() || self.retire.inflight.is_some()
    }

    pub(super) fn begin_retire(
        &mut self,
        request: Revocation,
        reply: Option<oneshot::Sender<Retired>>,
    ) {
        let Revocation {
            binding,
            config,
            epoch,
            local_only,
        } = request;
        if !self.rt.listed()
            || self.rt.closing()
            || config.as_ref().is_some_and(|c| !self.select_kind(c.kind()))
        {
            if let Some(reply) = reply {
                let _ = reply.send(Retired::Unfinished);
            }
            return;
        }
        // File owners go first, whatever is running: queued transfers,
        // claimed attempts and pages that never dialed hold nothing here.
        // The revocation below also fails their dials, and an attempt must
        // then find its task interrupted instead of reporting the dial.
        self.rt.cut_files(&NetworkCut {
            binding,
            network: self.id.clone(),
            below: SessionNetworkEpoch(epoch),
        });
        if let Some(reply) = reply.filter(|tx| !tx.is_closed()) {
            if self.retire.waiters.len() >= super::actor::MAILBOX {
                let _ = reply.send(Retired::Unfinished);
            } else {
                self.wait_retire(Waiter::Caller(reply));
            }
        }
        if let Some(config) = config {
            self.retire.config = Some(config);
        }
        if let Some(probe) = self.retire.probe.as_mut() {
            probe.local_only &= local_only;
            probe.epoch = probe.epoch.max(epoch);
            self.revoke_local(local_only);
            return;
        }
        let fresh = self.m.instances.is_empty() && self.m.retire.is_none() && !self.m.fault;
        if fresh && self.m.kind == NetKind::Proxy {
            self.revoke_local(local_only);
            self.m.retire = None;
            self.evict_tabs(epoch);
            return self.retire_reply(Retired::Absent);
        }
        if fresh && self.m.marker != Marker::Present {
            let unread = self.m.marker == Marker::Unread;
            self.retire.probe = Some(Probe {
                pending: 1 + usize::from(unread),
                state: false,
                marker: false,
                failed: false,
                local_only,
                epoch,
            });
            self.revoke_local(local_only);
            let network = self.id.clone();
            self.call(
                Purpose::Retire(Call::ProbeState),
                NetCall::StateExists {
                    network: network.clone(),
                },
            );
            if unread {
                self.call(
                    Purpose::Retire(Call::ProbeMarker),
                    NetCall::MarkerRead { network },
                );
            }

            return;
        }
        let retired = self.revoke_local(local_only);
        self.notify_revoke(retired, epoch);
    }

    /// R0: revoke at once, ask every holder to finish, return what no
    /// holder holds, and tell the host which sessions to put away.
    fn revoke_local(&mut self, local_only: bool) -> u64 {
        let retired = self.m.generation;
        self.m
            .revoke(local_only || self.m.retire.is_some_and(|r| r.startup));
        self.recheck_waiting();
        self.attempt_revoked();
        self.login_revoked();
        self.recheck_pending();
        retired
    }

    fn notify_revoke(&mut self, retired: u64, epoch: u64) {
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
        self.detach_departed();
        let revokers = {
            let mut table = self.rt.table.lock().unwrap();
            table.revoke_network(&self.id)
        };
        for (_, revoke) in revokers {
            revoke();
        }
        self.evict_tabs(epoch);
        self.retire.pause = Duration::from_millis(50);
        self.drive_retire();
    }

    pub(super) fn wait_retire(&mut self, waiter: Waiter) {
        let until = self.runnable() + DRAIN_BUDGET;
        self.retire.waiters.push((waiter, until));
        self.expire_drains();
    }

    /// Timers and receipts may be ready together. Check the absolute time
    /// before accepting a result, even on the transition out of draining.
    pub(super) fn expire_drains(&mut self) {
        let now = self.runnable();
        let mut expired = Vec::new();
        for (waiter, until) in std::mem::take(&mut self.retire.waiters) {
            if now >= until {
                expired.push(waiter);
            } else {
                self.retire.waiters.push((waiter, until));
            }
        }
        if let Some(next) = self.retire.waiters.iter().map(|w| w.1).min() {
            self.after(next - now, Timer::DrainDeadline);
        }
        for waiter in expired {
            self.answer_retire(waiter, Retired::Unfinished);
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

    // A disconnected tab can outlive both the instance and its identity.
    fn evict_tabs(&mut self, epoch: u64) {
        self.evict = Some((self.evict.map_or(epoch, |(prior, _)| prior.max(epoch)), 0));
        self.send_evicted();
    }

    pub(super) fn send_evicted(&mut self) {
        if let Some((epoch, _)) = self.evict {
            let network = self.id.clone();
            self.call(Purpose::Evicted(epoch), NetCall::Evicted { network, epoch });
        }
    }

    /// Never log out or start an identity discovered on disk. An unmarked
    /// identity must first acquire a durable marker, even after a crash.
    pub(super) fn startup(&mut self, marked: bool) {
        use moke_domain::network::retire::Retire;
        if self.m.retire.is_none() && self.m.instances.is_empty() {
            self.m.kind = NetKind::Tailnet;
            self.m.retire = Some(if marked {
                Retire::startup()
            } else {
                Retire {
                    startup: true,
                    ..Retire::new(NetKind::Tailnet, 0, true)
                }
            });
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
        self.expire_drains();
        if self.retire.overdue.is_some() {
            return self.stall();
        }
        if self.retire.probe.is_some() || self.retire.inflight.is_some() || self.m.retire.is_none()
        {
            return;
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
                    let birth = self.call(
                        Purpose::Start {
                            instance: id.clone(),
                            retried: false,
                        },
                        call,
                    );
                    self.births.insert(id, birth);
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
                    self.details = Default::default();
                    self.retire.zero = false;
                    self.retire.draining = false;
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
        match self.retire.waiters.iter().map(|w| w.1).max() {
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
        self.retire_reply(Retired::Unfinished);
    }

    fn answer_retire(&mut self, waiter: Waiter, result: Retired) {
        match waiter {
            Waiter::Caller(tx) => {
                let _ = tx.send(result);
            }
            Waiter::Login(attempt) => self.login_retire_done(attempt, result),
        }
    }

    fn retire_reply(&mut self, result: Retired) {
        let now = self.runnable();
        for (waiter, until) in std::mem::take(&mut self.retire.waiters) {
            self.answer_retire(
                waiter,
                if now >= until {
                    Retired::Unfinished
                } else {
                    result
                },
            );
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
            let mut record = self.m.retire.take().expect("probe owns retirement");
            if !probe.failed && !self.writing_marker() && self.m.absent(probe.state, probe.marker) {
                self.m.control = None;
                self.evict_tabs(probe.epoch);
                return self.retire_reply(Retired::Absent);
            }
            record.merge(self.m.kind, probe.local_only);
            self.m.retire = Some(record);
            if !probe.failed {
                self.retire.state = Some(probe.state);
            }
            return self.notify_revoke(record.retired, probe.epoch);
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
