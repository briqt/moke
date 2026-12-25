// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Deterministic tmux coordination. The host serializes local batch delivery,
//! executes plans on workers and supplies monotonic time in nanoseconds.

mod choices;
mod connection;
mod reply;
mod types;
mod work;

use crate::*;
use TmuxAction as Action;
use TmuxEffect as Effect;
use TmuxOutcome as Outcome;
use TmuxProblem as Problem;
use connection::Connection;
use reply::Reply;
pub use reply::{TmuxDecoder, TmuxPrepared};
use std::collections::{BTreeMap, HashMap, VecDeque};
pub use types::*;

const SECOND: u64 = 1_000_000_000;

#[derive(Default)]
pub struct TmuxHub {
    identity: std::sync::Arc<()>,
    connections: HashMap<String, Connection>,
    order: Vec<String>,
    tickets: HashMap<String, u64>,
    jobs: BTreeMap<u64, Job>,
    next_op: u64,
    now: u64,
    batch_seq: u64,
    seq: u64,
    out: TmuxBatch,
}

struct Job {
    source: TmuxScope,
    step: TmuxStep,
    action: Action,
    phase: Phase,
    stage: Stage,
    claimed: bool,
    host_request: bool,
    ticket: u64,
    temp: Option<TmuxScope>,
    busy: bool,
}

// The user's request survives changes of executor (candidate or temporary).
// Phase selects the next decision. Stage identifies the single pending step.
enum Phase {
    Single,
    CheckEnd,
    Source,
    Candidate(VecDeque<TmuxSelection>),
    Ready(usize),
    Creating,
    Track(Box<TmuxBinding>),
}

enum Stage {
    Queued,
    Read(TmuxReadPlan),
    Write {
        plan: TmuxWritePlan,
        current: bool,
    },
    TempOpen,
    Reuse,
    Waiting(u64),
    Open,
    Remember {
        evidence: Box<TmuxRemember>,
        checked: bool,
        outcome: Box<Outcome>,
    },
}

impl Job {
    fn next(&mut self, stage: Stage) {
        self.step.step_id += 1;
        self.claimed = false;
        self.stage = stage;
    }
    fn opening(&self) -> bool {
        matches!(self.action, Action::Select { .. } | Action::Create { .. })
    }
    fn failure(&self, connection: Option<&Connection>) -> Outcome {
        match self.action {
            Action::Select { .. } | Action::Create { .. } => Outcome::Session {
                connection_id: None,
            },
            Action::FreshPane => Outcome::Pane { sample: None },
            Action::Track { .. } => Outcome::Tracked { binding: None },
            Action::Refresh => connection.map_or(Outcome::Rejected, |c| Outcome::Refreshed {
                state: c.view.clone(),
            }),
            _ => Outcome::Success { value: false },
        }
    }
    fn selection(&self) -> (Option<&TmuxSelection>, bool) {
        if let Phase::Candidate(s) = &self.phase {
            return (s.front(), true);
        }
        match &self.action {
            Action::Validate {
                selection,
                require_current,
            } => (Some(selection), *require_current),
            Action::EndCurrent { selection, .. } => (Some(selection), true),
            Action::Select { selection, .. }
            | Action::Rename { selection, .. }
            | Action::Kill { selection }
            | Action::Detach { selection } => (Some(selection), false),
            _ => (None, false),
        }
    }
}

impl TmuxHub {
    pub fn new() -> Self {
        Self::default()
    }
    /// An empty one in place of this. It counts the choices of each host on, so
    /// a terminal that is about to open with an earlier one still can.
    pub fn successor(&self) -> Self {
        Self {
            tickets: self.tickets.clone(),
            ..Self::default()
        }
    }
    fn get(&self, scope: &TmuxScope) -> Option<&Connection> {
        self.connections
            .get(&scope.connection_id)
            .filter(|c| c.reg.scope == *scope)
    }
    fn get_mut(&mut self, scope: &TmuxScope) -> Option<&mut Connection> {
        self.connections
            .get_mut(&scope.connection_id)
            .filter(|c| c.reg.scope == *scope)
    }
    /// The delivery boundary is the last batch, not a publication number.
    pub fn snapshot(&self, scope: &TmuxScope) -> Option<(u64, TmuxView)> {
        self.get(scope).map(|c| (self.batch_seq, c.view.clone()))
    }
    pub fn reconnect_intent(&self, scope: &TmuxScope) -> Option<TmuxIntent> {
        let c = self.get(scope)?;
        Some(match &c.view.last_binding {
            Some(b) => TmuxIntent::Open {
                target: b.session.clone(),
                take_over: false,
            },
            None => c.reg.intent.clone().for_reconnect(),
        })
    }
    pub fn claim(&mut self, step: TmuxStep, route: Option<TmuxRoute>) -> TmuxBatch {
        self.dispatch(TmuxInput::Claim { step, route })
    }
    pub fn dispatch(&mut self, input: TmuxInput) -> TmuxBatch {
        use TmuxInput::*;
        let accepted = match input {
            Register { connection } => self.register(connection, None),
            Ready { scope, ready } => self.ready(scope, ready),
            SessionOrder { ids } => {
                // A session list can race registration and removal. Keep the
                // first mention of each live ID, then the remaining live order.
                let mut remaining: std::collections::HashSet<_> = self.connections.keys().collect();
                self.order = ids
                    .into_iter()
                    .chain(std::mem::take(&mut self.order))
                    .filter(|id| remaining.remove(id))
                    .collect();
                true
            }
            Issue { host_id } => {
                self.out.ticket = Some(self.issue(&host_id));
                true
            }
            Request { scope, action } => self.start(scope, action, true),
            Tick { now_ns } => self.tick(now_ns),
            Visibility {
                scope,
                visible,
                panel,
                close_unknown,
            } => self.visibility(scope, visible, panel, close_unknown),
            RouteChanged {
                scope,
                stamp,
                epoch,
            } => self.route(
                &scope,
                stamp.as_deref() == Some(&scope.target_stamp) && scope.network_epoch == epoch,
            ),
            NetworkInvalidated { network_id, before_epoch } => {
                self.invalidate(&network_id, before_epoch);
                true
            }
            Claim { step, route } => self.claim_step(&step, route.as_ref()),
            TempOpened { step, connection } => self.temp_opened(step, connection),
            Opened {
                step,
                connection_id,
            } => self.opened(step, connection_id),
            Remembered { step, failure } => self.remembered(step, failure),
            Cancelled {
                scope,
                op_id,
                waiter_only,
            } => {
                match self.jobs.get(&op_id).filter(|j| j.source == scope) {
                    None => false,
                    Some(_) if waiter_only => true,
                    Some(j) if j.temp.is_some() => {
                        // Cancellation releases the temporary owner without reporting
                        // a failure on the original connection.
                        if let Some(job) = self.jobs.remove(&op_id) {
                            self.finish(
                                job,
                                Outcome::Session {
                                    connection_id: None,
                                },
                            );
                        }
                        true
                    }
                    Some(_) => {
                        self.cancel(op_id);
                        true
                    }
                }
            }
            Eof { scope } => self.end(&scope, false, Problem::ConnectionEnded),
            OtherServer { scope } => {
                let accepted = self.end(&scope, false, Problem::OtherServer);
                self.tell_origin(&scope.connection_id);
                accepted
            }
            Close { scope } => self.end(&scope, true, Problem::ConnectionEnded),
        };
        self.batch(accepted)
    }

    fn batch(&mut self, accepted: bool) -> TmuxBatch {
        // Network work never runs in this loop. Only an explicit request queues;
        // timer refreshes coalesce at submission.
        while let Some(id) = self.jobs.iter().find_map(|(id, j)| {
            (matches!(j.stage, Stage::Queued)
                && self.get(&j.step.scope).is_none_or(|c| {
                    c.active.is_none()
                        && (!matches!(j.action, Action::Track { .. }) || c.tracking.is_none())
                }))
            .then_some(*id)
        }) {
            let j = self.jobs.remove(&id).unwrap();
            self.begin(j);
        }
        self.batch_seq += 1;
        let mut batch = std::mem::take(&mut self.out);
        batch.batch_seq = self.batch_seq;
        batch.accepted = accepted;
        batch.effects.sort_by_key(|e| match e {
            Effect::PanePublished { .. } => 0,
            Effect::Done { .. } => 2,
            _ => 1,
        });
        batch
    }
    fn publish(&mut self, scope: &TmuxScope) {
        let Some(c) = self.get_mut(scope) else {
            return;
        };
        c.view.project(c.first_seen_off_route);
        let state = c.view.clone();
        self.seq += 1;
        self.out.effects.push(Effect::PanePublished {
            seq: self.seq,
            scope: scope.clone(),
            sample: state.pane.clone(),
        });
        self.out.effects.push(Effect::Published {
            seq: self.seq,
            state,
        });
    }

    /// Restore a witnessed initial frame without issuing a read.
    pub fn register_seeded(
        &mut self,
        connection: TmuxRegistration,
        frame: &str,
        request_id: &str,
    ) -> TmuxBatch {
        let accepted = tmux_parse_observation(frame, request_id)
            .is_some_and(|o| self.register(connection, Some(o)));
        self.batch(accepted)
    }
    fn register(&mut self, reg: TmuxRegistration, seed: Option<TmuxWireObservation>) -> bool {
        let key = reg.scope.clone();
        if self.connections.contains_key(&key.connection_id) || key.connection_id.is_empty() {
            return false;
        }
        if reg.ticket > self.tickets.get(&reg.host_id).copied().unwrap_or_default() {
            return false;
        }
        match &reg.intent {
            TmuxIntent::Open { target, .. } if !tmux_valid_ref(target) => return false,
            TmuxIntent::Restore { name, socket_path }
                if !crate::tmux_wire::name(name)
                    || socket_path
                        .as_ref()
                        .is_some_and(|p| !p.starts_with('/') || !crate::tmux_wire::text(p)) =>
            {
                return false;
            }
            _ => {}
        }
        let mut c = Connection::new(reg);
        if let Some(o) = seed {
            let Some(r) = &c.reg.ready else {
                return false;
            };
            if !tmux_verified(&o, r.nonce.as_deref(), r.require_owner, c.socket.as_deref())
                || c.peer
                    .as_ref()
                    .is_some_and(|p| Some(p) != o.peer_boot_id.as_ref())
            {
                return false;
            }
            c.generation = 1;
            let binding = tmux_binding(&key, &o);
            c.observed(o, binding);
        }
        self.order.push(key.connection_id.clone());
        self.connections.insert(key.connection_id.clone(), c);
        self.publish(&key);
        true
    }
    fn route(&mut self, scope: &TmuxScope, matches: bool) -> bool {
        let Some(c) = self.get_mut(scope) else {
            return false;
        };
        c.route(matches);
        self.publish(scope);
        true
    }
    fn invalidate(&mut self, network: &str, before_epoch: Option<i64>) {
        let affected: Vec<_> = self
            .order
            .iter()
            .filter_map(|id| {
                let c = &self.connections[id];
                (c.reg.network_id.as_deref() == Some(network)
                    && before_epoch.is_none_or(|limit| c.reg.scope.network_epoch < limit))
                    .then(|| c.reg.clone())
            })
            .collect();
        for reg in affected {
            if self.is_current(&reg.host_id, reg.ticket) {
                self.issue(&reg.host_id);
            }
            let Some(c) = self.get_mut(&reg.scope) else {
                continue;
            };
            c.view.target_changed = true;
            c.view.can_open = false;
            self.publish(&reg.scope);
            if reg.ready.is_none() {
                if !self
                    .jobs
                    .values()
                    .any(|j| j.temp.as_ref() == Some(&reg.scope))
                {
                    self.out.effects.push(Effect::CloseSession {
                        scope: reg.scope.clone(),
                    });
                }
                self.end(&reg.scope, true, Problem::ConnectionEnded);
            }
        }
    }
    fn end(&mut self, scope: &TmuxScope, close: bool, problem: Problem) -> bool {
        let Some(c) = self.get_mut(scope) else {
            return false;
        };
        c.end(problem);
        self.publish(scope);
        if close {
            let c = self.get_mut(scope).unwrap();
            c.view.busy = false;
            self.publish(scope);
            self.connections.remove(&scope.connection_id);
            self.order.retain(|id| id != &scope.connection_id);
        }
        let ids: Vec<_> = self
            .jobs
            .iter()
            .filter_map(|(id, j)| {
                let affected =
                    j.step.scope == *scope || j.source == *scope || j.temp.as_ref() == Some(scope);
                let await_ack = j.claimed && matches!(j.stage, Stage::Write { .. });
                let terminate = close
                    || (j.step.scope == *scope
                        && !await_ack
                        && matches!(
                            j.stage,
                            Stage::Queued
                                | Stage::Waiting(_)
                                | Stage::Write { .. }
                                | Stage::Read(_)
                        ));
                (affected && terminate).then_some(*id)
            })
            .collect();
        for id in ids {
            if !self.skip_candidate_read(id, scope) {
                self.cancel(id);
            }
        }
        true
    }
    /// A terminal opened from another one that did not reach its server says so
    /// there as well.
    fn tell_origin(&mut self, id: &str) {
        let Some(origin) = self
            .connections
            .get(id)
            .filter(|c| c.view.problem == Some(Problem::OtherServer))
            .and_then(|c| c.origin.clone())
        else {
            return;
        };
        if let Some(c) = self.get_mut(&origin) {
            c.view.problem = Some(Problem::OtherServer);
            self.publish(&origin);
        }
    }
    fn cancel(&mut self, id: u64) {
        let Some(j) = self.jobs.remove(&id) else {
            return;
        };
        let key = &j.step.scope;
        if let Some(c) = self.get_mut(key) {
            match &j.stage {
                Stage::Read(plan) => {
                    if c.live(plan) {
                        c.view.uncertain(Problem::ProbeUnavailable, false);
                    }
                    c.view.refreshing = false;
                    self.publish(key);
                }
                Stage::Write { .. } if j.claimed && !matches!(j.phase, Phase::Track(_)) => {
                    c.view.uncertain(Problem::ResultUnknown, false);
                    self.publish(key);
                }
                _ => {}
            }
        }
        self.fail(j);
    }

    fn start(&mut self, scope: TmuxScope, action: Action, user: bool) -> bool {
        let Some(c) = self.get(&scope) else {
            return false;
        };
        let opening = matches!(action, Action::Select { .. } | Action::Create { .. });
        if opening && self.jobs.values().any(|j| j.source == scope && j.opening()) {
            return false;
        }
        let host = c.reg.host_id.clone();
        let mut ticket = c.reg.ticket;
        if opening {
            ticket = self.issue(&host);
            self.out.ticket = Some(ticket);
        }
        self.next_op += 1;
        let id = self.next_op;
        if user {
            self.out.op_id = Some(id);
        }
        let mut j = Job {
            source: scope.clone(),
            step: TmuxStep {
                scope: scope.clone(),
                op_id: id,
                step_id: 0,
            },
            action,
            phase: Phase::Single,
            stage: Stage::Queued,
            claimed: false,
            host_request: user,
            ticket,
            temp: None,
            busy: false,
        };
        if matches!(j.action, Action::Track { .. }) {
            // An independent scroll write may outlive several observations.
            // Keep the latest tracker input without blocking management.
            if let Some(old) = self
                .jobs
                .values()
                .find(|q| {
                    q.source == scope
                        && matches!(q.action, Action::Track { .. })
                        && matches!(q.stage, Stage::Queued)
                })
                .map(|q| q.step.op_id)
            {
                self.cancel(old);
            }
        }
        let c = self.get_mut(&scope).unwrap();
        let manage = matches!(
            j.action,
            Action::Rename { .. }
                | Action::Kill { .. }
                | Action::Detach { .. }
                | Action::EndCurrent { .. }
                | Action::Track { .. }
        );
        if (opening && c.view.target_changed) || (manage && c.first_seen_off_route) {
            c.view.problem = Some(Problem::TargetChanged);
            self.publish(&scope);
            self.fail(j);
            return true;
        }
        match &j.action {
            Action::Select { .. } => j.phase = Phase::Source,
            Action::Create { .. } => {
                if c.terminated || c.view.restore_missing || c.view.ended() {
                    let ssh_fallback = c.reg.ssh_fallback;
                    j.next(Stage::TempOpen);
                    self.out.effects.push(Effect::OpenTemp {
                        step: j.step.clone(),
                        columns: 80,
                        rows: 24,
                        ssh_fallback,
                    });
                } else if c.reg.ready.is_none() {
                    self.wait(j, 180 * SECOND);
                    return true;
                } else {
                    j.phase = Phase::Ready(0);
                }
            }
            Action::EndCurrent { selection, .. } => {
                if selection.expected_client.is_none() {
                    self.fail(j);
                    return true;
                }
                j.phase = Phase::CheckEnd;
            }
            Action::Refresh if c.active.is_some() || c.terminated => {
                let state = c.view.clone();
                self.finish(j, Outcome::Refreshed { state });
                return true;
            }
            _ => {}
        }
        self.save(j);
        true
    }

    fn save(&mut self, j: Job) {
        self.jobs.insert(j.step.op_id, j);
    }
    fn release(&mut self, j: &mut Job) {
        if let Some(c) = self.get_mut(&j.step.scope)
            && c.active == Some(j.step.op_id)
        {
            c.active = None;
            if j.busy {
                c.view.busy = false;
                j.busy = false;
                self.publish(&j.step.scope);
            }
        }
    }
    fn fail(&mut self, j: Job) {
        if let Some(temp) = &j.temp
            && let Some(problem) = self
                .get(temp)
                .map(|c| c.view.problem.unwrap_or(Problem::ProbeUnavailable))
            && let Some(source) = self.get_mut(&j.source)
        {
            source.view.problem = Some(problem);
            self.publish(&j.source);
        }
        let outcome = j.failure(self.get(&j.source));
        self.finish(j, outcome);
    }
    fn finish(&mut self, mut j: Job, outcome: Outcome) {
        self.release(&mut j);
        if let Some(c) = self.get_mut(&j.source)
            && c.tracking == Some(j.step.op_id)
        {
            c.tracking = None;
        }
        if let Some(scope) = j.temp.take() {
            self.out.effects.push(Effect::DisposeTemp {
                scope: scope.clone(),
            });
            self.end(&scope, true, Problem::ConnectionEnded);
        }
        if j.host_request {
            self.out.effects.push(Effect::Done {
                op_id: j.step.op_id,
                outcome,
            });
        }
    }
}

impl TmuxHub {
    pub fn deadline(&self) -> Option<u64> {
        self.jobs
            .values()
            .filter_map(|j| match j.stage {
                Stage::Waiting(at) => Some(at),
                _ => None,
            })
            .chain(self.connections.values().filter_map(|c| c.next_poll))
            .min()
    }

    pub fn tracking_step(&self, step: &TmuxStep) -> bool {
        self.jobs.get(&step.op_id).is_some_and(|job| {
            job.step == *step && !job.claimed && matches!(job.action, Action::Track { .. })
        })
    }

    pub fn source(&self, step: &TmuxStep) -> Option<&TmuxScope> {
        self.jobs
            .get(&step.op_id)
            .filter(|j| j.step == *step)
            .map(|j| &j.source)
    }
}
