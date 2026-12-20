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
    session::fake,
};

struct Proxy;
impl network::Catalog for Proxy {
    fn read(&self, id: &str) -> Boxed<'_, Option<(network::Config, u64)>> {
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
        Box::pin(async move { Some((config, 1)) })
    }
}

#[tokio::test(start_paused = true)]
async fn pending_refresh_reuses_the_same_backend_and_request_before_advancing() {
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
                proxy_type: "SOCKS5".into(),
                host: "proxy.example".into(),
                port: 1080,
            },
        });
        let mut updates = bridge.subscribe();
        let serving = async {
            let mut count = 0;
            loop {
                tokio::select! {
                    _=updates.changed()=>{
                        for (serial,call) in bridge.calls().into_iter().skip(count) {
                            count+=1;
                            let reply=match call {
                                NetCall::RetireList|NetCall::IdentityList=>NetReply::Ids(vec![]),
                                NetCall::OpenRelay{target,..}=>{
                                    assert_eq!(target,"destination.example");
                                    NetReply::Port(40200)
                                }
                                NetCall::StartLocalRelay{port,auth,..}=>{
                                    assert_eq!(port,60001);
                                    assert_eq!(auth.expose().len(),32);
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
                            if let Notice::Request{id,..}=item {
                                assert!(matches!(port.host_request(id).await.unwrap(),Some((HostRequest::Route{jump:false,..},_))));
                                port.host_answer(id,HostAnswer::Route{target:target.clone(),epoch:1}).await.unwrap();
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
            let platform = Arc::new(Platform {
                port: port.clone(),
                root: op,
                target: Arc::new(target.clone()),
                epoch: SessionNetworkEpoch(1),
                notices: mpsc::channel(1).0,
                approval: DialApproval::new(&port),
            });
            let mut setup = Setup::new(platform, Arc::default()).await.unwrap();
            let cell = Cell {
                guard: Default::default(),
                work: mpsc::unbounded_channel().0,
                relay: Default::default(),
                local_relay: Default::default(),
                guard_root: guard,
                budget: Default::default(),
                hooks: Arc::default(),
            };
            assert!(
                setup
                    .open(&cell, "destination.example", 22)
                    .await
                    .unwrap()
                    .is_none()
            );
            setup.start(60001).await.unwrap();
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
                bridge.reply(first, NetReply::Backend(0));
                let second = call(2).await;
                assert_eq!(bridge.call(first), bridge.call(second));
                assert!(matches!(
                    reply.try_recv(),
                    Err(oneshot::error::TryRecvError::Empty)
                ));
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
                drop(reply);
                third
            };
            let (_, late) = tokio::join!(setup.refresh(rx, control), join);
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
            bridge.reply(late, NetReply::Backend(4));
            session.stop();
            assert!(net.finish(root).await);
        };
        tokio::select! {_=serving=>unreachable!(),_=scenario=>{}}
    };
    tokio::time::timeout(Duration::from_secs(40), exercise)
        .await
        .unwrap();
}
