// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Logins the kernel owns, over the real storage flows and executors.

use super::*;
use crate::network::{
    Bind, LoginDraft, NetworkView,
    bridge::{NetCall, NetReply, Secret},
    fake::FakeBridge,
};
use moke_domain::network::codes::Recovery;
use moke_domain::network::login::Flow as Shown;
use moke_domain::network::view::{Preflight, TailnetPhase};
use std::collections::HashSet;

const LIMIT: Duration = Duration::from_secs(120);
const NET: u64 = 99;
const PAGE: &str = "https://login.example/page";

type Policy = Box<dyn Fn(&NetCall) -> bool + Send>;

/// Storage flows and network executors on one port. The bridge answers at
/// once except for the calls held back; no node ever finishes its login.
struct Joined {
    f: Fixture,
    bridge: Arc<FakeBridge>,
    held: Arc<Mutex<Policy>>,
    answered: Arc<Mutex<HashSet<u64>>>,
}

fn reply(call: &NetCall) -> NetReply {
    match call {
        NetCall::Status { .. } => {
            NetReply::Json(r#"{"state":"NeedsLogin","haveNodeKey":false,"leases":0}"#.into())
        }
        NetCall::LoginUrl { .. } => NetReply::Text(PAGE.into()),
        NetCall::Leases { .. } => NetReply::Count(0),
        NetCall::MarkerRead { .. } => NetReply::Exists(false),
        NetCall::StateExists { .. } => NetReply::Exists(true),
        NetCall::RetireList | NetCall::IdentityList => NetReply::Ids(vec![]),
        _ => NetReply::Done,
    }
}

fn tailnet(id: &str, control: &str) -> Value {
    json!({"id":id,"kind":"TAILSCALE","name":id.to_uppercase(),"controlUrl":control})
}

impl Joined {
    async fn new(docs: impl IntoIterator<Item = (Block, Value)>) -> Self {
        let f = Fixture::new(docs, json!({}));
        let port = f.flow.port.clone();
        f.flow.backend.disk.lock().unwrap().runtime = Some(Arc::new(host::Host {
            port: port.clone(),
            root: id(1),
        }));
        let bridge = Arc::new(FakeBridge::new());
        let opened = port.network.open(Bind {
            root: id(NET),
            bridge: bridge.clone(),
            catalog: f.flow.store.network_catalog(&port).unwrap(),
            clock: port.clock.clone(),
            lineage: port.lineage.clone(),
            handle: port.handle.clone(),
            model: String::new(),
            instance: port.instance(),
        });
        assert_eq!(opened, Admission::Accepted);
        let j = Self {
            f,
            bridge,
            held: Arc::new(Mutex::new(Box::new(|_| false))),
            answered: Arc::default(),
        };
        j.respond();
        assert!(j.net().listed().await);
        j
    }

    /// Every list fails to open once the networks were listed at startup.
    async fn unreadable(docs: impl IntoIterator<Item = (Block, Value)>) -> Self {
        let j = Self::new(docs).await;
        j.f.flow.backend.disk.lock().unwrap().unreadable = true;
        let names = vec![Block::Hosts, Block::Networks, Block::Keys];
        j.f.flow.store.view(id(1), names, false, true).await;
        j
    }

    fn net(&self) -> &crate::network::Network {
        &self.f.flow.port.network
    }

    fn respond(&self) {
        let (bridge, held) = (self.bridge.clone(), self.held.clone());
        let answered = self.answered.clone();
        let mut sent = bridge.subscribe();
        tokio::spawn(async move {
            loop {
                for (serial, call) in bridge.calls() {
                    if !(held.lock().unwrap())(&call) && answered.lock().unwrap().insert(serial) {
                        bridge.reply(serial, reply(&call));
                    }
                }
                if sent.changed().await.is_err() {
                    return;
                }
            }
        });
    }

    fn hold(&self, pick: impl Fn(&NetCall) -> bool + Send + 'static) {
        *self.held.lock().unwrap() = Box::new(pick);
    }

    /// Lets the `n`-th call matching `pick`, once it was sent, go on.
    async fn release(&self, n: usize, pick: impl Fn(&NetCall) -> bool) {
        let serial = self.bridge.wait(n, LIMIT, &pick).await.unwrap()[n - 1];
        self.hold(|_| false);
        if self.answered.lock().unwrap().insert(serial) {
            self.bridge.reply(serial, NetReply::Done);
        }
    }

    fn login(&self, entry: Value, editing: bool) -> tokio::task::JoinHandle<StoreResult> {
        let net = self.net().clone();
        let steps = self.f.flow.store.login_steps().unwrap();
        let draft = LoginDraft {
            entry: bytes(entry),
            editing,
            auth_key: Secret::default(),
        };
        tokio::spawn(async move { net.login(steps, draft).await })
    }

    async fn shown(&self, pick: impl Fn(&NetworkView) -> bool) -> NetworkView {
        let watch = async {
            let mut after = 0;
            loop {
                let changes = self.net().changes(after).await;
                after = changes.version;
                if let Some(view) = changes.networks.into_iter().find(&pick) {
                    return view;
                }
            }
        };
        tokio::time::timeout(LIMIT, watch).await.unwrap()
    }

    fn starts(&self) -> Vec<String> {
        let calls = self.bridge.calls().into_iter();
        calls
            .filter_map(|(_, c)| match c {
                NetCall::StartNode { control, .. } => Some(control),
                _ => None,
            })
            .collect()
    }

    fn submit(&self, serial: u64, edit: StoreEdit) {
        let admitted = self.f.flow.store.submit(id(1), id(serial), edit);
        assert_eq!(admitted, Admission::Accepted);
    }

    async fn result(&self, serial: u64) -> StoreResult {
        let result = self.f.flow.store.result(id(1), id(serial));
        tokio::time::timeout(LIMIT, result).await.unwrap().unwrap()
    }

    async fn finish(self) {
        assert!(self.net().finish(id(NET)).await);
        self.f.finish().await;
    }
}

fn waiting(view: &NetworkView) -> bool {
    view.phase == Some(TailnetPhase::WaitingBrowser)
}

/// Saves a new network, prepares its identity and starts it, as operations
/// of the kernel's own: the host's numbers are as free as before.
#[tokio::test(start_paused = true)]
async fn e10_a_login_saves_prepares_and_starts_a_new_network() {
    let j = Joined::new([]).await;
    let first = j.net().changes(0).await;
    assert!(first.networks.is_empty());
    let form = j.login(tailnet("x", "https://a.example"), false);
    let saved = form.await.unwrap();
    assert_eq!(saved.status, StoreStatus::Saved);
    let row = json_value(saved.value.as_ref().unwrap()).unwrap();
    assert_eq!(row["id"], "x");
    let view = j.shown(waiting).await;
    assert_eq!(view.network, "x");
    assert_eq!(view.login.unwrap().flow, Shown::Browser { auto_open: 1 });
    assert_eq!(j.starts(), ["https://a.example"]);
    let page = j.net().login_url("x", 1, true).await;
    assert_eq!(page.as_deref(), Some(PAGE));
    // The route lineage moved with the save and the preparation; the
    // attempt still belongs to the record as stored.
    j.submit(2, StoreEdit::HostDelete { id: "none".into() });
    let _ = j.result(2).await;

    // Refused before anything is written.
    for bad in [
        json!({"id":"p","kind":"PROXY","name":"P"}),
        json!({"id":"y","kind":"TAILSCALE","name":"Y","controlUrl":"https://u:p@a.example"}),
        json!({"id":"y","kind":"TAILSCALE","name":"Y","controlUrl":"http://a.example"}),
        json!({"id":"y","kind":"TAILSCALE","name":"Y","controlUrl":"https://a.example:70000"}),
        json!({"id":"y","kind":"TAILSCALE","name":"Y","controlUrl":"https://a.example","deviceName":"a.b"}),
    ] {
        let refused = j.login(bad, false).await.unwrap();
        assert_eq!(refused.status, StoreStatus::Invalid);
    }
    // A change of the stored list alone reaches a subscriber.
    let version = j.net().changes(0).await.version;
    let entry = bytes(json!({"id":"p","kind":"PROXY","name":"P","proxyHost":"proxy.example"}));
    j.submit(
        3,
        StoreEdit::NetworkPut {
            entry,
            editing: false,
        },
    );
    assert_eq!(j.result(3).await.status, StoreStatus::Saved);
    let changes = tokio::time::timeout(LIMIT, j.net().changes(version)).await;
    assert_eq!(changes.unwrap().networks.len(), 2);
    // Two logins at once are two operations.
    let forms = ["y", "z"].map(|id| j.login(tailnet(id, "https://a.example"), false));
    for form in forms {
        let saved = tokio::time::timeout(LIMIT, form).await.unwrap();
        assert_eq!(saved.unwrap().status, StoreStatus::Saved);
    }
    // A save the store refuses is the form's to show.
    let refused = j
        .login(tailnet("gone", "https://a.example"), true)
        .await
        .unwrap();
    assert_eq!(refused.status, StoreStatus::Missing);
    let all = j.net().changes(0).await.networks;
    assert_eq!(all.len(), 4);
    j.finish().await;
}

/// The preparation waits its turn behind a logout of the same network. A
/// cancel does not wait with it, and the turn, when it comes, prepares
/// nothing.
#[tokio::test(start_paused = true)]
async fn e11_a_cancel_does_not_queue_behind_a_storage_flow() {
    let row = tailnet("x", "https://a.example");
    let j = Joined::new([(Block::Networks, json!([row.clone()]))]).await;
    let _ = j.login(row.clone(), true).await.unwrap();
    j.shown(waiting).await;
    j.hold(|c| matches!(c, NetCall::Stop { .. }));
    let expected = {
        let docs = j.f.flow.backend.disk.lock().unwrap().docs[&Block::Networks][0].clone();
        route_network(&edit::draft::<RestoreNetwork>(&bytes(docs)).unwrap().record)
    };
    let logout = StoreEdit::NetworkLogout {
        expected,
        preview: None,
    };
    j.submit(5, logout);
    let stopping = |c: &NetCall| matches!(c, NetCall::Stop { .. });
    j.bridge.wait(1, LIMIT, stopping).await.unwrap();
    // The logout ended the login that waited for the browser before it did
    // anything else.
    let shown = j.f.flow.backend.disk.lock().unwrap().login_when_revoked;
    assert_eq!(shown, Some(None));

    let row = j.f.flow.backend.disk.lock().unwrap().docs[&Block::Networks][0].clone();
    let saved = j.login(row, true).await.unwrap();
    assert!(matches!(
        saved.status,
        StoreStatus::Saved | StoreStatus::Unchanged
    ));
    let busy = j.shown(|v| v.login.is_some()).await;
    assert_eq!(busy.login.unwrap().flow, Shown::Busy);
    j.net().cancel_login("x");
    let view = j.shown(|v| v.login.is_none()).await;
    assert_eq!(view.network, "x");
    assert_eq!(j.bridge.find(stopping).len(), 1);
    let store = &j.f.flow.store;
    let epoch = |view: StoreView| view.epoch("x");
    let before = epoch(store.view(id(1), vec![], false, false).await.unwrap());
    j.release(1, stopping).await;
    assert_eq!(j.result(5).await.status, StoreStatus::Saved);
    tokio::time::advance(Duration::from_secs(5)).await;
    j.submit(6, StoreEdit::HostDelete { id: "none".into() });
    let _ = j.result(6).await;
    let after = epoch(store.view(id(1), vec![], false, false).await.unwrap());
    assert_eq!(before, after);
    assert_eq!(j.starts().len(), 1);
    j.finish().await;
}

/// A login that also changes the control server retires the old identity
/// from within its save, and goes on with the new one. What the old one
/// left says nothing about it.
#[tokio::test(start_paused = true)]
async fn e11_a_login_that_changes_the_control_server_survives_its_own_save() {
    let old = tailnet("x", "https://a.example");
    let j = Joined::new([(Block::Networks, json!([old.clone()]))]).await;
    let _ = j.login(old, true).await.unwrap();
    j.shown(waiting).await;
    j.net().cancel_login("x");
    let saved = j
        .login(tailnet("x", "https://b.example"), true)
        .await
        .unwrap();
    assert_eq!(saved.status, StoreStatus::Saved);
    let view = j
        .shown(|v| v.login.is_some_and(|l| l.attempt == 2) && waiting(v))
        .await;
    assert!(view.running);
    assert_eq!(j.starts(), ["https://a.example", "https://b.example"]);
    let deleted = j.bridge.find(|c| matches!(c, NetCall::StateDelete { .. }));
    assert_eq!(deleted.len(), 1);
    j.finish().await;
}

/// The check before connecting reads the stored route itself. A list that
/// cannot be read is not one the host is missing from.
#[tokio::test(start_paused = true)]
async fn e12_the_check_before_connecting_reads_the_stored_route() {
    let j = Joined::new([
        (Block::Networks, json!([tailnet("x", "https://a.example")])),
        (
            Block::Hosts,
            json!([
                {"id":"plain","host":"server.example","username":"u"},
                {"id":"via","host":"server.example","username":"u","networkId":"x"},
                {"id":"lost","host":"server.example","username":"u","networkId":"gone"}
            ]),
        ),
    ])
    .await;
    for (host, want) in [
        ("plain", Preflight::Ok),
        ("via", Preflight::NeedsLogin { expired: false }),
        ("lost", Preflight::Refused(Recovery::EditHost)),
        ("none", Preflight::Refused(Recovery::EditHost)),
    ] {
        let (answer, _) = j.net().preflight(host).await;
        assert_eq!(answer, want, "{host}");
    }
    assert!(j.starts().is_empty());
    // Without the store there is no route to judge.
    assert!(j.net().finish(id(NET)).await);
    let (answer, _) = j.net().preflight("plain").await;
    assert_eq!(answer, Preflight::Refused(Recovery::Retry));
    j.f.finish().await;
}

/// The check does not wait for a write whose outcome is still unknown. Only
/// a host that needs the list written is told that it is loading.
#[tokio::test(start_paused = true)]
async fn e12_an_unresolved_write_holds_no_check_up() {
    let hosts = json!([{"id":"plain"}, {"id":"routed","networkId":"p"}]);
    let mut j = Joined::new([(Block::Hosts, hosts)]).await;
    j.f.flow.backend.disk.lock().unwrap().lose_network = true;
    let entry = bytes(json!({"id":"p","kind":"PROXY","name":"P","proxyHost":"proxy.example"}));
    let editing = false;
    j.submit(2, StoreEdit::NetworkPut { entry, editing });
    let resolve = j.f.resolve.recv().await.unwrap();
    let loading = Preflight::Refused(Recovery::Retry);
    for (host, answer) in [("plain", Preflight::Ok), ("routed", loading)] {
        let check = tokio::time::timeout(LIMIT, j.net().preflight(host)).await;
        assert_eq!(check.unwrap().0, answer, "{host}");
    }
    resolve.send(()).unwrap();
    j.finish().await;
}

/// A list that could not be read once is read again by whoever asks next.
/// Nobody else has to refresh it: neither a check nor a subscriber already
/// waiting stays with the failure.
#[tokio::test(start_paused = true)]
async fn e12_an_unreadable_list_is_read_again() {
    let hosts = json!([{"id":"plain","host":"server.example","username":"u"}]);
    let j = Joined::unreadable([(Block::Networks, json!([])), (Block::Hosts, hosts)]).await;
    for _ in 0..2 {
        let (answer, decision) = j.net().preflight("plain").await;
        assert_eq!(answer, Preflight::Refused(Recovery::Retry));
        let unreadable = moke_domain::RouteDecision::Unreadable {
            catalog: moke_domain::RouteCatalogKind::Hosts,
        };
        assert_eq!(decision, unreadable);
    }
    let net = j.net().clone();
    let waiting = tokio::spawn(async move { net.changes(0).await });
    tokio::time::advance(Duration::from_secs(3)).await;
    assert!(!waiting.is_finished());
    j.f.flow.backend.disk.lock().unwrap().unreadable = false;
    let changes = tokio::time::timeout(LIMIT, waiting).await.unwrap().unwrap();
    assert!(changes.networks.is_empty());
    assert_eq!(j.net().preflight("plain").await.0, Preflight::Ok);
    j.finish().await;
}
