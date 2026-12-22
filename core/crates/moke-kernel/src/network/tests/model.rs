// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The real executors without tasks. Only the driver can dequeue a message,
//! advance time, change a catalog entry or complete a bridge request.
use super::login::{PAGE, Steps, draft};
use super::*;
use crate::network::{
    Lease, LoginDraft, LoginError, LoginView, RelayLease, Runtime,
    actor::{self, Actor, Inbox, Now, Purpose},
};
use crate::store::StoreStatus;
use moke_domain::network::due::Stage;
use moke_domain::network::login::{Attempt, Flow, LIFETIME, Stage as LoginStage};
use moke_domain::network::machine::{Marker, NetKind, NodeState, Phase};
use std::{
    cell::RefCell,
    future::Future,
    pin::Pin,
    rc::Rc,
    task::{Context, Poll, Waker},
};

type Job<T> = Pin<Box<dyn Future<Output = T>>>;
fn poll<T>(f: &mut Job<T>) -> Poll<T> {
    f.as_mut().poll(&mut Context::from_waker(Waker::noop()))
}
fn begin<T>(f: impl Future<Output = T> + 'static) -> Job<T> {
    let mut job: Job<T> = Box::pin(f);
    assert!(poll(&mut job).is_pending());
    job
}

/// The attempt the kernel owns, until it ends.
fn open_attempt(a: &Actor) -> Option<u64> {
    let state = a.attempt.as_ref()?.state();
    state.stage().map(|_| state.attempt())
}

#[derive(Default)]
struct ModelClock(AtomicU64, AtomicU64);
impl ModelClock {
    fn set(&self, seconds: u64) {
        self.0.store(seconds, Ordering::SeqCst);
    }
}
impl crate::clock::Clock for ModelClock {
    fn sample(&self) -> crate::clock::Sample {
        let runnable = Duration::from_secs(self.0.load(Ordering::SeqCst));
        crate::clock::Sample {
            runnable,
            elapsed: runnable + Duration::from_secs(self.1.load(Ordering::SeqCst)),
        }
    }
}

struct Lab {
    net: Network,
    bridge: Arc<FakeBridge>,
    catalog: Arc<TestCatalog>,
    lanes: [(Actor, Inbox); 2],
    answered: HashSet<u64>,
    admissions: HashSet<u64>,
    processed: HashSet<u64>,
    clock: Arc<ModelClock>,
    issued: Vec<usize>,
    returns: HashMap<u64, usize>,
    sent: tokio::sync::watch::Receiver<usize>,
    stages: HashMap<u64, u8>,
    /// Tasks of logins whose storage steps succeed at once.
    tasks: Vec<Job<()>>,
    /// The login attempts, and the page requests of each.
    owned: HashMap<u64, Vec<u64>>,
    /// Requests that certainly never ran.
    unran: HashSet<u64>,
    /// The generation each status sample was sent for, and the attempt whose
    /// node it looked at.
    sampled: HashMap<u64, (u64, Option<u64>)>,
    /// Samples that complete nothing: they returned while nothing could be
    /// admitted, or were the first after a login logged its node out.
    barred: HashSet<u64>,
    /// The first sample after the logout of a login, and that login.
    judged: HashMap<u64, u64>,
    /// The logouts asked for by a login, and that login.
    logouts: HashMap<u64, u64>,
    /// The login whose logout ended, until the node is sampled again.
    logged_out: Option<u64>,
    /// What the open attempt showed after the step before.
    shown: Option<LoginView>,
    /// When each owned attempt runs out of time.
    deadlines: Rc<RefCell<HashMap<u64, Duration>>>,
    completed: Option<u64>,
    /// An attempt logged its node out while it waited for the browser; one
    /// outlived its deadline until a resume settled it; one ended because an
    /// edit stopped its node; a use started one.
    reached: [bool; 4],
}
impl Lab {
    /// Known to be logged in.
    fn new() -> Self {
        let mut lab = Self::unread();
        lab.log_in();
        lab
    }
    fn log_in(&mut self) {
        let a = &mut self.lanes[0].0;
        assert!(a.select_kind(NetKind::Tailnet));
        a.m.marker = Marker::Present;
        a.publish();
    }
    fn unread() -> Self {
        let net = Network::with_scope(GoScope::new());
        let bridge = Arc::new(FakeBridge::new());
        let lineage = Arc::new(AtomicU64::new(1));
        let catalog = Arc::new(TestCatalog {
            lists: Default::default(),
            reads: Default::default(),
            records: Mutex::new(HashMap::from([
                ("t".into(), tailnet("t")),
                ("q".into(), proxy("q", 1)),
            ])),
            lineage: lineage.clone(),
            unreadable: Default::default(),
            meanwhile: Default::default(),
            unsettled: Default::default(),
        });
        let clock = Arc::new(ModelClock::default());
        let (rt, _) = Runtime::build(
            Bind {
                root: NET_ROOT,
                bridge: bridge.clone(),
                catalog: catalog.clone(),
                clock: clock.clone(),
                lineage,
                handle: tokio::runtime::Handle::current(),
                model: String::new(),
                instance: 1,
            },
            net.hub.scope.take().unwrap(),
            net.hub.files.clone(),
            net.hub.board.clone(),
        );
        rt.listed.send_replace(crate::network::Listing::Ready);
        *net.hub.bound.lock().unwrap() = Some(rt.clone());
        let lanes = ["t", "q"].map(|id| {
            let (a, r, rx) = actor::build(rt.clone(), id.into());
            rt.actors.lock().unwrap().insert(id.into(), r);
            (a, rx)
        });
        Self {
            net,
            sent: bridge.subscribe(),
            bridge,
            catalog,
            lanes,
            answered: HashSet::new(),
            admissions: HashSet::new(),
            processed: HashSet::new(),
            clock,
            stages: HashMap::new(),
            tasks: vec![],
            owned: HashMap::new(),
            unran: HashSet::new(),
            sampled: HashMap::new(),
            barred: HashSet::new(),
            judged: HashMap::new(),
            logouts: HashMap::new(),
            logged_out: None,
            shown: None,
            deadlines: Rc::default(),
            completed: None,
            reached: [false; 4],
            issued: vec![],
            returns: HashMap::new(),
        }
    }
    fn step(&mut self, lane: usize, receipt: bool) -> bool {
        let before = *self.sent.borrow();
        let (a, rx) = &mut self.lanes[lane];
        if receipt {
            let Ok(msg) = rx.settle.try_recv() else {
                return false;
            };
            if let Some(rec) = a.records.get(&msg.due)
                && rec.r.stage == Stage::Returning
                && rec.r.call == Some(msg.serial)
                && matches!(msg.settle, Settle::Answer(NetAnswer::Reply(NetReply::Done)))
            {
                let count = self.returns.entry(msg.due).or_default();
                *count += 1;
                assert_eq!(*count, 1, "multiple successful returns for {}", msg.due);
            }
            let serial = msg.serial;
            let admitted = msg.settle == Settle::Admitted;
            let answer = matches!(msg.settle, Settle::Answer(_));
            if answer && let Some(attempt) = self.logouts.remove(&serial) {
                self.logged_out = Some(attempt);
            }
            a.receive(Ok(msg));
            if admitted {
                self.admissions.insert(serial);
            }
            if answer {
                assert!(self.admissions.contains(&serial));
                self.processed.insert(serial);
            }
        } else if let Ok(msg) = rx.now.try_recv() {
            a.receive(Err(msg))
        } else {
            return false;
        }
        // As the executor does before it waits again.
        a.publish();
        self.after_step(lane, before);
        true
    }
    fn after_step(&mut self, lane: usize, before: usize) {
        let a = &self.lanes[lane].0;
        let owned = open_attempt(a);
        let late = owned.is_some_and(|attempt| {
            let mut deadlines = self.deadlines.borrow_mut();
            a.elapsed() >= *deadlines.entry(attempt).or_insert(a.elapsed() + LIFETIME)
        });
        self.reached[1] |= late;
        if lane == 0 {
            // Out of time, how its steps end changes nothing it shows.
            let view = a.attempt.as_ref().and_then(|o| o.view());
            if let (Some(view), Some(before)) = (view, self.shown)
                && view.attempt == before.attempt
                && a.elapsed() >= self.deadlines.borrow()[&view.attempt]
            {
                assert_eq!(view, before);
            }
            self.reached[2] |= view.is_none()
                && self.shown.is_some_and(|v| v.failure.is_none())
                && a.m.retire.is_none()
                && a.m.instance("t").is_none()
                && a.m.fence > 0;
            self.shown = view;
        }
        for serial in before + 1..=*self.sent.borrow() {
            assert_eq!(serial, self.issued.len() + 1);
            self.issued.push(lane);
            let call = self.bridge.call(serial as u64).unwrap();
            if matches!(call, NetCall::StartNode { .. } | NetCall::Logout { .. })
                && a.m.retire.is_none()
            {
                assert_eq!(a.m.fence, 0);
                assert!(!a.m.fault && a.rt.admitting());
            }
            if matches!(
                call,
                NetCall::OpenDial { .. }
                    | NetCall::OpenRelay { .. }
                    | NetCall::Resolve { .. }
                    | NetCall::LoginUrl { .. }
                    | NetCall::StartLocalRelay { .. }
                    | NetCall::DialError { .. }
                    | NetCall::Peers { .. }
                    | NetCall::StartProxy { .. }
            ) {
                assert_eq!(a.gates.fences.load(Ordering::SeqCst), 0);
                assert!(a.m.retire.is_none() && !a.m.fault && a.rt.admitting());
            }
            // Only a login and a cleanup start the node of a network that is
            // not known to be logged in.
            if is("StartNode")(&call) && a.m.retire.is_none() && !a.login_starts() {
                assert_eq!(a.m.marker, Marker::Present);
                self.reached[3] = true;
            }
            let serial = serial as u64;
            match call {
                NetCall::Status { instance } => {
                    let sent = a.sampling.get(&instance).map(|c| &a.records[&c.due]);
                    let Some(Purpose::Sample { ticket, .. }) = sent.map(|r| &r.purpose) else {
                        panic!("a status nobody waits for")
                    };
                    // Later in the same step the login may already be over.
                    let hold = a.m.hold.as_ref().map(|h| (h.attempt, h.sampling));
                    let of = ticket.filter(|n| Some((*n, true)) == hold);
                    assert!(of.is_none() || !a.m.instance(&instance).unwrap().logout);
                    self.sampled.insert(serial, (a.m.generation, of));
                    let by = a.login.as_ref().map(|r| r.attempt);
                    if let Some(attempt) = self.logged_out.take().filter(|n| Some(*n) == by) {
                        self.barred.insert(serial);
                        self.judged.insert(serial, attempt);
                    }
                }
                // Out of time, an attempt may only learn how it ended.
                NetCall::StartNode { .. } | NetCall::Logout { .. }
                    if a.m.retire.is_none() && a.login.is_some() =>
                {
                    assert!(!late);
                    let stage = a.attempt.as_ref().and_then(|o| o.state().stage());
                    let again = stage == Some(LoginStage::Browser);
                    // Looking again at a node never starts another one.
                    assert!(!again || is("Logout")(&call));
                    self.reached[0] |= again;
                    if is("Logout")(&call) {
                        let by = a.login.as_ref().unwrap().attempt;
                        self.logouts.insert(serial, by);
                    }
                }
                // An attempt asks for its page again only if the request
                // before certainly never ran.
                NetCall::LoginUrl { .. } => {
                    let attempt = a.m.hold.as_ref().unwrap().attempt;
                    assert!(a.m.login_current(attempt));
                    if let Some(asked) = self.owned.get_mut(&attempt) {
                        assert!(!late);
                        assert!(asked.iter().all(|s| self.unran.contains(s)));
                        asked.push(serial);
                    }
                }
                _ => {}
            }
        }
        self.audit();
        // Only a step publishes: the view may lag behind anything else.
        self.audit_view();
    }
    /// What views and checks are given comes from the latest start of the
    /// current identity: a status names the request it answered.
    fn audit_facts(&self) {
        let a = &self.lanes[0].0;
        let facts = a.facts();
        if facts.running {
            assert!(a.m.retire.is_none());
            let instance = a.m.instance("t").unwrap();
            assert_eq!(instance.generation, a.m.generation);
            assert_eq!(instance.phase, Phase::Running);
        }
        if let Some(status) = facts.status {
            assert!(facts.running);
            if let Ok(serial @ 1..) = u64::try_from(status.key_expiry - UNEXPIRED) {
                assert_eq!(self.sampled[&serial].0, a.m.generation);
                let start = self.bridge.find(is("StartNode")).pop().unwrap();
                assert!(serial > start, "{serial} before {start}");
            }
        }
    }
    /// A running node decides a login in the very step its sample returns:
    /// a sample sent for that attempt, and nothing else.
    fn audit_completion(&mut self) {
        let a = &self.lanes[0].0;
        let runs = a.facts().status.filter(|s| s.state == NodeState::Running);
        let of = runs.and_then(|s| {
            let serial = u64::try_from(s.key_expiry - UNEXPIRED).ok()?;
            Some((serial, self.sampled.get(&serial)?.1))
        });
        let owned = |n: &u64| self.owned.contains_key(n);
        if let Some((serial, sampled)) = of {
            if a.m.fence > 0 || !a.rt.admitting() {
                self.barred.insert(serial);
            }
            if let Some(sampled) = sampled.filter(owned)
                && !self.barred.contains(&serial)
            {
                assert_ne!(open_attempt(a), Some(sampled), "still open after {serial}");
            }
        }
        // The first sample after a logout ends the login unless it needs one.
        if let Some(s) = a
            .facts()
            .status
            .filter(|s| s.state != NodeState::NeedsLogin)
            && let Ok(serial) = u64::try_from(s.key_expiry - UNEXPIRED)
            && let Some(attempt) = self.judged.get(&serial)
            && self.owned.contains_key(attempt)
            && a.elapsed() < self.deadlines.borrow()[attempt]
        {
            assert_ne!(open_attempt(a), Some(*attempt), "still open after {serial}");
        }
        let completed = a.m.completed.as_ref().map(|c| c.attempt);
        if completed != self.completed
            && let Some(done) = completed.filter(owned)
        {
            assert!(runs.is_some());
            assert!(of.is_none_or(|(serial, sampled)| {
                sampled == Some(done) && !self.barred.contains(&serial)
            }));
        }
        self.completed = completed;
    }
    /// Nothing of an identity being retired is shown, whatever still runs.
    fn audit_view(&self) {
        for (a, _) in &self.lanes {
            let live = a.live.borrow();
            let current = |revision: &i32| {
                a.m.instances.iter().any(|i| {
                    i.revision == *revision
                        && i.phase == Phase::Running
                        && i.generation == a.m.generation
                })
            };
            assert!(a.m.retire.is_none() || live.proxies.is_empty());
            assert!(live.proxies.keys().all(current));
        }
    }
    /// An attempt that ended holds nothing any more.
    fn audit_attempt(&self) {
        let a = &self.lanes[0].0;
        let live = a.attempt.as_ref().map(|o| o.state());
        let started = live
            .filter(|s| matches!(s.stage(), Some(LoginStage::Starting | LoginStage::Browser)))
            .map(|s| s.attempt());
        for held in [
            a.m.hold.as_ref().map(|h| h.attempt),
            a.login.as_ref().map(|l| l.attempt),
        ]
        .into_iter()
        .flatten()
        {
            if self.owned.contains_key(&held) {
                assert_eq!(Some(held), started);
            }
        }
        if let Some(s) = live.filter(|s| s.stage() == Some(LoginStage::Browser)) {
            assert!(a.m.login_current(s.attempt()));
            // It waits for a node that is still there.
            assert!(a.m.instance("t").is_some());
        }
    }
    fn audit(&mut self) {
        let mut live = HashSet::new();
        for (a, _) in &self.lanes {
            a.audit();
            for (&id, rec) in &a.records {
                let rank = match rec.r.stage {
                    Stage::Registered => 0,
                    Stage::Review(n) => n,
                    Stage::Held => 5,
                    Stage::Returning => 6,
                    Stage::Settled => panic!("settled record retained"),
                };
                if rank == 5 && self.stages.get(&id) != Some(&5) {
                    assert_eq!(a.m.fence, 0);
                    assert!(a.m.retire.is_none());
                }
                assert!(live.insert(id));
                assert!(
                    self.stages
                        .insert(id, rank)
                        .is_none_or(|prior| prior <= rank)
                );
            }
        }
        for (id, rank) in &mut self.stages {
            if !live.contains(id) {
                if *rank == 6 {
                    assert_eq!(
                        self.returns.get(id),
                        Some(&1),
                        "disappeared without a confirmed return: {id}"
                    );
                }
                *rank = 7;
            }
        }
        self.lanes[0].0.rt.table.lock().unwrap().audit();
        self.audit_facts();
        self.audit_completion();
        self.audit_attempt();
    }
    fn pump(&mut self) {
        for _ in 0..512 {
            if !self.step_any() {
                self.tasks.retain_mut(|t| poll(t).is_pending());
                if !self.step_any() {
                    return;
                }
            }
        }
        panic!("executor did not yield");
    }
    fn step_any(&mut self) -> bool {
        self.step(0, false) || self.step(1, false) || self.step(0, true) || self.step(1, true)
    }
    fn next(&self, name: &str) -> u64 {
        self.bridge
            .find(is(name))
            .into_iter()
            .find(|id| !self.answered.contains(id))
            .unwrap_or_else(|| panic!("missing {name}"))
    }
    fn count(&self, name: &str) -> usize {
        self.bridge.find(is(name)).len()
    }
    fn reply(&mut self, name: &str, reply: NetReply) {
        let id = self.next(name);
        self.answered.insert(id);
        if reply == NetReply::NotExecuted {
            self.unran.insert(id);
        }
        assert!(self.bridge.reply(id, reply));
        self.pump()
    }
    fn ok(&mut self, name: &str) {
        self.reply(name, NetReply::Done)
    }
    fn route(&self, id: &str) -> Route {
        let grant = self.catalog.records.lock().unwrap()[id]
            .grant(self.catalog.lineage.load(Ordering::SeqCst));
        Route {
            catalog: self.catalog.clone(),
            grant,
            changed: Arc::default(),
            reviews: Arc::default(),
        }
    }
    fn holder(&self) -> Holder {
        Holder {
            root: ROOT,
            kind: HolderKind::Session,
            revoke: Arc::new(|| {}),
        }
    }
    fn dial(&self, id: &str) -> Job<Result<Lease, NetCode>> {
        let (net, mut r, h) = (self.net.clone(), self.route(id), self.holder());
        begin(async move { net.open_dial(h, r.grant.clone(), None, &mut r).await })
    }
    /// Starts a relay of the tailnet for a session in good standing.
    fn start(&self, relay: &Arc<RelayLease>) -> Job<Result<(), NetCode>> {
        let (relay, mut r) = (relay.clone(), self.route("t"));
        begin(async move {
            let (session, _live) = standing();
            let auth = RelayAuth::new(vec![7; 32]);
            relay.start_local(1234, auth, session, &mut r).await
        })
    }
    /// Login `n`, whose storage steps succeed at once, up to where its start
    /// steps are on their way to the executor.
    fn login(&mut self, n: u64, key: &str) {
        let rt = self.lanes[0].0.rt.clone();
        rt.board.number_from(n);
        let draft = LoginDraft {
            auth_key: Secret::new(key),
            ..draft("t")
        };
        let begun = rt.begin_attempt(Steps::new(&self.catalog, true), draft);
        let (_, task) = begun.ok().unwrap();
        let mut task: Job<()> = task;
        self.owned.insert(n, vec![]);
        while poll(&mut task).is_pending() {
            let state = self.lanes[0].0.attempt.as_ref().map(|o| o.state());
            let ready =
                |s: &&Attempt<_>| s.attempt() == n && s.stage() == Some(LoginStage::Starting);
            if state.filter(ready).is_some() || !self.step(0, false) {
                self.tasks.push(task);
                return;
            }
        }
    }
    /// What the start steps of login `n` came to: the page, nothing when it
    /// logged in, or why it ended. `None` while it goes on.
    fn came_to(&self, n: u64) -> Option<Result<String, NetCode>> {
        let a = &self.lanes[0].0;
        let Some(state) = a
            .attempt
            .as_ref()
            .map(|o| o.state())
            .filter(|s| s.attempt() == n)
        else {
            let done = a.m.completed.as_ref().is_some_and(|c| c.attempt == n);
            return Some(done.then(String::new).ok_or(NetCode::Cancelled));
        };
        match state.failure() {
            Some(LoginError::Net(code)) => Some(Err(*code)),
            Some(LoginError::InUse) => Some(Err(NetCode::Busy)),
            Some(LoginError::Store(status)) => panic!("{status:?}"),
            None => state.url(n, false, a.elapsed()).map(Ok),
        }
    }
    fn retire(&self, local: bool) -> Job<Retired> {
        let net = self.net.clone();
        begin(async move { net.retire(STORE, "t", Some(tailnet("t")), 2, local).await })
    }
    fn running(&mut self) {
        self.log_in();
        let mut d = self.dial("t");
        self.pump();
        self.ok("StartNode");
        self.reply("Status", running(0));
        self.reply("OpenDial", dial("held"));
        assert!(matches!(poll(&mut d), Poll::Ready(Ok(_))));
        self.pump();
        self.ok("CancelDial");
    }
    fn advance(&mut self, seconds: u64, suspended: bool) {
        let clock = if suspended {
            &self.clock.1
        } else {
            &self.clock.0
        };
        clock.fetch_add(seconds, Ordering::SeqCst);
        for lane in 0..self.lanes.len() {
            let before = *self.sent.borrow();
            self.lanes[lane].0.fire_due();
            self.after_step(lane, before);
        }
    }
    fn advance_clock(&mut self, secs: u64) {
        self.advance(secs, false);
        self.pump()
    }
    fn full(&mut self) -> Vec<Job<Result<Lease, NetCode>>> {
        let mut jobs = vec![self.dial("q")];
        self.pump();
        self.ok("StartProxy");
        for _ in 1..8 {
            jobs.push(self.dial("q"));
            self.pump();
        }
        jobs
    }
}

#[tokio::test(start_paused = true)]
async fn probing_keeps_admission_closed() {
    let mut l = Lab::new();
    let fence = l.net.fence("t");
    let mut retirement = l.retire(true);
    l.pump();
    l.advance_clock(5);
    assert_eq!(poll(&mut retirement), Poll::Ready(Retired::Unfinished));
    drop(fence);
    let _d = l.dial("t");
    l.pump();
    assert_eq!(l.count("StartNode"), 0);
}

#[tokio::test(start_paused = true)]
async fn an_old_count_does_not_stop_a_replacement() {
    let mut l = Lab::new();
    l.running();
    let mut r = l.retire(false);
    l.pump();
    l.ok("RetireWrite");
    l.reply("Leases", NetReply::Count(0));
    l.ok("Logout");
    l.advance_clock(2);
    for name in ["Stop", "MarkerClear", "StateDelete", "RetireClear"] {
        l.ok(name);
    }
    assert!(matches!(poll(&mut r), Poll::Ready(Retired::Cleared { .. })));
    l.log_in();
    let d = l.dial("t");
    l.pump();
    l.ok("StartNode");
    drop(d);
    l.pump();
    let rt = l.net.runtime().unwrap();
    let _reclaim = begin(async move { crate::network::reap::reclaim(&rt, "q").await });
    l.pump();
    l.reply("Leases", NetReply::Count(0));
    assert_eq!(l.count("Stop"), 1);
    assert_eq!(l.count("Status"), 2);
}

#[tokio::test(start_paused = true)]
async fn a_switch_rechecks_authority_when_granted_room() {
    let mut l = Lab::new();
    l.running();
    let _full = l.full();
    l.login(1, "key");
    l.pump();
    l.catalog
        .records
        .lock()
        .unwrap()
        .get_mut("t")
        .unwrap()
        .revision += 1;
    l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
    l.reply("OpenDial", dial("free"));
    assert_eq!(l.count("Stop"), 0);
    l.pump();
    assert_eq!(l.came_to(1), Some(Err(NetCode::RouteChanged)));
}

#[tokio::test(start_paused = true)]
async fn a_guard_cannot_start_a_revoked_relay() {
    let mut l = Lab::new();
    let (net, mut route, mut h) = (l.net.clone(), l.route("t"), l.holder());
    h.kind = HolderKind::Guard;
    let mut r = begin(async move {
        net.open_relay(h, route.grant.clone(), "target".into(), &mut route)
            .await
    });
    l.pump();
    l.ok("StartNode");
    l.reply("Status", running(0));
    l.reply("OpenRelay", NetReply::Port(1234));
    let Poll::Ready(Ok(relay)) = poll(&mut r) else {
        panic!()
    };
    let _retire = l.retire(true);
    l.pump();
    let mut start = l.start(&Arc::new(relay));
    l.pump();
    assert_eq!(l.count("StartLocalRelay"), 0);
    assert_eq!(poll(&mut start), Poll::Ready(Err(NetCode::Busy)));
}

// Every step is synchronous. The only source of choices is the replay word.
struct Walk {
    lab: Lab,
    jobs: Vec<Job<()>>,
    late: HashSet<u64>,
    fences: Vec<crate::network::Fence>,
    attempt: u64,
    trace: Vec<u8>,
    sent: tokio::sync::watch::Receiver<usize>,
    steps: Arc<Steps>,
    logins: bool,
    /// The auth key the next login of the kernel's own is given.
    key: &'static str,
    /// What the node is found in: `Expired` runs with an expired key.
    node: &'static str,
    /// Pages handed out: for which attempt, and whether unasked.
    opened: Arc<Mutex<Vec<(u64, bool, String)>>>,
    seen: Arc<AtomicU64>,
}

/// The actions of a walk that is mostly about logins, some more likely than
/// others so that attempts live long enough to get somewhere.
const LOGINS: [u8; 59] = [
    66, 66, 66, //
    0, 4, 8, 12, 16, 17, 20, 25, 28, 29, 30, 31, 32, 37, 42, 44, 44, 44, 45, 45, 45, 47, 48, 50,
    53, 54, 54, 54, 58, 58, 58, 58, 58, 60, 60, 60, 60, 61, 61, 61, 61, 61, 62, 62, 64, 64, 64, 64,
    64, 64, 64, 64, 64, 64, 64, 64,
];
/// A key expiry far ahead; the request number is added to it.
const UNEXPIRED: i64 = 4_000_000_000;

/// A status answer that names the request it answers.
fn sampled(state: &str, leases: u32, serial: u64) -> NetReply {
    let key = state == "Running";
    let expiry = UNEXPIRED + serial as i64;
    NetReply::Json(format!(
        r#"{{"state":"{state}","keyExpiry":{expiry},"haveNodeKey":{key},"leases":{leases}}}"#
    ))
}

impl Walk {
    fn new() -> Self {
        let lab = Lab::unread();
        let sent = lab.bridge.subscribe();
        Self {
            steps: Steps::new(&lab.catalog, false),
            logins: false,
            key: "",
            node: "Running",
            opened: Arc::default(),
            seen: Arc::default(),
            lab,
            sent,
            jobs: vec![],
            late: HashSet::new(),
            fences: vec![],
            attempt: 0,
            trace: vec![],
        }
    }
    fn add(&mut self, f: impl Future<Output = ()> + 'static) {
        let mut f: Job<()> = Box::pin(f);
        if poll(&mut f).is_pending() {
            self.jobs.push(f)
        }
    }
    fn answer(&mut self, index: u64, outcome: u8) -> bool {
        let last = *self.sent.borrow() as u64;
        let l = &mut self.lab;
        let Some(id) = (0..last)
            .map(|i| (index + i) % last + 1)
            .find(|s| !l.answered.contains(s))
        else {
            return false;
        };
        self.answer_request(id, outcome)
    }
    fn answer_request(&mut self, id: u64, outcome: u8) -> bool {
        let l = &mut self.lab;
        if outcome == 1 && self.late.insert(id) {
            return l.bridge.settle(id, Settle::Overdue);
        }
        assert!(l.answered.insert(id));
        if outcome == 4 || (outcome == 2 && !self.late.contains(&id)) {
            l.unran.insert(id);
        }
        match outcome {
            2 if !self.late.contains(&id) => l.bridge.settle(id, Settle::Undelivered),
            3 => l.bridge.settle(id, Settle::Answer(NetAnswer::Failed)),
            4 => l.bridge.reply(id, NetReply::NotExecuted),
            5 => l.bridge.error(id, "BUSY"),
            6 => l.bridge.error(id, "LIMIT"),
            _ => {
                let call = l.bridge.call(id).unwrap();
                let reply = match &call {
                    NetCall::OpenDial { .. } => dial(&format!("u{id}")),
                    NetCall::OpenRelay { .. } => NetReply::Port(1234),
                    NetCall::StartLocalRelay { .. } => NetReply::Done,
                    NetCall::Resolve { target, .. } => NetReply::Text(target.clone()),
                    NetCall::Peers { .. } => NetReply::Json("[]".into()),
                    NetCall::DialError { .. } => NetReply::Text(String::new()),
                    NetCall::LoginUrl { .. } => NetReply::Text(format!("{PAGE}/{id}")),
                    NetCall::Status { .. } if outcome == 7 => sampled("NeedsLogin", 0, id),
                    NetCall::Status { .. } if outcome == 8 => sampled("Starting", 0, id),
                    NetCall::Status { .. } if outcome == 9 => sampled("Running", 1, id),
                    NetCall::Status { .. } if outcome == 10 => grants::expired(),
                    NetCall::Status { .. } if self.node == "Expired" => grants::expired(),
                    NetCall::Status { .. } => sampled(self.node, 0, id),
                    NetCall::Logout { .. } => {
                        self.node = "NeedsLogin";
                        NetReply::Done
                    }
                    NetCall::StateExists { .. } if outcome == 7 => NetReply::Exists(true),
                    NetCall::MarkerRead { .. } => NetReply::Exists(id.is_multiple_of(2)),
                    _ => routine(&call).unwrap(),
                };
                l.bridge.reply(id, reply)
            }
        }
    }
    /// A login the kernel owns: its task is polled like any other job, and
    /// the form that began it may leave.
    fn own_login(&mut self, form: bool) {
        self.attempt += 1;
        let rt = self.lab.lanes[0].0.rt.clone();
        rt.board.number_from(self.attempt);
        let draft = LoginDraft {
            auth_key: Secret::new(self.key),
            ..draft("t")
        };
        let Ok((saved, task)) = rt.begin_attempt(self.steps.clone(), draft) else {
            return;
        };
        self.lab.owned.insert(self.attempt, vec![]);
        self.add(task);
        if form {
            self.add(async move {
                let _ = saved.await;
            });
        }
    }
    /// Ends the oldest storage step `name` still wanted.
    fn answer_step(&mut self, name: &str, outcome: u8) -> bool {
        let config = self.lab.catalog.records.lock().unwrap()["t"].clone();
        while let Some(tx) = self.steps.take(name) {
            if tx.is_closed() {
                continue;
            }
            let _ = tx.send(match outcome {
                1 => StoreStatus::Conflict.into(),
                2 => StoreStatus::Cancelled.into(),
                3 if name == "prepare" => Steps::prepared(&proxy("t", 1)),
                _ if name == "prepare" => Steps::prepared(&config),
                _ => Steps::saved("t"),
            });
            return true;
        }
        false
    }
    /// Everything a login of the kernel's own needs from storage succeeds.
    fn settle_login(&mut self) {
        for _ in 0..8 {
            self.lab.pump();
            self.jobs.retain_mut(|f| poll(f).is_pending());
            self.answer_step("save", 0);
            self.answer_step("prepare", 0);
        }
    }
    fn step(&mut self, word: u64) {
        let action = if self.logins {
            LOGINS[(word % LOGINS.len() as u64) as usize]
        } else {
            (word % 67) as u8
        };
        self.trace.push(action);
        let lane = (word >> 8) as usize % 2;
        let id = ["t", "q"][lane];
        let i = word >> 12;
        let net = self.lab.net.clone();
        let rt = self.lab.lanes[0].0.rt.clone();
        let ix = (i as usize) % self.jobs.len().max(1);

        match action {
            0..=7 => {
                self.lab.step(lane, action < 4);
            }
            8..=14 => {
                self.answer(i, if action < 12 { 0 } else { 1 + (i % 10) as u8 });
            }
            15 => self.lab.pump(),
            16 if !self.jobs.is_empty() => {
                drop(self.jobs.swap_remove(ix));
            }
            17..=19 => self.jobs.retain_mut(|f| poll(f).is_pending()),
            20 | 21 if self.jobs.len() < 12 => {
                let mut r = self.lab.route(id);
                let h = self.lab.holder();
                self.add(async move {
                    if let Ok(lease) = net.open_dial(h, r.grant.clone(), None, &mut r).await {
                        if i.is_multiple_of(2) {
                            let _connection = lease.complete(true);
                        } else if i.is_multiple_of(3) {
                            let _ = net.dial_error(&lease).await;
                        }
                    }
                });
            }
            22 if self.jobs.len() < 12 => {
                let mut r = self.lab.route(id);
                let h = self.lab.holder();
                self.add(async move {
                    if let Ok(relay) = net
                        .open_relay(h, r.grant.clone(), "target".into(), &mut r)
                        .await
                    {
                        let (session, _live) = standing();
                        let auth = RelayAuth::new(vec![7; 32]);
                        let _ = relay.start_local(1234, auth, session, &mut r).await;
                    }
                });
            }
            23 if self.jobs.len() < 12 => {
                let mut r = self.lab.route(id);
                self.add(async move {
                    let _ = net.resolve(r.grant.clone(), "target", 22, &mut r).await;
                });
            }
            24 if self.jobs.len() < 12 => {
                self.attempt += 1;
                self.lab
                    .login(self.attempt, if lane == 0 { "" } else { "key" });
            }
            25 => net.cancel_attempt("t", self.attempt),
            26 => self.fences.push(net.fence(id)),
            27 => {
                self.fences.pop();
            }
            28 if self.jobs.len() < 12 => {
                let c = self.lab.catalog.records.lock().unwrap()[id].clone();
                self.add(async move {
                    let _ = net.retire(STORE, id, Some(c), i, i.is_multiple_of(2)).await;
                });
            }
            29 => {
                self.lab.catalog.lineage.fetch_add(1, Ordering::SeqCst);
            }
            30 => {
                self.lab
                    .catalog
                    .records
                    .lock()
                    .unwrap()
                    .get_mut(id)
                    .unwrap()
                    .revision += 1;
                self.lab.catalog.lineage.fetch_add(1, Ordering::SeqCst);
            }
            31 => {
                let _ = self.lab.lanes[lane].0.to_self.send(Now::Tick);
            }
            32 if self.jobs.len() < 12 => self.add(async move {
                let _ = net.resumed(vec![id.into()]).await;
            }),
            33 if self.jobs.len() < 12 => self.add(async move {
                crate::network::reap::reclaim(&rt, id).await;
            }),
            34 if self.jobs.len() < 12 => self.add(async move {
                let _ = net.live(vec![id.into()], true).await;
            }),
            35 => net.seal_holder(ROOT),
            36 => net.path_changed(),
            37..=39 => self.lab.advance([1, 5, 20, 600][i as usize % 4], false),
            40 => self.lab.change_control(),
            41 => self.lab.advance([60, 600, 1800][i as usize % 3], true),
            42 if self.jobs.len() < 12 => {
                if let Some(s) = self
                    .lab
                    .bridge
                    .find(is("Status"))
                    .into_iter()
                    .find(|s| !self.lab.answered.contains(s))
                {
                    self.answer_request(s, 10);
                }
            }
            43 if self.jobs.len() < 12 => {
                for _ in 0..9 {
                    let job = self.lab.dial("q");
                    self.add(async move {
                        let _ = job.await;
                    });
                    self.lab.pump();
                }
            }
            44 => self.lab.advance(20, false),
            45 | 46 if self.jobs.len() < 12 => {
                self.key = if i.is_multiple_of(5) { "key" } else { "" };
                self.own_login(i.is_multiple_of(2));
            }
            48 => net.cancel_login("t"),
            47 | 49..=52 => {
                let outcome = if i % 16 < 13 { 0 } else { (i % 16 - 12) as u8 };
                if !self.answer_step("prepare", outcome) {
                    self.answer_step("save", outcome);
                }
            }
            53 => self.add(async move { net.watch(i.is_multiple_of(3)).await }),
            54 | 55 if self.jobs.len() < 12 => {
                let auto = !i.is_multiple_of(4);
                let attempt = self.attempt.saturating_sub(i % 2);
                let opened = self.opened.clone();
                let deadline = self.lab.deadlines.borrow().get(&attempt).copied();
                let late = deadline.is_some_and(|d| rt.sample().elapsed >= d);
                self.add(async move {
                    if let Some(page) = net.login_url("t", attempt, auto).await {
                        assert!(!late, "a page after the deadline");
                        opened.lock().unwrap().push((attempt, auto, page));
                    }
                });
            }
            56 if self.jobs.len() < 12 => {
                let seen = self.seen.clone();
                self.add(async move {
                    let after = seen.load(Ordering::SeqCst);
                    let changes = net.changes(after).await;
                    assert!(changes.version > after || after == 0);
                    assert_eq!(changes.networks.len(), 2);
                    seen.fetch_max(changes.version, Ordering::SeqCst);
                });
            }
            // An edit of the control server is given up once the old node was
            // checked, and perhaps stopped.
            66 if self.jobs.len() < 12 => {
                let config = self.lab.catalog.records.lock().unwrap()["t"].clone();
                let lineage = self.lab.catalog.lineage.load(Ordering::SeqCst);
                let fence = net.fence("t");
                self.add(async move {
                    let _ = net.prepare_control(config, lineage).await;
                    drop(fence);
                });
            }
            57 if self.jobs.len() < 12 => self.add(async move {
                let _ = net.preflight(id).await;
            }),
            60 => {
                let nodes = ["Running", "NeedsLogin", "Starting", "Expired"];
                self.node = nodes[i as usize % if self.logins { 4 } else { 2 }];
            }
            61 => {
                let asked = self.lab.bridge.find(is("LoginUrl"));
                if let Some(s) = asked.into_iter().find(|s| !self.lab.answered.contains(s)) {
                    self.answer_request(s, if i.is_multiple_of(2) { 4 } else { 0 });
                }
            }
            // Everything that can run does, and may be answered at once.
            62..=65 => {
                for _ in 0..4 {
                    if action > 63 {
                        self.answer(0, 0);
                        self.answer(0, 0);
                    }
                    self.lab.pump();
                    self.jobs.retain_mut(|f| poll(f).is_pending());
                    self.answer_step("save", 0);
                    self.answer_step("prepare", 0);
                }
            }
            // Two seconds for the sampler.
            58 | 59 => self.lab.advance(2, false),
            _ => {}
        }
        self.lab.audit();
        {
            let mut unasked = HashSet::new();
            for (attempt, auto, page) in self.opened.lock().unwrap().iter() {
                assert!(!auto || unasked.insert(*attempt), "opened by itself twice");
                let asked = &self.lab.owned[attempt];
                let own = |s: &u64| *page == format!("{PAGE}/{s}");
                assert!(asked.iter().any(own), "{page} is not of {attempt}");
            }
        }
    }
    fn finish(&mut self) {
        self.node = "Running";
        // Keep all live subscriptions until each actually answers. Dropping
        // them here would let a lost sender masquerade as a clean shutdown.
        for round in 0..320 {
            // A view that is up to date waits for a change.
            self.lab.net.stored();
            self.lab.pump();
            self.jobs.retain_mut(|f| poll(f).is_pending());
            if self.jobs.is_empty() && self.lab.tasks.is_empty() {
                break;
            }
            self.lab.pump();
            // Logins get the time to end by themselves first.
            if round == 160 {
                self.lab.net.cancel_login("t");
            }
            if !self.answer(0, 0) && !self.answer_step("save", 0) && !self.answer_step("prepare", 0)
            {
                self.lab.advance(1, false);
            }
        }
        assert!(
            self.jobs.is_empty(),
            "{} subscribers never answered",
            self.jobs.len()
        );
        self.fences.clear();
        self.lab.net.cancel_login("t");
        let net = self.lab.net.clone();
        self.add(async move { net.watch(false).await });
        for _ in 0..96 {
            self.lab.pump();
            if self.answer(0, 0) {
                continue;
            }
            if self.lab.lanes.iter().all(|(a, _)| a.drained())
                && self.lab.lanes[0].0.rt.table.lock().unwrap().idle()
            {
                return;
            }
            self.lab.advance(601, false);
            for (actor, _) in &mut self.lab.lanes {
                let _ = actor.to_self.send(Now::Tick);
            }
            self.lab.pump();
            if self.lab.lanes.iter().all(|(a, _)| a.drained())
                && self.lab.lanes[0].0.rt.table.lock().unwrap().idle()
            {
                return;
            }
        }
        for (a, _) in &self.lab.lanes {
            eprintln!(
                "{} records {} pending {} retire {:?} fault {} instances {:?}",
                a.id,
                a.records.len(),
                a.waiting.len(),
                a.m.retire,
                a.m.fault,
                a.m.instances
            );
        }
        panic!("unfinished requests after draining");
    }
}

#[tokio::test(start_paused = true)]
async fn replay_bounded_walks() {
    tokio::task::unconstrained(async {
        // Walks in which a login of the kernel's own completed, asked again
        // after a request that never ran, had its page opened by itself,
        // logged its node out late, outlived its deadline for a while, or
        // ended with a node an edit had stopped.
        let mut hits = [0u32; 7];
        for seed in 1..=2000u64 {
            let mut w = Walk::new();
            w.logins = seed.is_multiple_of(3);
            if seed.is_multiple_of(2) {
                w.node = "NeedsLogin";
            }
            let mut x = seed;
            let ok = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                for _ in 0..200 {
                    x ^= x << 13;
                    x ^= x >> 7;
                    x ^= x << 17;
                    w.step(x);
                }
                w.finish();
            }));
            assert!(ok.is_ok(), "seed {seed}, steps {:?}", w.trace);
            let owned = &w.lab.owned;
            let completed = w.lab.lanes[0].0.m.completed.as_ref();
            let reached = [
                completed.is_some_and(|c| owned.contains_key(&c.attempt)),
                owned.values().any(|asked| asked.len() > 1),
                !w.opened.lock().unwrap().is_empty(),
                w.lab.reached[0],
                w.lab.reached[1],
                w.lab.reached[2],
                w.lab.reached[3],
            ];
            for (hit, reached) in hits.iter_mut().zip(reached) {
                *hit += u32::from(reached);
            }
        }
        eprintln!(
            "completed, asked again, opened, logged out, overdue, stopped, dialled: {hits:?}"
        );
        assert!(hits.into_iter().all(|n| n > 0));
    })
    .await
}

#[derive(Clone, Copy, Debug)]
enum Lane {
    T,
    Q,
}
impl Lane {
    fn id(self) -> &'static str {
        match self {
            Self::T => "t",
            Self::Q => "q",
        }
    }
}
#[derive(Clone, Copy, Debug)]
enum Action {
    Dial(Lane),
    /// A login whose storage steps succeed at once.
    Login(&'static str),
    /// One whose storage steps wait.
    Own,
    /// A storage step of it ends well.
    Store(&'static str),
    Cancel,
    Retire,
    Fence(Lane),
    Unfence,
    Seal,
    Admit,
    Answer,
    Final,
    Inbox(Lane),
    Advance(u64),
    Suspend(u64),
    Revise,
    Resume,
    Reclaim,
    PollJobs,
    Pump,
}
impl Walk {
    fn target(&self, (lane, name, index): (Lane, &str, usize)) -> Option<u64> {
        self.lab
            .bridge
            .find(is(name))
            .into_iter()
            .filter(|s| self.lab.issued[*s as usize - 1] == lane as usize)
            .nth(index)
    }

    fn act(&mut self, a: Action, target: (Lane, &str, usize)) {
        use Action::*;
        let net = self.lab.net.clone();
        match a {
            Dial(lane) => {
                let job = self.lab.dial(lane.id());
                self.add(async move {
                    let _ = job.await;
                });
            }
            Login(key) => {
                self.attempt += 1;
                self.lab.login(self.attempt, key);
            }
            Own => self.own_login(true),
            Store(name) => {
                self.answer_step(name, 0);
            }
            Cancel => net.cancel_login("t"),
            Retire => {
                let job = self.lab.retire(true);
                self.add(async move {
                    let _ = job.await;
                });
            }
            Fence(lane) => self.fences.push(net.fence(lane.id())),
            Unfence => {
                self.fences.pop();
            }
            Seal => net.seal_holder(ROOT),
            Answer => {
                if let Some(id) = self.target(target)
                    && !self.lab.answered.contains(&id)
                {
                    assert!(self.answer_request(id, 0));
                }
            }
            Admit | Final => {
                if let Some(id) = self.target(target) {
                    // Preserve FIFO. An answer can have admissions ahead of it.
                    let lane = target.0 as usize;
                    for _ in 0..self.lab.lanes[lane].1.settle.len() {
                        if match a {
                            Admit => self.lab.admissions.contains(&id),
                            _ => {
                                self.lab.processed.contains(&id) || !self.lab.answered.contains(&id)
                            }
                        } {
                            break;
                        }
                        assert!(self.lab.step(lane, true));
                    }
                }
            }
            Inbox(lane) => {
                self.lab.step(lane as usize, false);
            }
            Advance(seconds) => self.lab.advance(seconds, false),
            Suspend(seconds) => self.lab.advance(seconds, true),
            Revise => self.lab.change_control(),
            Resume => self.add(async move {
                net.resumed(vec!["t".into(), "q".into()]).await;
            }),
            Reclaim => self.add(async move {
                crate::network::reap::reclaim(&net.runtime().unwrap(), "q").await;
            }),
            PollJobs => self.jobs.retain_mut(|job| poll(job).is_pending()),
            Pump => self.lab.pump(),
        }
        self.lab.audit();
    }
}

// All ten-step shuffles preserving both participants' internal order.
// An action whose specified request has not been sent yet is a no-op.
#[tokio::test(start_paused = true)]
async fn enumerate_mailbox_and_receipt_orders() {
    use Action::*;
    use Lane::*;
    tokio::task::unconstrained(async {
        let mut hits = [0u32; 8];
        for (start, (target, left, right)) in [
            (
                (T, "Status", 1),
                [Dial(T), Inbox(T), Admit, Answer, Final],
                [Fence(T), Retire, Inbox(T), Unfence, Seal],
            ),
            (
                (T, "StateExists", 0),
                [Retire, Inbox(T), Advance(5), Dial(T), Inbox(T)],
                [Admit, Answer, Final, Login(""), Pump],
            ),
            (
                (Q, "OpenDial", 0),
                [Login("key"), Inbox(T), Revise, Cancel, Pump],
                [Admit, Answer, Final, Inbox(T), PollJobs],
            ),
            (
                (T, "StartNode", 0),
                [Login(""), Inbox(T), Cancel, Login(""), Pump],
                [Admit, Answer, Final, Advance(20), PollJobs],
            ),
            (
                (Q, "StartProxy", 0),
                [Dial(Q), Inbox(Q), Admit, Answer, Final],
                [Dial(T), Inbox(T), Suspend(600), Resume, Reclaim],
            ),
            (
                (T, "StartNode", 0),
                [Admit, Answer, Final, PollJobs, Inbox(T)],
                [Cancel, Inbox(T), Own, Suspend(600), Inbox(T)],
            ),
            (
                (T, "LoginUrl", 0),
                [Admit, Answer, Final, Own, PollJobs],
                [Cancel, Retire, Inbox(T), Suspend(600), Inbox(T)],
            ),
            (
                (T, "MarkerRead", 0),
                [Admit, Answer, Final, PollJobs, Inbox(T)],
                [Fence(T), Inbox(T), Unfence, Retire, Inbox(T)],
            ),
        ]
        .into_iter()
        .enumerate()
        {
            for mut mask in (0..1024u16).filter(|m| m.count_ones() == 5) {
                let mut w = Walk::new();
                let mut ticket = None;
                match start {
                    0 => {
                        w.lab.log_in();
                        let mut d = w.lab.dial("t");
                        w.lab.pump();
                        w.lab.ok("StartNode");
                        w.lab.reply("Status", running(0));
                        w.lab.reply("OpenDial", dial("existing"));
                        let Poll::Ready(Ok(lease)) = poll(&mut d) else {
                            panic!()
                        };
                        ticket = Some(lease);
                    }
                    1 => {}
                    2 => {
                        w.lab.running();
                        for job in w.lab.full() {
                            w.add(async move {
                                let _ = job.await;
                            });
                        }
                    }
                    3 => {
                        w.act(Login(""), target);
                        w.lab.pump();
                    }
                    5 | 6 => {
                        w.act(Own, target);
                        for step in ["save", "prepare"] {
                            for step in [Store(step), PollJobs, Pump, PollJobs, Pump] {
                                w.act(step, target);
                            }
                        }
                        if start == 6 {
                            w.lab.ok("StartNode");
                            w.lab.reply("Status", node("NeedsLogin", false));
                        }
                    }
                    7 => w.act(Dial(T), target),
                    _ => w.lab.running(),
                }
                w.lab.pump();
                let mut a = left.into_iter();
                let mut b = right.into_iter();
                for _ in 0..10 {
                    w.act(
                        if mask & 1 == 0 { a.next() } else { b.next() }.unwrap(),
                        target,
                    );
                    mask >>= 1;
                }
                if w.target(target)
                    .is_some_and(|id| w.lab.processed.contains(&id))
                {
                    hits[start] += 1;
                }
                drop(ticket);
                w.finish();
            }
        }
        eprintln!("processed target replies before cleanup: {hits:?}");
        assert!(hits.into_iter().all(|n| n > 0));
    })
    .await
}

/// The answer of the check before connecting has what its read found: the
/// facts are published before whoever waited is told.
#[tokio::test(start_paused = true)]
async fn a_marker_is_published_before_its_reader_wakes() {
    let mut l = Lab::unread();
    let net = l.net.clone();
    let mut check = begin(async move { net.preflight("t").await.0 });
    l.pump();
    l.reply("MarkerRead", NetReply::Exists(true));
    let ok = moke_domain::network::view::Preflight::Ok;
    assert_eq!(poll(&mut check), Poll::Ready(ok));
}

/// The end of one marker read tells every use that waits for it.
#[tokio::test(start_paused = true)]
async fn one_marker_read_answers_every_use_waiting_for_it() {
    for present in [true, false] {
        let mut l = Lab::unread();
        let net = l.net.clone();
        let mut first = l.dial("t");
        let mut second = begin(async move { net.devices("t").await });
        l.pump();
        assert_eq!(l.lanes[0].0.uses.len(), 2);
        assert_eq!(l.count("MarkerRead"), 1);
        l.reply("MarkerRead", NetReply::Exists(present));
        // Only one of them can start the node; the other finds it starting.
        let code = if present {
            l.ok("StartNode");
            l.reply("Status", running(0));
            l.reply("OpenDial", dial("t"));
            assert!(matches!(poll(&mut first), Poll::Ready(Ok(_))));
            NetCode::Busy
        } else {
            let refused = Poll::Ready(Some(NetCode::NeedsLogin));
            assert_eq!(poll(&mut first).map(Result::err), refused);
            NetCode::NeedsLogin
        };
        assert_eq!(poll(&mut second).map(Result::err), Poll::Ready(Some(code)));
        assert_eq!(l.count("MarkerRead"), 1);
    }
}

/// An attempt whose number already ended never begins, and one whose task is
/// gone does not outlive it.
#[tokio::test(start_paused = true)]
async fn an_attempt_needs_a_current_number_and_its_task() {
    let mut w = Walk::new();
    let begin = |w: &mut Walk, attempt| {
        let (cues, kept) = tokio::sync::mpsc::unbounded_channel();
        let begin = crate::network::attempt::Msg::Begin { attempt, cues };
        let _ = w.lab.lanes[0].0.to_self.send(Now::Attempt(begin));
        w.lab.pump();
        kept
    };
    w.lab.lanes[0].0.gates.ended.store(1, Ordering::SeqCst);
    let _kept = begin(&mut w, 1);
    assert!(w.lab.lanes[0].0.attempt.is_none());
    let kept = begin(&mut w, 2);
    assert!(w.lab.lanes[0].0.attempt.is_some());
    drop(kept);
    let _ = w.lab.lanes[0].0.to_self.send(Now::Tick);
    w.lab.pump();
    assert!(w.lab.lanes[0].0.attempt.is_none());
}

/// The start steps of a replaced attempt may still be refused after the next
/// one began. That is no news about the next one.
#[tokio::test(start_paused = true)]
async fn a_refusal_of_a_replaced_attempt_says_nothing_about_the_next() {
    let mut w = Walk::new();
    let poll_all = |w: &mut Walk| w.jobs.retain_mut(|f| poll(f).is_pending());
    w.own_login(false);
    for step in ["save", "prepare"] {
        w.lab.pump();
        poll_all(&mut w);
        assert!(w.answer_step(step, 0));
        poll_all(&mut w);
    }
    w.lab.pump();
    // The next one begins before the task of the first asks to start.
    w.own_login(false);
    poll_all(&mut w);
    w.lab.pump();
    poll_all(&mut w);
    w.settle_login();
    assert_eq!(w.lab.count("StartNode"), 1);
    assert_eq!(open_attempt(&w.lab.lanes[0].0), Some(2));
}

/// Start steps that ended may be asked for again before their task heard of
/// it. What it hears then is about the ones that ended.
#[tokio::test(start_paused = true)]
async fn an_ended_look_does_not_undo_the_next_one() {
    let mut w = Walk::new();
    w.own_login(false);
    w.settle_login();
    w.lab.ok("StartNode");
    w.lab.advance_clock(20);
    w.lab.reply("Status", node("Starting", false));
    w.lab.advance_clock(2);
    w.lab.reply("Status", node("NeedsLogin", false));
    w.settle_login();
    // Refused after it looked, which already calls for the next look.
    let fence = w.lab.net.fence("t");
    w.lab.reply("Status", node("NeedsLogin", false));
    drop(fence);
    w.settle_login();
    w.lab.reply("Status", node("NeedsLogin", false));
    w.lab.reply("LoginUrl", NetReply::Text(PAGE.into()));
    let net = w.lab.net.clone();
    let mut take = begin(async move { net.login_url("t", 1, true).await });
    w.lab.pump();
    assert_eq!(poll(&mut take), Poll::Ready(Some(PAGE.into())));
    // Two samples found it out and two looks followed; nobody looks again.
    w.settle_login();
    assert_eq!(w.lab.count("Status"), 4);
}

/// An edit of the control server stops the node a login waits for, and is
/// then given up. The login has nothing left to wait for: it ends with the
/// node, and nothing it asked for before starts another one.
#[tokio::test(start_paused = true)]
async fn a_login_ends_with_the_node_it_waits_for() {
    let mut w = Walk::new();
    w.own_login(false);
    w.settle_login();
    w.lab.ok("StartNode");
    w.lab.advance_clock(20);
    w.lab.reply("Status", node("Starting", false));
    let fence = w.lab.net.fence("t");
    let net = w.lab.net.clone();
    let lineage = w.lab.catalog.lineage.load(Ordering::SeqCst);
    let mut edit = begin(async move { net.prepare_control(tailnet("t"), lineage).await });
    w.lab.pump();
    w.lab.reply("MarkerRead", NetReply::Exists(false));
    // This sample calls for the page; the task has not heard of it yet.
    w.lab.reply("Status", node("NeedsLogin", false));
    assert!(poll(&mut edit).is_pending());
    w.lab.pump();
    assert!(open_attempt(&w.lab.lanes[0].0).is_some());
    w.lab.ok("Stop");
    assert_eq!(poll(&mut edit), Poll::Ready(Ok(())));
    assert_eq!(open_attempt(&w.lab.lanes[0].0), None);
    drop(fence);
    w.settle_login();
    assert_eq!(w.lab.count("StartNode"), 1);
}

/// What the first sample after a logout shows is judged in the step it
/// returns in. A review of the route under way then does not put that off
/// until a later sample shows something else.
#[tokio::test(start_paused = true)]
async fn a_logout_is_judged_by_the_first_sample_after_it() {
    let mut w = Walk::new();
    w.own_login(false);
    w.settle_login();
    w.lab.ok("StartNode");
    w.lab.reply("Status", grants::expired());
    w.lab.ok("Logout");
    w.lab.catalog.lineage.fetch_add(1, Ordering::SeqCst);
    w.lab.reply("Status", running(0));
    let shown = |w: &Walk| w.lab.lanes[0].0.attempt.as_ref().and_then(|o| o.view());
    let failed = Some(LoginError::Net(NetCode::NotReady));
    assert_eq!(shown(&w).unwrap().failure, failed);
    let _ = w.lab.lanes[0].0.to_self.send(Now::Tick);
    w.lab.pump();
    w.lab.reply("Status", node("NeedsLogin", false));
    w.settle_login();
    assert_eq!(shown(&w).unwrap().failure, failed);
    assert_eq!(w.lab.count("LoginUrl"), 0);
    assert!(w.lab.lanes[0].0.m.completed.is_none());
}

/// The page is asked for on the latest sample: one that no longer needs
/// login while the request waits for room ends the login just the same.
#[tokio::test(start_paused = true)]
async fn a_later_sample_after_a_logout_is_judged_too() {
    let mut w = Walk::new();
    w.own_login(false);
    w.settle_login();
    w.lab.ok("StartNode");
    w.lab.reply("Status", grants::expired());
    w.lab.ok("Logout");
    let _full = w.lab.full();
    w.lab.reply("Status", node("NeedsLogin", false));
    assert_eq!(open_attempt(&w.lab.lanes[0].0), Some(1));
    let _ = w.lab.lanes[0].0.to_self.send(Now::Tick);
    w.lab.pump();
    w.lab.reply("OpenDial", dial("free"));
    // The room is there, and the sample under way comes first.
    assert_eq!(w.lab.count("LoginUrl"), 0);
    w.lab.reply("Status", node("Starting", false));
    w.settle_login();
    assert_eq!(open_attempt(&w.lab.lanes[0].0), None);
    assert_eq!(w.lab.count("LoginUrl"), 0);
}

/// Past its deadline an attempt sends nothing new and hands no page out,
/// even while a resume still samples its node. That sample alone decides
/// how it ends, whatever a page request still under way returns.
#[tokio::test(start_paused = true)]
async fn a_resume_past_the_deadline_only_looks() {
    for (waits, finished) in ["slot", "review", "page", "asked", "failed"]
        .map(|w| [(w, true), (w, false)])
        .concat()
    {
        let mut w = Walk::new();
        w.own_login(false);
        w.settle_login();
        w.lab.ok("StartNode");
        match waits {
            "slot" => {
                let full = w.lab.full();
                w.jobs.extend(full.into_iter().map(|job| {
                    let job: Job<()> = Box::pin(async move { drop(job.await) });
                    job
                }));
                w.lab.reply("Status", node("NeedsLogin", false));
            }
            "review" => {
                w.lab.catalog.lineage.fetch_add(1, Ordering::SeqCst);
                w.lab.reply("Status", node("NeedsLogin", false));
            }
            "page" => {
                w.lab.reply("Status", node("NeedsLogin", false));
                w.lab.reply("LoginUrl", NetReply::Text(PAGE.into()));
            }
            _ => w.lab.reply("Status", node("NeedsLogin", false)),
        }
        let pages = w.lab.count("LoginUrl");
        w.lab.clock.1.fetch_add(601, Ordering::SeqCst);
        let net = w.lab.net.clone();
        let _resumed = begin(async move { net.resumed(vec!["t".into()]).await });
        w.lab.pump();
        match waits {
            "slot" => w.lab.reply("OpenDial", dial("free")),
            "asked" => w.lab.reply("LoginUrl", NetReply::Text(PAGE.into())),
            "failed" => {
                let asked = w.lab.next("LoginUrl");
                w.lab.answered.insert(asked);
                assert!(w.lab.bridge.error(asked, "CONTROL_UNREACHABLE"));
            }
            _ => {}
        }
        w.settle_login();
        let shown = w.lab.lanes[0].0.attempt.as_ref().and_then(|o| o.view());
        let flow = shown.unwrap().flow;
        assert_eq!(flow != Flow::Busy, waits == "page", "{waits}: {flow:?}");
        assert_eq!(w.lab.count("LoginUrl"), pages, "{waits}");
        for auto in [true, false] {
            let net = w.lab.net.clone();
            let mut take = begin(async move { net.login_url("t", 1, auto).await });
            w.lab.pump();
            assert_eq!(poll(&mut take), Poll::Ready(None));
        }
        while w
            .lab
            .bridge
            .find(is("Status"))
            .iter()
            .all(|s| w.lab.answered.contains(s))
        {
            w.lab.reply("OpenDial", dial("free"));
        }
        w.lab.reply(
            "Status",
            if finished {
                running(0)
            } else {
                node("NeedsLogin", false)
            },
        );
        let a = &w.lab.lanes[0].0;
        assert!(a.attempt.is_none());
        assert_eq!(a.m.completed.is_some(), finished);
        assert_eq!(w.lab.count("LoginUrl"), pages);
    }
}

/// Nor does it replace the identity any more, once it gets the slot for it.
#[tokio::test(start_paused = true)]
async fn an_attempt_out_of_time_does_not_replace_the_identity() {
    for late in [false, true] {
        let mut w = Walk::new();
        w.lab.running();
        let _full = w.lab.full();
        w.key = "key";
        w.own_login(false);
        w.settle_login();
        assert_eq!(w.lab.count("Stop"), 0);
        if late {
            w.lab.clock.1.fetch_add(601, Ordering::SeqCst);
        }
        let net = w.lab.net.clone();
        let _resumed = begin(async move { net.resumed(vec!["t".into()]).await });
        w.lab.pump();
        w.lab.reply("OpenDial", dial("free"));
        w.settle_login();
        assert_eq!(w.lab.count("Stop"), usize::from(!late));
    }
}

/// A page called for by a later sample waits for room like any other call.
/// It is judged again when it gets it, and what changed meanwhile decides.
#[tokio::test(start_paused = true)]
async fn a_page_request_is_judged_again_when_granted_room() {
    for change in ["none", "cancel", "fence", "revision"] {
        let mut w = Walk::new();
        w.own_login(false);
        w.settle_login();
        w.lab.ok("StartNode");
        w.lab.advance_clock(20);
        w.lab.reply("Status", node("Starting", false));
        let stage = |w: &Walk| {
            let owned = w.lab.lanes[0].0.attempt.as_ref();
            owned.and_then(|o| o.state().stage())
        };
        assert_eq!(stage(&w), Some(LoginStage::Browser));
        w.lab.advance_clock(2);
        w.lab.reply("Status", node("NeedsLogin", false));
        // The start steps look for themselves before they ask.
        w.settle_login();
        let _full = w.lab.full();
        w.lab.reply("Status", node("NeedsLogin", false));
        assert_eq!(w.lab.count("LoginUrl"), 0, "{change}");
        let mut fence = None;
        match change {
            "cancel" => w.lab.net.cancel_login("t"),
            "fence" => fence = Some(w.lab.net.fence("t")),
            "revision" => w.lab.change_control(),
            _ => {}
        }
        w.lab.reply("OpenDial", dial("free"));
        w.settle_login();
        assert_eq!(w.lab.count("LoginUrl"), usize::from(change == "none"));
        let live = w.lab.lanes[0].0.attempt.as_ref().map(|o| o.state());
        match change {
            "cancel" => assert!(live.is_none()),
            "revision" => assert!(live.unwrap().failure().is_some()),
            _ => assert_eq!(stage(&w), Some(LoginStage::Browser)),
        }
        if fence.take().is_some() {
            w.lab.reply("OpenDial", dial("free"));
            w.lab.advance_clock(2);
            for _ in 0..2 {
                w.lab.reply("Status", node("NeedsLogin", false));
                w.settle_login();
            }
            assert_eq!(w.lab.count("LoginUrl"), 1);
        }
    }
}

#[tokio::test(start_paused = true)]
async fn cancellation_and_fencing_win_before_submission_or_delivery() {
    let mut l = Lab::new();
    drop(l.dial("q"));
    l.pump();
    assert_eq!(l.count("StartProxy"), 0);
    let mut full = l.full();
    let mut blocked = vec![];
    for _ in 0..actor::MAILBOX {
        blocked.push(l.dial("t"));
        l.pump();
    }
    assert!(l.lanes[0].0.records.is_empty());
    let (n, mut route, h) = (l.net.clone(), l.route("t"), l.holder());
    let mut extra: Job<_> =
        Box::pin(async move { n.open_dial(h, route.grant.clone(), None, &mut route).await });
    assert!(matches!(poll(&mut extra), Poll::Ready(Err(NetCode::Busy))));
    drop(blocked);
    l.pump();
    assert!(l.lanes[0].0.drained());
    let fence = l.net.fence("q");
    l.bridge.reply(l.next("OpenDial"), dial("late"));
    assert!(l.step(1, true));
    assert!(matches!(
        poll(&mut full[0]),
        Poll::Ready(Err(NetCode::Busy))
    ));
    assert_eq!(l.count("CancelDial"), 1);
    assert_eq!(l.count("StartNode"), 0);
    drop(fence);
}

#[tokio::test(start_paused = true)]
async fn deadlines_belong_to_individual_subscribers() {
    let mut l = Lab::new();
    let mut first = l.dial("t");
    l.pump();
    l.ok("StartNode");
    l.advance_clock(18);
    let mut second = l.dial("t");
    l.pump();
    l.advance_clock(2);
    assert!(matches!(
        poll(&mut first),
        Poll::Ready(Err(NetCode::NotReady))
    ));
    assert!(poll(&mut second).is_pending());
    l.login(1, "key");
    l.pump();
    assert!(matches!(poll(&mut second), Poll::Ready(Err(NetCode::Busy))));
    assert!(l.lanes[0].0.m.instance("t").unwrap().unsettled());
    l.bridge.error(l.next("Stop"), "BUSY");
    l.pump();
    let mut retire = l.retire(true);
    l.pump();
    l.ok("RetireWrite");
    l.login(2, "");
    l.pump();
    l.advance_clock(4);
    l.login(3, "");
    l.pump();
    assert_eq!(l.came_to(2), Some(Err(NetCode::Cancelled)));
    l.advance_clock(1);
    assert_eq!(poll(&mut retire), Poll::Ready(Retired::Unfinished));
    assert_eq!(l.came_to(3), None);
    l.advance_clock(4);
    assert_eq!(l.came_to(3), Some(Err(NetCode::Busy)));
}

#[tokio::test(start_paused = true)]
async fn file_mutations_wait_for_final_receipts() {
    let mut l = Lab::unread();
    l.login(1, "");
    l.pump();
    l.ok("StartNode");
    l.reply("Status", running(0));
    let _r = l.retire(true);
    l.pump();
    l.ok("RetireWrite");
    for name in ["MarkerWrite", "MarkerClear", "StateDelete", "RetireClear"] {
        l.bridge.settle(l.next(name), Settle::Overdue);
        l.pump();
        l.advance_clock(16);
        l.lanes[0].0.to_self.send(Now::Tick).ok().unwrap();
        l.pump();
        assert_eq!(l.count(name), 1);
        assert_eq!(l.count("MarkerClear"), usize::from(name != "MarkerWrite"));
        assert_eq!(l.count("Status"), 1);
        l.ok(name);
        if name == "MarkerWrite" {
            l.reply("Leases", NetReply::Count(0));
            if l.count("Stop") == 0 {
                l.reply("Leases", NetReply::Count(0));
            }
            l.ok("Stop");
        }
    }
    assert!(l.lanes[0].0.m.retire.is_none());
}

#[tokio::test(start_paused = true)]
async fn reviews_and_url_replies_keep_their_owner() {
    let mut l = Lab::new();
    l.login(1, "");
    l.pump();
    l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
    l.ok("StartNode");
    l.reply("Status", node("NeedsLogin", false));
    l.login(2, "");
    l.pump();
    l.reply("Status", node("NeedsLogin", false));
    l.reply("LoginUrl", NetReply::Text("first".into()));
    assert_eq!(l.came_to(2), None);
    l.reply("LoginUrl", NetReply::Text("second".into()));
    assert_eq!(l.came_to(2), Some(Ok("second".into())));
}

#[tokio::test(start_paused = true)]
async fn recovery_transfers_or_ends_sample_claims() {
    for switch in [false, true] {
        let mut l = Lab::new();
        l.running();
        let rt = l.net.runtime().unwrap();
        let mut reclaim = begin(async move { crate::network::reap::reclaim(&rt, "q").await });
        l.pump();
        let mut refreshes = [0, 1].map(|_| {
            let n = l.net.clone();
            begin(async move { n.live(vec!["t".into()], true).await })
        });
        let net = l.net.clone();
        let mut resume = begin(async move { net.resumed(vec!["t".into()]).await });
        l.pump();
        if switch {
            l.login(1, "key");
        }
        l.pump();
        l.reply("Status", running(0));
        if !switch {
            assert!(poll(&mut reclaim).is_pending());
            assert_eq!(l.count("Stop"), 0);
            l.reply("Status", running(1));
        }
        assert_eq!(poll(&mut resume), Poll::Ready(vec![!switch]));
        assert!(refreshes.iter_mut().all(|j| poll(j).is_ready()));
        assert!(poll(&mut reclaim).is_ready());
    }
}

#[tokio::test(start_paused = true)]
async fn admission_failure_and_overflow_do_not_lose_revocation() {
    use crate::files::registry::{Kind, Registry, Stamp};
    let mut l = Lab::unread();
    let files = Registry::with_network(l.net.clone());
    files.rebind(STORE);
    let pages = [98, 99].map(|epoch| {
        let stamp = Stamp {
            binding: STORE,
            network: "t".into(),
            epoch: crate::identity::SessionNetworkEpoch(epoch),
        };
        let root = OperationId {
            instance: 9,
            serial: epoch,
        };
        files.admit(root, Kind::Page, Some(stamp)).unwrap();
        root
    });
    l.login(1, "");
    l.pump();
    for end in [None, Some(Err(NetCode::Busy))] {
        let id = l.next("StartNode");
        l.answered.insert(id);
        l.bridge.error(id, "LIMIT");
        l.pump();
        assert_eq!(l.came_to(1), end);
    }
    assert_eq!(l.count("StartNode"), 2);
    for _ in 0..actor::MAILBOX {
        drop(l.retire(true));
    }
    for epoch in 3..100 {
        let net = l.net.clone();
        let mut r: Job<_> =
            Box::pin(async move { net.retire(STORE, "t", None, epoch, epoch != 5).await });
        assert_eq!(poll(&mut r), Poll::Ready(Retired::Unfinished));
    }
    assert_eq!(l.lanes[0].1.now.len(), actor::MAILBOX + 1);
    l.pump();
    assert_eq!(pages.map(|root| files.live(root)), [false, true]);
    l.reply("StateExists", NetReply::Exists(true));
    l.reply("MarkerRead", NetReply::Exists(false));
    assert!(matches!(
        l.bridge.call(l.next("Evicted")),
        Some(NetCall::Evicted { epoch: 99, .. })
    ));
    assert!(!l.lanes[0].0.m.retire.unwrap().local_only);
}

#[tokio::test(start_paused = true)]
async fn startup_fault_and_closing_are_barriers() {
    let mut l = Lab::new();
    let rt = l.net.runtime().unwrap();
    rt.listed.send_replace(crate::network::Listing::Pending);
    let mut r = l.retire(false);
    l.pump();
    assert_eq!(poll(&mut r), Poll::Ready(Retired::Unfinished));
    assert_eq!(l.count("StateExists"), 0);
    rt.listed.send_replace(crate::network::Listing::Ready);
    l.login(1, "");
    l.pump();
    l.reply("StartNode", NetReply::Count(0));
    assert_eq!(l.came_to(1), Some(Err(NetCode::Internal)));
    rt.closing.store(true, Ordering::SeqCst);
    assert!(rt.actor("t").is_err());
    assert_eq!(l.retire_now(), Poll::Ready(Retired::Unfinished));
}
impl Lab {
    fn retire_now(&self) -> Poll<Retired> {
        let net = self.net.clone();
        let mut r: Job<_> = Box::pin(async move { net.retire(STORE, "t", None, 2, true).await });
        poll(&mut r)
    }
}

#[tokio::test(start_paused = true)]
async fn release_ends_the_association_but_not_the_record() {
    for consumed in [false, true] {
        let mut l = Lab::new();
        let revoked = Arc::new(AtomicBool::new(false));
        let flag = revoked.clone();
        let h = Holder {
            revoke: Arc::new(move || flag.store(true, Ordering::SeqCst)),
            ..l.holder()
        };
        let mut route = l.route("t");
        let net = l.net.clone();
        let mut job = begin(async move {
            net.open_dial(h, route.grant.clone(), None, &mut route)
                .await
        });
        l.pump();
        l.ok("StartNode");
        l.reply("Status", running(0));
        l.reply("OpenDial", dial("x"));
        let Poll::Ready(Ok(lease)) = poll(&mut job) else {
            panic!()
        };
        drop(lease.complete(consumed));
        l.pump();
        let _r = l.retire(true);
        l.pump();
        assert!(!revoked.load(Ordering::SeqCst));
        assert_eq!(
            l.lanes[0].0.rt.table.lock().unwrap().settled(ROOT),
            consumed
        );
    }
}

#[tokio::test(start_paused = true)]
async fn a_stale_eviction_does_not_consume_a_retry() {
    let mut l = Lab::new();
    l.running();
    let _a = l.retire(true);
    let net = l.net.clone();
    let _b = begin(async move { net.retire(STORE, "t", None, 3, true).await });
    l.pump();
    l.ok("Evicted");
    l.bridge.error(l.next("Evicted"), "INTERNAL");
    l.pump();
    l.advance_clock(1);
    assert_eq!(l.count("Evicted"), 3);
}

#[tokio::test(start_paused = true)]
async fn successive_rounds_keep_their_results() {
    let mut l = Lab::new();
    l.running();
    let round = |net: Network| begin(async move { net.resumed(vec!["t".into()]).await });
    let mut a = round(l.net.clone());
    l.pump();
    l.reply("Status", running(1));
    let mut b = round(l.net.clone());
    l.pump();
    l.bridge.error(l.next("Status"), "INTERNAL");
    l.pump();
    assert_eq!(poll(&mut b), Poll::Ready(vec![false]));
    assert_eq!(poll(&mut a), Poll::Ready(vec![true]));
}

#[tokio::test(start_paused = true)]
async fn sealing_releases_the_callback_after_unlocking() {
    struct Observe(Arc<Runtime>, Arc<AtomicBool>);
    impl Drop for Observe {
        fn drop(&mut self) {
            self.1
                .store(self.0.table.try_lock().is_ok(), Ordering::SeqCst);
        }
    }
    let mut l = Lab::new();
    let unlocked = Arc::new(AtomicBool::new(false));
    let probe = Observe(l.net.runtime().unwrap(), unlocked.clone());
    let holder = Holder {
        revoke: Arc::new(move || {
            let _ = &probe;
        }),
        ..l.holder()
    };
    let net = l.net.clone();
    let mut route = l.route("q");
    let mut job = begin(async move {
        net.open_dial(holder, route.grant.clone(), None, &mut route)
            .await
    });
    l.pump();
    l.ok("StartProxy");
    l.reply("OpenDial", dial("held"));
    let Poll::Ready(Ok(ticket)) = poll(&mut job) else {
        panic!()
    };
    let _connection = ticket.complete(true);
    l.pump();
    l.net.seal_holder(ROOT);
    assert!(unlocked.load(Ordering::SeqCst));
}

#[test]
fn shutdown_on_an_external_thread_observes_fault() {
    let runtime = crate::runtime();
    let mut l = {
        let _guard = runtime.enter();
        Lab::new()
    };
    l.running();
    l.advance_clock(61);
    let _ = l.lanes[0].0.to_self.send(Now::Tick);
    l.pump();
    l.reply("Status", running(0));
    l.bridge.error(l.next("Stop"), "INTERNAL");
    l.pump();
    let n = l.net.clone();
    let mut f = begin(async move { n.finish(NET_ROOT).await });
    for _ in 0..3 {
        l.pump();
        assert!(poll(&mut f).is_pending());
    }
    assert_eq!(l.count("Stop"), 1);
}

#[tokio::test(start_paused = true)]
async fn abandoned_diagnostics_return_their_permits() {
    let mut l = Lab::new();
    let mut job = l.dial("t");
    l.pump();
    l.ok("StartNode");
    l.reply("Status", running(0));
    l.reply("OpenDial", dial("ticket"));
    let Poll::Ready(Ok(ticket)) = poll(&mut job) else {
        panic!()
    };
    let _full = l.full();
    let actor = l.net.runtime().unwrap().actor("t").unwrap();
    let net = l.net.clone();
    for _ in 0..=actor::MAILBOX {
        let mut diag = Box::pin(net.dial_error(&ticket));
        assert!(
            diag.as_mut()
                .poll(&mut Context::from_waker(Waker::noop()))
                .is_pending()
        );
        l.pump();
        drop(diag);
        l.pump();
        assert_eq!(actor.slots.available_permits(), actor::MAILBOX);
    }
    l.reply("OpenDial", dial("free"));
    assert_eq!(l.count("DialError"), 0);
}

mod grants {
    use super::*;

    pub(super) fn expired() -> NetReply {
        NetReply::Json(r#"{"state":"Running","expired":true,"haveNodeKey":true,"leases":0}"#.into())
    }

    impl Lab {
        fn browser(&mut self) {
            self.login(1, "");
            self.pump();
            self.ok("StartNode");
            self.reply("Status", node("NeedsLogin", false));
            self.reply("LoginUrl", NetReply::Text("url".into()));
            assert_eq!(self.came_to(1), Some(Ok("url".into())));
        }
        fn refresh(&self) -> Job<Vec<crate::network::Live>> {
            let net = self.net.clone();
            begin(async move { net.live(vec!["t".into()], true).await })
        }
        fn tick_t(&mut self) {
            self.lanes[0].0.to_self.send(Now::Tick).ok().unwrap();
            self.pump();
        }
        pub(super) fn change_control(&self) {
            let mut records = self.catalog.records.lock().unwrap();
            let c = records.get_mut("t").unwrap();
            if let Setup::Tailnet { control, .. } = &mut c.setup {
                control.push_str("/next");
            }
            c.revision += 1;
            self.catalog.lineage.fetch_add(1, Ordering::SeqCst);
        }
    }

    #[tokio::test]
    async fn switch_rechecks_registration_after_waiting_for_room() {
        let mut l = Lab::unread();
        l.browser();
        l.change_control();
        l.login(2, "");
        l.pump();
        l.reply("Status", node("NeedsLogin", false));
        let _full = l.full();
        l.tick_t();
        let _extra = l.dial("q");
        l.pump();
        l.reply("MarkerRead", NetReply::Exists(false));
        l.reply("OpenDial", dial("one"));
        l.reply("Status", running(0));
        l.ok("MarkerWrite");
        l.reply("OpenDial", dial("two"));
        assert_eq!(l.count("Stop"), 0);
        assert_eq!(l.count("StateDelete"), 0);
        assert_eq!(l.came_to(2), Some(Err(NetCode::ControlChanged)));
    }

    #[tokio::test]
    async fn a_resume_sample_never_belongs_to_a_successor() {
        for reply in [expired(), running(0)] {
            let mut l = Lab::new();
            l.login(1, "");
            l.pump();
            l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
            l.ok("StartNode");
            l.login(2, "");
            l.pump();
            l.clock.set(5);
            let net = l.net.clone();
            let _resume = begin(async move { net.resumed(vec!["t".into()]).await });
            l.pump();
            l.clock.set(7);
            l.reply("Status", reply);
            assert_eq!(l.count("Status"), 2);
            assert_eq!(l.count("Logout") + l.count("LoginUrl"), 0);
            assert_eq!(l.came_to(2), None);
            l.reply("Status", node("NeedsLogin", false));
            l.reply("LoginUrl", NetReply::Text("new".into()));
            assert_eq!(l.came_to(2), Some(Ok("new".into())));
        }
    }

    #[tokio::test]
    async fn a_ready_dial_keeps_its_deadline_and_checks_new_samples() {
        for timeout in [false, true] {
            let mut l = Lab::new();
            l.running();
            let mut use_t = l.dial("t");
            l.pump();
            let _full = l.full();
            l.reply("Status", running(0));
            let opens = l.count("OpenDial");
            if timeout {
                l.advance_clock(21);
                l.reply("OpenDial", dial("free"));
            } else {
                let _refresh = l.refresh();
                l.pump();
                l.net.seal_holder(OperationId {
                    instance: 30,
                    serial: 999,
                });
                l.pump();
                l.reply("OpenDial", dial("free"));
                l.reply("Status", node("NeedsLogin", true));
            }
            assert_eq!(l.count("OpenDial"), opens);
            assert!(
                matches!(poll(&mut use_t),Poll::Ready(Err(c)) if c==if timeout{NetCode::NotReady}else{NetCode::LoginExpired})
            );
        }
    }

    #[tokio::test]
    async fn coalesced_ends_release_the_covered_hold() {
        for split in [false, true] {
            let mut l = Lab::new();
            l.browser();
            l.clock.set(7);
            l.net.cancel_attempt("t", 1);
            if split {
                l.pump();
            }
            l.login(2, "");
            l.net.cancel_attempt("t", 2);
            l.pump();
            let m = &l.lanes[0].0.m;
            assert!(m.hold.is_none());
            assert_eq!(m.login_floor, 2);
            assert_eq!(m.instance("t").unwrap().busy_at, Duration::from_secs(7));
            l.login(3, "");
            l.pump();
            l.net.cancel_attempt("t", 2);
            l.pump();
            assert!(l.lanes[0].0.m.login_current(3));
        }
    }

    #[tokio::test]
    async fn relay_requires_its_running_instance_at_submit_and_delivery() {
        for submitted in [false, true] {
            let mut l = Lab::new();
            let (net, mut route, h) = (l.net.clone(), l.route("t"), l.holder());
            let mut open = begin(async move {
                net.open_relay(h, route.grant.clone(), "target".into(), &mut route)
                    .await
            });
            l.pump();
            l.ok("StartNode");
            l.reply("Status", running(0));
            l.reply("OpenRelay", NetReply::Port(1234));
            let Poll::Ready(Ok(lease)) = poll(&mut open) else {
                panic!()
            };
            let relay = Arc::new(lease);
            let mut early = submitted.then(|| l.start(&relay));
            l.pump();
            l.login(1, "key");
            l.pump();
            let mut job = early.take().unwrap_or_else(|| l.start(&relay));
            l.pump();
            assert_eq!(l.count("StartLocalRelay"), usize::from(submitted));
            if submitted {
                l.ok("StartLocalRelay");
            }
            assert_eq!(poll(&mut job), Poll::Ready(Err(NetCode::Busy)));
            l.bridge.error(l.next("Stop"), "BUSY");
            l.pump();
            let mut retry = l.start(&relay);
            l.pump();
            l.ok("StartLocalRelay");
            assert_eq!(poll(&mut retry), Poll::Ready(Ok(())));
            drop(relay);
            l.pump();
            assert_eq!(l.count("CloseRelay"), 1);
        }
    }

    #[tokio::test]
    async fn last_old_receipt_drives_drain_without_a_tick() {
        let mut l = Lab::new();
        l.running();
        let _refresh = l.refresh();
        l.pump();
        let mut retire = l.retire(true);
        l.pump();
        l.ok("Evicted");
        l.ok("RetireWrite");
        assert_eq!(l.count("Leases"), 0);
        l.reply("Status", running(0));
        assert_eq!(l.count("Leases"), 1);
        l.reply("Leases", NetReply::Count(0));
        for name in ["Stop", "MarkerClear", "StateDelete", "RetireClear"] {
            l.ok(name);
        }
        assert!(matches!(
            poll(&mut retire),
            Poll::Ready(Retired::Cleared { .. })
        ));
    }

    #[tokio::test]
    async fn a_new_sample_replaces_both_login_decisions() {
        for initial in [expired(), node("NeedsLogin", false)] {
            let mut l = Lab::new();
            l.login(1, "");
            l.pump();
            l.ok("StartNode");
            let _full = l.full();
            l.reply("Status", initial);
            l.tick_t();
            l.reply("OpenDial", dial("free"));
            l.reply("Status", running(0));
            assert_eq!(l.count("LoginUrl") + l.count("Logout"), 0);
            assert_eq!(l.came_to(1), Some(Ok(String::new())));
        }
    }

    #[tokio::test]
    async fn a_new_user_invalidates_an_idle_stop_before_its_grant() {
        let mut l = Lab::new();
        l.running();
        l.clock.set(61);
        l.tick_t();
        let _full = l.full();
        l.reply("Status", running(0));
        let _new = l.dial("t");
        l.pump();
        l.reply("OpenDial", dial("free"));
        assert_eq!(l.count("Stop"), 0);
        assert_eq!(l.count("Status"), 3);
    }

    #[tokio::test]
    async fn withdraw_only_an_unshared_queued_sample() {
        for shared in [false, true] {
            let mut l = Lab::new();
            l.running();
            let _full = l.full();
            let d = l.dial("t");
            l.pump();
            let _refresh = shared.then(|| l.refresh());
            l.pump();
            drop(d);
            l.pump();
            l.reply("OpenDial", dial("free"));
            assert_eq!(l.count("Status"), 1 + usize::from(shared));
        }
    }
}

#[tokio::test]
async fn reviewed_peers_cannot_follow_a_replaced_identity() {
    let mut l = Lab::new();
    l.running();
    let net = l.net.clone();
    let mut peers = begin(async move { net.devices("t").await });
    l.pump();
    l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
    l.reply("Status", running(0));
    l.login(1, "key");
    l.pump();
    for call in [
        "Stop",
        "RetireWrite",
        "MarkerClear",
        "StateDelete",
        "RetireClear",
        "StartNode",
    ] {
        l.ok(call);
    }
    l.reply("Status", running(0));
    assert_eq!(l.came_to(1), Some(Ok(String::new())));
    let before = l.count("Status");
    assert!(poll(&mut peers).is_pending());
    l.pump();
    if l.count("Status") > before {
        l.reply("Status", running(0));
    }
    assert_eq!(l.count("Peers"), 0);
    assert!(matches!(
        poll(&mut peers),
        Poll::Ready(Err(NetCode::Cancelled))
    ));
}

#[tokio::test]
async fn reviewed_dial_keeps_the_original_readiness_budget() {
    for at in [19, 21] {
        let mut l = Lab::new();
        l.running();
        let mut job = l.dial("t");
        l.pump();
        let _full = l.full();
        l.reply("Status", running(0));
        let before = l.count("OpenDial");
        l.advance_clock(19);
        l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
        l.reply("OpenDial", dial("free"));
        assert!(poll(&mut job).is_pending());
        l.pump();
        assert_eq!(l.count("Status"), 3);
        l.advance_clock(at - 19);
        l.reply("Status", running(0));
        assert_eq!(l.count("OpenDial") - before, usize::from(at < 20));
        if at < 20 {
            // The readiness budget no longer applies to the submitted dial.
            l.advance_clock(1);
            assert!(poll(&mut job).is_pending());
            let last = *l.bridge.find(is("OpenDial")).last().unwrap();
            l.bridge.reply(last, dial("reviewed"));
            l.pump();
            assert!(matches!(poll(&mut job), Poll::Ready(Ok(_))));
        } else {
            assert!(matches!(
                poll(&mut job),
                Poll::Ready(Err(NetCode::NotReady))
            ));
        }
    }
}

#[tokio::test]
async fn reclaim_waits_for_the_same_stop_as_resume() {
    for (queued, busy) in [(false, false), (true, false), (true, true)] {
        let mut l = Lab::new();
        l.running();
        l.advance(61, true);
        let net = l.net.clone();
        let mut resume = begin(async move { net.resumed(vec!["t".into()]).await });
        l.pump();
        let rt = l.net.runtime().unwrap();
        let mut reclaim = begin(async move { crate::network::reap::reclaim(&rt, "q").await });
        l.pump();
        assert_eq!(l.count("Status"), 2);
        let _full = queued.then(|| l.full());
        l.reply("Status", running(0));
        assert_eq!(poll(&mut resume), Poll::Ready(vec![true]));
        if queued {
            assert_eq!(l.count("Stop"), 0);
            assert!(poll(&mut reclaim).is_pending());
            let _new = busy.then(|| l.dial("t"));
            l.pump();
            l.reply("OpenDial", dial("free"));
            if busy {
                assert_eq!(l.count("Stop"), 0);
                assert!(poll(&mut reclaim).is_ready());
                continue;
            }
        }
        assert_eq!(l.count("Stop"), 1);
        assert!(poll(&mut reclaim).is_pending());
        if queued {
            l.bridge.settle(l.next("Stop"), Settle::Overdue);
            l.pump();
            assert!(poll(&mut reclaim).is_pending());
        }
        l.ok("Stop");
        assert!(poll(&mut reclaim).is_ready());
        assert_eq!(l.count("Stop"), 1);
    }
}

#[tokio::test]
async fn a_submitted_diagnostic_belongs_to_its_instance() {
    enum After {
        Cancel,
        Return,
        Revoke,
        Replace,
        Fence,
        Overdue,
    }
    use After::*;
    for after in [Cancel, Return, Revoke, Replace, Fence, Overdue] {
        let mut l = Lab::new();
        let mut job = l.dial("t");
        l.pump();
        l.ok("StartNode");
        l.reply("Status", running(0));
        l.reply("OpenDial", dial("ticket"));
        let Poll::Ready(Ok(ticket)) = poll(&mut job) else {
            panic!()
        };
        let net = l.net.clone();
        let mut diagnostic = Box::pin(net.dial_error(&ticket));
        super::races::pending(diagnostic.as_mut());
        l.pump();
        assert_eq!(l.count("DialError"), 1);
        let answer = || NetReply::Text(r#"{"code":"LOGIN_EXPIRED"}"#.into());
        if matches!(after, Fence) {
            let _fence = l.net.fence("t");
            l.reply("DialError", answer());
            assert!(matches!(
                diagnostic
                    .as_mut()
                    .poll(&mut Context::from_waker(Waker::noop())),
                Poll::Ready(None)
            ));
            assert!(l.lanes[0].0.m.expired);
            continue;
        }
        if matches!(after, Overdue) {
            l.bridge.settle(l.next("DialError"), Settle::Overdue);
            l.pump();
            assert!(matches!(
                diagnostic
                    .as_mut()
                    .poll(&mut Context::from_waker(Waker::noop())),
                Poll::Ready(None)
            ));
        }
        drop(diagnostic);
        if matches!(after, Return | Revoke | Replace) {
            drop(ticket);
            l.pump();
            l.ok("CancelDial");
        }
        let _retire = matches!(after, Revoke).then(|| l.retire(true));
        l.pump();
        let _next = if matches!(after, Replace) {
            l.advance_clock(61);
            l.lanes[0].0.to_self.send(Now::Tick).ok().unwrap();
            l.pump();
            l.reply("Status", running(0));
            l.ok("Stop");
            let d = l.dial("t");
            l.pump();
            l.ok("StartNode");
            l.reply("Status", running(0));
            Some(d)
        } else {
            None
        };
        assert!(!l.lanes[0].0.m.expired);
        l.reply("DialError", answer());
        assert_eq!(l.lanes[0].0.m.expired, !matches!(after, Revoke | Replace));
    }
}

// A's stale reply is still in the wrapper while B replaces the only wakeup.
// Suspend can retire the idle instance without changing A's generation.
async fn review_after_idle_stop(full: bool) {
    let mut l = Lab::new();
    l.running();
    let net = l.net.clone();
    let mut a = begin(async move { net.devices("t").await });
    l.pump();
    l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
    l.reply("Status", running(0));
    l.advance_clock(5);
    let b = l.dial("t");
    l.pump();
    assert!(
        l.lanes[0]
            .0
            .timers
            .contains(&(Duration::from_secs(25), actor::Timer::ReadyDeadline))
    );
    drop(b);
    l.pump();
    l.reply("Status", running(0));
    l.advance(61, true);
    let net = l.net.clone();
    let mut resume = begin(async move { net.resumed(vec!["t".into()]).await });
    l.pump();
    l.reply("Status", running(0));
    assert_eq!(poll(&mut resume), Poll::Ready(vec![true]));
    l.ok("Stop");
    assert!(l.lanes[0].0.m.instance("t").is_none());

    l.advance_clock(14);
    let _busy = full.then(|| l.full());
    assert!(poll(&mut a).is_pending());
    l.pump();
    assert_eq!(l.count("StartNode"), if full { 1 } else { 2 });
    assert!(poll(&mut a).is_pending());
    l.advance_clock(1);
    assert!(matches!(poll(&mut a), Poll::Ready(Err(NetCode::NotReady))));
    if full {
        l.reply("OpenDial", dial("free"));
        assert_eq!(l.count("StartNode"), 1);
    } else {
        l.ok("StartNode");
        assert!(!l.lanes[0].0.m.instance("t").unwrap().unsettled());
    }
    assert_eq!(l.count("Peers"), 0);
    assert!(l.lanes[0].0.drained());
}

#[tokio::test]
async fn reviewed_deadline_precedes_a_late_start() {
    review_after_idle_stop(false).await;
}

#[tokio::test]
async fn reviewed_deadline_precedes_a_late_slot() {
    review_after_idle_stop(true).await;
}

#[tokio::test]
async fn cancelling_reclaim_preserves_only_independent_reasons_to_stop() {
    // Resume decides idle first. On an ordinary sample reclaim goes first.
    for (idle, another, resuming) in [
        (true, false, true),
        (false, false, true),
        (true, true, true),
        (false, true, true),
        (true, true, false),
        (true, false, false),
        (false, true, false),
        (false, false, false),
    ] {
        let mut l = Lab::new();
        l.running();
        if idle {
            l.advance(61, true);
        }
        let net = l.net.clone();
        let mut resume =
            resuming.then(|| begin(async move { net.resumed(vec!["t".into()]).await }));
        l.pump();
        let reclaim = || {
            let rt = l.net.runtime().unwrap();
            begin(async move { crate::network::reap::reclaim(&rt, "q").await })
        };
        let mut first = reclaim();
        let mut second = another.then(reclaim);
        l.pump();
        let _full = l.full();
        l.reply("Status", running(0));
        if let Some(job) = &mut resume {
            assert_eq!(poll(job), Poll::Ready(vec![true]));
        }
        assert_eq!(l.count("Stop"), 0);
        assert!(
            poll(&mut first).is_pending(),
            "idle={idle}, another={another}, resume={resuming}"
        );
        drop(first);
        l.reply("OpenDial", dial("free"));
        assert_eq!(l.count("Stop"), usize::from(idle || another));
        if let Some(job) = &mut second {
            assert!(poll(job).is_pending());
        }
        if idle || another {
            l.ok("Stop");
        }
        if let Some(job) = &mut second {
            assert!(poll(job).is_ready());
        }
        assert!(l.lanes[0].0.drained());
    }
}

/// Every way a retirement can begin, against owners of two networks: a
/// waiting transfer, an attempt whose root the host still prepares, and a
/// page that never dialed. The executor holds no record of any of them.
#[tokio::test(start_paused = true)]
async fn a_retirement_cuts_the_file_owners_of_its_network_in_the_same_turn() {
    use crate::files::{
        Registry,
        queue::{Failure, row},
        registry::{Kind, Refusal, Stamp},
    };
    let op = |serial| OperationId {
        instance: 9,
        serial,
    };
    let stamp = |network: &str, epoch| {
        Some(Stamp {
            binding: STORE,
            network: network.into(),
            epoch: crate::identity::SessionNetworkEpoch(epoch),
        })
    };
    // A running node; none, so files are looked up; another retirement
    // joining that lookup; and a proxy with no instance at all.
    for (id, running, joining, asked, evicted) in [
        ("t", true, false, 0, 1),
        ("t", false, false, 1, 0),
        ("t", false, true, 1, 0),
        ("q", false, false, 0, 1),
    ] {
        let case = (id, running, joining);
        let mut l = Lab::unread();
        let files = Registry::with_network(l.net.clone());
        files.rebind(STORE);
        let (lane, other) = if id == "t" { (0, "q") } else { (1, "t") };
        if running {
            l.running();
        }
        let config = l.catalog.records.lock().unwrap()[id].clone();
        let net = l.net.clone();
        let retire = |binding, epoch| {
            let (net, config) = (net.clone(), Some(config.clone()));
            begin(async move { net.retire(binding, id, config, epoch, true).await })
        };
        let run = files.start_queue("").unwrap();
        let queue = |task, network| {
            let stamp = stamp(network, 1);
            files.enqueue(run, vec![(row(task), None)], stamp).unwrap()
        };
        queue("claimed", id);
        let ticket = files.claim_task(run).unwrap().ticket;
        queue("waiting", id);
        queue("other", other);
        for (serial, network, epoch) in [(1, id, 1), (2, other, 1), (3, id, 2)] {
            let stamp = stamp(network, epoch);
            files.admit(op(serial), Kind::Page, stamp).unwrap();
        }
        let _joined = joining.then(|| {
            // Epochs count within one storage binding: this one cuts nothing.
            let earlier = retire(op(4), 9);
            assert!(l.step(lane, false));
            assert_eq!(l.count("StateExists"), 1);
            assert!(files.live(op(1)));
            earlier
        });

        let _retired = retire(STORE, 2);
        assert!(l.step(lane, false), "{case:?}");

        assert!(!files.live(op(1)), "{case:?}");
        assert!(files.live(op(2)) && files.live(op(3)), "{case:?}");
        let rows = files.snapshot(run).unwrap().rows;
        let errors: Vec<_> = rows.into_iter().map(|r| r.error).collect();
        let cut = Some(Failure::Interrupted);
        assert_eq!(errors, [cut.clone(), cut, None], "{case:?}");
        let late = files.accept_attempt(&ticket, op(5), stamp(id, 1));
        assert_eq!(late.err(), Some(Refusal::Revoked), "{case:?}");
        let late = files.admit(op(6), Kind::Page, stamp(id, 1));
        assert_eq!(late.err(), Some(Refusal::Revoked), "{case:?}");
        // The turn went the intended way, and no call was answered yet.
        assert_eq!(l.count("StateExists"), asked, "{case:?}");
        assert_eq!(l.count("Evicted"), evicted, "{case:?}");
    }
}

#[tokio::test(start_paused = true)]
async fn cancelling_a_claimed_transfer_closes_the_gate_before_a_slot_returns() {
    use crate::files::{
        Registry,
        queue::{Command, row},
    };
    let mut l = Lab::new();
    let _full = l.full();
    let files = Registry::with_network(l.net.clone());
    let run = files.start_queue("").unwrap();
    files.enqueue(run, vec![(row("task"), None)], None).unwrap();
    let ticket = files.claim_task(run).unwrap().ticket;
    let root = OperationId {
        instance: ROOT.instance,
        serial: 125,
    };
    let owner = files.accept_attempt(&ticket, root, None).unwrap();
    let mut route = l.route("q");
    let net = l.net.clone();
    let holder = Holder {
        root,
        kind: HolderKind::Files,
        revoke: Arc::new(|| {}),
    };
    let mut task = begin(async move {
        net.open_dial(holder, route.grant.clone(), Some(root.serial), &mut route)
            .await
    });
    l.pump();
    assert_eq!(l.count("OpenDial"), 8);
    files.command(run, Command::Cancel { id: "task".into() });
    assert_ne!(owner.phase(), crate::executor::Phase::Open);
    l.reply("OpenDial", dial("free"));
    assert_eq!(l.count("OpenDial"), 8);
    assert!(matches!(
        poll(&mut task),
        Poll::Ready(Err(NetCode::Cancelled))
    ));
    assert!(within(l.net.drain_files(&files, root)).await);
}
