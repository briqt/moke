// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Real route review and network execution up to the bridge boundary.
use super::*;
use crate::{
    control::{Admission, Notice},
    network::{
        self,
        bridge::{NetCall, NetReply},
        fake::FakeBridge,
    },
    platform::DialApproval,
    port::Port,
    session::{Received, fake},
    store::{Block, ReadState, Storage, StoreCall, StoreReply},
};

struct Proxy;
impl network::Catalog for Proxy {
    fn tailnets(&self) -> network::Boxed<'_, network::NetworkList> {
        Box::pin(async { network::NetworkList::Values(Default::default()) })
    }
    fn read(&self, id: &str) -> Boxed<'_, network::CatalogRead> {
        let config = network::Config {
            network: id.into(),
            revision: 1,
            epoch: 1,
            setup: network::Setup::Proxy {
                kind: "socks5".into(),
                host: "proxy.example".into(),
                port: 1080,
                username: Default::default(),
                password: Default::default(),
                ca: String::new(),
            },
        };
        Box::pin(async move { Ok(Some((config, 1))) })
    }
}

#[tokio::test(start_paused = true)]
async fn pending_refresh_reuses_the_same_backend_and_request_before_advancing() {
    exercise(Scenario::Pending).await;
}

#[tokio::test(start_paused = true)]
async fn abandoned_preopen_keeps_guard_until_the_late_relay_is_closed() {
    exercise(Scenario::Abandon).await;
}

#[tokio::test(start_paused = true)]
async fn confirmed_timeout_ends_the_request_and_the_next_can_recover() {
    exercise(Scenario::Failure("TIMEOUT")).await;
}

#[tokio::test(start_paused = true)]
async fn confirmed_busy_ends_the_request_like_other_bridge_failures() {
    exercise(Scenario::Failure("BUSY")).await;
}

#[tokio::test(start_paused = true)]
async fn refresh_retries_route_reads_after_progress_has_ended() {
    for code in ["BUSY", "INTERNAL"] {
        exercise(Scenario::ReadFailure(code)).await;
    }
}

#[tokio::test(start_paused = true)]
async fn refresh_resumes_once_the_stored_route_can_be_read_again() {
    exercise(Scenario::Unreadable).await;
}

#[tokio::test(start_paused = true)]
async fn a_changed_route_still_revokes_after_progress_has_ended() {
    exercise(Scenario::ReadFailure("ROUTE_CHANGED")).await;
}

#[tokio::test(start_paused = true)]
async fn a_temporary_fence_preserves_an_unresolved_refresh() {
    exercise(Scenario::Fence).await;
}

#[tokio::test(start_paused = true)]
async fn an_invalid_relay_revokes_and_drops_queued_refreshes() {
    exercise(Scenario::Invalid).await;
}

#[tokio::test(start_paused = true)]
async fn a_network_refusal_is_explained_once_before_the_link_starts() {
    for step in ["PROXY_NO_UDP", "PROXY_AUTH", "TIMEOUT"] {
        exercise(Scenario::Refused(step)).await;
    }
}

#[tokio::test(start_paused = true)]
async fn a_route_the_host_refused_keeps_the_words_of_the_host() {
    // The first read of the route, the one before the relay starts, and one
    // repeated while the relay opens because the stored view moved on.
    for (read, moved) in [(1, false), (2, false), (2, true)] {
        exercise(Scenario::HostRefused { read, moved }).await;
    }
}

#[tokio::test(start_paused = true)]
async fn a_path_change_moves_a_direct_link_at_once_without_any_network() {
    exercise(Scenario::Direct).await;
}

#[tokio::test(start_paused = true)]
async fn a_path_change_while_the_relay_waits_refreshes_it_before_the_first_datagram() {
    exercise(Scenario::Moved).await;
}

#[tokio::test(start_paused = true)]
async fn a_denied_review_is_no_missing_answer_even_past_the_first_screen_deadline() {
    exercise(Scenario::Denied).await;
}

#[tokio::test(start_paused = true)]
async fn an_unfinished_review_cannot_keep_the_relay_past_the_deadline() {
    exercise(Scenario::Unreviewed).await;
}

#[tokio::test(start_paused = true)]
async fn unrelated_writes_recheck_without_restarting_or_losing_a_refresh() {
    exercise(Scenario::Stale).await;
}

#[derive(Clone, Copy, PartialEq)]
enum Scenario {
    Pending,
    Failure(&'static str),
    ReadFailure(&'static str),
    Unreadable,
    Fence,
    Invalid,
    Abandon,
    Stale,
    Unreviewed,
    Denied,
    Moved,
    Direct,
    /// The host refuses this read of the route with a line of its own. With
    /// `moved` the first read is outdated as soon as it is answered.
    HostRefused {
        read: usize,
        moved: bool,
    },
    /// The proxy type, the relay's opening or its start is refused with this code.
    Refused(&'static str),
}

const SIZE: Pty = Pty {
    cols: 80,
    rows: 24,
    px: 640,
    py: 384,
};

fn key() -> super::super::remote::MoshKey {
    let line = "MOSH CONNECT 1 AAAAAAAAAAAAAAAAAAAAAA";
    super::super::remote::parse_connect(line).unwrap().key
}

fn refreshes(bridge: &FakeBridge) -> Vec<u64> {
    bridge.find(|c| matches!(c, NetCall::RefreshLocalRelay { .. }))
}

/// Answers a route request from the real store, as the host does.
async fn answer_from_store(
    port: Port,
    store: Storage,
    id: crate::control::RequestId,
    target: moke_domain::EffectiveTarget,
) {
    let names = vec![Block::Hosts, Block::Networks, Block::Keys];
    let view = store.view(fake::op(4), names, true, false).await.unwrap();
    assert_eq!(view.blocks[0].name, Block::Hosts);
    let answer = match view.blocks[0].state {
        ReadState::Unreadable => HostAnswer::Failure {
            code: Some("INTERNAL".into()),
            message: "unavailable".into(),
        },
        state => {
            assert_eq!(state, ReadState::Values);
            HostAnswer::Route {
                target,
                epoch: 1,
                lineage: view.lineage,
            }
        }
    };
    port.host_answer(id, answer).await.unwrap();
}

async fn exercise(case: Scenario) {
    let exercise = async {
        let mut port = fake::port();
        port.lineage.store(1, Ordering::SeqCst);
        port.network = network::Network::with_scope(network::scope::GoScope::new());
        let bridge = Arc::new(FakeBridge::new());
        let net = &port.network;
        let root = fake::op(3);
        let guard = fake::op(2);
        let op = fake::op(1);
        let mut target = fake::seed().target;
        target.host.network_id = "proxy".into();
        target.network = Some(moke_domain::RouteNetwork {
            id: "proxy".into(),
            revision: 1,
            config: RouteNetworkConfig::Proxy {
                proxy_type: match case {
                    Scenario::Refused("PROXY_NO_UDP") => "HTTP",
                    _ => "SOCKS5",
                }
                .into(),
                host: "proxy.example".into(),
                port: 1080,
            },
        });
        let mut updates = bridge.subscribe();
        let (terminal, mut ended) = mpsc::unbounded_channel();
        let checks = std::cell::Cell::new(0);
        let reads = std::cell::Cell::new(0);
        let store = Storage::default();
        assert_eq!(store.open(&port, fake::op(4)), Admission::Accepted);
        let physical = std::cell::RefCell::new(Vec::new());
        let serving = async {
            let mut count = 0;
            let mut fence = None;
            loop {
                tokio::select! {
                    _=updates.changed()=>{
                        for (serial,call) in bridge.calls().into_iter().skip(count) {
                            count+=1;
                            let reply=match call {
                                NetCall::RetireList|NetCall::IdentityList=>NetReply::Ids(vec![]),
                                NetCall::OpenRelay{..}|NetCall::CloseRelay{..} if case==Scenario::Abandon=>continue,
                                NetCall::OpenRelay{..} if case==Scenario::Refused("PROXY_AUTH")=>{
                                    assert!(bridge.error(serial,"PROXY_AUTH"));
                                    continue;
                                }
                                NetCall::StartLocalRelay{..} if case==Scenario::Refused("TIMEOUT")=>{
                                    assert!(bridge.error(serial,"TIMEOUT"));
                                    continue;
                                }
                                NetCall::OpenRelay{target,..}=>{
                                    assert_eq!(target,"destination.example");
                                    NetReply::Port(40200)
                                }
                                NetCall::StartLocalRelay{port:remote,auth,..}=>{
                                    assert_eq!(remote,60001);
                                    assert_eq!(auth.expose().len(),32);
                                    if case==Scenario::Stale { port.lineage.fetch_add(1,Ordering::SeqCst); }
                                    NetReply::Done
                                }
                                NetCall::RefreshLocalRelay{..}=>continue,
                                NetCall::StartRelay{..}=>panic!("legacy relay"),
                                NetCall::Leases{..}=>NetReply::Count(1),
                                _=> NetReply::Done,
                            };
                            bridge.reply(serial,reply);
                        }
                    }
                    batch=port.next_control()=>{
                        let batch=batch.unwrap();
                        for item in batch.items {
                            if let Notice::Terminal{op:owner,outcome}=item && owner==guard {
                                terminal.send(outcome).unwrap();
                            }
                            if let Notice::Request{id,..}=item {
                                let (request, _) = port.host_request(id).await.unwrap().unwrap();
                                if let HostRequest::Storage { call: StoreCall::Read { name, .. } } = request {
                                    // The first read of the hosts cannot be decrypted.
                                    let reply = match name {
                                        Block::Hosts if !physical.borrow().contains(&name) => StoreReply::Unreadable,
                                        Block::Hosts => StoreReply::Present { version: 1, bytes: br#"[{"id":"h"}]"#.to_vec().into() },
                                        _ => StoreReply::Missing { version: 1 },
                                    };
                                    physical.borrow_mut().push(name);
                                    port.host_answer(id, HostAnswer::Storage { reply }).await.unwrap();
                                    continue;
                                }
                                if matches!(request, HostRequest::Route { .. }) {
                                    reads.set(reads.get() + 1);
                                    if matches!(case, Scenario::HostRefused { read, .. } if read == reads.get()) {
                                        port.host_answer(id, HostAnswer::Failure {
                                            message: "the networks cannot be read".into(),
                                            code: Some("INTERNAL".into()),
                                        }).await.unwrap();
                                        continue;
                                    }
                                    if matches!(case, Scenario::HostRefused { moved: true, .. }) {
                                        port.host_answer(id, HostAnswer::Route {
                                            target: target.clone(),
                                            epoch: 1,
                                            lineage: port.lineage.fetch_add(1, Ordering::SeqCst),
                                        }).await.unwrap();
                                        continue;
                                    }
                                }
                                if let HostRequest::Diagnostic { code, .. } = &request {
                                    // As the application words it.
                                    port.host_answer(id, HostAnswer::Failure {
                                        message: format!("because {code}"),
                                        code: Some(code.clone()),
                                    }).await.unwrap();
                                    continue;
                                }
                                assert!(matches!(request, HostRequest::Route { jump: false, .. }));
                                if case == Scenario::Unreadable && refreshes(&bridge).len() == 1 {
                                    checks.set(checks.get() + 1);
                                    tokio::spawn(answer_from_store(port.clone(), store.clone(), id, target.clone()));
                                    continue;
                                }
                                if let Scenario::ReadFailure(code) = case
                                    && refreshes(&bridge).len() == 1
                                {
                                    checks.set(checks.get() + 1);
                                    if checks.get() == 1 {
                                        port.host_answer(id, HostAnswer::Failure {
                                            code: Some(code.into()),
                                            message: "unavailable".into(),
                                        }).await.unwrap();
                                        continue;
                                    }
                                }
                                // Only fence the review after the first pending receipt.
                                // The next route request proves that admission was retried.
                                if case == Scenario::Fence && refreshes(&bridge).len() == 1 {
                                    checks.set(checks.get()+1);
                                    match checks.get() {
                                        1 => fence = Some(net.fence("proxy")),
                                        2 => drop(fence.take().unwrap()),
                                        _ => panic!("fence already gone"),
                                    }
                                }
                                port.host_answer(id,HostAnswer::Route{target:target.clone(),epoch:1,lineage:port.lineage.load(Ordering::SeqCst)}).await.unwrap();
                            }
                        }
                        port.ack(batch.instance,batch.sequence).await.unwrap();
                    }
                }
            }
        };
        let scenario = async {
            assert_eq!(
                net.open(network::Bind {
                    root,
                    bridge: bridge.clone(),
                    catalog: Arc::new(Proxy),
                    clock: port.clock.clone(),
                    lineage: port.lineage.clone(),
                    handle: port.handle.clone(),
                    model: "device".into(),
                    instance: port.instance()
                }),
                Admission::Accepted
            );
            assert!(net.listed().await);
            let fake = fake::Fake::new();
            let session = fake::open(&port, op, fake.connector()).await;
            let (notices, mut lines) = mpsc::channel(4);
            if !matches!(case, Scenario::Refused(_) | Scenario::HostRefused { .. }) {
                lines.close();
            }
            let platform = Arc::new(Platform {
                port: port.clone(),
                root: op,
                target: Arc::new(target.clone()),
                epoch: SessionNetworkEpoch(1),
                notices,
                approval: DialApproval::new(&port),
                dial: crate::platform::NetworkDial::session(&port, op, op),
            });
            let mut setup = Setup::new(platform, Arc::default()).await.unwrap();
            let cell = Cell {
                guard: Default::default(),
                work: mpsc::unbounded_channel().0,
                local_relay: Default::default(),
                guard_root: guard,
                budget: Default::default(),
                hooks: Arc::default(),
            };
            if case == Scenario::Direct {
                let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
                let cell = Arc::new(cell);
                let launch = Launch {
                    endpoint: server.local_addr().unwrap(),
                    setup: Some(setup),
                    key: key(),
                    size: SIZE,
                };
                let pools = Pools::new(port.handle.clone(), 1, 1, 1);
                let launched = Native { pools }.launch(launch, Reclaim::new(cell.clone())).await;
                let link = launched.unwrap_or_else(|e| panic!("{e:?}"));
                let mut buf = [0; 2048];
                let first = server.recv_from(&mut buf).await.unwrap().1;
                let changed = tokio::time::Instant::now();
                net.path_changed();
                while server.recv_from(&mut buf).await.unwrap().1 == first {}
                // A silent path would move the link as well, but only later.
                assert!(changed.elapsed() < Duration::from_secs(1));
                let calls = bridge.calls();
                let lists = |c: &NetCall| matches!(c, NetCall::RetireList | NetCall::IdentityList);
                assert!(calls.iter().all(|(_, call)| lists(call)));
                link.quit();
                drop(link);
                session.stop();
                assert!(net.finish(root).await);
                return;
            }
            if case == Scenario::Abandon {
                use crate::control::Outcome;
                assert_eq!(
                    port.dispatch(move |l, _| l.open_screen(guard))
                        .await
                        .unwrap(),
                    Admission::Accepted
                );
                let opening = {
                    tokio::select! {
                        _=setup.open(&cell,"destination.example",22)=>panic!("open not answered"),
                        calls=bridge.wait(1,Duration::from_secs(4),|c| matches!(c,NetCall::OpenRelay{..}))=>calls.unwrap()[0],
                    }
                };
                drop(setup);
                let finish = super::super::finish_guard(&port, guard, &cell);
                tokio::pin!(finish);
                let pending = async {
                    assert_eq!(
                        port.operation(guard).await.unwrap().unwrap().outcome,
                        Outcome::Pending
                    );
                    bridge.reply(opening, NetReply::Port(40200));
                    let close = bridge
                        .wait(1, Duration::from_secs(4), |c| {
                            matches!(c, NetCall::CloseRelay { .. })
                        })
                        .await
                        .unwrap()[0];
                    assert_eq!(
                        port.operation(guard).await.unwrap().unwrap().outcome,
                        Outcome::Pending
                    );
                    close
                };
                let close = tokio::select! {
                    biased;
                    _=&mut finish=>panic!("guard ended before close"),
                    close=pending=>close,
                };
                assert!(matches!(
                    ended.try_recv(),
                    Err(mpsc::error::TryRecvError::Empty)
                ));
                assert!(net.holder_sealed(guard));
                bridge.reply(close, NetReply::Done);
                finish.await;
                assert!(!net.holder_sealed(guard));
                assert_eq!(ended.recv().await, Some(Outcome::Succeeded));
                assert!(matches!(
                    ended.try_recv(),
                    Err(mpsc::error::TryRecvError::Empty)
                ));
                assert_eq!(
                    port.operation(guard).await.unwrap().unwrap().outcome,
                    Outcome::Succeeded
                );
                assert_eq!(
                    bridge
                        .find(|c| matches!(c, NetCall::CloseRelay { .. }))
                        .len(),
                    1
                );
                session.stop();
                assert!(net.finish(root).await);
                return;
            }
            if let Scenario::Refused(_) | Scenario::HostRefused { .. } = case {
                let (step, expected) = match case {
                    Scenario::Refused(step) => (step, format!("because {step}")),
                    _ => ("INTERNAL", "the networks cannot be read".into()),
                };
                let mut opened = false;
                let refused = match setup.open(&cell, "destination.example", 22).await {
                    Ok(_) => {
                        opened = true;
                        setup.start(60001).await
                    }
                    Err(error) => Err(error),
                };
                if let Scenario::HostRefused { read, moved } = case {
                    assert_eq!((reads.get(), opened), (read, read == 2 && !moved));
                }
                assert!(matches!(refused, Err(SshError::Dial { code }) if code == step));
                // The terminal shows this line and the host offers its way out.
                let Ok(crate::platform::Progress::Failure(line)) = lines.try_recv() else {
                    panic!("{step} was not explained");
                };
                assert_eq!(line, expected);
                assert!(lines.try_recv().is_err());
                drop(setup);
                session.stop();
                super::super::finish_guard(&port, guard, &cell).await;
                assert!(net.finish(root).await);
                return;
            }
            assert!(
                setup
                    .open(&cell, "destination.example", 22)
                    .await
                    .unwrap()
                    .is_none()
            );
            if case == Scenario::Moved {
                // The relay reached its network over the path of a moment ago.
                net.path_changed();
            }
            setup.start(60001).await.unwrap();
            assert_eq!(
                bridge
                    .find(|c| matches!(c, NetCall::StartLocalRelay { .. }))
                    .len(),
                1
            );
            if let Scenario::Unreviewed | Scenario::Denied | Scenario::Moved = case {
                let hooks = setup.hooks.clone();
                let cell = Arc::new(cell);
                let launch = Launch {
                    endpoint: "127.0.0.1:1".parse().unwrap(),
                    setup: Some(setup),
                    key: key(),
                    size: SIZE,
                };
                let pools = Pools::new(port.handle.clone(), 1, 1, 1);
                let launched = Native { pools }.launch(launch, Reclaim::new(cell.clone())).await;
                let link = launched.unwrap_or_else(|e| panic!("{e:?}"));
                let sent = || hooks.trace.sent.load(Ordering::Acquire);
                if case == Scenario::Moved {
                    let start = tokio::time::Instant::now();
                    let refresh = |c: &NetCall| matches!(c, NetCall::RefreshLocalRelay { .. });
                    let first = bridge.wait(1, Duration::from_secs(4), refresh).await;
                    let first = first.expect("no refresh")[0];
                    assert_eq!(sent(), 0);
                    bridge.reply(first, NetReply::Backend(2));
                    while sent() == 0 {
                        tokio::time::sleep(Duration::from_millis(1)).await;
                    }
                    assert!(start.elapsed() < Duration::from_secs(1));
                    assert_eq!(refreshes(&bridge).len(), 1);
                    link.quit();
                    drop(link);
                } else {
                    // The host starts a review after a wake. It never settles it, or
                    // denies it before the driver runs again after the deadline.
                    session.begin_resume(9);
                    if case == Scenario::Denied {
                        session.reconcile_resume(9, false);
                        tokio::time::advance(Duration::from_secs(16)).await;
                    }
                    let before = sent();
                    let link: Arc<dyn crate::session::Link> = Arc::new(super::super::Mosh { client: link });
                    assert!(matches!(link.clone().read().await, Ok(Received::Draining)));
                    match (case, link.read().await) {
                        (Scenario::Unreviewed, Ok(Received::Unanswered)) => {}
                        (Scenario::Denied, Err(SshError::Io { .. })) => {}
                        _ => panic!("wrong reason"),
                    }
                    assert_eq!(sent(), before);
                }
                super::super::finish_guard(&port, guard, &cell).await;
                assert_eq!(cell.hooks.reclaimed.load(Ordering::Acquire), 1);
                let closed = bridge.find(|c| matches!(c, NetCall::CloseRelay { .. }));
                assert_eq!(closed.len(), 1);
                session.stop();
                assert!(net.finish(root).await);
                return;
            }
            let control = udp::test_control();
            let (tx, rx) = mpsc::channel(1);
            let join = async {
                let call = async |count: usize| {
                    let calls = bridge
                        .wait(count, Duration::from_secs(4), |c| {
                            matches!(c, NetCall::RefreshLocalRelay { .. })
                        })
                        .await
                        .unwrap();
                    calls[count - 1]
                };
                let (one, mut reply) = udp::Refresh::test_request(1);
                assert!(tx.send(one).await.is_ok());
                let first = call(1).await;
                if case == Scenario::Invalid {
                    let (next, queued) = udp::Refresh::test_request(2);
                    assert!(tx.send(next).await.is_ok());
                    assert!(bridge.error(first, "INVALID_ARGUMENT"));
                    assert!(reply.await.is_err(), "invalid relay returned a retry");
                    assert!(queued.await.is_err());
                    assert!(tx.is_closed());
                    return None;
                }
                let before = tokio::time::Instant::now();
                bridge.reply(first, NetReply::Backend(0));
                if case == Scenario::ReadFailure("ROUTE_CHANGED") {
                    assert!(reply.await.is_err());
                    return None;
                }
                let second = tokio::select! {
                    biased;
                    result = &mut reply => panic!("unresolved request finished: {result:?}"),
                    second = call(2) => second,
                };
                if case == Scenario::Unreadable {
                    use Block::*;
                    assert_eq!(*physical.borrow(), [Hosts, Networks, Keys, Hosts]);
                }
                if matches!(
                    case,
                    Scenario::Fence | Scenario::ReadFailure(_) | Scenario::Unreadable
                ) {
                    assert_eq!(checks.get(), 2);
                    assert!(before.elapsed() >= Duration::from_millis(1000));
                }
                assert_eq!(bridge.call(first), bridge.call(second));
                assert!(matches!(
                    reply.try_recv(),
                    Err(oneshot::error::TryRecvError::Empty)
                ));
                if let Scenario::Failure(code) = case {
                    assert!(bridge.error(second, code));
                    tokio::select! {
                        result=reply=>assert_eq!(result,Ok(false)),
                        _=call(3)=>panic!("queried a terminal failure again"),
                    }
                    let (next, recovered) = udp::Refresh::test_request(2);
                    assert!(tx.send(next).await.is_ok());
                    let third = call(3).await;
                    assert!(matches!(
                        bridge.call(third),
                        Some(NetCall::RefreshLocalRelay {
                            backend: 1,
                            request: 2,
                            ..
                        })
                    ));
                    bridge.reply(third, NetReply::Backend(3));
                    assert_eq!(recovered.await, Ok(true));
                    let (last, receipt) = udp::Refresh::test_request(3);
                    assert!(tx.send(last).await.is_ok());
                    let late = call(4).await;
                    drop(receipt);
                    return Some(late);
                }
                if case == Scenario::Stale {
                    port.lineage.fetch_add(1, Ordering::SeqCst);
                }
                bridge.reply(second, NetReply::Backend(3));
                assert_eq!(reply.await, Ok(true));
                let (two, reply) = udp::Refresh::test_request(2);
                assert!(tx.send(two).await.is_ok());
                let third = call(3).await;
                assert!(matches!(
                    bridge.call(third),
                    Some(NetCall::RefreshLocalRelay {
                        backend: 3,
                        request: 2,
                        ..
                    })
                ));
                if case == Scenario::Stale {
                    session.stop();
                    assert!(reply.await.is_err());
                } else {
                    drop(reply);
                }
                Some(third)
            };
            let (_, late) = tokio::join!(setup.refresh(rx, control.clone()), join);
            let revoked = matches!(
                case,
                Scenario::Invalid | Scenario::ReadFailure("ROUTE_CHANGED")
            );
            assert_eq!(control.revoked(), revoked);
            if revoked {
                assert_eq!(refreshes(&bridge).len(), 1);
            }
            drop(setup);
            drop(cell);
            net.seal_holder(guard);
            assert!(net.settled(guard, Duration::from_secs(4)).await);
            assert_eq!(
                bridge
                    .find(|c| matches!(c, NetCall::CloseRelay { .. }))
                    .len(),
                1
            );
            if let Some(late) = late {
                bridge.reply(late, NetReply::Backend(4));
            }
            session.stop();
            assert!(net.finish(root).await);
        };
        tokio::select! {_=serving=>unreachable!(),_=scenario=>{}}
    };
    tokio::time::timeout(Duration::from_secs(40), exercise)
        .await
        .unwrap();
}

#[tokio::test(start_paused = true)]
async fn a_link_that_cannot_open_reports_its_own_reason() {
    let port = fake::port();
    let fake = fake::Fake::new();
    let session = fake::open(&port, fake::op(1), fake.connector()).await;
    let platform = Arc::new(Platform {
        port: port.clone(),
        root: fake::op(1),
        target: Arc::new(fake::seed().target),
        epoch: SessionNetworkEpoch(0),
        notices: mpsc::channel(1).0,
        approval: DialApproval::new(&port),
        dial: crate::platform::NetworkDial::session(&port, fake::op(1), fake::op(1)),
    });
    let pools = Pools::new(port.handle.clone(), 1, 1, 1);
    // Another owner keeps the only place the driver could prepare its screen.
    let owner = crate::executor::Owner::default();
    let held = pools.acquire(crate::executor::Work::Cpu, &owner).await;
    assert!(held.is_ok());
    let launch = Launch {
        endpoint: "127.0.0.1:1".parse().unwrap(),
        setup: Some(Setup::new(platform, Arc::default()).await.unwrap()),
        key: key(),
        size: SIZE,
    };
    let cell = Arc::new(Cell {
        guard: Default::default(),
        work: mpsc::unbounded_channel().0,
        local_relay: Default::default(),
        guard_root: fake::op(2),
        budget: Default::default(),
        hooks: Arc::default(),
    });
    let launched = Native { pools }.launch(launch, Reclaim::new(cell));
    let launched = tokio::time::timeout(Duration::from_secs(20), launched).await;
    assert!(matches!(launched.unwrap(), Err(ClientError(reason)) if reason == "Limit"));
    session.stop();
}

#[tokio::test(start_paused = true)]
async fn revocation_excludes_installation_and_handoff_in_both_orders() {
    tokio::time::timeout(Duration::from_secs(4), async {
        for first in [true, false] {
            let port = fake::port();
            let fake = fake::Fake::new();
            let s = fake::open(&port, fake::op(1), fake.connector()).await;
            let control = udp::test_control();
            let (installed, ready) = oneshot::channel();
            let (revoked, wait) = oneshot::channel();
            let (offer, receipt) = oneshot::channel();
            let revoke = async {
                if !first {
                    ready.await.unwrap();
                }
                assert_eq!(s.revoke_driver(), !first);
                s.begin_resume(8);
                s.reconcile_resume(8, true);
                assert!(!s.approved());
                revoked.send(()).unwrap();
                // Hold the bootstrap cancellation until delivery has been tried.
                assert!(receipt.await.is_err());
                s.stop();
            };
            let launch = async {
                if first {
                    wait.await.unwrap();
                    assert!(!s.install_driver(&control));
                } else {
                    assert!(s.install_driver(&control));
                    installed.send(()).unwrap();
                    wait.await.unwrap();
                }
                s.deliver_driver(offer, ());
                assert!(control.revoked());
            };
            tokio::join!(revoke, launch);
        }
    })
    .await
    .unwrap();
}

/// Datagrams of a server for the test key. The first draws `A`, the others are
/// the states it goes on sending every three seconds with nothing to show.
/// Each acknowledges as many datagrams as came from the client before it.
const QUIET: [&str; 21] = [
    "80000000000000001197e0e2885a171275a68889756f507f38ce376afde2c9c05f50b0af0809b4690afecf651234ecdcafd4c93c8e4dbbd63f483dfde1fd4b28bb0356",
    "80000000000000013e872d9e71ef44d1e01a1ba155ea8d21775424204ce126c7fafcd72f865b1bfd6c7d1469bb2b1bc2d0e037f6b90c1be20826762e",
    "80000000000000023aec2856392ab87390f075b09560bd8bbaf9b6fa0c2762f707ebae228359f05e716375c46c5f123b53c5577911726d6faca9ecb9",
    "8000000000000003485f486883334c4b375ae898f8b49d86092f2e50340d571635561c4aa3cb6c98ea7fb5a577f7c65c1fb1f671926fa4ae692fe689",
    "800000000000000488f1c7c34b50e7796f4c582c47fc28903506e611c2aa155175f6f5f090e3cb3fc506b2c5f250cb2f672266970c48bdabe4280391",
    "8000000000000005f717267101920a55b88fb72576c969b55e45e0c5adb1d6d20fec4131d2d4b3d9dc12f16a9da2e03f04aeafeff5e31c61c86424bf",
    "80000000000000065e913994f51b10eb7e333e06ec010135a1d1226dff37be61623f0ef837e3b8a3f7f553f376355626fe32debc6325864ebfcbadd8",
    "80000000000000072bc6b3eeda6ac8367ced9a6694d512bc37b306ad51b6c762515e068ad256f737eec4f52afd5970dfc1bf61d43205d1e041460865",
    "8000000000000008d565fb9075684705d14d2a2c1974366cef7043305cf42bde49a06ea1060e0541de289db45bca0aa7dc9d4632ea0b56e1f2af0273",
    "8000000000000009b44f6af3041d29d17f28f273f60db4d793484917ebe52f9b064d4b60ca9713b1526fb1c97ec99a67b0a5c9512b95f811d8aad360",
    "800000000000000a12b03840226ebc56c8a4498385bd81937afee71db30d302aa7598280dc4b0268ff4ac62bd8c4c5d7a2b1df0110a4b93151fe2365",
    "800000000000000b7d7a7671819883c3b7dae79628ca8e4149f4e4f9d05be6fe64e703b3e77bc3d00020118083c5c7b9636fa8d9b71de604e993d11e",
    "800000000000000c72d5ff17816647c50242d49348d59e460b6f174536551702d21ef17a2cd0445289d594cc80df0876996c56eacab69668f4318004",
    "800000000000000d8d1b4c6b72e17306b0ee1777cf604897f9fed745f7e8258d2b261650eede2c11991762bd9458af0f0a9846ec7d37eadf71722c15",
    "800000000000000e97a34515981fbb8dd54b8ef025c1e870e493d18b2f65e1d98691a317d9be14075faccc254eb017e14f57330052051bc2a30ae262",
    "800000000000000f311ee4188184f553b6852b6bff18f6928be5f1dfb2e6bd61c90374e746504e44451695afcbe8b73aa709315f791ba8f231d0aca3",
    "80000000000000109b6fc85438f10dc8758585dee095acc1617c27e13ec29edc8b5a43e1c0aa8e8dc508888e49c651df5381b3e6c74888d075352fd3",
    "8000000000000011d603da930495a6477f6308bc8660c189f43142c4a670fffbeb1fb6d06626686b948fd304c6d2d30e41b4a1bd6ffe194ab0c0049b",
    "8000000000000012a448a25d49b3366fa93838fffbf326cf1abdc1dbf0d56c6ed82e830d4159f68fd6a782acc002e4996a7810500ae2d2c79315be41",
    "80000000000000135769367879c71670a2e3fff7ea38497082285e41823d6fbff34ba6a1b16b327c4ba9a9bff7f9c98dcf72eb7caa022adf6e560444",
    "800000000000001472d8a14545b3807f681e09b36b197cfac7766638133549a2d4ad99c087f0dcb509c5df914926830ee3ffb8892339de34fc4b3dd7",
];

/// Nothing changes on the screens, so the host has nothing to fetch.
#[tokio::test(start_paused = true)]
async fn quiet_sessions_leave_the_host_asleep() {
    let quiet = async {
        let port = fake::port();
        let pools = crate::executor::Pools::new(tokio::runtime::Handle::current(), 2, 1, 1);
        let mut sessions = Vec::new();
        for serial in 1..=6 {
            let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let config = udp::Config {
                route: udp::Route::Direct(server.local_addr().unwrap()),
                key: Zeroizing::new(vec![b'A'; 22]),
                layout: moke_vt::replica::Layout {
                    cols: 80,
                    rows: 24,
                    epoch: 1,
                },
                clock: port.clock.clone(),
                budget: port.screen_budget.clone(),
            };
            let (driver, client) = udp::Driver::open(config, &pools).await.unwrap();
            let pools = pools.clone();
            tokio::spawn(async move { driver.run(&pools).await });
            let mut live = fake::Fake::new().live();
            live.origin = crate::session::link::Origin::Rendered;
            live.link = Arc::new(super::super::Mosh {
                client: Arc::new(Running {
                    reader: Mutex::new(client.reader),
                    writer: Mutex::new(client.writer),
                    control: client.control,
                    hooks: Arc::default(),
                }),
            });
            let link = fake::connector(async move { Ok(live) });
            sessions.push((server, fake::open(&port, fake::op(serial), link).await, 0));
        }
        for (n, state) in QUIET.iter().enumerate() {
            let state: Vec<u8> = (0..state.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&state[i..i + 2], 16).unwrap())
                .collect();
            for (server, session, seen) in &mut sessions {
                let (_, client) = server.recv_from(&mut [0; 2048]).await.unwrap();
                server.send_to(&state, client).await.unwrap();
                let due = move |d: &mut crate::session::Display| {
                    let online = d.mosh.is_some_and(|m| m.status == udp::MoshStatus::Online);
                    online && d.presented == n + 1
                };
                while !session.turn(due).await.unwrap() {}
                if n == 0 {
                    *seen = session.turn(|d| *d.changed.borrow()).await.unwrap();
                }
            }
            tokio::time::advance(Duration::from_secs(3)).await;
        }
        for (_, session, seen) in &sessions {
            assert_eq!(session.turn(|d| *d.changed.borrow()).await.unwrap(), *seen);
        }
    };
    // Time moves only as told while sockets and workers take theirs.
    let start = std::time::Instant::now();
    tokio::select! {
        biased;
        () = quiet => {}
        () = async {
            while start.elapsed() < Duration::from_secs(20) {
                tokio::task::yield_now().await;
            }
        } => panic!("the sessions stood still"),
    }
}
