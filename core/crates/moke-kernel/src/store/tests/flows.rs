// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::platform::{HostAnswer, HostRequest};
use moke_domain::{
    RouteNetwork, RouteNetworkConfig, SshConfigAction, SshConfigChoice, SshConfigFile,
    SshConfigImport, SshConfigPreview, SshConfigStatus,
    store::{json, parse},
};

fn present(version: u64, bytes: &[u8]) -> StoreReply {
    StoreReply::Present {
        version,
        bytes: bytes.to_vec().into(),
    }
}

#[tokio::test(start_paused = true)]
async fn a_lost_adoption_receipt_ends_the_flow_and_never_recreates_a_deleted_key() {
    tokio::time::timeout(Duration::from_secs(30), async {
        let (store, p, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &p, root);
        assert_eq!(
            store.submit(root, id(2), StoreEdit::KeysMigrate { now: 10 }),
            Admission::Accepted
        );
        let (_, tx) = next(&mut rx).await;
        answer(
            tx,
            present(
                1,
                br#"[{"id":"h","privateKeyPem":"inline","passphrase":" p "}]"#,
            ),
        );
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::Missing { version: 1 });
        let (call, tx) = next(&mut rx).await;
        let StoreCall::Write {
            name: Block::Keys,
            bytes: Some(bytes),
            ..
        } = call
        else {
            panic!("expected keys")
        };
        let key = edit::credentials(bytes.as_ref())
            .unwrap()
            .remove(0)
            .record
            .id;
        drop(tx);
        // The flow ends before the write is resolved or the block reloads.
        let lost = tokio::time::timeout(Duration::from_secs(1), store.result(root, id(2)))
            .await
            .expect("waited for a reload")
            .unwrap();
        assert_eq!(lost.status, StoreStatus::Unknown);
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Resolve {
                name: Block::Keys,
                ..
            }
        ));
        assert_eq!(
            store
                .view(root, vec![Block::Keys], false, false)
                .await
                .unwrap()
                .blocks[0]
                .state,
            ReadState::Pending
        );
        assert!(rx.try_recv().is_err());
        answer(tx, StoreReply::Durable { version: 2 });
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Keys,
                ..
            }
        ));
        answer(tx, present(2, bytes.as_ref()));
        let reloaded = store.view(root, vec![Block::Keys], true, false).await;
        assert_eq!(reloaded.unwrap().blocks[0].state, ReadState::Values);

        // The next run finds the durable key and only links the host.
        assert_eq!(
            store.submit(root, id(3), StoreEdit::KeysMigrate { now: 11 }),
            Admission::Accepted
        );
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Keys,
                ..
            }
        ));
        answer(tx, present(2, bytes.as_ref()));
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Hosts,
                ..
            }
        ));
        answer(tx, StoreReply::Durable { version: 2 });
        assert_eq!(
            store.result(root, id(3)).await.unwrap().status,
            StoreStatus::Saved
        );

        // A repeat after a crash finds the durable key; remove it during the forced reread.
        let (v, ()) = tokio::join!(store.view(root, vec![Block::Hosts], false, true), async {
            let (_, tx) = next(&mut rx).await;
            answer(
                tx,
                present(
                    3,
                    br#"[{"id":"h","privateKeyPem":"inline","passphrase":" p "}]"#,
                ),
            );
        });
        assert!(v.is_some());
        assert_eq!(
            store.submit(root, id(4), StoreEdit::KeysMigrate { now: 12 }),
            Admission::Accepted
        );
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Keys,
                ..
            }
        ));
        assert_eq!(
            store.submit(root, id(5), StoreEdit::KeyRemove { id: key }),
            Admission::Accepted
        );
        answer(tx, present(2, bytes.as_ref()));
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Keys,
                ..
            }
        ));
        answer(tx, StoreReply::Durable { version: 3 });
        assert_eq!(
            store.result(root, id(5)).await.unwrap().status,
            StoreStatus::Saved
        );
        assert_eq!(store.result(root, id(4)).await.unwrap().conflicts, ["h"]);
        let v = store
            .view(root, vec![Block::Hosts, Block::Keys], true, false)
            .await
            .unwrap();
        assert_eq!(
            edit::hosts(v.blocks[0].bytes.as_ref().unwrap().as_ref()).unwrap()[0]
                .record
                .private_key_pem,
            "inline"
        );
        assert_eq!(v.blocks[1].bytes.as_ref().unwrap().as_ref(), b"[]");
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

type Cleanup = (
    crate::network::Config,
    oneshot::Sender<NetworkCleanupResult>,
);
struct NetworkBackend(Fake, mpsc::UnboundedSender<Cleanup>);
impl host::Blobs for NetworkBackend {
    async fn retire(&self, config: crate::network::Config, _: bool) -> NetworkCleanupResult {
        let (tx, rx) = oneshot::channel();
        self.1.send((config, tx)).unwrap();
        rx.await.unwrap_or(NetworkCleanupResult::Failed)
    }
    async fn revoked(&self, _: String, _: u64) {}
    async fn request(&self, call: StoreCall) -> Result<StoreReply, StoreStatus> {
        self.0.request(call).await
    }
    async fn network(&self, _: HostRequest) -> Result<HostAnswer, StoreStatus> {
        panic!("a network flow asks the host for nothing")
    }
}
async fn commit(rx: &mut mpsc::UnboundedReceiver<Job>, version: u64) {
    let (call, tx) = next(rx).await;
    assert!(matches!(
        call,
        StoreCall::Write {
            name: Block::Networks,
            ..
        }
    ));
    answer(tx, StoreReply::Durable { version });
}

#[tokio::test(start_paused = true)]
async fn network_intents_use_their_own_epoch_and_require_the_same_record_after_cleanup() {
    tokio::time::timeout(Duration::from_secs(30), intents())
        .await
        .unwrap();
}

async fn intents() {
    let (store, p, root) = (Storage::default(), port(), id(1));
    let (writes, mut rx) = mpsc::unbounded_channel();
    let (calls, mut host) = mpsc::unbounded_channel();
    assert_eq!(
        store.bind(&p, root, NetworkBackend(Fake(writes), calls)),
        Admission::Accepted
    );
    let expected = RouteNetwork {
        id: "n".into(),
        revision: 1,
        config: RouteNetworkConfig::Tailscale {
            control_url: "control".into(),
        },
    };
    let submit =
        |serial, edit| assert_eq!(store.submit(root, id(serial), edit), Admission::Accepted);
    submit(
        2,
        StoreEdit::NetworkPrepare {
            expected: expected.clone(),
        },
    );
    let (_, tx) = next(&mut rx).await;
    answer(
        tx,
        present(
            1,
            br#"[{"id":"n","kind":"TAILSCALE","name":"first","controlUrl":"control"}]"#,
        ),
    );
    commit(&mut rx, 2).await;
    let (call, tx) = next(&mut rx).await;
    assert!(matches!(
        call,
        StoreCall::Read {
            name: Block::Hosts,
            ..
        }
    ));
    answer(tx, StoreReply::Missing { version: 1 });
    let prepared = store.result(root, id(2)).await.unwrap().prepared.unwrap();
    assert_eq!((prepared.revision, prepared.epoch), (2, 1));
    assert!(host.try_recv().is_err());
    for serial in [3, 4, 6, 7, 8] {
        submit(
            serial,
            if serial == 3 {
                StoreEdit::NetworkLogout {
                    expected: expected.clone(),
                    preview: None,
                }
            } else {
                StoreEdit::NetworkDelete {
                    expected: expected.clone(),
                }
            },
        );
        commit(&mut rx, serial).await;
        let (prepared, tx) = host.recv().await.unwrap();
        assert_eq!(prepared.epoch + 1, prepared.revision as u64);
        if serial == 4 {
            submit(
                5,
                StoreEdit::NetworkPut {
                    entry:
                        br#"{"id":"n","kind":"TAILSCALE","name":"renamed","controlUrl":"control"}"#
                            .to_vec()
                            .into(),
                    editing: true,
                },
            );
            commit(&mut rx, 5).await;
            assert_eq!(
                store.result(root, id(5)).await.unwrap().status,
                StoreStatus::Saved
            );
        }
        if serial == 6 {
            assert!(store.cancel(root, id(serial)));
            assert_eq!(
                store.result(root, id(serial)).await.unwrap().status,
                StoreStatus::Cancelled
            );
            assert!(tx.is_closed());
        } else {
            let reply = match serial {
                3 => NetworkCleanupResult::Cleared { logged_out: false },
                7 => NetworkCleanupResult::Unfinished,
                _ => NetworkCleanupResult::Cleared { logged_out: true },
            };
            tx.send(reply).unwrap();
            let result = if serial == 8 {
                let (call, write) = next(&mut rx).await;
                assert!(matches!(
                    call,
                    StoreCall::Write {
                        name: Block::Networks,
                        ..
                    }
                ));
                // Keep the public view queue full while the removal loses its receipt.
                let mut readers = Vec::new();
                for _ in 0..64 {
                    let mut view = Box::pin(store.view(root, vec![Block::Networks], true, false));
                    tokio::select! {
                        biased;
                        _ = &mut view => panic!("premature view"),
                        _ = tokio::task::yield_now() => {}
                    }
                    readers.push(view);
                }
                drop(write);
                let (call, resolve) = next(&mut rx).await;
                assert!(matches!(
                    call,
                    StoreCall::Resolve {
                        name: Block::Networks,
                        ..
                    }
                ));
                // A non-waiting read is also a barrier behind all previously enqueued views.
                let pending = store
                    .view(root, vec![Block::Networks], false, false)
                    .await
                    .unwrap();
                assert_eq!(pending.blocks[0].state, ReadState::Pending);
                answer(resolve, StoreReply::Durable { version: 9 });
                let (_, reload) = next(&mut rx).await;
                let result =
                    tokio::time::timeout(Duration::from_secs(1), store.result(root, id(serial)))
                        .await
                        .expect("durable removal waited for reload")
                        .unwrap();
                let pending = store
                    .view(root, vec![Block::Networks], false, false)
                    .await
                    .unwrap();
                assert_eq!(pending.blocks[0].state, ReadState::Pending);
                answer(reload, present(9, b"[]"));
                for view in readers {
                    assert_eq!(view.await.unwrap().blocks[0].state, ReadState::Values);
                }
                result
            } else {
                tokio::select! {
                    value = store.result(root, id(serial)) => value.unwrap(),
                    _ = rx.recv() => panic!("unexpected write after cleanup"),
                }
            };
            let expected = match serial {
                4 => StoreStatus::Conflict,
                7 => StoreStatus::Io,
                _ => StoreStatus::Saved,
            };
            assert_eq!(result.status, expected);
        }
        let view = store
            .view(root, vec![Block::Networks], false, false)
            .await
            .unwrap();
        let list = edit::networks(view.blocks[0].bytes.as_ref().unwrap().as_ref(), &p).unwrap();
        if serial == 8 {
            assert!(list.is_empty());
            assert!(view.epochs["n"] > prepared.epoch);
        } else {
            assert_eq!(
                list[0].record.name,
                if serial == 3 { "first" } else { "renamed" }
            );
        }
        assert!(host.try_recv().is_err());
    }
    let removed = store.view(root, vec![], false, false).await.unwrap().epochs["n"];
    submit(
        10,
        StoreEdit::NetworkPut {
            entry: br#"{"id":"n","name":"new"}"#.to_vec().into(),
            editing: false,
        },
    );
    commit(&mut rx, 10).await;
    assert_eq!(
        store.result(root, id(10)).await.unwrap().status,
        StoreStatus::Saved
    );
    assert!(store.view(root, vec![], false, false).await.unwrap().epochs["n"] > removed);
    let current = store
        .view(root, vec![Block::Networks], false, false)
        .await
        .unwrap();
    let mut stale = current.document(Block::Networks, b"[]".to_vec()).unwrap();
    stale.cleaned.push(Prepared {
        revision: 1,
        ..prepared
    });
    tokio::select! {
        status=commit_document(&store,root,&current,stale)=>assert_eq!(status,StoreStatus::Conflict),
        _=rx.recv()=>panic!("obsolete cleanup authorized a write"),
    }

    // While a cleanup is blocked, another intent for the same identity
    // cannot advance the epoch. Both waits can still be cancelled.
    let proxy = RouteNetwork {
        id: "n".into(),
        revision: 1,
        config: RouteNetworkConfig::Proxy {
            proxy_type: "SOCKS5".into(),
            host: "proxy".into(),
            port: 1080,
        },
    };
    submit(
        12,
        StoreEdit::NetworkLogout {
            expected: proxy.clone(),
            preview: None,
        },
    );
    let (config, blocked) = host.recv().await.unwrap();
    let current = store
        .view(root, vec![Block::Networks], false, false)
        .await
        .unwrap();
    assert_eq!(current.epochs["n"], config.epoch);
    submit(
        13,
        StoreEdit::NetworkPrepare {
            expected: proxy.clone(),
        },
    );
    let barrier = store.view(root, vec![], false, false).await.unwrap();
    assert_eq!(barrier.epochs, current.epochs);
    assert!(store.cancel(root, id(13)));
    assert_eq!(
        store.result(root, id(13)).await.unwrap().status,
        StoreStatus::Cancelled
    );
    assert!(store.cancel(root, id(12)));
    assert_eq!(
        store.result(root, id(12)).await.unwrap().status,
        StoreStatus::Cancelled
    );
    assert!(blocked.is_closed());
    assert_eq!(
        store.view(root, vec![], false, false).await.unwrap().epochs,
        current.epochs
    );
    // A rename does not advance the proxy revision.
    submit(
        14,
        StoreEdit::NetworkLogout {
            expected: proxy,
            preview: Some(br#"{"id":"n","name":"previous"}"#.to_vec().into()),
        },
    );
    tokio::select! {
        result = store.result(root, id(14)) => assert_eq!(result.unwrap().status, StoreStatus::Conflict),
        _ = host.recv() => panic!("cleaned a different record"),
    }
    assert_eq!(
        store.view(root, vec![], false, false).await.unwrap().epochs,
        current.epochs
    );
    finish(&store, root, &mut rx).await;
}

// A flow's caller holds the application's store lock until it returns, so a
// block that is still being reloaded must end the flow instead of holding it.
#[tokio::test(start_paused = true)]
async fn flows_end_instead_of_waiting_for_a_block_that_keeps_failing_to_reload() {
    tokio::time::timeout(Duration::from_secs(30), async {
        let (store, p, root) = (Storage::default(), port(), id(1));
        let (writes, mut rx) = mpsc::unbounded_channel();
        let (calls, mut host) = mpsc::unbounded_channel();
        assert_eq!(
            store.bind(&p, root, NetworkBackend(Fake(writes), calls)),
            Admission::Accepted
        );
        let proxy = RouteNetwork {
            id: "n".into(),
            revision: 1,
            config: RouteNetworkConfig::Proxy {
                proxy_type: "SOCKS5".into(),
                host: "proxy".into(),
                port: 1080,
            },
        };
        let submit =
            |serial, edit| assert_eq!(store.submit(root, id(serial), edit), Admission::Accepted);
        let status = async |serial| {
            tokio::time::timeout(Duration::from_secs(1), store.result(root, id(serial)))
                .await
                .unwrap_or_else(|_| panic!("operation {serial} did not return"))
                .unwrap()
                .status
        };

        // Another writer loses its receipt after a flow has been admitted.
        submit(
            2,
            StoreEdit::NetworkPrepare {
                expected: proxy.clone(),
            },
        );
        let (call, networks) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Networks,
                ..
            }
        ));
        submit(
            3,
            StoreEdit::HostTouch {
                id: "h".into(),
                at: 5,
            },
        );
        answer(networks, present(1, br#"[{"id":"n","name":"proxy"}]"#));
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Hosts,
                ..
            }
        ));
        answer(tx, present(1, br#"[{"id":"h","host":"example"}]"#));
        let (call, write) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Hosts,
                ..
            }
        ));
        drop(write);
        let (call, resolve) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Resolve {
                name: Block::Hosts,
                ..
            }
        ));
        answer(resolve, StoreReply::NotApplied);
        let (call, reload) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Hosts,
                ..
            }
        ));
        answer(reload, StoreReply::Unreadable);
        // The next reload attempt stays unanswered for the rest of the test.
        let (call, reload) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Hosts,
                ..
            }
        ));
        assert_eq!(status(3).await, StoreStatus::Unknown);
        assert_eq!(status(2).await, StoreStatus::Unknown);

        // New flows are refused before they cancel a login or read anything.
        submit(
            4,
            StoreEdit::NetworkDelete {
                expected: proxy.clone(),
            },
        );
        submit(5, StoreEdit::KeysMigrate { now: 10 });
        submit(6, StoreEdit::Maintain { now: 10 });
        for serial in [4, 5, 6] {
            assert_eq!(status(serial).await, StoreStatus::Busy);
        }
        assert!(host.try_recv().is_err());
        assert!(rx.try_recv().is_err());

        // Unrelated edits continue.
        let (view, ()) = tokio::join!(store.view(root, vec![Block::Keys], false, false), async {
            let (_, tx) = next(&mut rx).await;
            answer(tx, StoreReply::Missing { version: 1 });
        });
        assert!(view.is_some());
        submit(7, put_key());
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Keys,
                ..
            }
        ));
        answer(tx, StoreReply::Durable { version: 2 });
        assert_eq!(status(7).await, StoreStatus::Saved);

        // A successful reload restores admission.
        answer(reload, StoreReply::Missing { version: 2 });
        let ready = store.view(root, vec![Block::Hosts], true, false).await;
        assert_eq!(ready.unwrap().blocks[0].state, ReadState::Missing);
        submit(8, StoreEdit::NetworkPrepare { expected: proxy });
        assert_eq!(status(8).await, StoreStatus::Saved);
        assert!(host.try_recv().is_err());
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

// A fingerprint write with an unknown outcome keeps route writes out until
// it is resolved. A flow step is refused instead of parked behind it.
#[tokio::test(start_paused = true)]
async fn an_unresolved_fingerprint_write_refuses_flow_route_steps() {
    tokio::time::timeout(Duration::from_secs(30), async {
        let (store, p, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &p, root);
        let status = async |serial| {
            tokio::time::timeout(Duration::from_secs(1), store.result(root, id(serial)))
                .await
                .unwrap_or_else(|_| panic!("operation {serial} did not return"))
                .unwrap()
                .status
        };
        let hosts: &[u8] = br#"[{"id":"h","persistence":"TMUX"},{"id":"m","privateKeyPem":"inline","passphrase":" p "}]"#;
        let op = id(1 << 63);
        p.gates.register(
            op,
            Proof {
                target: Arc::new(moke_domain::EffectiveTarget {
                    host: moke_domain::RouteHost {
                        id: "h".into(),
                        endpoint: moke_domain::RouteEndpoint {
                            address: String::new(),
                            port: 22,
                            username: String::new(),
                        },
                        jump_id: String::new(),
                        network_id: String::new(),
                        auth: moke_domain::RouteAuth::Password,
                        telnet: false,
                        use_mosh: false,
                    },
                    jump: None,
                    network: None,
                }),
                fingerprint: "proof".into(),
                epoch: 0,
                jump: false,
                deadline: Duration::from_secs(150),
            },
        );
        let trust = StoreEdit::TrustSet {
            key: ":22".into(),
            expected: None,
            waiter: Some(op.serial),
        };
        assert_eq!(store.submit(root, id(2), trust), Admission::Accepted);
        for _ in 0..4 {
            let (call, tx) = next(&mut rx).await;
            let StoreCall::Read { name, .. } = call else {
                panic!("expected a read")
            };
            let bytes: &[u8] = match name {
                Block::Hosts => hosts,
                Block::Trust => b"{}",
                _ => b"[]",
            };
            answer(tx, present(1, bytes));
        }
        let (call, write) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Trust,
                waiter: Some(_),
                ..
            }
        ));
        drop(write);
        let (call, resolve) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Resolve {
                name: Block::Trust,
                ..
            }
        ));
        assert_eq!(status(2).await, StoreStatus::Unavailable);

        // Resolve stays unanswered. Adoption is refused before it writes keys.
        assert_eq!(
            store.submit(root, id(3), StoreEdit::KeysMigrate { now: 10 }),
            Admission::Accepted
        );
        assert_eq!(status(3).await, StoreStatus::Busy);
        assert!(rx.try_recv().is_err());

        // Once resolved, the same migration completes.
        answer(resolve, StoreReply::NotApplied);
        let (call, reload) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Trust,
                ..
            }
        ));
        answer(reload, present(1, b"{}"));
        assert_eq!(
            store.submit(root, id(4), StoreEdit::KeysMigrate { now: 11 }),
            Admission::Accepted
        );
        let (call, tx) = next(&mut rx).await;
        let StoreCall::Write {
            name: Block::Keys,
            bytes: Some(keys),
            ..
        } = call
        else {
            panic!("expected keys")
        };
        answer(tx, StoreReply::Durable { version: 2 });
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Keys,
                ..
            }
        ));
        answer(tx, present(2, keys.as_ref()));
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Hosts,
                ..
            }
        ));
        answer(tx, StoreReply::Durable { version: 2 });
        assert_eq!(status(4).await, StoreStatus::Saved);
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn deletion_forgets_only_the_last_secure_host_in_the_same_namespace() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let (store, p, root) = (Storage::default(), port(), id(1));
        let mut rx=start(&store,&p,root);
        for (serial,target) in [(2,"a"),(3,"b")]{
            assert_eq!(store.submit(root,id(serial),StoreEdit::HostDelete{id:target.into()}),Admission::Accepted);
            let mut removed=false;
            loop{
                tokio::select!{
                    result=store.result(root,id(serial))=>{
                        assert_eq!(result.unwrap().status,StoreStatus::Saved);
                        assert!(removed);
                        break
                    }
                    Some((call,tx))=rx.recv()=>{
                        match call {
                            StoreCall::Read{name:Block::Hosts,..}=>answer(tx,present(1,br#"[{"id":"a","host":"entry","networkId":"n"},{"id":"b","host":"entry","networkId":"n"},{"id":"c","host":"entry"}]"#)),
                            StoreCall::Read{name:Block::Trust,..}=>answer(tx,present(1,br#"{"n/entry:22":"one","entry:22":"two"}"#)),
                            StoreCall::Write{name:Block::Hosts,..}=>{removed=true;answer(tx,StoreReply::Durable{version:serial});}
                            StoreCall::Write{name:Block::Trust,waiter:None,bytes:Some(doc),..}=>{
                                assert!(removed);
                                assert_eq!(serial,3);
                                assert_eq!(doc.as_ref(),br#"{"entry:22":"two"}"#);
                                answer(tx,StoreReply::Durable{version:2});
                            }
                            _=>panic!()
                        }
                    }
                }
            }
        }
        let view=store.view(root,vec![Block::Trust],false,false).await.unwrap();
        assert_eq!(view.raw(Block::Trust),br#"{"entry:22":"two"}"#);
        finish(&store,root,&mut rx).await;
    }).await.unwrap()
}

/// Answers every request from `disk` until `work` is done, and names the blocks it was asked to
/// write. With `fail` no write reaches the disk.
async fn serve<T>(
    rx: &mut mpsc::UnboundedReceiver<Job>,
    disk: &mut std::collections::HashMap<Block, (u64, Vec<u8>)>,
    fail: bool,
    work: impl Future<Output = T>,
) -> (T, Vec<Block>) {
    tokio::pin!(work);
    let mut writes = Vec::new();
    loop {
        let (call, tx) = tokio::select! {
            biased;
            done = &mut work => return (done, writes),
            job = next(rx) => job,
        };
        answer(
            tx,
            match call {
                StoreCall::Read { name, .. } => match disk.get(&name) {
                    Some((version, raw)) => present(*version, raw),
                    None => StoreReply::Missing { version: 0 },
                },
                StoreCall::Write { name, .. } if fail => {
                    writes.push(name);
                    StoreReply::Io
                }
                StoreCall::Write {
                    name,
                    bytes,
                    expected,
                    ..
                } => {
                    writes.push(name);
                    let version = expected + 1;
                    disk.insert(name, (version, bytes.unwrap().as_ref().to_vec()));
                    StoreReply::Durable { version }
                }
                _ => panic!("unexpected request"),
            },
        );
    }
}

#[tokio::test(start_paused = true)]
async fn a_deleted_jump_host_is_not_replaced_by_a_direct_connection() {
    use moke_domain::{MissingReference, RouteDecision};
    use std::collections::HashMap;
    tokio::time::timeout(Duration::from_secs(20), async {
        // Every start: whether its writes fail, and how many it makes. Nothing but the hosts is
        // left on disk, as after the settings were damaged and reset.
        let current: &[(bool, usize)] = &[(false, 0)];
        let predating_refusal: &[(bool, usize)] = &[(true, 1), (false, 1), (false, 0)];
        for (field, starts) in [(r#","networkId":"""#, current), ("", predating_refusal)] {
            let raw =
                format!(r#"[{{"id":"h","hostProtocol":"TELNET","jumpHostId":"gone"{field}}}]"#);
            let mut disk = HashMap::from([(Block::Hosts, (1, raw.into_bytes()))]);
            for (serial, &(fail, expected)) in (1..).zip(starts) {
                let before = disk.clone();
                let (store, p, root) = (Storage::default(), port(), id(serial));
                let mut rx = start(&store, &p, root);
                let catalog = store.network_catalog(&p).unwrap();
                let (route, _) = serve(&mut rx, &mut disk, fail, catalog.route("h")).await;
                if field.is_empty() {
                    assert!(
                        matches!(route, RouteDecision::Ready { target } if target.jump.is_none())
                    );
                } else {
                    assert!(matches!(
                        route,
                        RouteDecision::Missing {
                            kind: MissingReference::JumpHost,
                            ..
                        }
                    ));
                }
                let edit = StoreEdit::Maintain { now: 1 };
                assert_eq!(store.submit(root, id(9), edit), Admission::Accepted);
                let (result, writes) =
                    serve(&mut rx, &mut disk, fail, store.result(root, id(9))).await;
                let status = if fail {
                    StoreStatus::Io
                } else {
                    StoreStatus::Saved
                };
                assert_eq!(result.unwrap().status, status);
                assert_eq!(writes, vec![Block::Hosts; expected]);
                if fail || expected == 0 {
                    assert!(disk == before);
                } else {
                    let row = parse(&disk[&Block::Hosts].1).unwrap();
                    assert_eq!(
                        (&row[0]["jumpHostId"], &row[0]["networkId"]),
                        (&json!(""), &json!(""))
                    );
                }
                finish(&store, root, &mut rx).await;
            }
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn an_import_goes_by_the_hosts_that_are_saved_by_then() {
    tokio::time::timeout(Duration::from_secs(30), import())
        .await
        .unwrap();
}

async fn import() {
    let (store, p, root) = (Storage::default(), port(), id(1));
    let (tx, mut rx) = mpsc::unbounded_channel::<Job>();
    assert_eq!(store.bind(&p, root, Fake(tx)), Admission::Accepted);
    let saved = Arc::new(std::sync::Mutex::new((0u64, b"[]".to_vec())));
    let disk = saved.clone();
    let full = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let refuse = full.clone();
    // Stores hosts like the device does, and has one key.
    let device = tokio::spawn(async move {
        while let Some((call, tx)) = rx.recv().await {
            let mut disk = disk.lock().unwrap();
            let reply = match call {
                StoreCall::Read { name, .. } => match name {
                    Block::Hosts => present(disk.0, &disk.1),
                    Block::Keys => present(1, br#"[{"id":"k","name":"k","privateKeyPem":"x"}]"#),
                    _ => StoreReply::Missing { version: 1 },
                },
                StoreCall::Write {
                    name: Block::Hosts,
                    expected,
                    bytes: Some(bytes),
                    ..
                } if refuse.load(std::sync::atomic::Ordering::SeqCst) => {
                    assert_eq!((expected, bytes.as_ref().is_empty()), (disk.0, false));
                    StoreReply::Io
                }
                StoreCall::Write {
                    name: Block::Hosts,
                    expected,
                    bytes: Some(bytes),
                    ..
                } => {
                    assert_eq!(expected, disk.0);
                    *disk = (disk.0 + 1, bytes.as_ref().to_vec());
                    StoreReply::Durable { version: disk.0 }
                }
                StoreCall::Seal { .. } => StoreReply::Sealed,
                _ => panic!("unexpected call"),
            };
            answer(tx, reply);
        }
    });
    let files = vec![SshConfigFile {
        name: "config".into(),
        content: b"Host a\n  HostName 10.0.0.1\n  IdentityFile ~/k\nHost b\n  ProxyJump a\n"
            .to_vec(),
    }];
    let look = async || -> SshConfigPreview {
        let files = files.clone();
        match store.preview_ssh_config(&p, root, files, "me".into()).await {
            SshConfigReply::Ready { preview } => preview,
            _ => panic!("no preview"),
        }
    };
    let request = |preview: &SshConfigPreview| StoreEdit::SshConfigImport {
        request: SshConfigImport {
            files: files.clone(),
            username: "me".into(),
            revision: preview.revision.clone(),
            choices: vec![SshConfigChoice {
                row: 1,
                action: SshConfigAction::Add,
            }],
            now: 9,
        },
    };
    let serial = std::cell::Cell::new(1);
    let run = async |edit| {
        serial.set(serial.get() + 1);
        assert_eq!(
            store.submit(root, id(serial.get()), edit),
            Admission::Accepted
        );
        store.result(root, id(serial.get())).await.unwrap()
    };
    let put = |host: &str| StoreEdit::HostPut {
        entry: host.as_bytes().to_vec().into(),
        editing: false,
        base: None,
    };

    let preview = look().await;
    assert_eq!(preview.groups[0].rows[0].status, SshConfigStatus::New);
    // With another host in the meantime, the list has to be looked at once more.
    let other = put(r#"{"id":"o","host":"10.0.0.9"}"#);
    assert_eq!(run(other).await.status, StoreStatus::Saved);
    assert_eq!(run(request(&preview)).await.status, StoreStatus::Conflict);
    let preview = look().await;
    // The host and the jump host it brings are one write: both are saved, or nothing is.
    let before = saved.lock().unwrap().clone();
    full.store(true, std::sync::atomic::Ordering::SeqCst);
    let failed = run(request(&preview)).await;
    assert_eq!(failed.status, StoreStatus::Io);
    assert!(failed.imported.is_none());
    assert_eq!(*saved.lock().unwrap(), before);
    full.store(false, std::sync::atomic::Ordering::SeqCst);
    let done = run(request(&preview)).await;
    assert_eq!(done.status, StoreStatus::Saved);
    assert_eq!(saved.lock().unwrap().0, before.0 + 1);
    let done = done.imported.unwrap();
    let added = done.keys[0].hosts.clone();
    assert_eq!((done.added.len(), &done.added[..1]), (2, &added[..]));
    let hosts = || parse(&saved.lock().unwrap().1).unwrap();
    assert_eq!(hosts()[0]["id"], "o");
    assert_eq!(hosts()[1]["id"], json!(added[0]));
    assert_eq!(hosts()[2]["jumpHostId"], json!(added[0]));
    assert_eq!(hosts()[1]["sshConfig"]["importedAt"], 9);
    // The same list once more would add it twice.
    let before = hosts();
    assert_eq!(run(request(&preview)).await.status, StoreStatus::Conflict);
    assert_eq!(hosts(), before);
    assert_eq!(
        look().await.groups[0].rows[0].status,
        SshConfigStatus::Imported
    );

    // The editor sends a host without what the import has noted on it.
    let edited = StoreEdit::HostPut {
        entry: format!(
            r#"{{"id":"{}","label":"mine","host":"10.0.0.1","authType":"KEY"}}"#,
            added[0]
        )
        .into_bytes()
        .into(),
        editing: true,
        base: None,
    };
    assert_eq!(run(edited).await.status, StoreStatus::Saved);
    assert_eq!(hosts()[1]["label"], "mine");
    assert_eq!(hosts()[1]["sshConfig"], before[1]["sshConfig"]);
    let use_key = |key: &str| StoreEdit::HostKeyUse {
        ids: added.clone(),
        key_id: key.into(),
    };
    assert_eq!(run(use_key("gone")).await.status, StoreStatus::Missing);
    assert_eq!(run(use_key("k")).await.status, StoreStatus::Saved);
    assert_eq!(hosts()[1]["keyId"], "k");
    // A copy is a host of its own.
    let copy = StoreEdit::HostDuplicate {
        source: added[0].clone(),
        id: "copy".into(),
        suffix: "2".into(),
    };
    assert_eq!(run(copy).await.status, StoreStatus::Saved);
    assert!(hosts()[3].get("sshConfig").is_none());
    assert!(store.finish(root).await);
    device.abort();
}
