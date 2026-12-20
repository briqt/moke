// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::super::tests::{id, port};
use super::*;
use crate::{
    control::Admission,
    platform::{HostAnswer, HostRequest},
};
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{mpsc, oneshot, watch};

type Pending<T, R> = (T, oneshot::Sender<R>);
#[derive(Default)]
struct Disk {
    docs: HashMap<Block, Value>,
    writes: Vec<Block>,
    unreadable: bool,
    lose_network: bool,
    fail_layout: bool,
}
#[derive(Clone)]
struct Backend {
    disk: Arc<Mutex<Disk>>,
    cleanup: mpsc::UnboundedSender<Pending<String, NetworkCleanupResult>>,
    calls: mpsc::UnboundedSender<Pending<SyncCall, SyncReply>>,
    resolve: mpsc::UnboundedSender<oneshot::Sender<()>>,
}

impl Blobs for Backend {
    async fn revoked(&self, _: String, _: u64) {}
    async fn request(&self, call: StoreCall) -> Result<StoreReply> {
        Ok(match call {
            StoreCall::Read { name, .. } => {
                let d = self.disk.lock().unwrap();
                if d.unreadable && name == Block::Hosts {
                    StoreReply::Unreadable
                } else if let Some(v) = d.docs.get(&name) {
                    StoreReply::Present {
                        bytes: bytes(v.clone()),
                        version: 1,
                    }
                } else {
                    StoreReply::Missing { version: 1 }
                }
            }
            StoreCall::Write {
                name,
                bytes: Some(doc),
                waiter,
                ..
            } => {
                let mut d = self.disk.lock().unwrap();
                d.writes.push(name);
                if name == Block::Layout && d.fail_layout {
                    return Ok(StoreReply::Conflict);
                }
                d.docs.insert(name, json_value(&doc)?);
                if waiter.is_some()
                    || name == Block::Networks && std::mem::take(&mut d.lose_network)
                {
                    return Err(StoreStatus::Unknown);
                }
                StoreReply::Durable { version: 2 }
            }
            StoreCall::Resolve { .. } => {
                let (tx, rx) = oneshot::channel();
                self.resolve.send(tx).unwrap();
                rx.await.unwrap();
                StoreReply::Durable { version: 2 }
            }
            StoreCall::Seal { .. } => StoreReply::Sealed,
            _ => panic!(),
        })
    }
    async fn network(&self, request: HostRequest) -> Result<HostAnswer> {
        match request {
            HostRequest::NetworkCancelLogin { .. } => Ok(HostAnswer::Done),
            HostRequest::NetworkCleanup { prepared, .. } => {
                let (tx, rx) = oneshot::channel();
                self.cleanup.send((prepared.id, tx)).unwrap();
                Ok(HostAnswer::NetworkCleaned {
                    result: rx.await.unwrap(),
                })
            }
            _ => panic!(),
        }
    }
    async fn sync(&self, call: SyncCall) -> Result<SyncReply> {
        if std::matches!(call, SyncCall::NetworkLoggedIn { .. }) {
            return Ok(SyncReply::LoggedIn { value: false });
        }
        let (tx, rx) = oneshot::channel();
        self.calls.send((call, tx)).unwrap();
        rx.await.map_err(|_| StoreStatus::Io)
    }
}
struct Fixture {
    flow: Flow<Backend>,
    session: Session,
    calls: mpsc::UnboundedReceiver<Pending<SyncCall, SyncReply>>,
    cleanup: mpsc::UnboundedReceiver<Pending<String, NetworkCleanupResult>>,
    resolve: mpsc::UnboundedReceiver<oneshot::Sender<()>>,
    _live: watch::Sender<bool>,
}
impl Fixture {
    fn new(docs: impl IntoIterator<Item = (Block, Value)>, file: Value) -> Self {
        let (calls, requests) = mpsc::unbounded_channel();
        let (cleanup, events) = mpsc::unbounded_channel();
        let (resolve, replies) = mpsc::unbounded_channel();
        let backend = Backend {
            disk: Arc::new(Mutex::new(Disk {
                docs: docs.into_iter().collect(),
                ..Default::default()
            })),
            cleanup,
            calls,
            resolve,
        };
        let store = Storage::default();
        let port = port();
        assert_eq!(
            store.bind(&port, id(1), backend.clone()),
            Admission::Accepted
        );
        let (tx, cancel) = watch::channel(false);
        let flow = Flow::new(store, 2, id(1), port, Arc::new(backend), cancel);
        let bundle = decode_bundle(
            file.to_string().as_bytes(),
            "",
            storage_id,
            flows::describe,
            with_comment_if_blank,
        )
        .unwrap();
        Self {
            flow,
            session: Session {
                file: Some((1, bundle)),
                preview: None,
            },
            calls: requests,
            cleanup: events,
            resolve: replies,
            _live: tx,
        }
    }
    async fn preview(&mut self) {
        let (r, ()) = tokio::join!(
            self.flow
                .backup(preview(), &mut self.session, Serial::default()),
            async {
                let (SyncCall::PrefsExport, tx) = self.calls.recv().await.unwrap() else {
                    panic!()
                };
                assert!(tx.send(prefs()).is_ok());
            }
        );
        assert_eq!(r.unwrap().status, StoreStatus::Saved);
    }
    async fn finish(self) {
        assert!(self.flow.store.finish(id(1)).await)
    }
}
fn prefs() -> SyncReply {
    SyncReply::Exported {
        values: bytes(json!({})),
        language: String::new(),
    }
}
fn preview() -> BackupCommand {
    BackupCommand::Preview {
        file: 1,
        options: RestoreOptions {
            replace: true,
            hosts: true,
            keys: true,
            networks: true,
            fingerprints: true,
            default_device_name: "device".into(),
        },
        settings: false,
    }
}
fn apply() -> BackupCommand {
    BackupCommand::Apply { preview: 2 }
}
fn steps(r: Result<StoreResult>) -> Value {
    json_value(&r.unwrap().value.unwrap()).unwrap()["steps"].take()
}

#[tokio::test(start_paused = true)]
async fn cleanup_proofs_are_checked_after_every_target() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for case in ["before", "during", "login", "unfinished"] {
            let a = json!({"id":"a","name":"A","kind":"TAILSCALE","controlUrl":"old"});
            let mut f = Fixture::new(
                [(
                    Block::Networks,
                    json!([a,{"id":"b","name":"B","kind":"TAILSCALE"}]),
                )],
                json!({}),
            );
            f.preview().await;
            let store = f.flow.store.clone();
            let mut renamed = a.clone();
            renamed["name"] = json!("renamed");
            let rename = || StoreEdit::NetworkPut {
                entry: bytes(renamed.clone()),
                editing: true,
            };
            let edit = |cmd| async {
                assert_eq!(store.submit(id(1), id(5), cmd), Admission::Accepted);
                assert_eq!(
                    store.result(id(1), id(5)).await.unwrap().status,
                    StoreStatus::Saved
                )
            };
            if case == "before" {
                edit(rename()).await;
            }
            let (result, ()) = tokio::join!(
                f.flow.backup(apply(), &mut f.session, Serial::default()),
                async {
                    if case == "before" {
                        return;
                    }
                    let (n, tx) = f.cleanup.recv().await.unwrap();
                    assert_eq!(n, "a");
                    if case == "during" {
                        edit(rename()).await
                    }
                    tx.send(if case == "unfinished" {
                        NetworkCleanupResult::Unfinished
                    } else {
                        NetworkCleanupResult::Absent
                    })
                    .unwrap();
                    if case == "during" {
                        return;
                    }
                    let (n, tx) = f.cleanup.recv().await.unwrap();
                    assert_eq!(n, "b");
                    if case == "login" {
                        let mut row = edit::draft::<RestoreNetwork>(&bytes(a)).unwrap().record;
                        row.revision += 1;
                        edit(StoreEdit::NetworkPrepare {
                            expected: route_network(&row),
                        })
                        .await;
                    }
                    tx.send(NetworkCleanupResult::Absent).unwrap();
                }
            );
            assert_eq!(
                steps(result)["networks"]["reason"],
                if case == "unfinished" {
                    "Cleanup"
                } else {
                    "Stale"
                }
            );
            assert!(f.cleanup.try_recv().is_err());
            let rows = f.flow.backend.disk.lock().unwrap().docs[&Block::Networks].clone();
            assert_eq!(rows[0]["id"], "a");
            assert_eq!(rows[0]["controlUrl"], "old");
            if matches!(case, "before" | "during") {
                assert_eq!(rows[0]["name"], "renamed")
            }
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn restore_waits_for_network_resolution_and_keeps_independent_results() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new(
            [(Block::Keys, json!([]))],
            json!({
                "hosts":{"items":[{"id":"h","networkId":"n"}],"groupOrder":["g"]},
                "networks":[{"id":"n","name":"N","kind":"PROXY"}],"knownHosts":{"n/h:22":"key"}
            }),
        );
        f.preview().await;
        let disk = f.flow.backend.disk.clone();
        disk.lock().unwrap().lose_network = true;
        disk.lock().unwrap().fail_layout = true;
        let (result, ()) = tokio::join!(
            f.flow.backup(apply(), &mut f.session, Serial::default()),
            async {
                let resume = f.resolve.recv().await.unwrap();
                assert_eq!(disk.lock().unwrap().writes, [Block::Networks]);
                resume.send(()).unwrap();
            }
        );
        let s = steps(result);
        assert_eq!(s["networks"]["step"], "Committed");
        assert_eq!(s["hosts"]["reason"], "Layout");
        assert_eq!(s["hosts"]["step"], "Partial");
        assert_eq!(s["fingerprints"]["step"], "Committed");
        assert_eq!(
            disk.lock().unwrap().writes,
            [Block::Networks, Block::Hosts, Block::Layout, Block::Trust]
        );
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn preview_requires_readable_data_and_a_successful_export() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for unreadable in [true, false] {
            let mut f = Fixture::new([], json!({}));
            f.flow.backend.disk.lock().unwrap().unreadable = unreadable;
            let (r, ()) = tokio::join!(
                f.flow.backup(preview(), &mut f.session, Serial::default()),
                async {
                    if !unreadable {
                        drop(f.calls.recv().await.unwrap())
                    }
                }
            );
            assert_eq!(
                r.err(),
                Some(if unreadable {
                    StoreStatus::Unreadable
                } else {
                    StoreStatus::Io
                })
            );
            assert!(f.session.preview.is_none());
            f.finish().await
        }
    })
    .await
    .unwrap()
}
#[tokio::test(start_paused = true)]
async fn only_an_explicit_collision_advances_the_suffix() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for attempts in [1, 2, 9] {
            let entry = json!({"url":"https://example.invalid"});
            let mut f = Fixture::new(
                [(Block::Sync, json!({"url":"https://changed.invalid"}))],
                json!({}),
            );
            let cfg = config(entry.to_string().as_bytes()).unwrap();
            let (r, ()) = tokio::join!(
                f.flow
                    .create(cfg, bytes(json!({})), [2020, 1, 1, 1, 1, 1], "d", "v", "p"),
                async {
                    for i in 1..=attempts {
                        let (
                            SyncCall::Dav {
                                op: DavOp::Create { name, .. },
                                ..
                            },
                            tx,
                        ) = f.calls.recv().await.unwrap()
                        else {
                            panic!()
                        };
                        if i > 1 {
                            assert!(name.contains(&format!("-{i}_")))
                        }
                        assert!(
                            tx.send(match (attempts, i) {
                                (1, _) => SyncReply::DavFailed {
                                    failure: "NETWORK".into(),
                                    status: 0
                                },
                                (2, 2) => SyncReply::Created,
                                _ => SyncReply::Exists,
                            })
                            .is_ok()
                        )
                    }
                }
            );
            let r = r.unwrap();
            assert_eq!(
                r.status,
                if attempts == 2 {
                    StoreStatus::Saved
                } else {
                    StoreStatus::Io
                }
            );
            assert!(f.calls.try_recv().is_err());
            assert!(f.flow.backend.disk.lock().unwrap().writes.is_empty());
            f.finish().await;
        }
    })
    .await
    .unwrap()
}
#[tokio::test(start_paused = true)]
async fn retire_lets_a_request_finish_and_cancel_drops_the_waiter() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new(
            [(Block::Sync, json!({"url":"https://example.invalid"}))],
            json!({}),
        );
        let store = &f.flow.store;
        assert_eq!(
            store.backup(id(1), id(2), BackupCommand::List),
            Admission::Accepted
        );
        let (_, mut reply) = f.calls.recv().await.unwrap();
        store.retire(id(1), id(2));
        assert_eq!(
            store.backup(id(1), id(3), BackupCommand::List),
            Admission::Accepted
        );
        assert_eq!(
            store.result(id(1), id(3)).await.unwrap().status,
            StoreStatus::Busy
        );
        assert!(!reply.is_closed());
        assert!(store.cancel(id(1), id(2)));
        reply.closed().await;
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn a_blocked_host_keeps_its_jump_and_a_changed_host_invalidates_the_preview() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for change in [true, false] {
            let hosts = json!([{"id":"h","jumpHostId":"j"},{"id":"j"}]);
            let mut f = Fixture::new(
                [(Block::Hosts, hosts)],
                json!({"hosts":{"items":[{"id":"h","networkId":"missing"}]}}),
            );
            f.preview().await;
            if change {
                let edit = StoreEdit::HostPut {
                    entry: bytes(json!({"id":"h","label":"new","jumpHostId":"j"})),
                    editing: true,
                    base: None,
                };
                assert_eq!(f.flow.store.submit(id(1), id(5), edit), Admission::Accepted);
                assert_eq!(
                    f.flow.store.result(id(1), id(5)).await.unwrap().status,
                    StoreStatus::Saved
                );
            }
            let result = steps(
                f.flow
                    .backup(apply(), &mut f.session, Serial::default())
                    .await,
            );
            assert_eq!(
                result["hosts"]["reason"],
                if change { "Stale" } else { "Dependency" }
            );
            let saved = f.flow.backend.disk.lock().unwrap().docs[&Block::Hosts].clone();
            assert_eq!(saved[0]["jumpHostId"], "j");
            assert_eq!(saved[1]["id"], "j");
            if change {
                assert_eq!(saved[0]["label"], "new")
            }
            f.finish().await
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn preview_never_parks_behind_a_handshake_write() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new(
            [(Block::Hosts, json!([{"id":"h","persistence":"TMUX"}]))],
            json!({}),
        );
        let (_, host) = super::super::tests::route_cache();
        let request = id(1 << 63);
        f.flow.port.gates.register(
            request,
            Proof {
                target: Arc::new(moke_domain::EffectiveTarget {
                    host,
                    jump: None,
                    network: None,
                }),
                epoch: 0,
                jump: false,
                fingerprint: "current".into(),
                deadline: Duration::from_secs(150),
            },
        );
        let store = &f.flow.store;
        let edit = StoreEdit::TrustSet {
            key: ":22".into(),
            expected: None,
            waiter: Some(request.serial),
        };
        assert_eq!(store.submit(id(1), id(3), edit), Admission::Accepted);
        let resolve = f.resolve.recv().await.unwrap();
        assert_eq!(
            store.result(id(1), id(3)).await.unwrap().status,
            StoreStatus::Unavailable
        );
        let result = tokio::time::timeout(
            Duration::from_secs(1),
            f.flow.backup(preview(), &mut f.session, Serial::default()),
        )
        .await
        .expect("preview waited for fingerprint resolution");
        assert_eq!(result.err(), Some(StoreStatus::Busy));
        assert!(f.calls.try_recv().is_err());
        resolve.send(()).unwrap();
        store
            .view(id(1), vec![Block::Trust], true, false)
            .await
            .unwrap();
        f.preview().await;
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn fingerprint_restore_rechecks_the_network_revision_at_commit() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let f = Fixture::new(
            [(
                Block::Networks,
                json!([{"id":"n","name":"N","proxyHost":"old"}]),
            )],
            json!({}),
        );
        let store = &f.flow.store;
        let view = store
            .view(id(1), vec![Block::Networks, Block::Trust], false, false)
            .await
            .unwrap();
        let restore = view
            .replace(Block::Trust, br#"{"n/h:22":"saved"}"#.to_vec())
            .unwrap();
        let change = StoreEdit::NetworkPut {
            entry: bytes(json!({"id":"n","name":"N","proxyHost":"new"})),
            editing: true,
        };
        assert_eq!(store.submit(id(1), id(3), change), Admission::Accepted);
        assert_eq!(
            store.result(id(1), id(3)).await.unwrap().status,
            StoreStatus::Saved
        );
        assert_eq!(store.submit(id(1), id(4), restore), Admission::Accepted);
        assert_eq!(
            store.result(id(1), id(4)).await.unwrap().status,
            StoreStatus::Conflict
        );
        assert_eq!(
            f.flow.backend.disk.lock().unwrap().writes,
            [Block::Networks]
        );
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn live_proof_cannot_follow_a_changed_jump_after_a_conflict() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let f = Fixture::new(
            [(
                Block::Hosts,
                json!([
                    {"id":"h","host":"destination","jumpHostId":"j"},{"id":"j","host":"old"}
                ]),
            )],
            json!({}),
        );
        let store = &f.flow.store;
        let v = store
            .view(id(1), vec![Block::Hosts], false, false)
            .await
            .unwrap();
        let rows = edit::hosts(v.raw(Block::Hosts)).unwrap();
        let request = id(1 << 63);
        f.flow.port.gates.register(
            request,
            Proof {
                target: Arc::new(moke_domain::EffectiveTarget {
                    host: route_host(&rows[0].record),
                    jump: Some(route_host(&rows[1].record)),
                    network: None,
                }),
                epoch: 0,
                jump: false,
                fingerprint: "current".into(),
                deadline: Duration::from_secs(150),
            },
        );
        let verify = |expected| StoreEdit::TrustSet {
            key: "destination:22".into(),
            expected,
            waiter: Some(request.serial),
        };
        let submit = |n, edit| async move {
            assert_eq!(store.submit(id(1), id(n), edit), Admission::Accepted);
            store.result(id(1), id(n)).await.unwrap().status
        };
        assert_eq!(
            submit(3, verify(Some("legacy".into()))).await,
            StoreStatus::Conflict
        );
        let change = StoreEdit::HostPut {
            entry: bytes(json!({"id":"j","host":"new"})),
            editing: true,
            base: None,
        };
        assert_eq!(submit(4, change).await, StoreStatus::Saved);
        assert!(f.flow.port.gates.inspect(request).is_some());
        let status = submit(5, verify(None)).await;
        assert_eq!(f.flow.backend.disk.lock().unwrap().writes, [Block::Hosts]);
        assert_eq!(status, StoreStatus::Cancelled);
        f.finish().await;
    })
    .await
    .unwrap()
}
