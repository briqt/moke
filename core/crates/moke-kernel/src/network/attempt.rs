// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Login attempts the kernel owns. The attempt's state lives in its
//! network's executor, which applies every event in one step: results of the
//! storage steps, the end of the start steps, samples, cancels, revocation
//! and time. A task outside the executor does the I/O the executor cues and
//! reports back; it never judges whether the attempt still counts. Ending an
//! attempt drops its cues, which ends the task wherever it waits, so a
//! cancel waits for neither the task nor a storage flow ahead of it.

use super::actor::{Actor, ActorRef, Now};
use super::bridge::Secret;
use super::{Boxed, Network, Runtime};
use crate::store::{StoreBytes, StoreResult, StoreStatus};
use moke_domain::RouteNetwork;
use moke_domain::network::codes::NetCode;
use moke_domain::network::login::{self, Attempt, LoginUrl, Stage};
use moke_domain::network::machine::{Completion, NodeState, NodeStatus, Prepared};
use std::sync::Arc;
use std::sync::atomic::Ordering;
use tokio::sync::{mpsc, oneshot};

/// Why an attempt failed after its network was saved.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LoginError {
    /// The storage step that prepares the identity failed.
    Store(StoreStatus),
    /// A new key or control server replaces the node, and what still runs
    /// over it has to end first. Trying again later alone does not help.
    InUse,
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
    /// The tailnet a record describes; `None` for any other record, and for
    /// one no node could be started from.
    fn tailnet(&self, entry: &StoreBytes) -> Option<RouteNetwork>;
    fn save(&self, entry: StoreBytes, editing: bool) -> Boxed<'_, StoreResult>;
    /// Advances the network's identity; the result carries what it prepared.
    fn prepare(&self, network: RouteNetwork) -> Boxed<'_, StoreResult>;
}

/// The I/O an attempt's task does next.
pub(crate) enum Cue {
    Prepare,
    /// The start steps, once more whenever a sample calls for the page.
    Start(Prepared),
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
                self.attempt_started(attempt, Err(code.into()), false)
            }
            Msg::TakeUrl {
                attempt,
                auto,
                reply,
            } => {
                let now = self.elapsed();
                let url = self
                    .attempt
                    .as_ref()
                    .and_then(|o| o.a.url(attempt, auto, now));
                // Only a page that reached its caller uses up the automatic
                // opening.
                let given = auto && url.is_some();
                if reply.send(url).is_ok()
                    && given
                    && let Some(owned) = &mut self.attempt
                {
                    owned.a.given();
                }
            }
        }
    }

    pub(super) fn owns_attempt(&self, attempt: u64) -> bool {
        self.attempt
            .as_ref()
            .is_some_and(|o| o.a.attempt() == attempt)
    }

    /// `attempt` waits for its page and may look at its node again.
    pub(super) fn attempt_asks(&self, attempt: u64) -> bool {
        self.m.login_current(attempt)
            && self
                .attempt
                .as_ref()
                .is_some_and(|o| o.a.attempt() == attempt && o.a.samples())
    }

    /// The deadline of `attempt` passed while a resume still samples.
    pub(super) fn attempt_overdue(&self, attempt: u64) -> bool {
        let now = self.elapsed();
        self.attempt
            .as_ref()
            .is_some_and(|o| o.a.attempt() == attempt && o.a.overdue(now))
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
                    let attempt = owned.a.attempt();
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

    /// Facts read at the start of every step: an explicit cancel, which
    /// also dismisses a failure, and a task that is gone.
    pub(super) fn attempt_due(&mut self, ended: u64) {
        if self.attempt.as_ref().is_some_and(|o| {
            o.a.attempt() <= ended || o.cues.as_ref().is_some_and(|c| c.is_closed())
        }) {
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

    /// The node was stopped. An attempt that waits for the browser has
    /// nothing left to log in to.
    pub(super) fn attempt_stranded(&mut self) {
        if self.attempt.as_ref().is_some_and(|o| o.a.samples()) {
            self.attempt_step(Event::Cancel);
        }
    }

    /// The start steps of `attempt` ended in this step. `Ok(None)`: they
    /// never asked for a login page. `acted`: they logged the node out,
    /// stopped it to start it again, or asked for the page.
    pub(super) fn attempt_started(
        &mut self,
        attempt: u64,
        result: Result<Option<LoginUrl>, LoginError>,
        acted: bool,
    ) {
        // Out of time: only what the resume finds decides how it ends.
        if self.attempt_overdue(attempt) {
            return;
        }
        // An attempt that already ended keeps the end it had.
        let Some(stage) = self
            .attempt
            .as_ref()
            .filter(|o| o.a.attempt() == attempt)
            .and_then(|o| o.a.stage())
        else {
            return;
        };
        self.attempt_step(match result {
            Ok(url) => Event::Started(url),
            Err(LoginError::Net(NetCode::Cancelled)) => Event::Cancel,
            // Looking again at a node that started. Whatever refuses it for
            // now leaves the attempt to its next sample; only a record that
            // is gone or differs ends it.
            Err(reason)
                if stage == Stage::Browser
                    && !acted
                    && reason != LoginError::Net(NetCode::RouteChanged) =>
            {
                Event::Started(None)
            }
            Err(reason) => Event::Failed(reason),
        });
    }

    /// A current sample of the node returned. The node goes on trying after
    /// its registration was refused, and may get over it: the refusal shown
    /// for the attempt that started it is then no longer true.
    pub(super) fn attempt_registered(&mut self, status: &NodeStatus, unix: i64) {
        let registered = match status.state {
            NodeState::Running => !status.expired(unix),
            NodeState::NeedsMachineAuth => true,
            _ => false,
        };
        let refused = LoginError::Net(NetCode::RegistrationRefused);
        if registered
            && self.attempt.as_ref().is_some_and(|o| {
                self.keyed_by == Some(o.a.attempt()) && o.a.failure() == Some(&refused)
            })
        {
            self.attempt_step(Event::Cancel);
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

    /// A sample sent for attempt `ticket` returned. When it calls for the
    /// login page the start steps run once more: they look for themselves,
    /// log an expired node out first, and check everything before each step.
    pub(super) fn attempt_sampled(&mut self, ticket: Option<u64>, status: &NodeStatus, unix: i64) {
        let now = self.elapsed();
        if let Some(owned) = self
            .attempt
            .as_mut()
            .filter(|o| Some(o.a.attempt()) == ticket)
            && owned.a.ask(status, unix, now)
            && let Some(prepared) = owned.a.prepared()
        {
            owned.cue(Cue::Start(prepared.clone()));
        }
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
        let mut cue = self.cues.recv().await;
        let mut auth_key = auth_key;
        while let Some(Cue::Start(prepared)) = cue {
            // A key is used once: looking again is no reason to start over.
            let key = std::mem::take(&mut auth_key);
            let begin = self
                .rt
                .login_begin(&self.network, self.attempt, prepared, key);
            tokio::pin!(begin);
            let mut next = None;
            let started = loop {
                tokio::select! {
                    biased;
                    result = &mut begin => break result,
                    cue = self.cues.recv() => match cue {
                        Some(cue) => next = Some(cue),
                        None => return,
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
            cue = match next {
                Some(cue) => Some(cue),
                None => self.cues.recv().await,
            };
        }
    }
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
        if !login::startable("", login::auth_key(draft.auth_key.expose())) {
            return Err(StoreStatus::Invalid);
        }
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
        self.cancel_attempt(id, u64::MAX);
    }

    /// The same for attempt `attempt` and earlier ones: a later one goes on.
    pub fn cancel_attempt(&self, id: &str, attempt: u64) {
        let Some(rt) = self.runtime() else { return };
        let actor = rt.actors.lock().unwrap().get(id).cloned();
        if let Some(actor) = actor {
            let begun = actor.gates.latest.load(Ordering::SeqCst);
            let ended = attempt.min(begun);
            actor.gates.ended.fetch_max(ended, Ordering::SeqCst);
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
