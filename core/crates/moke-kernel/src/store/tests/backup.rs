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
    runtime: Option<Arc<host::Host>>,
    docs: HashMap<Block, Value>,
    writes: Vec<Block>,
    unreadable: bool,
    sync_locked: bool,
    lose_network: bool,
    /// Answers the write that takes networks off the list.
    refuse_removal: Option<StoreReply>,
    fail_layout: bool,
    lose_layout: bool,
    layout_reload: Option<oneshot::Sender<oneshot::Sender<()>>>,
    released: Vec<u64>,
    released_signal: Option<oneshot::Sender<()>>,
    lose_release: bool,
    busy_layout: bool,
    /// Told once the host has taken the settings to store them, which then
    /// waits for how that ends.
    sync_taken: Option<oneshot::Sender<oneshot::Sender<Result<()>>>>,
    after_keys: Option<Box<dyn FnOnce() + Send>>,
    /// The login shown when the network's identity last advanced.
    login_when_revoked: Option<Option<crate::network::LoginView>>,
}
#[derive(Clone)]
struct Backend {
    disk: Arc<Mutex<Disk>>,
    cleanup: mpsc::UnboundedSender<Pending<String, NetworkCleanupResult>>,
    calls: mpsc::UnboundedSender<Pending<SyncCall, SyncReply>>,
    resolve: mpsc::UnboundedSender<oneshot::Sender<()>>,
}

impl Blobs for Backend {
    async fn revoked(&self, id: String, _: u64) {
        let runtime = self.disk.lock().unwrap().runtime.clone();
        if let Some(runtime) = runtime {
            let live = runtime.port.network.live(vec![id], true).await;
            self.disk.lock().unwrap().login_when_revoked = Some(live[0].login);
        }
    }
    async fn request(&self, call: StoreCall) -> Result<StoreReply> {
        Ok(match call {
            StoreCall::Read { name, .. } => {
                if name == Block::Layout {
                    let gate = self.disk.lock().unwrap().layout_reload.take();
                    if let Some(gate) = gate {
                        let (tx, rx) = oneshot::channel();
                        gate.send(tx).unwrap();
                        let _ = rx.await;
                    }
                }
                let d = self.disk.lock().unwrap();
                if d.unreadable && matches!(name, Block::Hosts | Block::Networks) {
                    StoreReply::Unreadable
                } else if d.sync_locked && name == Block::Sync {
                    StoreReply::Present {
                        bytes: Vec::new().into(),
                        version: 1,
                    }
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
                if name == Block::Sync {
                    let taken = self.disk.lock().unwrap().sync_taken.take();
                    if let Some(taken) = taken {
                        let (tx, rx) = oneshot::channel();
                        taken.send(tx).unwrap();
                        rx.await.unwrap()?;
                    }
                }
                let mut d = self.disk.lock().unwrap();
                d.writes.push(name);
                if name == Block::Layout && d.fail_layout {
                    return Ok(StoreReply::Conflict);
                }
                if name == Block::Layout && d.busy_layout {
                    return Err(StoreStatus::Busy);
                }
                let mut saved = json_value(&doc)?;
                let rows = |doc: &Value| doc.as_array().map_or(0, Vec::len);
                if name == Block::Networks
                    && d.docs
                        .get(&name)
                        .is_some_and(|old| rows(&saved) < rows(old))
                    && let Some(reply) = d.refuse_removal.clone()
                {
                    return Ok(reply);
                }
                if name == Block::Layout {
                    let map = saved.as_object_mut().unwrap();
                    map.entry("groupOrder").or_insert(json!([]));
                    map.entry("collapsedGroups").or_insert(json!([]));
                }
                d.docs.insert(name, saved);
                if name == Block::Keys
                    && let Some(submit) = d.after_keys.take()
                {
                    submit()
                }
                if name == Block::Layout && std::mem::take(&mut d.lose_layout) {
                    return Err(StoreStatus::Unknown);
                }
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
    async fn retire(
        &self,
        config: crate::network::Config,
        local_only: bool,
    ) -> NetworkCleanupResult {
        let runtime = self.disk.lock().unwrap().runtime.clone();
        if let Some(runtime) = runtime {
            return runtime.retire(config, local_only).await;
        }
        let (tx, rx) = oneshot::channel();
        self.cleanup.send((config.network, tx)).unwrap();
        rx.await.unwrap()
    }
    async fn network(&self, _: HostRequest) -> Result<HostAnswer> {
        panic!("unexpected network request")
    }
    async fn sync(&self, call: SyncCall) -> Result<SyncReply> {
        if let SyncCall::NetworkRemovalsFinished { operation, .. } = call {
            let mut disk = self.disk.lock().unwrap();
            disk.released.push(operation);
            if std::mem::take(&mut disk.lose_release) {
                return Err(StoreStatus::Unknown);
            }
            if let Some(signal) = disk.released_signal.take() {
                let _ = signal.send(());
            }
            return Ok(SyncReply::Done);
        }
        let (tx, rx) = oneshot::channel();
        let missing = if matches!(call, SyncCall::Dav { .. }) {
            StoreStatus::Unknown
        } else {
            StoreStatus::Io
        };
        self.calls.send((call, tx)).unwrap();
        rx.await.map_err(|_| missing)
    }
}
struct Fixture {
    flow: Flow<Backend>,
    session: Session,
    calls: mpsc::UnboundedReceiver<Pending<SyncCall, SyncReply>>,
    cleanup: mpsc::UnboundedReceiver<Pending<String, NetworkCleanupResult>>,
    resolve: mpsc::UnboundedReceiver<oneshot::Sender<()>>,
    cancel: watch::Sender<bool>,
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
                file: Some((1, Opened::protect(bundle))),
                preview: None,
            },
            calls: requests,
            cleanup: events,
            resolve: replies,
            cancel: tx,
        }
    }
    fn verified_write(&self) -> StoreEdit {
        let (_, host) = super::super::tests::route_cache();
        let request = id(1 << 63);
        self.flow.port.gates.register(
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
        StoreEdit::TrustSet {
            key: ":22".into(),
            expected: None,
            waiter: Some(request.serial),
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
async fn trying_again_reads_what_did_not_open_before() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new(
            [
                (Block::Hosts, json!([{"id":"h"}])),
                (
                    Block::Sync,
                    json!({"url":"https://example.invalid","directory":"/own/"}),
                ),
            ],
            json!({}),
        );
        let disk = f.flow.backend.disk.clone();
        let store = f.flow.store.clone();
        disk.lock().unwrap().unreadable = true;
        // As at the start of the app, before its keys are available.
        let names = vec![Block::Hosts, Block::Networks, Block::Keys];
        let first = store.view(id(1), names, false, false).await.unwrap();
        assert_eq!(first.block(Block::Hosts).state, ReadState::Unreadable);
        let delete = async |serial, expected| {
            let edit = StoreEdit::HostDelete { id: "h".into() };
            assert_eq!(store.submit(id(1), id(serial), edit), Admission::Accepted);
            let result = store.result(id(1), id(serial)).await.unwrap();
            assert_eq!(result.status, expected);
        };
        for command in [preview(), BackupCommand::Upload] {
            let result = f.flow.backup(command, &mut f.session, Serial::default());
            assert_eq!(result.await.err(), Some(StoreStatus::Unreadable));
        }
        delete(3, StoreStatus::Unreadable).await;
        assert!(disk.lock().unwrap().writes.is_empty());

        for command in [preview(), BackupCommand::Upload] {
            // Back to the failure that is remembered, then readable without any other request.
            disk.lock().unwrap().unreadable = true;
            let again = store.view(id(1), vec![Block::Hosts], false, true).await;
            assert_eq!(again.unwrap().blocks[0].state, ReadState::Unreadable);
            disk.lock().unwrap().unreadable = false;
            // It gets as far as the preferences, which this host does not give.
            let (result, ()) = tokio::join!(
                f.flow.backup(command, &mut f.session, Serial::default()),
                async {
                    let (call, _) = f.calls.recv().await.unwrap();
                    assert!(matches!(call, SyncCall::PrefsExport));
                }
            );
            assert_eq!(result.err(), Some(StoreStatus::Io));
        }
        disk.lock().unwrap().unreadable = true;
        store.view(id(1), vec![Block::Hosts], false, true).await;
        disk.lock().unwrap().unreadable = false;
        delete(4, StoreStatus::Saved).await;
        assert_eq!(disk.lock().unwrap().docs[&Block::Hosts], json!([]));
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn only_an_explicit_collision_advances_the_suffix() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for attempts in [1, 2, 9] {
            let entry = json!({"url":"https://example.invalid","directory":"/own/"});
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
async fn settings_that_did_not_open_are_read_again_or_entered_anew() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for recovers in [true, false] {
            let mut f = Fixture::new(
                [(
                    Block::Sync,
                    json!({"url":"https://example.invalid","directory":"/own/"}),
                )],
                json!({}),
            );
            let disk = f.flow.backend.disk.clone();
            disk.lock().unwrap().sync_locked = true;
            if recovers {
                let list = f
                    .flow
                    .backup(BackupCommand::List, &mut f.session, Serial::default());
                assert_eq!(list.await.err(), Some(StoreStatus::Unreadable));
                // A local file is still examined, with its password asked for.
                let open = BackupCommand::Open {
                    bytes: Vec::new().into(),
                    password: None,
                };
                let opened = f.flow.backup(open, &mut f.session, Serial::default());
                let opened = json_value(&opened.await.unwrap().value.unwrap()).unwrap();
                assert_eq!(opened["error"], "CORRUPT");
                disk.lock().unwrap().sync_locked = false;
            }
            let (command, reply) = if recovers {
                let files = bytes(json!([]));
                (BackupCommand::List, SyncReply::Listed { files })
            } else {
                let settings = bytes(json!({"url":"https://new.invalid"}));
                let command = BackupCommand::Configure {
                    settings,
                    reuse_password: false,
                };
                (command, SyncReply::Done)
            };
            let (result, ()) = tokio::join!(
                f.flow.backup(command, &mut f.session, Serial::default()),
                async {
                    let (_, tx) = f.calls.recv().await.unwrap();
                    assert!(tx.send(reply).is_ok());
                }
            );
            assert_eq!(result.unwrap().status, StoreStatus::Saved);
            let url = if recovers { "example" } else { "new" };
            assert_eq!(
                disk.lock().unwrap().docs[&Block::Sync]["url"],
                format!("https://{url}.invalid")
            );
            f.finish().await;
        }
    })
    .await
    .unwrap()
}
#[tokio::test(start_paused = true)]
async fn whatever_a_download_brings_is_shown_and_only_the_named_version_is_deleted() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let refused = |failure: &str, status| SyncReply::DavFailed {
            failure: failure.into(),
            status,
        };
        let changed = || refused("CHANGED", 412);
        let row = |name, etag: Value| json!({"name":name,"size":1,"etag":etag});
        let list = |name, etag: &str| {
            Some(SyncReply::Listed {
                files: bytes(json!([row(name, json!(etag))])),
            })
        };
        let body = |etag: Option<&str>| SyncReply::Body {
            bytes: bytes(json!("text")),
            etag: etag.map(str::to_owned),
        };
        let failed = |error, status| (StoreStatus::Io, json!({"error":error,"status":status}));
        let now = |etag| (StoreStatus::Conflict, json!({"current":row("n", etag)}));
        let shown = |status| (status, json!("text"));
        let (same, unsure) = (shown(StoreStatus::Saved), shown(StoreStatus::Conflict));
        let kept = || failed("CHANGED", 412);
        // The tag named, the answers of the server, and the result.
        for (delete, tag, first, second, expected) in [
            (false, Some("1"), body(Some("1")), None, same.clone()),
            (false, None, body(None), None, same),
            (false, Some("1"), body(Some("2")), None, unsure.clone()),
            (false, Some("1"), body(None), None, unsure),
            (
                false,
                Some("1"),
                refused("SERVER", 503),
                None,
                failed("SERVER", 503),
            ),
            (
                true,
                Some("1"),
                SyncReply::Done,
                None,
                (StoreStatus::Saved, Value::Null),
            ),
            (
                true,
                None,
                SyncReply::Done,
                None,
                (StoreStatus::Saved, Value::Null),
            ),
            (
                true,
                Some("1"),
                refused("FORBIDDEN", 403),
                None,
                failed("FORBIDDEN", 403),
            ),
            // Another version now has the name.
            (true, Some("1"), changed(), list("n", "2"), now(json!("2"))),
            // The same version, so the condition itself is what the server refuses.
            (true, Some("1"), changed(), list("n", "1"), now(Value::Null)),
            // None of these says that the file is gone.
            (true, Some("1"), changed(), list("other", "1"), kept()),
            (
                true,
                Some("1"),
                changed(),
                Some(refused("NOT_FOUND", 404)),
                kept(),
            ),
            (
                true,
                Some("1"),
                changed(),
                Some(refused("SERVER", 503)),
                kept(),
            ),
        ] {
            let settings = json!({"url":"https://example.invalid","directory":"/own/"});
            let mut f = Fixture::new([(Block::Sync, settings)], json!({}));
            let (name, etag) = ("n".to_owned(), tag.map(str::to_owned));
            let command = if delete {
                BackupCommand::Delete { name, etag }
            } else {
                BackupCommand::Download { name, etag }
            };
            let (result, ()) = tokio::join!(
                f.flow.backup(command, &mut f.session, Serial::default()),
                async {
                    for (i, reply) in [Some(first), second].into_iter().flatten().enumerate() {
                        let (SyncCall::Dav { op, .. }, tx) = f.calls.recv().await.unwrap() else {
                            panic!()
                        };
                        match op {
                            DavOp::Delete { name, etag } if i == 0 && delete => {
                                assert_eq!((name.as_str(), etag.as_deref()), ("n", tag))
                            }
                            DavOp::Get { name } if i == 0 && !delete => assert_eq!(name, "n"),
                            DavOp::List if i == 1 => {}
                            _ => panic!("sent once, then only looked at"),
                        }
                        assert!(tx.send(reply).is_ok());
                    }
                }
            );
            let result = result.unwrap();
            let value = result.value.map(|v| json_value(&v).unwrap());
            assert_eq!((result.status, value.unwrap_or_default()), expected);
            assert!(f.calls.try_recv().is_err());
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
            [(
                Block::Sync,
                json!({"url":"https://example.invalid","directory":"/own/"}),
            )],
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
        let edit = f.verified_write();
        let store = &f.flow.store;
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
            .document(Block::Trust, br#"{"n/h:22":"saved"}"#.to_vec())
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
        assert_eq!(
            f.flow.step(&view, None, Some(restore)).await.err(),
            Some(StoreStatus::Conflict)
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

#[tokio::test(start_paused = true)]
async fn a_preview_identifies_the_networks_whose_use_a_restore_ends() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let proxy = |id: &str, port| json!({"id":id,"name":id,"kind":"PROXY","proxyPort":port});
        let tailnet = |control| json!({"id":"reset","name":"T","kind":"TAILSCALE","controlUrl":control});
        let mut f = Fixture::new(
            [(
                Block::Networks,
                json!([proxy("gone", 1), proxy("edited", 1), tailnet("https://old.example")]),
            )],
            json!({"networks":[proxy("edited", 2), tailnet("https://new.example"), proxy("new", 1)]}),
        );
        f.preview().await;
        let plan = &f.session.preview.as_ref().unwrap().1;
        let summary = plan.summary(2, &f.session.file.as_ref().unwrap().1.snapshot);
        assert_eq!(summary["networks"]["updated"], 2);
        assert_eq!(summary["networks"]["ended"], json!(["reset", "gone"]));
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn a_host_whose_network_leads_elsewhere_is_named_and_left_out() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let proxy = |id, user| json!({"id":id,"name":"N","kind":"PROXY","proxyHost":"p","username":user});
        for (local, skipped) in [(proxy("b", "alice"), false), (proxy("b", "bob"), true), (proxy("a", "bob"), true)] {
            let mut f = Fixture::new(
                [(Block::Networks, json!([local]))],
                json!({"networks":[proxy("a", "alice")],
                    "hosts":{"items":[{"id":"h","label":"H","hostProtocol":"TELNET","networkId":"a"}, {"id":"d"}]}}),
            );
            let mut command = preview();
            let BackupCommand::Preview { options, .. } = &mut command else {
                panic!()
            };
            (options.replace, options.networks, options.keys, options.fingerprints) = Default::default();
            let (r, ()) = tokio::join!(
                f.flow.backup(command, &mut f.session, Serial::default()),
                async {
                    let (_, tx) = f.calls.recv().await.unwrap();
                    assert!(tx.send(prefs()).is_ok());
                }
            );
            let shown = json_value(&r.unwrap().value.unwrap()).unwrap();
            let names = if skipped { json!(["H"]) } else { json!([]) };
            assert_eq!(shown["hosts"]["skipped"], names);
            let result = steps(f.flow.backup(apply(), &mut f.session, Serial::default()).await);
            let reason = if skipped { json!("Dependency") } else { Value::Null };
            assert_eq!(result["hosts"]["reason"], reason);
            let saved = f.flow.backend.disk.lock().unwrap().docs[&Block::Hosts].clone();
            let saved = saved.as_array().unwrap();
            assert_eq!(saved.len(), if skipped { 1 } else { 2 });
            if !skipped {
                assert_eq!(saved[0]["networkId"], "b");
            }
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn replace_keeps_local_jumps_for_new_and_unchanged_hosts_in_preview_and_on_disk() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for existing in [false, true] {
            let host = json!({"id":"h","jumpHostId":"j"});
            let mut local = vec![
                json!({"id":"j","label":"jump"}),
                json!({"id":"other","label":"unused"}),
            ];
            if existing {
                local.push(host.clone());
            }
            let mut f = Fixture::new(
                [(Block::Hosts, json!(local))],
                json!({"hosts":{"items":[host]}}),
            );
            f.preview().await;
            let plan = &f.session.preview.as_ref().unwrap().1;
            let summary = plan.summary(2, &f.session.file.as_ref().unwrap().1.snapshot);
            assert_eq!(summary["hosts"]["removed"], json!(["unused"]));
            let report = steps(
                f.flow
                    .backup(apply(), &mut f.session, Serial::default())
                    .await,
            );
            assert_eq!(report["hosts"]["step"], "Committed");
            let saved = f.flow.backend.disk.lock().unwrap().docs[&Block::Hosts].clone();
            assert_eq!(saved.as_array().unwrap().len(), 2);
            assert_eq!(saved[0]["jumpHostId"], "j");
            assert_eq!(saved[1]["id"], "j");
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn busy_returns_only_the_steps_committed_before_the_interruption() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for at in ["hosts", "layout"] {
            let mut f = Fixture::new(
                [(Block::Hosts, json!([{"id":"h","persistence":"TMUX"}]))],
                json!({
                    "keys":[{"id":"k","name":"key","privateKeyPem":"material"}],
                    "hosts":{"items":[{"id":"h","label":"new"}],"groupOrder":["g"]},
                    "knownHosts":{"entry:22":"value"}
                }),
            );
            f.preview().await;
            let disk = f.flow.backend.disk.clone();
            if at == "hosts" {
                let verify = f.verified_write();
                let store = f.flow.store.clone();
                disk.lock().unwrap().after_keys = Some(Box::new(move || {
                    assert_eq!(store.submit(id(1), id(3), verify), Admission::Accepted);
                }));
            } else {
                disk.lock().unwrap().busy_layout = true;
            }
            let result = f
                .flow
                .backup(apply(), &mut f.session, Serial::default())
                .await
                .unwrap_or_else(StoreResult::from);
            if at == "hosts" {
                let resolve = f.resolve.recv().await.unwrap();
                assert_eq!(disk.lock().unwrap().writes, [Block::Keys, Block::Trust]);
                resolve.send(()).unwrap();
            }
            assert_eq!(result.status, StoreStatus::Busy);
            let report = json_value(&result.value.expect("lost completed steps")).unwrap();
            assert_eq!(report["abortedAt"], at);
            let steps = &report["steps"];
            assert_eq!(steps["keys"]["step"], "Committed");
            assert!(steps.get("fingerprints").is_none());
            if at == "layout" {
                assert_eq!(steps["hosts"]["step"], "Partial");
                assert_eq!(steps["hosts"]["reason"], "Layout");
            } else {
                assert!(steps.get("hosts").is_none());
            }
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn merged_layout_is_confirmed_after_the_host_materializes_defaults() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new([], json!({"hosts":{"groupOrder":["g"]}}));
        f.preview().await;
        let p = &mut f.session.preview.as_mut().unwrap().1;
        p.options.replace = false;
        p.changes = restore_plan(
            &f.session.file.as_ref().unwrap().1.snapshot,
            &p.local,
            &p.options,
        );
        f.flow.backend.disk.lock().unwrap().lose_layout = true;
        let (result, ()) = tokio::join!(
            f.flow.backup(apply(), &mut f.session, Serial::default()),
            async {
                f.resolve.recv().await.unwrap().send(()).unwrap();
            }
        );
        assert_eq!(steps(result)["hosts"]["step"], "Committed");
        let saved = f.flow.backend.disk.lock().unwrap().docs[&Block::Layout].clone();
        assert_eq!(saved, json!({"groupOrder":["g"],"collapsedGroups":[]}));
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn a_lost_create_receipt_is_a_network_failure_without_a_second_request() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new([], json!({}));
        let cfg = config(br#"{"url":"https://example.invalid"}"#).unwrap();
        let (result, ()) = tokio::join!(
            f.flow
                .create(cfg, bytes(json!({})), [2020, 1, 1, 1, 1, 1], "d", "v", "p"),
            async {
                let (call, tx) = f.calls.recv().await.unwrap();
                assert!(matches!(
                    call,
                    SyncCall::Dav {
                        op: DavOp::Create { .. },
                        ..
                    }
                ));
                drop(tx);
            }
        );
        let result = result.unwrap_or_else(StoreResult::from);
        assert_eq!(result.status, StoreStatus::Io);
        assert_eq!(
            json_value(&result.value.unwrap()).unwrap(),
            json!({"error":"NETWORK","status":0})
        );
        assert!(f.calls.try_recv().is_err());
        assert!(f.flow.backend.disk.lock().unwrap().writes.is_empty());
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn an_exchange_may_take_long_but_ends_once() {
    use crate::{
        control::{Decision, Notice, RequestId},
        port::Port,
    };
    async fn next(port: &Port) -> Notice {
        loop {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
            if let [first, ..] = batch.items[..] {
                return first;
            }
        }
    }
    async fn delivered(port: &Port) -> RequestId {
        let Notice::Request { id, .. } = next(port).await else {
            panic!()
        };
        assert!(matches!(
            port.host_request(id).await.unwrap(),
            Some((
                HostRequest::Sync {
                    call: SyncCall::Dav { .. }
                },
                _
            ))
        ));
        id
    }
    let host = |port: &Port| host::Host {
        port: port.clone(),
        root: id(1),
    };
    let call = |op| SyncCall::Dav {
        config: bytes(json!({})),
        op,
    };
    tokio::time::timeout(Duration::from_secs(7200), async {
        // The host itself ends a request that stops making progress. One that
        // goes on is not cut off, be it a large file or many directories.
        for (op, reply) in [
            (
                DavOp::Get { name: "n".into() },
                SyncReply::Body {
                    bytes: bytes(json!({})),
                    etag: None,
                },
            ),
            (DavOp::Ensure, SyncReply::Done),
        ] {
            let port = port();
            let host = host(&port);
            let (got, ()) = tokio::join!(host.sync(call(op)), async {
                let id = delivered(&port).await;
                tokio::time::advance(Duration::from_secs(20 * 60)).await;
                let answer = HostAnswer::Sync { reply };
                let decision = port.host_answer(id, answer).await.unwrap();
                assert_eq!(decision, Decision::Accepted);
            });
            assert!(matches!(got, Ok(SyncReply::Body { .. } | SyncReply::Done)));
        }
        // Without any answer the host is told to stop in the end, and what it
        // did stays unknown. A deletion moves no data, but keeps every other
        // exchange waiting, also after its page was left.
        let create = DavOp::Create {
            name: "n".into(),
            bytes: bytes(json!({})),
        };
        let delete = DavOp::Delete {
            name: "n".into(),
            etag: None,
        };
        for (op, limit) in [(create, 3600), (delete, 90)] {
            let port = port();
            let host = host(&port);
            let start = tokio::time::Instant::now();
            let (got, ()) = tokio::join!(host.sync(call(op)), async {
                let asked = delivered(&port).await;
                let ended = next(&port).await;
                assert_eq!(ended, Notice::Interrupt { id: asked });
            });
            assert!(matches!(got, Err(StoreStatus::Unknown)));
            assert!(start.elapsed() <= Duration::from_secs(limit), "{limit}");
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn a_lost_deletion_receipt_is_a_network_failure_without_a_second_request() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let settings = json!({"url":"https://example.invalid","directory":"/own/"});
        let mut f = Fixture::new([(Block::Sync, settings)], json!({}));
        let delete = BackupCommand::Delete {
            name: "n".into(),
            etag: None,
        };
        let (result, ()) = tokio::join!(
            f.flow.backup(delete, &mut f.session, Serial::default()),
            async {
                let (call, tx) = f.calls.recv().await.unwrap();
                assert!(matches!(
                    call,
                    SyncCall::Dav {
                        op: DavOp::Delete { name, .. },
                        ..
                    } if name == "n"
                ));
                drop(tx);
            }
        );
        let value = json_value(&result.unwrap().value.unwrap()).unwrap();
        assert_eq!(value, json!({"error":"NETWORK","status":0}));
        assert!(f.calls.try_recv().is_err());
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn looking_for_what_refused_a_deletion_takes_no_longer_than_deleting() {
    tokio::time::timeout(Duration::from_secs(600), async {
        let settings = json!({"url":"https://example.invalid","directory":"/own/"});
        let mut f = Fixture::new([(Block::Sync, settings)], json!({}));
        let delete = BackupCommand::Delete {
            name: "n".into(),
            etag: Some("1".into()),
        };
        let start = tokio::time::Instant::now();
        let (result, ()) = tokio::join!(
            f.flow.backup(delete, &mut f.session, Serial::default()),
            async {
                let (_, refused) = f.calls.recv().await.unwrap();
                let reply = SyncReply::DavFailed {
                    failure: "CHANGED".into(),
                    status: 412,
                };
                assert!(refused.send(reply).is_ok());
                let (call, mut tx) = f.calls.recv().await.unwrap();
                assert!(matches!(
                    call,
                    SyncCall::Dav {
                        op: DavOp::List,
                        ..
                    }
                ));
                tx.closed().await;
            }
        );
        assert!(start.elapsed() <= Duration::from_secs(90));
        // Nothing was deleted, and that is what it says.
        let value = json_value(&result.unwrap().value.unwrap()).unwrap();
        assert_eq!(value, json!({"error":"CHANGED","status":412}));
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn a_save_that_is_stopped_tells_whether_it_was_stored() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for (write, expected, url) in [
            // The server is still being asked. That ends at once.
            (None, Err(StoreStatus::Cancelled), "old"),
            // The host has the settings already, and does with them what it does.
            (Some(Ok(())), Ok(StoreStatus::Saved), "new"),
            (
                Some(Err(StoreStatus::Unknown)),
                Err(StoreStatus::Unknown),
                "old",
            ),
        ] {
            let old = json!({"url":"https://old.invalid"});
            let mut f = Fixture::new([(Block::Sync, old)], json!({}));
            let disk = f.flow.backend.disk.clone();
            let (gate, taken) = oneshot::channel();
            disk.lock().unwrap().sync_taken = Some(gate);
            let command = BackupCommand::Configure {
                settings: bytes(json!({"url":"https://new.invalid"})),
                reuse_password: false,
            };
            {
                let save = f.flow.backup(command, &mut f.session, Serial::default());
                tokio::pin!(save);
                let (asked, storing) = tokio::select! {
                    _ = &mut save => panic!("ended early"),
                    held = async {
                        let (_, asked) = f.calls.recv().await.unwrap();
                        if write.is_none() {
                            return (Some(asked), None);
                        }
                        assert!(asked.send(SyncReply::Done).is_ok());
                        (None, Some(taken.await.unwrap()))
                    } => held,
                };
                f.cancel.send_replace(true);
                if let Some((storing, write)) = storing.zip(write) {
                    let waited = tokio::time::timeout(Duration::from_secs(1), &mut save).await;
                    assert!(waited.is_err(), "left before it was known");
                    storing.send(write).unwrap();
                }
                assert_eq!(save.await.map(|r| r.status), expected);
                drop(asked);
            }
            let stored = disk.lock().unwrap().docs[&Block::Sync]["url"].clone();
            assert_eq!(stored, format!("https://{url}.invalid"));
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn backups_of_the_earlier_directory_stay_in_reach() {
    let listed = |rows: &[(&str, i32)]| SyncReply::Listed {
        files: bytes(
            rows.iter()
                .map(|(n, size)| json!({"name":n,"size":size}))
                .collect(),
        ),
    };
    let failed = |failure: &str| SyncReply::DavFailed {
        failure: failure.into(),
        status: 0,
    };
    let absent = || failed("NOT_FOUND");
    let body = || SyncReply::Body {
        bytes: bytes(json!("text")),
        etag: None,
    };
    let get = |name: &str| BackupCommand::Download {
        name: name.into(),
        etag: None,
    };
    let delete = |name: &str| BackupCommand::Delete {
        name: name.into(),
        etag: None,
    };
    let (new, old) = (BACKUP_DIRECTORY, EARLIER_BACKUP_DIRECTORY);
    let names = |names: &[&str]| Ok(json!(names));
    // The directory in the settings, the command, each request with its answer, and what comes of it.
    let cases = [
        // Settings from before name the earlier directory, or none.
        (
            Some(old),
            BackupCommand::List,
            vec![
                ("list", new, listed(&[("b", 1)])),
                ("list", old, listed(&[("a", 1), ("b", 2)])),
            ],
            names(&["b", "a"]),
        ),
        (
            None,
            BackupCommand::List,
            vec![("list", new, absent()), ("list", old, listed(&[("a", 1)]))],
            names(&["a"]),
        ),
        (
            Some(new),
            BackupCommand::List,
            vec![("list", new, listed(&[("b", 1)])), ("list", old, absent())],
            names(&["b"]),
        ),
        (
            Some(new),
            BackupCommand::List,
            vec![
                ("list", new, listed(&[])),
                ("list", old, failed("FORBIDDEN")),
            ],
            names(&[]),
        ),
        (
            Some(new),
            BackupCommand::List,
            vec![("list", new, absent()), ("list", old, absent())],
            Err("NOT_FOUND"),
        ),
        // Not known is not the same as not there.
        (
            Some(new),
            BackupCommand::List,
            vec![
                ("list", new, listed(&[("b", 1)])),
                ("list", old, failed("NETWORK")),
            ],
            Err("NETWORK"),
        ),
        (
            Some(new),
            BackupCommand::List,
            vec![("list", new, failed("AUTH"))],
            Err("AUTH"),
        ),
        (
            Some("/own/"),
            BackupCommand::List,
            vec![("list", "/own/", listed(&[("c", 1)]))],
            names(&["c"]),
        ),
        // A file is used and deleted where it is.
        (
            Some(new),
            get("moke_a"),
            vec![("list", new, listed(&[])), ("get", old, body())],
            Ok(json!("text")),
        ),
        (
            Some(new),
            get("moke_a"),
            vec![
                ("list", new, listed(&[("moke_a", 1)])),
                ("get", new, body()),
            ],
            Ok(json!("text")),
        ),
        (
            Some(new),
            get("moke-terminal_a"),
            vec![("get", new, body())],
            Ok(json!("text")),
        ),
        (
            Some(new),
            delete("moke_a"),
            vec![("list", new, absent()), ("delete", old, SyncReply::Done)],
            Ok(Value::Null),
        ),
        (
            Some(new),
            delete("moke_a"),
            vec![("list", new, failed("NETWORK"))],
            Err("NETWORK"),
        ),
        (
            Some("/own/"),
            delete("moke_a"),
            vec![("delete", "/own/", SyncReply::Done)],
            Ok(Value::Null),
        ),
    ];
    tokio::time::timeout(Duration::from_secs(10), async {
        for (stored, command, requests, expected) in cases {
            let at = format!("{stored:?} {expected:?}");
            let mut settings = json!({"url":"https://example.invalid"});
            if let Some(dir) = stored {
                settings["directory"] = dir.into();
            }
            let mut f = Fixture::new([(Block::Sync, settings)], json!({}));
            let (result, ()) = tokio::join!(
                f.flow.backup(command, &mut f.session, Serial::default()),
                async {
                    for (kind, dir, reply) in requests {
                        let (SyncCall::Dav { config, op }, tx) = f.calls.recv().await.unwrap()
                        else {
                            panic!("{at}")
                        };
                        let asked = match op {
                            DavOp::List => "list",
                            DavOp::Get { .. } => "get",
                            DavOp::Delete { .. } => "delete",
                            _ => "other",
                        };
                        assert_eq!(asked, kind, "{at}");
                        assert_eq!(json_value(&config).unwrap()["directory"], dir, "{at}");
                        assert!(tx.send(reply).is_ok(), "{at}");
                    }
                }
            );
            let value = result
                .unwrap()
                .value
                .map_or(Value::Null, |v| json_value(&v).unwrap());
            match expected {
                Err(error) => assert_eq!(value["error"], error, "{at}"),
                Ok(expected) => {
                    let got = value.as_array().map_or(value.clone(), |rows| {
                        rows.iter().map(|row| row["name"].clone()).collect()
                    });
                    assert_eq!(got, expected, "{at}");
                }
            }
            assert!(f.calls.try_recv().is_err(), "{at}");
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn session_guards_clear_credentials_and_share_the_expected_write_buffer() {
    use zeroize::{Zeroize, ZeroizeOnDrop};
    fn guarded<T: ZeroizeOnDrop>(_: &T) {}
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new(
            [(Block::Hosts, json!([{"id":"old","password":"local"}]))],
            json!({
                "hosts":{"items":[{"id":"a","password":"secret","loginCommand":"login"}]},
                "networks":[{"name":"N","id":"net","password":"proxy"}],
                "keys":[{"id":"k","name":"K","privateKeyPem":"material","passphrase":"pass"}],
                "settings":{"extra":{"t":"s","v":"text"}}
            }),
        );
        f.preview().await;
        let view = f.flow.read_backup(&[Block::Keys], false).await.unwrap();
        let (expected, change) = f
            .flow
            .prepare_restore(
                &view,
                Block::Keys,
                json!([{"id":"k","privateKeyPem":"material"}]),
            )
            .unwrap();
        let doc = change.unwrap().bytes;
        assert!(std::ptr::eq(expected.as_ref(), doc.as_ref()));

        let file = &mut f.session.file.as_mut().unwrap().1;
        let plan = &mut f.session.preview.as_mut().unwrap().1;
        guarded(file);
        guarded(plan);
        file.zeroize();
        plan.zeroize();
        assert!(file.snapshot.hosts[0].password.is_empty());
        assert!(file.snapshot.hosts[0].login_command.is_empty());
        assert!(file.snapshot.networks[0].password.is_empty());
        assert!(file.snapshot.keys[0].passphrase.is_empty());
        assert!(file.settings["extra"]["v"].as_str().unwrap().is_empty());
        assert!(plan.local.hosts[0].password.is_empty());
        let hosts = plan.changes.hosts.as_ref().unwrap();
        assert!(hosts.removed[0].password.is_empty());
        assert!(hosts.added[0].login_command.is_empty());
        assert!(
            plan.changes.networks.as_ref().unwrap().result[0]
                .password
                .is_empty()
        );
        assert!(
            plan.changes.keys.as_ref().unwrap().added[0]
                .private_key_pem
                .is_empty()
        );
        f.finish().await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn busy_keeps_each_confirmed_cleanup_before_the_network_list_commit() {
    tokio::time::timeout(Duration::from_secs(10), async {
        // Interrupt the final list read, preparation of the next identity,
        // or the list read after both cleanups. Also check normal completion.
        for (total, interrupt_after) in [(1, 1), (2, 1), (2, 2), (2, 0)] {
            let mut rows = vec![
                json!({"id":"a","name":"A","kind":"TAILSCALE","revision":4}),
                json!({"id":"b","name":"B","kind":"TAILSCALE","revision":4}),
            ];
            rows.truncate(total);
            let mut f = Fixture::new(
                [
                    (Block::Hosts, json!([{"id":"h","persistence":"TMUX"}])),
                    (Block::Networks, json!(rows)),
                ],
                json!({"keys":[{"id":"k","name":"K","privateKeyPem":"material"}]}),
            );
            f.preview().await;
            let store = &f.flow.store;
            let verify = f.verified_write();
            let count = if interrupt_after == 0 {
                total
            } else {
                interrupt_after
            };
            let cleared = &["a", "b"][..count];
            let (result, pending) = tokio::join!(
                f.flow.backup(apply(), &mut f.session, Serial::default()),
                async {
                    for (i, expected) in cleared.iter().enumerate() {
                        let (network, reply) = f.cleanup.recv().await.unwrap();
                        assert_eq!(&network, expected);
                        let done = NetworkCleanupResult::Cleared { logged_out: true };
                        if i + 1 == interrupt_after {
                            assert_eq!(store.submit(id(1), id(3), verify), Admission::Accepted);
                            let resolve = f.resolve.recv().await.unwrap();
                            assert_eq!(
                                store.result(id(1), id(3)).await.unwrap().status,
                                StoreStatus::Unavailable
                            );
                            reply.send(done).unwrap();
                            return Some(resolve);
                        }
                        reply.send(done).unwrap();
                    }
                    None
                }
            );
            let result = result.unwrap();
            let report = json_value(&result.value.unwrap()).unwrap();
            let steps = &report["steps"];
            let network = &steps["networks"];
            if let Some(resolve) = pending {
                assert_eq!(result.status, StoreStatus::Busy);
                assert_eq!(report["abortedAt"], "networks");
                assert_eq!(network["step"], "Partial");
                assert_eq!(network["clearedIdentities"], json!(cleared));
                assert_eq!(network["clearedNames"], json!(&["A", "B"][..count]));
                assert_eq!(network["listCommitConfirmed"], false);
                assert_eq!(steps.as_object().unwrap().len(), 1);
                let stored = f.flow.backend.disk.lock().unwrap().docs[&Block::Networks].clone();
                assert_eq!(stored.as_array().unwrap().len(), total);
                for (i, row) in rows.iter().enumerate() {
                    assert_eq!(stored[i]["id"], row["id"]);
                    assert_eq!(stored[i]["revision"], if i < count { 5 } else { 4 });
                }
                assert!(f.cleanup.try_recv().is_err());
                assert!(f.calls.try_recv().is_err());
                resolve.send(()).unwrap();
                store
                    .view(id(1), vec![Block::Trust], true, false)
                    .await
                    .unwrap();
            } else {
                assert_eq!(result.status, StoreStatus::Saved);
                assert_eq!(network, &json!({"step":"Committed","reason":null}));
                assert_eq!(steps["keys"]["step"], "Committed");
                assert_eq!(
                    f.flow.backend.disk.lock().unwrap().docs[&Block::Networks],
                    json!([])
                );
            }
            f.finish().await;
        }
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn a_failed_network_list_names_what_was_logged_out_before_it() {
    tokio::time::timeout(Duration::from_secs(10), async {
        use StoreReply::*;
        for (reply, reason) in [
            (Io, "Cleanup"),
            (SealFailed, "Cleanup"),
            (Unreadable, "Cleanup"),
            (Conflict, "Stale"),
        ] {
            // Whether this device had an identity of the first network to clear.
            for identity in [true, false] {
                let rows = json!([
                    {"id":"a","name":"A","kind":"TAILSCALE"},
                    {"id":"b","name":"B","kind":"PROXY"}
                ]);
                let mut f = Fixture::new(
                    [(Block::Networks, rows)],
                    json!({"keys":[{"id":"k","name":"K","privateKeyPem":"material"}]}),
                );
                f.preview().await;
                let disk = f.flow.backend.disk.clone();
                disk.lock().unwrap().refuse_removal = Some(reply.clone());
                let (result, ()) = tokio::join!(
                    f.flow.backup(apply(), &mut f.session, Serial::default()),
                    async {
                        // A running proxy is stopped, which clears nothing either.
                        for (expected, cleared) in [("a", identity), ("b", true)] {
                            let (network, tx) = f.cleanup.recv().await.unwrap();
                            assert_eq!(network, expected);
                            tx.send(if cleared {
                                NetworkCleanupResult::Cleared { logged_out: true }
                            } else {
                                NetworkCleanupResult::Absent
                            })
                            .unwrap();
                        }
                    }
                );
                let steps = steps(result);
                let step = &steps["networks"];
                let partly = identity || reason == "Stale";
                assert_eq!(step["step"], if partly { "Partial" } else { "Failed" });
                assert_eq!(
                    step["reason"],
                    if partly { json!(reason) } else { Value::Null }
                );
                if identity {
                    assert_eq!(step["listCommitConfirmed"], false);
                    assert_eq!(step["clearedIdentities"], json!(["a"]));
                    assert_eq!(step["clearedNames"], json!(["A"]));
                } else {
                    assert!(step.get("clearedNames").is_none());
                }
                // The list is still there, and the other categories go on.
                let saved = disk.lock().unwrap().docs[&Block::Networks].clone();
                assert_eq!(saved.as_array().unwrap().len(), 2);
                assert_eq!(steps["keys"]["step"], "Committed");
                f.finish().await;
            }
        }
    })
    .await
    .unwrap()
}

// Inspect fields at the end of zeroization while the allocation is still live.
// The probe is scoped to the upload future, not to other sessions or tests.
tokio::task_local! {
    static WIPED_UPLOADS: std::cell::Cell<(usize, bool)>;
}

pub(super) fn after_wipe(bundle: &Bundle) {
    let _ = WIPED_UPLOADS.try_with(|observed| {
        assert!(bundle.snapshot.hosts[0].password.is_empty());
        assert!(bundle.snapshot.keys[0].private_key_pem.is_empty());
        if !bundle.settings.is_null() {
            assert_eq!(bundle.settings["extra"]["v"], "");
        }
        observed.set((observed.get().0 + 1, !bundle.settings.is_null()));
    });
}

#[tokio::test(start_paused = true)]
async fn upload_wipes_its_snapshot_on_preparation_failure_or_cancellation() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for case in ["preferences", "device", "cancel", "timestamp"] {
            let mut f = Fixture::new(
                [
                    (
                        Block::Sync,
                        json!({"url":"https://example.invalid","directory":"/own/"}),
                    ),
                    (Block::Hosts, json!([{"id":"h","password":"secret"}])),
                    (
                        Block::Keys,
                        json!([{"id":"k","name":"key","privateKeyPem":"material"}]),
                    ),
                ],
                json!({}),
            );
            let (result, ()) = tokio::join!(
                WIPED_UPLOADS.scope(std::cell::Cell::new((0, false)), async {
                    let result = f.flow.upload().await;
                    assert_eq!(
                        WIPED_UPLOADS.with(std::cell::Cell::get),
                        (1, case != "preferences"),
                        "missing wipe on {case}"
                    );
                    result
                }),
                async {
                    let (SyncCall::PrefsExport, tx) = f.calls.recv().await.unwrap() else {
                        panic!()
                    };
                    if case == "preferences" {
                        drop(tx);
                        return;
                    }
                    assert!(
                        tx.send(SyncReply::Exported {
                            values: bytes(json!({"extra":{"t":"s","v":"command"}})),
                            language: String::new(),
                        })
                        .is_ok()
                    );
                    let (SyncCall::DeviceInfo, mut tx) = f.calls.recv().await.unwrap() else {
                        panic!()
                    };
                    match case {
                        "cancel" => {
                            f.cancel.send(true).unwrap();
                            tx.closed().await;
                        }
                        "timestamp" => assert!(
                            tx.send(SyncReply::Device {
                                version: String::new(),
                                platform: String::new(),
                                device: String::new(),
                                created_at: "invalid".into()
                            })
                            .is_ok()
                        ),
                        _ => drop(tx),
                    }
                }
            );
            let expected = match case {
                "cancel" => StoreStatus::Cancelled,
                "timestamp" => StoreStatus::Invalid,
                _ => StoreStatus::Io,
            };
            assert_eq!(result.err(), Some(expected));
            assert!(f.calls.try_recv().is_err());
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn flow_steps_reject_restored_values_with_a_new_revision() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for (name, first, second, other) in [
            (
                Block::Trust,
                json!({"entry":"a"}),
                json!({}),
                json!({"entry":"old"}),
            ),
            (
                Block::Layout,
                json!({"groupOrder":["a"]}),
                json!({"groupOrder":["b"]}),
                json!({"groupOrder":["old"]}),
            ),
        ] {
            let f = Fixture::new([(name, first.clone())], json!({}));
            let names = [Block::Networks, name];
            let original = f.flow.read_backup(&names, false).await.unwrap();
            let stale = original.document(name, bytes(other)).unwrap();
            f.flow
                .write_restore(&original, name, second, None)
                .await
                .unwrap();
            let live = f.flow.read_backup(&names, false).await.unwrap();
            f.flow
                .write_restore(&live, name, first, None)
                .await
                .unwrap();
            let latest = f.flow.read_backup(&names, false).await.unwrap();
            assert_eq!(original.raw(name), latest.raw(name));
            assert_ne!(original.block(name).revision, latest.block(name).revision);
            assert_eq!(
                f.flow.step(&original, None, Some(stale)).await.err(),
                Some(StoreStatus::Conflict)
            );
            assert_eq!(f.flow.backend.disk.lock().unwrap().writes, [name, name]);
            f.finish().await;
        }
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn duplicate_uses_the_committed_source_without_copying_runtime_state() {
    tokio::time::timeout(Duration::from_secs(5), async {
        let f = Fixture::new(
            [(
                Block::Hosts,
                json!([{
                    "id":"h","label":"original","password":"material","lastConnectedAt":5,
                    "persistence":"TMUX","tmuxSessionName":"remembered","tmuxTargetStamp":"stamp"
                }]),
            )],
            json!({}),
        );
        let store = &f.flow.store;
        let duplicate = |source: &str| StoreEdit::HostDuplicate {
            source: source.into(),
            id: "copy".into(),
            suffix: "duplicate".into(),
        };
        assert_eq!(
            store.submit(id(1), id(3), duplicate("missing")),
            Admission::Accepted
        );
        assert_eq!(
            store.result(id(1), id(3)).await.unwrap().status,
            StoreStatus::Missing
        );
        assert_eq!(
            store.submit(id(1), id(4), duplicate("h")),
            Admission::Accepted
        );
        let result = store.result(id(1), id(4)).await.unwrap();
        assert_eq!(result.status, StoreStatus::Saved);
        let row = json_value(&result.value.unwrap()).unwrap();
        assert_eq!(row["label"], "original duplicate");
        assert_eq!(row["password"], "material");
        assert_eq!(row["lastConnectedAt"], 0);
        assert_eq!(row["tmuxSessionName"], "");
        assert_eq!(row["tmuxTargetStamp"], "");
        f.finish().await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn cancelled_restore_holds_removal_until_physical_resolution() {
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut f = Fixture::new(
            [(
                Block::Networks,
                json!([{"id":"a","name":"A","kind":"PROXY"}]),
            )],
            json!({}),
        );
        f.preview().await;
        {
            let apply = f.flow.backup(apply(), &mut f.session, Serial::default());
            tokio::pin!(apply);
            let resolve = tokio::select! {
                _=&mut apply=>panic!("early completion"),
                resolve=async {
                    let (_, reply) = f.cleanup.recv().await.unwrap();
                    f.flow.backend.disk.lock().unwrap().lose_network = true;
                    reply.send(NetworkCleanupResult::Absent).unwrap();
                    f.resolve.recv().await.unwrap()
                }=>resolve,
            };
            f.cancel.send_replace(true);
            tokio::select! {
                biased;
                _=&mut apply=>panic!("released before resolution"),
                _=std::future::ready(())=>{}
            }
            resolve.send(()).unwrap();
            assert!(matches!(apply.await, Err(StoreStatus::Cancelled)));
        }
        f.finish().await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn restore_releases_removals_at_the_network_decision() {
    tokio::time::timeout(Duration::from_secs(10), async {
        for abandon in [true, false] {
            let mut f = Fixture::new(
                [(Block::Networks, json!([{"id":"a","name":"A","kind":"PROXY"},{"id":"b","name":"B","kind":"PROXY"}]))],
                json!({"hosts":{"items":[{"id":"h"}]}}),
            );
            f.preview().await;
            let disk=f.flow.backend.disk.clone();
            let store=&f.flow.store;
            let port=&f.flow.port;
            let net=&port.network;
            assert_eq!(net.open(crate::network::Bind {
                root: id(99),
                bridge: Arc::new(crate::network::fake::FakeBridge::new()),
                catalog: Arc::new(crate::network::NoCatalog),
                clock: port.clock.clone(),
                lineage: port.lineage.clone(),
                handle: port.handle.clone(),
                model: String::new(),
                instance: port.instance(),
            }), Admission::Accepted);
            let (result,())=tokio::join!(
                f.flow.backup(apply(), &mut f.session, Serial::default()),
                async {
                    let (a,tx)=f.cleanup.recv().await.unwrap();
                    assert_eq!(a,"a");
                    tx.send(NetworkCleanupResult::Absent).unwrap();
                    let (b,tx)=f.cleanup.recv().await.unwrap();
                    assert_eq!(b,"b");
                    assert!(net.fenced("a") && net.fenced("b"));
                    assert!(disk.lock().unwrap().released.is_empty());
                    if abandon {
                        let rename=StoreEdit::NetworkPut {
                            entry:bytes(json!({"id":"a","name":"renamed","kind":"PROXY"})),editing:true,
                        };
                        assert_eq!(store.submit(id(1),id(3),rename), Admission::Accepted);
                        assert_eq!(store.result(id(1),id(3)).await.unwrap().status,StoreStatus::Saved);
                        disk.lock().unwrap().lose_layout=true;
                        let fold=StoreEdit::LayoutSet {order:None,collapsed:Some(vec!["g".into()])};
                        assert_eq!(store.submit(id(1),id(4),fold),Admission::Accepted);
                        let resolve=f.resolve.recv().await.unwrap();
                        let (gate,reload)=oneshot::channel();
                        disk.lock().unwrap().layout_reload=Some(gate);
                        resolve.send(()).unwrap();
                        let resume=reload.await.unwrap();
                        let (signal, released) = oneshot::channel();
                        disk.lock().unwrap().released_signal = Some(signal);
                        disk.lock().unwrap().lose_release=true;
                        tx.send(NetworkCleanupResult::Absent).unwrap();
                        // Neither a lost acknowledgement nor a parked host step can retain A.
                        tokio::time::timeout(Duration::from_secs(3),released).await.expect("still paused behind layout").unwrap();
                        assert_eq!(disk.lock().unwrap().released,[2,2]);
                        assert!(!net.fenced("a") && !net.fenced("b"));
                        resume.send(()).unwrap();
                    } else {
                        disk.lock().unwrap().lose_network=true;
                        tx.send(NetworkCleanupResult::Absent).unwrap();
                        let physical=f.resolve.recv().await.unwrap();
                        assert!(net.fenced("a") && net.fenced("b"));
                        assert!(disk.lock().unwrap().released.is_empty());
                        let mut removed=net.observe_executor("a");
                        physical.send(()).unwrap();
                        tokio::time::timeout(Duration::from_secs(3),async {
                            while removed.changed().await.is_ok() {}
                        }).await.expect("resolved network removal retained the executor");
                    }
                }
            );
            let steps=steps(result);
            assert_eq!(steps["networks"]["step"],if abandon {"Partial"} else {"Committed"});
            if !abandon {assert_eq!(disk.lock().unwrap().released,[2]);}
            assert!(!net.fenced("a") && !net.fenced("b"));
            f.finish().await;
        }
    }).await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn e15h_restoring_new_identities_requires_local_cleanup() {
    tokio::time::timeout(Duration::from_secs(60), restore_new_identities())
        .await
        .unwrap();
}

async fn restore_new_identities() {
    use crate::network::{
        Bind,
        bridge::{NetCall::*, NetReply},
        fake::FakeBridge,
    };

    for problem in ["proxy", "write", "delete", "listing"] {
        let mut f = Fixture::new(
            [],
            json!({"networks":[
                {"id":"x","name":"X","kind":"TAILSCALE"},
                {"id":"y","name":"Y","kind":"TAILSCALE"}
            ]}),
        );
        let port = f.flow.port.clone();
        let disk = f.flow.backend.disk.clone();
        disk.lock().unwrap().runtime = Some(Arc::new(host::Host {
            port: port.clone(),
            root: id(1),
        }));
        let bridge = Arc::new(FakeBridge::new());
        let root = id(99);
        assert_eq!(
            port.network.open(Bind {
                root,
                bridge: bridge.clone(),
                catalog: f.flow.store.network_catalog(&port).unwrap(),
                clock: port.clock.clone(),
                lineage: port.lineage.clone(),
                handle: port.handle.clone(),
                model: String::new(),
                instance: port.instance(),
            }),
            Admission::Accepted
        );
        let list = bridge
            .wait(1, Duration::from_secs(2), |c| matches!(c, RetireList))
            .await
            .unwrap()[0];
        if problem == "listing" {
            f.preview().await;
            let result = f
                .flow
                .backup(apply(), &mut f.session, Serial::default())
                .await;
            assert_eq!(steps(result)["networks"]["reason"], "Cleanup");
            assert!(!disk.lock().unwrap().docs.contains_key(&Block::Networks));
        }
        bridge.reply(list, NetReply::Ids(vec![]));
        let identities = bridge
            .wait(1, Duration::from_secs(2), |c| matches!(c, IdentityList))
            .await
            .unwrap()[0];
        bridge.reply(identities, NetReply::Ids(vec!["x".into()]));
        assert!(port.network.listed().await);
        let mut sent = bridge.subscribe();
        let mut seen = 2;
        let mut eviction = None;
        let mut keep = None;
        if problem == "proxy" {
            let proxy = json!({"id":"x","name":"X","kind":"PROXY"});
            let expected = route_network(
                &edit::draft::<RestoreNetwork>(&bytes(proxy.clone()))
                    .unwrap()
                    .record,
            );
            let store = &f.flow.store;
            for (serial, command) in [
                (
                    7,
                    StoreEdit::NetworkPut {
                        entry: bytes(proxy),
                        editing: false,
                    },
                ),
                (8, StoreEdit::NetworkDelete { expected }),
            ] {
                assert_eq!(
                    store.submit(id(1), id(serial), command),
                    Admission::Accepted
                );
                assert_eq!(
                    store.result(id(1), id(serial)).await.unwrap().status,
                    StoreStatus::Saved
                );
            }
            // Keep the old executor through the retry as well. With only a
            // marker on disk, inheriting the proxy's cache would lose it.
            keep = Some(port.network.fence("x"));
            eviction = Some(
                bridge
                    .wait(
                        1,
                        Duration::from_secs(2),
                        |c| matches!(c,Evicted {network,..} if network=="x"),
                    )
                    .await
                    .unwrap()[0],
            );
            seen += 1;
        }
        let mut state = true;
        let mut marker = false;
        for failing in [true, false] {
            if problem == "listing" && failing {
                continue;
            }
            // The original preview may no longer describe the networks
            // committed by the first, partial restore.
            f.preview().await;
            let r = f.flow.backup(apply(), &mut f.session, Serial::default());
            tokio::pin!(r);
            let result = loop {
                tokio::select! {
                    r=&mut r => break r.unwrap(),
                    changed = sent.changed() => changed.unwrap(),
                }
                for (serial, call) in bridge.calls().into_iter().skip(seen) {
                    seen += 1;
                    let answer = match call {
                        StateExists { network } => {
                            NetReply::Exists(network == "x" && state && problem != "proxy")
                        }
                        MarkerRead { network } => {
                            NetReply::Exists(network == "x" && state && problem == "proxy")
                        }
                        Evicted { .. } => NetReply::Done,
                        RetireWrite { network } if network == "x" => {
                            if failing && problem == "write" {
                                bridge.error(serial, "INTERNAL");
                                continue;
                            }
                            marker = true;
                            NetReply::Done
                        }
                        MarkerClear { network } if network == "x" && marker => NetReply::Done,
                        StateDelete { network } if network == "x" && marker => {
                            if failing && problem == "delete" {
                                bridge.error(serial, "INTERNAL");
                                continue;
                            }
                            state = false;
                            NetReply::Done
                        }
                        RetireClear { network } if network == "x" && !state => {
                            marker = false;
                            NetReply::Done
                        }
                        _ => panic!("unexpected network operation"),
                    };
                    bridge.reply(serial, answer);
                }
            };
            let output = json_value(&result.value.unwrap()).unwrap();
            assert_eq!(output["steps"]["networks"]["reason"] == "Cleanup", failing);
            let mut ids = output["needsLogin"].as_array().unwrap().clone();
            ids.sort_by_key(|id| id.to_string());
            assert_eq!(
                json!(ids),
                if failing {
                    json!(["y"])
                } else {
                    json!(["x", "y"])
                }
            );
            let networks = disk.lock().unwrap().docs[&Block::Networks].clone();
            assert_eq!(networks.as_array().unwrap().len(), ids.len());
            assert_eq!(state, failing);
            assert_eq!(marker, failing && problem == "delete");
            if let Some(serial) = eviction.take() {
                assert!(bridge.find(|c| matches!(c, RetireWrite { .. })).is_empty());
                bridge.reply(serial, NetReply::Done);
            }
        }
        drop(keep);
        assert!(
            bridge
                .find(|call| matches!(call, StartNode { .. } | Logout { .. }))
                .is_empty()
        );
        assert!(port.network.finish(root).await);
        f.finish().await;
    }
}

#[tokio::test(start_paused = true)]
async fn ordinary_control_edit_clears_only_the_replaced_identity_before_saving() {
    tokio::time::timeout(Duration::from_secs(30), control_edits(ControlEdit::Cold))
        .await
        .unwrap();
}

#[tokio::test(start_paused = true)]
async fn ordinary_control_edit_cannot_leave_an_old_identity_for_restart() {
    tokio::time::timeout(Duration::from_secs(30), control_edits(ControlEdit::Restart))
        .await
        .unwrap();
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum ControlEdit {
    Cold,
    Restart,
    OtherNetwork,
    SameNetwork,
    NewEpoch,
}

#[tokio::test(start_paused = true)]
async fn control_edit_after_stop_accepts_only_unrelated_changes() {
    for case in [
        ControlEdit::OtherNetwork,
        ControlEdit::SameNetwork,
        ControlEdit::NewEpoch,
    ] {
        tokio::time::timeout(Duration::from_secs(30), control_edits(case))
            .await
            .unwrap();
    }
}

async fn control_edits(case: ControlEdit) {
    let restart = case == ControlEdit::Restart;
    let running = !matches!(case, ControlEdit::Cold | ControlEdit::Restart);
    use crate::network::{
        Bind, LoginDraft,
        bridge::{NetCall::*, NetReply, Secret},
        fake::FakeBridge,
    };
    use moke_domain::network::login::Flow as Shown;
    const A: &str = "https://a.example";
    const B: &str = "https://b.example";
    let row = |control: &str| json!({"id":"x","kind":"TAILSCALE","name":"X","controlUrl":control});
    let mut docs = json!([row(A)]);
    let mut state = true;
    let mut marker = false;
    for boot in 0..=usize::from(restart) {
        let f = Fixture::new([(Block::Networks, docs.clone())], json!({}));
        let port = &f.flow.port;
        let store = &f.flow.store;
        let disk = f.flow.backend.disk.clone();
        disk.lock().unwrap().runtime = Some(Arc::new(host::Host {
            port: port.clone(),
            root: id(1),
        }));
        let bridge = Arc::new(FakeBridge::new());
        let net = &port.network;
        let root = id(99);
        assert_eq!(
            net.open(Bind {
                root,
                bridge: bridge.clone(),
                catalog: store.network_catalog(port).unwrap(),
                clock: port.clock.clone(),
                lineage: port.lineage.clone(),
                handle: port.handle.clone(),
                model: String::new(),
                instance: port.instance()
            }),
            Admission::Accepted
        );
        let mut sent = bridge.subscribe();
        let mut seen = 0;
        for (serial, control) in if boot == 0 {
            vec![(3, A), (4, B)]
        } else {
            vec![(3, B)]
        } {
            let saving = async {
                assert!(net.listed().await);
                if running && control == B {
                    // A login that was given up leaves its node running.
                    let draft = LoginDraft {
                        entry: bytes(row(A)),
                        editing: true,
                        auth_key: Secret::default(),
                    };
                    let steps = store.login_steps().unwrap();
                    assert_eq!(net.login(steps, draft).await.status, StoreStatus::Unchanged);
                    let mut after = 0;
                    loop {
                        let changes = net.changes(after).await;
                        after = changes.version;
                        let login = changes.networks[0].login;
                        if login.is_some_and(|l| matches!(l.flow, Shown::Browser { .. })) {
                            break;
                        }
                    }
                    net.cancel_login("x");
                }
                assert_eq!(
                    store.submit(
                        id(1),
                        id(serial),
                        StoreEdit::NetworkPut {
                            entry: bytes(row(control)),
                            editing: true
                        }
                    ),
                    Admission::Accepted
                );
                store.result(id(1), id(serial)).await.unwrap()
            };
            tokio::pin!(saving);
            let result = loop {
                tokio::select! {
                    result=&mut saving=>break result,
                    changed=sent.changed()=>changed.unwrap(),
                }
                for (serial, call) in bridge.calls().into_iter().skip(seen) {
                    seen += 1;
                    let reply = match call {
                        RetireList => NetReply::Ids(vec![]),
                        IdentityList => {
                            NetReply::Ids(if state { vec!["x".into()] } else { vec![] })
                        }
                        MarkerRead { .. } => NetReply::Exists(false),
                        StateExists { .. } => NetReply::Exists(state),
                        StartNode { .. } if running => NetReply::Done,
                        Status { .. } if running => NetReply::Json(
                            r#"{"state":"NeedsLogin","haveNodeKey":false,"leases":0}"#.into(),
                        ),
                        LoginUrl { .. } if running => NetReply::Text("page".into()),
                        Stop { .. } if running => {
                            assert!(net.fenced("x"));
                            let change = match case {
                                ControlEdit::OtherNetwork => StoreEdit::NetworkPut {
                                    entry: bytes(json!({"id":"y","kind":"TAILSCALE","name":"Y"})),
                                    editing: false,
                                },
                                ControlEdit::SameNetwork => StoreEdit::NetworkPut {
                                    entry: bytes(
                                        json!({"id":"x","kind":"TAILSCALE","name":"new","controlUrl":A}),
                                    ),
                                    editing: true,
                                },
                                ControlEdit::NewEpoch => StoreEdit::EpochAdvance {
                                    network: "x".into(),
                                },
                                _ => unreachable!(),
                            };
                            assert_eq!(store.submit(id(1), id(7), change), Admission::Accepted);
                            assert_eq!(
                                store.result(id(1), id(7)).await.unwrap().status,
                                StoreStatus::Saved
                            );
                            NetReply::Done
                        }
                        RetireWrite { .. } => {
                            marker = true;
                            NetReply::Done
                        }
                        MarkerClear { .. } if marker => NetReply::Done,
                        StateDelete { .. } if marker => {
                            assert_eq!(
                                disk.lock().unwrap().docs[&Block::Networks][0]["controlUrl"],
                                A
                            );
                            assert!(net.fenced("x"));
                            state = false;
                            NetReply::Done
                        }
                        RetireClear { .. } if !state => {
                            marker = false;
                            NetReply::Done
                        }
                        Evicted { .. } => NetReply::Done,
                        _ => panic!("unexpected operation during local reset"),
                    };
                    bridge.reply(serial, reply);
                }
            };
            docs = disk.lock().unwrap().docs[&Block::Networks].clone();
            if running && control == B {
                assert_eq!(bridge.find(|c| matches!(c, Stop { .. })).len(), 1);
                if case != ControlEdit::OtherNetwork {
                    assert_eq!(result.status, StoreStatus::Conflict);
                    assert_eq!(docs[0]["controlUrl"], A);
                    assert!(state && !marker);
                    assert!(bridge.find(|c| matches!(c, RetireWrite { .. })).is_empty());
                    continue;
                }
                assert_eq!(docs[1]["id"], "y");
            }
            assert!(
                matches!(result.status, StoreStatus::Saved | StoreStatus::Unchanged),
                "{case:?}: {:?}",
                result.status
            );
            assert_eq!(docs[0]["controlUrl"], control);
            assert!(!marker);
            if !restart || boot == 1 || control == A {
                assert_eq!(state, control == A);
            }
        }
        assert!(net.finish(root).await);
        f.finish().await;
    }
}

mod login;
