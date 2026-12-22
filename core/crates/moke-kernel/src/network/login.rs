// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A login attempt while the login flow itself still runs on the platform:
//! the attempt number and the prepared identity decide, every irreversible
//! step checks them again, and the attempt records its generation only when
//! its turn comes.

use super::Config;
use super::Retired;
use super::actor::{Access, Actor, Claim, Purpose, Timer};
use super::attempt::LoginError;
use super::bridge::{NetCall, NetReply, Secret};
use super::due::Work;
use moke_domain::network::codes::NetCode;
use moke_domain::network::due::{Channel, Settlement};
use moke_domain::network::login::LoginUrl;
use moke_domain::network::machine::{
    self, Check, Gate, LoginStep, Marker, NetKind, NodeStatus, Phase, Prepared, READY_BUDGET,
    Start, Stop,
};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::mpsc;

pub(crate) struct LoginOp {
    pub work: Arc<Work>,
    pub attempt: u64,
    pub prepared: Prepared,
    pub auth_key: Secret,
    pub config: Config,
    pub lineage: u64,
    pub reply: mpsc::UnboundedSender<LoginReply>,
}

pub(crate) enum LoginReply {
    /// The route lineage moved: read the record again and compare.
    Review,
    Retry,
    Reclaim,
    Done(Result<String, NetCode>),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Stage {
    /// Finish a retirement still under way.
    Retire,
    /// A new control server: is the old node observably unregistered?
    Check,
    /// A new key or control server replaces the identity.
    Switch,
    Stopping,
    Start,
    Starting,
    BeginSampling,
    Decide,
    AfterLogout,
    /// Sampling the attempt's node until it needs login or runs.
    Sampling,
    Url,
    Logout,
    /// After logging out an expired node: it must need login now.
    Reread,
    Deliver,
}

#[derive(Clone, Copy)]
struct Subscription {
    attempt: u64,
    claim: Claim,
    fresh_after: bool,
}

pub(super) struct LoginRun {
    work: Arc<Work>,
    pub(super) attempt: u64,
    generation: u64,
    lineage: u64,
    config: Config,
    auth_key: Secret,
    reply: mpsc::UnboundedSender<LoginReply>,
    stage: Stage,
    /// Waiting for a review of the route before going on.
    paused: bool,
    since: Duration,
    switched: bool,
    switch: u64,
    due: Option<u64>,
    observed: Option<Claim>,
    /// The login marker on disk; `Some(None)` when it could not be read.
    marker: Option<Option<bool>>,
    /// The switch check asked for its facts.
    asked: bool,
    /// The login page was asked for.
    paged: bool,
    /// Logged the node out or asked for the page.
    acted: bool,
    /// The node it was to replace is still used.
    in_use: bool,
    reclaimed: bool,
    subscription: Option<Subscription>,
    result: Option<String>,
    completion: Option<NodeStatus>,
}

impl LoginRun {
    /// The attempt is using this instance.
    pub(super) fn uses(&self, _instance: &str) -> bool {
        true
    }
}

impl Actor {
    pub(super) fn check_login_owner(&mut self) {
        if let Some(run) = self.login.as_ref()
            && (run.work.cancelled.load(std::sync::atomic::Ordering::SeqCst)
                || run.reply.is_closed())
        {
            self.login_finish(Err(NetCode::Cancelled));
        }
    }

    fn login_access(&self, work: &Work, lineage: u64, generation: u64) -> Gate {
        self.gate(
            work,
            Check {
                listed: self.rt.listed(),
                lineage: self.rt.lineage(),
                grant: lineage,
                generation,
                control: None,
                instance: None,
            },
            Access::Login,
        )
    }

    pub(super) fn begin_login(&mut self, op: LoginOp) {
        if !self.attempt_asks(op.attempt)
            && (op.attempt <= self.m.login_floor
                || op.attempt <= self.m.login_seen
                || self
                    .parked
                    .as_ref()
                    .is_some_and(|p| op.attempt <= p.attempt))
        {
            let _ = op
                .reply
                .send(op.work.terminal(LoginReply::Done(Err(NetCode::Cancelled))));
            return;
        }
        match self.login_access(&op.work, op.lineage, self.m.generation) {
            Gate::Pass => {}
            Gate::Refuse(code) => {
                let _ = op.reply.send(op.work.terminal(LoginReply::Done(Err(code))));
                return;
            }
            Gate::Stale => {
                let _ = op.reply.send(LoginReply::Retry);
                return;
            }
        }
        if self.login.is_some() {
            if let Some(old) = self.parked.replace(op) {
                let _ = old
                    .reply
                    .send(old.work.terminal(LoginReply::Done(Err(NetCode::Cancelled))));
            }
        } else {
            self.start_login(op)
        }
    }

    fn start_login(&mut self, op: LoginOp) {
        let done = |code| {
            let _ = op.reply.send(op.work.terminal(LoginReply::Done(Err(code))));
        };
        if op.config.kind() != NetKind::Tailnet {
            return done(NetCode::InvalidArgument);
        }
        if self.m.kind != NetKind::Tailnet && !self.m.instances.is_empty() {
            return done(NetCode::Busy);
        }
        self.m.kind = NetKind::Tailnet;
        self.config = Some(op.config.clone());
        // Looking again keeps the hold, and with it the deadline.
        let again = self.attempt_asks(op.attempt);
        let now = self.elapsed();
        if !again && let Err(code) = self.m.login_begin(op.attempt, op.prepared.clone(), now) {
            return done(code);
        }
        self.login = Some(LoginRun {
            work: op.work,
            attempt: op.attempt,
            // Recorded now that its turn came, not when it was queued.
            generation: self.m.generation,
            lineage: op.lineage,
            config: op.config,
            auth_key: op.auth_key,
            reply: op.reply,
            stage: if again { Stage::Start } else { Stage::Retire },
            paused: false,
            since: Duration::ZERO,
            switched: false,
            switch: 0,
            due: None,
            observed: None,
            marker: None,
            asked: false,
            paged: false,
            acted: false,
            in_use: false,
            reclaimed: false,
            subscription: None,
            result: None,
            completion: None,
        });
        self.login_advance();
    }

    // A sample decides at once whether an attempt the kernel owns completed,
    // whatever its start steps wait for. The host is told how its own ended
    // by the call that began it: do not publish success before that returns.
    pub(super) fn observe_login(&mut self, ticket: Option<u64>, status: &NodeStatus, unix: i64) {
        let owned = ticket.is_some_and(|t| self.owns_attempt(t));
        // The first sample after a logout only shows whether it worked.
        if owned
            && self
                .login
                .as_ref()
                .is_some_and(|r| r.stage == Stage::Reread)
        {
            return;
        }
        if !owned && let Some(run) = self.login.as_mut() {
            if ticket == Some(run.attempt)
                && machine::login_step(Some(status), unix) == machine::LoginStep::Done
            {
                run.completion = Some(*status);
            }
        } else if self.m.login_sampled(ticket, status, unix) {
            self.attempt_completed();
        }
    }

    fn login_finish(&mut self, result: Result<String, NetCode>) {
        if let Some(run) = self.login.take() {
            self.withdraw(run.work.id);
            self.retire.waiters.retain(
                |(w, _)| !matches!(w, super::retire::Waiter::Login(a) if *a == run.attempt),
            );
            let result = if self.owns_attempt(run.attempt) {
                // The attempt takes the result over; its task learns nothing.
                let page = result
                    .map(|url| run.paged.then(|| LoginUrl::new(url)))
                    .map_err(|code| match code {
                        NetCode::Busy if run.in_use => LoginError::InUse,
                        code => LoginError::Net(code),
                    });
                self.attempt_started(run.attempt, page, run.acted);
                Ok(String::new())
            } else {
                if result.is_err() {
                    self.m.login_end(run.attempt, self.elapsed());
                } else if let Some(status) = run.completion {
                    self.m
                        .login_sampled(Some(run.attempt), &status, Self::unix_now());
                }
                result
            };
            let _ = run.reply.send(run.work.terminal(LoginReply::Done(result)));
        }
        if let Some(next) = self.parked.take() {
            self.begin_login(next);
        }
    }

    /// Checks before any step: the attempt still owns the hold, the network
    /// may be used, and the authority is current. `false` when the attempt
    /// ended or waits for a review.
    fn login_gate(&mut self) -> bool {
        let Some(run) = self.login.as_ref() else {
            return false;
        };
        if run.paused {
            return false;
        }
        if !self.m.login_current(run.attempt) {
            self.login_finish(Err(NetCode::Cancelled));
            return false;
        }
        // What the resume finds settles an attempt out of time. Until then
        // it takes no further step.
        if self.attempt_overdue(run.attempt) {
            return false;
        }
        match self.login_access(&run.work, run.lineage, run.generation) {
            Gate::Pass => true,
            Gate::Refuse(code) => {
                self.login_finish(Err(code));
                false
            }
            Gate::Stale => {
                let run = self.login.as_mut().unwrap();
                run.paused = true;
                let _ = run.reply.send(LoginReply::Review);
                false
            }
        }
    }

    pub(super) fn resume_login(&mut self, op: u64) {
        if self.login.as_ref().is_some_and(|l| l.work.id == op) {
            self.login_advance();
        }
    }
    pub(super) fn login_reviewed(&mut self, attempt: u64, fresh: Result<u64, NetCode>) {
        let Some(run) = self
            .login
            .as_mut()
            .filter(|r| r.attempt == attempt && r.paused)
        else {
            return;
        };
        match fresh {
            Ok(lineage) => {
                run.lineage = lineage;
                run.paused = false;
                self.login_advance();
            }
            Err(code) => self.login_finish(Err(code)),
        }
    }

    fn login_advance(&mut self) {
        loop {
            if !self.login_gate() {
                return;
            }
            let run = self.login.as_ref().unwrap();
            let op = run.work.id;
            let control = run.config.control().unwrap_or_default().to_owned();
            let id = self.id.clone();
            match run.stage {
                Stage::Retire => {
                    if self.m.retire.is_some() {
                        let attempt = run.attempt;
                        if !self.retire.waiters.iter().any(
                            |(w, _)| matches!(w, super::retire::Waiter::Login(a) if *a==attempt),
                        ) {
                            self.wait_retire(super::retire::Waiter::Login(attempt));
                        }
                        self.drive_retire();
                        return;
                    }
                    let run = self.login.as_mut().unwrap();
                    run.stage = if run.switched {
                        Stage::Start
                    } else {
                        Stage::Check
                    };
                }
                Stage::Check => {
                    if !self.m.changes_control(&control) {
                        self.login.as_mut().unwrap().stage = Stage::Switch;
                        continue;
                    }
                    // Only a running node can show that it never registered.
                    let Some(inst) = self.m.instance(&id) else {
                        return self.login_finish(Err(NetCode::ControlChanged));
                    };
                    if inst.unsettled() {
                        return self.login_finish(Err(NetCode::Busy));
                    }
                    let run = self.login.as_ref().unwrap();
                    match (run.observed, run.marker) {
                        (Some(_), Some(Some(_))) => {
                            self.login.as_mut().unwrap().stage = Stage::Switch
                        }
                        (_, Some(None)) => return self.login_finish(Err(NetCode::ControlChanged)),
                        _ => {
                            if run.asked || !self.login_slot(Channel::File, op) {
                                return;
                            }
                            self.login.as_mut().unwrap().asked = true;
                            self.login_subscription(false);
                            let generation = self.m.generation;
                            let due = self.foreground(
                                Purpose::MarkerRead {
                                    generation,
                                    control: control.clone(),
                                },
                                NetCall::MarkerRead {
                                    network: id.clone(),
                                },
                            );
                            self.login.as_mut().unwrap().due = Some(due);
                            return;
                        }
                    }
                }
                Stage::Switch => {
                    let fresh = !run.auth_key.expose().is_empty();
                    if run.switched || !(fresh || self.m.changes_control(&control)) {
                        self.login.as_mut().unwrap().stage = Stage::Start;
                        continue;
                    }
                    if self.m.instance(&id).is_some_and(|i| i.unsettled()) {
                        return self.login_finish(Err(NetCode::Busy));
                    }
                    if self.m.changes_control(&control) {
                        if run.subscription.is_some() {
                            return;
                        }
                        let Some(status) = self.current_status(run) else {
                            return self.login_finish(Err(NetCode::ControlChanged));
                        };
                        let leases = self.m.instance(&id).and_then(|i| i.leases).unwrap_or(1);
                        if let Err(code) = machine::may_switch_control(
                            true,
                            leases,
                            &status,
                            run.marker.flatten().unwrap_or(true),
                            self.m.marker == Marker::Present || self.writing_marker(),
                        ) {
                            return self.login_finish(Err(code));
                        }
                    }
                    let attempt = run.attempt;
                    if self.m.instance(&id).is_some() && !self.login_slot(Channel::Normal, op) {
                        return;
                    }
                    // Recording the intent and sending the stop are one
                    // step: no tick can stop the instance in between.
                    let generation = match self.m.switch_begin(attempt) {
                        Ok(g) => g,
                        Err(code) => return self.login_finish(Err(code)),
                    };
                    let run = self.login.as_mut().unwrap();
                    run.switched = true;
                    run.switch = generation;
                    if self.m.instance(&id).is_some() {
                        let due = self.stop_for(&id, true, None);
                        let run = self.login.as_mut().unwrap();
                        run.due = Some(due);
                        run.stage = Stage::Stopping;
                        return;
                    }
                    if let Err(code) = self.m.switch_finish(attempt, generation) {
                        return self.login_finish(Err(code));
                    }
                    let run = self.login.as_mut().unwrap();
                    run.generation = self.m.generation;
                    run.stage = Stage::Retire;
                }
                Stage::Start => {
                    if self.m.changes_control(&control) {
                        return self.login_finish(Err(NetCode::ControlChanged));
                    }
                    let attempt = run.attempt;
                    if self.m.instance(&id).is_some_and(|i| i.unsettled()) {
                        return self.login_finish(Err(NetCode::Busy));
                    }
                    match self.m.instance(&id).map(|i| i.phase) {
                        Some(Phase::Running) if !run.switched => {
                            self.m.login_sampling(attempt);
                            self.login_sample();
                            return;
                        }
                        Some(_) => return self.login_finish(Err(NetCode::Busy)),
                        None => {
                            let config = run.config.clone();
                            let key = run.auth_key.clone();
                            if !self.login_slot(Channel::Normal, op) {
                                return;
                            }
                            let (_, due) = self.start(&config, key, false);
                            let run = self.login.as_mut().unwrap();
                            run.due = Some(due);
                            run.stage = Stage::Starting;
                            return;
                        }
                    }
                }
                Stage::BeginSampling => {
                    self.m.login_sampling(run.attempt);
                    self.login_sample();
                    return;
                }
                Stage::Decide | Stage::AfterLogout => {
                    if self.runnable().saturating_sub(run.since) >= READY_BUDGET {
                        return self.login_overdue();
                    }
                    if self.m.instance(&id).is_none_or(|i| i.unsettled()) {
                        return self.login_finish(Err(NetCode::Busy));
                    }
                    if run.subscription.is_some() {
                        return;
                    }
                    // After a logout every sample is judged as it returns: the
                    // latest one found that the node needs login.
                    let url = if run.stage == Stage::AfterLogout {
                        true
                    } else {
                        let status = self.current_status(run);
                        match machine::login_step(status.as_ref(), Self::unix_now()) {
                            LoginStep::FetchUrl => true,
                            LoginStep::Relogin => false,
                            LoginStep::Done | LoginStep::AwaitApproval => {
                                return self.login_finish(Ok(String::new()));
                            }
                            LoginStep::Sample => {
                                let waited = self.runnable().saturating_sub(run.since);
                                self.login.as_mut().unwrap().stage = Stage::Sampling;
                                self.after(machine::poll_delay(waited), Timer::Login);
                                return;
                            }
                        }
                    };
                    if !self.login_slot(Channel::Normal, op) {
                        return;
                    }
                    let (due, stage) = if url {
                        (
                            self.foreground(Purpose::LoginUrl, NetCall::LoginUrl { instance: id }),
                            Stage::Url,
                        )
                    } else {
                        self.m.logout_sent(&id);
                        (
                            self.foreground(
                                Purpose::Logout {
                                    instance: id.clone(),
                                },
                                NetCall::Logout { instance: id },
                            ),
                            Stage::Logout,
                        )
                    };
                    let run = self.login.as_mut().unwrap();
                    run.due = Some(due);
                    run.stage = stage;
                    run.paged |= url;
                    run.acted = true;
                    return;
                }
                Stage::Deliver => {
                    let url = self.login.as_mut().unwrap().result.take().unwrap();
                    return self.login_finish(Ok(url));
                }
                Stage::Stopping
                | Stage::Starting
                | Stage::Sampling
                | Stage::Url
                | Stage::Logout
                | Stage::Reread => return,
            }
        }
    }

    fn login_sample(&mut self) {
        let since = self.runnable();
        let Some(run) = self.login.as_mut() else {
            return;
        };
        run.stage = Stage::Sampling;
        run.since = since;
        self.after(READY_BUDGET, Timer::LoginDeadline);
        self.login_subscription(true);
    }

    fn current_status(&self, run: &LoginRun) -> Option<NodeStatus> {
        let c = run.observed?;
        (self.latest.get(&self.id) == Some(&c) && self.births.get(&self.id) == Some(&c.birth))
            .then_some(self.observation)
            .flatten()
    }

    fn login_subscription(&mut self, fresh: bool) {
        if let Some(&claim) = self.sampling.get(&self.id) {
            self.bind_sample(claim, fresh);
        } else {
            self.subscribe_sample();
        }
    }

    pub(super) fn bind_sample(&mut self, claim: Claim, fresh_after: bool) {
        if let Some(run) = &mut self.login
            && (matches!(
                run.stage,
                Stage::Sampling | Stage::Reread | Stage::Decide | Stage::AfterLogout
            ) || (run.asked && matches!(run.stage, Stage::Check | Stage::Switch)))
        {
            // A poll timer cannot make a pre-login or pre-logout sample fresh.
            let fresh_after = fresh_after
                || run
                    .subscription
                    .is_some_and(|s| s.claim == claim && s.fresh_after);
            run.subscription = Some(Subscription {
                attempt: run.attempt,
                claim,
                fresh_after,
            });
        }
    }

    pub(super) fn login_subscribed(&self, claim: Claim) -> bool {
        self.login.as_ref().is_some_and(|r| {
            r.subscription
                .is_some_and(|s| s.attempt == r.attempt && s.claim == claim)
        })
    }

    pub(super) fn login_deadline(&mut self) {
        if self.login.as_ref().is_some_and(|run| {
            matches!(
                run.stage,
                Stage::Sampling | Stage::Reread | Stage::Decide | Stage::AfterLogout
            ) && self.runnable().saturating_sub(run.since) >= READY_BUDGET
        }) {
            self.login_overdue();
        }
    }

    /// The node said nothing useful within the start steps' budget. An
    /// attempt the kernel owns goes on waiting, and they run again once a
    /// sample calls for the page; after logging an expired node out it must
    /// have needed login by now.
    fn login_overdue(&mut self) {
        let waits = self.login.as_ref().is_some_and(|run| {
            matches!(run.stage, Stage::Sampling | Stage::Decide) && self.owns_attempt(run.attempt)
        });
        self.login_finish(if waits {
            Ok(String::new())
        } else {
            Err(NetCode::NotReady)
        });
    }

    pub(super) fn login_timer(&mut self) {
        if self
            .login
            .as_ref()
            .is_some_and(|r| matches!(r.stage, Stage::Sampling | Stage::Reread))
        {
            self.login_subscription(false);
        }
    }

    pub(super) fn login_started(&mut self, due: u64, result: Start) {
        let Some(run) = self.login.as_ref() else {
            return;
        };
        if run.due != Some(due) || run.stage != Stage::Starting {
            return;
        }
        match result {
            Start::Running => {
                self.login.as_mut().unwrap().stage = Stage::BeginSampling;
                self.login_advance();
            }
            Start::NotCreated(NetCode::Limit) => {
                if run.reclaimed {
                    return self.login_finish(Err(NetCode::Busy));
                }
                let run = self.login.as_mut().unwrap();
                run.reclaimed = true;
                run.paused = true;
                run.stage = Stage::Start;
                if run.reply.send(LoginReply::Reclaim).is_err() {
                    self.login_finish(Err(NetCode::Cancelled));
                }
            }
            Start::NotCreated(code) => self.login_finish(Err(code)),
            Start::Fault | Start::Collision => self.login_finish(Err(NetCode::Internal)),
            Start::Rejected | Start::Unsettled => self.login_finish(Err(NetCode::Busy)),
        }
    }

    pub(super) fn login_stopped(&mut self, due: u64, result: Stop) {
        let Some(run) = self.login.as_ref() else {
            return;
        };
        if run.due != Some(due) || run.stage != Stage::Stopping {
            return;
        }
        let (attempt, switch) = (run.attempt, run.switch);
        match result {
            Stop::Stopped => match self.m.switch_finish(attempt, switch) {
                Ok(()) => {
                    let generation = self.m.generation;
                    let run = self.login.as_mut().unwrap();
                    run.generation = generation;
                    run.stage = Stage::Retire;
                    self.login_advance();
                }
                Err(code) => self.login_finish(Err(code)),
            },
            Stop::Busy => {
                self.login.as_mut().unwrap().in_use = true;
                self.login_finish(Err(NetCode::Busy));
            }
            Stop::Unsettled => self.login_finish(Err(NetCode::Busy)),
            Stop::Fault => self.login_finish(Err(NetCode::Internal)),
            _ => self.login_finish(Err(NetCode::Busy)),
        }
    }

    pub(super) fn login_retire_done(&mut self, attempt: u64, result: Retired) {
        if self
            .login
            .as_ref()
            .is_none_or(|r| r.attempt != attempt || r.stage != Stage::Retire)
        {
            return;
        }
        match result {
            Retired::Cleared { .. } | Retired::Absent => self.login_advance(),
            Retired::Failed => self.login_finish(Err(NetCode::Internal)),
            Retired::Unfinished => self.login_finish(Err(NetCode::Busy)),
        }
    }

    pub(super) fn login_marker(&mut self, due: u64, present: Option<bool>) {
        let Some(run) = self.login.as_mut() else {
            return;
        };
        if run.stage != Stage::Check || run.due != Some(due) {
            return;
        }
        run.marker = Some(present);
        self.login_advance();
    }

    /// A status sample of the tailnet node returned.
    pub(super) fn login_sampled_status(
        &mut self,
        claim: Claim,
        status: Option<&NodeStatus>,
        how: Settlement,
    ) {
        if !self.login_subscribed(claim) {
            return;
        }
        let run = self.login.as_mut().unwrap();
        if run.subscription.take().unwrap().fresh_after {
            self.login_subscription(false);
            return;
        }
        run.observed = Some(claim);
        match run.stage {
            Stage::Check | Stage::Switch if status.is_none() => {
                let code = super::actor::failure(how);
                self.login_finish(Err(if code == NetCode::Internal {
                    NetCode::ControlChanged
                } else {
                    code
                }));
                return;
            }
            Stage::Sampling => run.stage = Stage::Decide,
            // Judged now: a review the next step may wait for must not let a
            // later sample stand in for this one.
            Stage::Reread | Stage::AfterLogout => {
                let judged = status.map_or(Err(NetCode::NotReady), machine::after_logout);
                if let Err(code) = judged {
                    return self.login_finish(Err(code));
                }
                run.stage = Stage::AfterLogout;
            }
            Stage::Check | Stage::Switch | Stage::Decide => {}
            _ => return,
        }
        self.login_advance();
    }

    pub(super) fn login_logged_out(&mut self, due: u64, how: Settlement) {
        let Some(run) = self.login.as_mut() else {
            return;
        };
        if run.stage != Stage::Logout || run.due != Some(due) {
            return;
        }
        if !matches!(how, Settlement::Done(_)) {
            return self.login_finish(Err(super::actor::failure(how)));
        }
        run.stage = Stage::Reread;
        run.observed = None;
        run.since = self.rt.sample().runnable;
        self.after(READY_BUDGET, Timer::LoginDeadline);
        self.login_subscription(true);
    }

    fn login_success(&mut self, url: String) {
        if let Some(run) = self.login.as_mut() {
            run.stage = Stage::Deliver;
            run.result = Some(url);
            self.login_advance();
        }
    }

    pub(super) fn login_url(&mut self, due: u64, how: Settlement, reply: Option<NetReply>) {
        if self
            .login
            .as_ref()
            .is_none_or(|r| r.stage != Stage::Url || r.due != Some(due))
        {
            return;
        }
        let waits = self
            .login
            .as_ref()
            .is_some_and(|run| self.owns_attempt(run.attempt));
        match (how, reply) {
            // The page is the attempt's: losing its identity ends it anyway.
            (Settlement::Done(_), Some(NetReply::Text(url))) if waits => {
                self.login_finish(Ok(url));
            }
            (Settlement::Done(_), Some(NetReply::Text(url))) => self.login_success(url),
            // It certainly never ran: the attempt's next sample decides.
            (Settlement::NotExecuted, _) if waits => {
                self.login.as_mut().unwrap().paged = false;
                self.login_finish(Ok(String::new()));
            }
            (how, _) => self.login_finish(Err(super::actor::failure(how))),
        }
    }

    /// Revocation ended every attempt.
    pub(super) fn login_revoked(&mut self) {
        if self.login.is_some() {
            self.login_finish(Err(NetCode::Cancelled));
        }
    }

    pub(super) fn login_left(&mut self, op: u64) {
        if self.parked.as_ref().is_some_and(|p| p.work.id == op) {
            self.parked = None;
        }
        if let Some(run) = self.login.as_ref().filter(|r| r.work.id == op) {
            self.login_end_event(run.attempt);
        }
    }

    pub(super) fn login_end_event(&mut self, attempt: u64) {
        let now = self.elapsed();
        if let Some(covered) = self
            .m
            .hold
            .as_ref()
            .map(|h| h.attempt)
            .filter(|&a| a < attempt)
        {
            self.m.login_end(covered, now);
        }
        self.m.login_end(attempt, now);
        if self
            .login
            .as_ref()
            .is_some_and(|r| !self.m.login_current(r.attempt))
        {
            self.login_finish(Err(NetCode::Cancelled));
        }
    }

    /// The hold of `attempt` expired.
    pub(super) fn end_login(&mut self, attempt: u64) {
        self.login_end_event(attempt);
    }
}
