// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One ordered executor per application. Only the final storage check bypasses
//! the port, under the same short, poisoning lock as the state transition.
mod api;
mod contained;
#[cfg(feature = "vt")]
mod ssh;
use crate::{
    control::{Admission, OperationId},
    port::{Closed, Port},
};
use TmuxEffect as E;
use TmuxInput as I;
use moke_domain::{TmuxBinding, TmuxIntent, TmuxScope, tmux_machine::*};
use moke_ssh::HostKeys;
pub(crate) use contained::{Contained, Published, remember};
#[cfg(feature = "vt")]
pub(crate) use ssh::Lifecycle;
use std::sync::atomic::{AtomicU64, Ordering};
use std::{
    collections::{HashMap, VecDeque},
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::watch;

const REQUESTS: usize = 64;
const BACKLOG: usize = 128;

#[derive(Clone, Debug)]
pub struct TmuxClaimRoute {
    pub target: TmuxRoute,
    pub lineage: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TmuxClaim {
    /// Whoever opens a connection for the step has to reach `server`, the one
    /// its source is on, and no other. `None` for a step that opens none.
    Claimed {
        execution: u64,
        server: Option<HostKeys>,
    },
    Rejected,
    Stale,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TmuxWrite {
    Accepted,
    Rejected,
    Stale,
}

#[derive(Clone, Debug)]
pub struct TmuxTask {
    pub id: OperationId,
    pub effect: TmuxEffect,
}
#[derive(Clone, Debug)]
pub enum TmuxResource {
    Retired {
        id: OperationId,
    },
    CheckRoute {
        scope: TmuxScope,
    },
    Handoff {
        id: OperationId,
        scope: TmuxScope,
        accepted: bool,
        columns: u32,
        rows: u32,
    },
    Release {
        scope: TmuxScope,
    },
    Finished {
        root: OperationId,
    },
}
#[derive(Clone, Debug, Default)]
pub struct TmuxDelivery {
    pub sequence: u64,
    pub views: Vec<TmuxView>,
    pub samples: Vec<u64>,
    pub tasks: Vec<TmuxTask>,
    pub resources: Vec<TmuxResource>,
}
#[derive(Clone, Debug)]
pub struct TmuxReceipt {
    pub accepted: bool,
    pub ticket: Option<u64>,
}
#[allow(clippy::large_enum_variant)]
#[derive(Clone, Debug)]
pub enum TmuxAnswer {
    Output {
        text: Option<String>,
    },
    /// Nothing ran: what answered is not the server of the session.
    OtherServer,
    /// The command did not end by itself, and nothing is known of it.
    Unfinished,
    Temporary {
        connection: TmuxRegistration,
    },
    Opened {
        connection_id: Option<String>,
    },
    Stored {
        failure: Option<TmuxRememberFailure>,
    },
    Failed,
}

#[cfg(feature = "vt")]
struct OwnedWrite {
    root: OperationId,
    approval: watch::Sender<bool>,
}

struct Pending {
    step: TmuxStep,
    task: TmuxTask,
    execution: Option<u64>,
    #[cfg(feature = "vt")]
    write: Option<OwnedWrite>,
}
struct Waiter {
    source: TmuxScope,
    job: u64,
    result: watch::Sender<Option<Arc<TmuxOutcome>>>,
}
struct Packet {
    delivery: TmuxDelivery,
    done: Vec<(u64, TmuxOutcome)>,
}
struct Link {
    scope: TmuxScope,
    #[cfg(feature = "vt")]
    native: Option<ssh::Native>,
    /// Opened only to create a session.
    temporary: bool,
    intended: bool,
    attachment: AttachmentKey,
    sample: u64,
    start: Option<OperationId>,
    mosh: bool,
    scroll: Option<bool>,
    unbound: bool,
    tracked: Option<(TmuxBinding, bool)>,
}

#[derive(Default, PartialEq, Eq)]
struct AttachmentKey {
    pane: Option<(TmuxBinding, String)>,
    target_changed: bool,
    missing_pane: bool,
}

impl Link {
    fn registered_link(connection: &TmuxRegistration, start: Option<OperationId>) -> Self {
        let intended = !matches!(connection.intent, TmuxIntent::None);
        Self {
            scope: connection.scope.clone(),
            #[cfg(feature = "vt")]
            native: None,
            temporary: start.is_some(),
            mosh: connection.uses_mosh,
            intended,
            attachment: AttachmentKey {
                missing_pane: intended,
                ..Default::default()
            },
            sample: 0,
            start,
            scroll: None,
            unbound: false,
            tracked: None,
        }
    }

    fn observe_attachment(&mut self, state: &TmuxView) {
        let pane = state
            .pane
            .as_ref()
            .filter(|p| p.binding.scope == state.scope)
            .map(|p| (p.binding.clone(), p.pane.id.clone()));
        let managed = self.intended || state.last_binding.is_some() || state.current().is_some();
        let key = AttachmentKey {
            target_changed: state.target_changed,
            missing_pane: managed && pane.is_none(),
            pane,
        };
        if self.attachment != key {
            self.attachment = key;
            self.sample += 1;
            #[cfg(feature = "vt")]
            if let Some(n) = &self.native {
                n.session.publish_pane(self.sample);
            }
        }
    }
}

pub(crate) struct Driver {
    instance: u64,
    hub: Arc<Mutex<TmuxHub>>,
    links: HashMap<String, Link>,
    next: u64,
    high: u64,
    last: u64,
    /// Where the count of the batches of this hub begins.
    base: u64,
    time: Duration,
    pending: HashMap<u64, Pending>,
    // Preserve the original validation step: the hub has already recorded
    // this scroll target and must never replay a failed remote attempt.
    deferred_tracks: VecDeque<(TmuxStep, TmuxEffect)>,
    waiters: HashMap<OperationId, Waiter>,
    out: VecDeque<Packet>,
    delivered: watch::Sender<u64>,
    // Each native read holds a receiver through its last ledger call, even
    // if its waiter retires before the task runs.
    observations: watch::Sender<()>,
    published: Published,
    lost: contained::Lost,
    /// The hub panics after so many more turns.
    #[cfg(test)]
    fault: Option<usize>,
}

impl Driver {
    fn new(instance: u64) -> Self {
        Self {
            instance,
            hub: Arc::default(),
            links: HashMap::new(),
            next: 0,
            high: 0,
            last: 0,
            base: 0,
            time: Duration::ZERO,
            pending: HashMap::new(),
            deferred_tracks: VecDeque::new(),
            waiters: HashMap::new(),
            out: VecDeque::new(),
            delivered: watch::channel(0).0,
            observations: watch::Sender::new(()),
            published: Published::default(),
            lost: contained::Lost::default(),
            #[cfg(test)]
            fault: None,
        }
    }
    pub(crate) fn front(&self) -> Option<u64> {
        self.out.front().map(|p| p.delivery.sequence)
    }
    pub(crate) fn ack(&mut self, sequence: u64) {
        let packet = self.out.pop_front().unwrap();
        assert_eq!(packet.delivery.sequence, sequence);
        self.delivered.send_replace(sequence);
        for (job, outcome) in packet.done {
            if let Some(w) = self.waiters.values().find(|w| w.job == job) {
                w.result.send_replace(Some(Arc::new(outcome)));
            }
        }
    }
    /// Only the kernel reports Ready and EOF, and runs reads and writes, for a
    /// connection it serves.
    fn served(&self, scope: &TmuxScope) -> bool {
        #[cfg(feature = "vt")]
        return self
            .links
            .get(&scope.connection_id)
            .is_some_and(|l| l.native.is_some());
        #[cfg(not(feature = "vt"))]
        {
            let _ = scope;
            false
        }
    }
    /// The server that a connection the kernel serves is on. Stays after its
    /// end, until the host has closed it.
    fn server(&self, scope: &TmuxScope) -> Option<HostKeys> {
        #[cfg(feature = "vt")]
        return self.native(scope)?.session.server();
        #[cfg(not(feature = "vt"))]
        {
            let _ = scope;
            None
        }
    }
    #[cfg(test)]
    pub(crate) fn batches(&self) -> u64 {
        self.last
    }
    fn full(&self) -> bool {
        self.out.len() >= BACKLOG || self.pending.len() >= REQUESTS
    }
    pub(crate) fn deadline(&self) -> Option<Duration> {
        if self.full() {
            return None;
        }
        if !self.deferred_tracks.is_empty() {
            return Some(self.time);
        }
        match self.hub.lock() {
            Ok(hub) => hub.deadline().map(Duration::from_nanos),
            // Its next turn finds out, so that comes at once.
            Err(_) => Some(Duration::ZERO),
        }
    }
    pub(crate) fn advance(&mut self, now: Duration) {
        self.time = now;
        if self.deadline().is_some_and(|at| at <= now) {
            self.tick()
        }
    }
    fn tick(&mut self) {
        let now_ns = self.time.as_nanos().min(u64::MAX as u128) as u64;
        self.input(I::Tick { now_ns });
    }
    fn input(&mut self, input: I) -> TmuxReceipt {
        #[cfg(test)]
        self.trip();
        let mut hub = self.hub.lock().unwrap();
        let b = hub.dispatch(input);
        drop(hub);
        let reply = TmuxReceipt {
            accepted: b.accepted,
            ticket: b.ticket,
        };
        self.deliver(b);
        reply
    }

    #[cfg(test)]
    fn trip(&mut self) {
        if let Some(turns) = &mut self.fault {
            let left = turns.checked_sub(1);
            *turns = left.unwrap_or_else(|| {
                let _hub = self.hub.lock();
                panic!("injected failure")
            });
        }
    }

    fn register(&mut self, connection: TmuxRegistration) -> TmuxReceipt {
        let id = connection.scope.connection_id.clone();
        let link = Link::registered_link(&connection, None);
        let r = self.input(I::Register { connection });
        if r.accepted {
            self.links.insert(id, link);
        }
        r
    }
    fn submit(&mut self, id: OperationId, scope: TmuxScope, action: TmuxAction) -> Admission {
        if id.instance != self.instance || id.serial == 0 {
            return Admission::Invalid;
        }
        if self.waiters.contains_key(&id) {
            return Admission::Duplicate;
        }
        if id.serial <= self.high {
            return Admission::Retired;
        }
        if self.waiters.len() >= REQUESTS || self.full() {
            return Admission::Busy;
        }
        self.tick();
        let b = self.hub.lock().unwrap().dispatch(I::Request {
            scope: scope.clone(),
            action,
        });
        if let Some(job) = b.op_id {
            self.high = id.serial;
            self.waiters.insert(
                id,
                Waiter {
                    job,
                    source: scope,
                    result: watch::channel(None).0,
                },
            );
        }
        let accepted = b.op_id.is_some();
        self.deliver(b);
        if accepted {
            Admission::Accepted
        } else {
            Admission::Invalid
        }
    }

    fn follow(&mut self, view: &TmuxView) -> Option<I> {
        let link = self.links.get_mut(&view.scope.connection_id)?;
        let key = view
            .current()
            .filter(|_| view.verified().is_some())
            .cloned()
            .zip(link.scroll);
        if link.tracked == key {
            return None;
        }
        link.tracked = key.clone();
        key.map(|(_, enabled)| I::Request {
            scope: view.scope.clone(),
            action: TmuxAction::Track { enabled },
        })
    }
    fn queue(&mut self, delivery: &mut TmuxDelivery, step: TmuxStep, effect: TmuxEffect) {
        self.next += 1;
        let id = OperationId {
            instance: self.instance,
            serial: self.next,
        };
        let task = TmuxTask { id, effect };
        self.pending.insert(
            id.serial,
            Pending {
                step,
                task: task.clone(),
                execution: None,
                #[cfg(feature = "vt")]
                write: None,
            },
        );
        // Every connection the kernel serves is observed by the kernel.
        #[cfg(feature = "vt")]
        if let E::Observe {
            ref step, ref plan, ..
        } = task.effect
            && let Some(n) = self.native(&step.scope)
        {
            n.observe(
                id,
                step.scope.clone(),
                plan.clone(),
                self.observations.subscribe(),
            );
            return;
        }
        delivery.tasks.push(task);
    }

    fn deliver(&mut self, b: TmuxBatch) {
        assert_eq!(self.last + 1, self.base + b.batch_seq);
        self.last += 1;
        let mut delivery = TmuxDelivery {
            sequence: self.last,
            ..Default::default()
        };
        let mut done = Vec::new();
        let mut follow = Vec::new();
        for effect in b.effects {
            match effect {
                E::Published { state, .. } => {
                    // The pane sample is part of the same immutable view. Hosts
                    // consume the full pane pass before publishing any view.
                    if let Some(input) = self.follow(&state) {
                        follow.push(input)
                    }
                    let mut sample = 0;
                    if let Some(link) = self.links.get_mut(&state.scope.connection_id) {
                        let unbound = state.snapshot.is_some()
                            && (state.current().is_none() || state.verified().is_none());
                        if unbound
                            && !link.unbound
                            && !state.target_changed
                            && link.scroll.is_some()
                        {
                            delivery.resources.push(TmuxResource::CheckRoute {
                                scope: state.scope.clone(),
                            });
                        }
                        link.unbound = unbound;
                        link.observe_attachment(&state);
                        sample = link.sample;
                    }
                    delivery.samples.push(sample);
                    delivery.views.push(state);
                }
                E::Done { op_id, outcome } => {
                    if matches!(outcome, TmuxOutcome::Tracked { .. }) {
                        self.deferred_tracks.retain(|(step, _)| step.op_id != op_id);
                    }
                    if self.waiters.values().any(|w| w.job == op_id) {
                        done.push((op_id, outcome))
                    }
                }
                E::CloseSession { scope } | E::DisposeTemp { scope } => {
                    self.links.remove(&scope.connection_id);
                    delivery.resources.push(TmuxResource::Release { scope });
                }
                E::PanePublished { .. }
                | E::Validated { .. }
                | E::Broadcast { .. }
                | E::Schedule { .. } => {}
                effect => {
                    let step = match &effect {
                        E::Observe { step, .. }
                        | E::Operate { step, .. }
                        | E::Reuse { step, .. }
                        | E::OpenTemp { step, .. }
                        | E::OpenSession { step, .. } => step,
                        E::RememberPrepare { evidence } => &evidence.step,
                        _ => unreachable!(),
                    }
                    .clone();
                    if self.pending.len() >= REQUESTS {
                        let hub = self.hub.lock().unwrap();
                        if hub.tracking_step(&step) {
                            self.deferred_tracks.push_back((step, effect));
                        } else if let Some(source) = hub.source(&step).cloned() {
                            follow.push(I::Cancelled {
                                scope: source,
                                op_id: step.op_id,
                                waiter_only: false,
                            });
                        }
                        continue;
                    }
                    self.queue(&mut delivery, step, effect);
                }
            }
        }
        // A continuation of the operation that freed a slot takes priority.
        while !self.full()
            && let Some((step, effect)) = self.deferred_tracks.pop_front()
        {
            if self.hub.lock().unwrap().tracking_step(&step) {
                self.queue(&mut delivery, step, effect);
            }
        }
        if !delivery.views.is_empty()
            || !delivery.tasks.is_empty()
            || !delivery.resources.is_empty()
            || !done.is_empty()
        {
            self.out.push_back(Packet { delivery, done });
        }
        for i in follow {
            self.input(i);
        }
    }
    fn resource(&mut self, event: TmuxResource) {
        self.append(|d| d.resources.push(event));
    }
    /// Adds to what the latest batch delivers.
    fn append(&mut self, add: impl FnOnce(&mut TmuxDelivery)) {
        let sequence = self.last;
        if self.out.back().is_none_or(|p| p.delivery.sequence != sequence) {
            self.out.push_back(Packet {
                delivery: TmuxDelivery {
                    sequence,
                    ..Default::default()
                },
                done: vec![],
            });
        }
        add(&mut self.out.back_mut().unwrap().delivery);
    }
    fn start_temp(&mut self, id: OperationId, scope: &TmuxScope) -> bool {
        if self.hub.lock().unwrap().assigned(scope).is_none() {
            return false;
        }
        let Some(link) = self.links.get_mut(&scope.connection_id) else {
            return false;
        };
        if link.start != Some(id) {
            return false;
        }
        link.start = None;
        true
    }
    fn lookup(&self, id: OperationId) -> Option<&Pending> {
        self.pending.get(&id.serial).filter(|p| p.task.id == id)
    }
    // The final comparison runs on the ledger, after any preparation and
    // before changing the job. A stale attempt leaves the step claimable.
    fn claim(
        &mut self,
        id: OperationId,
        route: Option<TmuxClaimRoute>,
        lineage: &AtomicU64,
        server: Option<HostKeys>,
    ) -> TmuxClaim {
        if route
            .as_ref()
            .is_some_and(|v| v.lineage != lineage.load(Ordering::SeqCst))
        {
            return TmuxClaim::Stale;
        }
        match self.claim_current(id, route.map(|v| v.target)) {
            Some(execution) => TmuxClaim::Claimed { execution, server },
            None => TmuxClaim::Rejected,
        }
    }

    fn claim_current(&mut self, id: OperationId, route: Option<TmuxRoute>) -> Option<u64> {
        self.tick();
        let pending = self.lookup(id)?;
        if pending.execution.is_some() {
            return None;
        }
        let step = pending.step.clone();
        let reuse = matches!(pending.task.effect, E::Reuse { .. });
        let remember = matches!(pending.task.effect, E::RememberPrepare { .. });
        let accepted = if remember {
            self.hub.lock().unwrap().source(&step).is_some()
        } else {
            self.input(I::Claim { step, route }).accepted
        };
        if !accepted || reuse {
            self.pending.remove(&id.serial);
        }
        if !accepted {
            return None;
        }
        self.next += 1;
        if !reuse {
            self.pending.get_mut(&id.serial).unwrap().execution = Some(self.next);
        }
        Some(self.next)
    }

    fn answer(
        &mut self,
        id: OperationId,
        execution: Option<u64>,
        answer: TmuxAnswer,
        prepared: Option<TmuxPrepared>,
    ) -> bool {
        self.tick();
        let Some(p) = self.lookup(id) else {
            self.late(id, answer.temporary());
            return false;
        };
        if p.execution != execution
            || (execution.is_none() && !matches!(answer, TmuxAnswer::Failed))
        {
            return false;
        }
        let step = p.step.clone();
        let input = match (&p.task.effect, answer) {
            (E::OpenTemp { columns, rows, .. }, TmuxAnswer::Temporary { connection }) => {
                let (columns, rows) = (*columns, *rows);
                self.pending.remove(&id.serial);
                let scope = connection.scope.clone();
                let link = Link::registered_link(&connection, Some(id));
                let accepted = self
                    .input(I::TempOpened {
                        step,
                        connection: Some(connection),
                    })
                    .accepted;
                if accepted {
                    self.links.insert(scope.connection_id.clone(), link);
                }
                self.resource(TmuxResource::Handoff {
                    id,
                    scope,
                    accepted,
                    columns,
                    rows,
                });
                return accepted;
            }
            (E::OpenSession { .. }, TmuxAnswer::Opened { connection_id }) => I::Opened {
                step,
                connection_id,
            },
            (E::RememberPrepare { .. }, TmuxAnswer::Stored { failure }) => {
                I::Remembered { step, failure }
            }
            (
                E::Observe { .. } | E::Operate { .. },
                TmuxAnswer::Output { .. }
                | TmuxAnswer::OtherServer
                | TmuxAnswer::Unfinished
                | TmuxAnswer::Failed,
            ) if execution.is_some() => {
                let _pending = self.pending.remove(&id.serial).unwrap();
                #[cfg(test)]
                self.trip();
                let accepted = prepared.is_some_and(|mut reply| {
                    let batch = self.hub.lock().unwrap().apply(&mut reply);
                    let accepted = batch.accepted;
                    self.deliver(batch);
                    accepted
                });
                // Retire the authentication owner in this same turn, even if
                // Close already revoked the decoder and the business result.
                #[cfg(feature = "vt")]
                if let Some(write) = _pending.write {
                    self.resource(TmuxResource::Finished { root: write.root });
                }
                return accepted;
            }
            (_, TmuxAnswer::Failed) => {
                self.pending.remove(&id.serial);
                let Some(scope) = self.hub.lock().unwrap().source(&step).cloned() else {
                    return false;
                };
                I::Cancelled {
                    scope,
                    op_id: step.op_id,
                    waiter_only: false,
                }
            }
            _ => return false,
        };
        self.pending.remove(&id.serial);
        self.input(input).accepted
    }
}

#[cfg(test)]
mod traces {
    include!("../../../moke-domain/tests/support/traces.rs");

    #[test]
    fn stale_reuse_does_not_transfer_the_ticket() {
        let trace = include_str!("../../../moke-domain/tests/fixtures/tmux-traces/07-choice.jsonl");
        let mut replay = Replay::default();
        replay.send(I::Tick { now_ns: 10 });
        for line in trace.lines().take(30) {
            replay.line(&serde_json::from_str(line).unwrap());
        }
        let effect = replay.pop();
        let E::Reuse { ref step, .. } = effect else {
            panic!("expected reuse")
        };
        let candidate = step.scope.clone();
        let mut driver = replay.audit.0.unwrap();
        driver.hub = super::Arc::new(super::Mutex::new(replay.hub));
        let mut delivery = super::TmuxDelivery::default();
        driver.queue(&mut delivery, step.clone(), effect);
        let id = delivery.tasks[0].id;
        let checked = super::TmuxClaimRoute {
            target: TmuxRoute {
                stamp: "route".into(),
                epoch: 4,
            },
            lineage: 1,
        };
        let current = super::AtomicU64::new(2);
        assert_eq!(
            driver.claim(id, Some(checked), &current, None),
            super::TmuxClaim::Stale
        );
        assert_eq!(driver.hub.lock().unwrap().assigned(&candidate), Some(0));
        assert!(driver.lookup(id).unwrap().execution.is_none());
        assert!(driver.answer(id, None, super::TmuxAnswer::Failed, None));
        assert!(driver.pending.is_empty());
    }

    #[derive(Default)]
    struct BatchAudit(Option<super::Driver>);
    impl BatchAudit {
        fn batch(&mut self, b: &TmuxBatch) {
            let t = self.0.get_or_insert_with(|| super::Driver::new(1));
            let mut results = Vec::new();
            for effect in &b.effects {
                if let E::Done { op_id, .. } = effect {
                    let id = super::OperationId {
                        instance: 1,
                        serial: *op_id,
                    };
                    let (tx, rx) = tokio::sync::watch::channel(None);
                    t.waiters.insert(
                        id,
                        super::Waiter {
                            source: TmuxScope {
                                connection_id: "s".into(),
                                target_stamp: "t".into(),
                                network_epoch: 0,
                            },
                            job: *op_id,
                            result: tx,
                        },
                    );
                    results.push((id, rx));
                }
            }
            t.deliver(TmuxBatch {
                batch_seq: b.batch_seq,
                effects: b.effects.clone(),
                ..Default::default()
            });
            let views = b
                .effects
                .iter()
                .filter(|e| matches!(e, E::Published { .. }))
                .count();
            let counts = |effects: Vec<&E>| {
                (
                    effects
                        .iter()
                        .filter(|e| matches!(e, E::Observe { .. }))
                        .count(),
                    effects
                        .iter()
                        .filter(|e| matches!(e, E::Operate { .. }))
                        .count(),
                )
            };
            let expected = counts(b.effects.iter().collect());
            if let Some(p) = t.out.front() {
                assert_eq!(p.delivery.views.len(), views);
                assert_eq!(
                    counts(p.delivery.tasks.iter().map(|a| &a.effect).collect()),
                    expected
                );
                for task in &p.delivery.tasks {
                    assert!(t.pending.remove(&task.id.serial).is_some());
                }
                assert!(results.iter().all(|(_, rx)| rx.borrow().is_none()));
                t.ack(b.batch_seq);
            } else {
                assert_eq!((views, expected), (0, (0, 0)));
            }
            for (id, rx) in results {
                assert!(rx.borrow().is_some());
                t.waiters.remove(&id);
            }
        }
        fn finish(&self) {
            let t = self.0.as_ref().unwrap();
            assert!(t.out.is_empty() && t.waiters.is_empty() && t.pending.is_empty());
        }
    }
}

#[cfg(test)]
mod tests;
