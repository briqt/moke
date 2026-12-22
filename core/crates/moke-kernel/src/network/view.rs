// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What views are told of the networks, and what they ask for. Executors
//! publish their own facts; a view joins them with the stored records. A
//! version counts every change, and a subscriber that fell behind only ever
//! gets the latest view. Visible pages and a login waiting for the browser
//! share one sampler per network.

use super::actor::{Actor, Now, Purpose, Timer};
use super::attempt::LoginError;
use super::bridge::NetCall;
use super::{Config, Live, Network, NodeDetails, Runtime};
use moke_domain::RouteDecision;
use moke_domain::network::codes::Recovery;
use moke_domain::network::due::return_delay;
use moke_domain::network::login::{Flow, SAMPLE_EVERY};
use moke_domain::network::machine::{Instance, Marker, NetKind, NodeState, NodeStatus, Phase};
use moke_domain::network::view::{self, Facts, Preflight, TailnetPhase};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use tokio::sync::{oneshot, watch};

/// A network's latest login as a view shows it. The page address is not
/// part of it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LoginView {
    pub attempt: u64,
    pub flow: Flow,
    pub failure: Option<LoginError>,
}

/// One stored network as a view shows it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NetworkView {
    pub network: String,
    /// The tailnet's current identity, or the proxy as stored now, runs.
    pub running: bool,
    pub leases: u32,
    /// `None` for a proxy.
    pub phase: Option<TailnetPhase>,
    /// `None` while the login marker is unread, and for a proxy.
    pub logged_in: Option<bool>,
    pub expired: bool,
    /// The latest sample of the running tailnet.
    pub node: Option<(NodeState, NodeDetails)>,
    pub login: Option<LoginView>,
}

impl NetworkView {
    fn of(stored: &Config, live: &Live, now: i64) -> Self {
        let network = stored.network.clone();
        let Some(control) = stored.control() else {
            let leases = live.proxies.get(&stored.revision);
            return Self {
                network,
                running: leases.is_some(),
                leases: leases.copied().unwrap_or(0),
                phase: None,
                logged_in: None,
                expired: false,
                node: None,
                login: None,
            };
        };
        let facts = live.against(control);
        let here = facts.running && !facts.elsewhere;
        Self {
            network,
            running: here,
            leases: if here { live.leases } else { 0 },
            phase: Some(view::phase(&facts, live.login.map(|l| l.flow), true, now)),
            logged_in: view::logged_in(&facts),
            expired: facts.login_expired(now),
            node: facts
                .status
                .filter(|_| here)
                .map(|s| (s.state, live.details.clone())),
            login: live.login,
        }
    }
}

/// A view of every stored network and the version it is at least as new as.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Changes {
    pub version: u64,
    pub networks: Vec<NetworkView>,
}

/// What outlives one binding of the network runtime.
pub(crate) struct Board {
    version: watch::Sender<u64>,
    /// A network page is visible.
    watching: AtomicBool,
    attempts: AtomicU64,
}

impl Default for Board {
    fn default() -> Self {
        Self {
            version: watch::Sender::new(1),
            watching: AtomicBool::new(false),
            attempts: AtomicU64::new(0),
        }
    }
}

impl Board {
    pub(super) fn changed(&self) {
        self.version.send_modify(|v| *v += 1);
    }

    pub(super) fn watching(&self) -> bool {
        self.watching.load(Ordering::SeqCst)
    }

    /// The binding whose pages were visible is gone.
    pub(super) fn unwatch(&self) {
        self.watching.store(false, Ordering::SeqCst);
    }

    pub(super) fn next_attempt(&self) -> u64 {
        self.attempts.fetch_add(1, Ordering::SeqCst) + 1
    }

    /// The next attempt gets this number.
    #[cfg(test)]
    pub(super) fn number_from(&self, attempt: u64) {
        self.attempts.store(attempt - 1, Ordering::SeqCst);
    }
}

pub(crate) enum Msg {
    /// A network page became visible, or none is any more.
    Watch,
    /// Read the login marker unless it is known; `reply` once it is, or
    /// once reading it failed.
    Marker {
        config: Config,
        reply: Option<oneshot::Sender<()>>,
    },
}

/// The latest successful status sample, with the instance and the identity
/// it was taken of.
#[derive(Clone, Copy)]
struct Seen {
    birth: u64,
    generation: u64,
    status: NodeStatus,
}

/// What an executor keeps for views.
#[derive(Default)]
pub(super) struct Shown {
    seen: Option<Seen>,
    /// The marker read in flight; an overdue one no longer counts.
    reading: Option<u64>,
    waiting: Vec<oneshot::Sender<()>>,
}

impl Shown {
    #[cfg(test)]
    pub(super) fn idle(&self) -> bool {
        self.reading.is_none() && self.waiting.is_empty()
    }
}

impl Live {
    /// The facts as they bear on a tailnet stored with `control`. An
    /// identity bound to another server says nothing about it, by the rule
    /// of `Machine::changes_control`.
    fn against(&self, control: &str) -> Facts {
        Facts {
            elsewhere: self
                .control
                .as_deref()
                .is_some_and(|bound| bound != control),
            ..self.facts
        }
    }
}

impl Actor {
    /// The only facts views and checks are given: of the current identity,
    /// while it is not being retired, and of its running instance. A sample
    /// names the instance and the generation it was taken of, so revoking,
    /// stopping or replacing either leaves it out from that step on, whether
    /// or not the old instance still waits to be stopped.
    pub(super) fn facts(&self) -> Facts {
        let birth = self
            .m
            .instance(&self.id)
            .filter(|i| self.m.kind == NetKind::Tailnet && self.current(i))
            .and_then(|i| self.births.get(&i.id).copied());
        Facts {
            running: birth.is_some(),
            status: self
                .shown
                .seen
                .filter(|s| Some(s.birth) == birth && s.generation == self.m.generation)
                .map(|s| s.status),
            expired: self.m.expired,
            marker: self.m.marker,
            elsewhere: false,
        }
    }

    /// Running for the current identity, which is not being retired.
    pub(super) fn current(&self, i: &Instance) -> bool {
        self.m.retire.is_none() && i.phase == Phase::Running && i.generation == self.m.generation
    }

    pub(super) fn see(&mut self, birth: u64, generation: u64, status: NodeStatus) {
        self.shown.seen = Some(Seen {
            birth,
            generation,
            status,
        });
    }

    pub(super) fn on_view(&mut self, msg: Msg) {
        match msg {
            Msg::Watch => self.watched(),
            Msg::Marker { config, reply } => self.load_marker(&config, reply),
        }
    }

    /// The first sample of a page that opens does not wait for the timer.
    pub(super) fn watched(&mut self) {
        if self.rt.board.watching() {
            self.sample_shown();
            self.arm_sampler();
        }
    }

    /// One timer serves every reason to sample.
    pub(super) fn arm_sampler(&mut self) {
        self.after(SAMPLE_EVERY, Timer::Sampler);
    }

    pub(super) fn sampler(&mut self) {
        if self.rt.board.watching() || self.attempt.as_ref().is_some_and(|o| o.samples()) {
            self.sample_shown();
            self.arm_sampler();
        }
    }

    // A fence precedes a change of identity, and retirement samples what it
    // needs itself: neither gives a sample to show.
    fn sample_shown(&mut self) {
        if self.m.fence > 0 || self.m.retire.is_some() {
            return;
        }
        if self.rt.board.watching()
            && self.m.marker == Marker::Unread
            && let Some(config) = self.config.clone()
        {
            self.load_marker(&config, None);
        }
        let running: Vec<String> = self
            .m
            .instances
            .iter()
            .filter(|i| i.phase == Phase::Running && !i.logout)
            .map(|i| i.id.clone())
            .collect();
        for id in running {
            self.sample(&id);
        }
    }

    /// Reads an unread marker, joining a read already under way.
    pub(super) fn load_marker(&mut self, config: &Config, reply: Option<oneshot::Sender<()>>) {
        self.shown.waiting.retain(|tx| !tx.is_closed());
        let control = config.control().map(str::to_owned);
        let unread = control.is_some()
            && !self.rt.closing()
            && self.select_kind(NetKind::Tailnet)
            && self.m.retire.is_none()
            && self.m.marker == Marker::Unread;
        if unread && self.shown.reading.is_none() {
            self.config = Some(config.clone());
            let call = NetCall::MarkerRead {
                network: self.id.clone(),
            };
            let limit = call.timeout();
            let due = self.call(
                Purpose::MarkerRead {
                    generation: self.m.generation,
                    control: control.unwrap(),
                },
                call,
            );
            self.after(limit, Timer::MarkerRead);
            self.shown.reading = Some(due);
        }
        if let Some(reply) = reply {
            if unread && self.shown.waiting.len() < super::actor::MAILBOX {
                self.shown.waiting.push(reply);
            } else {
                let _ = reply.send(());
            }
        }
    }

    /// The marker read under way.
    pub(super) fn marker_reading(&self) -> Option<u64> {
        self.shown.reading
    }

    /// A marker read ended, or is overdue: whoever waited looks again. The
    /// published facts must already have what it found.
    pub(super) fn marker_done(&mut self, due: u64) {
        if self.shown.reading == Some(due) {
            self.shown.reading = None;
            self.publish();
            for tx in self.shown.waiting.drain(..) {
                let _ = tx.send(());
            }
        }
    }
}

impl Runtime {
    fn latest(&self, id: &str) -> Live {
        let actor = self.actors.lock().unwrap().get(id).cloned();
        actor.map_or_else(|| Live::new(id), |a| a.live.borrow().clone())
    }

    /// `None` while the stored list cannot be read, which says nothing about
    /// the networks.
    async fn views(self: &Arc<Self>) -> Option<Vec<NetworkView>> {
        let stored = self.catalog.networks().await.ok()?;
        self.load_markers(&stored);
        let now = Actor::unix_now();
        let of = |config: &Config| NetworkView::of(config, &self.latest(&config.network), now);
        Some(stored.iter().map(of).collect())
    }

    /// Nobody else asks for a marker no operation has needed yet, so a view
    /// does: an unread one would show as checking for good.
    fn load_markers(self: &Arc<Self>, stored: &[Config]) {
        for config in stored.iter().filter(|c| c.kind() == NetKind::Tailnet) {
            if self.latest(&config.network).facts.marker == Marker::Unread
                && let Ok(actor) = self.actor(&config.network)
            {
                let _ = actor.now.send(Now::View(Msg::Marker {
                    config: config.clone(),
                    reply: None,
                }));
            }
        }
    }

    /// Reads the login marker of `id` and waits for it, no longer than one
    /// such call may take. Whether it worked shows in the facts.
    async fn read_marker(self: &Arc<Self>, id: &str) {
        let read = async {
            let (config, _) = self.catalog.read(id).await.ok().flatten()?;
            let actor = self.actor(id).ok()?;
            let (reply, done) = oneshot::channel();
            let reply = Some(reply);
            actor
                .now
                .send(Now::View(Msg::Marker { config, reply }))
                .ok()?;
            done.await.ok()
        };
        let limit = NetCall::MarkerRead { network: id.into() }.timeout();
        let bounded = {
            let _guard = self.handle.enter();
            tokio::time::timeout(limit, read)
        };
        let _ = bounded.await;
    }
}

impl Network {
    /// The view of every stored network once its version is not `after`,
    /// which is the version the caller last got, or 0. Without a binding
    /// there is no network to show.
    pub async fn changes(&self, after: u64) -> Changes {
        let mut versions = self.hub.board.version.subscribe();
        let mut failures = 0;
        loop {
            // The version first: anything that changes while the view is put
            // together is newer than it, and the next call returns at once.
            let version = match versions.wait_for(|v| *v != after).await {
                Ok(version) => *version,
                Err(_) => unreachable!("the board outlives this call"),
            };
            let Some(rt) = self.runtime() else {
                return Changes {
                    version,
                    networks: Vec::new(),
                };
            };
            if let Some(networks) = rt.views().await {
                return Changes { version, networks };
            }
            failures += 1;
            let pause = {
                let _guard = rt.handle.enter();
                tokio::time::sleep(return_delay(failures))
            };
            drop(rt);
            pause.await;
        }
    }

    /// Whether any network page is visible. While one is, running networks
    /// are sampled every two seconds and unread login markers read.
    pub async fn watch(&self, on: bool) {
        if self.hub.board.watching.swap(on, Ordering::SeqCst) == on {
            return;
        }
        let Some(rt) = self.runtime() else { return };
        for actor in rt.actors() {
            let _ = actor.now.send(Now::View(Msg::Watch));
        }
        if on && let Ok(stored) = rt.catalog.networks().await {
            rt.load_markers(&stored);
        }
    }

    /// The check before connecting to `host`, and the route it judged. An
    /// unread login marker is read first; one that cannot be read answers
    /// `Checking`, and checking again reads it again.
    pub async fn preflight(&self, host: &str) -> (Preflight, RouteDecision) {
        let Some(rt) = self.runtime() else {
            return (Preflight::Refused(Recovery::Retry), RouteDecision::Loading);
        };
        let decision = rt.catalog.route(host).await;
        let judge = |marker_read| {
            view::preflight(&decision, marker_read, Actor::unix_now(), |id| {
                rt.latest(id).against(control_of(&decision))
            })
        };
        let mut answer = judge(false);
        if answer == Preflight::ReadMarker {
            if let RouteDecision::Ready { target } = &decision
                && let Some(network) = &target.network
            {
                rt.read_marker(&network.id).await;
            }
            answer = judge(true);
        }
        (answer, decision)
    }

    /// The stored list of networks changed.
    pub(crate) fn stored(&self) {
        self.hub.board.changed();
    }
}

fn control_of(decision: &RouteDecision) -> &str {
    use moke_domain::RouteNetworkConfig::Tailscale;
    match decision {
        RouteDecision::Ready { target } => match target.network.as_ref().map(|n| &n.config) {
            Some(Tailscale { control_url }) => control_url,
            _ => "",
        },
        _ => "",
    }
}
