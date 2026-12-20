// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The real executors without tasks. Only the driver can dequeue a message,
//! advance time, change a catalog entry or complete a bridge request.
use super::*;
use crate::network::{
    Lease, Runtime,
    actor::{self, Actor, Inbox, Now},
};
use moke_domain::network::due::Stage;
use std::{
    future::Future,
    pin::Pin,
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

struct Lab {
    net: Network,
    bridge: Arc<FakeBridge>,
    catalog: Arc<TestCatalog>,
    lanes: [(Actor, Inbox); 2],
    answered: HashSet<u64>,
    clock: Arc<ManualClock>,
    sent: tokio::sync::watch::Receiver<usize>,
    stages: HashMap<u64, u8>,
}
impl Lab {
    fn new() -> Self {
        let net = Network::with_scope(GoScope::new());
        let bridge = Arc::new(FakeBridge::new());
        let lineage = Arc::new(AtomicU64::new(1));
        let catalog = Arc::new(TestCatalog {
            records: Mutex::new(HashMap::from([
                ("t".into(), tailnet("t")),
                ("q".into(), proxy("q", 1)),
            ])),
            lineage: lineage.clone(),
        });
        let clock = Arc::new(ManualClock::default());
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
        );
        rt.listed.send_replace(true);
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
            clock,
            stages: HashMap::new(),
        }
    }
    fn step(&mut self, lane: usize, receipt: bool) -> bool {
        let before = *self.sent.borrow();
        let (a, rx) = &mut self.lanes[lane];
        if receipt {
            let Ok(msg) = rx.settle.try_recv() else {
                return false;
            };
            a.receive(Ok(msg));
        } else if let Ok(msg) = rx.now.try_recv() {
            a.receive(Err(msg))
        } else {
            return false;
        }

        for serial in before + 1..=*self.sent.borrow() {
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
                    | NetCall::StartRelay { .. }
                    | NetCall::DialError { .. }
                    | NetCall::Peers { .. }
                    | NetCall::StartProxy { .. }
            ) {
                assert_eq!(a.gates.fences.load(Ordering::SeqCst), 0);
                assert!(a.m.retire.is_none() && !a.m.fault && a.rt.admitting());
            }
        }
        self.audit();
        true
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
                *rank = 7;
            }
        }
        self.lanes[0].0.rt.table.lock().unwrap().audit();
    }
    fn pump(&mut self) {
        for _ in 0..512 {
            if !(self.step(0, false)
                || self.step(1, false)
                || self.step(0, true)
                || self.step(1, true))
            {
                return;
            }
        }
        panic!("executor did not yield");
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
    fn login(&self, n: u64, key: &str) -> Job<Result<String, NetCode>> {
        let (net, key) = (self.net.clone(), Secret::new(key));
        let p = self.catalog.records.lock().unwrap()["t"].prepared();
        begin(async move { net.login_begin("t", n, p, key).await })
    }
    fn retire(&self, local: bool) -> Job<Retired> {
        let net = self.net.clone();
        begin(async move { net.retire("t", Some(tailnet("t")), 2, local).await })
    }
    fn running(&mut self) {
        let mut d = self.dial("t");
        self.pump();
        self.ok("StartNode");
        self.reply("Status", running(0));
        self.ok("MarkerWrite");
        self.reply("OpenDial", dial("held"));
        assert!(matches!(poll(&mut d), Poll::Ready(Ok(_))));
        self.pump();
        self.ok("CancelDial");
    }
    fn advance_clock(&mut self, secs: u64) {
        self.clock.0.fetch_add(secs, Ordering::SeqCst);
        for (actor, _) in &mut self.lanes {
            actor.fire_due();
        }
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
    let mut change = l.login(1, "key");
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
    assert!(poll(&mut change).is_pending());
    l.pump();
    assert_eq!(poll(&mut change), Poll::Ready(Err(NetCode::RouteChanged)));
}

#[tokio::test(start_paused = true)]
async fn a_late_login_cannot_replace_a_newer_waiter() {
    let mut l = Lab::new();
    l.net.login_end("t", 1);
    let _active = l.login(2, "");
    l.pump();
    let mut newer = l.login(3, "");
    let mut old = l.login(1, "");
    l.pump();
    assert!(poll(&mut newer).is_pending());
    assert_eq!(poll(&mut old), Poll::Ready(Err(NetCode::Cancelled)));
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
    let net = l.net.clone();
    let mut start = begin(async move { net.start_relay(&relay, 1234, Secret::default()).await });
    l.pump();
    assert_eq!(l.count("StartRelay"), 0);
    assert_eq!(poll(&mut start), Poll::Ready(Err(NetCode::Busy)));
}

#[tokio::test(start_paused = true)]
async fn an_expired_login_cannot_complete() {
    let mut l = Lab::new();
    let mut a = l.login(1, "");
    l.pump();
    l.ok("StartNode");
    l.clock.set(20);
    l.reply("Status", running(0));
    assert_eq!(poll(&mut a), Poll::Ready(Err(NetCode::NotReady)));
    assert!(l.lanes[0].0.m.completed.is_none());
}

// Every step is synchronous. The only source of choices is the replay word.
struct Walk {
    lab: Lab,
    jobs: Vec<Job<()>>,
    late: HashSet<u64>,
    failed: Arc<Mutex<HashSet<u64>>>,
    fences: Vec<crate::network::Fence>,
    attempt: u64,
    trace: Vec<u8>,
    sent: tokio::sync::watch::Receiver<usize>,
}
impl Walk {
    fn new() -> Self {
        let lab = Lab::new();
        let sent = lab.bridge.subscribe();
        Self {
            lab,
            sent,
            jobs: vec![],
            late: HashSet::new(),
            failed: Arc::default(),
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
        if outcome == 1 && self.late.insert(id) {
            return l.bridge.settle(id, Settle::Overdue);
        }
        assert!(l.answered.insert(id));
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
                    NetCall::StartRelay { .. } => NetReply::Done,
                    NetCall::Resolve { target, .. } => NetReply::Text(target.clone()),
                    NetCall::Peers { .. } => NetReply::Json("[]".into()),
                    NetCall::DialError { .. } => NetReply::Text(String::new()),
                    NetCall::LoginUrl { .. } => NetReply::Text("url".into()),
                    NetCall::Status { .. } if outcome == 7 => node("NeedsLogin", false),
                    NetCall::Status { .. } if outcome == 8 => node("Starting", false),
                    NetCall::Status { .. } if outcome == 9 => running(1),
                    NetCall::StateExists { .. } if outcome == 7 => NetReply::Exists(true),
                    _ => routine(&call).unwrap(),
                };
                l.bridge.reply(id, reply)
            }
        }
    }
    fn step(&mut self, word: u64) {
        let action = (word % 40) as u8;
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
                self.answer(i, if action < 12 { 0 } else { 1 + (i % 9) as u8 });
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
                        let _ = net.start_relay(&relay, 1234, Secret::default()).await;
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
                let a = self.attempt;
                let failed = self.failed.clone();
                let key = if lane == 0 { "" } else { "key" };
                let mut job = self.lab.login(a, key);
                self.add(async move {
                    if job.as_mut().await.is_err() {
                        failed.lock().unwrap().insert(a);
                    }
                });
            }
            25 => net.login_end("t", self.attempt),
            26 => self.fences.push(net.fence(id)),
            27 => {
                self.fences.pop();
            }
            28 if self.jobs.len() < 12 => {
                let c = self.lab.catalog.records.lock().unwrap()[id].clone();
                self.add(async move {
                    let _ = net.retire(id, Some(c), i, i.is_multiple_of(2)).await;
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
            37..=39 => {
                self.lab
                    .clock
                    .0
                    .fetch_add([1, 5, 20, 600][i as usize % 4], Ordering::SeqCst);
                for (a, _) in &mut self.lab.lanes {
                    a.fire_due();
                }
            }
            _ => {}
        }
        self.lab.audit();
        for (a, _) in &self.lab.lanes {
            if let Some(c) = &a.m.completed {
                assert!(!self.failed.lock().unwrap().contains(&c.attempt));
            }
        }
    }
    fn finish(&mut self) {
        self.jobs.clear();
        self.fences.clear();
        self.lab.net.login_end("t", self.attempt);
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
            self.lab.clock.0.fetch_add(601, Ordering::SeqCst);
            for (actor, _) in &mut self.lab.lanes {
                actor.fire_due();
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
        for seed in 1..=2000u64 {
            let mut w = Walk::new();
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
        }
    })
    .await
}

// All shuffles preserving each participant's own order. A word chooses
// an action and a lane, as in the longer walks below.
#[tokio::test(start_paused = true)]
async fn enumerate_mailbox_and_receipt_orders() {
    tokio::task::unconstrained(async {
        for (start, left, right) in [
            (0, [20, 0, 4, 15, 17], [26, 28, 0, 27, 35]),
            (1, [28, 0, 38, 20, 0], [8, 4, 24, 15, 18]),
            (2, [24, 0, 29, 25, 15], [288, 284, 0, 4, 17]),
            (3, [24, 0, 25, 24, 15], [8, 4, 39, 4, 19]),
            (4, [300, 280, 288, 284, 15], [20, 0, 32, 33, 18]),
        ] {
            for mut mask in (0..1024u16).filter(|m| m.count_ones() == 5) {
                let mut w = Walk::new();
                let mut full = vec![];
                let mut ticket = None;
                match start {
                    0 => {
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
                        full = w.lab.full();
                    }
                    3 => {
                        w.step(24);
                        w.lab.pump();
                    }
                    _ => w.lab.running(),
                }
                let mut a = left.into_iter();
                let mut b = right.into_iter();
                for _ in 0..10 {
                    w.step(if mask & 1 == 0 { a.next() } else { b.next() }.unwrap());
                    mask >>= 1;
                }
                drop((full, ticket));
                w.finish();
            }
        }
    })
    .await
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
    let _login = l.login(1, "key");
    l.pump();
    assert!(matches!(poll(&mut second), Poll::Ready(Err(NetCode::Busy))));
    assert!(l.lanes[0].0.m.instance("t").unwrap().unsettled());
    l.bridge.error(l.next("Stop"), "BUSY");
    l.pump();
    let mut retire = l.retire(true);
    l.pump();
    l.ok("RetireWrite");
    let _old = l.login(2, "");
    l.pump();
    l.advance_clock(4);
    l.net.login_end("t", 2);
    let mut new = l.login(3, "");
    l.pump();
    l.advance_clock(1);
    assert_eq!(poll(&mut retire), Poll::Ready(Retired::Unfinished));
    assert!(poll(&mut new).is_pending());
    l.advance_clock(4);
    assert_eq!(poll(&mut new), Poll::Ready(Err(NetCode::Busy)));
}

#[tokio::test(start_paused = true)]
async fn file_mutations_wait_for_final_receipts() {
    let mut l = Lab::new();
    let d = l.dial("t");
    l.pump();
    l.ok("StartNode");
    l.reply("Status", running(0));
    drop(d);
    l.reply("OpenDial", dial("held"));
    l.ok("CancelDial");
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
    let mut a = l.login(1, "");
    l.pump();
    l.catalog.lineage.fetch_add(1, Ordering::SeqCst);
    l.ok("StartNode");
    assert!(poll(&mut a).is_pending());
    l.pump();
    l.reply("Status", node("NeedsLogin", false));
    l.net.login_end("t", 1);
    let mut b = l.login(2, "");
    l.pump();
    l.reply("Status", node("NeedsLogin", false));
    l.reply("LoginUrl", NetReply::Text("first".into()));
    assert!(poll(&mut b).is_pending());
    l.reply("LoginUrl", NetReply::Text("second".into()));
    assert_eq!(poll(&mut b), Poll::Ready(Ok("second".into())));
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
        let _login = switch.then(|| l.login(1, "key"));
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
    let mut l = Lab::new();
    let mut a = l.login(1, "");
    l.pump();
    for _ in 0..2 {
        let id = l.next("StartNode");
        l.answered.insert(id);
        l.bridge.error(id, "LIMIT");
        l.pump();
        if let Poll::Ready(r) = poll(&mut a) {
            assert_eq!(r, Err(NetCode::Busy));
            break;
        }
        l.pump();
        assert!(poll(&mut a).is_pending());
        l.pump();
    }
    assert_eq!(l.count("StartNode"), 2);
    drop(a);
    l.pump();
    for _ in 0..actor::MAILBOX {
        drop(l.retire(true));
    }
    for epoch in 3..100 {
        let net = l.net.clone();
        let mut r: Job<_> = Box::pin(async move { net.retire("t", None, epoch, epoch != 5).await });
        assert_eq!(poll(&mut r), Poll::Ready(Retired::Unfinished));
    }
    assert_eq!(l.lanes[0].1.now.len(), actor::MAILBOX + 1);
    l.pump();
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
    rt.listed.send_replace(false);
    let mut r = l.retire(false);
    l.pump();
    assert_eq!(poll(&mut r), Poll::Ready(Retired::Unfinished));
    assert_eq!(l.count("StateExists"), 0);
    rt.listed.send_replace(true);
    let mut login = l.login(1, "");
    l.pump();
    l.reply("StartNode", NetReply::Count(0));
    assert_eq!(poll(&mut login), Poll::Ready(Err(NetCode::Internal)));
    rt.closing.store(true, Ordering::SeqCst);
    assert!(rt.actor("t").is_err());
    assert_eq!(l.retire_now(), Poll::Ready(Retired::Unfinished));
}
impl Lab {
    fn retire_now(&self) -> Poll<Retired> {
        let net = self.net.clone();
        let mut r: Job<_> = Box::pin(async move { net.retire("t", None, 2, true).await });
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
    let _b = begin(async move { net.retire("t", None, 3, true).await });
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
