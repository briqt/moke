// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::bridge::*;
use super::fake::FakeBridge;
use moke_domain::network::codes::NetCode;
use moke_domain::network::due::{Channel, Event, Settlement, Verdict};
use tokio::sync::mpsc;

#[test]
fn calls_take_their_lane_deadline_and_settlement() {
    let stop = NetCall::Stop {
        instance: "a".into(),
    };
    let close = NetCall::CloseRelay { relay: "r".into() };
    let refresh = NetCall::RefreshLocalRelay {
        relay: "r".into(),
        backend: 1,
        request: 1,
        needed: false,
    };
    let list = NetCall::RetireList;
    let identities = NetCall::IdentityList;
    assert_eq!(identities.channel(), Channel::File);
    assert_eq!(identities.timeout(), list.timeout());
    assert!(Expected::for_call(&identities).accepts(&NetReply::Ids(vec![])));
    assert!(!Expected::for_call(&identities).accepts(&NetReply::Done));
    assert_eq!(
        [&stop, &close, &list, &refresh].map(NetCall::channel),
        [
            Channel::Normal,
            Channel::Release,
            Channel::File,
            Channel::Refresh
        ]
    );
    assert_eq!(stop.timeout().as_secs(), 120);
    assert_eq!(close.timeout().as_secs(), 30);
    assert!(stop.lifecycle() && !close.lifecycle());
    let deliver = Verdict::Deliver;
    assert_eq!(Settle::Admitted.settlement(deliver), None);
    let rows = [
        (Settle::Refused, Settlement::NotExecuted),
        (Settle::Undelivered, Settlement::NotExecuted),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::NotExecuted)),
            Settlement::NotExecuted,
        ),
        (Settle::Overdue, Settlement::Overdue),
        (Settle::Answer(NetAnswer::Failed), Settlement::Failed),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::Error {
                raw: r#"{"code":"BUSY","detail":"leases"}"#.into(),
            })),
            Settlement::Error(NetCode::Busy),
        ),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::Error { raw: "?".into() })),
            Settlement::Error(NetCode::Internal),
        ),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::Done)),
            Settlement::Done(deliver),
        ),
    ];
    for (settle, want) in rows {
        assert_eq!(settle.settlement(deliver), Some(want), "{settle:?}");
        assert_eq!(settle.final_for_request(), want != Settlement::Overdue);
    }
    let admitted = Settled {
        due: 1,
        serial: 9,
        settle: Settle::Admitted,
    };
    assert_eq!(admitted.event(deliver), Event::Sent(9));
    let refused = Settled {
        settle: Settle::Refused,
        ..admitted.clone()
    };
    assert_eq!(
        refused.event(deliver),
        Event::Settle {
            serial: None,
            how: Settlement::NotExecuted
        }
    );
    assert_eq!(format!("{:?}", Secret::new("hunter2")), "Secret(..)");
}

#[test]
fn the_fake_settles_each_call_through_its_channel() {
    let bridge = FakeBridge::new();
    let (tx, mut rx) = mpsc::unbounded_channel();
    bridge.refuse(1);
    assert_eq!(
        bridge.submit(1, NetCall::SweepTickets, tx.clone()),
        Err(Refused::NotExecuted)
    );
    bridge.submit(7, NetCall::SweepTickets, tx).unwrap();
    let admitted = rx.try_recv().unwrap();
    assert_eq!((admitted.due, admitted.settle), (7, Settle::Admitted));
    let serial = admitted.serial;
    assert!(bridge.settle(serial, Settle::Overdue));
    assert!(bridge.reply(serial, NetReply::Done));
    assert!(!bridge.settle(serial + 1, Settle::Overdue));
    let first = rx.try_recv().unwrap();
    assert_eq!(
        (first.due, first.serial, first.settle),
        (7, serial, Settle::Overdue)
    );
    assert_eq!(
        rx.try_recv().unwrap().settle,
        Settle::Answer(NetAnswer::Reply(NetReply::Done))
    );
}

/// A clock whose suspend-inclusive time the test moves by hand.
#[derive(Default)]
pub(super) struct ManualClock(std::sync::atomic::AtomicU64);

impl ManualClock {
    pub(super) fn set(&self, secs: u64) {
        self.0.store(secs, std::sync::atomic::Ordering::Release);
    }
}

impl crate::clock::Clock for ManualClock {
    fn sample(&self) -> crate::clock::Sample {
        let t = Duration::from_secs(self.0.load(std::sync::atomic::Ordering::Acquire));
        crate::clock::Sample {
            elapsed: t,
            runnable: t,
        }
    }
}

use crate::control::{Notice, OperationId, RequestId};
use crate::platform::{HostAnswer, HostRequest, Pending};
use crate::port::Port;
use std::sync::Arc;
use std::time::Duration;

const ROOT: OperationId = OperationId {
    instance: 21,
    serial: 1,
};

/// Admits a network request with a settlement channel on a real ledger.
async fn admit(port: &Port, due: u64, tx: &mpsc::UnboundedSender<Settled>) -> OperationId {
    let tx = tx.clone();
    port.dispatch(move |l, now| {
        let pending = Pending {
            request: HostRequest::Net {
                call: NetCall::Status {
                    instance: "n".into(),
                },
            },
            sink: None,
            settle: Some((due, tx)),
        };
        l.request(ROOT, pending, now)
    })
    .await
    .unwrap()
    .unwrap()
}

/// Takes the next batch as the host would and returns the request IDs in it.
async fn pull(port: &Port) -> Vec<RequestId> {
    let batch = tokio::time::timeout(Duration::from_secs(5), port.next_control())
        .await
        .unwrap()
        .unwrap();
    assert!(port.ack(port.instance(), batch.sequence).await.unwrap());
    batch
        .items
        .iter()
        .filter_map(|n| match n {
            Notice::Request { id, source } if *source == ROOT.serial => Some(*id),
            _ => None,
        })
        .collect()
}

/// Delivers every notice still queued and disposes `op`; the slot must be free.
async fn reclaim(port: &Port, op: OperationId) {
    while port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
        pull(port).await;
    }
    assert!(port.dispose(op).await.unwrap(), "slot of {op:?} still held");
    assert_eq!(port.operation(op).await.unwrap(), None);
}

fn drain(rx: &mut mpsc::UnboundedReceiver<Settled>) -> Vec<Settle> {
    std::iter::from_fn(|| rx.try_recv().ok())
        .map(|s| s.settle)
        .collect()
}

const DONE: Settle = Settle::Answer(NetAnswer::Reply(NetReply::Done));

#[tokio::test(start_paused = true)]
async fn the_ledger_settles_each_network_request_once() {
    within(the_ledger_settles_each_network_request_once_steps()).await;
}

async fn the_ledger_settles_each_network_request_once_steps() {
    let clock = Arc::new(ManualClock::default());
    let port = Port::start(&tokio::runtime::Handle::current(), 21, clock.clone());
    let (tx, mut rx) = mpsc::unbounded_channel();
    let mut now = 0;
    let mut expire = async |clock: &ManualClock| {
        // Past the 30 s deadline of a status call.
        now += 31;
        clock.set(now);
        port.resume().await.unwrap();
    };

    // Closed before the host took it: certainly not executed, nothing follows.
    let op = admit(&port, 1, &tx).await;
    expire(&clock).await;
    assert!(pull(&port).await.is_empty());
    assert_eq!(drain(&mut rx), [Settle::Undelivered]);
    reclaim(&port, op).await;

    // Delivered, closed before the host read it: the host's "not executed"
    // is the final answer.
    let op = admit(&port, 2, &tx).await;
    let [id] = pull(&port).await[..] else {
        panic!()
    };
    expire(&clock).await;
    assert!(port.host_request(id).await.unwrap().is_none());
    let late = HostAnswer::Net {
        reply: NetReply::NotExecuted,
    };
    port.host_answer(id, late).await.unwrap();
    assert_eq!(
        drain(&mut rx),
        [
            Settle::Overdue,
            Settle::Answer(NetAnswer::Reply(NetReply::NotExecuted))
        ]
    );
    reclaim(&port, op).await;

    // The bridge ran it and answered late: the late success is the answer,
    // once; a repeated answer settles nothing more.
    let op = admit(&port, 3, &tx).await;
    let [id] = pull(&port).await[..] else {
        panic!()
    };
    assert!(port.host_request(id).await.unwrap().is_some());
    expire(&clock).await;
    for _ in 0..2 {
        let done = HostAnswer::Net {
            reply: NetReply::Done,
        };
        port.host_answer(id, done).await.unwrap();
    }
    assert_eq!(drain(&mut rx), [Settle::Overdue, DONE]);
    reclaim(&port, op).await;

    // An answer just before the deadline: no overdue.
    let op = admit(&port, 4, &tx).await;
    let [id] = pull(&port).await[..] else {
        panic!()
    };
    let done = HostAnswer::Net {
        reply: NetReply::Done,
    };
    port.host_answer(id, done).await.unwrap();
    expire(&clock).await;
    assert_eq!(drain(&mut rx), [DONE]);
    reclaim(&port, op).await;

    // The generic failure is final too.
    let op = admit(&port, 5, &tx).await;
    let [id] = pull(&port).await[..] else {
        panic!()
    };
    port.host_answer(id, HostAnswer::Failed).await.unwrap();
    assert_eq!(drain(&mut rx), [Settle::Answer(NetAnswer::Failed)]);
    reclaim(&port, op).await;
    // Every message named its record.
    drop(tx);
}

// ---- executor rig

use super::{Bind, Catalog, Config, Grant, Holder, HolderKind, Network, Retired, Review, Setup};
use crate::network::scope::GoScope;
use std::collections::{HashMap, HashSet};
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};

/// Suspend-inclusive time jumps by hand; runnable time is the runtime's.
pub(super) struct TestClock {
    base: tokio::time::Instant,
    jump: AtomicU64,
}

impl TestClock {
    fn new() -> Self {
        Self {
            base: tokio::time::Instant::now(),
            jump: AtomicU64::new(0),
        }
    }
    fn jump(&self, by: Duration) {
        self.jump.fetch_add(by.as_millis() as u64, Ordering::SeqCst);
    }
}

impl crate::clock::Clock for TestClock {
    fn sample(&self) -> crate::clock::Sample {
        let runnable = self.base.elapsed();
        crate::clock::Sample {
            elapsed: runnable + Duration::from_millis(self.jump.load(Ordering::SeqCst)),
            runnable,
        }
    }
}

#[derive(Default)]
pub(super) struct TestCatalog {
    lists: Mutex<std::collections::VecDeque<super::NetworkList>>,
    reads: AtomicUsize,
    records: Mutex<HashMap<String, Config>>,
    lineage: Arc<AtomicU64>,
    /// The next this many reads fail.
    unreadable: AtomicUsize,
    /// Happens while the next list of networks is being read.
    meanwhile: Mutex<Option<Box<dyn FnOnce() + Send>>>,
    /// The stored networks wait for a write to be checked.
    unsettled: AtomicBool,
}

impl Catalog for TestCatalog {
    fn tailnets(&self) -> super::Boxed<'_, super::NetworkList> {
        self.reads.fetch_add(1, Ordering::SeqCst);
        Box::pin(async {
            self.lists.lock().unwrap().pop_front().unwrap_or_else(|| {
                super::NetworkList::Values(
                    self.records
                        .lock()
                        .unwrap()
                        .values()
                        .filter(|r| matches!(r.setup, Setup::Tailnet { .. }))
                        .map(|r| r.network.clone())
                        .collect(),
                )
            })
        })
    }

    fn networks(&self) -> super::Boxed<'_, Result<Vec<Config>, NetCode>> {
        let failed = self.fails();
        let mut all: Vec<Config> = self.records.lock().unwrap().values().cloned().collect();
        all.sort_by(|a, b| a.network.cmp(&b.network));
        if let Some(happens) = self.meanwhile.lock().unwrap().take() {
            happens();
        }
        Box::pin(async move { if failed { Err(NetCode::Busy) } else { Ok(all) } })
    }

    /// A host of the same name is reached through each network.
    fn route(&self, host: &str) -> super::Boxed<'_, moke_domain::RouteDecision> {
        let found = self.records.lock().unwrap().get(host).cloned();
        let decision = login::route_through(host, found);
        Box::pin(async move { decision })
    }

    fn read(&self, network: &str) -> super::Boxed<'_, super::CatalogRead> {
        let failed = self.fails();
        let found = self.records.lock().unwrap().get(network).cloned();
        let lineage = self.lineage.load(Ordering::SeqCst);
        let unsettled = self.unsettled.load(Ordering::SeqCst);
        Box::pin(async move {
            if unsettled {
                std::future::pending::<()>().await;
            }
            if failed {
                return Err(NetCode::Busy);
            }
            Ok(found.map(|c| (c, lineage)))
        })
    }
}

impl TestCatalog {
    fn fails(&self) -> bool {
        let left = self.unreadable.load(Ordering::SeqCst);
        self.unreadable
            .store(left.saturating_sub(1), Ordering::SeqCst);
        left > 0
    }
}

/// A route review: the stored record must still be what the grant was
/// checked against, unless the test changed the route itself.
pub(super) struct Route {
    catalog: Arc<TestCatalog>,
    grant: Grant,
    changed: Arc<AtomicBool>,
    reviews: Arc<AtomicUsize>,
}

impl Review for Route {
    fn review(&mut self) -> super::Boxed<'_, Result<Grant, NetCode>> {
        self.reviews.fetch_add(1, Ordering::SeqCst);
        let changed = self.changed.load(Ordering::SeqCst);
        Box::pin(async move {
            if changed {
                return Err(NetCode::RouteChanged);
            }
            match self.catalog.read(&self.grant.network).await? {
                Some((c, lineage)) if c.grants(&self.grant) => Ok(Grant {
                    lineage,
                    ..self.grant.clone()
                }),
                _ => Err(NetCode::RouteChanged),
            }
        })
    }
}

type Policy = Box<dyn Fn(&NetCall) -> Option<NetReply> + Send + Sync>;

pub(super) struct Rig {
    net: Network,
    bridge: Arc<FakeBridge>,
    catalog: Arc<TestCatalog>,
    clock: Arc<TestClock>,
    lineage: Arc<AtomicU64>,
    handled: Arc<Mutex<HashSet<u64>>>,
    policy: Arc<Mutex<Policy>>,
    poke: Arc<tokio::sync::Notify>,
    revoked: Arc<Mutex<Vec<OperationId>>>,
    changed: Arc<AtomicBool>,
}

const NET_ROOT: OperationId = OperationId {
    instance: 30,
    serial: 5,
};
/// The storage binding whose epochs the retirements count in.
const STORE: OperationId = OperationId {
    instance: 30,
    serial: 4,
};
const LIMIT: Duration = Duration::from_secs(600);

fn running(leases: u32) -> NetReply {
    NetReply::Json(format!(
        r#"{{"state":"Running","ips":["100.64.0.2"],"tailnet":"t","loginName":"u","haveNodeKey":true,"leases":{leases}}}"#
    ))
}

fn node(state: &str, have_key: bool) -> NetReply {
    NetReply::Json(format!(
        r#"{{"state":"{state}","haveNodeKey":{have_key},"leases":0}}"#
    ))
}

fn dial(user: &str) -> NetReply {
    NetReply::Dial {
        host: "127.0.0.1".into(),
        port: 1080,
        username: user.into(),
        password: Secret::new("p"),
    }
}

/// Answers the routine calls; tests leave the rest pending and settle them.
fn routine(call: &NetCall) -> Option<NetReply> {
    use NetCall::*;
    Some(match call {
        StartNode { .. } | StartProxy { .. } | Stop { .. } | Logout { .. } => NetReply::Done,
        Status { .. } => running(0),
        Leases { .. } => NetReply::Count(0),
        SweepTickets | Evicted { .. } | CancelDial { .. } | CloseRelay { .. } => NetReply::Done,
        MarkerRead { .. } => NetReply::Exists(true),
        StateExists { .. } => NetReply::Exists(false),
        MarkerWrite { .. } | MarkerClear { .. } | StateDelete { .. } => NetReply::Done,
        RetireWrite { .. } | RetireClear { .. } => NetReply::Done,
        RetireList | IdentityList => NetReply::Ids(vec![]),
        _ => return None,
    })
}

/// A session that is neither stopped nor under review, while the senders live.
fn standing() -> (super::actor::RelaySession, impl Sized) {
    let (review, resume) = tokio::sync::watch::channel((0, Some(true)));
    let (end, stop) = tokio::sync::watch::channel(false);
    (super::actor::RelaySession { resume, stop }, (review, end))
}

fn tailnet(id: &str) -> Config {
    Config {
        network: id.into(),
        revision: 1,
        epoch: 1,
        setup: Setup::Tailnet {
            control: "https://control.example".into(),
            device_name: String::new(),
            invalid_control: false,
        },
    }
}

fn proxy(id: &str, revision: i32) -> Config {
    Config {
        network: id.into(),
        revision,
        epoch: 1,
        setup: Setup::Proxy {
            kind: "socks5".into(),
            host: format!("proxy{revision}.example"),
            port: 1080,
            username: Secret::new("u"),
            password: Secret::new("p"),
            ca: String::new(),
        },
    }
}

impl Rig {
    async fn new() -> Self {
        Self::with(routine).await
    }

    async fn with(policy: fn(&NetCall) -> Option<NetReply>) -> Self {
        let bridge = Arc::new(FakeBridge::new());
        let lineage = Arc::new(AtomicU64::new(1));
        let catalog = Arc::new(TestCatalog {
            lists: Mutex::default(),
            reads: AtomicUsize::default(),
            records: Mutex::default(),
            lineage: lineage.clone(),
            unreadable: AtomicUsize::default(),
            meanwhile: Mutex::default(),
            unsettled: AtomicBool::default(),
        });
        let clock = Arc::new(TestClock::new());
        let net = Network::with_scope(GoScope::new());
        let admitted = net.open(Bind {
            root: NET_ROOT,
            bridge: bridge.clone(),
            catalog: catalog.clone(),
            clock: clock.clone(),
            lineage: lineage.clone(),
            handle: tokio::runtime::Handle::current(),
            model: "Phone".into(),
            instance: 0xab,
        });
        assert_eq!(admitted, crate::control::Admission::Accepted);
        let rig = Self {
            net,
            bridge,
            catalog,
            clock,
            lineage,
            handled: Arc::default(),
            policy: Arc::new(Mutex::new(Box::new(policy))),
            poke: Arc::default(),
            revoked: Arc::default(),
            changed: Arc::default(),
        };
        rig.respond();
        if policy(&NetCall::RetireList).is_some() {
            rig.listed().await;
        }
        rig
    }

    /// Starts an open relay on network `id` for a session in good standing.
    async fn start(&self, relay: &super::RelayLease, id: &str) -> Result<(), NetCode> {
        let (session, _live) = standing();
        let auth = RelayAuth::new(vec![7; 32]);
        let mut route = self.route(id);
        let starting = within(relay.start_local(60001, auth, session, &mut route));
        let (started, ()) = tokio::join!(starting, async {
            let call = self.next(is("StartLocalRelay")).await;
            self.bridge.reply(call, NetReply::Done);
        });
        started
    }

    /// Waits until the startup listing is in.
    async fn listed(&self) {
        assert!(within(self.net.listed()).await);
    }

    /// Answers every unhandled call the policy covers, as calls arrive.
    fn respond(&self) {
        let bridge = self.bridge.clone();
        let handled = self.handled.clone();
        let policy = self.policy.clone();
        let poke = self.poke.clone();
        let mut sent = bridge.subscribe();
        tokio::spawn(async move {
            loop {
                for (serial, call) in bridge.calls() {
                    if handled.lock().unwrap().contains(&serial) {
                        continue;
                    }
                    let reply = (policy.lock().unwrap())(&call);
                    if let Some(reply) = reply {
                        handled.lock().unwrap().insert(serial);
                        bridge.reply(serial, reply);
                    }
                }
                tokio::select! {
                    r = sent.changed() => if r.is_err() { return },
                    _ = poke.notified() => {}
                }
            }
        });
    }

    fn set_policy(&self, policy: impl Fn(&NetCall) -> Option<NetReply> + Send + Sync + 'static) {
        *self.policy.lock().unwrap() = Box::new(policy);
        self.poke.notify_one();
    }

    fn put(&self, config: Config) {
        self.catalog
            .records
            .lock()
            .unwrap()
            .insert(config.network.clone(), config);
    }

    fn grant(&self, id: &str) -> Grant {
        let c = self.catalog.records.lock().unwrap()[id].clone();
        c.grant(self.lineage.load(Ordering::SeqCst))
    }

    fn route(&self, id: &str) -> Route {
        Route {
            catalog: self.catalog.clone(),
            grant: self.grant(id),
            changed: self.changed.clone(),
            reviews: Arc::default(),
        }
    }

    fn holder(&self, serial: u64, kind: HolderKind) -> Holder {
        let root = OperationId {
            instance: 30,
            serial,
        };
        let revoked = self.revoked.clone();
        Holder {
            root,
            kind,
            revoke: Arc::new(move || revoked.lock().unwrap().push(root)),
        }
    }

    /// The next unhandled call matching `pick`, now handled by the test.
    async fn next(&self, pick: impl Fn(&NetCall) -> bool) -> u64 {
        let mut sent = self.bridge.subscribe();
        let wait = async {
            loop {
                let found = self
                    .bridge
                    .calls()
                    .into_iter()
                    .find(|(s, c)| !self.handled.lock().unwrap().contains(s) && pick(c));
                if let Some((serial, _)) = found {
                    self.handled.lock().unwrap().insert(serial);
                    return serial;
                }
                sent.changed().await.unwrap();
            }
        };
        tokio::time::timeout(LIMIT, wait)
            .await
            .expect("the call never came")
    }

    /// Waits until `n` calls matching `pick` were sent, answered or not;
    /// the last one's request number.
    async fn seen(&self, n: usize, pick: impl Fn(&NetCall) -> bool) -> u64 {
        let found = self
            .bridge
            .wait(n, LIMIT, pick)
            .await
            .expect("too few calls");
        found[n - 1]
    }

    fn count(&self, pick: impl Fn(&NetCall) -> bool) -> usize {
        self.bridge.find(pick).len()
    }

    fn bump_lineage(&self) {
        self.lineage.fetch_add(1, Ordering::SeqCst);
    }

    /// Each executor has processed the operations queued before the probe.
    async fn settle(&self) {
        for actor in self.net.runtime().unwrap().actors() {
            probe(&actor).await;
        }
    }

    async fn dial(&self, id: &str, holder: u64) -> Result<super::Lease, NetCode> {
        let mut route = self.route(id);
        self.net
            .open_dial(
                self.holder(holder, HolderKind::Session),
                self.grant(id),
                None,
                &mut route,
            )
            .await
    }

    fn spawn_dial(
        &self,
        id: &str,
        holder: u64,
    ) -> tokio::task::JoinHandle<Result<super::Lease, NetCode>> {
        let net = self.net.clone();
        let grant = self.grant(id);
        let mut route = self.route(id);
        let holder = self.holder(holder, HolderKind::Session);
        tokio::spawn(async move { net.open_dial(holder, grant, None, &mut route).await })
    }

    fn spawn_retire(&self, id: &str, local_only: bool) -> tokio::task::JoinHandle<Retired> {
        let net = self.net.clone();
        let config = self.catalog.records.lock().unwrap().get(id).cloned();
        let id = id.to_owned();
        tokio::spawn(async move { net.retire(STORE, &id, config, 2, local_only).await })
    }
}

async fn probe(actor: &super::actor::ActorRef) -> usize {
    let (tx, rx) = tokio::sync::oneshot::channel();
    actor.post(super::actor::Op::Probe(tx)).unwrap();
    within(rx).await.unwrap()
}

/// Every wait in these tests has an upper bound.
async fn within<T>(f: impl std::future::Future<Output = T>) -> T {
    tokio::time::timeout(LIMIT, f).await.expect("timed out")
}

fn is<'a>(name: &'a str) -> impl Fn(&NetCall) -> bool + 'a {
    move |c| call_name(c) == name
}

fn call_name(c: &NetCall) -> &'static str {
    use NetCall::*;
    match c {
        StartNode { .. } => "StartNode",
        StartProxy { .. } => "StartProxy",
        Stop { .. } => "Stop",
        Logout { .. } => "Logout",
        LoginUrl { .. } => "LoginUrl",
        Status { .. } => "Status",
        Peers { .. } => "Peers",
        Resolve { .. } => "Resolve",
        Leases { .. } => "Leases",
        SweepTickets => "SweepTickets",
        DialError { .. } => "DialError",
        OpenDial { .. } => "OpenDial",
        OpenRelay { .. } => "OpenRelay",
        StartLocalRelay { .. } => "StartLocalRelay",
        RefreshLocalRelay { .. } => "RefreshLocalRelay",
        CancelDial { .. } => "CancelDial",
        CloseRelay { .. } => "CloseRelay",
        MarkerRead { .. } => "MarkerRead",
        MarkerWrite { .. } => "MarkerWrite",
        MarkerClear { .. } => "MarkerClear",
        StateExists { .. } => "StateExists",
        StateDelete { .. } => "StateDelete",
        RetireList => "RetireList",
        IdentityList => "IdentityList",
        RetireWrite { .. } => "RetireWrite",
        RetireClear { .. } => "RetireClear",
        Evicted { .. } => "Evicted",
    }
}

/// The names of the calls sent so far that are not routine noise.
fn trail(rig: &Rig, skip: &[&str]) -> Vec<&'static str> {
    rig.bridge
        .calls()
        .iter()
        .map(|(_, c)| call_name(c))
        .filter(|n| !skip.contains(n))
        .collect()
}

const NOISE: [&str; 5] = [
    "RetireList",
    "IdentityList",
    "SweepTickets",
    "Evicted",
    "MarkerWrite",
];

/// Routine answers, but tickets and relays stay pending for the test.
fn manual_open(call: &NetCall) -> Option<NetReply> {
    match call {
        NetCall::OpenDial { .. } | NetCall::OpenRelay { .. } => None,
        c => routine(c),
    }
}

/// The same, with a node that needs a browser login.
fn waiting(call: &NetCall) -> Option<NetReply> {
    match call {
        NetCall::OpenDial { .. } | NetCall::OpenRelay { .. } => None,
        c => login::signed_out(c),
    }
}

#[tokio::test(start_paused = true)]
async fn a_ticket_goes_through_start_readiness_and_delivery() {
    let rig = Rig::with(manual_open).await;
    rig.put(tailnet("t"));
    let dialing = rig.spawn_dial("t", 10);
    let open = rig.next(is("OpenDial")).await;
    assert_eq!(
        trail(&rig, &NOISE),
        ["MarkerRead", "StartNode", "Status", "OpenDial"]
    );
    rig.bridge.reply(open, dial("ticket-1"));
    let lease = within(dialing).await.unwrap().unwrap();
    assert_eq!(
        (lease.username.as_str(), lease.network()),
        ("ticket-1", "t")
    );
    // A completed ticket belongs to the bridge's own count: nothing returns it.
    lease.complete(true);
    rig.settle().await;
    assert_eq!(rig.count(is("CancelDial")), 0);
    // The next ticket reuses the running node after checking it is ready.
    rig.put(proxy("p", 1));
    let again = rig.spawn_dial("t", 11);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("ticket-2"));
    drop(within(again).await.unwrap().unwrap());
    let cancel = rig.seen(1, is("CancelDial")).await;
    assert_eq!(
        rig.bridge.call(cancel),
        Some(NetCall::CancelDial {
            username: "ticket-2".into()
        })
    );
    assert_eq!(rig.count(is("StartNode")), 1);
}

/// E1: a waiter that leaves before readiness opens nothing; one that leaves
/// with the opening call in flight gets its ticket returned exactly once.
#[tokio::test(start_paused = true)]
async fn e1_a_waiter_that_leaves_opens_nothing_or_returns_once() {
    let rig = Rig::with(|c| match c {
        NetCall::Status { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(tailnet("t"));
    let dialing = rig.spawn_dial("t", 10);
    let status = rig.next(is("Status")).await;
    dialing.abort();
    let _ = within(dialing).await;
    rig.bridge.reply(status, running(0));
    rig.settle().await;
    assert_eq!(rig.count(is("OpenDial")), 0);
    // The executor is free: retiring does not wait for the readiness budget.
    rig.set_policy(routine);
    let before = tokio::time::Instant::now();
    let retired = within(rig.spawn_retire("t", true)).await.unwrap();
    assert_eq!(retired, Retired::Cleared { logged_out: true });
    assert!(before.elapsed() < Duration::from_secs(5));

    // With the opening call in flight.
    let rig = Rig::with(manual_open).await;
    rig.put(proxy("p", 1));
    let dialing = rig.spawn_dial("p", 10);
    let open = rig.next(is("OpenDial")).await;
    dialing.abort();
    let _ = within(dialing).await;
    rig.settle().await;
    assert_eq!(rig.count(is("CancelDial")), 0);
    rig.bridge.reply(open, dial("late"));
    rig.seen(1, is("CancelDial")).await;
    rig.settle().await;
    assert_eq!(rig.count(is("CancelDial")), 1);
}

/// E3: retiring while a ticket is being opened returns it exactly once;
/// a new ticket is refused until the retirement settles.
#[tokio::test(start_paused = true)]
async fn e3_retiring_returns_a_ticket_in_flight_once() {
    let rig = Rig::with(|c| match c {
        NetCall::Stop { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("p", 1));
    let dialing = rig.spawn_dial("p", 10);
    let open = rig.next(is("OpenDial")).await;
    let retiring = rig.spawn_retire("p", true);
    rig.seen(1, is("Evicted")).await;
    // The holder was asked to finish.
    assert_eq!(rig.revoked.lock().unwrap().len(), 1);
    assert_eq!(within(rig.dial("p", 11)).await.unwrap_err(), NetCode::Busy);
    rig.bridge.reply(open, dial("raced"));
    assert_eq!(within(dialing).await.unwrap().unwrap_err(), NetCode::Busy);
    rig.seen(1, is("CancelDial")).await;
    let stop = rig.next(is("Stop")).await;
    assert_eq!(within(rig.dial("p", 12)).await.unwrap_err(), NetCode::Busy);
    rig.bridge.reply(stop, NetReply::Done);
    assert_eq!(
        within(retiring).await.unwrap(),
        Retired::Cleared { logged_out: true }
    );
    rig.settle().await;
    assert_eq!(rig.count(is("CancelDial")), 1);
    assert_eq!(rig.count(is("Stop")), 1);
}

/// E9: relays close only once opened, exactly once, whoever drops them.
#[tokio::test(start_paused = true)]
async fn e9_relays_close_once_and_only_after_opening() {
    let rig = Rig::with(manual_open).await;
    rig.put(proxy("p", 1));
    let relay = |rig: &Rig, holder: u64, kind| {
        let net = rig.net.clone();
        let grant = rig.grant("p");
        let mut route = rig.route("p");
        let holder = rig.holder(holder, kind);
        tokio::spawn(async move {
            net.open_relay(holder, grant, "100.64.0.9".into(), &mut route)
                .await
        })
    };
    // Revoked while opening: no close before the receipt, one after.
    let opening = relay(&rig, 10, HolderKind::Session);
    let open = rig.next(is("OpenRelay")).await;
    opening.abort();
    let _ = within(opening).await;
    rig.settle().await;
    assert_eq!(rig.count(is("CloseRelay")), 0);
    rig.bridge.reply(open, NetReply::Port(40000));
    rig.seen(1, is("CloseRelay")).await;

    // A guard keeps its relay through revocation and closes it when it is done.
    let opening = relay(&rig, 11, HolderKind::Guard);
    let open = rig.next(is("OpenRelay")).await;
    rig.bridge.reply(open, NetReply::Port(40001));
    let lease = within(opening).await.unwrap().unwrap();
    assert_eq!(lease.port, 40001);
    let started = rig.start(&lease, "p").await;
    assert_eq!(started, Ok(()));
    rig.set_policy(|c| match c {
        NetCall::CloseRelay { .. } => None,
        c => manual_open(c),
    });
    let retiring = rig.spawn_retire("p", true);
    rig.seen(1, is("Evicted")).await;
    assert!(rig.revoked.lock().unwrap().iter().any(|r| r.serial == 11));
    assert_eq!(rig.count(is("CloseRelay")), 1);
    drop(lease);
    let close = rig.next(is("CloseRelay")).await;
    // A socket error on close: the same relay is closed again.
    rig.bridge.error(close, "INTERNAL");
    let again = rig.next(is("CloseRelay")).await;
    assert_eq!(rig.bridge.call(close), rig.bridge.call(again));
    rig.bridge.reply(again, NetReply::Done);
    assert_eq!(
        within(retiring).await.unwrap(),
        Retired::Cleared { logged_out: true }
    );
    rig.settle().await;
    assert_eq!(rig.count(is("CloseRelay")), 3);
}

const STEPS: [&str; 8] = [
    "RetireWrite",
    "Logout",
    "Stop",
    "MarkerClear",
    "StateDelete",
    "RetireClear",
    "StartNode",
    "StateExists",
];

fn steps(rig: &Rig) -> Vec<&'static str> {
    trail(rig, &[])
        .into_iter()
        .filter(|n| STEPS.contains(n))
        .collect()
}

/// Starts the tailnet `t` with a ticket its session holds; the lease.
async fn running_tailnet(rig: &Rig) -> super::Lease {
    rig.put(tailnet("t"));
    let dialing = rig.spawn_dial("t", 10);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("held"));
    within(dialing).await.unwrap().unwrap()
}

/// E2: retirement runs revoke, marker, drain, logout, stop, delete, clear,
/// in that order; a failed or overdue step is resumed where it stopped.
#[tokio::test(start_paused = true)]
async fn e2_retirement_follows_its_order_and_resumes_where_it_stopped() {
    let rig = Rig::with(|c| match c {
        NetCall::RetireWrite { .. } | NetCall::StateDelete { .. } | NetCall::Stop { .. } => None,
        c => manual_open(c),
    })
    .await;
    let lease = running_tailnet(&rig).await;
    let retiring = rig.spawn_retire("t", false);
    // The marker cannot be written: holders are revoked, nothing else runs.
    let write = rig.next(is("RetireWrite")).await;
    rig.bridge.error(write, "INTERNAL");
    assert_eq!(within(retiring).await.unwrap(), Retired::Unfinished);
    assert_eq!(rig.revoked.lock().unwrap().len(), 1);
    assert_eq!(steps(&rig), ["StartNode", "RetireWrite"]);
    // Again: the marker is written, and draining waits for the session.
    let retiring = rig.spawn_retire("t", false);
    let write = rig.next(is("RetireWrite")).await;
    rig.bridge.reply(write, NetReply::Done);
    assert_eq!(within(retiring).await.unwrap(), Retired::Unfinished);
    assert_eq!(steps(&rig), ["StartNode", "RetireWrite", "RetireWrite"]);
    // The session returns its ticket: logout, then a stop that is overdue.
    let retiring = rig.spawn_retire("t", false);
    drop(lease);
    let stop = rig.next(is("Stop")).await;
    rig.bridge.settle(stop, Settle::Overdue);
    assert_eq!(within(retiring).await.unwrap(), Retired::Unfinished);
    // The late answer is the real result; deleting fails once.
    rig.bridge.reply(stop, NetReply::Done);
    let delete = rig.next(is("StateDelete")).await;
    rig.bridge.error(delete, "INTERNAL");
    let retiring = rig.spawn_retire("t", false);
    let delete = rig.next(is("StateDelete")).await;
    rig.bridge.reply(delete, NetReply::Done);
    assert_eq!(
        within(retiring).await.unwrap(),
        Retired::Cleared { logged_out: true }
    );
    assert_eq!(
        steps(&rig),
        [
            "StartNode",
            "RetireWrite",
            "RetireWrite",
            "Logout",
            "Stop",
            "MarkerClear",
            "StateDelete",
            "StateDelete",
            "RetireClear"
        ]
    );
    assert_eq!(rig.count(is("CancelDial")), 1);
}

/// E2: until the retire directory is listed nothing starts; afterwards only
/// the listed networks wait for their own cleanup.
#[tokio::test(start_paused = true)]
async fn e2_startup_cleanup_holds_listed_networks_until_cleared() {
    let rig = Rig::with(|c| match c {
        NetCall::RetireList | NetCall::RetireClear { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("a", 1));
    rig.put(proxy("b", 1));
    let list = rig.next(is("RetireList")).await;
    assert_eq!(within(rig.dial("b", 10)).await.unwrap_err(), NetCode::Busy);
    // A listing that fails is not an empty directory: it is tried again,
    // and nothing starts meanwhile.
    rig.bridge.error(list, "INTERNAL");
    let list = rig.next(is("RetireList")).await;
    assert_eq!(within(rig.dial("b", 11)).await.unwrap_err(), NetCode::Busy);
    rig.bridge
        .reply(list, NetReply::Ids(vec!["a".into(), "../x".into()]));
    rig.listed().await;
    let clear = rig.next(is("RetireClear")).await;
    assert_eq!(rig.count(is("StartProxy")), 0);
    // `a` cleans up first; `b` may start now.
    let dialing = rig.spawn_dial("b", 12);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("b"));
    within(dialing).await.unwrap().unwrap();
    assert_eq!(within(rig.dial("a", 13)).await.unwrap_err(), NetCode::Busy);
    assert_eq!(steps(&rig), ["MarkerClear", "StateDelete", "RetireClear"]);
    rig.bridge.reply(clear, NetReply::Done);
    rig.settle().await;
    let dialing = rig.spawn_dial("a", 14);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("a"));
    within(dialing).await.unwrap().unwrap();
}

/// E2: with nothing running but node state on disk, retirement starts the
/// node only to log it out, stops it again after a BUSY stop, logs out
/// once, and deletes nothing before the stop is confirmed.
#[tokio::test(start_paused = true)]
async fn e2_a_temporary_start_logs_out_once_and_stops_before_deleting() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    let stops = Arc::new(AtomicUsize::new(0));
    let counted = stops.clone();
    rig.set_policy(move |c| match c {
        NetCall::StateExists { .. } => Some(NetReply::Exists(true)),
        NetCall::Stop { .. } if counted.fetch_add(1, Ordering::SeqCst) == 0 => {
            Some(NetReply::Error {
                raw: r#"{"code":"BUSY","detail":"leases"}"#.into(),
            })
        }
        c => routine(c),
    });
    let retired = within(rig.spawn_retire("t", false)).await.unwrap();
    assert_eq!(retired, Retired::Cleared { logged_out: true });
    assert_eq!(
        steps(&rig),
        [
            "StateExists",
            "RetireWrite",
            "StartNode",
            "Logout",
            "Stop",
            "Stop",
            "MarkerClear",
            "StateDelete",
            "RetireClear"
        ]
    );
    assert_eq!(stops.load(Ordering::SeqCst), 2);
}

/// Nothing to retire: no instance, no record, nothing on disk.
#[tokio::test(start_paused = true)]
async fn e15g_absent_networks_still_evict_old_tabs() {
    let rig = Rig::with(|c| match c {
        NetCall::Evicted { .. } => None,
        NetCall::MarkerRead { .. } => Some(NetReply::Exists(false)),
        _ => routine(c),
    })
    .await;
    rig.put(tailnet("t"));
    rig.put(proxy("p", 1));
    assert_eq!(
        within(rig.spawn_retire("t", false)).await.unwrap(),
        Retired::Absent
    );
    assert_eq!(
        within(rig.spawn_retire("p", false)).await.unwrap(),
        Retired::Absent
    );
    for id in ["p", "t"] {
        let sent = |call: &NetCall| matches!(call, NetCall::Evicted { network, epoch: 2 } if network == id);
        let first = rig.next(sent).await;
        assert_eq!(rig.count(sent), 1);
        assert!(rig.bridge.reply(first, NetReply::NotExecuted));
        let second = rig.next(sent).await;
        assert!(rig.bridge.reply(second, NetReply::Done));
        rig.settle().await;
        assert_eq!(rig.count(sent), 2);
    }
    assert_eq!(steps(&rig), ["StateExists"]);
}

/// E5: after a resume every running instance is sampled once in one round
/// shared by every caller; a failed sample is not a lease count of zero; a
/// login hold that expired during the suspend ends once; missed ticks are
/// not replayed.
#[tokio::test(start_paused = true)]
async fn e5_a_resume_samples_once_per_round_and_settles_after_checking() {
    let rig = Rig::with(waiting).await;
    rig.put(tailnet("a"));
    rig.put(proxy("b", 1));
    // `a` runs for a login that holds it; `b` runs for a ticket.
    assert_eq!(within(rig.log_in("a", "")).await, Ok(login::PAGE.into()));
    let dialing = rig.spawn_dial("b", 10);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("b"));
    within(dialing).await.unwrap().unwrap().complete(true);
    rig.settle().await;
    let status_before = rig.count(is("Status"));
    rig.set_policy(|c| match c {
        NetCall::Leases { .. } => Some(NetReply::Error {
            raw: r#"{"code":"NOT_STARTED","detail":""}"#.into(),
        }),
        c => waiting(c),
    });
    rig.clock.jump(Duration::from_secs(30 * 60));
    let ids = vec!["a".to_string(), "b".to_string(), "c".to_string()];
    let rounds = [
        rig.net.resumed(ids.clone()),
        rig.net.resumed(ids.clone()),
        rig.net.resumed(ids.clone()),
    ];
    let results = within(futures_join(rounds)).await;
    for r in results {
        assert_eq!(r, [true, false, true]);
    }
    assert_eq!(rig.count(is("Status")) - status_before, 1);
    assert_eq!(rig.count(is("Leases")), 1);
    // `b` was not judged idle on a failed sample; `a` just lost its hold
    // and gets the full idle time before it stops, once.
    assert_eq!(rig.count(is("Stop")), 0);
    rig.set_policy(waiting);
    tokio::time::advance(Duration::from_secs(45)).await;
    rig.seen(status_before + 2, is("Status")).await;
    assert_eq!(
        rig.count(|c| matches!(c, NetCall::Stop { instance } if instance == "a")),
        0
    );
    tokio::time::advance(Duration::from_secs(30)).await;
    rig.seen(1, |c| matches!(c, NetCall::Stop{instance} if instance=="a"))
        .await;
    assert_eq!(
        rig.count(|c| matches!(c, NetCall::Stop { instance } if instance == "a")),
        1
    );
}

async fn futures_join<F: std::future::Future>(futures: [F; 3]) -> Vec<F::Output> {
    let [a, b, c] = futures;
    let (a, b, c) = tokio::join!(a, b, c);
    vec![a, b, c]
}

/// E7: networks do not wait for each other.
#[tokio::test(start_paused = true)]
async fn e7_a_stuck_network_does_not_hold_up_another() {
    let rig = Rig::with(|c| match c {
        NetCall::Stop { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("a", 1));
    rig.put(proxy("b", 1));
    let dialing = rig.spawn_dial("a", 10);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("a"));
    drop(within(dialing).await.unwrap().unwrap());
    let stuck = rig.spawn_retire("a", true);
    rig.next(is("Stop")).await;
    let dialing = rig.spawn_dial("b", 11);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("b"));
    within(dialing).await.unwrap().unwrap();
    let live = within(rig.net.live(vec!["b".into(), "a".into()], false)).await;
    assert!(live[0].running && live[1].retiring);
    stuck.abort();
}

/// A review that waits until the test lets it finish.
struct Held {
    inner: Route,
    go: Option<tokio::sync::oneshot::Receiver<()>>,
}

impl Review for Held {
    fn review(&mut self) -> super::Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move {
            if let Some(go) = self.go.take() {
                let _ = go.await;
            }
            self.inner.review().await
        })
    }
}

/// E8: authority and fences interleaved with storage writes.
#[tokio::test(start_paused = true)]
async fn e8_authority_and_fences_decide_what_is_delivered() {
    let rig = Rig::with(manual_open).await;
    rig.put(proxy("p", 1));

    // 1. A grant read before the network was deleted and made again under
    //    the same ID is refused; nothing starts.
    let old = rig.grant("p");
    let mut route = rig.route("p");
    rig.put(Config {
        epoch: 2,
        ..proxy("p", 1)
    });
    rig.bump_lineage();
    let refused = rig
        .net
        .open_dial(rig.holder(10, HolderKind::Session), old, None, &mut route);
    assert_eq!(within(refused).await.unwrap_err(), NetCode::RouteChanged);
    assert_eq!(rig.count(is("StartProxy")), 0);

    // 2. Unrelated writes at admission and again while the bridge holds
    // the request: recheck the same route and deliver the original ticket.
    let grant = rig.grant("p");
    let mut route = rig.route("p");
    rig.bump_lineage();
    let net = rig.net.clone();
    let holder = rig.holder(11, HolderKind::Session);
    let dialing = tokio::spawn(async move {
        let result = net.open_dial(holder, grant, None, &mut route).await;
        (result, route.reviews.load(Ordering::SeqCst))
    });
    let open = rig.next(is("OpenDial")).await;
    rig.bump_lineage();
    rig.bridge.reply(open, dial("two"));
    let (lease, reviews) = within(dialing).await.unwrap();
    assert_eq!((lease.unwrap().username, reviews), ("two".into(), 2));
    assert_eq!(rig.count(is("StartProxy")), 1);
    assert_eq!(rig.count(is("OpenDial")), 1);

    // 7. The proxy changed its configuration after the route was checked:
    //    refused, and nothing opens with the new configuration.
    let grant = rig.grant("p");
    let mut route = rig.route("p");
    rig.put(Config {
        epoch: 2,
        ..proxy("p", 2)
    });
    rig.bump_lineage();
    let refused = rig
        .net
        .open_dial(rig.holder(12, HolderKind::Session), grant, None, &mut route);
    assert_eq!(within(refused).await.unwrap_err(), NetCode::RouteChanged);
    assert_eq!(rig.count(is("OpenDial")), 1);

    // 3, 4. A fence installed before the generation moves refuses even a
    //    current grant; once it drops, tickets open again.
    let fence = rig.net.fence("p");
    assert_eq!(within(rig.dial("p", 13)).await.unwrap_err(), NetCode::Busy);
    drop(fence);
    let dialing = rig.spawn_dial("p", 14);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("four"));
    within(dialing).await.unwrap().unwrap();

    // 9. A relay opening when a fence goes up: never delivered, closed once.
    let net = rig.net.clone();
    let grant = rig.grant("p");
    let mut route = rig.route("p");
    let holder = rig.holder(15, HolderKind::Guard);
    let opening = tokio::spawn(async move {
        net.open_relay(holder, grant, "100.64.0.9".into(), &mut route)
            .await
    });
    let open = rig.next(is("OpenRelay")).await;
    let fence = rig.net.fence("p");
    rig.settle().await;
    rig.bridge.reply(open, NetReply::Port(40002));
    assert_eq!(within(opening).await.unwrap().unwrap_err(), NetCode::Busy);
    rig.seen(1, is("CloseRelay")).await;
    drop(fence);

    // 10. Under review when a fence goes up: not delivered, returned once,
    //     and no review opens another ticket.
    let (go, wait) = tokio::sync::oneshot::channel();
    let mut held = Held {
        inner: rig.route("p"),
        go: Some(wait),
    };
    let net = rig.net.clone();
    let grant = rig.grant("p");
    let holder = rig.holder(16, HolderKind::Session);
    let dialing = tokio::spawn(async move { net.open_dial(holder, grant, None, &mut held).await });
    let open = rig.next(is("OpenDial")).await;
    rig.bump_lineage();
    rig.bridge.reply(open, dial("ten"));
    rig.settle().await;
    let fence = rig.net.fence("p");
    rig.settle().await;
    go.send(()).unwrap();
    assert_eq!(within(dialing).await.unwrap().unwrap_err(), NetCode::Busy);
    rig.settle().await;
    assert_eq!(
        rig.count(|c| matches!(c, NetCall::CancelDial { username } if username == "ten")),
        1
    );
    assert_eq!(rig.count(is("OpenDial")), 3);
    drop(fence);
}

/// A later view may authorize the same open relay, but never a replacement
/// route or network. Each case settles exactly the lease that was opened.
#[tokio::test(start_paused = true)]
async fn e8_a_relay_in_flight_rechecks_the_original_route() {
    for change in ["unrelated", "jump", "epoch"] {
        let rig = Rig::with(manual_open).await;
        rig.put(proxy("p", 1));
        let mut route = rig.route("p");
        let opening = rig.net.open_relay(
            rig.holder(1, HolderKind::Guard),
            rig.grant("p"),
            "target".into(),
            &mut route,
        );
        let write = async {
            let open = rig.next(is("OpenRelay")).await;
            match change {
                "jump" => rig.changed.store(true, Ordering::SeqCst),
                "epoch" => rig.put(Config {
                    epoch: 2,
                    ..proxy("p", 1)
                }),
                _ => {}
            }
            rig.bump_lineage();
            let Some(NetCall::OpenRelay { relay, .. }) = rig.bridge.call(open) else {
                unreachable!()
            };
            rig.bridge.reply(open, NetReply::Port(40001));
            relay
        };
        let (result, id) = within(async { tokio::join!(opening, write) }).await;
        assert_eq!(route.reviews.load(Ordering::SeqCst), 1);
        if change == "unrelated" {
            let lease = result.unwrap();
            assert_eq!(lease.relay, id);
            assert_eq!(rig.count(is("CloseRelay")), 0);
            drop(lease);
        } else {
            assert_eq!(result.unwrap_err(), NetCode::RouteChanged);
        }
        rig.seen(
            1,
            |c| matches!(c, NetCall::CloseRelay { relay } if relay == &id),
        )
        .await;
        assert_eq!(rig.count(is("OpenRelay")), 1);
        assert_eq!(rig.count(is("CloseRelay")), 1);
    }
}

/// E8: a host route that changed while the node became ready is reviewed
/// again and refused before anything resolves or opens.
#[tokio::test(start_paused = true)]
async fn e8_a_route_changed_during_readiness_opens_nothing() {
    let rig = Rig::with(|c| match c {
        NetCall::Status { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(tailnet("t"));
    let net = rig.net.clone();
    let grant = rig.grant("t");
    let mut route = rig.route("t");
    let resolving = tokio::spawn(async move { net.resolve(grant, "host", 22, &mut route).await });
    let status = rig.next(is("Status")).await;
    // The host moved behind a jump host: the network itself is unchanged.
    rig.changed.store(true, Ordering::SeqCst);
    rig.bump_lineage();
    rig.bridge.reply(status, running(0));
    assert_eq!(
        within(resolving).await.unwrap().unwrap_err(),
        NetCode::RouteChanged
    );
    assert_eq!(rig.count(is("Resolve")) + rig.count(is("OpenDial")), 0);
}

/// E8: fences held while a network is retired and until the restore that
/// asked for it ends: nothing restarts it; afterwards the same ID starts a
/// fresh identity.
#[tokio::test(start_paused = true)]
async fn e8_a_held_fence_keeps_a_retired_network_from_restarting() {
    let rig = Rig::with(manual_open).await;
    let lease = running_tailnet(&rig).await;
    let _connection = lease.complete(true);
    let fence = rig.net.fence("t");
    let retired = within(rig.spawn_retire("t", true)).await.unwrap();
    assert_eq!(retired, Retired::Cleared { logged_out: true });
    // The session's connection outlived its ticket: it is revoked too.
    assert_eq!(
        *rig.revoked.lock().unwrap(),
        [OperationId {
            instance: 30,
            serial: 10
        }]
    );
    assert_eq!(within(rig.dial("t", 11)).await.unwrap_err(), NetCode::Busy);
    assert_eq!(rig.count(is("StartNode")), 1);
    drop(fence);
    let refused = within(rig.dial("t", 12)).await.unwrap_err();
    assert_eq!(refused, NetCode::NeedsLogin);
    assert_eq!(rig.count(is("StartNode")), 1);
    assert_eq!(within(rig.log_in("t", "")).await, Ok(String::new()));
    assert_eq!(rig.count(is("StartNode")), 2);
    assert_eq!(rig.count(is("StateDelete")), 1);
}

/// A registration with a new key stops the old node in the same step that
/// records the switch: while that stop is in flight no idle tick stops the
/// node again.
#[tokio::test(start_paused = true)]
async fn a_key_switch_stops_the_old_node_in_one_step() {
    let rig = Rig::with(|c| match c {
        NetCall::Stop { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(tailnet("t"));
    assert_eq!(within(rig.log_in("t", "")).await, Ok(String::new()));
    let mut switching = Box::pin(rig.log_in("t", "key"));
    races::pending(switching.as_mut());
    let stop = rig.next(is("Stop")).await;
    assert_eq!(within(rig.dial("t", 77)).await.unwrap_err(), NetCode::Busy);
    tokio::time::advance(Duration::from_secs(120)).await;
    rig.net
        .runtime()
        .unwrap()
        .actor("t")
        .unwrap()
        .now
        .send(super::actor::Now::Tick)
        .ok()
        .unwrap();
    rig.settle().await;
    assert_eq!(rig.count(is("Stop")), 1);
    assert_eq!(steps(&rig), ["StartNode", "Stop"]);
    rig.bridge.reply(stop, NetReply::Done);
    assert_eq!(within(switching).await, Ok(String::new()));
    assert_eq!(
        steps(&rig),
        [
            "StartNode",
            "Stop",
            "RetireWrite",
            "MarkerClear",
            "StateDelete",
            "RetireClear",
            "StartNode"
        ]
    );
    let keys: Vec<String> = rig
        .bridge
        .calls()
        .into_iter()
        .filter_map(|(_, c)| match c {
            NetCall::StartNode { auth_key, .. } => Some(auth_key.expose().to_owned()),
            _ => None,
        })
        .collect();
    assert_eq!(keys, ["", "key"]);
}

/// The login fetches a URL once the node needs one, and logs an expired
/// node out before asking again.
#[tokio::test(start_paused = true)]
async fn a_login_fetches_its_url_or_logs_an_expired_node_out_first() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    rig.set_policy(|c| match c {
        NetCall::Status { .. } => Some(node("NeedsLogin", false)),
        NetCall::LoginUrl { .. } => Some(NetReply::Text("https://login.example/a".into())),
        c => routine(c),
    });
    let page = within(rig.log_in("t", "")).await;
    assert_eq!(page, Ok("https://login.example/a".into()));
    // Running with a key already past its expiry.
    let statuses = Arc::new(AtomicUsize::new(0));
    let seen = statuses.clone();
    rig.set_policy(move |c| match c {
        NetCall::Status { .. } => Some(if seen.fetch_add(1, Ordering::SeqCst) == 0 {
            NetReply::Json(r#"{"state":"Running","keyExpiry":1,"haveNodeKey":true}"#.into())
        } else {
            node("NeedsLogin", true)
        }),
        NetCall::LoginUrl { .. } => Some(NetReply::Text("https://login.example/b".into())),
        c => routine(c),
    });
    let page = within(rig.log_in("t", "")).await;
    assert_eq!(page, Ok("https://login.example/b".into()));
    assert_eq!(rig.count(is("Logout")), 1);
    assert_eq!(rig.count(is("LoginUrl")), 2);
}

/// B1: starting and opening a ticket are never split by an idle stop: a
/// reclaim and ticks that come while the start or the ticket is in flight
/// leave the instance alone even though it reports no lease. A reclaim for
/// another network's start leaves a node with a login hold.
#[tokio::test(start_paused = true)]
async fn b1_reclaim_never_lands_between_start_and_ticket() {
    let rig = Rig::with(|c| match c {
        NetCall::StartProxy { .. } => None,
        c => waiting(c),
    })
    .await;
    rig.put(tailnet("t"));
    rig.put(proxy("p", 1));
    rig.put(proxy("q", 1));
    // `t` waits for its browser login.
    assert_eq!(within(rig.log_in("t", "")).await, Ok(login::PAGE.into()));
    let reclaim = |rig: &Rig| {
        let rt = rig.net.runtime().unwrap();
        for actor in rt.actors() {
            let _ = actor.now.send(super::actor::Now::Tick);
        }
        tokio::spawn(async move { super::reap::reclaim(&rt, "q").await })
    };
    let stops = |rig: &Rig| {
        rig.count(|c| matches!(c, NetCall::Stop { instance } if instance.starts_with("p-")))
    };
    // While `p` starts.
    let dialing = rig.spawn_dial("p", 10);
    let start = rig.next(is("StartProxy")).await;
    within(reclaim(&rig)).await.unwrap();
    assert_eq!(stops(&rig), 0);
    // Started, its ticket in flight; a sample now finds no lease.
    rig.bridge.reply(start, NetReply::Done);
    let open = rig.next(is("OpenDial")).await;
    within(reclaim(&rig)).await.unwrap();
    rig.settle().await;
    assert_eq!(stops(&rig), 0);
    assert!(rig.count(is("Leases")) >= 1);
    rig.bridge.reply(open, dial("p"));
    within(dialing).await.unwrap().unwrap().complete(true);
    // `q` finds no room: the reclaim leaves `t` alone and frees nothing.
    rig.set_policy(|c| match c {
        NetCall::StartProxy { instance, .. } if instance.contains("-") => Some(NetReply::Error {
            raw: r#"{"code":"LIMIT","detail":"16"}"#.into(),
        }),
        c => waiting(c),
    });
    assert_eq!(within(rig.dial("q", 11)).await.unwrap_err(), NetCode::Limit);
    assert_eq!(
        rig.count(|c| matches!(c, NetCall::Stop { instance } if instance == "t")),
        0
    );
}

/// B2: a revocation takes effect before a start returns: its waiter is not
/// given the result, but the late success is registered and stopped at
/// once, not when some later timer looks again.
#[tokio::test(start_paused = true)]
async fn b2_a_start_that_returns_after_revocation_is_still_stopped() {
    let rig = Rig::with(|c| match c {
        NetCall::StartProxy { .. } => None,
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("p", 1));
    let dialing = rig.spawn_dial("p", 10);
    let start = rig.next(is("StartProxy")).await;
    let retiring = rig.spawn_retire("p", true);
    assert_eq!(within(dialing).await.unwrap().unwrap_err(), NetCode::Busy);
    let returned = tokio::time::Instant::now();
    rig.bridge.reply(start, NetReply::Done);
    rig.seen(1, is("Stop")).await;
    assert!(returned.elapsed() < Duration::from_millis(50));
    assert_eq!(
        within(retiring).await.unwrap(),
        Retired::Cleared { logged_out: true }
    );
    assert_eq!(rig.count(is("Stop")), 1);
    assert_eq!(rig.count(is("OpenDial")), 0);
}

/// E6 (slots): held relays occupy no call slot; with every normal slot in
/// use a return still goes out on its own channel, and a later normal call
/// waits for a slot instead of failing.
#[tokio::test(start_paused = true)]
async fn e6_held_resources_take_no_slot_and_returns_have_their_own() {
    let rig = Rig::with(manual_open).await;
    rig.put(proxy("p", 1));
    let used = |rig: &Rig| {
        rig.net
            .runtime()
            .unwrap()
            .table
            .lock()
            .unwrap()
            .used(Channel::Normal)
    };
    let relay = |rig: &Rig, holder: u64| {
        let net = rig.net.clone();
        let grant = rig.grant("p");
        let mut route = rig.route("p");
        let holder = rig.holder(holder, HolderKind::Guard);
        tokio::spawn(async move {
            net.open_relay(holder, grant, "100.64.0.9".into(), &mut route)
                .await
        })
    };
    let mut relays = Vec::new();
    for n in 0..9 {
        let opening = relay(&rig, 100 + n);
        let open = rig.next(is("OpenRelay")).await;
        rig.bridge.reply(open, NetReply::Port(40000 + n as u16));
        relays.push(within(opening).await.unwrap().unwrap());
        rig.settle().await;
        assert_eq!(used(&rig), 0);
    }
    let started = rig.start(&relays[8], "p").await;
    rig.put(tailnet("other"));
    assert_eq!(within(rig.log_in("other", "")).await, Ok(String::new()));
    rig.seen(1, is("Status")).await;
    assert_eq!(started, Ok(()));
    // Every normal slot taken by tickets being opened.
    let lease = {
        let dialing = rig.spawn_dial("p", 200);
        let open = rig.next(is("OpenDial")).await;
        rig.bridge.reply(open, dial("spare"));
        within(dialing).await.unwrap().unwrap()
    };
    let mut pending = Vec::new();
    for n in 0..8 {
        pending.push(rig.spawn_dial("p", 300 + n));
    }
    rig.seen(9, is("OpenDial")).await;
    assert_eq!(used(&rig), 8);
    assert_eq!(rig.count(is("OpenDial")), 9);
    // A return goes out regardless; a ninth opening waits for a slot.
    drop(lease);
    rig.seen(1, is("CancelDial")).await;
    let mut waiting = Box::pin(rig.dial("p", 400));
    races::pending(waiting.as_mut());
    rig.settle().await;
    assert_eq!(rig.count(is("OpenDial")), 9);
    let first = rig.next(is("OpenDial")).await;
    rig.bridge.reply(first, dial("first"));
    let tenth = rig.seen(10, is("OpenDial")).await;
    assert_ne!(first, tenth);
    rig.bridge.reply(tenth, dial("tenth"));
    within(waiting).await.unwrap();
    for dialing in pending {
        dialing.abort();
    }
}

// ---- the real ledger behind the production bridge

/// A network runtime on a real port; the test answers as the host.
struct LedgerRig {
    port: Port,
    net: Network,
    catalog: Arc<TestCatalog>,
    clock: Arc<TestClock>,
    terminal: Mutex<Vec<OperationId>>,
    /// Every call the host read.
    seen: Mutex<Vec<NetCall>>,
    /// Requests delivered and not yet looked at.
    queued: Mutex<std::collections::VecDeque<RequestId>>,
}

impl LedgerRig {
    async fn new() -> Self {
        let clock = Arc::new(TestClock::new());
        let port = Port::start(&tokio::runtime::Handle::current(), 30, clock.clone());
        let catalog = Arc::new(TestCatalog {
            lists: Mutex::default(),
            reads: AtomicUsize::default(),
            records: Mutex::default(),
            lineage: port.lineage.clone(),
            unreadable: AtomicUsize::default(),
            meanwhile: Mutex::default(),
            unsettled: AtomicBool::default(),
        });
        let net = Network::with_scope(GoScope::new());
        let opened = net.open_on(&port, NET_ROOT, "Phone".into(), catalog.clone());
        assert_eq!(opened, crate::control::Admission::Accepted);
        let rig = Self {
            port,
            net,
            catalog,
            clock,
            terminal: Mutex::default(),
            seen: Mutex::default(),
            queued: Mutex::default(),
        };
        let (list, call) = rig.request().await;
        assert_eq!(call, Some(NetCall::RetireList));
        rig.answer(list, NetReply::Ids(vec![])).await;
        let (list, call) = rig.request().await;
        assert_eq!(call, Some(NetCall::IdentityList));
        rig.answer(list, NetReply::Ids(vec![])).await;
        assert!(within(rig.net.listed()).await);
        rig
    }

    fn put(&self, config: Config) {
        self.catalog
            .records
            .lock()
            .unwrap()
            .insert(config.network.clone(), config);
    }

    /// Delivers the next batch; the network requests in it.
    async fn pull(&self) -> Vec<RequestId> {
        let batch = within(self.port.next_control()).await.unwrap();
        assert!(self.port.ack(30, batch.sequence).await.unwrap());
        let mut found = Vec::new();
        for item in batch.items {
            match item {
                Notice::Request { id, source } if source == NET_ROOT.serial => found.push(id),
                Notice::Terminal { op, .. } => self.terminal.lock().unwrap().push(op),
                _ => {}
            }
        }
        found
    }

    /// The next network request delivered, and its call if still readable.
    async fn request(&self) -> (RequestId, Option<NetCall>) {
        within(self.next_request()).await
    }

    async fn next_request(&self) -> (RequestId, Option<NetCall>) {
        loop {
            let next = self.queued.lock().unwrap().pop_front();
            let id = match next {
                Some(id) => Some(id),
                None => {
                    let pulled = self.pull().await;
                    self.queued.lock().unwrap().extend(pulled);
                    self.queued.lock().unwrap().pop_front()
                }
            };
            if let Some(id) = id {
                let body = self.port.host_request(id).await.unwrap();
                let call = body.map(|(r, _)| match r {
                    HostRequest::Net { call } => call,
                    _ => panic!("not a network request"),
                });
                if let Some(c) = &call {
                    self.seen.lock().unwrap().push(c.clone());
                }
                return (id, call);
            }
        }
    }

    /// The next request whose call matches `pick`; others are answered with
    /// the routine answer.
    async fn expect(&self, pick: impl Fn(&NetCall) -> bool) -> (RequestId, NetCall) {
        within(async {
            loop {
                let (id, call) = self.request().await;
                let call = call.expect("closed before it was read");
                if pick(&call) {
                    return (id, call);
                }
                let reply = routine(&call).unwrap_or(NetReply::Done);
                self.answer(id, reply).await;
            }
        })
        .await
    }

    async fn answer(&self, id: RequestId, reply: NetReply) {
        self.port
            .host_answer(id, HostAnswer::Net { reply })
            .await
            .unwrap();
    }

    /// Moves suspend-inclusive time and lets the ledger see it.
    async fn expire(&self, by: Duration) {
        self.clock.jump(by);
        self.port.resume().await.unwrap();
    }

    /// Disposes every reclaimed request; the ledger's slots in use.
    async fn slots(&self) -> usize {
        within(self.dispose_slots()).await
    }

    async fn dispose_slots(&self) -> usize {
        while self.port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
            let pulled = self.pull().await;
            self.queued.lock().unwrap().extend(pulled);
        }
        let terminal = std::mem::take(&mut *self.terminal.lock().unwrap());
        for op in terminal {
            self.port.dispose(op).await.unwrap();
        }
        self.port.dispatch(|l, _| l.len()).await.unwrap()
    }

    async fn records(&self, id: &str) -> usize {
        probe(&self.net.runtime().unwrap().actor(id).unwrap()).await
    }

    /// An actor barrier, then a writer barrier, then consumption of its receipt.
    async fn settle_actor(&self) {
        self.records("p").await;
        within(self.port.dispatch(|_, _| ())).await.unwrap();
        self.records("p").await;
    }

    fn spawn_dial(
        &self,
        id: &str,
        holder: u64,
    ) -> tokio::task::JoinHandle<Result<super::Lease, NetCode>> {
        let net = self.net.clone();
        let config = self.catalog.records.lock().unwrap()[id].clone();
        let grant = config.grant(self.port.lineage.load(Ordering::SeqCst));
        let mut route = Route {
            catalog: self.catalog.clone(),
            grant: grant.clone(),
            changed: Arc::default(),
            reviews: Arc::default(),
        };
        let root = OperationId {
            instance: 30,
            serial: holder,
        };
        let holder = Holder {
            root,
            kind: HolderKind::Session,
            revoke: Arc::new(|| {}),
        };
        tokio::spawn(async move { net.open_dial(holder, grant, None, &mut route).await })
    }

    /// A ticket through `id`, answering everything as a healthy bridge would.
    async fn lease(&self, id: &str, holder: u64) -> super::Lease {
        let dialing = self.spawn_dial(id, holder);
        let (open, _) = self.expect(|c| matches!(c, NetCall::OpenDial { .. })).await;
        self.answer(open, dial(&format!("u{holder}"))).await;
        within(dialing).await.unwrap().unwrap()
    }
}

/// E4: a start stuck at each point of its way through the ledger until its
/// deadline: the result matches what really happened, and afterwards no
/// record or slot is left and the network is usable.
#[tokio::test(start_paused = true)]
async fn e4_a_start_past_its_deadline_settles_as_it_really_ended() {
    within(e4_a_start_past_its_deadline_settles_as_it_really_ended_steps()).await;
}

async fn e4_a_start_past_its_deadline_settles_as_it_really_ended_steps() {
    let rig = LedgerRig::new().await;
    rig.put(proxy("p", 1));
    let start = |c: &NetCall| matches!(c, NetCall::StartProxy { .. });

    // Before the host took it: certainly not executed.
    let dialing = rig.spawn_dial("p", 10);
    // Observe issuance without pulling the control batch.
    within(async {
        while !rig.port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
            if dialing.is_finished() {
                panic!("start ended before delivery");
            }
        }
    })
    .await;
    rig.settle_actor().await;
    rig.expire(Duration::from_secs(121)).await;
    assert_eq!(within(dialing).await.unwrap().unwrap_err(), NetCode::Busy);
    assert_eq!(rig.slots().await, 0);
    assert_eq!(rig.records("p").await, 0);

    // Taken, but closed before the host read it: the host's "not executed".
    let dialing = rig.spawn_dial("p", 11);
    let id = loop {
        if let Some(id) = rig.pull().await.first().copied() {
            break id;
        }
    };
    rig.queued.lock().unwrap().clear();
    rig.expire(Duration::from_secs(121)).await;
    assert_eq!(within(dialing).await.unwrap().unwrap_err(), NetCode::Busy);
    assert!(rig.port.host_request(id).await.unwrap().is_none());
    rig.answer(id, NetReply::NotExecuted).await;
    assert_eq!(rig.slots().await, 0);
    assert_eq!(rig.records("p").await, 0);

    // The bridge started it and answered late: the instance runs, and the
    // next ticket uses it without starting again.
    let dialing = rig.spawn_dial("p", 12);
    let (id, _) = rig.expect(start).await;
    rig.expire(Duration::from_secs(121)).await;
    assert_eq!(within(dialing).await.unwrap().unwrap_err(), NetCode::Busy);
    rig.answer(id, NetReply::Done).await;
    let lease = rig.lease("p", 13).await;
    lease.complete(true);
    assert_eq!(rig.slots().await, 0);
    assert_eq!(rig.records("p").await, 0);

    // A late ticket whose waiter left: returned once.
    let dialing = rig.spawn_dial("p", 14);
    let (open, _) = rig.expect(|c| matches!(c, NetCall::OpenDial { .. })).await;
    rig.expire(Duration::from_secs(31)).await;
    assert_eq!(
        within(dialing).await.unwrap().unwrap_err(),
        NetCode::Timeout
    );
    rig.answer(open, dial("late")).await;
    let (cancel, call) = rig
        .expect(|c| matches!(c, NetCall::CancelDial { .. }))
        .await;
    assert_eq!(
        call,
        NetCall::CancelDial {
            username: "late".into()
        }
    );
    rig.answer(cancel, NetReply::Done).await;
    assert_eq!(rig.slots().await, 0);
    assert_eq!(rig.records("p").await, 0);
}

/// E4: an answer and the deadline in adjacent ledger steps, both orders:
/// the start really happened either way, so the next ticket uses it.
#[tokio::test(start_paused = true)]
async fn e4_an_answer_next_to_the_deadline_counts_either_way() {
    within(e4_an_answer_next_to_the_deadline_counts_either_way_steps()).await;
}

async fn e4_an_answer_next_to_the_deadline_counts_either_way_steps() {
    for answer_first in [true, false] {
        let rig = LedgerRig::new().await;
        rig.put(proxy("p", 1));
        let dialing = rig.spawn_dial("p", 10);
        let (id, _) = rig
            .expect(|c| matches!(c, NetCall::StartProxy { .. }))
            .await;
        if answer_first {
            rig.answer(id, NetReply::Done).await;
            rig.expire(Duration::from_secs(121)).await;
        } else {
            rig.expire(Duration::from_secs(121)).await;
            rig.answer(id, NetReply::Done).await;
        }
        let first = within(dialing).await.unwrap();
        assert_eq!(first.unwrap_err(), NetCode::Busy);
        rig.lease("p", 11).await.complete(true);
        let starts = rig
            .seen
            .lock()
            .unwrap()
            .iter()
            .filter(|c| matches!(c, NetCall::StartProxy { .. }))
            .count();
        assert_eq!(starts, 1, "{answer_first}");
        assert_eq!(rig.slots().await, 0, "{answer_first}");
        assert_eq!(rig.records("p").await, 0, "{answer_first}");
    }
}

/// E6: a return that does not succeed, for every reason, is sent again for
/// the same user name until one succeeds; a superseded request answering
/// late settles nothing more; retiring meanwhile is unfinished.
#[tokio::test(start_paused = true)]
async fn e6_returns_are_sent_again_until_one_succeeds() {
    within(e6_returns_are_sent_again_until_one_succeeds_steps()).await;
}

async fn e6_returns_are_sent_again_until_one_succeeds_steps() {
    let rig = LedgerRig::new().await;
    rig.put(proxy("p", 1));
    let lease = rig.lease("p", 10).await;
    let cancel = |c: &NetCall| matches!(c, NetCall::CancelDial { username } if username == "u10");
    drop(lease);
    // Not executed: the host could not read it in time.
    let (first, _) = rig.expect(cancel).await;
    rig.answer(first, NetReply::NotExecuted).await;
    // The generic failure.
    let (second, _) = rig.expect(cancel).await;
    rig.port
        .host_answer(second, HostAnswer::Failed)
        .await
        .unwrap();
    // An error from inside the bridge.
    let (third, _) = rig.expect(cancel).await;
    rig.answer(
        third,
        NetReply::Error {
            raw: r#"{"code":"INTERNAL"}"#.into(),
        },
    )
    .await;
    // Delivered and overdue: sent again while the old one is still open.
    let (fourth, _) = rig.expect(cancel).await;
    let net = rig.net.clone();
    let retiring = tokio::spawn(async move { net.retire(STORE, "p", None, 2, true).await });
    rig.expire(Duration::from_secs(31)).await;
    let (fifth, _) = rig.expect(cancel).await;
    assert_eq!(within(retiring).await.unwrap(), Retired::Unfinished);
    // Delivered again, then overdue before the host could finish.
    rig.expire(Duration::from_secs(31)).await;
    let (sixth, _) = rig.expect(cancel).await;
    assert!(rig.port.host_request(fifth).await.unwrap().is_none());
    rig.answer(fifth, NetReply::NotExecuted).await;
    rig.answer(sixth, NetReply::Done).await;
    // The superseded request answers late: nothing more happens.
    rig.answer(fourth, NetReply::Done).await;
    let net = rig.net.clone();
    let retiring = tokio::spawn(async move { net.retire(STORE, "p", None, 2, true).await });
    let (stop, _) = rig.expect(|c| matches!(c, NetCall::Stop { .. })).await;
    rig.answer(stop, NetReply::Done).await;
    assert_eq!(
        within(retiring).await.unwrap(),
        Retired::Cleared { logged_out: true }
    );
    assert_eq!(rig.slots().await, 0);
    assert_eq!(rig.records("p").await, 0);
    let cancels = rig
        .seen
        .lock()
        .unwrap()
        .iter()
        .filter(|c| cancel(c))
        .count();
    assert_eq!(cancels, 6);
}

/// Retiring a network revokes the holders whose current connection runs
/// through it, also once their tickets were consumed, and no holder that
/// moved to another network or finished.
#[tokio::test(start_paused = true)]
async fn retiring_revokes_the_holders_connected_through_it() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("u")),
        c => routine(c),
    })
    .await;
    rig.put(proxy("p", 1));
    rig.put(proxy("q", 1));
    let root = |serial| OperationId {
        instance: 30,
        serial,
    };
    // 10 stays on p; 11 moved from p to q; 12 finished on p.
    let _p = within(rig.dial("p", 10)).await.unwrap().complete(true);
    within(rig.dial("p", 11)).await.unwrap().complete(true);
    let _q = within(rig.dial("q", 11)).await.unwrap().complete(true);
    let _sealed = within(rig.dial("p", 12)).await.unwrap().complete(true);
    rig.net.seal_holder(root(12));
    let retired = within(rig.spawn_retire("p", true)).await.unwrap();
    assert_eq!(retired, Retired::Cleared { logged_out: true });
    assert_eq!(*rig.revoked.lock().unwrap(), [root(10)]);
    // Revoked once: retiring again finds nobody.
    let retired = within(rig.spawn_retire("p", true)).await.unwrap();
    assert_eq!(retired, Retired::Absent);
    assert_eq!(rig.revoked.lock().unwrap().len(), 1);
}

mod races;

mod model;

mod login;

#[tokio::test(start_paused = true)]
async fn local_relay_control_stays_with_the_live_lease() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenRelay { .. } => Some(NetReply::Port(40200)),
        NetCall::StartLocalRelay { .. } => Some(NetReply::Done),
        NetCall::RefreshLocalRelay { .. } => None,
        c => routine(c),
    })
    .await;
    rig.put(proxy("p", 1));
    let grant = rig.grant("p");
    let lease = within(rig.net.open_relay(
        rig.holder(11, HolderKind::Guard),
        grant.clone(),
        "target".into(),
        &mut rig.route("p"),
    ))
    .await
    .unwrap();
    use super::actor::{RelayResult, RelaySession};
    let (_resume, resume) = tokio::sync::watch::channel((0, Some(true)));
    let (_stop, stop) = tokio::sync::watch::channel(false);
    let session = RelaySession { resume, stop };
    assert_eq!(
        within(lease.start_local(
            60001,
            RelayAuth::new(vec![7; 32]),
            session.clone(),
            &mut rig.route("p")
        ))
        .await,
        Ok(())
    );
    let begin = rig.seen(1, is("StartLocalRelay")).await;
    let Some(NetCall::StartLocalRelay { auth, .. }) = rig.bridge.call(begin) else {
        panic!()
    };
    assert_eq!(auth.expose(), &[7; 32]);
    assert!(!format!("{auth:?}").contains('7'));
    let issue = || async {
        lease
            .refresh_local(1, 9, true, session.clone(), &mut rig.route("p"))
            .await
    };
    let (expired, serial) = tokio::join!(within(issue()), async {
        let call = rig.next(is("RefreshLocalRelay")).await;
        assert!(rig.bridge.settle(call, Settle::Overdue));
        call
    });
    assert_eq!(expired, Ok(RelayResult::Unknown));
    assert_eq!(within(issue()).await, Ok(RelayResult::NotSent));
    // The stale receipt releases its slot, never the current request.
    rig.bridge.reply(serial, NetReply::Backend(2));
    rig.settle().await;
    for answer in [0, 3] {
        let (result, ()) = tokio::join!(within(issue()), async {
            let call = rig.next(is("RefreshLocalRelay")).await;
            assert!(matches!(
                rig.bridge.call(call),
                Some(NetCall::RefreshLocalRelay {
                    backend: 1,
                    request: 9,
                    needed: true,
                    ..
                })
            ));
            assert_eq!(within(issue()).await, Ok(RelayResult::NotSent));
            rig.bridge.reply(call, NetReply::Backend(answer));
        });
        assert_eq!(result, Ok(RelayResult::Backend(answer)));
    }
    let mut route = rig.route("p");
    let (result, ()) = tokio::join!(
        within(lease.refresh_local(3, 10, true, session.clone(), &mut route)),
        async {
            let call = rig.next(is("RefreshLocalRelay")).await;
            rig.lineage.fetch_add(1, Ordering::SeqCst);
            rig.bridge.reply(call, NetReply::Backend(4));
        }
    );
    assert_eq!(result, Ok(RelayResult::Backend(4)));
    assert_eq!(route.reviews.load(Ordering::SeqCst), 2);
    let (changed, ()) = tokio::join!(
        within(lease.refresh_local(4, 11, true, session.clone(), &mut route)),
        async {
            let call = rig.next(is("RefreshLocalRelay")).await;
            rig.changed.store(true, Ordering::SeqCst);
            rig.bump_lineage();
            rig.bridge.reply(call, NetReply::Backend(5));
        }
    );
    assert_eq!(changed, Err(NetCode::RouteChanged));
    rig.changed.store(false, Ordering::SeqCst);
    // A view that never catches up exhausts the budget before any dispatch.
    let mut stale = rig.route("p");
    stale.catalog = Arc::new(TestCatalog {
        lists: Default::default(),
        reads: Default::default(),
        records: Mutex::new(HashMap::from([("p".into(), proxy("p", 1))])),
        lineage: Arc::new(AtomicU64::new(1)),
        unreadable: Default::default(),
        meanwhile: Default::default(),
        unsettled: Default::default(),
    });
    let sent = rig.count(is("RefreshLocalRelay"));
    assert_eq!(
        within(lease.refresh_local(4, 12, true, session.clone(), &mut stale)).await,
        Err(NetCode::Busy)
    );
    assert_eq!(stale.reviews.load(Ordering::SeqCst), 3);
    assert_eq!(rig.count(is("RefreshLocalRelay")), sent);
    let call = {
        let refresh = lease.refresh_local(4, 12, true, session.clone(), &mut route);
        tokio::pin!(refresh);
        tokio::select! {
            _=&mut refresh=>panic!("answered without receipt"),
            id=rig.next(is("RefreshLocalRelay"))=>id,
        }
    };
    drop(lease);
    rig.seen(1, is("CloseRelay")).await;
    rig.bridge.reply(call, NetReply::Backend(5));
    rig.settle().await;
    assert_eq!(rig.count(is("CloseRelay")), 1);
}

/// A proxy that does not answer keeps the refreshes of its relays waiting for
/// long. The review after a wake samples every network meanwhile, and the
/// terminals of all of them stand still until it is over.
#[tokio::test(start_paused = true)]
async fn refreshes_that_wait_for_their_proxy_hold_up_no_other_network() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenRelay { .. } => Some(NetReply::Port(40200)),
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("slow", 1));
    rig.put(proxy("quick", 1));
    let dialing = rig.spawn_dial("quick", 10);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("quick"));
    let _quick = within(dialing).await.unwrap().unwrap().complete(true);
    let (session, _standing) = standing();
    // One more than the ordinary calls that may be out at a time.
    let mut refreshes = Vec::new();
    for serial in 20..29 {
        let holder = rig.holder(serial, HolderKind::Guard);
        let mut route = rig.route("slow");
        let grant = rig.grant("slow");
        let lease = rig.net.open_relay(holder, grant, "target".into(), &mut route);
        let lease = within(lease).await.unwrap();
        let session = session.clone();
        refreshes.push(tokio::spawn(async move {
            lease.refresh_local(1, 1, true, session, &mut route).await
        }));
    }
    rig.seen(8, is("RefreshLocalRelay")).await;
    let both = vec!["slow".into(), "quick".into()];
    assert_eq!(within(rig.net.resumed(both)).await, [true, true]);
    assert!(refreshes.iter().all(|r| !r.is_finished()));
    for _ in 0..9 {
        let call = rig.next(is("RefreshLocalRelay")).await;
        rig.bridge.reply(call, NetReply::Backend(2));
    }
    for refresh in refreshes {
        let answer = within(refresh).await.unwrap();
        assert_eq!(answer, Ok(super::actor::RelayResult::Backend(2)));
    }
}

#[tokio::test(start_paused = true)]
async fn relay_checks_resume_before_submission_after_quota_and_at_claim() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenRelay { .. } => Some(NetReply::Port(40200)),
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("p", 1));
    let lease = within(rig.net.open_relay(
        rig.holder(11, HolderKind::Guard),
        rig.grant("p"),
        "target".into(),
        &mut rig.route("p"),
    ))
    .await
    .unwrap();
    let (resume, review) = tokio::sync::watch::channel((1u64, None::<bool>));
    let (_stop, stop) = tokio::sync::watch::channel(false);
    let session = super::actor::RelaySession {
        resume: review,
        stop,
    };
    let mut start_route = rig.route("p");
    let start = lease.start_local(
        60001,
        RelayAuth::new(vec![7; 32]),
        session.clone(),
        &mut start_route,
    );
    tokio::pin!(start);
    races::pending(start.as_mut());
    rig.settle().await;
    assert_eq!(rig.count(is("StartLocalRelay")), 0);
    // Approved, it waits for one of eight ordinary calls to end. By then
    // another review has begun.
    let dials: Vec<_> = (0..8).map(|i| rig.spawn_dial("p", 300 + i)).collect();
    rig.seen(8, is("OpenDial")).await;
    resume.send_replace((1, Some(true)));
    races::pending(start.as_mut());
    rig.settle().await;
    resume.send_replace((2, None));
    let first = rig.next(is("OpenDial")).await;
    rig.bridge.reply(first, dial("first"));
    rig.settle().await;
    rig.settle().await;
    assert_eq!(rig.count(is("StartLocalRelay")), 0);
    races::pending(start.as_mut());
    resume.send_replace((2, Some(true)));
    let id = tokio::select! {
        _=&mut start=>panic!("no answer yet"),
        id=rig.next(is("StartLocalRelay"))=>id,
    };
    resume.send_replace((3, None));
    rig.bridge.reply(id, NetReply::Done);
    rig.settle().await;
    races::pending(start.as_mut());
    resume.send_replace((3, Some(true)));
    assert_eq!(within(start).await, Ok(()));
    assert_eq!(rig.count(is("StartLocalRelay")), 1);
    // A refresh is withdrawn on denial even if the physical answer is still
    // missing. The record owns its slot until then.
    let mut route = rig.route("p");
    let refresh = lease.refresh_local(1, 9, true, session, &mut route);
    tokio::pin!(refresh);
    let serial = tokio::select! {
        _=&mut refresh=>panic!("no answer yet"),
        id=rig.next(is("RefreshLocalRelay"))=>id,
    };
    resume.send_replace((4, None));
    resume.send_replace((4, Some(false)));
    assert_eq!(within(refresh).await, Err(NetCode::Cancelled));
    let used = || {
        rig.net
            .runtime()
            .unwrap()
            .table
            .lock()
            .unwrap()
            .used(Channel::Refresh)
    };
    assert_eq!(used(), 1);
    rig.bridge.reply(serial, NetReply::Backend(2));
    rig.settle().await;
    assert_eq!(used(), 0);
    for task in dials {
        task.abort();
    }
}

#[tokio::test(start_paused = true)]
async fn e13_file_drain_retries_the_original_unsettled_ticket() {
    use crate::files::{Registry, registry::Kind};
    within(async {
        let rig = Rig::with(manual_open).await;
        rig.put(proxy("p", 1));
        let files = Registry::default();
        let holder = rig.holder(42, HolderKind::Files);
        let root = holder.root;
        let owner = files.admit(root, Kind::Page, None).unwrap();
        let worker = owner.enter().unwrap();
        let net = rig.net.clone();
        let grant = rig.grant("p");
        let mut route = rig.route("p");
        let dial_task = tokio::spawn(async move {
            let _worker = worker;
            net.open_dial(holder, grant, Some(root.serial), &mut route)
                .await
        });
        let pending = rig.next(is("OpenDial")).await;
        rig.net.cancel_files(&files, root).unwrap();
        dial_task.abort();
        let _ = dial_task.await;
        assert!(!rig.net.drain_files(&files, root).await);
        assert!(files.lookup(root).is_some());
        let drain = rig.net.drain_files(&files, root);
        tokio::pin!(drain);
        tokio::select! {
            biased;
            _=&mut drain=>panic!("forgot a pending ticket"),
            _=std::future::ready(())=>{}
        }
        assert_eq!(rig.count(is("OpenDial")), 1);
        rig.bridge.reply(pending, dial("pending"));
        assert!(drain.await);
        assert_eq!(rig.count(is("CancelDial")), 1);
        assert!(files.lookup(root).is_none());
        assert!(rig.net.cancel_files(&files, root).is_none());
        assert!(
            !rig.net
                .runtime()
                .unwrap()
                .table
                .lock()
                .unwrap()
                .sealed(root)
        );
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn refresh_tracks_each_live_proxy_revision() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("test")),
        NetCall::Leases { .. } => Some(NetReply::Count(1)),
        _ => routine(c),
    })
    .await;
    let mut connections = Vec::new();
    for revision in [1, 2] {
        rig.put(proxy("p", revision));
        rig.bump_lineage();
        connections.push(
            within(rig.dial("p", revision as u64))
                .await
                .unwrap()
                .complete(true)
                .unwrap(),
        );
    }
    let snapshot = within(rig.net.live(vec!["p".into()], true)).await.remove(0);
    assert_eq!(snapshot.proxies, HashMap::from([(1, 1), (2, 1)]));
    assert_eq!(snapshot.leases, 2);
    // Without connections the instance of the old configuration goes with
    // the next tick; the current one stays for the full idle time.
    drop(connections);
    rig.set_policy(routine);
    let started = rig.bridge.find(is("StartProxy"));
    let instance = |serial| match rig.bridge.call(serial) {
        Some(NetCall::StartProxy { instance, .. } | NetCall::Stop { instance }) => instance,
        call => panic!("{call:?}"),
    };
    let from = tokio::time::Instant::now();
    for (n, start) in started.into_iter().enumerate() {
        let stop = rig.seen(n + 1, is("Stop")).await;
        assert_eq!(instance(stop), instance(start));
        assert_eq!(from.elapsed() < Duration::from_secs(30), n == 0);
    }
}

#[tokio::test(start_paused = true)]
async fn removed_network_waits_for_eviction_and_fence_before_collection() {
    within(async {
        let rig = Rig::with(|c| match c {
            NetCall::Evicted { .. } => None,
            _ => routine(c),
        })
        .await;
        rig.put(proxy("p", 1));
        let fence = rig.net.fence("p");
        assert_eq!(rig.spawn_retire("p", false).await.unwrap(), Retired::Absent);
        let event = rig.next(is("Evicted")).await;
        let rt = rig.net.runtime().unwrap();
        rig.net.membership("p", false);
        rig.settle().await;
        assert_eq!(rt.actors().len(), 1);
        rig.bridge.reply(event, NetReply::Done);
        rig.settle().await;
        assert_eq!(rt.actors().len(), 1);
        drop(fence);
        let mut live = rt.actors.lock().unwrap()["p"].live.clone();
        while live.changed().await.is_ok() {}
        assert!(rt.actors().is_empty());
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn shutdown_keeps_the_binding_until_returns_and_stops_are_confirmed() {
    within(async {
        let rig = Rig::with(|call| match call {
            NetCall::OpenDial { .. } => Some(dial("pending")),
            NetCall::CancelDial { .. } | NetCall::Stop { .. } => None,
            call => routine(call),
        })
        .await;
        rig.put(proxy("p", 1));
        let pending = rig.dial("p", 7).await.unwrap();
        assert!(rig.net.seal(NET_ROOT));
        assert_eq!(rig.dial("p", 8).await.unwrap_err(), NetCode::Busy);
        drop(pending);
        let cancel = rig.next(is("CancelDial")).await;
        assert!(!rig.net.finish(NET_ROOT).await);
        assert!(rig.net.bound_to(NET_ROOT));
        assert_eq!(rig.count(is("Stop")), 0);
        rig.bridge.reply(cancel, NetReply::Done);
        assert!(!rig.net.finish(NET_ROOT).await);
        let stop = rig.next(is("Stop")).await;
        assert!(rig.net.bound_to(NET_ROOT));
        rig.bridge.reply(stop, NetReply::Done);
        assert!(rig.net.finish(NET_ROOT).await);
        assert!(!rig.net.bound_to(NET_ROOT));
        assert_eq!(rig.count(is("CancelDial")), 1);
        assert_eq!(rig.count(is("Stop")), 1);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn e15a_unowned_identities_are_marked_before_any_file_is_removed() {
    within(async {
        let rig = Rig::with(|c| match c {
            NetCall::RetireList | NetCall::RetireClear { .. } => None,
            NetCall::IdentityList => Some(NetReply::Ids(vec![
                "state".into(),
                "both".into(),
                "dir".into(),
            ])),
            _ => routine(c),
        })
        .await;
        // A proxy with the same ID does not own the old node files.
        rig.put(proxy("state", 1));
        rig.bridge
            .reply(rig.next(is("RetireList")).await, NetReply::Ids(vec![]));
        rig.listed().await;
        // The file lane has two slots. Settle calls as they arrive so
        // neither can block the third identity behind a pending reply.
        let mut expected = HashSet::from(["state", "both", "dir"]);
        while !expected.is_empty() {
            let clear = rig.next(is("RetireClear")).await;
            let Some(NetCall::RetireClear { network }) = rig.bridge.call(clear) else {
                unreachable!();
            };
            let id = network.as_str();
            assert!(expected.remove(id));
            let trace: Vec<_> = rig
                .bridge
                .calls()
                .iter()
                .filter_map(|(_, c)| match c {
                    NetCall::RetireWrite { network }
                    | NetCall::MarkerClear { network }
                    | NetCall::StateDelete { network }
                    | NetCall::RetireClear { network }
                        if network == id =>
                    {
                        Some(call_name(c))
                    }
                    _ => None,
                })
                .collect();
            assert_eq!(
                trace,
                ["RetireWrite", "MarkerClear", "StateDelete", "RetireClear"]
            );
            rig.put(tailnet(id));
            assert_eq!(rig.dial(id, 3).await.unwrap_err(), NetCode::Busy);
            assert_eq!(rig.log_in(id, "").await, Err(NetCode::Busy));
            rig.bridge.reply(clear, NetReply::Done);
        }
        for c in ["StartNode", "Logout", "Stop"] {
            assert_eq!(rig.count(is(c)), 0);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn e15b_an_existing_login_keeps_its_identity_at_startup() {
    within(async {
        let rig = Rig::with(|call| match call {
            NetCall::RetireList => None,
            NetCall::IdentityList => Some(NetReply::Ids(vec!["t".into()])),
            NetCall::MarkerRead { .. } => Some(NetReply::Exists(true)),
            NetCall::OpenDial { .. } => Some(dial("old")),
            _ => routine(call),
        })
        .await;
        rig.put(tailnet("t"));
        rig.bridge
            .reply(rig.next(is("RetireList")).await, NetReply::Ids(vec![]));
        rig.listed().await;
        let live = rig.net.live(vec!["t".into()], true).await.remove(0);
        assert_eq!(live.marker, super::Marker::Present);
        assert!(!live.running);
        assert_eq!(rig.catalog.reads.load(Ordering::SeqCst), 1);
        assert!(steps(&rig).is_empty());
        drop(rig.dial("t", 1).await.unwrap());
        assert_eq!(steps(&rig), ["StartNode"]);
        assert_eq!(rig.count(is("MarkerWrite")), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn e15c_an_unmarked_stored_node_is_kept_unless_login_replaces_it() {
    within(async {
        for key in ["", "fresh"] {
            let rig = Rig::with(|call| match call {
                NetCall::RetireList => None,
                NetCall::IdentityList => Some(NetReply::Ids(vec!["t".into()])),
                NetCall::MarkerRead { .. } => Some(NetReply::Exists(false)),
                _ => routine(call),
            })
            .await;
            rig.put(tailnet("t"));
            rig.bridge
                .reply(rig.next(is("RetireList")).await, NetReply::Ids(vec![]));
            rig.listed().await;
            let live = rig.net.live(vec!["t".into()], true).await.remove(0);
            assert_eq!(live.marker, super::Marker::Absent);
            assert!(!live.running);
            assert!(steps(&rig).is_empty());
            assert_eq!(rig.log_in("t", key).await, Ok(String::new()));
            rig.seen(1, is("MarkerWrite")).await;
            let live = rig.net.live(vec!["t".into()], false).await.remove(0);
            assert_eq!(
                live.completed,
                Some(super::Completion {
                    attempt: 1,
                    prepared: tailnet("t").prepared(),
                })
            );
            assert_eq!(live.marker, super::Marker::Present);
            if key.is_empty() {
                assert_eq!(steps(&rig), ["StartNode"]);
            } else {
                assert_eq!(
                    steps(&rig),
                    [
                        "RetireWrite",
                        "MarkerClear",
                        "StateDelete",
                        "RetireClear",
                        "StartNode"
                    ]
                );
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn e15d_indeterminate_lists_never_authorize_cleanup() {
    use super::NetworkList;
    within(async {
        for missing in [false, true] {
            let rig = Rig::with(|call| match call {
                NetCall::RetireList => None,
                NetCall::IdentityList => Some(NetReply::Ids(vec!["t".into(), "old".into()])),
                _ => routine(call),
            })
            .await;
            if missing {
                rig.catalog
                    .lists
                    .lock()
                    .unwrap()
                    .push_back(NetworkList::Missing);
            } else {
                rig.put(tailnet("t"));
                rig.catalog
                    .lists
                    .lock()
                    .unwrap()
                    .extend([NetworkList::Unavailable, NetworkList::Unavailable]);
            }
            rig.bridge.reply(
                rig.next(is("RetireList")).await,
                NetReply::Ids(vec!["old".into()]),
            );
            rig.seen(
                1,
                |c| matches!(c,NetCall::RetireClear {network} if network=="old"),
            )
            .await;
            if !missing {
                for reads in [1, 2] {
                    assert!(
                        tokio::time::timeout(Duration::from_millis(100), rig.net.listed())
                            .await
                            .is_err()
                    );
                    assert_eq!(rig.catalog.reads.load(Ordering::SeqCst), reads);
                    assert_eq!(rig.dial("t", 1).await.unwrap_err(), NetCode::Busy);
                    assert_eq!(
                        rig.spawn_retire("t", false).await.unwrap(),
                        Retired::Unfinished
                    );
                    assert_eq!(rig.count(is("RetireWrite")), 0);
                    tokio::time::advance(Duration::from_millis(500)).await;
                }
            }
            rig.listed().await;
            assert_eq!(
                rig.catalog.reads.load(Ordering::SeqCst),
                if missing { 1 } else { 3 }
            );
            assert_eq!(steps(&rig), ["MarkerClear", "StateDelete", "RetireClear"]);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn e15e_an_identity_listing_error_retries_before_opening_admission() {
    within(async {
        let rig = Rig::with(|call| match call {
            NetCall::RetireList | NetCall::IdentityList => None,
            _ => routine(call),
        })
        .await;
        rig.bridge
            .reply(rig.next(is("RetireList")).await, NetReply::Ids(vec![]));
        let list = rig.next(is("IdentityList")).await;
        let start = tokio::time::Instant::now();
        rig.bridge.error(list, "INTERNAL");
        let retry = rig.next(is("IdentityList")).await;
        assert!(start.elapsed() >= Duration::from_millis(500));
        assert!(!rig.net.runtime().unwrap().listed());
        rig.bridge.reply(retry, NetReply::Ids(vec![]));
        rig.listed().await;
        assert_eq!(rig.catalog.reads.load(Ordering::SeqCst), 0);
        assert_eq!(rig.count(is("RetireList")), 1);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn e15f_after_restart_marked_identities_retry_deletion_before_any_start() {
    within(async {
        for stored in [true, false] {
            let rig = Rig::with(|call| match call {
                NetCall::RetireList | NetCall::StateDelete { .. } | NetCall::RetireClear { .. } => {
                    None
                }
                NetCall::IdentityList => Some(NetReply::Ids(vec!["x".into()])),
                NetCall::OpenDial { .. } => Some(dial("new")),
                _ => routine(call),
            })
            .await;
            if stored {
                rig.put(tailnet("x"));
            }
            rig.bridge.reply(
                rig.next(is("RetireList")).await,
                NetReply::Ids(vec!["x".into()]),
            );
            rig.listed().await;
            assert_eq!(rig.catalog.reads.load(Ordering::SeqCst), 0);
            // A record that becomes visible later must obey the same barrier.
            rig.put(tailnet("x"));
            for _ in 0..2 {
                let delete = rig.next(is("StateDelete")).await;
                rig.bridge.error(delete, "INTERNAL");
                assert_eq!(rig.dial("x", 1).await.unwrap_err(), NetCode::Busy);
                assert_eq!(rig.count(is("RetireClear")), 0);
            }
            rig.bridge
                .reply(rig.next(is("StateDelete")).await, NetReply::Done);
            let clear = rig.next(is("RetireClear")).await;
            assert_eq!(rig.dial("x", 2).await.unwrap_err(), NetCode::Busy);
            rig.bridge.reply(clear, NetReply::Done);
            rig.settle().await;
            // Its login went with the identity: only a new one starts it.
            assert_eq!(rig.dial("x", 3).await.unwrap_err(), NetCode::NeedsLogin);
            assert_eq!(rig.log_in("x", "").await, Ok(String::new()));
            assert_eq!(
                steps(&rig),
                [
                    "MarkerClear",
                    "StateDelete",
                    "StateDelete",
                    "StateDelete",
                    "RetireClear",
                    "StartNode"
                ]
            );
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_failed_sample_keeps_the_last_complete_display() {
    within(async {
        let rig = Rig::with(|c| match c {
            NetCall::Status { .. } => Some(running(3)),
            _ => manual_open(c),
        })
        .await;
        let _lease = running_tailnet(&rig).await;
        let before = rig.net.live(vec!["t".into()], false).await.remove(0);
        assert_eq!(before.leases, 3);
        assert!(before.facts.status.is_some());
        rig.set_policy(|c| match c {
            NetCall::Status { .. } => Some(NetReply::Error { raw: "{}".into() }),
            _ => manual_open(c),
        });
        let after = rig.net.live(vec!["t".into()], true).await.remove(0);
        assert_eq!(after.facts.status, before.facts.status);
        assert_eq!(after.details, before.details);
        assert_eq!(after.leases, before.leases);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn the_next_tick_can_verify_an_incomplete_resume() {
    within(async {
        let rig = Rig::with(manual_open).await;
        let _lease=running_tailnet(&rig).await;
        rig.set_policy(|c| match c {
            NetCall::Status{..}=>Some(NetReply::Error{raw:"{}".into()}),
            _=>manual_open(c),
        });
        let rt=rig.net.runtime().unwrap();
        let mut checks=super::reap::begin_round(&rt);
        checks.wait_for(|r| r["t"].is_some()).await.unwrap();
        assert_eq!(checks.borrow()["t"],Some(false));
        let check=rig.net.wait_verified(NET_ROOT,"t");
        tokio::pin!(check);
        tokio::select!{biased; _=&mut check=>panic!("unverified resume"),_=std::future::ready(())=>{}}
        rig.set_policy(manual_open);
        tokio::time::advance(super::reap::TICK).await;
        rig.seen(3,is("Status")).await;
        rig.settle().await;
        assert_eq!(checks.borrow()["t"],Some(true));
        assert!(check.await);
    }).await;
}

#[tokio::test(start_paused = true)]
async fn a_failed_route_review_returns_the_ticket_and_is_explained_once() {
    use crate::platform::{DialApproval, NetworkDial, Platform, Progress};
    use moke_domain::{
        EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost, RouteNetwork, RouteNetworkConfig,
    };
    use moke_ssh::{Hop, SshError, hooks::AsyncHooks};
    within(async {
        // The host refuses the read in its own words, or the route it reads is another one.
        for (code, refused) in [("BUSY", true), ("INTERNAL", true), ("ROUTE_CHANGED", false)] {
            let rig = Rig::with(manual_open).await;
            rig.put(proxy("p", 1));
            let mut port = Port::start(
                &tokio::runtime::Handle::current(),
                ROOT.instance,
                rig.clock.clone(),
            );
            port.network = rig.net.clone();
            let target = EffectiveTarget {
                host: RouteHost {
                    id: "h".into(),
                    network_id: "p".into(),
                    jump_id: String::new(),
                    telnet: false,
                    use_mosh: false,
                    auth: RouteAuth::Password,
                    endpoint: RouteEndpoint {
                        address: "h".into(),
                        port: 22,
                        username: String::new(),
                    },
                },
                jump: None,
                network: Some(RouteNetwork {
                    id: "p".into(),
                    revision: 1,
                    config: RouteNetworkConfig::Proxy {
                        proxy_type: "SOCKS5".into(),
                        host: match proxy("p", 1).setup {
                            Setup::Proxy { host, .. } => host,
                            _ => unreachable!(),
                        },
                        port: 1080,
                    },
                }),
            };
            let (notices, mut progress) = mpsc::channel(6);
            let platform = Platform {
                port: port.clone(),
                root: ROOT,
                target: Arc::new(target.clone()),
                epoch: crate::identity::SessionNetworkEpoch(1),
                notices,
                approval: DialApproval::new(&port),
                dial: NetworkDial::session(&port, ROOT, ROOT),
                seen: Arc::default(),
            };
            let access = async {
                platform.before_dial(Hop::Target).await.unwrap();
                platform.open_dial(Hop::Target).await
            };
            let host = async {
                let mut reads = 0;
                loop {
                    for id in pull(&port).await {
                        let req = port.host_request(id).await.unwrap().unwrap().0;
                        let answer = match req {
                            HostRequest::Route { .. } if reads == 0 => {
                                reads += 1;
                                HostAnswer::Route {
                                    target: target.clone(),
                                    epoch: 1,
                                    lineage: 1,
                                }
                            }
                            HostRequest::Route { .. } if refused => HostAnswer::Failure {
                                message: "refused".into(),
                                code: Some(code.into()),
                            },
                            HostRequest::Route { .. } => HostAnswer::Route {
                                target: target.clone(),
                                epoch: 2,
                                lineage: 2,
                            },
                            HostRequest::Diagnostic { code, .. } => HostAnswer::Failure {
                                message: format!("because {code}"),
                                code: Some(code),
                            },
                            _ => panic!("unexpected request"),
                        };
                        port.host_answer(id, answer).await.unwrap();
                    }
                }
            };
            let open = async {
                let id = rig.next(is("OpenDial")).await;
                rig.bump_lineage();
                rig.bridge.reply(id, dial("review"));
            };
            let result = tokio::select! {
                (result, ()) = async { tokio::join!(access, open) } => result,
                () = host => unreachable!(),
            };
            assert!(matches!(result,Err(SshError::Dial{code:actual}) if actual==code));
            let mut lines = Vec::new();
            while let Ok(step) = progress.try_recv() {
                if let Progress::Failure(line) = step {
                    lines.push(line);
                }
            }
            let because = format!("because {code}");
            assert_eq!(lines, [if refused { "refused" } else { &because }]);
            rig.seen(1, is("CancelDial")).await;
            assert_eq!(rig.count(is("CancelDial")), 1);
            assert_eq!(rig.count(is("OpenDial")), 1);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn control_edit_rechecks_registration_and_requires_a_confirmed_stop() {
    within(async {
        for case in ["registered", "in_use", "stop_busy", "available"] {
            // A login that was given up leaves its node running.
            let r = Rig::with(login::signed_out).await;
            r.put(tailnet("t"));
            assert_eq!(r.log_in("t", "").await, Ok(login::PAGE.into()));
            r.net.cancel_login("t");
            r.settle().await;
            let _fence = r.net.fence("t");
            r.set_policy(move |call| match call {
                NetCall::Status { .. } if case == "registered" => Some(running(0)),
                NetCall::Status { .. } if case == "in_use" => Some(NetReply::Json(
                    r#"{"state":"NeedsLogin","leases":1}"#.into(),
                )),
                NetCall::Status { .. } => Some(node("NeedsLogin", false)),
                NetCall::Stop { .. } if case == "stop_busy" => Some(NetReply::Error {
                    raw: r#"{"code":"BUSY"}"#.into(),
                }),
                NetCall::MarkerRead { .. } => Some(NetReply::Exists(false)),
                _ => routine(call),
            });
            let checked = r
                .net
                .prepare_control(tailnet("t"), r.grant("t").lineage)
                .await;
            let expected = match case {
                "registered" => Err(NetCode::ControlChanged),
                "available" => Ok(()),
                _ => Err(NetCode::Busy),
            };
            assert_eq!(checked, expected, "{case}");
            assert_eq!(
                r.count(is("Stop")),
                usize::from(matches!(case, "stop_busy" | "available"))
            );
            assert_eq!(r.count(is("StateDelete")), 0);
        }
    })
    .await;
}
