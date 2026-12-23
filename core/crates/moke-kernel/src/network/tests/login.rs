// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Login attempts the kernel owns, and what views are told.

use super::*;
use crate::network::{Changes, LoginDraft, LoginError, LoginSteps, NetworkView};
use crate::store::{StoreBytes, StoreResult, StoreStatus};
use moke_domain::network::codes::Recovery;
use moke_domain::network::login::{Flow, LIFETIME, SAMPLE_EVERY};
use moke_domain::network::machine::{Marker, NodeState};
use moke_domain::network::view::{Preflight, TailnetPhase};
use moke_domain::{
    EffectiveTarget, MissingReference, RouteAuth, RouteDecision, RouteEndpoint, RouteHost,
    RouteNetwork, RouteNetworkConfig,
};
use std::task::{Context, Poll, Waker};
use tokio::sync::{oneshot, watch};
use tokio::time::{Instant, advance};

pub(super) const PAGE: &str = "https://login.example/page";

fn route_network(config: &Config) -> RouteNetwork {
    RouteNetwork {
        id: config.network.clone(),
        revision: config.revision,
        config: match config.control() {
            Some(control) => RouteNetworkConfig::Tailscale {
                control_url: control.into(),
            },
            None => RouteNetworkConfig::Proxy {
                proxy_type: "socks5".into(),
                host: "proxy.example".into(),
                port: 1080,
            },
        },
    }
}

pub(super) fn route_through(host: &str, network: Option<Config>) -> RouteDecision {
    let Some(network) = network else {
        return RouteDecision::Missing {
            kind: MissingReference::Network,
            target_host_id: None,
        };
    };
    RouteDecision::Ready {
        target: EffectiveTarget {
            host: RouteHost {
                id: host.into(),
                endpoint: RouteEndpoint {
                    address: "server.example".into(),
                    port: 22,
                    username: "user".into(),
                },
                telnet: false,
                use_mosh: false,
                auth: RouteAuth::Password,
                jump_id: String::new(),
                network_id: network.network.clone(),
            },
            jump: None,
            network: Some(route_network(&network)),
        },
    }
}

/// The storage steps of a login. Each waits for the test unless `auto`.
pub(super) struct Steps {
    catalog: Arc<TestCatalog>,
    auto: bool,
    asked: watch::Sender<Vec<&'static str>>,
    waiting: Mutex<Vec<(&'static str, oneshot::Sender<StoreResult>)>>,
}

impl Steps {
    pub(super) fn new(catalog: &Arc<TestCatalog>, auto: bool) -> Arc<Self> {
        Arc::new(Self {
            catalog: catalog.clone(),
            auto,
            asked: watch::Sender::new(Vec::new()),
            waiting: Mutex::default(),
        })
    }

    fn step(&self, name: &'static str, done: StoreResult) -> super::super::Boxed<'_, StoreResult> {
        self.asked.send_modify(|all| all.push(name));
        if self.auto {
            return Box::pin(async { done });
        }
        let (tx, rx) = oneshot::channel();
        self.waiting.lock().unwrap().push((name, tx));
        Box::pin(async { rx.await.unwrap() })
    }

    pub(super) fn asked(&self, name: &str) -> usize {
        self.asked.borrow().iter().filter(|n| **n == name).count()
    }

    /// The oldest step `name` that waits for an answer.
    pub(super) fn take(&self, name: &str) -> Option<oneshot::Sender<StoreResult>> {
        let mut waiting = self.waiting.lock().unwrap();
        let found = waiting.iter().position(|(n, _)| *n == name)?;
        Some(waiting.remove(found).1)
    }

    async fn next(&self, name: &str) -> oneshot::Sender<StoreResult> {
        let mut asked = self.asked.subscribe();
        within(async {
            loop {
                if let Some(tx) = self.take(name) {
                    return tx;
                }
                asked.changed().await.unwrap();
            }
        })
        .await
    }

    pub(super) fn saved(id: &str) -> StoreResult {
        StoreResult {
            value: Some(id.as_bytes().to_vec().into()),
            ..StoreStatus::Saved.into()
        }
    }

    pub(super) fn prepared(config: &Config) -> StoreResult {
        let p = config.prepared();
        StoreResult {
            prepared: Some(crate::store::Prepared {
                id: p.network,
                revision: p.revision,
                epoch: p.epoch,
                tailnet: p.tailnet,
                control_url: p.control,
                invalid_control: p.invalid_control,
            }),
            ..StoreStatus::Saved.into()
        }
    }

    fn stored(&self, id: &str) -> Option<Config> {
        self.catalog.records.lock().unwrap().get(id).cloned()
    }
}

// In these tests an edited record is just the ID of a network the catalog
// already holds.
impl LoginSteps for Steps {
    fn tailnet(&self, entry: &StoreBytes) -> Option<RouteNetwork> {
        let id = std::str::from_utf8(entry.as_ref()).unwrap();
        let config = self.stored(id)?;
        config.control()?;
        Some(route_network(&config))
    }

    fn save(&self, entry: StoreBytes, _: bool) -> super::super::Boxed<'_, StoreResult> {
        let id = std::str::from_utf8(entry.as_ref()).unwrap();
        self.step("save", Self::saved(id))
    }

    fn prepare(&self, network: RouteNetwork) -> super::super::Boxed<'_, StoreResult> {
        let config = self.stored(&network.id).unwrap();
        self.step("prepare", Self::prepared(&config))
    }
}

pub(super) fn draft(id: &str) -> LoginDraft {
    LoginDraft {
        entry: id.as_bytes().to_vec().into(),
        editing: true,
        auth_key: Secret::default(),
    }
}

/// A node that needs a browser login.
pub(super) fn signed_out(call: &NetCall) -> Option<NetReply> {
    match call {
        NetCall::Status { .. } => Some(node("NeedsLogin", false)),
        NetCall::LoginUrl { .. } => Some(NetReply::Text(PAGE.into())),
        NetCall::MarkerRead { .. } => Some(NetReply::Exists(false)),
        c => routine(c),
    }
}

const BROWSER: Option<Flow> = Some(Flow::Browser { auto_open: 1 });

impl Rig {
    fn login(&self, steps: &Arc<Steps>, id: &str) -> tokio::task::JoinHandle<StoreStatus> {
        let (net, steps, draft) = (self.net.clone(), steps.clone(), draft(id));
        tokio::spawn(async move { net.login(steps, draft).await.status })
    }

    /// Logs in to `id`, every storage step succeeding at once: the page to
    /// open, nothing when the node just runs, or why it failed.
    pub(super) async fn log_in(&self, id: &str, key: &str) -> Result<String, NetCode> {
        let draft = LoginDraft {
            auth_key: Secret::new(key),
            ..draft(id)
        };
        let saved = self.net.login(Steps::new(&self.catalog, true), draft).await;
        assert_eq!(saved.status, StoreStatus::Saved);
        let mut live = self.net.runtime().unwrap().actor(id).unwrap().live;
        loop {
            let seen = live.borrow_and_update().clone();
            let Some(login) = seen.login else {
                assert!(seen.completed.is_some());
                return Ok(String::new());
            };
            match (login.flow, login.failure) {
                (Flow::Browser { .. }, _) => {
                    let page = self.net.login_url(id, login.attempt, false).await;
                    return Ok(page.unwrap());
                }
                (_, Some(LoginError::Net(code))) => return Err(code),
                (_, Some(error)) => panic!("{error:?}"),
                _ => live.changed().await.unwrap(),
            }
        }
    }

    /// What the executor of `id` published last.
    fn live(&self, id: &str) -> super::super::Live {
        let actor = self.net.runtime().unwrap().actor(id).unwrap();
        actor.live.borrow().clone()
    }

    fn flow(&self, id: &str) -> Option<Flow> {
        self.live(id).login.map(|l| l.flow)
    }

    /// The first view of `id` for which `pick` holds.
    async fn shown(&self, id: &str, pick: impl Fn(&NetworkView) -> bool) -> NetworkView {
        within(async {
            let mut after = 0;
            loop {
                let Changes { version, networks } = self.net.changes(after).await;
                after = version;
                let found = networks.into_iter().find(|n| n.network == id && pick(n));
                if let Some(view) = found {
                    return view;
                }
            }
        })
        .await
    }

    /// A tailnet whose login waits for the browser with a page to open.
    async fn browsing() -> (Self, Arc<Steps>) {
        let rig = Self::with(signed_out).await;
        rig.put(tailnet("t"));
        let steps = Steps::new(&rig.catalog, true);
        assert_eq!(
            within(rig.login(&steps, "t")).await.unwrap(),
            StoreStatus::Saved
        );
        // The view also has its login marker read.
        rig.shown("t", |v| {
            v.logged_in.is_some() && v.login.is_some_and(|l| Some(l.flow) == BROWSER)
        })
        .await;
        (rig, steps)
    }
}

fn once<F: std::future::Future>(f: std::pin::Pin<&mut F>) -> Poll<F::Output> {
    f.poll(&mut Context::from_waker(Waker::noop()))
}

// ---- E10

/// The kernel finds the completion by sampling every two seconds. Nobody
/// subscribes, no page is visible, and the caller is gone before the save
/// ends.
#[tokio::test(start_paused = true)]
async fn e10_a_login_completes_with_nobody_watching() {
    let rig = Rig::with(signed_out).await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, false);
    let caller = rig.login(&steps, "t");
    let save = steps.next("save").await;
    caller.abort();
    assert!(save.send(Steps::saved("t")).is_ok());
    let prepare = steps.next("prepare").await;
    assert_eq!(rig.count(is("StartNode")), 0);
    assert!(prepare.send(Steps::prepared(&tailnet("t"))).is_ok());
    rig.seen(1, is("LoginUrl")).await;
    rig.settle().await;
    let (from, before) = (Instant::now(), rig.count(is("Status")));
    rig.seen(before + 5, is("Status")).await;
    assert_eq!(from.elapsed(), 5 * SAMPLE_EVERY);
    assert_eq!(rig.live("t").completed, None);
    rig.set_policy(routine);
    rig.seen(1, is("MarkerWrite")).await;
    rig.settle().await;
    let live = rig.live("t");
    assert_eq!(live.completed.map(|c| c.attempt), Some(1));
    assert_eq!((live.login, live.marker), (None, Marker::Present));
    assert_eq!(rig.count(is("LoginUrl")), 1);
    // The sampler rests: only the idle tick still samples, and it stops the
    // node the attempt no longer holds.
    let before = rig.count(is("Status"));
    rig.seen(1, is("Stop")).await;
    assert!(rig.count(is("Status")) - before <= 5);
    assert_eq!(
        rig.shown("t", |_| true).await.phase,
        Some(TailnetPhase::LoggedIn)
    );
}

/// A node that takes longer than the start steps' budget to need a login
/// is still asked for its page, once.
#[tokio::test(start_paused = true)]
async fn e10_a_slow_node_is_asked_for_its_page_once_it_needs_login() {
    let rig = Rig::with(|c| match c {
        NetCall::Status { .. } => Some(node("Starting", false)),
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    rig.seen(1, is("Status")).await;
    let from = Instant::now();
    while from.elapsed() < Duration::from_secs(40) {
        let n = rig.count(is("Status"));
        rig.seen(n + 1, is("Status")).await;
    }
    assert_eq!(rig.flow("t"), Some(Flow::Busy));
    rig.set_policy(signed_out);
    rig.shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
        .await;
    let n = rig.count(is("Status"));
    rig.seen(n + 3, is("Status")).await;
    assert_eq!(rig.count(is("LoginUrl")), 1);
}

/// A request that certainly never ran is made again, by the start steps'
/// attempt and by the sampler alike; one that failed ends the attempt, and
/// its reason stays until it is dismissed.
#[tokio::test(start_paused = true)]
async fn e10_only_a_page_request_that_never_ran_is_made_again() {
    let rig = Rig::with(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    for _ in 0..3 {
        let asked = rig.next(is("LoginUrl")).await;
        rig.bridge.reply(asked, NetReply::NotExecuted);
        rig.settle().await;
        assert_eq!(rig.flow("t"), Some(Flow::Busy));
    }
    let asked = rig.next(is("LoginUrl")).await;
    rig.bridge.error(asked, "CONTROL_UNREACHABLE");
    rig.settle().await;
    let login = rig.live("t").login.unwrap();
    assert_eq!(login.flow, Flow::Failed);
    assert!(matches!(login.failure, Some(LoginError::Net(_))));
    advance(Duration::from_secs(30)).await;
    rig.settle().await;
    assert_eq!(rig.count(is("LoginUrl")), 4);
    assert_eq!(rig.live("t").login, Some(login));
    rig.net.cancel_login("t");
    rig.settle().await;
    assert_eq!(rig.live("t").login, None);
}

/// A failed step after the save ends the attempt and says why; a failed
/// save is the form's to report and shows no attempt.
#[tokio::test(start_paused = true)]
async fn e10_each_failed_step_ends_the_attempt_with_its_reason() {
    let rig = Rig::with(signed_out).await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, false);
    let failure = |rig: &Rig| rig.live("t").login.and_then(|l| l.failure);

    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(StoreStatus::Conflict.into());
    assert_eq!(within(form).await.unwrap(), StoreStatus::Conflict);
    rig.settle().await;
    assert_eq!(rig.live("t").login, None);

    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    assert_eq!(within(form).await.unwrap(), StoreStatus::Saved);
    let _ = steps.next("prepare").await.send(StoreStatus::Io.into());
    rig.shown("t", |v| v.login.is_some_and(|l| l.flow == Flow::Failed))
        .await;
    assert_eq!(failure(&rig), Some(LoginError::Store(StoreStatus::Io)));

    // Prepared for a record that changed in between.
    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    within(form).await.unwrap();
    let mut other = tailnet("t");
    let Setup::Tailnet { control, .. } = &mut other.setup else {
        unreachable!()
    };
    *control = "https://other.example".into();
    let _ = steps.next("prepare").await.send(Steps::prepared(&other));
    rig.shown("t", |v| {
        v.login
            .is_some_and(|l| l.attempt == 3 && l.flow == Flow::Failed)
    })
    .await;
    let changed = Some(LoginError::Net(NetCode::RouteChanged));
    assert_eq!(failure(&rig), changed);
    assert_eq!(rig.count(is("StartNode")), 0);

    // The start steps found the stored record changed.
    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    within(form).await.unwrap();
    let prepare = steps.next("prepare").await;
    rig.put(Config {
        revision: 2,
        ..tailnet("t")
    });
    let _ = prepare.send(Steps::prepared(&tailnet("t")));
    rig.shown("t", |v| {
        v.login
            .is_some_and(|l| l.attempt == 4 && l.flow == Flow::Failed)
    })
    .await;
    assert_eq!(failure(&rig), changed);

    // One that was cancelled while it prepared failed at nothing.
    rig.put(tailnet("t"));
    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    within(form).await.unwrap();
    let prepare = steps.next("prepare").await;
    assert_eq!(rig.flow("t"), Some(Flow::Busy));
    let _ = prepare.send(StoreStatus::Cancelled.into());
    rig.shown("t", |v| v.login.is_none()).await;
    assert_eq!(rig.count(is("StartNode")), 0);

    // Busy with something that passes: nobody is told to end a session.
    rig.set_policy(|c| match c {
        NetCall::LoginUrl { .. } => Some(NetReply::Error {
            raw: r#"{"code":"BUSY"}"#.into(),
        }),
        c => signed_out(c),
    });
    rig.put(tailnet("t"));
    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    within(form).await.unwrap();
    let _ = steps
        .next("prepare")
        .await
        .send(Steps::prepared(&tailnet("t")));
    rig.shown("t", |v| {
        v.login
            .is_some_and(|l| l.attempt == 6 && l.flow == Flow::Failed)
    })
    .await;
    assert_eq!(failure(&rig), Some(LoginError::Net(NetCode::Busy)));

    // What cannot be logged in to saves nothing.
    rig.put(proxy("p", 1));
    let result = within(rig.login(&steps, "p")).await.unwrap();
    assert_eq!(result, StoreStatus::Invalid);
    assert_eq!(steps.asked("save"), 6);
}

/// A new key replaces the node, which whatever still uses it holds up. Only
/// that says to end it first; a refusal that passes by itself does not.
#[tokio::test(start_paused = true)]
async fn e10_a_node_still_in_use_is_named_as_the_reason() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("u")),
        c => routine(c),
    })
    .await;
    rig.put(tailnet("t"));
    let _connection = within(rig.dial("t", 7)).await.unwrap().complete(true);
    // It logged in before, and that has expired.
    rig.net.watch(true).await;
    rig.shown("t", |v| v.logged_in == Some(true)).await;
    let expired = |c: &NetCall| match c {
        NetCall::Status { .. } => Some(NetReply::Json(
            r#"{"state":"Running","keyExpiry":1,"haveNodeKey":true,"leases":1}"#.into(),
        )),
        c => routine(c),
    };
    rig.set_policy(expired);
    rig.shown("t", |v| v.phase == Some(TailnetPhase::Expired))
        .await;
    let steps = Steps::new(&rig.catalog, true);
    let with_key = || LoginDraft {
        auth_key: Secret::new("key-1"),
        ..draft("t")
    };
    let failure = |rig: &Rig| rig.live("t").login.and_then(|l| l.failure);
    for (answer, reason) in [
        (r#"{"code":"BUSY"}"#, LoginError::InUse),
        (r#"{"code":"INTERNAL"}"#, LoginError::Net(NetCode::Internal)),
    ] {
        rig.set_policy(move |c| match c {
            NetCall::Stop { .. } => Some(NetReply::Error { raw: answer.into() }),
            c => expired(c),
        });
        within(rig.net.login(steps.clone(), with_key())).await;
        // The marker is still there, yet at no time does it show as logged in.
        rig.shown("t", |v| {
            let phase = v.phase.unwrap();
            assert!(
                matches!(phase, TailnetPhase::Expired | TailnetPhase::Connecting),
                "{phase:?}"
            );
            v.login.is_some_and(|l| l.flow == Flow::Failed)
        })
        .await;
        assert_eq!(failure(&rig), Some(reason));
        assert_eq!(rig.live("t").facts.marker, Marker::Present);
        rig.net.cancel_login("t");
        rig.settle().await;
    }
}

/// An expired node is logged out first. It must need login then: another
/// answer, or none within the budget, ends the attempt, as there is nothing
/// to wait for.
#[tokio::test(start_paused = true)]
async fn e10_an_expired_node_must_need_login_after_logout() {
    // Running and unexpired is no login either: the logout had no effect.
    let failed = NetReply::Error {
        raw: r#"{"code":"INTERNAL"}"#.into(),
    };
    let answers = [node("Starting", true), running(0), failed];
    for answer in answers.map(Some).into_iter().chain([None]) {
        let rig = Rig::new().await;
        rig.put(tailnet("t"));
        let out = Arc::new(AtomicBool::new(false));
        rig.set_policy(move |c| match c {
            NetCall::Logout { .. } => {
                out.store(true, Ordering::SeqCst);
                Some(NetReply::Done)
            }
            NetCall::Status { .. } if out.load(Ordering::SeqCst) => answer.clone(),
            NetCall::Status { .. } => Some(NetReply::Json(
                r#"{"state":"Running","keyExpiry":1,"haveNodeKey":true}"#.into(),
            )),
            c => routine(c),
        });
        let steps = Steps::new(&rig.catalog, true);
        within(rig.login(&steps, "t")).await.unwrap();
        let from = Instant::now();
        let view = rig
            .shown("t", |v| v.login.is_some_and(|l| l.flow == Flow::Failed))
            .await;
        assert!(from.elapsed() <= Duration::from_secs(20));
        let failure = view.login.unwrap().failure;
        assert_eq!(failure, Some(LoginError::Net(NetCode::NotReady)));
        assert_eq!(rig.live("t").completed, None);
        assert_eq!(rig.count(is("Logout")), 1);
        assert_eq!(rig.count(is("LoginUrl")), 0);
    }
}

/// Ten minutes, suspend included, whether or not anything else happens.
#[tokio::test(start_paused = true)]
async fn e10_an_attempt_runs_out_of_time_suspend_included() {
    let (rig, _) = Rig::browsing().await;
    rig.clock.jump(LIFETIME - Duration::from_secs(60));
    let n = rig.count(is("Status"));
    rig.seen(n + 2, is("Status")).await;
    assert_eq!(rig.flow("t"), BROWSER);
    rig.clock.jump(Duration::from_secs(60));
    let view = rig.shown("t", |v| v.login.is_none()).await;
    assert_eq!(view.phase, Some(TailnetPhase::NotLoggedIn));
    assert_eq!(rig.live("t").completed, None);
    assert_eq!(rig.net.login_url("t", 1, false).await, None);
    rig.seen(1, is("Stop")).await;

    // Also while a storage step hangs.
    let steps = Steps::new(&rig.catalog, false);
    let _form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    let prepare = steps.next("prepare").await;
    rig.shown("t", |v| v.login.is_some()).await;
    rig.clock.jump(LIFETIME);
    assert_eq!(within(rig.net.resumed(vec!["t".into()])).await, [true]);
    assert_eq!(rig.live("t").login, None);
    tokio::task::yield_now().await;
    assert!(prepare.is_closed());

    // Without a resume, the tick finds it.
    let _form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    let _prepare = steps.next("prepare").await;
    rig.shown("t", |v| v.login.is_some()).await;
    rig.clock.jump(LIFETIME);
    rig.shown("t", |v| v.login.is_none()).await;
}

/// What arrives with the deadline arrives too late: the page of an attempt
/// out of time is not shown.
#[tokio::test(start_paused = true)]
async fn e10_the_deadline_comes_before_the_page() {
    let rig = Rig::with(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let asked = rig.next(is("LoginUrl")).await;
    rig.settle().await;
    rig.clock.jump(LIFETIME);
    rig.bridge.reply(asked, NetReply::Text(PAGE.into()));
    rig.settle().await;
    assert_eq!(rig.live("t").login, None);
    assert_eq!(rig.net.login_url("t", 1, false).await, None);
}

/// A node that already runs completes the login as it starts.
#[tokio::test(start_paused = true)]
async fn e10_a_running_node_completes_the_login_at_once() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    rig.seen(1, is("MarkerWrite")).await;
    rig.settle().await;
    let live = rig.live("t");
    assert_eq!(live.login, None);
    assert_eq!(live.completed.map(|c| c.attempt), Some(1));
    assert_eq!(rig.count(is("Status")), 1);
    assert_eq!(rig.count(is("LoginUrl")), 0);
}

/// After a suspend longer than the attempt, the samples of the resume come
/// before the deadline: a login finished meanwhile counts as completed.
#[tokio::test(start_paused = true)]
async fn e10_a_resume_looks_before_it_lets_an_attempt_expire() {
    for finished in [true, false] {
        let (rig, _) = Rig::browsing().await;
        rig.set_policy(|c| match c {
            NetCall::Status { .. } => None,
            c => signed_out(c),
        });
        rig.clock.jump(3 * LIFETIME);
        let net = rig.net.clone();
        let resumed = tokio::spawn(async move { net.resumed(vec!["t".into()]).await });
        let status = rig.next(is("Status")).await;
        // Whatever else arrives while the samples are out settles nothing.
        rig.net.watch(true).await;
        rig.settle().await;
        assert_eq!(rig.flow("t"), BROWSER);
        let now = if finished {
            running(0)
        } else {
            node("NeedsLogin", false)
        };
        rig.bridge.reply(status, now);
        assert_eq!(within(resumed).await.unwrap(), [true]);
        let live = rig.live("t");
        assert_eq!(live.login, None);
        assert_eq!(live.completed.is_some(), finished);
    }
}

/// A valid sample of the attempt's own node completes it in that step. The
/// page request still under way answers for its call only, not for the login.
#[tokio::test(start_paused = true)]
async fn e10_a_valid_sample_completes_the_login_whatever_the_page_does() {
    let rig = Rig::with(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let page = rig.next(is("LoginUrl")).await;
    rig.set_policy(|c| match c {
        NetCall::LoginUrl { .. } => None,
        NetCall::MarkerRead { .. } => Some(NetReply::Exists(false)),
        c => routine(c),
    });
    rig.net.watch(true).await;
    rig.seen(1, is("MarkerWrite")).await;
    rig.settle().await;
    let done = |rig: &Rig| {
        let live = rig.live("t");
        (live.login, live.completed.map(|c| c.attempt))
    };
    assert_eq!(done(&rig), (None, Some(1)));
    rig.bridge.error(page, "CONTROL_UNREACHABLE");
    rig.settle().await;
    assert_eq!(done(&rig), (None, Some(1)));
}

/// Only what the attempt's own samples found asks for a page: not what the
/// attempt before it saw of the same node, and not an older sample after a
/// newer one failed.
#[tokio::test(start_paused = true)]
async fn e10_only_the_attempts_own_latest_sample_asks_for_a_page() {
    let (rig, steps) = Rig::browsing().await;
    rig.net.cancel_login("t");
    rig.settle().await;
    rig.set_policy(|c| match c {
        NetCall::Status { .. } | NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    });
    within(rig.login(&steps, "t")).await.unwrap();
    let slow = rig.next(is("Status")).await;
    advance(Duration::from_secs(21)).await;
    rig.settle().await;
    assert_eq!(rig.count(is("LoginUrl")), 1);
    // It turns out to wait for approval, which is no reason to ask either.
    rig.bridge.reply(slow, node("NeedsMachineAuth", false));
    let status = rig.next(is("Status")).await;
    assert_eq!(rig.count(is("LoginUrl")), 1);
    rig.bridge.reply(status, node("NeedsLogin", false));
    rig.set_policy(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    });
    let asked = rig.next(is("LoginUrl")).await;
    // It never ran, and then the node cannot be sampled: nothing to go by.
    rig.set_policy(|c| match c {
        NetCall::LoginUrl { .. } => None,
        NetCall::Status { .. } => Some(NetReply::Error {
            raw: r#"{"code":"INTERNAL"}"#.into(),
        }),
        c => signed_out(c),
    });
    rig.bridge.reply(asked, NetReply::NotExecuted);
    let n = rig.count(is("Status"));
    rig.seen(n + 3, is("Status")).await;
    rig.settle().await;
    assert_eq!(rig.count(is("LoginUrl")), 2);
    rig.set_policy(signed_out);
    rig.shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
        .await;
    assert_eq!(rig.count(is("LoginUrl")), 3);
}

/// A login that expired is only found out after the start steps' budget:
/// the node is still logged out first and then asked for its page.
#[tokio::test(start_paused = true)]
async fn e10_an_expiry_found_late_still_logs_the_node_out_first() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    let stage = Arc::new(AtomicUsize::new(0));
    let now = stage.clone();
    rig.set_policy(move |c| match (c, now.load(Ordering::SeqCst)) {
        (NetCall::Logout { .. }, _) => {
            now.store(2, Ordering::SeqCst);
            Some(NetReply::Done)
        }
        (NetCall::Status { .. }, 0) => Some(node("Starting", true)),
        (NetCall::Status { .. }, 1) => Some(NetReply::Json(
            r#"{"state":"Running","keyExpiry":1,"haveNodeKey":true}"#.into(),
        )),
        (NetCall::Status { .. }, _) => Some(node("NeedsLogin", true)),
        (NetCall::LoginUrl { .. }, _) => Some(NetReply::Text(PAGE.into())),
        (c, _) => routine(c),
    });
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    rig.seen(1, is("Status")).await;
    let from = Instant::now();
    while from.elapsed() < Duration::from_secs(30) {
        let n = rig.count(is("Status"));
        rig.seen(n + 1, is("Status")).await;
    }
    assert_eq!(rig.count(is("Logout")), 0);
    stage.store(1, Ordering::SeqCst);
    let view = rig
        .shown("t", |v| v.login.is_some_and(|l| l.flow != Flow::Busy))
        .await;
    assert_eq!(view.login.map(|l| l.flow), BROWSER);
    assert_eq!(rig.count(is("Logout")), 1);
    assert_eq!(rig.count(is("LoginUrl")), 1);
}

/// The page request waits for a slot and is judged again when it gets one;
/// a route that moved is read again first, and only a changed record ends
/// the attempt.
#[tokio::test(start_paused = true)]
async fn e10_the_sampler_asks_on_current_facts_only() {
    for changed in [false, true] {
        let rig = Rig::with(|c| match c {
            NetCall::Status { .. } => Some(node("Starting", false)),
            c => signed_out(c),
        })
        .await;
        rig.put(tailnet("t"));
        let steps = Steps::new(&rig.catalog, true);
        within(rig.login(&steps, "t")).await.unwrap();
        rig.seen(1, is("Status")).await;
        let from = Instant::now();
        while from.elapsed() < Duration::from_secs(30) {
            let n = rig.count(is("Status"));
            rig.seen(n + 1, is("Status")).await;
        }
        rig.bump_lineage();
        if changed {
            rig.put(Config {
                revision: 2,
                ..tailnet("t")
            });
        }
        rig.set_policy(signed_out);
        let view = rig
            .shown("t", |v| v.login.is_some_and(|l| l.flow != Flow::Busy))
            .await;
        let login = view.login.unwrap();
        if changed {
            assert_eq!(login.failure, Some(LoginError::Net(NetCode::RouteChanged)));
        } else {
            assert_eq!(Some(login.flow), BROWSER);
        }
        assert_eq!(rig.count(is("LoginUrl")), usize::from(!changed));
    }
}

/// A stored record that cannot be read for now is not a changed one: the
/// attempt goes on, and a later sample asks for the page.
#[tokio::test(start_paused = true)]
async fn e10_an_unreadable_record_does_not_end_the_attempt() {
    let rig = Rig::with(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let first = rig.next(is("LoginUrl")).await;
    rig.bridge.reply(first, NetReply::NotExecuted);
    rig.bump_lineage();
    rig.catalog.unreadable.store(2, Ordering::SeqCst);
    let asked = rig.next(is("LoginUrl")).await;
    assert_eq!(rig.catalog.unreadable.load(Ordering::SeqCst), 0);
    rig.bridge.reply(asked, NetReply::Text(PAGE.into()));
    rig.settle().await;
    assert_eq!(rig.flow("t"), BROWSER);
}

/// A page that arrives is the attempt's, whether or not anything may be sent
/// just then: whatever takes the network's identity away ends the attempt.
#[tokio::test(start_paused = true)]
async fn e10_a_page_reaches_its_attempt_behind_a_fence() {
    let rig = Rig::with(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let asked = rig.next(is("LoginUrl")).await;
    let _fence = rig.net.fence("t");
    rig.bridge.reply(asked, NetReply::Text(PAGE.into()));
    rig.settle().await;
    assert_eq!(rig.flow("t"), BROWSER);
}

/// The auth key loses the white space pasted around it, and nothing else.
#[tokio::test(start_paused = true)]
async fn e10_a_pasted_auth_key_is_trimmed() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    let draft = LoginDraft {
        auth_key: Secret::new(" \u{a0}key-1\n"),
        ..draft("t")
    };
    within(rig.net.login(Steps::new(&rig.catalog, true), draft)).await;
    let start = rig.seen(1, is("StartNode")).await;
    let Some(NetCall::StartNode { auth_key, .. }) = rig.bridge.call(start) else {
        panic!()
    };
    assert_eq!(auth_key.expose(), "key-1");
    // One that cannot be a key is refused before anything is saved.
    let steps = Steps::new(&rig.catalog, true);
    let bad = LoginDraft {
        auth_key: Secret::new("key 1"),
        ..super::login::draft("t")
    };
    let refused = within(rig.net.login(steps.clone(), bad)).await;
    assert_eq!(refused.status, StoreStatus::Invalid);
    assert_eq!(steps.asked("save"), 0);
}

/// A tailnet whose node answers `keyed` to a request for its login page while
/// it was started with a key. It is in `state` until it is logged out.
async fn keyed(keyed: fn(usize) -> &'static str, state: Arc<Mutex<NetReply>>) -> Rig {
    let rig = Rig::with(signed_out).await;
    rig.put(tailnet("t"));
    let (key, asked) = (AtomicBool::new(false), AtomicUsize::new(0));
    rig.set_policy(move |c| match c {
        NetCall::StartNode { auth_key, .. } => {
            key.store(!auth_key.expose().is_empty(), Ordering::SeqCst);
            Some(NetReply::Done)
        }
        NetCall::Status { .. } => Some(state.lock().unwrap().clone()),
        NetCall::Logout { .. } => {
            *state.lock().unwrap() = node("NeedsLogin", false);
            Some(NetReply::Done)
        }
        NetCall::LoginUrl { .. } if key.load(Ordering::SeqCst) => Some(NetReply::Error {
            raw: keyed(asked.fetch_add(1, Ordering::SeqCst)).into(),
        }),
        c => signed_out(c),
    });
    rig
}

const REFUSED: &str = r#"{"code":"REGISTRATION_REFUSED"}"#;

/// A refused registration is named as the reason. The node would go on
/// presenting its key, whatever comes of that by then, so the browser login
/// tried next has it started again without before it asks for a page.
#[tokio::test(start_paused = true)]
async fn e10_a_key_does_not_outlive_its_attempt() {
    // Refused once; later the server is only busy, which says nothing.
    let answer = |n| {
        if n == 0 {
            REFUSED
        } else {
            r#"{"code":"TIMEOUT"}"#
        }
    };
    let state = Arc::new(Mutex::new(node("NeedsLogin", false)));
    let rig = keyed(answer, state.clone()).await;
    let refused = Err(NetCode::RegistrationRefused);
    let calls = |rig: &Rig| {
        (
            rig.count(is("StartNode")),
            rig.count(is("Stop")),
            rig.count(is("LoginUrl")),
        )
    };
    assert_eq!(within(rig.log_in("t", "key-1")).await, refused);
    assert_eq!(calls(&rig), (1, 0, 1));
    assert_eq!(within(rig.log_in("t", "")).await.as_deref(), Ok(PAGE));
    assert_eq!(calls(&rig), (2, 1, 2));
    // The identity stays: only a new key or control server replaces it.
    assert_eq!(rig.count(is("StateDelete")), 1);
    // The attempt goes on with the node it started.
    let before = rig.count(is("Status"));
    rig.seen(before + 2, is("Status")).await;
    assert_eq!(rig.flow("t"), BROWSER);
}

/// A browser login that waits with a node started with an earlier key, which
/// was slow to need login and does now.
async fn found_late(change: impl FnOnce(&Rig)) -> Rig {
    let state = Arc::new(Mutex::new(node("NeedsLogin", false)));
    let rig = keyed(|_| REFUSED, state.clone()).await;
    assert!(within(rig.log_in("t", "key-1")).await.is_err());
    *state.lock().unwrap() = node("Starting", false);
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let from = Instant::now();
    while from.elapsed() < Duration::from_secs(25) {
        let n = rig.count(is("Status"));
        rig.seen(n + 1, is("Status")).await;
    }
    assert_eq!(rig.count(is("Stop")), 0);
    change(&rig);
    *state.lock().unwrap() = node("NeedsLogin", false);
    rig
}

/// The policy of `rig`, except for the calls `answer` takes over.
fn except(
    rig: &Rig,
    answer: impl Fn(&NetCall) -> Option<Option<NetReply>> + Send + Sync + 'static,
) {
    let before = std::mem::replace(&mut *rig.policy.lock().unwrap(), Box::new(|_| None));
    rig.set_policy(move |c| answer(c).unwrap_or_else(|| before(c)));
}

/// The same, found only once the attempt already waits for the browser.
#[tokio::test(start_paused = true)]
async fn e10_a_key_found_late_does_not_end_the_browser_login() {
    let rig = found_late(|_| {}).await;
    rig.shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
        .await;
    assert_eq!((rig.count(is("StartNode")), rig.count(is("Stop"))), (2, 1));

    // A restart that fails ends the attempt with its reason: there may be no
    // node left to wait for.
    let busy = || NetReply::Error {
        raw: r#"{"code":"BUSY"}"#.into(),
    };
    for (call, reply, starts, reason) in [
        ("Stop", busy(), 1, LoginError::InUse),
        (
            "StartNode",
            NetReply::NotExecuted,
            2,
            LoginError::Net(NetCode::Busy),
        ),
    ] {
        let rig = found_late(|rig| {
            except(rig, move |c| {
                (call_name(c) == call).then(|| Some(reply.clone()))
            });
        })
        .await;
        rig.shown("t", |v| v.login.is_some_and(|l| l.failure == Some(reason)))
            .await;
        // Long enough for several samples, too short for an idle node to stop.
        advance(Duration::from_secs(10)).await;
        rig.settle().await;
        let calls = ["StartNode", "Stop", "LoginUrl"].map(|call| rig.count(is(call)));
        assert_eq!(calls, [starts, 1, 1], "{call}");
        assert_eq!(rig.flow("t"), Some(Flow::Failed), "{call}");
    }
}

/// Cancelled while the node stops: what comes of that starts nothing.
#[tokio::test(start_paused = true)]
async fn e11_a_cancel_while_the_node_is_started_again_leaves_it_stopped() {
    let rig = found_late(|rig| {
        // Its answer is left to the test.
        except(rig, |c| matches!(c, NetCall::Stop { .. }).then_some(None));
    })
    .await;
    let stop = rig.next(is("Stop")).await;
    rig.net.cancel_login("t");
    rig.settle().await;
    assert_eq!(rig.live("t").login, None);
    rig.bridge.reply(stop, NetReply::Done);
    rig.settle().await;
    tokio::task::yield_now().await;
    rig.settle().await;
    assert_eq!((rig.count(is("StartNode")), rig.count(is("Stop"))), (1, 1));
    assert_eq!((rig.live("t").login, rig.live("t").completed), (None, None));
}

/// The node goes on trying after a refusal. Once it registered after all, the
/// refusal is no longer shown.
#[tokio::test(start_paused = true)]
async fn e10_a_refusal_the_node_got_over_is_taken_back() {
    for later in ["Running", "NeedsMachineAuth"] {
        let state = Arc::new(Mutex::new(node("NeedsLogin", false)));
        let rig = keyed(|_| REFUSED, state.clone()).await;
        assert!(within(rig.log_in("t", "key-1")).await.is_err());
        let before = rig.count(is("Status"));
        rig.seen(before + 2, is("Status")).await;
        rig.settle().await;
        assert_eq!(rig.flow("t"), Some(Flow::Failed));
        *state.lock().unwrap() = node(later, true);
        rig.shown("t", |v| v.login.is_none()).await;
        assert_eq!((rig.count(is("StartNode")), rig.count(is("Stop"))), (1, 0));
    }
}

/// Only a node that needs a login page is started again. One that runs, or
/// waits for approval, stays; an expired one is logged out first.
#[tokio::test(start_paused = true)]
async fn e10_a_key_that_did_its_work_is_no_reason_to_start_again() {
    let state = Arc::new(Mutex::new(node("Running", false)));
    let rig = keyed(|_| REFUSED, state.clone()).await;
    assert_eq!(within(rig.log_in("t", "key-1")).await.as_deref(), Ok(""));
    assert_eq!(within(rig.log_in("t", "")).await.as_deref(), Ok(""));
    *state.lock().unwrap() = node("NeedsMachineAuth", false);
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let before = rig.count(is("Status"));
    rig.seen(before + 2, is("Status")).await;
    assert_eq!(rig.flow("t"), Some(Flow::Busy));
    assert_eq!((rig.count(is("StartNode")), rig.count(is("Stop"))), (1, 0));

    let expired = r#"{"state":"Running","expired":true,"haveNodeKey":true,"leases":0}"#;
    *state.lock().unwrap() = NetReply::Json(expired.into());
    within(rig.login(&steps, "t")).await.unwrap();
    rig.shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
        .await;
    assert_eq!((rig.count(is("StartNode")), rig.count(is("Stop"))), (2, 1));
    let order = [is("Logout"), is("Stop"), is("LoginUrl")].map(|call| rig.bridge.find(call));
    assert!(order.iter().all(|found| found.len() == 1) && order.is_sorted());
}

/// A node still in use is not stopped for it, and that is the reason given.
#[tokio::test(start_paused = true)]
async fn e10_a_node_in_use_keeps_its_key() {
    let state = Arc::new(Mutex::new(node("NeedsLogin", false)));
    let rig = keyed(|_| REFUSED, state.clone()).await;
    except(&rig, |c| {
        matches!(c, NetCall::Stop { .. }).then(|| {
            Some(NetReply::Error {
                raw: r#"{"code":"BUSY"}"#.into(),
            })
        })
    });
    assert!(within(rig.log_in("t", "key-1")).await.is_err());
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    rig.shown("t", |v| {
        v.login
            .is_some_and(|l| l.failure == Some(LoginError::InUse))
    })
    .await;
    assert_eq!(
        (rig.count(is("StartNode")), rig.count(is("LoginUrl"))),
        (1, 1)
    );
    // Its registration going through says nothing about this attempt.
    *state.lock().unwrap() = node("Running", true);
    rig.seen(1, is("MarkerWrite")).await;
    rig.settle().await;
    let failure = rig.live("t").login.and_then(|l| l.failure);
    assert_eq!(failure, Some(LoginError::InUse));
}

// ---- E11

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum At {
    Save,
    Prepare,
    Call(&'static str),
    Browser,
}

/// A cancel ends the attempt in the executor's next step, wherever its task
/// waits, without waiting for that task. What arrives later is only cleaned
/// up after.
#[tokio::test(start_paused = true)]
async fn e11_a_cancel_waits_for_nothing() {
    use At::*;
    for at in [
        Save,
        Prepare,
        Call("StartNode"),
        Call("Status"),
        Call("LoginUrl"),
        Browser,
    ] {
        let rig = Rig::with(signed_out).await;
        rig.put(tailnet("t"));
        rig.set_policy(move |c| match at {
            Call(name) if call_name(c) == name => None,
            _ => signed_out(c),
        });
        let steps = Steps::new(&rig.catalog, false);
        let form = rig.login(&steps, "t");
        let save = steps.next("save").await;
        let mut late = None;
        let mut held = None;
        if at == Save {
            held = Some(save);
        } else {
            assert!(save.send(Steps::saved("t")).is_ok());
            let prepare = steps.next("prepare").await;
            if at == Prepare {
                held = Some(prepare);
            } else {
                assert!(prepare.send(Steps::prepared(&tailnet("t"))).is_ok());
                match at {
                    Call(name) => late = Some(rig.next(is(name)).await),
                    _ => drop(
                        rig.shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
                            .await,
                    ),
                }
            }
        }
        let calls = rig.bridge.calls().len();
        rig.net.cancel_login("t");
        // The very next step of the executor, before the task ran again.
        let actor = rig.net.runtime().unwrap().actor("t").unwrap();
        probe(&actor).await;
        assert_eq!(rig.live("t").login, None, "{at:?}");
        assert_eq!(rig.net.login_url("t", 1, false).await, None);
        match at {
            // The save is the form's: it ends as it would have.
            Save => {
                assert!(held.take().unwrap().send(Steps::saved("t")).is_ok());
                assert_eq!(within(form).await.unwrap(), StoreStatus::Saved);
            }
            // The storage step is dropped, which cancels it; a result that
            // came just before changes nothing.
            Prepare => assert!(held.take().unwrap().is_closed()),
            Call(name) => {
                rig.bridge.reply(
                    late.unwrap(),
                    match name {
                        "StartNode" => NetReply::Done,
                        "Status" => node("NeedsLogin", false),
                        _ => NetReply::Text(PAGE.into()),
                    },
                );
            }
            Browser => {}
        }
        rig.settle().await;
        tokio::task::yield_now().await;
        rig.settle().await;
        assert_eq!(steps.asked("prepare"), usize::from(at != Save), "{at:?}");
        let live = rig.live("t");
        assert_eq!((live.login, live.completed), (None, None), "{at:?}");
        let later: Vec<_> = rig.bridge.calls()[calls..]
            .iter()
            .map(|(_, c)| call_name(c))
            .filter(|n| matches!(*n, "StartNode" | "LoginUrl"))
            .collect();
        assert!(later.is_empty(), "{at:?}: {later:?}");
        // Its node is nobody's now and stops when idle.
        if matches!(at, Call(_) | Browser) {
            rig.set_policy(signed_out);
            rig.seen(1, is("Stop")).await;
        }
    }
}

/// A result of the storage step that was already on its way when the cancel
/// came prepares an identity nobody starts.
#[tokio::test(start_paused = true)]
async fn e11_a_prepare_result_that_crosses_a_cancel_starts_nothing() {
    let rig = Rig::with(signed_out).await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, false);
    let form = rig.login(&steps, "t");
    let _ = steps.next("save").await.send(Steps::saved("t"));
    within(form).await.unwrap();
    let prepare = steps.next("prepare").await;
    assert!(prepare.send(Steps::prepared(&tailnet("t"))).is_ok());
    rig.net.cancel_login("t");
    advance(Duration::from_secs(5)).await;
    rig.settle().await;
    assert_eq!(rig.count(is("StartNode")), 0);
    assert_eq!(rig.live("t").login, None);
}

/// A newer attempt replaces the one before it at once. Whatever still
/// carries the old number, a cancel included, does not reach the new one.
#[tokio::test(start_paused = true)]
async fn e11_a_newer_attempt_replaces_the_one_before() {
    let (rig, _) = Rig::browsing().await;
    let steps = Steps::new(&rig.catalog, false);
    let form = rig.login(&steps, "t");
    let save = steps.next("save").await;
    rig.settle().await;
    assert_eq!(rig.live("t").login, None);
    assert_eq!(rig.net.login_url("t", 1, false).await, None);
    let _ = save.send(Steps::saved("t"));
    within(form).await.unwrap();
    let prepare = steps.next("prepare").await;
    rig.net.cancel_attempt("t", 1);
    rig.settle().await;
    let login = rig.live("t").login.unwrap();
    assert_eq!((login.attempt, login.flow), (2, Flow::Busy));
    assert!(!prepare.is_closed());
    let _ = prepare.send(Steps::prepared(&tailnet("t")));
    let view = rig
        .shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
        .await;
    assert_eq!(view.login.unwrap().attempt, 2);
    assert_eq!(rig.net.login_url("t", 1, true).await, None);
    assert_eq!(rig.net.login_url("t", 2, true).await.as_deref(), Some(PAGE));
    // Its own number ends it, and says nothing about whichever begins next.
    rig.net.cancel_attempt("t", 9);
    rig.settle().await;
    assert_eq!(rig.live("t").login, None);
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    rig.shown("t", |v| v.login.is_some_and(|l| l.attempt == 3))
        .await;
}

/// The page an earlier attempt's sampler asked for is not the page of the
/// attempt after it, even while that one waits for its own.
#[tokio::test(start_paused = true)]
async fn e11_a_late_page_does_not_reach_the_next_attempt() {
    let rig = Rig::with(|c| match c {
        NetCall::LoginUrl { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    let mut asked = Vec::new();
    for _ in 0..2 {
        within(rig.login(&steps, "t")).await.unwrap();
        let first = rig.next(is("LoginUrl")).await;
        rig.bridge.reply(first, NetReply::NotExecuted);
        asked.push(rig.next(is("LoginUrl")).await);
    }
    rig.bridge
        .reply(asked[0], NetReply::Text("https://login.example/old".into()));
    rig.settle().await;
    assert_eq!(rig.flow("t"), Some(Flow::Busy));
    rig.bridge.reply(asked[1], NetReply::Text(PAGE.into()));
    rig.settle().await;
    assert_eq!(rig.net.login_url("t", 2, true).await.as_deref(), Some(PAGE));
}

/// An attempt replaced while it starts takes nothing of the next one with it,
/// though its own start steps end only then.
#[tokio::test(start_paused = true)]
async fn e11_an_attempt_replaced_while_it_starts_ends_alone() {
    let rig = Rig::with(|c| match c {
        NetCall::Status { .. } => None,
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    let steps = Steps::new(&rig.catalog, true);
    within(rig.login(&steps, "t")).await.unwrap();
    let sample = rig.next(is("Status")).await;
    within(rig.login(&steps, "t")).await.unwrap();
    rig.settle().await;
    rig.set_policy(signed_out);
    rig.bridge.reply(sample, node("NeedsLogin", false));
    let view = rig
        .shown("t", |v| v.login.is_some_and(|l| Some(l.flow) == BROWSER))
        .await;
    assert_eq!(view.login.unwrap().attempt, 2);
}

/// Revoking the network's identity ends an attempt that has one. An attempt
/// still saving has none yet: a save that changes the control server
/// retires the old identity itself, and the attempt goes on.
#[tokio::test(start_paused = true)]
async fn e11_a_revocation_ends_the_attempt_except_from_within_its_save() {
    let (rig, _) = Rig::browsing().await;
    let retired = within(rig.spawn_retire("t", true)).await.unwrap();
    assert!(matches!(retired, Retired::Cleared { .. }), "{retired:?}");
    let view = rig.shown("t", |_| true).await;
    assert_eq!((view.login, view.running), (None, false));

    for saving in [true, false] {
        let steps = Steps::new(&rig.catalog, false);
        let _form = rig.login(&steps, "t");
        let save = steps.next("save").await;
        let mut prepare = None;
        if saving {
            within(rig.spawn_retire("t", true)).await.unwrap();
        }
        let _ = save.send(Steps::saved("t"));
        prepare.replace(steps.next("prepare").await);
        if !saving {
            within(rig.spawn_retire("t", true)).await.unwrap();
        }
        rig.settle().await;
        assert_eq!(rig.flow("t"), saving.then_some(Flow::Busy));
        rig.net.cancel_login("t");
    }
}

/// A subscriber that fell behind gets one view, the latest; one that is up
/// to date waits. A list that cannot be read is not an empty one.
#[tokio::test(start_paused = true)]
async fn e11_a_subscriber_that_fell_behind_gets_only_the_latest() {
    let rig = Rig::new().await;
    rig.put(tailnet("a"));
    let first = within(rig.net.changes(0)).await;
    assert_eq!(first.networks.len(), 1);
    rig.shown("a", |v| v.logged_in == Some(true)).await;
    rig.settle().await;
    for id in ["b", "c", "d"] {
        rig.put(proxy(id, 1));
        rig.net.stored();
    }
    rig.catalog.unreadable.store(3, Ordering::SeqCst);
    let latest = within(rig.net.changes(first.version)).await;
    let names: Vec<_> = latest.networks.iter().map(|n| n.network.as_str()).collect();
    assert_eq!(names, ["a", "b", "c", "d"]);
    let mut idle = Box::pin(rig.net.changes(latest.version));
    assert!(once(idle.as_mut()).is_pending());
    advance(Duration::from_secs(60)).await;
    assert!(once(idle.as_mut()).is_pending());
    rig.net.stored();
    let next = within(idle).await;
    assert_eq!(next.version, latest.version + 1);
    assert_eq!(next.networks, latest.networks);
    // A change that comes while the view is put together is newer than it.
    let net = rig.net.clone();
    *rig.catalog.meanwhile.lock().unwrap() = Some(Box::new(move || net.stored()));
    rig.net.stored();
    let next = within(rig.net.changes(next.version)).await;
    let next = once(Box::pin(rig.net.changes(next.version)).as_mut());
    let Poll::Ready(next) = next else {
        panic!("a change was lost")
    };
    // Closing wakes a subscriber too.
    let net = rig.net.clone();
    let waiting = tokio::spawn(async move { net.changes(next.version).await });
    tokio::task::yield_now().await;
    assert!(within(rig.net.finish(NET_ROOT)).await);
    within(waiting).await.unwrap();
}

/// Each page opens by itself once, whoever asks first; asking to open it
/// again works as long as the attempt waits. A caller that left takes
/// nothing, and no view or debug output has the address.
#[tokio::test(start_paused = true)]
async fn e11_a_page_opens_by_itself_once() {
    let (rig, steps) = Rig::browsing().await;
    let gone = {
        let mut left = Box::pin(rig.net.login_url("t", 1, true));
        once(left.as_mut())
    };
    assert!(gone.is_pending());
    rig.settle().await;
    let (a, b) = tokio::join!(
        rig.net.login_url("t", 1, true),
        rig.net.login_url("t", 1, true)
    );
    assert_eq!([a.as_deref(), b.as_deref()], [Some(PAGE), None]);
    for _ in 0..2 {
        let again = rig.net.login_url("t", 1, false).await;
        assert_eq!(again.as_deref(), Some(PAGE));
    }
    assert_eq!(rig.net.login_url("t", 2, false).await, None);
    assert_eq!(rig.net.login_url("x", 1, false).await, None);
    let changes = within(rig.net.changes(0)).await;
    let reply = NetReply::Text(PAGE.into());
    let settled = Settle::Answer(NetAnswer::Reply(reply.clone()));
    for shown in [
        format!("{changes:?}"),
        format!("{:?}", rig.live("t")),
        format!("{reply:?} {settled:?}"),
    ] {
        assert!(!shown.contains("login.example"), "{shown}");
    }
    // The next attempt's page is another one.
    within(rig.login(&steps, "t")).await.unwrap();
    rig.shown("t", |v| {
        v.login
            .is_some_and(|l| l.attempt == 2 && Some(l.flow) == BROWSER)
    })
    .await;
    assert_eq!(rig.net.login_url("t", 1, true).await, None);
    assert_eq!(rig.net.login_url("t", 2, true).await.as_deref(), Some(PAGE));
}

/// Closing ends attempts and their tasks; nothing begins afterwards.
#[tokio::test(start_paused = true)]
async fn e11_closing_ends_an_attempt_wherever_it_waits() {
    // At once, not when the nodes have stopped.
    let (rig, _) = Rig::browsing().await;
    rig.set_policy(|c| match c {
        NetCall::Stop { .. } => None,
        c => signed_out(c),
    });
    rig.net.watch(true).await;
    let net = rig.net.clone();
    let closing = tokio::spawn(async move { net.finish(NET_ROOT).await });
    let stop = rig.next(is("Stop")).await;
    let actor = rig.net.runtime().unwrap().actors().pop().unwrap();
    probe(&actor).await;
    assert_eq!(actor.live.borrow().login, None);
    rig.bridge.reply(stop, NetReply::Done);
    assert!(within(closing).await.unwrap());
    // The next binding does not start out with a page visible.
    assert!(!rig.net.hub.board.watching());

    for step in ["save", "prepare"] {
        let rig = Rig::with(signed_out).await;
        rig.put(tailnet("t"));
        let steps = Steps::new(&rig.catalog, false);
        let form = rig.login(&steps, "t");
        let mut held = steps.next("save").await;
        if step == "prepare" {
            assert!(held.send(Steps::saved("t")).is_ok());
            held = steps.next("prepare").await;
        }
        assert!(within(rig.net.finish(NET_ROOT)).await);
        assert!(held.is_closed());
        let left = if step == "save" {
            StoreStatus::Unknown
        } else {
            StoreStatus::Saved
        };
        assert_eq!(within(form).await.unwrap(), left);
        let refused = within(rig.login(&steps, "t")).await.unwrap();
        assert_eq!(refused, StoreStatus::Cancelled);
        assert_eq!(steps.asked("save"), 1);
    }
}

// ---- E12

/// An unread login marker is neither logged in nor out: the check reads it,
/// then answers. A read that fails or takes too long answers "checking",
/// and checking again reads it again.
#[tokio::test(start_paused = true)]
async fn e12_the_check_before_connecting_reads_an_unread_marker_first() {
    let unread = |c: &NetCall| match c {
        NetCall::MarkerRead { .. } => None,
        c => routine(c),
    };
    let logged_out = Preflight::NeedsLogin { expired: false };
    for (present, want) in [(true, Preflight::Ok), (false, logged_out)] {
        let rig = Rig::with(unread).await;
        rig.put(tailnet("t"));
        let check = |rig: &Rig| {
            let net = rig.net.clone();
            tokio::spawn(async move { net.preflight("t").await.0 })
        };
        let first = check(&rig);
        let failing = rig.next(is("MarkerRead")).await;
        let joined = check(&rig);
        rig.settle().await;
        tokio::task::yield_now().await;
        assert!(!first.is_finished() && !joined.is_finished());
        rig.bridge.error(failing, "INTERNAL");
        assert_eq!(within(first).await.unwrap(), Preflight::Checking);
        assert_eq!(within(joined).await.unwrap(), Preflight::Checking);
        assert_eq!(rig.count(is("MarkerRead")), 1);

        let slow = check(&rig);
        let overdue = rig.next(is("MarkerRead")).await;
        rig.bridge.settle(overdue, Settle::Overdue);
        assert_eq!(within(slow).await.unwrap(), Preflight::Checking);

        // No answer at all: the read has its own end.
        let stuck = check(&rig);
        let last = rig.next(is("MarkerRead")).await;
        let from = Instant::now();
        assert_eq!(within(stuck).await.unwrap(), Preflight::Checking);
        assert!(from.elapsed() <= Duration::from_secs(30));

        // What it says after that is late.
        rig.bridge.reply(last, NetReply::Exists(!present));
        let fresh = check(&rig);
        let read = rig.next(is("MarkerRead")).await;
        rig.bridge.reply(read, NetReply::Exists(present));
        assert_eq!(within(fresh).await.unwrap(), want);
        assert_eq!(rig.count(is("MarkerRead")), 4);
        assert_eq!(rig.count(is("StartNode")), 0);
    }
}

/// The check ends though the stored network cannot be read meanwhile.
#[tokio::test(start_paused = true)]
async fn e12_the_check_does_not_wait_for_unsettled_storage() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    rig.catalog.unsettled.store(true, Ordering::SeqCst);
    let from = Instant::now();
    let answer = within(rig.net.preflight("t")).await.0;
    assert_eq!(answer, Preflight::Checking);
    assert_eq!(from.elapsed(), Duration::from_secs(30));
    assert_eq!(rig.count(is("MarkerRead")), 0);
    rig.catalog.unsettled.store(false, Ordering::SeqCst);
    assert_eq!(within(rig.net.preflight("t")).await.0, Preflight::Ok);
}

#[tokio::test(start_paused = true)]
async fn e12_the_check_judges_the_route_and_the_login() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    rig.put(proxy("p", 1));
    let (answer, decision) = within(rig.net.preflight("none")).await;
    assert_eq!(answer, Preflight::Refused(Recovery::EditHost));
    assert!(matches!(decision, RouteDecision::Missing { .. }));
    assert_eq!(within(rig.net.preflight("p")).await.0, Preflight::Ok);
    assert_eq!(rig.count(is("MarkerRead")), 0);
    // A login that expired is known from the node's own sample, and still
    // is after the node stopped.
    rig.set_policy(|c| match c {
        NetCall::Status { .. } => Some(node("NeedsLogin", true)),
        c => routine(c),
    });
    assert_eq!(
        within(rig.dial("t", 7)).await.unwrap_err(),
        NetCode::LoginExpired
    );
    let expired = Preflight::NeedsLogin { expired: true };
    assert_eq!(within(rig.net.preflight("t")).await.0, expired);
    rig.seen(1, is("Stop")).await;
    let view = rig.shown("t", |v| !v.running).await;
    assert_eq!(
        (view.phase, view.expired),
        (Some(TailnetPhase::Expired), true)
    );
    assert_eq!(within(rig.net.preflight("t")).await.0, expired);
    assert!(within(rig.net.finish(NET_ROOT)).await);
    let (answer, _) = within(rig.net.preflight("t")).await;
    assert_eq!(answer, Preflight::Refused(Recovery::Retry));
}

/// Outside a login a node starts only for a network known to be logged in.
/// Whatever the marker says, a dial and the check before connecting agree on
/// it, from one read.
#[tokio::test(start_paused = true)]
async fn e13_a_dial_starts_the_node_of_a_logged_in_network_only() {
    let unread = |c: &NetCall| match c {
        NetCall::MarkerRead { .. } => None,
        NetCall::OpenDial { .. } => Some(dial("t")),
        c => routine(c),
    };
    let logged_out = Preflight::NeedsLogin { expired: false };
    let answered = |present| Settle::Answer(NetAnswer::Reply(NetReply::Exists(present)));
    for (read, code, check, starts) in [
        (answered(true), None, Preflight::Ok, 1),
        (answered(false), Some(NetCode::NeedsLogin), logged_out, 0),
        (
            Settle::Answer(NetAnswer::Failed),
            Some(NetCode::Busy),
            Preflight::Checking,
            0,
        ),
        (Settle::Overdue, Some(NetCode::Busy), Preflight::Checking, 0),
    ] {
        let rig = Rig::with(unread).await;
        rig.put(tailnet("t"));
        let dialing = rig.spawn_dial("t", 10);
        let asked = rig.next(is("MarkerRead")).await;
        let net = rig.net.clone();
        let checking = tokio::spawn(async move { net.preflight("t").await.0 });
        let net = rig.net.clone();
        let listing = tokio::spawn(async move { net.devices("t").await });
        rig.settle().await;
        assert_eq!(rig.count(is("StartNode")), 0);
        let from = Instant::now();
        rig.bridge.settle(asked, read);
        assert_eq!(within(dialing).await.unwrap().err(), code);
        assert!(from.elapsed() < Duration::from_secs(1));
        assert_eq!(within(checking).await.unwrap(), check);
        if code.is_some() {
            assert_eq!(within(listing).await.unwrap().err(), code);
        }
        assert_eq!(rig.count(is("MarkerRead")), 1);
        assert_eq!(rig.count(is("StartNode")), starts);
        if check == Preflight::Checking {
            // Dialling again reads it again.
            let again = rig.spawn_dial("t", 10);
            let asked = rig.next(is("MarkerRead")).await;
            rig.bridge.reply(asked, NetReply::Exists(false));
            let refused = within(again).await.unwrap().unwrap_err();
            assert_eq!(refused, NetCode::NeedsLogin);
        }
    }
}

/// More networks than reads at a time take turns; none is refused for that.
#[tokio::test(start_paused = true)]
async fn e13_reads_of_several_networks_take_turns() {
    let rig = Rig::with(|c| match c {
        NetCall::MarkerRead { .. } => None,
        NetCall::OpenDial { .. } => Some(dial("t")),
        c => routine(c),
    })
    .await;
    let networks = ["a", "b", "c"];
    let dialing = networks.map(|id| {
        rig.put(tailnet(id));
        rig.spawn_dial(id, 10)
    });
    let mut read = rig.next(is("MarkerRead")).await;
    rig.settle().await;
    assert_eq!(rig.count(is("MarkerRead")), 2);
    for last in [false, false, true] {
        rig.bridge.reply(read, NetReply::Exists(true));
        if !last {
            read = rig.next(is("MarkerRead")).await;
        }
    }
    for dialing in dialing {
        drop(within(dialing).await.unwrap().unwrap());
    }
}

impl Rig {
    /// Two reads of the marker of `t` are overdue. They keep every place
    /// there is until they end.
    async fn stuck_reads() -> (Self, [u64; 2]) {
        let rig = Self::with(|c| match c {
            NetCall::MarkerRead { .. } => None,
            NetCall::OpenDial { .. } => Some(dial("t")),
            c => routine(c),
        })
        .await;
        rig.put(tailnet("t"));
        let mut stuck = [0; 2];
        for read in &mut stuck {
            let dialing = rig.spawn_dial("t", 10);
            *read = rig.next(is("MarkerRead")).await;
            rig.bridge.settle(*read, Settle::Overdue);
            let refused = within(dialing).await.unwrap().unwrap_err();
            assert_eq!(refused, NetCode::Busy);
        }
        (rig, stuck)
    }

    /// Everything that holds up a read of `t` ended, and nothing came of it.
    async fn nothing_started(&self) {
        self.settle().await;
        assert_eq!(self.count(is("StartNode")), 0);
        let rt = self.net.runtime().unwrap();
        assert_eq!(rt.table.lock().unwrap().used(Channel::File), 0);
        let dialing = self.spawn_dial("t", 10);
        let read = self.next(is("MarkerRead")).await;
        self.bridge.reply(read, NetReply::Exists(true));
        drop(within(dialing).await.unwrap().unwrap());
    }
}

/// A read that never gets a place ends for everyone who waits for it, and
/// does not stay in the queue.
#[tokio::test(start_paused = true)]
async fn e13_a_marker_read_without_a_place_ends_in_time() {
    let (rig, stuck) = Rig::stuck_reads().await;
    let from = Instant::now();
    let mut dialing = Box::pin(rig.dial("t", 10));
    assert!(once(dialing.as_mut()).is_pending());
    rig.settle().await;
    advance(Duration::from_secs(10)).await;
    let lineage = rig.grant("t").lineage;
    let ended = within(async {
        tokio::join!(
            async { (dialing.await.err(), from.elapsed()) },
            async { (rig.net.devices("t").await.err(), from.elapsed()) },
            async {
                let edit = rig.net.prepare_control(tailnet("t"), lineage);
                (edit.await.err(), from.elapsed())
            },
            async {
                let live = rig.net.live(vec!["t".into()], true).await.remove(0);
                (live.marker, from.elapsed())
            },
            async { (rig.net.preflight("t").await.0, from.elapsed()) },
        )
    })
    .await;
    let limit = Duration::from_secs(30);
    let busy = (Some(NetCode::Busy), limit);
    let unknown = ((Marker::Unread, limit), (Preflight::Checking, limit));
    assert_eq!(ended, (busy, busy, busy, unknown.0, unknown.1));
    for read in stuck {
        rig.bridge.reply(read, NetReply::Exists(true));
    }
    rig.settle().await;
    assert_eq!(rig.count(is("MarkerRead")), 2);
    rig.nothing_started().await;
}

/// The wait for a place counts, and an answer after that time is late.
#[tokio::test(start_paused = true)]
async fn e13_a_marker_read_that_got_its_place_late_ends_in_time() {
    let (rig, stuck) = Rig::stuck_reads().await;
    let from = Instant::now();
    let mut dialing = Box::pin(rig.dial("t", 10));
    assert!(once(dialing.as_mut()).is_pending());
    rig.settle().await;
    advance(Duration::from_secs(20)).await;
    rig.bridge.reply(stuck[0], NetReply::Exists(true));
    let read = rig.next(is("MarkerRead")).await;
    assert_eq!(within(dialing).await.unwrap_err(), NetCode::Busy);
    assert_eq!(from.elapsed(), Duration::from_secs(30));
    rig.bridge.settle(read, Settle::Overdue);
    for read in [read, stuck[1]] {
        rig.bridge.reply(read, NetReply::Exists(true));
    }
    rig.nothing_started().await;
}

/// A node that already runs is used, though its marker was not written.
#[tokio::test(start_paused = true)]
async fn e13_a_running_node_needs_no_marker() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("t")),
        NetCall::MarkerRead { .. } => Some(NetReply::Exists(false)),
        NetCall::MarkerWrite { .. } => None,
        c => routine(c),
    })
    .await;
    rig.put(tailnet("t"));
    assert_eq!(within(rig.log_in("t", "")).await, Ok(String::new()));
    let write = rig.next(is("MarkerWrite")).await;
    rig.bridge.error(write, "INTERNAL");
    assert_eq!(within(rig.net.preflight("t")).await.0, Preflight::Ok);
    drop(within(rig.dial("t", 1)).await.unwrap());
    assert_eq!(rig.live("t").marker, Marker::Absent);
    assert_eq!(rig.count(is("StartNode")), 1);
}

/// What an executor of proxies knows says nothing about a tailnet that took
/// over the record.
#[tokio::test(start_paused = true)]
async fn e13_a_tailnet_waits_for_the_proxies_before_it() {
    let rig = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("t")),
        c => routine(c),
    })
    .await;
    rig.put(proxy("t", 1));
    drop(within(rig.dial("t", 1)).await.unwrap());
    let retired = within(rig.spawn_retire("t", true)).await.unwrap();
    assert_eq!(retired, Retired::Cleared { logged_out: true });
    drop(within(rig.dial("t", 1)).await.unwrap());
    rig.put(Config {
        revision: 2,
        ..tailnet("t")
    });
    let refused = within(rig.dial("t", 2)).await.unwrap_err();
    assert_eq!(refused, NetCode::Busy);
    assert_eq!(rig.count(is("StartNode")), 0);
}

/// An expiry seen before the node stopped is what a dial names too.
#[tokio::test(start_paused = true)]
async fn e13_a_dial_names_the_expiry_the_check_names() {
    let rig = Rig::with(|c| match c {
        NetCall::Status { .. } => Some(node("NeedsLogin", true)),
        c => signed_out(c),
    })
    .await;
    rig.put(tailnet("t"));
    assert_eq!(within(rig.log_in("t", "")).await, Ok(PAGE.into()));
    rig.net.cancel_login("t");
    rig.seen(1, is("Stop")).await;
    rig.shown("t", |v| !v.running && v.logged_in == Some(false))
        .await;
    let check = within(rig.net.preflight("t")).await.0;
    assert_eq!(check, Preflight::NeedsLogin { expired: true });
    let refused = within(rig.dial("t", 7)).await.unwrap_err();
    assert_eq!(refused, NetCode::LoginExpired);
    assert_eq!(rig.count(is("StartNode")), 1);
}

/// A visible page and a login that waits for the browser share one sampler;
/// hiding every page leaves only what the login needs.
#[tokio::test(start_paused = true)]
async fn e12_a_visible_page_and_a_login_share_one_sampler() {
    let (rig, _) = Rig::browsing().await;
    // Samples in 30 seconds, at most two of them by the idle tick.
    async fn half_minute(rig: &Rig) -> usize {
        rig.settle().await;
        let from = rig.count(is("Status"));
        for _ in 0..30 {
            advance(Duration::from_secs(1)).await;
            rig.settle().await;
            rig.settle().await;
        }
        rig.count(is("Status")) - from
    }
    assert!((15..=17).contains(&half_minute(&rig).await));
    rig.net.watch(true).await;
    rig.net.watch(true).await;
    assert!((15..=17).contains(&half_minute(&rig).await));
    // A fence comes before a change of identity: nothing is sampled for show.
    let fence = rig.net.fence("t");
    assert!(half_minute(&rig).await <= 2);
    drop(fence);
    // The login ends: the page alone keeps the sampler going.
    rig.net.cancel_login("t");
    assert!((15..=17).contains(&half_minute(&rig).await));
    rig.net.watch(false).await;
    advance(Duration::from_secs(3)).await;
    rig.settle().await;
    // A page that opens on a resting network does not wait for its facts.
    let (from, n) = (Instant::now(), rig.count(is("Status")));
    rig.net.watch(true).await;
    rig.seen(n + 1, is("Status")).await;
    assert_eq!(from.elapsed(), Duration::ZERO);
    rig.net.watch(false).await;
    assert!(half_minute(&rig).await <= 2);
}

/// While a page is visible an unread marker is read, and read again after a
/// failure, so a network never shows as being checked for good.
#[tokio::test(start_paused = true)]
async fn e12_a_visible_network_does_not_stay_unchecked() {
    let rig = Rig::with(|c| match c {
        NetCall::MarkerRead { .. } => None,
        c => routine(c),
    })
    .await;
    rig.put(tailnet("t"));
    assert_eq!(rig.count(is("MarkerRead")), 0);
    rig.net.watch(true).await;
    let read = rig.next(is("MarkerRead")).await;
    let view = rig.shown("t", |_| true).await;
    assert_eq!(view.phase, Some(TailnetPhase::Checking));
    assert_eq!(view.logged_in, None);
    rig.bridge.error(read, "INTERNAL");
    // The page need not ask again.
    let read = rig.next(is("MarkerRead")).await;
    rig.bridge.error(read, "INTERNAL");
    let read = rig.next(is("MarkerRead")).await;
    rig.bridge.reply(read, NetReply::Exists(true));
    let view = rig.shown("t", |v| v.logged_in.is_some()).await;
    assert_eq!(view.phase, Some(TailnetPhase::LoggedIn));
    advance(Duration::from_secs(20)).await;
    rig.settle().await;
    assert_eq!(rig.count(is("MarkerRead")), 3);
}

// ---- facts

/// Revoking the identity leaves its samples out in that same step, while the
/// old node still waits to be stopped, and a sample already on its way does
/// not bring them back.
#[tokio::test(start_paused = true)]
async fn revoked_facts_are_never_shown_or_judged() {
    let rig = Rig::with(|c| match c {
        NetCall::Stop { .. } => None,
        c => routine(c),
    })
    .await;
    rig.put(tailnet("t"));
    drop(within(rig.login(&Steps::new(&rig.catalog, true), "t")).await);
    let view = rig
        .shown("t", |v| v.phase == Some(TailnetPhase::Active))
        .await;
    assert!(view.running && view.node.is_some());
    assert_eq!(within(rig.net.preflight("t")).await.0, Preflight::Ok);
    // A sample is out when the identity is revoked.
    rig.set_policy(|c| match c {
        NetCall::Stop { .. } | NetCall::Status { .. } => None,
        c => routine(c),
    });
    rig.net.watch(true).await;
    let late = rig.next(is("Status")).await;
    let retiring = rig.spawn_retire("t", true);
    let gone = |v: &NetworkView| {
        !v.running && v.node.is_none() && v.phase == Some(TailnetPhase::NotLoggedIn)
    };
    rig.shown("t", |v| v.logged_in == Some(false)).await;
    assert!(gone(&rig.shown("t", |_| true).await));
    rig.bridge.reply(late, running(3));
    let stop = rig.next(is("Stop")).await;
    rig.settle().await;
    let facts = rig.live("t").facts;
    assert_eq!((facts.running, facts.status), (false, None));
    let view = rig.shown("t", |_| true).await;
    assert!(gone(&view), "{view:?}");
    assert_eq!(view.leases, 0);
    let logged_out = Preflight::NeedsLogin { expired: false };
    assert_eq!(within(rig.net.preflight("t")).await.0, logged_out);
    rig.bridge.reply(stop, NetReply::Done);
    within(retiring).await.unwrap();
}

/// Revoking a proxy in use leaves its instances and leases out of the view
/// in that same step, though the stored record is still there.
#[tokio::test(start_paused = true)]
async fn a_revoked_proxy_is_not_shown_running() {
    let rig = Rig::with(|c| match c {
        NetCall::Leases { .. } => Some(NetReply::Count(2)),
        c => manual_open(c),
    })
    .await;
    rig.put(proxy("p", 1));
    let dialing = rig.spawn_dial("p", 7);
    let open = rig.next(is("OpenDial")).await;
    rig.bridge.reply(open, dial("p"));
    let _ticket = within(dialing).await.unwrap().unwrap();
    let _ = within(rig.net.resumed(vec!["p".into()])).await;
    let view = rig.shown("p", |_| true).await;
    assert_eq!((view.running, view.leases), (true, 2));
    rig.set_policy(|c| match c {
        NetCall::Leases { .. } | NetCall::Stop { .. } => None,
        c => manual_open(c),
    });
    let _retiring = rig.spawn_retire("p", true);
    rig.next(is("Leases")).await;
    rig.settle().await;
    let view = rig.shown("p", |_| true).await;
    assert_eq!((view.running, view.leases), (false, 0));
}

/// A restarted node shows nothing of the one before it until it is sampled.
#[tokio::test(start_paused = true)]
async fn facts_belong_to_the_running_instance() {
    let rig = Rig::new().await;
    rig.put(tailnet("t"));
    drop(within(rig.login(&Steps::new(&rig.catalog, true), "t")).await);
    rig.shown("t", |v| v.logged_in == Some(true)).await;
    rig.seen(1, is("Stop")).await;
    let view = rig.shown("t", |v| !v.running).await;
    assert_eq!(
        (view.phase, view.node),
        (Some(TailnetPhase::LoggedIn), None)
    );
    rig.set_policy(|c| match c {
        NetCall::Status { .. } => None,
        c => manual_open(c),
    });
    let _dial = rig.spawn_dial("t", 7);
    let status = rig.next(is("Status")).await;
    rig.settle().await;
    let view = rig.shown("t", |v| v.running).await;
    assert_eq!(
        (view.phase, view.node),
        (Some(TailnetPhase::LoggedIn), None)
    );
    rig.bridge.reply(status, running(0));
    let view = rig.shown("t", |v| v.node.is_some()).await;
    assert_eq!(view.node.unwrap().0, NodeState::Running);
    // Bound to another control server than the one stored now.
    let mut other = tailnet("t");
    let Setup::Tailnet { control, .. } = &mut other.setup else {
        unreachable!()
    };
    *control = "https://other.example".into();
    rig.put(other);
    rig.net.stored();
    let view = rig.shown("t", |v| !v.running).await;
    assert_eq!(
        (view.phase, view.logged_in, view.node),
        (Some(TailnetPhase::NotLoggedIn), Some(false), None)
    );
    let logged_out = Preflight::NeedsLogin { expired: false };
    assert_eq!(within(rig.net.preflight("t")).await.0, logged_out);
}
