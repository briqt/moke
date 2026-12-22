// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Login attempts the kernel owns. The attempt's state lives in its
//! network's executor, which applies every event in one step: results of the
//! storage steps, the end of the start steps, samples, cancels, revocation
//! and time. A task outside the executor does the I/O the executor cues and
//! reports back; it never judges whether the attempt still counts. Ending an
//! attempt drops its cues, which ends the task wherever it waits, so a
//! cancel waits for neither the task nor a storage flow ahead of it.

use super::actor::{Access, Actor, ActorRef, Now, Purpose};
use super::bridge::{NetCall, NetReply, Secret};
use super::{Boxed, Network, Runtime};
use crate::store::{StoreBytes, StoreResult, StoreStatus};
use moke_domain::RouteNetwork;
use moke_domain::network::codes::NetCode;
use moke_domain::network::due::Settlement;
use moke_domain::network::login::{self, Attempt, LoginUrl, Stage};
use moke_domain::network::machine::{Check, Completion, Gate, Prepared, check_prepared};
use std::sync::Arc;
use std::sync::atomic::Ordering;
use tokio::sync::{mpsc, oneshot};

/// Why an attempt failed after its network was saved.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LoginError {
    /// The storage step that prepares the identity failed.
    Store(StoreStatus),
    Net(NetCode),
}

impl From<NetCode> for LoginError {
    fn from(code: NetCode) -> Self {
        Self::Net(code)
    }
}

pub(super) type Event = login::Event<LoginError>;

/// What a login starts from.
pub struct LoginDraft {
    /// The network record as the form edited it.
    pub entry: StoreBytes,
    pub editing: bool,
    pub auth_key: Secret,
}

/// The storage steps of a login. Dropping a step before it ends cancels it.
pub trait LoginSteps: Send + Sync + 'static {
    /// The tailnet a record describes; `None` for any other record and for
    /// a control server that may not be used.
    fn tailnet(&self, entry: &StoreBytes) -> Option<RouteNetwork>;
    fn save(&self, entry: StoreBytes, editing: bool) -> Boxed<'_, StoreResult>;
    /// Advances the network's identity; the result carries what it prepared.
    fn prepare(&self, network: RouteNetwork) -> Boxed<'_, StoreResult>;
}

/// The I/O an attempt's task does next.
pub(crate) enum Cue {
    Prepare,
    Start(Prepared),
    /// The route lineage moved: read the stored record again and compare.
    Review,
}

pub(crate) enum Msg {
    Begin {
        attempt: u64,
        cues: mpsc::UnboundedSender<Cue>,
    },
    /// A storage step ended.
    Step { attempt: u64, event: Event },
    /// The start steps ended without ever running in the executor.
    Unstarted { attempt: u64, code: NetCode },
    Reviewed {
        attempt: u64,
        fresh: Result<u64, NetCode>,
    },
    TakeUrl {
        attempt: u64,
        auto: bool,
        reply: oneshot::Sender<Option<String>>,
    },
}

/// The latest attempt of a network, kept while it lives or its failure is
/// still shown.
pub(super) struct Owned {
    a: Attempt<LoginError>,
    /// Gone once the attempt ended.
    cues: Option<mpsc::UnboundedSender<Cue>>,
    /// The authority its start steps ended with.
    generation: u64,
    lineage: u64,
    reviewing: bool,
}

impl Owned {
    /// Waiting for the browser: its node is sampled whoever watches.
    pub(super) fn samples(&self) -> bool {
        self.a.samples()
    }

    pub(super) fn view(&self) -> Option<super::view::LoginView> {
        Some(super::view::LoginView {
            attempt: self.a.attempt(),
            flow: self.a.flow()?,
            failure: self.a.failure().copied(),
        })
    }

    fn cue(&self, cue: Cue) {
        if let Some(cues) = &self.cues {
            let _ = cues.send(cue);
        }
    }

    #[cfg(test)]
    pub(super) fn state(&self) -> &Attempt<LoginError> {
        // An attempt that ended has let its task go.
        assert_eq!(self.cues.is_some(), self.a.stage().is_some());
        &self.a
    }
}

impl Actor {
    pub(super) fn on_attempt(&mut self, msg: Msg) {
        match msg {
            Msg::Begin { attempt, cues } => self.begin_attempt(attempt, cues),
            Msg::Step { attempt, event } => {
                if self.owns_attempt(attempt) {
                    self.attempt_step(event);
                }
            }
            Msg::Unstarted { attempt, code } => {
                let starting = self.attempt.as_ref().is_some_and(|o| {
                    o.a.attempt() == attempt && o.a.stage() == Some(Stage::Starting)
                });
                if starting && !self.starting_login(attempt) {
                    self.attempt_failed(code);
                }
            }
            Msg::Reviewed { attempt, fresh } => self.attempt_reviewed(attempt, fresh),
            Msg::TakeUrl {
                attempt,
                auto,
                reply,
            } => {
                // A caller that left must not use up the automatic opening.
                if !reply.is_closed() {
                    let url = self
                        .attempt
                        .as_mut()
                        .and_then(|o| o.a.take_url(attempt, auto));
                    let _ = reply.send(url);
                }
            }
        }
    }

    pub(super) fn owns_attempt(&self, attempt: u64) -> bool {
        self.attempt
            .as_ref()
            .is_some_and(|o| o.a.attempt() == attempt)
    }

    /// A later attempt replaces the one before it; an earlier or already
    /// ended one never starts. Refusing drops its cues.
    fn begin_attempt(&mut self, attempt: u64, cues: mpsc::UnboundedSender<Cue>) {
        if attempt <= self.m.login_floor
            || !self.rt.admitting()
            || self
                .attempt
                .as_ref()
                .is_some_and(|o| o.a.attempt() >= attempt)
        {
            return;
        }
        self.attempt_step(Event::Cancel);
        self.attempt = Some(Owned {
            a: Attempt::new(self.id.clone(), attempt, self.elapsed()),
            cues: Some(cues),
            generation: 0,
            lineage: 0,
            reviewing: false,
        });
    }

    /// The single way an attempt changes. Its end takes its hold, its
    /// watermark and any start step still under way with it, in this step.
    pub(super) fn attempt_step(&mut self, event: Event) {
        let Some(owned) = self.attempt.as_mut() else {
            return;
        };
        let before = owned.a.stage();
        owned.a.step(event);
        let after = owned.a.stage();
        if before != after {
            match after {
                Some(Stage::Saving) => {}
                Some(Stage::Preparing) => owned.cue(Cue::Prepare),
                Some(Stage::Starting) => {
                    if let Some(prepared) = owned.a.prepared() {
                        owned.cue(Cue::Start(prepared.clone()));
                    }
                }
                Some(Stage::Browser) => self.arm_sampler(),
                None => {
                    owned.cues = None;
                    owned.reviewing = false;
                    let attempt = owned.a.attempt();
                    self.withdraw_page();
                    self.login_end_event(attempt);
                }
            }
        }
        if self
            .attempt
            .as_ref()
            .is_some_and(|o| o.a.stage().is_none() && o.a.flow().is_none())
        {
            self.attempt = None;
        }
    }

    fn attempt_failed(&mut self, code: NetCode) {
        self.attempt_step(match code {
            NetCode::Cancelled => Event::Cancel,
            code => Event::Failed(LoginError::Net(code)),
        });
    }

    /// Facts read at the start of every step: an explicit cancel, which
    /// also dismisses a failure, and a task that is gone.
    pub(super) fn attempt_due(&mut self, ended: u64) {
        if self.attempt.as_ref().is_some_and(|o| {
            o.a.attempt() <= ended || o.cues.as_ref().is_some_and(|c| c.is_closed())
        }) {
            self.attempt_step(Event::Cancel);
        }
    }

    /// Login `by` took the hold over: an earlier attempt still under way
    /// ends with it.
    pub(super) fn attempt_replaced(&mut self, by: u64) {
        if self
            .attempt
            .as_ref()
            .is_some_and(|o| o.a.attempt() < by && o.a.stage().is_some())
        {
            self.attempt_step(Event::Cancel);
        }
    }

    /// The deadline includes suspend. It comes before any other event,
    /// except that a resume samples first and settles what its samples leave.
    pub(super) fn attempt_expire(&mut self) {
        let now = self.elapsed();
        self.attempt_step(Event::Tick(now));
    }

    /// The network's identity is revoked. While an attempt saves it has no
    /// identity yet, and a changed control server retires the old one from
    /// within that very save; a logout or deletion cancels the attempt itself.
    pub(super) fn attempt_revoked(&mut self) {
        if self
            .attempt
            .as_ref()
            .is_some_and(|o| o.a.stage() != Some(Stage::Saving))
        {
            self.attempt_step(Event::Revoke);
        }
    }

    /// The start steps of `attempt` ended in this step. `Ok(None)`: they
    /// never asked for a login page.
    pub(super) fn attempt_started(
        &mut self,
        attempt: u64,
        generation: u64,
        lineage: u64,
        result: Result<Option<LoginUrl>, NetCode>,
    ) {
        // An attempt that already ended keeps the end it had.
        let Some(owned) = self
            .attempt
            .as_mut()
            .filter(|o| o.a.attempt() == attempt && o.a.stage().is_some())
        else {
            return;
        };
        match result {
            Ok(url) => {
                owned.generation = generation;
                owned.lineage = lineage;
                self.attempt_step(Event::Started(url));
                self.attempt_page();
            }
            Err(code) => self.attempt_failed(code),
        }
    }

    /// The state machine recorded a completion from a sample of this attempt.
    pub(super) fn attempt_completed(&mut self) {
        if let Some(Completion { attempt, prepared }) = self.m.completed.clone()
            && self.owns_attempt(attempt)
        {
            self.attempt_step(Event::Completed(Completion { attempt, prepared }));
        }
    }

    /// Asks for the login page once the attempt's own node needs login. The
    /// request is an irreversible step: the slot comes first, then every
    /// check on current facts, then the request, all in one step. Whatever
    /// refuses it for now leaves the attempt to its next sample.
    pub(super) fn attempt_page(&mut self) {
        let Some(owned) = &self.attempt else { return };
        let Some(status) = self.facts().status else {
            return;
        };
        if owned.reviewing || !owned.a.wants_page(&status) {
            return;
        }
        let attempt = owned.a.attempt();
        let check = Check {
            listed: self.rt.listed(),
            lineage: self.rt.lineage(),
            grant: owned.lineage,
            generation: owned.generation,
            control: owned.a.prepared().map(|p| p.control.as_str()),
            instance: Some(&self.id),
        };
        match self.gate_for(None, check, Access::Use) {
            Gate::Refuse(_) => return,
            Gate::Stale => {
                let owned = self.attempt.as_mut().unwrap();
                owned.reviewing = owned.a.fetch_url(&status);
                owned.cue(Cue::Review);
                return;
            }
            Gate::Pass => {}
        }
        if !self.page_slot(attempt) {
            return;
        }
        if self.attempt.as_mut().unwrap().a.fetch_url(&status) {
            self.foreground(
                Purpose::PageUrl { attempt },
                NetCall::LoginUrl {
                    instance: self.id.clone(),
                },
            );
        }
    }

    /// Only a record that is gone or differs ends the attempt; a read that
    /// failed is tried again with the next sample.
    fn attempt_reviewed(&mut self, attempt: u64, fresh: Result<u64, NetCode>) {
        let Some(owned) = self
            .attempt
            .as_mut()
            .filter(|o| o.a.attempt() == attempt && o.reviewing)
        else {
            return;
        };
        owned.reviewing = false;
        match fresh {
            Ok(lineage) => {
                owned.lineage = lineage;
                self.attempt_step(Event::NotAsked);
                self.attempt_page();
            }
            Err(NetCode::RouteChanged) => self.attempt_failed(NetCode::RouteChanged),
            Err(_) => self.attempt_step(Event::NotAsked),
        }
    }

    pub(super) fn attempt_paged(&mut self, attempt: u64, how: Settlement, reply: Option<NetReply>) {
        if !self.owns_attempt(attempt) {
            return;
        }
        self.attempt_step(match (how, reply) {
            (Settlement::Done(_), Some(NetReply::Text(url))) => Event::Url(LoginUrl::new(url)),
            (Settlement::NotExecuted, _) => Event::NotAsked,
            (how, _) => Event::Failed(LoginError::Net(super::actor::failure(how))),
        });
    }
}

/// The task's side of one attempt.
struct Task {
    rt: Arc<Runtime>,
    actor: ActorRef,
    network: String,
    attempt: u64,
    steps: Arc<dyn LoginSteps>,
    cues: mpsc::UnboundedReceiver<Cue>,
}

impl Task {
    fn tell(&self, msg: Msg) {
        let _ = self.actor.now.send(Now::Attempt(msg));
    }

    fn step(&self, event: Event) {
        self.tell(Msg::Step {
            attempt: self.attempt,
            event,
        });
    }

    async fn run(mut self, draft: LoginDraft, reply: oneshot::Sender<StoreResult>) {
        let auth_key = Secret::new(login::auth_key(draft.auth_key.expose()));
        // The save is the form's: it runs to its end and the form learns how
        // it went, even if the attempt ends meanwhile.
        let saved = self.steps.save(draft.entry, draft.editing).await;
        let stored = matches!(saved.status, StoreStatus::Saved | StoreStatus::Unchanged)
            .then(|| saved.value.as_ref().and_then(|v| self.steps.tailnet(v)))
            .flatten();
        let Some(network) = stored else {
            self.step(Event::SaveFailed);
            let _ = reply.send(saved);
            return;
        };
        let moke_domain::RouteNetworkConfig::Tailscale { control_url } = &network.config else {
            unreachable!("a tailnet");
        };
        self.step(Event::Saved {
            control: control_url.clone(),
        });
        // The form returns once the executor took the save over.
        let accepted = self.cues.recv().await;
        let _ = reply.send(saved);
        if !matches!(accepted, Some(Cue::Prepare)) {
            return;
        }
        let steps = self.steps.clone();
        let prepared = tokio::select! {
            biased;
            // No cue comes while a storage step runs: this is the end, and
            // leaving cancels the step.
            _ = self.cues.recv() => return,
            result = steps.prepare(network) => result,
        };
        self.step(match (prepared.status, prepared.prepared) {
            (StoreStatus::Saved, Some(p)) => Event::Prepared(Prepared {
                network: p.id,
                revision: p.revision,
                epoch: p.epoch,
                tailnet: p.tailnet,
                control: p.control_url,
                invalid_control: p.invalid_control,
            }),
            (StoreStatus::Cancelled, _) => Event::Cancel,
            (StoreStatus::Saved, None) => Event::Failed(LoginError::Store(StoreStatus::Io)),
            (status, _) => Event::Failed(LoginError::Store(status)),
        });
        let Some(Cue::Start(prepared)) = self.cues.recv().await else {
            return;
        };
        let rt = self.rt.clone();
        let network = self.network.clone();
        let mut next = None;
        let started = {
            let begin = rt.login_begin(&network, self.attempt, prepared.clone(), auth_key);
            tokio::pin!(begin);
            loop {
                tokio::select! {
                    biased;
                    result = &mut begin => break result,
                    cue = self.cues.recv() => match cue {
                        Some(cue) => next = Some(cue),
                        None => return,
                    }
                }
            }
        };
        // The executor already took over whatever its own steps returned.
        if let Err(code) = started {
            self.tell(Msg::Unstarted {
                attempt: self.attempt,
                code,
            });
        }
        loop {
            let cue = match next.take() {
                Some(cue) => Some(cue),
                None => self.cues.recv().await,
            };
            let Some(Cue::Review) = cue else { return };
            let fresh = tokio::select! {
                biased;
                _ = self.cues.recv() => return,
                fresh = review(&rt, &prepared) => fresh,
            };
            self.tell(Msg::Reviewed {
                attempt: self.attempt,
                fresh,
            });
        }
    }
}

async fn review(rt: &Runtime, prepared: &Prepared) -> Result<u64, NetCode> {
    let (config, lineage) = rt
        .catalog
        .read(&prepared.network)
        .await?
        .ok_or(NetCode::RouteChanged)?;
    check_prepared(prepared, &config.prepared())?;
    Ok(lineage)
}

type Begun = (oneshot::Receiver<StoreResult>, Boxed<'static, ()>);

impl Runtime {
    /// Installs a new attempt and returns its task, with where the result of
    /// its save arrives. Nothing was saved when this refuses.
    pub(super) fn begin_attempt(
        self: &Arc<Self>,
        steps: Arc<dyn LoginSteps>,
        draft: LoginDraft,
    ) -> Result<Begun, StoreStatus> {
        let network = steps.tailnet(&draft.entry).ok_or(StoreStatus::Invalid)?.id;
        if !self.admitting() {
            return Err(StoreStatus::Cancelled);
        }
        let actor = self.actor(&network).map_err(|code| match code {
            NetCode::InvalidArgument => StoreStatus::Invalid,
            _ => StoreStatus::Cancelled,
        })?;
        let attempt = self.board.next_attempt();
        let (tx, cues) = mpsc::unbounded_channel();
        // First, so that a cancel of whatever began until now covers it.
        actor.gates.latest.fetch_max(attempt, Ordering::SeqCst);
        let _ = actor
            .now
            .send(Now::Attempt(Msg::Begin { attempt, cues: tx }));
        let task = Task {
            rt: self.clone(),
            actor,
            network,
            attempt,
            steps,
            cues,
        };
        let (reply, saved) = oneshot::channel();
        Ok((saved, Box::pin(task.run(draft, reply))))
    }
}

impl Network {
    /// Saves a tailnet and logs in to it. Returns once the network is saved,
    /// or with why it was not. The login goes on by itself: it belongs to the
    /// kernel and ends only when it completes, fails, is cancelled or revoked,
    /// or runs out of time. A caller that leaves changes nothing.
    pub async fn login(&self, steps: Arc<dyn LoginSteps>, draft: LoginDraft) -> StoreResult {
        let Some(rt) = self.runtime() else {
            return StoreStatus::Cancelled.into();
        };
        match rt.begin_attempt(steps, draft) {
            Ok((saved, task)) => {
                rt.track(rt.handle.spawn(task));
                saved.await.unwrap_or_else(|_| StoreStatus::Unknown.into())
            }
            Err(status) => status.into(),
        }
    }

    /// Ends whatever login of `id` began before this call, or dismisses its
    /// failure. Waits for nothing.
    pub fn cancel_login(&self, id: &str) {
        let Some(rt) = self.runtime() else { return };
        let actor = rt.actors.lock().unwrap().get(id).cloned();
        if let Some(actor) = actor {
            let latest = actor.gates.latest.load(Ordering::SeqCst);
            actor.gates.ended.fetch_max(latest, Ordering::SeqCst);
            let _ = actor.now.send(Now::LoginEnd);
        }
    }

    /// The login page of `attempt`, while it waits for the browser. With
    /// `auto` each page is handed out once.
    pub async fn login_url(&self, id: &str, attempt: u64, auto: bool) -> Option<String> {
        let rt = self.runtime()?;
        let actor = rt.actors.lock().unwrap().get(id).cloned()?;
        let (reply, url) = oneshot::channel();
        actor
            .now
            .send(Now::Attempt(Msg::TakeUrl {
                attempt,
                auto,
                reply,
            }))
            .ok()?;
        url.await.ok().flatten()
    }
}
