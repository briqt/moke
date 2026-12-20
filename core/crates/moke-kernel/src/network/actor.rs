// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The executor of one network. It owns the network's state machine, its
//! instances and its responsibility records, and applies every transition
//! in one synchronous step: nothing awaits between a decision and the call
//! it sends. Waiting operations retain a permit. Shared facts are read
//! at the start of each step, independently of receipt order.

use super::bridge::{NetAnswer, NetCall, NetReply, Secret, Settle, Settled};
use super::due::{Gates, Holder, Lease, RelayLease, Work};
use super::login::{LoginOp, LoginRun};
use super::retire::RetireRun;
use super::{Config, Grant, Live, Retired, Runtime, Setup};
use crate::clock::{Deadline, ResumeFacts, Wake};
use crate::control::OperationId;
use moke_domain::network::codes::{NetCode, NetError};
use moke_domain::network::due::{self, Channel, Event, Kind, Record, Settlement, Stage, Verdict};
use moke_domain::network::machine::{
    self, Candidate, Check, Gate, IDLE_STOP, Machine, NetKind, NodeState, NodeStatus, Phase,
    READY_BUDGET, Ready, Sample, Start, Stop,
};
use moke_domain::network::names::default_device_name;
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, atomic::Ordering};
use std::time::Duration;
use tokio::sync::{mpsc, oneshot, watch};

/// Queued operations per network; a full mailbox answers BUSY.
pub(crate) const MAILBOX: usize = 32;

pub(crate) enum Op {
    Use(UseOp),
    #[cfg(test)]
    Probe(oneshot::Sender<usize>),
    Login(LoginOp),
    DialError {
        work: Arc<Work>,
        username: String,
        generation: u64,
        reply: oneshot::Sender<Option<NetError>>,
    },
    StartRelay {
        work: Arc<Work>,
        due: u64,
        port: u16,
        key: Secret,
        reply: oneshot::Sender<Result<(), NetCode>>,
    },
}

#[derive(Clone, Debug)]
pub(crate) enum Use {
    Dial { file_root: Option<u64> },
    Relay { target: String },
    Resolve { target: String },
    Peers,
}

pub(crate) struct UseOp {
    pub work: Arc<Work>,
    pub op: u64,
    pub what: Use,
    pub grant: Grant,
    pub config: Config,
    pub holder: Option<Holder>,
    pub reply: mpsc::UnboundedSender<UseReply>,
}

pub(crate) enum UseReply {
    /// Nothing was opened: review the route and submit again.
    Stale,
    /// The start found no room: reclaim idle instances and submit once more.
    Limit,
    /// Opened but not delivered: review the route and report the round.
    Review {
        round: u8,
    },
    Failed(NetCode),
    Dial(Lease),
    Relay(RelayLease),
    Text(String),
}

/// A single inbox for operations and ownership changes. Only operations
/// consume admission permits.
pub(crate) enum Now {
    Operation(Box<Op>),
    Granted(u64),
    Overflow,
    Retire {
        _slot: tokio::sync::OwnedSemaphorePermit,
        config: Option<Config>,
        epoch: u64,
        local_only: bool,
        reply: oneshot::Sender<Retired>,
    },
    LoginEnd,
    LoginReviewed {
        attempt: u64,
        fresh: Result<u64, NetCode>,
    },
    Fence,
    Left {
        op: u64,
    },
    Reviewed {
        op: u64,
        round: u8,
        grant: Grant,
    },
    Lease {
        due: u64,
        consume: bool,
    },
    Seal {
        root: OperationId,
    },
    Tick,
    Resume {
        round: u64,
    },
    Reclaim {
        _slot: tokio::sync::OwnedSemaphorePermit,
        reply: oneshot::Sender<()>,
    },
    Refresh {
        _slot: tokio::sync::OwnedSemaphorePermit,
        config: Option<Config>,
        reply: oneshot::Sender<Live>,
    },
    PathChanged,
    Finish {
        reply: oneshot::Sender<bool>,
    },
    /// An earlier process left a retirement marker for this network.
    Startup(oneshot::Sender<()>),
}

#[derive(Clone)]
pub(crate) struct ActorRef {
    pub(super) gates: Arc<Gates>,

    pub slots: Arc<tokio::sync::Semaphore>,
    overflow: Overflow,
    pub control_slots: Arc<tokio::sync::Semaphore>,
    pub now: mpsc::UnboundedSender<Now>,
    pub live: watch::Receiver<Live>,
}

impl Op {
    fn work(&self) -> &Work {
        match self {
            Self::DialError { work, .. } | Self::StartRelay { work, .. } => work,
            _ => unreachable!(),
        }
    }
    fn refuse(self, code: NetCode) {
        if let Self::StartRelay { reply, .. } = self {
            let _ = reply.send(Err(code));
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Access {
    Use,
    Delivery,
    Login,
}

struct Revocation {
    config: Option<Config>,
    epoch: u64,
    local_only: bool,
}
type Overflow = Arc<std::sync::Mutex<Option<Revocation>>>;

impl ActorRef {
    // Admission of another waiter can fail, but a revocation must stick.
    pub(super) fn overflow(&self, config: Option<Config>, epoch: u64, local_only: bool) {
        let mut pending = self.overflow.lock().unwrap();
        if let Some(r) = pending.as_mut() {
            r.local_only &= local_only;
            if epoch >= r.epoch {
                r.epoch = epoch;
                if config.is_some() {
                    r.config = config;
                }
            }
        } else {
            *pending = Some(Revocation {
                config,
                epoch,
                local_only,
            });
            let _ = self.now.send(Now::Overflow);
        }
    }

    pub(super) fn post(&self, op: Op) -> Result<(), ()> {
        self.now.send(Now::Operation(Box::new(op))).map_err(|_| ())
    }
}

/// The table knows only the reservation number. Everything needed to
/// resume a decision stays on this executor.
enum Intent {
    Use(u64),
    Login(u64),
    Borrow(Box<Op>),
    Background(u64, NetCall),
}

/// What a record's resource is, once known.
#[derive(Clone, Debug)]
pub(super) enum Resource {
    None,
    Ticket {
        host: String,
        port: u16,
        username: String,
        password: Secret,
    },
    Relay {
        id: String,
        port: u16,
    },
}

/// What a record's call is for.
pub(super) enum Purpose {
    Start {
        instance: String,
        retried: bool,
    },
    Stop {
        instance: String,
    },
    Logout {
        instance: String,
    },
    /// `Status` for a tailnet, `Leases` for a proxy.
    Sample {
        instance: String,
        birth: u64,
        generation: u64,
        round: u64,
        ticket: Option<u64>,
    },
    Use {
        op: u64,
    },
    LoginUrl,
    MarkerRead {
        generation: u64,
        control: String,
    },
    MarkerWrite {
        generation: u64,
    },
    Retire(super::retire::Call),
    DialError {
        generation: u64,
        reply: Option<Borrowed<Option<NetError>>>,
    },
    StartRelay {
        generation: u64,
        reply: Option<Borrowed<Result<(), NetCode>>>,
    },
    Evicted(u64),
}

pub(super) struct Borrowed<T> {
    work: Arc<Work>,
    reply: oneshot::Sender<T>,
}

pub(super) struct Rec {
    pub r: Record,
    pub purpose: Purpose,
    /// The generation of the network when the record was made.
    pub generation: u64,
    pub holder: Option<OperationId>,
    pub resource: Resource,
}

/// A use waiting for its instance, its call or its review.
pub(super) struct Pending {
    pub work: Arc<Work>,
    pub what: Use,
    pub grant: Grant,
    pub config: Config,
    pub holder: Option<Holder>,
    pub reply: mpsc::UnboundedSender<UseReply>,
    /// Recorded when the operation's turn came.
    pub generation: u64,
    pub instance: Option<String>,
    pub due: Option<u64>,
    ready_until: Option<Duration>,
    ready: bool,
    birth: Option<u64>,
    retried: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub(super) enum Timer {
    DrainDeadline,
    ReadyDeadline,
    LoginDeadline,
    Poll,
    Resend(u64),
    Retire,
    Evicted,
    Login,
}

/// Readiness polling of the tailnet instance.
pub(super) struct ReadyPoll {
    pub since: Duration,
}

#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash)]
pub(super) struct Claim {
    pub birth: u64,
    pub due: u64,
}

struct RoundRun {
    round: u64,
    pending: HashMap<u64, u64>,
    ok: bool,
}

pub(crate) struct Actor {
    pub(super) id: String,
    pub(super) rt: Arc<Runtime>,
    pub(super) m: Machine,
    pub(super) settle: mpsc::UnboundedSender<Settled>,
    pub(super) to_self: mpsc::UnboundedSender<Now>,
    overflow: Overflow,
    pending: std::collections::BTreeMap<u64, Intent>,
    slot: Option<Channel>,
    pub(super) births: HashMap<String, u64>,
    pub(super) gates: Arc<Gates>,
    slots: Arc<tokio::sync::Semaphore>,
    pub(super) records: HashMap<u64, Rec>,
    pub(super) uses: HashMap<u64, Pending>,
    /// Uses waiting for their instance to start or become ready.
    pub(super) waiting: Vec<u64>,
    /// The sample call in flight per instance.
    pub(super) sampling: HashMap<String, Claim>,
    pub(super) ready: Option<ReadyPoll>,
    pub(super) retire: RetireRun,
    pub(super) login: Option<LoginRun>,
    pub(super) parked: Option<LoginOp>,
    /// The latest stored record an operation brought.
    pub(super) config: Option<Config>,
    pub(super) timers: Vec<(Duration, Timer)>,
    pub(super) live: watch::Sender<Live>,
    round: Option<RoundRun>,
    /// Reclaims waiting for a sample or a stop.
    reclaims: Vec<oneshot::Sender<()>>,
    reclaim_stop: Option<Claim>,
    reclaim_sample: Option<Claim>,
    refreshes: Vec<oneshot::Sender<Live>>,
    refresh_calls: HashSet<Claim>,
    pub(super) state: Option<NodeState>,
    pub(super) evict: Option<(u64, u32)>,
}

pub(crate) fn spawn(rt: Arc<Runtime>, id: String) -> (ActorRef, tokio::task::JoinHandle<()>) {
    let (actor, reference, inbox) = build(rt, id);
    let task = actor.rt.handle.clone().spawn(actor.run(inbox));
    (reference, task)
}

pub(super) struct Inbox {
    pub now: mpsc::UnboundedReceiver<Now>,
    pub settle: mpsc::UnboundedReceiver<Settled>,
}

pub(super) fn build(rt: Arc<Runtime>, id: String) -> (Actor, ActorRef, Inbox) {
    let (now_tx, now) = mpsc::unbounded_channel();
    let (settle_tx, settle) = mpsc::unbounded_channel();
    let (live, live_rx) = watch::channel(Live::new(&id));

    let slots = Arc::new(tokio::sync::Semaphore::new(MAILBOX));
    let gates = Arc::new(Gates::default());
    let overflow = Arc::default();
    let actor = Actor {
        overflow: Arc::clone(&overflow),
        gates: gates.clone(),
        slots: slots.clone(),
        id,
        m: Machine::new(NetKind::Tailnet),
        rt,
        settle: settle_tx,
        to_self: now_tx.clone(),
        pending: Default::default(),
        slot: None,
        births: HashMap::new(),
        records: HashMap::new(),
        uses: HashMap::new(),
        waiting: Vec::new(),
        sampling: HashMap::new(),
        ready: None,
        retire: RetireRun::default(),
        login: None,
        parked: None,
        config: None,
        timers: Vec::new(),
        live,
        round: None,
        reclaims: Vec::new(),
        reclaim_stop: None,
        reclaim_sample: None,
        refreshes: Vec::new(),
        refresh_calls: HashSet::new(),
        state: None,
        evict: None,
    };
    (
        actor,
        ActorRef {
            overflow,
            control_slots: Arc::new(tokio::sync::Semaphore::new(MAILBOX)),
            gates,

            slots,
            now: now_tx,
            live: live_rx,
        },
        Inbox { now, settle },
    )
}

impl Actor {
    async fn run(mut self, inbox: Inbox) {
        let Inbox {
            mut now,
            mut settle,
        } = inbox;
        loop {
            self.publish();
            let next = self.timers.iter().map(|(t, _)| *t).min();
            let now_at = self.runnable();
            let timer = async move {
                match next {
                    Some(at) => tokio::time::sleep(at.saturating_sub(now_at)).await,
                    None => std::future::pending().await,
                }
            };
            tokio::select! {
                biased;
                Some(msg) = settle.recv() => self.receive(Ok(msg)),
                Some(event) = now.recv() => self.receive(Err(event)),
                _ = timer => self.fire_due(),
            }
        }
    }

    pub(super) fn receive(&mut self, event: Result<Settled, Now>) {
        self.fire_due();
        match event {
            Ok(msg) => self.on_settle(msg),
            Err(now) => self.on_now(now),
        }
        self.release_slot();
    }

    pub(super) fn fire_due(&mut self) {
        self.m.fence = self.gates.fences.load(Ordering::SeqCst);
        let ended = self.gates.ended.load(Ordering::SeqCst);
        if ended > self.m.login_floor {
            self.login_end_event(ended);
        }
        self.check_login_owner();
        self.on_timers();
    }

    // ---- clock and facts

    pub(super) fn elapsed(&self) -> Duration {
        self.rt.sample().elapsed
    }

    pub(super) fn runnable(&self) -> Duration {
        self.rt.sample().runnable
    }

    pub(super) fn unix_now() -> i64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64)
    }

    pub(super) fn after(&mut self, delay: Duration, timer: Timer) {
        self.timers.retain(|(_, t)| *t != timer);
        self.timers.push((self.runnable() + delay, timer));
    }

    fn publish(&mut self) {
        let leases = self.m.instances.iter().filter_map(|i| i.leases).sum();
        let live = Live {
            network: self.id.clone(),
            running: self.m.instances.iter().any(|i| i.phase == Phase::Running),
            marker: self.m.marker,
            expired: self.m.expired,
            leases,
            state: self.state,
            fault: self.m.fault,
            retiring: self.m.retire.is_some(),
            completed: self.m.completed.clone(),
        };
        self.live.send_if_modified(|old| {
            let changed = *old != live;
            *old = live;
            changed
        });
    }

    /// Nothing here: the network may change its kind.
    fn empty(&self) -> bool {
        self.m.instances.is_empty()
            && self.m.retire.is_none()
            && self.records.is_empty()
            && !self.m.fault
            && self.m.hold.is_none()
    }

    fn adopt(&mut self, config: &Config) -> bool {
        if self.m.kind != config.kind() {
            if !self.empty() {
                return false;
            }
            self.m.kind = config.kind();
        }
        self.config = Some(config.clone());
        true
    }

    // ---- records

    pub(super) fn open(
        &mut self,
        kind: Kind,
        purpose: Purpose,
        holder: Option<OperationId>,
        resource: Resource,
    ) -> u64 {
        let due = self.rt.next_due();
        self.open_as(due, kind, purpose, holder, resource);
        due
    }

    pub(super) fn open_as(
        &mut self,
        due: u64,
        kind: Kind,
        purpose: Purpose,
        holder: Option<OperationId>,
        resource: Resource,
    ) {
        self.records.insert(
            due,
            Rec {
                r: Record::open(kind),
                purpose,
                generation: self.m.generation,
                holder,
                resource,
            },
        );
    }

    fn reserve(&mut self, channel: Channel, intent: Intent) -> bool {
        if self.slot == Some(channel) {
            return true;
        }
        self.release_slot();
        let id = self.rt.next_due();
        if self
            .rt
            .table
            .lock()
            .unwrap()
            .request(channel, id, &self.to_self)
        {
            self.slot = Some(channel);
            return true;
        }
        self.pending.insert(id, intent);
        false
    }

    #[cfg(test)]
    pub(super) fn audit(&self) {
        assert!(self.slot.is_none());
        assert!(self.uses.len() <= MAILBOX);
        for intent in self.pending.values() {
            match intent {
                Intent::Use(op) => assert!(self.uses.contains_key(op)),
                Intent::Login(_) => assert!(self.login.is_some()),
                Intent::Background(due, _) => assert!(self.records.contains_key(due)),
                Intent::Borrow(_) => {}
            }
        }
        assert!(
            self.pending
                .values()
                .filter(|i| !matches!(i, Intent::Background(..)))
                .count()
                <= MAILBOX
        );
        for channel in [Channel::Normal, Channel::Release, Channel::File] {
            assert!(
                self.pending
                    .values()
                    .filter(|i| matches!(i,Intent::Background(_,call) if call.channel()==channel))
                    .count()
                    <= MAILBOX
            );
        }
        assert_eq!(self.m.instances.len(), self.births.len());
        for (name, c) in &self.sampling {
            assert_eq!(self.births.get(name), Some(&c.birth));
            assert!(self.records.contains_key(&c.due));
        }
        if let Some(c) = self.reclaim_sample {
            assert!(self.sampling.values().any(|s| *s == c));
        }
        if let Some(r) = &self.round {
            for (&birth, &due) in &r.pending {
                assert!(self.sampling.values().any(|s| *s == Claim { birth, due }));
            }
        }
        for c in &self.refresh_calls {
            assert!(self.records.contains_key(&c.due));
        }
        assert!(self.refreshes.len() <= MAILBOX && self.reclaims.len() <= MAILBOX);
    }

    #[cfg(test)]
    pub(super) fn drained(&self) -> bool {
        self.records.is_empty()
            && self.pending.is_empty()
            && self.waiting.is_empty()
            && self.uses.is_empty()
            && self.login.is_none()
            && self.parked.is_none()
            && self.reclaims.is_empty()
            && self.refreshes.is_empty()
            && self.retire.waiters.is_empty()
            && self.round.is_none()
            && (self.m.retire.is_none() || self.m.fault)
    }

    fn release_slot(&mut self) {
        if let Some(channel) = self.slot.take() {
            self.rt.table.lock().unwrap().give(channel);
        }
    }

    pub(super) fn withdraw(&mut self, op: u64) {
        let Some(id) = self.pending.iter().find_map(|(&id, i)| match i {
            Intent::Use(o) | Intent::Login(o) if *o == op => Some(id),
            Intent::Borrow(b) if b.work().id == op => Some(id),
            _ => None,
        }) else {
            return;
        };
        self.pending.remove(&id);
        self.rt.table.lock().unwrap().withdraw(id);
    }

    pub(super) fn login_slot(&mut self, channel: Channel, op: u64) -> bool {
        if self
            .pending
            .values()
            .any(|i| matches!(i,Intent::Login(id) if *id==op))
        {
            return false;
        }
        self.reserve(channel, Intent::Login(op))
    }

    pub(super) fn recheck_pending(&mut self) {
        let reservations: Vec<_> = self
            .pending
            .iter()
            .filter_map(|(&id, i)| (!matches!(i, Intent::Background(..))).then_some(id))
            .collect();
        for id in reservations {
            let Some(intent) = self.pending.remove(&id) else {
                continue;
            };
            self.rt.table.lock().unwrap().withdraw(id);
            self.resume_intent(intent);
            self.release_slot();
        }
    }

    fn granted(&mut self, id: u64) {
        self.slot = self.rt.table.lock().unwrap().claim(id);
        let Some(intent) = self.pending.remove(&id) else {
            return;
        };
        self.resume_intent(intent);
    }
    fn resume_intent(&mut self, intent: Intent) {
        match intent {
            Intent::Use(op) => self.advance_use(op),
            Intent::Login(op) => self.resume_login(op),
            Intent::Borrow(op) => self.on_op(*op),
            Intent::Background(due, call) => {
                let needed = self
                    .records
                    .get(&due)
                    .is_some_and(|rec| match &rec.purpose {
                        Purpose::Sample { instance, .. } => {
                            self.sampling.get(instance).is_some_and(|c| c.due == due)
                        }
                        Purpose::MarkerRead { generation, .. }
                        | Purpose::MarkerWrite { generation } => {
                            *generation == self.m.generation && self.m.retire.is_none()
                        }
                        Purpose::Stop { instance } => {
                            self.m
                                .instance(instance)
                                .is_some_and(|i| i.phase == Phase::Stopping)
                                && self.m.retire.is_none_or(|r| {
                                    r.stage == moke_domain::network::retire::Stage::Stop
                                })
                        }
                        Purpose::Evicted(epoch) => self.evict.is_some_and(|(e, _)| e == *epoch),
                        _ => true,
                    });
                if needed {
                    self.submit(due, call)
                } else {
                    self.reject(due)
                }
            }
        }
    }

    fn reject(&self, due: u64) {
        let _ = self.settle.send(Settled {
            due,
            serial: 0,
            settle: Settle::Refused,
        });
    }

    fn submit(&mut self, due: u64, call: NetCall) {
        assert_eq!(self.slot.take(), Some(call.channel()));
        self.rt.table.lock().unwrap().register(due, &call);
        if self
            .rt
            .bridge
            .submit(due, call, self.settle.clone())
            .is_err()
        {
            self.reject(due)
        }
    }

    fn background(&mut self, due: u64, call: NetCall) {
        let channel = call.channel();
        let id = self.rt.next_due();
        if self
            .rt
            .table
            .lock()
            .unwrap()
            .request(channel, id, &self.to_self)
        {
            let saved = self.slot.replace(channel);
            self.submit(due, call);
            self.slot = saved;
        } else if self
            .pending
            .values()
            .filter(|i| matches!(i,Intent::Background(_,c) if c.channel()==channel))
            .count()
            >= MAILBOX
        {
            self.rt.table.lock().unwrap().withdraw(id);
            self.reject(due);
        } else {
            self.pending.insert(id, Intent::Background(due, call));
        }
    }

    pub(super) fn call(&mut self, purpose: Purpose, call: NetCall) -> u64 {
        let due = self.open(
            Kind::Call {
                lifecycle: call.lifecycle(),
            },
            purpose,
            None,
            Resource::None,
        );
        self.background(due, call);
        due
    }

    pub(super) fn foreground(&mut self, purpose: Purpose, call: NetCall) -> u64 {
        let due = self.open(
            Kind::Call {
                lifecycle: call.lifecycle(),
            },
            purpose,
            None,
            Resource::None,
        );
        self.submit(due, call);
        due
    }

    pub(super) fn writing_marker(&self) -> bool {
        self.records
            .values()
            .any(|r| matches!(r.purpose, Purpose::MarkerWrite { .. }))
    }

    /// Outstanding records of `generation` or older.
    pub(super) fn outstanding(&self, generation: u64) -> bool {
        self.records
            .values()
            .any(|r| r.r.outstanding() && r.generation <= generation && !is_retire_call(r))
    }

    fn on_settle(&mut self, mut msg: Settled) {
        self.rt.table.lock().unwrap().account(&mut msg);
        let Some(rec) = self.records.get_mut(&msg.due) else {
            return;
        };
        let current = rec.r.call == Some(msg.serial);
        let mut settle = msg.settle.clone();
        // An opened ticket or relay: learn what was opened, then judge
        // whether it may be delivered.
        let mut verdict = Verdict::Deliver;
        if current
            && rec.r.stage == Stage::Registered
            && matches!(rec.r.kind, Kind::Ticket | Kind::Relay)
            && let Settle::Answer(NetAnswer::Reply(reply)) = &msg.settle
            && !matches!(reply, NetReply::Error { .. } | NetReply::NotExecuted)
        {
            match (&mut rec.resource, reply) {
                (
                    r @ Resource::None,
                    NetReply::Dial {
                        host,
                        port,
                        username,
                        password,
                    },
                ) if rec.r.kind == Kind::Ticket => {
                    *r = Resource::Ticket {
                        host: host.clone(),
                        port: *port,
                        username: username.clone(),
                        password: password.clone(),
                    };
                }
                (Resource::Relay { port, .. }, NetReply::Port(p)) => *port = *p,
                _ => {
                    settle = Settle::Answer(NetAnswer::Reply(NetReply::Error {
                        raw: r#"{"code":"INTERNAL","detail":"unexpected reply"}"#.into(),
                    }))
                }
            }
            if matches!(settle, Settle::Answer(NetAnswer::Reply(ref r)) if !matches!(r, NetReply::Error { .. }))
            {
                verdict = match &rec.purpose {
                    Purpose::Use { op } => match self.uses.get(op) {
                        Some(p) => self.delivery(p),
                        None => Verdict::Forbid(NetCode::Cancelled),
                    },
                    _ => Verdict::Forbid(NetCode::Cancelled),
                };
            }
        }
        let msg = Settled { settle, ..msg };
        let reply = match &msg.settle {
            Settle::Answer(NetAnswer::Reply(r)) => Some(r.clone()),
            _ => None,
        };
        let how = msg.settle.settlement(verdict);
        self.step(msg.due, msg.event(verdict), how, reply);
    }

    /// Applies one event to record `due` and carries out its action.
    pub(super) fn step(
        &mut self,
        due: u64,
        event: Event,
        how: Option<Settlement>,
        reply: Option<NetReply>,
    ) {
        let Some(rec) = self.records.get_mut(&due) else {
            return;
        };
        let (r, action) = due::step(rec.r, event);
        rec.r = r;
        let settled = r.stage == Stage::Settled;
        let Some(action) = action else {
            if settled {
                self.settled(due);
            }
            return;
        };
        use due::Action as A;
        match action {
            A::Answer | A::Machine | A::Discard | A::Overdue
                if matches!(r.kind, Kind::Call { .. }) =>
            {
                let rec = if settled {
                    self.records.remove(&due)
                } else {
                    None
                };
                let purpose = match rec {
                    Some(rec) => {
                        if let Some(root) = rec.holder {
                            self.rt.release_record(root, due);
                        }
                        rec.purpose
                    }
                    None => match self.records.get_mut(&due) {
                        // Overdue: the record waits for its receipt; the
                        // purpose answers its waiter now.
                        Some(rec) => take_purpose(&mut rec.purpose),
                        None => return,
                    },
                };
                let how = how.unwrap_or(Settlement::Failed);
                // Only a use's own call is the network's responsibility;
                // the other calls report to their handlers directly.
                let relevant = matches!(purpose, Purpose::Use { .. });
                self.ended(due, purpose, how, reply, action == A::Discard);
                if settled && relevant {
                    self.after_settle();
                }
            }
            A::Deliver => {
                let rec = &self.records[&due];
                let Purpose::Use { op } = rec.purpose else {
                    return;
                };
                let generation = rec.generation;
                let resource = rec.resource.clone();
                let Some(p) = self.uses.remove(&op) else {
                    return;
                };
                self.waiting.retain(|o| *o != op);
                let delivered = match resource {
                    Resource::Ticket {
                        host,
                        port,
                        username,
                        password,
                    } => UseReply::Dial(Lease::new(
                        due,
                        self.to_self.clone(),
                        self.id.clone(),
                        generation,
                        (Arc::downgrade(&self.rt), rec.holder.expect("ticket owner")),
                        (host, port, username, password),
                    )),
                    Resource::Relay { id, port } => UseReply::Relay(RelayLease::new(
                        due,
                        self.to_self.clone(),
                        (Arc::downgrade(&self.rt), rec.holder.expect("relay owner")),
                        self.id.clone(),
                        id,
                        port,
                    )),
                    Resource::None => return,
                };
                // A waiter that is gone drops the lease, which returns it.
                let _ = p.reply.send(delivered);
            }
            A::Tell(code) => {
                self.tell(due, UseReply::Failed(code));
                if settled {
                    self.settled(due);
                }
            }
            A::Overdue => self.tell(due, UseReply::Failed(NetCode::Timeout)),
            A::Review(round) => {
                if let Some(op) = self.op_of(due)
                    && let Some(p) = self.uses.get(&op)
                {
                    let _ = p.reply.send(UseReply::Review { round });
                }
            }
            A::Return(tell) => {
                if let Some(code) = tell {
                    self.tell(due, UseReply::Failed(code));
                } else if let Some(op) = self.op_of(due) {
                    self.uses.remove(&op);
                }
                self.give_back(due);
            }
            A::ReturnLater(delay) => self.after(delay, Timer::Resend(due)),
            A::Answer | A::Machine | A::Discard => {}
        }
        if self
            .records
            .get(&due)
            .is_some_and(|r| r.r.stage == Stage::Settled)
        {
            self.settled(due);
        }
    }

    fn settled(&mut self, due: u64) {
        if let Some(rec) = self.records.remove(&due) {
            if let Some(root) = rec.holder {
                self.rt.release_record(root, due);
            }
            if let Purpose::Use { op } = rec.purpose
                && let Some(p) = self.uses.get(&op)
                && p.due == Some(due)
            {
                self.uses.remove(&op);
            }
        }
        self.after_settle();
    }

    /// A record settled: retirement may be drained now.
    fn after_settle(&mut self) {
        if self.m.retire.is_some() {
            self.drive_retire();
        }
    }

    fn op_of(&self, due: u64) -> Option<u64> {
        match self.records.get(&due)?.purpose {
            Purpose::Use { op } => Some(op),
            _ => None,
        }
    }

    /// Ends the use behind record `due` with `reply`.
    fn tell(&mut self, due: u64, reply: UseReply) {
        if let Some(op) = self.op_of(due) {
            self.finish_use(op, reply);
        }
    }

    pub(super) fn finish_use(&mut self, op: u64, reply: UseReply) {
        self.waiting.retain(|o| *o != op);
        if self.waiting.is_empty() {
            self.ready = None;
        }
        self.withdraw(op);
        if let Some(p) = self.uses.remove(&op) {
            if matches!(reply, UseReply::Failed(_)) {
                self.detach(&p);
            }
            let _ = p.reply.send(reply);
        }
    }

    /// Sends the return call of a ticket or relay.
    fn give_back(&mut self, due: u64) {
        let Some(rec) = self.records.get(&due) else {
            return;
        };
        let call = match &rec.resource {
            Resource::Ticket { username, .. } => NetCall::CancelDial {
                username: username.clone(),
            },
            Resource::Relay { id, .. } => NetCall::CloseRelay { relay: id.clone() },
            Resource::None => return,
        };
        self.background(due, call);
    }

    fn detach(&self, p: &Pending) {
        if let (Some(root), Some(due)) = (p.work.root, p.due) {
            self.rt.disconnect(root, due);
        }
    }

    fn delivery(&self, p: &Pending) -> Verdict {
        match self.gate(&p.work, self.check(p), Access::Delivery) {
            Gate::Pass => Verdict::Deliver,
            Gate::Stale => Verdict::Review,
            Gate::Refuse(code) => Verdict::Forbid(code),
        }
    }

    pub(super) fn check<'a>(&self, p: &'a Pending) -> Check<'a> {
        Check {
            listed: self.rt.listed(),
            lineage: self.rt.lineage(),
            grant: p.grant.lineage,
            generation: p.generation,
            control: p.config.control(),
            instance: p.instance.as_deref(),
        }
    }

    /// A call without a resource ended with `how`.
    fn ended(
        &mut self,
        due: u64,
        purpose: Purpose,
        how: Settlement,
        reply: Option<NetReply>,
        discard: bool,
    ) {
        let ok = matches!(how, Settlement::Done(_));
        // A lifecycle call that is overdue leaves the retirement waiting for
        // its receipt; waiting callers learn it is unfinished.
        if matches!(
            purpose,
            Purpose::Start { .. } | Purpose::Stop { .. } | Purpose::Logout { .. }
        ) && self.m.retire.is_some()
        {
            self.retire_late(due, how);
        }
        match purpose {
            Purpose::Start { instance, retried } => self.started(due, &instance, how, retried),
            Purpose::Stop { instance } => self.stopped(due, &instance, how),
            Purpose::Logout { instance } => {
                self.m.logout_settled(&instance, how);
                self.login_logged_out(due, how);
                if how == Settlement::NotExecuted {
                    self.stall();
                } else {
                    self.drive_retire();
                }
            }
            Purpose::Sample {
                instance,
                birth,
                generation,
                round,
                ticket,
            } => {
                let claim = Claim { birth, due };
                if !discard
                    && self.sampling.get(&instance) == Some(&claim)
                    && self.births.get(&instance) == Some(&birth)
                {
                    self.sampling.remove(&instance);
                    self.sampled(claim, &instance, generation, round, ticket, (how, reply));
                }
            }
            Purpose::Use { op } => {
                if discard {
                    return;
                }
                let result = match (how, reply) {
                    (Settlement::Done(_), Some(NetReply::Text(t) | NetReply::Json(t))) => {
                        match self.uses.get(&op).map(|p| self.delivery(p)) {
                            Some(Verdict::Deliver) => UseReply::Text(t),
                            Some(Verdict::Review) => UseReply::Stale,
                            Some(Verdict::Forbid(code)) => UseReply::Failed(code),
                            None => return,
                        }
                    }
                    (s, _) => UseReply::Failed(failure(s)),
                };
                self.finish_use(op, result);
            }
            Purpose::LoginUrl => {
                if !discard {
                    self.login_url(due, how, reply)
                }
            }
            Purpose::MarkerRead {
                generation,
                control,
            } => {
                if discard {
                    return;
                }
                if let (true, Some(NetReply::Exists(present))) = (ok, &reply) {
                    self.m.marker_read(generation, *present, &control);
                }
                self.login_marker(
                    due,
                    ok.then_some(matches!(reply, Some(NetReply::Exists(true)))),
                );
                self.refresh_done(Claim { birth: 0, due });
            }
            Purpose::MarkerWrite { generation } => {
                // A generation change already owns a retirement. Its drain
                // waits for this write and its file step clears the marker.
                if how != Settlement::Overdue {
                    self.m.marker_written(generation, ok);
                    self.drive_retire();
                }
            }
            Purpose::Retire(call) => {
                if !discard
                    || !matches!(
                        call,
                        super::retire::Call::ProbeState | super::retire::Call::ProbeMarker
                    )
                {
                    self.retire_ended(due, call, how, reply);
                }
            }
            Purpose::DialError {
                generation,
                reply: tx,
            } => {
                let error = match (how, reply) {
                    (Settlement::Done(_), Some(NetReply::Text(raw))) if !raw.trim().is_empty() => {
                        Some(NetError::parse(&raw))
                    }
                    _ => None,
                };
                if let Some(e) = &error {
                    self.m.dial_failed(generation, e.code);
                }
                if let Some(tx) = tx {
                    let _ = tx
                        .reply
                        .send(self.borrow_access(&tx.work, generation).ok().and(error));
                }
            }
            Purpose::StartRelay {
                generation,
                reply: tx,
            } => {
                if let Some(tx) = tx {
                    let result = if ok {
                        self.borrow_access(&tx.work, generation)
                    } else {
                        Err(failure(how))
                    };
                    let _ = tx.reply.send(result);
                }
            }
            Purpose::Evicted(sent) => {
                if self.evict.is_none_or(|(epoch, _)| epoch != sent) || discard {
                    return;
                }
                if ok {
                    self.evict = None;
                } else if let Some((epoch, failures)) = self.evict {
                    self.evict = Some((epoch, failures + 1));
                    self.after(due::return_delay(failures + 1), Timer::Evicted);
                }
            }
        }
    }

    // ---- operations

    fn borrow_access(&self, work: &Work, generation: u64) -> Result<(), NetCode> {
        let lineage = self.rt.lineage();
        let check = Check {
            listed: self.rt.listed(),
            lineage,
            grant: lineage,
            generation,
            control: None,
            instance: None,
        };
        match self.gate(work, check, Access::Use) {
            Gate::Pass => Ok(()),
            Gate::Refuse(code) => Err(code),
            Gate::Stale => unreachable!(),
        }
    }
    fn on_op(&mut self, op: Op) {
        match op {
            #[cfg(test)]
            Op::Probe(reply) => {
                let _ = reply.send(self.records.len());
            }
            Op::Use(u) => self.begin_use(u),
            Op::Login(l) => self.begin_login(l),
            op => {
                let generation = match &op {
                    Op::DialError { generation, .. } => *generation,
                    Op::StartRelay { due, .. } => match self.records.get(due) {
                        Some(rec) if rec.r.stage == Stage::Held => rec.generation,
                        _ => return op.refuse(NetCode::Cancelled),
                    },
                    _ => unreachable!(),
                };
                if let Err(code) = self.borrow_access(op.work(), generation) {
                    return op.refuse(code);
                }
                if self.slot.is_none() {
                    let id = self.rt.next_due();
                    if !self
                        .rt
                        .table
                        .lock()
                        .unwrap()
                        .request(Channel::Normal, id, &self.to_self)
                    {
                        self.pending.insert(id, Intent::Borrow(Box::new(op)));
                        return;
                    }
                    self.slot = Some(Channel::Normal);
                }
                match op {
                    Op::DialError {
                        generation,
                        username,
                        reply,
                        work,
                    } => {
                        self.foreground(
                            Purpose::DialError {
                                generation,
                                reply: Some(Borrowed { work, reply }),
                            },
                            NetCall::DialError { username },
                        );
                    }
                    Op::StartRelay {
                        due,
                        port,
                        key,
                        reply,
                        work,
                    } => {
                        let Resource::Relay { id, .. } = &self.records[&due].resource else {
                            unreachable!()
                        };
                        self.foreground(
                            Purpose::StartRelay {
                                generation,
                                reply: Some(Borrowed { work, reply }),
                            },
                            NetCall::StartRelay {
                                relay: id.clone(),
                                port,
                                key,
                            },
                        );
                    }
                    _ => unreachable!(),
                }
            }
        }
    }

    /// The instance a use of `config` runs on, if one exists.
    fn target(&self, config: &Config) -> Option<String> {
        match self.m.kind {
            NetKind::Tailnet => self.m.instance(&self.id).map(|i| i.id.clone()),
            NetKind::Proxy => self
                .m
                .instances
                .iter()
                .find(|i| {
                    i.revision == config.revision
                        && i.generation == self.m.generation
                        && i.phase != Phase::Stopping
                })
                .map(|i| i.id.clone()),
        }
    }

    pub(super) fn gate(&self, work: &Work, check: Check<'_>, access: Access) -> Gate {
        if !self.rt.admitting() || !check.listed {
            return Gate::Refuse(NetCode::Busy);
        }
        if work.cancelled.load(Ordering::SeqCst)
            || work
                .root
                .is_some_and(|r| self.rt.table.lock().unwrap().sealed(r))
        {
            return Gate::Refuse(NetCode::Cancelled);
        }
        if access == Access::Delivery {
            return match self.m.verdict(&check) {
                Verdict::Deliver => Gate::Pass,
                Verdict::Review => Gate::Stale,
                Verdict::Forbid(c) => Gate::Refuse(c),
            };
        }
        let gate = self.m.admit(&check);
        // A login can subscribe to an ongoing retirement, but it cannot
        // perform its next action until retirement has completed.
        if access == Access::Login
            && self.m.retire.is_some_and(|r| !r.startup)
            && self.m.fence == 0
            && !self.m.fault
            && check.generation == self.m.generation
        {
            return if check.lineage == check.grant {
                Gate::Pass
            } else {
                Gate::Stale
            };
        }
        gate
    }

    fn admission(&self, p: &Pending) -> Gate {
        self.gate(&p.work, self.check(p), Access::Use)
    }

    fn begin_use(&mut self, u: UseOp) {
        let p = Pending {
            work: u.work,
            instance: self.target(&u.config),
            what: u.what,
            grant: u.grant,
            config: u.config,
            holder: u.holder,
            reply: u.reply,
            generation: self.m.generation,
            due: None,
            ready_until: None,
            ready: false,
            birth: None,
            retried: false,
        };
        match self.admission(&p) {
            Gate::Refuse(code) => {
                let _ = p.reply.send(UseReply::Failed(code));
                return;
            }
            Gate::Stale => {
                let _ = p.reply.send(UseReply::Stale);
                return;
            }
            Gate::Pass => {}
        }
        let op = u.op;
        self.uses.insert(op, p);
        self.advance_use(op);
    }

    fn advance_use(&mut self, op: u64) {
        self.waiting.retain(|o| *o != op);
        let Some(p) = self.uses.get(&op) else { return };
        match self.admission(p) {
            Gate::Refuse(code) => return self.finish_use(op, UseReply::Failed(code)),
            Gate::Stale => return self.finish_use(op, UseReply::Stale),
            Gate::Pass => {}
        }
        let config = p.config.clone();
        let ready = p.ready;
        let retried = p.retried;
        let target = self.target(&config);
        if p.instance.is_some()
            && (p.instance != target
                || p.birth.is_some()
                    && target.as_ref().and_then(|id| self.births.get(id).copied()) != p.birth)
        {
            return self.finish_use(op, UseReply::Failed(NetCode::Busy));
        }
        if let Some(id) = &target {
            let p = self.uses.get_mut(&op).unwrap();
            p.instance = target.clone();
            p.birth = self.births.get(id).copied();
            if let Gate::Refuse(code) = self.admission(&self.uses[&op]) {
                return self.finish_use(op, UseReply::Failed(code));
            }
            if !ready && self.m.kind == NetKind::Tailnet {
                self.m.touch(id, self.elapsed());
                self.waiting.push(op);
                self.await_ready();
                return;
            }
        }
        if !self.reserve(Channel::Normal, Intent::Use(op)) {
            return;
        }
        if !self.adopt(&config) {
            return self.finish_use(op, UseReply::Failed(NetCode::Busy));
        }
        if target.is_none() {
            let (id, _) = self.start(&config, Secret::default(), retried);
            let p = self.uses.get_mut(&op).unwrap();
            p.birth = self.births.get(&id).copied();
            p.instance = Some(id);
            self.waiting.push(op);
            return;
        }
        let p = &self.uses[&op];
        let Some(instance) = p.instance.clone() else {
            return self.finish_use(op, UseReply::Failed(NetCode::Internal));
        };
        let due = self.rt.next_due();

        let holder = match &p.holder {
            Some(h) if matches!(p.what, Use::Dial { .. } | Use::Relay { .. }) => {
                let held = {
                    let mut table = self.rt.table.lock().unwrap();
                    table.hold(h, &self.id, due)
                };
                if !held {
                    return self.finish_use(op, UseReply::Failed(NetCode::Cancelled));
                }
                Some(h.root)
            }
            _ => None,
        };
        let (kind, call, resource) = match p.what.clone() {
            Use::Dial { file_root } => (
                Kind::Ticket,
                NetCall::OpenDial {
                    instance,
                    file_root,
                },
                Resource::None,
            ),
            Use::Relay { target } => {
                let relay = format!("r-{:x}-{due}", self.rt.instance);
                (
                    Kind::Relay,
                    NetCall::OpenRelay {
                        relay: relay.clone(),
                        instance,
                        target,
                    },
                    Resource::Relay { id: relay, port: 0 },
                )
            }
            Use::Resolve { target } => (
                Kind::Call { lifecycle: false },
                NetCall::Resolve { instance, target },
                Resource::None,
            ),
            Use::Peers => (
                Kind::Call { lifecycle: false },
                NetCall::Peers { instance },
                Resource::None,
            ),
        };
        let now = self.elapsed();
        if let Some(i) = self.uses[&op].instance.clone() {
            self.m.touch(&i, now);
        }
        self.open_as(due, kind, Purpose::Use { op }, holder, resource);
        self.uses.get_mut(&op).unwrap().due = Some(due);
        self.submit(due, call);
    }

    /// Uses waiting for readiness or a start fail if they no longer pass.
    pub(super) fn recheck_waiting(&mut self) {
        for op in self.waiting.clone() {
            let Some(p) = self.uses.get(&op) else {
                continue;
            };
            let mut check = self.check(p);
            // Readiness is still to come; only the barrier and the
            // generation matter here.
            check.instance = None;
            let gate = self.gate(&p.work, check, Access::Use);
            if let Gate::Refuse(code) = gate {
                self.finish_use(op, UseReply::Failed(code));
            }
        }
    }

    // ---- instances

    /// Starts an instance of `config`; its ID and the start's record.
    pub(super) fn start(
        &mut self,
        config: &Config,
        auth_key: Secret,
        retried: bool,
    ) -> (String, u64) {
        let due = self.rt.next_due();
        let id = match self.m.kind {
            NetKind::Tailnet => self.id.clone(),
            NetKind::Proxy => format!("p-{:x}-{due}", self.rt.instance),
        };
        let now = self.elapsed();
        self.births.insert(id.clone(), due);
        self.m.start_sent(
            &id,
            self.m.generation,
            config.revision,
            config.control(),
            now,
        );
        let call = self.start_call(&id, config, auth_key);
        self.open_as(
            due,
            Kind::Call { lifecycle: true },
            Purpose::Start {
                instance: id.clone(),
                retried,
            },
            None,
            Resource::None,
        );
        self.submit(due, call);
        (id, due)
    }

    pub(super) fn start_call(&self, id: &str, config: &Config, auth_key: Secret) -> NetCall {
        match &config.setup {
            Setup::Tailnet {
                control,
                device_name,
                ..
            } => NetCall::StartNode {
                instance: id.into(),
                network: self.id.clone(),
                control: control.clone(),
                hostname: if device_name.trim().is_empty() {
                    default_device_name(&self.rt.model)
                } else {
                    device_name.clone()
                },
                auth_key,
            },
            Setup::Proxy {
                kind,
                host,
                port,
                username,
                password,
                ca,
            } => NetCall::StartProxy {
                instance: id.into(),
                kind: kind.clone(),
                host: host.clone(),
                port: *port,
                username: username.clone(),
                password: password.clone(),
                ca: ca.clone(),
            },
        }
    }

    fn waiting_on(&self, instance: &str) -> Vec<u64> {
        self.waiting
            .iter()
            .copied()
            .filter(|op| self.uses.get(op).and_then(|p| p.instance.as_deref()) == Some(instance))
            .collect()
    }

    fn started(&mut self, due: u64, instance: &str, how: Settlement, retried: bool) {
        let result = self.m.start_settled(instance, how, retried);
        let waiters = self.waiting_on(instance);
        if self.m.instance(instance).is_none() {
            self.lost_instance(instance);
        }
        match result {
            Start::Running => {
                if self.m.kind == NetKind::Tailnet {
                    if !waiters.is_empty() {
                        self.await_ready();
                    }
                } else {
                    for op in waiters {
                        self.advance_use(op);
                    }
                }
            }
            Start::Collision => {
                for op in waiters {
                    let p = self.uses.get_mut(&op).unwrap();
                    p.instance = None;
                    p.birth = None;
                    p.retried = true;
                    self.advance_use(op);
                }
            }
            other => {
                for op in waiters {
                    let reply = match other {
                        Start::NotCreated(NetCode::Limit) => UseReply::Limit,
                        Start::NotCreated(code) => UseReply::Failed(code),
                        Start::Fault => UseReply::Failed(NetCode::Internal),
                        _ => UseReply::Failed(NetCode::Busy),
                    };
                    self.finish_use(op, reply);
                }
            }
        }
        self.login_started(due, result);
        if result == Start::Rejected {
            self.stall();
        } else {
            self.drive_retire();
        }
    }

    /// Stops `instance`.
    pub(super) fn stop(&mut self, instance: &str) -> u64 {
        self.stop_for(instance, false)
    }

    pub(super) fn stop_for(&mut self, instance: &str, foreground: bool) -> u64 {
        self.m.stop_sent(instance);
        let waiting: Vec<_> = self
            .uses
            .iter()
            .filter_map(|(&op, p)| {
                (p.due.is_none() && p.instance.as_deref() == Some(instance)).then_some(op)
            })
            .collect();
        for op in waiting {
            self.finish_use(op, UseReply::Failed(NetCode::Busy));
        }
        if self.waiting.is_empty() {
            self.ready = None;
        }
        let purpose = Purpose::Stop {
            instance: instance.into(),
        };
        let call = NetCall::Stop {
            instance: instance.into(),
        };
        if foreground {
            self.foreground(purpose, call)
        } else {
            self.call(purpose, call)
        }
    }

    fn stopped(&mut self, due: u64, instance: &str, how: Settlement) {
        let result = self.m.stop_settled(instance, how);
        if self
            .reclaim_stop
            .is_some_and(|c| c.due == due && self.births.get(instance) == Some(&c.birth))
        {
            self.reclaim_stop = None;
            self.end_reclaims();
        }
        self.login_stopped(due, result);
        if result == Stop::Stopped {
            self.lost_instance(instance);
        }
        if result == Stop::Stopped && self.m.kind == NetKind::Tailnet {
            self.state = None;
        }
        match result {
            Stop::Rejected | Stop::Kept => self.stall(),
            Stop::Busy if self.m.retire.is_some() => {
                self.expire_drains();
                self.drain_wait();
            }
            _ => self.drive_retire(),
        }
    }

    // ---- samples and readiness

    /// Samples `instance` unless a sample is already in flight.
    pub(super) fn sample(&mut self, instance: &str) {
        if self.sampling.contains_key(instance) {
            return;
        }
        let Some(inst) = self.m.instance(instance) else {
            return;
        };
        if inst.phase == Phase::Starting {
            return;
        }
        let tailnet = self.m.kind == NetKind::Tailnet && self.m.retire.is_none();
        let call = if tailnet {
            NetCall::Status {
                instance: instance.into(),
            }
        } else {
            NetCall::Leases {
                instance: instance.into(),
            }
        };
        let birth = self.births[instance];
        let purpose = Purpose::Sample {
            birth,
            instance: instance.into(),
            generation: inst.generation,
            round: self.round.as_ref().map_or(0, |r| r.round),
            ticket: if tailnet {
                self.m.sample_ticket()
            } else {
                None
            },
        };
        let due = self.call(purpose, call);
        self.sampling.insert(instance.into(), Claim { birth, due });
    }

    fn sampled(
        &mut self,
        claim: Claim,
        instance: &str,
        generation: u64,
        round: u64,
        ticket: Option<u64>,
        outcome: (Settlement, Option<NetReply>),
    ) {
        let (how, reply) = outcome;
        let now = self.elapsed();
        let unix = Self::unix_now();
        if self
            .round
            .as_ref()
            .is_some_and(|r| r.round > round && r.pending.get(&claim.birth) == Some(&claim.due))
        {
            if self
                .m
                .instance(instance)
                .is_some_and(|i| i.phase == Phase::Running && i.generation == generation)
            {
                self.sample(instance);
                let fresh = self.sampling[instance];
                self.round
                    .as_mut()
                    .unwrap()
                    .pending
                    .insert(fresh.birth, fresh.due);
                if self.reclaim_sample == Some(claim) {
                    self.reclaim_sample = Some(fresh);
                }
                if self.refresh_calls.remove(&claim) {
                    self.refresh_calls.insert(fresh);
                }
            } else {
                self.unverified(instance, claim);
            }
            return;
        }
        let mut status = None;
        let leases = match (how, reply) {
            (Settlement::Done(_), Some(NetReply::Json(json)))
                if self.m.kind == NetKind::Tailnet =>
            {
                machine::parse_status(&json).map(|s| {
                    status = Some(s.status);
                    s.leases
                })
            }
            (Settlement::Done(_), Some(NetReply::Count(n))) => Some(n),
            _ => None,
        };
        if let Some(s) = &status
            && self.m.retire.is_none()
            && self.m.generation == generation
        {
            if self.m.observe(generation, s, unix) == Sample::WriteMarker && !self.writing_marker()
            {
                self.call(
                    Purpose::MarkerWrite { generation },
                    NetCall::MarkerWrite {
                        network: self.id.clone(),
                    },
                );
            }
            if generation == self.m.generation {
                self.state = Some(s.state);
            }
            if self.m.fence == 0 && self.rt.admitting() {
                self.observe_login(ticket, s, unix);
            }
        }
        self.m.sampled(instance, leases, now);
        // The round counts only samples sent after it began.
        if let Some(r) = self.round.as_mut()
            && round >= r.round
            && r.pending.get(&claim.birth) == Some(&claim.due)
            && r.pending.remove(&claim.birth).is_some()
        {
            r.ok &= leases.is_some();
        }
        let recovering = self.round.is_some();
        self.report_round();
        if self.m.kind == NetKind::Tailnet
            && instance == self.id
            && self.m.retire.is_none()
            && generation == self.m.generation
        {
            self.ready_eval(status.as_ref(), how);
            self.login_sampled_status(claim.due, status.as_ref(), how);
        }
        self.reclaim_eval(instance, claim, leases);
        self.refresh_done(claim);
        if !recovering {
            self.idle_eval(instance);
        }
        self.drain_sampled();
    }

    /// Uses wait for the tailnet instance to be ready.
    fn await_ready(&mut self) {
        let now = self.runnable();
        for op in self.waiting_on(&self.id) {
            self.uses
                .get_mut(&op)
                .unwrap()
                .ready_until
                .get_or_insert(now + READY_BUDGET);
        }
        self.arm_ready(now);
        if self.ready.is_none() {
            self.ready = Some(ReadyPoll {
                since: self.runnable(),
            });
            let id = self.id.clone();
            self.sample(&id);
        }
    }

    fn arm_ready(&mut self, now: Duration) {
        if let Some(until) = self
            .waiting
            .iter()
            .filter_map(|op| self.uses.get(op)?.ready_until)
            .min()
        {
            self.after(until.saturating_sub(now), Timer::ReadyDeadline);
        }
    }

    fn ready_eval(&mut self, status: Option<&NodeStatus>, how: Settlement) {
        let Some(poll) = &self.ready else { return };
        let since = poll.since;
        let now = self.runnable();
        let usable = self.m.instance(&self.id).is_some_and(|i| !i.unsettled());
        let mut waiters = Vec::new();
        for op in self.waiting_on(&self.id) {
            let Some(until) = self.uses[&op].ready_until else {
                continue;
            };
            if now >= until {
                self.finish_use(op, UseReply::Failed(NetCode::NotReady));
            } else if !usable {
                self.finish_use(op, UseReply::Failed(NetCode::Busy));
            } else {
                waiters.push(op);
            }
        }
        if waiters.is_empty() {
            self.ready = None;
            return;
        }
        let verdict = match (status, how) {
            (Some(s), _) => machine::ready(s, Self::unix_now()),
            (None, Settlement::Error(code)) => Ready::Fail(code),
            _ => Ready::Wait,
        };
        match verdict {
            Ready::Pass => {
                self.ready = None;
                for op in waiters {
                    self.uses.get_mut(&op).unwrap().ready = true;
                    self.advance_use(op);
                }
            }
            Ready::Fail(code) => {
                self.ready = None;
                for op in waiters {
                    self.finish_use(op, UseReply::Failed(code));
                }
            }
            Ready::Wait => {
                self.arm_ready(now);
                self.after(machine::poll_delay(now.saturating_sub(since)), Timer::Poll);
            }
        }
    }

    // ---- idle, rounds, reclaim, refresh

    /// The instance carries work of this executor.
    fn busy(&self, instance: &str) -> bool {
        self.uses
            .values()
            .any(|p| p.instance.as_deref() == Some(instance))
            || self.login.as_ref().is_some_and(|l| l.uses(instance))
    }

    fn idle_eval(&mut self, instance: &str) {
        if self.busy(instance) || self.rt.closing() {
            return;
        }
        let revision = self
            .config
            .as_ref()
            .filter(|c| c.kind() == self.m.kind)
            .map(|c| c.revision);
        let Some(inst) = self.m.instance(instance) else {
            return;
        };
        let revision = revision.unwrap_or(inst.revision);
        let now = self.elapsed();
        let idle = if self.round.is_some() {
            let facts = ResumeFacts {
                permission: true,
                current_generation: inst.generation == self.m.generation,
                operations_checked: true,
                leases_checked: inst.leases.is_some(),
            };
            let deadline = Deadline::Elapsed(inst.busy_at + IDLE_STOP);
            match facts.wake(deadline, self.rt.sample()) {
                Wake::FireOnce | Wake::Revoke => self.m.idle(instance, now, revision),
                // A proxy whose configuration changed stops at zero leases.
                Wake::Wait(_) => {
                    self.m.kind == NetKind::Proxy && self.m.idle(instance, now, revision)
                }
                Wake::Reconcile => false,
            }
        } else {
            self.m.idle(instance, now, revision)
        };
        if idle {
            self.stop(instance);
        }
    }

    fn tick(&mut self) {
        if self.round.is_some() {
            self.retire_tick();
            return;
        }
        let now = self.elapsed();
        if let Some(h) = self.m.hold.as_ref().filter(|h| h.deadline <= now) {
            let attempt = h.attempt;
            self.end_login(attempt);
        }
        let running: Vec<String> = self
            .m
            .instances
            .iter()
            .filter(|i| i.phase == Phase::Running && !i.logout)
            .map(|i| i.id.clone())
            .collect();
        for id in running {
            self.sample(&id);
        }
        self.retire_tick();
    }

    fn resume(&mut self, round: u64) {
        let running: HashSet<String> = self
            .m
            .instances
            .iter()
            .filter(|i| i.phase == Phase::Running)
            .map(|i| i.id.clone())
            .collect();
        self.round = Some(RoundRun {
            round,
            pending: Default::default(),
            ok: !self.m.fault,
        });
        for id in &running {
            self.sample(id);
            let c = self.sampling[id];
            self.round.as_mut().unwrap().pending.insert(c.birth, c.due);
        }
        self.report_round();
        self.retire_tick();
    }

    fn lost_instance(&mut self, instance: &str) {
        self.births.remove(instance);
        if let Some(c) = self.sampling.remove(instance) {
            self.unverified(instance, c);
        }
    }

    fn unverified(&mut self, instance: &str, claim: Claim) {
        self.refresh_done(claim);
        self.reclaim_eval(instance, claim, None);
        if let Some(r) = self.round.as_mut()
            && r.pending.remove(&claim.birth).is_some()
        {
            r.ok = false;
            self.report_round();
        }
    }

    fn report_round(&mut self) {
        if let Some(r) = self.round.as_ref().filter(|r| r.pending.is_empty()) {
            let (round, ok) = (r.round, r.ok);
            // Hold expiry and idle stops for this round use the samples just taken.
            let now = self.elapsed();
            if let Some(h) = self.m.hold.as_ref() {
                let facts = ResumeFacts {
                    permission: true,
                    current_generation: true,
                    operations_checked: true,
                    leases_checked: r.ok,
                };
                let deadline = Deadline::Elapsed(h.deadline);
                if facts.wake(deadline, self.rt.sample()) == Wake::FireOnce && h.deadline <= now {
                    let attempt = h.attempt;
                    self.end_login(attempt);
                }
            }
            let ids: Vec<String> = self.m.instances.iter().map(|i| i.id.clone()).collect();
            for id in ids {
                self.idle_eval(&id);
            }
            self.round = None;
            self.publish();
            super::reap::report(&self.rt, round, &self.id, ok);
        }
    }

    fn reclaim(&mut self, reply: oneshot::Sender<()>) {
        self.reclaims.retain(|tx| !tx.is_closed());
        if self.reclaims.len() >= MAILBOX {
            let _ = reply.send(());
            return;
        }
        self.reclaims.push(reply);
        if self.reclaim_stop.is_some() || self.reclaim_sample.is_some() {
            return;
        }
        let now = self.elapsed();
        let candidate = self
            .m
            .instances
            .iter()
            .find(|i| self.candidate(i.id.as_str(), now, true).reclaimable())
            .map(|i| i.id.clone());
        if let Some(id) = candidate {
            self.sample(&id);
            if let Some(&due) = self.sampling.get(&id) {
                self.reclaim_sample = Some(due);
                return;
            }
        }
        self.end_reclaims();
    }

    fn end_reclaims(&mut self) {
        for tx in self.reclaims.drain(..) {
            let _ = tx.send(());
        }
    }

    fn candidate(&self, instance: &str, now: Duration, assume_idle: bool) -> Candidate {
        let inst = self.m.instance(instance);
        Candidate {
            hold: self.m.hold_active(now),
            waiters: !self.waiting.is_empty() || self.ready.is_some(),
            work: self.slots.available_permits() < MAILBOX
                || !self.uses.is_empty()
                || self.login.is_some()
                || self
                    .records
                    .values()
                    .any(|r| matches!(r.purpose, Purpose::Use { .. } | Purpose::Start { .. })),
            sampled_idle: assume_idle || inst.is_some_and(|i| i.leases == Some(0)),
            fault: self.m.fault,
            unsettled: inst.is_none_or(|i| i.unsettled()) || self.m.retire.is_some(),
        }
    }

    fn reclaim_eval(&mut self, instance: &str, claim: Claim, leases: Option<u32>) {
        if self.reclaim_sample != Some(claim) {
            return;
        }
        self.reclaim_sample = None;
        let now = self.elapsed();
        if leases == Some(0) && self.candidate(instance, now, false).reclaimable() {
            self.reclaim_stop = Some(Claim {
                birth: claim.birth,
                due: self.stop(instance),
            });
        } else {
            self.end_reclaims();
        }
    }

    fn refresh(&mut self, config: Option<Config>, reply: oneshot::Sender<Live>) {
        if self.refreshes.len() >= MAILBOX {
            let _ = reply.send(self.live.borrow().clone());
            return;
        }
        self.refreshes.push(reply);
        if !self.refresh_calls.is_empty() {
            return;
        }
        if let Some(config) = &config {
            self.adopt(config);
        }
        let control = config.as_ref().and_then(|c| c.control()).map(str::to_owned);
        if self.m.retire.is_none()
            && self.m.kind == NetKind::Tailnet
            && self.m.marker == machine::Marker::Unread
            && let Some(control) = control
        {
            let due = self.call(
                Purpose::MarkerRead {
                    generation: self.m.generation,
                    control,
                },
                NetCall::MarkerRead {
                    network: self.id.clone(),
                },
            );
            self.refresh_calls.insert(Claim { birth: 0, due });
        }
        if self.m.kind == NetKind::Tailnet
            && self
                .m
                .instance(&self.id)
                .is_some_and(|i| i.phase == Phase::Running)
        {
            let id = self.id.clone();
            self.sample(&id);
            if let Some(due) = self.sampling.get(&id) {
                self.refresh_calls.insert(*due);
            }
        }
        if self.refresh_calls.is_empty() {
            self.publish_refresh();
        }
    }

    fn refresh_done(&mut self, due: Claim) {
        if self.refresh_calls.remove(&due) && self.refresh_calls.is_empty() {
            self.publish_refresh();
        }
    }

    fn publish_refresh(&mut self) {
        self.publish();
        let live = self.live.borrow().clone();
        for tx in self.refreshes.drain(..) {
            let _ = tx.send(live.clone());
        }
    }

    fn finish(&mut self, reply: oneshot::Sender<bool>) {
        self.parked.take();
        self.login_revoked();
        self.recheck_pending();
        for op in self.waiting.clone() {
            self.finish_use(op, UseReply::Failed(NetCode::Cancelled));
        }
        if self.m.fault || self.m.retire.is_some() || self.retire_pending() {
            let _ = reply.send(false);
            return;
        }
        if self.records.is_empty() {
            let running: Vec<String> = self
                .m
                .instances
                .iter()
                .filter(|i| i.phase == Phase::Running && !i.logout)
                .map(|i| i.id.clone())
                .collect();
            for id in running {
                self.stop(&id);
            }
        }
        let _ = reply.send(self.records.is_empty() && self.m.instances.is_empty() && !self.m.fault);
    }

    // ---- immediate events and timers

    pub(super) fn detach_departed(&self) {
        for p in self.uses.values() {
            if p.work.cancelled.load(Ordering::SeqCst) {
                self.detach(p);
            }
        }
    }

    fn on_now(&mut self, event: Now) {
        match event {
            Now::Operation(op) => self.on_op(*op),
            Now::Granted(id) => self.granted(id),
            Now::Overflow => {
                let r = self.overflow.lock().unwrap().take();
                if let Some(r) = r {
                    self.begin_retire(r.config, r.epoch, r.local_only, None);
                }
            }
            Now::Retire {
                _slot,
                config,
                epoch,
                local_only,
                reply,
            } => self.begin_retire(config, epoch, local_only, Some(reply)),
            Now::LoginEnd => {}
            Now::LoginReviewed { attempt, fresh } => self.login_reviewed(attempt, fresh),
            Now::Fence => {
                self.recheck_waiting();
                self.recheck_pending();
            }
            Now::Left { op } => {
                self.withdraw(op);
                self.login_left(op);
                self.waiting.retain(|o| *o != op);
                if self.waiting.is_empty() {
                    self.ready = None;
                }
                if let Some(p) = self.uses.remove(&op)
                    && let Some(due) = p.due
                {
                    self.detach(&p);
                    self.step(due, Event::Revoke { waiter_left: true }, None, None);
                }
            }
            Now::Reviewed { op, round, grant } => {
                let Some(p) = self.uses.get_mut(&op) else {
                    return;
                };
                p.grant = grant;
                let Some(due) = p.due else { return };
                let p = &self.uses[&op];
                let verdict = self.delivery(p);
                self.step(due, Event::Reviewed { round, verdict }, None, None);
            }
            Now::Lease { due, consume } => {
                let event = if consume {
                    Event::Consume
                } else {
                    Event::Revoke { waiter_left: false }
                };
                self.step(due, event, None, None);
            }
            Now::Seal { root } => {
                self.recheck_pending();
                for op in self.waiting.clone() {
                    if self
                        .uses
                        .get(&op)
                        .is_some_and(|p| p.work.root == Some(root))
                    {
                        self.finish_use(op, UseReply::Failed(NetCode::Cancelled));
                    }
                }
                let registered: Vec<u64> = self
                    .records
                    .iter()
                    .filter(|(_, r)| {
                        r.holder == Some(root)
                            && matches!(r.r.stage, Stage::Registered | Stage::Review(_))
                    })
                    .map(|(due, _)| *due)
                    .collect();
                for due in registered {
                    self.step(due, Event::Revoke { waiter_left: false }, None, None);
                }
            }
            Now::Tick => self.tick(),
            Now::Resume { round } => self.resume(round),
            Now::Reclaim { reply, _slot } => {
                if !reply.is_closed() {
                    self.reclaim(reply)
                }
            }
            Now::Refresh {
                config,
                reply,
                _slot,
            } => {
                if reply.is_closed() {
                    return;
                }
                if self.rt.closing() {
                    let _ = reply.send(self.live.borrow().clone());
                } else {
                    self.refresh(config, reply);
                }
            }
            Now::PathChanged => {
                if self.ready.is_some() {
                    let id = self.id.clone();
                    self.sample(&id);
                }
            }
            Now::Finish { reply } => self.finish(reply),
            Now::Startup(ready) => {
                if !self.rt.closing() {
                    self.startup();
                }
                let _ = ready.send(());
            }
        }
    }

    fn on_timers(&mut self) {
        let now = self.runnable();
        let mut due: Vec<Timer> = Vec::new();
        self.timers.retain(|(at, t)| {
            if *at <= now {
                due.push(*t);
                false
            } else {
                true
            }
        });
        due.sort();
        for timer in due {
            match timer {
                Timer::ReadyDeadline => self.ready_eval(None, Settlement::Overdue),
                Timer::Poll => {
                    if self.ready.is_some() {
                        let id = self.id.clone();
                        self.sample(&id);
                    }
                }
                Timer::Resend(due) => self.give_back(due),
                Timer::Retire => self.drive_retire(),
                Timer::DrainDeadline => self.expire_drains(),
                Timer::Evicted => {
                    if !self.rt.closing() {
                        self.send_evicted()
                    }
                }
                Timer::Login => self.login_timer(),
                Timer::LoginDeadline => self.login_deadline(),
            }
        }
    }
}

fn take_purpose(p: &mut Purpose) -> Purpose {
    let copy = match &*p {
        Purpose::DialError { generation, .. } => Purpose::DialError {
            generation: *generation,
            reply: None,
        },
        Purpose::StartRelay { generation, .. } => Purpose::StartRelay {
            generation: *generation,
            reply: None,
        },
        Purpose::Sample {
            instance,
            birth,
            generation,
            round,
            ticket,
        } => Purpose::Sample {
            instance: instance.clone(),
            birth: *birth,
            generation: *generation,
            round: *round,
            ticket: *ticket,
        },
        Purpose::Start { instance, retried } => Purpose::Start {
            instance: instance.clone(),
            retried: *retried,
        },
        Purpose::Stop { instance } => Purpose::Stop {
            instance: instance.clone(),
        },
        Purpose::Logout { instance } => Purpose::Logout {
            instance: instance.clone(),
        },
        Purpose::Use { op } => Purpose::Use { op: *op },
        Purpose::LoginUrl => Purpose::LoginUrl,
        Purpose::MarkerRead {
            generation,
            control,
        } => Purpose::MarkerRead {
            generation: *generation,
            control: control.clone(),
        },
        Purpose::MarkerWrite { generation } => Purpose::MarkerWrite {
            generation: *generation,
        },
        Purpose::Retire(c) => Purpose::Retire(*c),
        Purpose::Evicted(epoch) => Purpose::Evicted(*epoch),
    };
    std::mem::replace(p, copy)
}

fn is_retire_call(r: &Rec) -> bool {
    matches!(r.purpose, Purpose::Retire(_) | Purpose::Evicted(_))
}

/// The code a failed call gives its waiter.
pub(super) fn failure(how: Settlement) -> NetCode {
    match how {
        Settlement::Error(code) => code,
        Settlement::NotExecuted => NetCode::Busy,
        Settlement::Overdue => NetCode::Timeout,
        Settlement::Failed | Settlement::Done(_) => NetCode::Internal,
    }
}
