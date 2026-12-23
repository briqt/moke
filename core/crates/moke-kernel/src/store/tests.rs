// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    control::{Admission, OperationId},
    port::{Port, SystemClock},
};
use std::{sync::Arc, time::Duration};
use tokio::{
    runtime::Handle,
    sync::{mpsc, oneshot},
};

type Job = (StoreCall, oneshot::Sender<Result<StoreReply, StoreStatus>>);
struct Fake(mpsc::UnboundedSender<Job>);
impl host::Blobs for Fake {
    async fn retire(&self, _: crate::network::Config, _: bool) -> NetworkCleanupResult {
        panic!("unexpected cleanup")
    }
    async fn network(
        &self,
        _: crate::platform::HostRequest,
    ) -> Result<crate::platform::HostAnswer, StoreStatus> {
        panic!("unexpected network request")
    }
    async fn revoked(&self, _: String, _: u64) {}
    async fn request(&self, call: StoreCall) -> Result<StoreReply, StoreStatus> {
        let (tx, rx) = oneshot::channel();
        self.0.send((call, tx)).unwrap();
        rx.await.unwrap_or(Err(StoreStatus::Unknown))
    }
}
pub(super) fn id(serial: u64) -> OperationId {
    OperationId {
        instance: 7,
        serial,
    }
}
pub(super) fn port() -> Port {
    let mut port = Port::start(
        &Handle::current(),
        7,
        Arc::new(SystemClock(tokio::time::Instant::now())),
    );
    port.network = crate::network::Network::with_scope(crate::network::scope::GoScope::new());
    port
}
fn put_key() -> StoreEdit {
    StoreEdit::KeyPut {
        entry: br#"{"id":"k","name":"key","privateKeyPem":"material"}"#
            .to_vec()
            .into(),
        editing: false,
        base: None,
    }
}
fn put_host() -> StoreEdit {
    StoreEdit::HostPut {
        entry: br#"{"id":"a"}"#.to_vec().into(),
        editing: false,
        base: None,
    }
}
async fn commit_document(
    store: &Storage,
    root: OperationId,
    view: &StoreView,
    doc: super::flows::Document,
) -> StoreStatus {
    let step = super::flows::Step::new(
        view,
        None,
        Some(doc.into()),
        tokio::sync::watch::channel(false).1,
    );
    store.step(root, step).await.status
}
fn start(store: &Storage, port: &Port, root: OperationId) -> mpsc::UnboundedReceiver<Job> {
    let (tx, rx) = mpsc::unbounded_channel();
    assert_eq!(store.bind(port, root, Fake(tx)), Admission::Accepted);
    rx
}
async fn next(rx: &mut mpsc::UnboundedReceiver<Job>) -> Job {
    tokio::time::timeout(Duration::from_secs(4), rx.recv())
        .await
        .unwrap()
        .unwrap()
}
fn answer(tx: oneshot::Sender<Result<StoreReply, StoreStatus>>, reply: StoreReply) {
    assert!(tx.send(Ok(reply)).is_ok())
}
async fn finish(store: &Storage, root: OperationId, rx: &mut mpsc::UnboundedReceiver<Job>) {
    let (ok, ()) = tokio::join!(store.finish(root), async {
        let (call, tx) = next(rx).await;
        assert!(matches!(call,StoreCall::Seal{round} if round==root.serial));
        answer(tx, StoreReply::Sealed);
    });
    assert!(ok);
}

#[tokio::test(start_paused = true)]
async fn unknown_write_blocks_dependent_reads_until_resolution_and_reload() {
    tokio::time::timeout(Duration::from_secs(15), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let name = Block::Hosts;
        let (view, ()) = tokio::join!(store.view(root, vec![name], false, false), async {
            let (_, tx) = next(&mut rx).await;
            answer(tx, StoreReply::Missing { version: 40 })
        });
        let original = view.unwrap();
        assert_eq!(store.submit(root, id(2), put_host()), Admission::Accepted);
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                expected: 40,
                commit: 1,
                ..
            }
        ));
        assert_eq!(store.submit(root, id(3), put_host()), Admission::Accepted);
        assert!(rx.try_recv().is_err());
        drop(tx);
        let (call, resolve) = next(&mut rx).await;
        assert!(matches!(call, StoreCall::Resolve { commit: 1, .. }));
        for n in [2, 3] {
            assert_eq!(
                store.result(root, id(n)).await.unwrap().status,
                StoreStatus::Unknown
            );
        }
        let pending = store.view(root, vec![name], false, true).await.unwrap();
        assert_eq!(pending.blocks[0].state, ReadState::Pending);
        assert!(pending.blocks[0].bytes.is_none());
        assert_eq!(
            store.submit(
                root,
                id(4),
                StoreEdit::EpochAdvance {
                    network: "n".into()
                }
            ),
            Admission::Accepted
        );
        assert_eq!(store.result(root, id(4)).await.unwrap().epoch, Some(1));
        answer(resolve, StoreReply::Durable { version: 41 });
        let (_, failed) = next(&mut rx).await;
        answer(failed, StoreReply::Io);
        let (view, ()) = tokio::join!(store.view(root, vec![name], true, false), async {
            let (call, tx) = next(&mut rx).await;
            assert!(matches!(call, StoreCall::Read { .. }));
            answer(
                tx,
                StoreReply::Present {
                    version: 41,
                    bytes: b"[]".to_vec().into(),
                },
            );
        });
        assert_eq!(view.unwrap().blocks[0].state, ReadState::Values);
        let change = original
            .document(name, br#"[{"id":"stale"}]"#.to_vec())
            .unwrap();
        assert_eq!(
            commit_document(&store, root, &original, change).await,
            StoreStatus::Conflict
        );
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn roots_drain_before_rebinding_and_receipts_are_bounded() {
    tokio::time::timeout(Duration::from_secs(90), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let advance = || StoreEdit::EpochAdvance {
            network: "n".into(),
        };
        for n in 2..66 {
            assert_eq!(store.submit(root, id(n), advance()), Admission::Accepted);
        }
        assert_eq!(store.submit(root, id(2), advance()), Admission::Duplicate);
        assert_eq!(store.submit(root, id(66), advance()), Admission::Busy);
        assert_eq!(store.result(root, id(65)).await.unwrap().epoch, Some(64));
        tokio::time::advance(Duration::from_secs(61)).await;
        tokio::task::yield_now().await;
        assert!(store.result(root, id(2)).await.is_none());
        let name = Block::Keys;
        let (view, ()) = tokio::join!(store.view(root, vec![name], false, false), async {
            let (_, tx) = next(&mut rx).await;
            answer(tx, StoreReply::Missing { version: 40 })
        });
        assert!(view.is_some());
        assert_eq!(store.submit(root, id(66), put_key()), Admission::Accepted);
        let (_, tx) = next(&mut rx).await;
        store.retire(root, id(66));
        let end = store.finish(root);
        tokio::pin!(end);
        tokio::select! { biased; _=&mut end=>panic!("early finish"),_=tokio::task::yield_now()=>{} }
        assert_eq!(store.submit(root, id(67), advance()), Admission::Retired);
        assert_eq!(store.open(&port, id(68)), Admission::Busy);
        answer(tx, StoreReply::Durable { version: 41 });
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(call, StoreCall::Seal { round: 1 }));
        answer(tx, StoreReply::Sealed);
        assert!(end.await);
        assert!(store.finish(root).await);
        assert!(!store.finish(id(69)).await);
        let mut rx = start(&store, &port, id(70));
        assert!(!store.finish(root).await);
        assert_eq!(store.submit(root, id(71), advance()), Admission::Retired);
        assert!(
            store
                .view(id(70), vec![], false, false)
                .await
                .unwrap()
                .epochs
                .is_empty()
        );
        finish(&store, id(70), &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn unreadable_and_failed_edits_cannot_publish_a_replacement() {
    tokio::time::timeout(Duration::from_secs(15), async {
        let (store, port, root) = (Storage::default(), port(), id(5));
        let mut rx = start(&store, &port, root);
        let name = Block::Keys;
        assert_eq!(store.submit(root, id(6), put_key()), Admission::Accepted);
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::Unreadable);
        assert_eq!(
            store.result(root, id(6)).await.unwrap().status,
            StoreStatus::Unreadable
        );
        for (n, expected) in [
            (7, StoreStatus::Conflict),
            (8, StoreStatus::Encryption),
            (9, StoreStatus::Busy),
        ] {
            let (view, ()) = tokio::join!(store.view(root, vec![name], false, true), async {
                let (call, tx) = next(&mut rx).await;
                assert!(matches!(call, StoreCall::Read { .. }));
                answer(tx, StoreReply::Missing { version: 10 })
            });
            let view = view.unwrap();
            let change = view
                .document(
                    name,
                    br#"[{"id":"k","name":"key","privateKeyPem":"material"}]"#.to_vec(),
                )
                .unwrap();
            let (outcome, ()) = tokio::join!(commit_document(&store, root, &view, change), async {
                let (_, tx) = next(&mut rx).await;
                match n {
                    7 => answer(tx, StoreReply::Conflict),
                    8 => answer(tx, StoreReply::SealFailed),
                    _ => assert!(tx.send(Err(StoreStatus::Busy)).is_ok()),
                }
            });
            assert_eq!(outcome, expected);
        }
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn frozen_records_match_the_old_reader_and_retain_extensions() {
    use moke_domain::store::{Value, parse};
    let p = port();
    let samples = include_bytes!("../../../../../app/src/test/resources/storage/records.json");
    for row in parse(samples).unwrap().as_array().unwrap() {
        let name = match row["kind"].as_str().unwrap() {
            "hosts" => Block::Hosts,
            "networks" => Block::Networks,
            _ => Block::Keys,
        };
        let result = edit::canonical(name, row["raw"].as_str().unwrap().as_bytes(), &p);
        let expected = row["expected"].as_str().unwrap();
        if expected == "unreadable" {
            assert!(result.is_err());
            continue;
        }
        let mut actual = parse(&result.unwrap()).unwrap();
        if let Some(Value::Object(map)) = actual.get_mut(0)
            && row["raw"].as_str().unwrap().contains("extra")
        {
            assert_eq!(map.remove("extra").unwrap()["n"], 7);
        }
        assert_eq!(actual, parse(expected.as_bytes()).unwrap());
    }
    let bytes = edit::canonical(Block::Hosts, br#"[{},{}]"#, &p).unwrap();
    let v = parse(&bytes).unwrap();
    assert_ne!(v[0]["id"], v[1]["id"]);
    assert_eq!(edit::canonical(Block::Hosts, &bytes, &p).unwrap(), bytes);
}

fn record(cache: &mut exec::Cache, name: Block, raw: &[u8]) {
    cache.blocks.insert(
        name,
        BlockView {
            name,
            revision: 1,
            state: ReadState::Values,
            bytes: Some(raw.to_vec().into()),
        },
    );
    cache.physical.insert(name, 42);
}
pub(super) fn route_cache() -> (exec::Cache, moke_domain::RouteHost) {
    let mut c = exec::Cache::default();
    record(
        &mut c,
        Block::Hosts,
        br#"[{"id":"h","persistence":"TMUX"}]"#,
    );
    record(&mut c, Block::Keys, b"[]");
    record(&mut c, Block::Networks, b"[]");
    record(&mut c, Block::Trust, b"{}");
    let h = moke_domain::RouteHost {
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
    };
    (c, h)
}

#[tokio::test(start_paused = true)]
async fn fingerprint_proof_is_bound_to_the_hop_epoch_and_absolute_deadline() {
    let p = port();
    let (c, h) = route_cache();
    let register = |epoch, deadline| {
        p.gates.register(
            id(3),
            Proof {
                target: Arc::new(moke_domain::EffectiveTarget {
                    host: h.clone(),
                    jump: None,
                    network: None,
                }),
                fingerprint: "proof".into(),
                epoch,
                jump: false,
                deadline,
            },
        )
    };
    let cmd = StoreEdit::TrustSet {
        key: ":22".into(),
        expected: None,
        waiter: Some(3),
    };
    for (epoch, deadline, cancel) in [(0, 0, false), (1, 1, false), (0, 1, true)] {
        register(epoch, Duration::from_secs(deadline));
        if cancel {
            p.gates.close(id(3));
        }
        assert_eq!(
            cmd.evaluate(&c, &p).err().unwrap().status,
            StoreStatus::Cancelled
        );
    }
    register(0, Duration::from_secs(2));
    assert_eq!(cmd.evaluate(&c, &p).ok().unwrap().waiter, Some(3));
    assert!(cmd.evaluate(&c, &p).is_err());
}

#[tokio::test(start_paused = true)]
async fn remember_checks_the_hub_once_at_the_current_epoch() {
    for session in ["second", "first"] {
        check_remember(session).await;
    }
}

async fn check_remember(session: &str) {
    use moke_domain::{tmux_machine::*, *};
    let p = port();
    let (c, h) = route_cache();
    let hub = tokio::time::timeout(Duration::from_secs(3), p.tmux_start())
        .await
        .unwrap()
        .unwrap();
    let raw = include_str!("../../../moke-domain/tests/fixtures/tmux-traces/07-choice.jsonl");
    let seed = serde_json::from_str::<serde_json::Value>(raw.lines().next().unwrap()).unwrap();
    let mut hub = hub.lock().unwrap();
    let ticket = hub
        .dispatch(TmuxInput::Issue {
            host_id: h.id.clone(),
        })
        .ticket
        .unwrap();
    let scope = TmuxScope {
        connection_id: "a".into(),
        network_epoch: 0,
        target_stamp: tmux_target_stamp(&h, None, None),
    };
    let reg = TmuxRegistration {
        scope: scope.clone(),
        host_id: h.id.clone(),
        network_id: None,
        intent: TmuxIntent::None,
        ready: Some(TmuxReady {
            nonce: Some("a".repeat(32)),
            require_owner: true,
            capability: Some(TmuxCapability::Supported),
        }),
        ticket,
        persistent: true,
        uses_mosh: false,
        ssh_fallback: false,
    };
    assert!(
        hub.register_seeded(reg, seed["recorded"]["seed"].as_str().unwrap(), "seed")
            .accepted
    );
    let step = hub
        .dispatch(TmuxInput::Request {
            scope,
            action: TmuxAction::Track { enabled: false },
        })
        .effects
        .into_iter()
        .find_map(|e| match e {
            TmuxEffect::RememberPrepare { evidence } => Some(evidence.step),
            _ => None,
        })
        .unwrap();
    drop(hub);
    let edit = StoreEdit::TmuxRemember {
        step,
        captured: h,
        persistent: true,
        session: session.into(),
    };
    if session == "second" {
        assert_eq!(
            edit.evaluate(&c, &p).err().unwrap().status,
            StoreStatus::Conflict
        );
        return;
    }
    let change = edit.evaluate(&c, &p).ok().unwrap();
    let saved = moke_domain::store::parse(change.bytes.unwrap().as_ref()).unwrap();
    assert_eq!(saved[0]["tmuxSessionName"], "first");
    assert_eq!(
        edit.evaluate(&c, &p).err().unwrap().status,
        StoreStatus::Conflict
    );
}

#[tokio::test(start_paused = true)]
async fn trust_retains_route_order_until_the_old_write_is_excluded() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let (c, h) = route_cache();
        let op = id(1 << 63);
        let trust = || StoreEdit::TrustSet {
            key: ":22".into(),
            expected: None,
            waiter: Some(op.serial),
        };
        let register = || {
            port.gates.register(
                op,
                Proof {
                    target: Arc::new(moke_domain::EffectiveTarget {
                        host: h.clone(),
                        jump: None,
                        network: None,
                    }),
                    fingerprint: "proof".into(),
                    epoch: 0,
                    jump: false,
                    deadline: Duration::from_secs(150),
                },
            )
        };
        register();
        assert_eq!(store.submit(root, id(2), trust()), Admission::Accepted);
        for _ in 0..4 {
            let (call, tx) = next(&mut rx).await;
            let StoreCall::Read { name, .. } = call else {
                panic!()
            };
            if name == Block::Trust {
                port.gates.close(op);
            }
            answer(
                tx,
                StoreReply::Present {
                    version: 1,
                    bytes: c.blocks[&name].bytes.clone().unwrap(),
                },
            );
        }
        assert_eq!(
            store.result(root, id(2)).await.unwrap().status,
            StoreStatus::Cancelled
        );
        register();
        assert_eq!(store.submit(root, id(3), trust()), Admission::Accepted);
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(call,StoreCall::Write{waiter:Some(serial),..} if serial==op.serial));
        drop(tx);
        let (_, resolve) = next(&mut rx).await;
        assert_eq!(
            store.result(root, id(3)).await.unwrap().status,
            StoreStatus::Unavailable
        );
        let advance = || StoreEdit::EpochAdvance {
            network: "network".into(),
        };
        for (n, cmd, status) in [
            (4, advance(), StoreStatus::Busy),
            (
                5,
                StoreEdit::NetworkAdvance { id: "n".into() },
                StoreStatus::Busy,
            ),
            (6, trust(), StoreStatus::Unavailable),
        ] {
            assert_eq!(store.submit(root, id(n), cmd), Admission::Accepted);
            assert_eq!(store.result(root, id(n)).await.unwrap().status, status);
        }
        answer(resolve, StoreReply::NotApplied);
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::Io);
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Read {
                name: Block::Trust,
                ..
            }
        ));
        assert_eq!(store.submit(root, id(7), advance()), Admission::Accepted);
        assert_eq!(store.result(root, id(7)).await.unwrap().epoch, Some(1));
        let pending = store
            .view(root, vec![Block::Trust], false, false)
            .await
            .unwrap();
        assert_eq!(pending.blocks[0].state, ReadState::Pending);
        assert_eq!(store.submit(root, id(8), trust()), Admission::Accepted);
        assert_eq!(
            store.result(root, id(8)).await.unwrap().status,
            StoreStatus::Unavailable
        );
        answer(tx, StoreReply::Missing { version: 1 });
        store
            .view(root, vec![Block::Trust], true, false)
            .await
            .unwrap();
        register();
        assert_eq!(store.submit(root, id(9), trust()), Admission::Accepted);
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::Io);
        assert_eq!(
            store.result(root, id(9)).await.unwrap().status,
            StoreStatus::Unavailable
        );
        register();
        assert_eq!(store.submit(root, id(10), trust()), Admission::Accepted);
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::Missing { version: 1 });
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::TrustRolledBack);
        assert_eq!(
            store.result(root, id(10)).await.unwrap().status,
            StoreStatus::NotSaved
        );
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn refreshing_unchanged_records_keeps_their_revision_and_generated_identity() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        for name in [Block::Hosts, Block::Networks] {
            let mut previous: Option<BlockView> = None;
            for version in [4, 4, 5] {
                let (view, ()) = tokio::join!(store.view(root, vec![name], false, true), async {
                    let (call, tx) = next(&mut rx).await;
                    assert!(matches!(call, StoreCall::Read { .. }));
                    answer(
                        tx,
                        StoreReply::Present {
                            version,
                            bytes: b"[{}]".to_vec().into(),
                        },
                    );
                });
                let row = view.unwrap().blocks.pop().unwrap();
                if let Some(old) = previous {
                    if version == 4 {
                        assert_eq!(old.revision, row.revision);
                        assert_eq!(
                            old.bytes.unwrap().as_ref(),
                            row.bytes.as_ref().unwrap().as_ref()
                        );
                    } else {
                        assert!(row.revision > old.revision);
                    }
                }
                previous = Some(row);
            }
        }
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn route_lineage_advances_before_write_and_survives_a_lost_receipt() {
    use std::sync::atomic::Ordering;
    tokio::time::timeout(Duration::from_secs(12), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let name = Block::Hosts;
        let old = br#"[{"id":"a","host":"old"}]"#;
        let (view, ()) = tokio::join!(store.view(root, vec![name], false, false), async {
            let (_, tx) = next(&mut rx).await;
            answer(
                tx,
                StoreReply::Present {
                    version: 1,
                    bytes: old.to_vec().into(),
                },
            )
        });
        let initial = view.unwrap();
        let edit = StoreEdit::HostPut {
            entry: br#"{"id":"a","host":"new"}"#.to_vec().into(),
            editing: true,
            base: None,
        };
        assert_eq!(store.submit(root, id(2), edit), Admission::Accepted);
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                name: Block::Hosts,
                ..
            }
        ));
        let writing = port.lineage.load(Ordering::SeqCst);
        assert!(writing > initial.lineage);
        answer(tx, StoreReply::Durable { version: 2 });
        assert_eq!(
            store.result(root, id(2)).await.unwrap().status,
            StoreStatus::Saved
        );
        assert_eq!(
            store
                .view(root, vec![], false, false)
                .await
                .unwrap()
                .lineage,
            writing
        );
        for (n, edit) in [
            (3, StoreEdit::SyncClear),
            (
                4,
                StoreEdit::LayoutMerge {
                    incoming: vec!["g".into()],
                },
            ),
            (
                5,
                StoreEdit::TrustSet {
                    key: "a".into(),
                    expected: Some("x".into()),
                    waiter: None,
                },
            ),
        ] {
            assert_eq!(store.submit(root, id(n), edit), Admission::Accepted);
            let (read, tx) = next(&mut rx).await;
            answer(
                tx,
                if matches!(
                    read,
                    StoreCall::Read {
                        name: Block::Trust,
                        ..
                    }
                ) {
                    StoreReply::Present {
                        version: 1,
                        bytes: br#"{"a":"x"}"#.to_vec().into(),
                    }
                } else {
                    StoreReply::Missing { version: 1 }
                },
            );
            let (_, tx) = next(&mut rx).await;
            answer(tx, StoreReply::Durable { version: 2 });
            assert_eq!(
                store.result(root, id(n)).await.unwrap().status,
                StoreStatus::Saved
            );
            assert_eq!(port.lineage.load(Ordering::SeqCst), writing);
        }
        assert_eq!(
            store.submit(
                root,
                id(6),
                StoreEdit::EpochAdvance {
                    network: "n".into()
                }
            ),
            Admission::Accepted
        );
        assert_eq!(store.result(root, id(6)).await.unwrap().epoch, Some(1));
        let epoch = port.lineage.load(Ordering::SeqCst);
        assert!(epoch > writing);
        assert_eq!(
            store.submit(
                root,
                id(7),
                StoreEdit::HostTouch {
                    id: "a".into(),
                    at: 42
                }
            ),
            Admission::Accepted
        );
        let (_, tx) = next(&mut rx).await;
        drop(tx);
        let (_, resolve) = next(&mut rx).await;
        let pending = store.view(root, vec![name], false, false).await.unwrap();
        assert_eq!(pending.blocks[0].state, ReadState::Pending);
        assert!(pending.lineage > epoch);
        let waiting = store.view(root, vec![name], true, false);
        tokio::pin!(waiting);
        tokio::select! {
            biased;
            _ = &mut waiting => panic!("view escaped the pending write"),
            _ = tokio::task::yield_now() => {}
        }
        answer(resolve, StoreReply::NotApplied);
        let (_, reload) = next(&mut rx).await;
        answer(
            reload,
            StoreReply::Present {
                version: 2,
                bytes: br#"[{"id":"a","host":"new"}]"#.to_vec().into(),
            },
        );
        let block = &waiting.await.unwrap().blocks[0];
        let value: serde_json::Value =
            serde_json::from_slice(block.bytes.as_ref().unwrap().as_ref()).unwrap();
        assert_eq!(value[0]["host"], "new");
        assert_eq!(value[0]["lastConnectedAt"], 0);
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

mod flows;

#[tokio::test(start_paused = true)]
async fn only_a_prewrite_conflict_preserves_the_verification() {
    tokio::time::timeout(Duration::from_secs(30), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let (cache, host) = route_cache();
        for (index, outcome) in ["cancel", "expire", "physical conflict", "save"]
            .into_iter()
            .enumerate()
        {
            let n = 2 + 3 * index as u64;
            let op = id((1 << 63) + n);
            port.gates.register(
                op,
                Proof {
                    target: Arc::new(moke_domain::EffectiveTarget {
                        host: host.clone(),
                        jump: None,
                        network: None,
                    }),
                    fingerprint: "current".into(),
                    epoch: 0,
                    jump: false,
                    deadline: port.clock.sample().elapsed + Duration::from_secs(2),
                },
            );
            let submit = |serial, expected| {
                assert_eq!(
                    store.submit(
                        root,
                        id(serial),
                        StoreEdit::TrustSet {
                            key: ":22".into(),
                            expected,
                            waiter: Some(op.serial),
                        }
                    ),
                    Admission::Accepted
                )
            };
            // The old value was cleared between the read and the migration.
            submit(n, Some("legacy".into()));
            for _ in 0..if index == 0 { 4 } else { 0 } {
                let (call, tx) = next(&mut rx).await;
                let StoreCall::Read { name, .. } = call else {
                    panic!()
                };
                answer(
                    tx,
                    StoreReply::Present {
                        version: 1,
                        bytes: cache.blocks[&name].bytes.clone().unwrap(),
                    },
                );
            }
            assert_eq!(
                store.result(root, id(n)).await.unwrap().status,
                StoreStatus::Conflict
            );
            assert!(port.gates.inspect(op).is_some());
            match outcome {
                "cancel" => port.gates.close(op),
                "expire" => tokio::time::advance(Duration::from_secs(2)).await,
                _ => {}
            }
            submit(n + 1, None);
            let expected = match outcome {
                "cancel" | "expire" => StoreStatus::Cancelled,
                _ => {
                    let (call, tx) = next(&mut rx).await;
                    assert!(matches!(call,StoreCall::Write{waiter:Some(v),..} if v==op.serial));
                    if outcome == "save" {
                        answer(tx, StoreReply::Durable { version: 2 });
                        StoreStatus::Saved
                    } else {
                        answer(tx, StoreReply::Conflict);
                        StoreStatus::Unavailable
                    }
                }
            };
            assert_eq!(
                store.result(root, id(n + 1)).await.unwrap().status,
                expected
            );
            submit(n + 2, None);
            if outcome == "physical conflict" {
                let (call, tx) = next(&mut rx).await;
                assert!(matches!(
                    call,
                    StoreCall::Read {
                        name: Block::Trust,
                        ..
                    }
                ));
                answer(tx, StoreReply::Missing { version: 2 });
            }
            assert_eq!(
                store.result(root, id(n + 2)).await.unwrap().status,
                StoreStatus::Cancelled
            );
            assert!(rx.try_recv().is_err());
        }
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn checkpoint_receipt_loss_fences_only_that_block_and_stop_waits_for_seal() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let blocks = store.transfer_blocks().unwrap();
        let name = Block::Transfers;
        assert!(store.view(root, vec![name], false, false).await.is_none());
        let save = || TransferBlock::Write {
            seq: 3,
            bytes: b"[]".to_vec().into(),
        };
        let (result, ()) = tokio::join!(blocks.request(7, save()), async {
            let (call, tx) = next(&mut rx).await;
            assert!(matches!(
                call,
                StoreCall::Transfers {
                    round: 1,
                    run: 7,
                    commit: 1,
                    ..
                }
            ));
            drop(tx);
        });
        assert!(matches!(result, Err(StoreStatus::Unknown)));
        let (resolve, tx) = next(&mut rx).await;
        assert!(matches!(
            resolve,
            StoreCall::Resolve {
                name: Block::Transfers,
                commit: 1,
                ..
            }
        ));
        assert!(matches!(
            blocks.request(7, save()).await,
            Err(StoreStatus::Unknown)
        ));
        assert!(store.view(root, vec![], false, false).await.is_some());
        let seal = blocks.seal(7);
        tokio::pin!(seal);
        let (call, reply) = tokio::select! {
            _=&mut seal=>panic!("early seal"),
            job=next(&mut rx)=>job,
        };
        assert!(matches!(
            call,
            StoreCall::Transfers {
                run: 7,
                op: TransferBlock::Seal,
                ..
            }
        ));
        answer(tx, StoreReply::Durable { version: 1 });
        tokio::select! {
            biased;
            _=&mut seal=>panic!("physical seal missing"),
            _=std::future::ready(())=>{}
        }
        answer(reply, StoreReply::Sealed);
        seal.await;
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn a_waiting_view_reads_again_only_what_was_unreadable_before_it() {
    tokio::time::timeout(Duration::from_secs(15), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut host = start(&store, &port, root);
        let names = [Block::Hosts, Block::Networks, Block::Keys];
        // Each call must read exactly these blocks from the host, in order.
        let mut view = async |wait: bool, reads: Vec<(Block, StoreReply)>| {
            let (view, ()) = tokio::join!(store.view(root, names.to_vec(), wait, false), async {
                for (expected, reply) in reads {
                    let (call, tx) = next(&mut host).await;
                    assert!(matches!(call, StoreCall::Read { name, .. } if name == expected));
                    answer(tx, reply);
                }
            });
            assert!(host.try_recv().is_err());
            let view = view.unwrap();
            (names.map(|name| view.block(name).state), view.lineage)
        };
        let hosts = || StoreReply::Present {
            version: 4,
            bytes: br#"[{"id":"h"}]"#.to_vec().into(),
        };
        let missing = || StoreReply::Missing { version: 1 };
        use ReadState::*;
        let first = vec![
            (Block::Hosts, StoreReply::Unreadable),
            (Block::Networks, missing()),
            (Block::Keys, missing()),
        ];
        let (states, lineage) = view(true, first).await;
        assert_eq!(states, [Unreadable, Missing, Missing]);
        // An immediate view keeps the cached answer. A waiting one asks again,
        // which by itself does not move the route.
        assert_eq!(view(false, vec![]).await, (states, lineage));
        let again = vec![(Block::Hosts, StoreReply::Unreadable)];
        assert_eq!(view(true, again).await, (states, lineage));
        let (states, recovered) = view(true, vec![(Block::Hosts, hosts())]).await;
        assert_eq!(states, [Values, Missing, Missing]);
        assert!(recovered > lineage);
        for wait in [true, false] {
            assert_eq!(view(wait, vec![]).await, (states, recovered));
        }
        finish(&store, root, &mut host).await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn a_full_store_cannot_prove_that_a_network_disappeared() {
    use crate::network::{Bind, fake::FakeBridge};
    use moke_domain::network::codes::NetCode;
    tokio::time::timeout(Duration::from_secs(15), async {
        let (store, p, root) = (Storage::default(), port(), id(1));
        let mut host = start(&store, &p, root);
        let net = &p.network;
        assert_eq!(
            net.open(Bind {
                root: id(9),
                bridge: Arc::new(FakeBridge::new()),
                catalog: store.network_catalog(&p).unwrap(),
                clock: p.clock.clone(),
                lineage: p.lineage.clone(),
                handle: p.handle.clone(),
                model: String::new(),
                instance: 7
            }),
            Admission::Accepted
        );
        let mut first = Box::pin(store.view(root, vec![Block::Networks], false, false));
        let (_, reply) = tokio::select! {
            _=&mut first=>panic!(),
            call=next(&mut host)=>call,
        };
        let mut waiting = Vec::new();
        for _ in 0..64 {
            let mut view = Box::pin(store.view(root, vec![Block::Networks], true, false));
            tokio::select! {biased; _=&mut view=>panic!(), _=std::future::ready(())=>{}}
            waiting.push(view);
        }
        assert_eq!(net.devices("n").await.unwrap_err(), NetCode::Busy);
        answer(reply, StoreReply::Unreadable);
        first.await.unwrap();
        // The views that queued behind the failed read share a single new one.
        answer(next(&mut host).await.1, StoreReply::Unreadable);
        for view in waiting {
            view.await.unwrap();
        }
        assert!(host.try_recv().is_err());
        let (devices, ()) = tokio::join!(net.devices("n"), async {
            answer(next(&mut host).await.1, StoreReply::Unreadable);
        });
        assert_eq!(devices.unwrap_err(), NetCode::Internal);
        finish(&store, root, &mut host).await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn only_a_decoded_array_says_which_networks_are_stored() {
    use crate::network::NetworkList;
    tokio::time::timeout(Duration::from_secs(10), async {
        let (store, p, root) = (Storage::default(), port(), id(1));
        let mut host = start(&store, &p, root);
        let catalog = store.network_catalog(&p).unwrap();
        // Identities this list does not name are removed from the device.
        let list = |raw: &str| (Some(raw.as_bytes().to_vec()), "");
        let unknown = ["", " \n\t", "null", "{}", "[1]"].map(list);
        let known = [
            (None, "missing"),
            (Some(b"[]".to_vec()), "[]"),
            (
                Some(br#"[{"id":"n","kind":"TAILSCALE"},{"id":"p"}]"#.to_vec()),
                r#"["n"]"#,
            ),
        ];
        for (version, (raw, expected)) in (1..).zip(unknown.into_iter().chain(known)) {
            let shown = raw.clone();
            let (stored, ()) = tokio::join!(catalog.tailnets(), async {
                let (_, tx) = next(&mut host).await;
                answer(
                    tx,
                    match raw {
                        Some(raw) => StoreReply::Present {
                            version,
                            bytes: raw.into(),
                        },
                        None => StoreReply::Missing { version },
                    },
                );
            });
            let stored = match stored {
                NetworkList::Values(ids) => format!("{:?}", ids.into_iter().collect::<Vec<_>>()),
                NetworkList::Missing => "missing".into(),
                NetworkList::Unavailable => String::new(),
            };
            assert_eq!(stored, expected, "{shown:?}");
        }
        // Nor may an edit replace what could not be read.
        assert_eq!(store.submit(root, id(2), put_host()), Admission::Accepted);
        let (call, tx) = next(&mut host).await;
        assert!(matches!(call, StoreCall::Read { .. }));
        answer(
            tx,
            StoreReply::Present {
                version: 1,
                bytes: b" ".to_vec().into(),
            },
        );
        assert_eq!(
            store.result(root, id(2)).await.unwrap().status,
            StoreStatus::Unreadable
        );
        finish(&store, root, &mut host).await;
    })
    .await
    .unwrap();
}
