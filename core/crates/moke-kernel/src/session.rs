// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One ordered terminal owner. Connection, writer and display never wait on a view.
mod ask;
mod borrow;
mod display;
#[cfg(test)]
pub(crate) mod fake;
mod link;
mod local;
mod mosh;
mod predict;
mod ssh;
mod status;
mod telnet;
use crate::{
    control::*,
    identity::SessionNetworkEpoch,
    platform::{DialApproval, HostAnswer, HostRequest, Platform},
    port::{Closed, Port},
    rules::*,
    tmux::Lifecycle,
};
pub use display::{Display, Input, Snapshot};
use link::Closer;
pub use link::{
    Chunk, Connector, Failure, Hold, Io, Lend, Lender, Link, Live, Membership, Opening, Origin,
    Received, Setting, Unreached, WriteError,
};
pub use local::{Local, PREVIEW_LIMIT};
use moke_domain::{EffectiveTarget, RouteHost, TmuxCapability};
use moke_ssh::{HostKeys, Pty, SshError, SshSession, runtime::SshExecutor};
use moke_vt::{Size, Terminal, engine::Mutation};
pub use mosh::{MoshOptions, MoshText};
pub use ssh::{SshOptions, Start};
pub(crate) use ssh::{address, command};
pub use status::ProgramStatus;
use std::sync::{Mutex, atomic::Ordering};
use std::{pin::Pin, sync::Arc, time::Duration};
pub use telnet::{TelnetCoding, TelnetOptions};
use tokio::sync::{mpsc, oneshot, watch};

pub struct Text {
    pub connecting: String,
    pub failed: String,
    pub errors: std::collections::HashMap<String, String>,
    pub disconnected: String,
    pub normal: String,
    pub interrupted: String,
    pub command_exit: String,
}
/// What every terminal session needs, independent of its link.
pub struct Seed {
    pub id: String,
    pub target: EffectiveTarget,
    pub epoch: u64,
    pub text: Text,
    pub size: Size,
    pub cursor: u8,
    pub palette: Option<moke_vt::Palette>,
    /// Remote ports forwarded as `localhost:port` once the link is ready.
    pub forwards: Vec<u16>,
}
impl Seed {
    pub(crate) fn scope(&self) -> moke_domain::TmuxScope {
        moke_domain::TmuxScope {
            connection_id: self.id.clone(),
            network_epoch: self.epoch as i64,
            target_stamp: moke_domain::tmux_target_stamp(
                &self.target.host,
                self.target.jump.as_ref(),
                self.target.network.as_ref(),
            ),
        }
    }
}

/// A size stays when no other follows it for this long. That is four refreshes
/// of a screen: the keyboard moves by a row in one or two, and only slows down
/// for the last one.
const STAYS: Duration = Duration::from_millis(66);
/// A size that never stays is reported after this time, as while the user drags
/// a divider.
const AT_LAST: Duration = Duration::from_millis(500);
/// A peer has drawn for a size after this time, if it does so at all.
const ANSWERS: Duration = Duration::from_secs(1);

fn pty(size: Size) -> Pty {
    let cols = u32::from(size.cols);
    let rows = u32::from(size.rows);
    Pty {
        cols,
        rows,
        px: cols * u32::from(size.cell_width),
        py: rows * u32::from(size.cell_height),
    }
}
type Job = Box<dyn FnOnce(&mut Display) + Send>;
/// Why a session has no further snapshot: whichever came first.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Gone {
    /// It was told to stop: by the host, or by the kernel, as when the
    /// network it uses is retired. Nothing broke.
    Stopped,
    /// Its screen broke, or the kernel is gone.
    Closed,
}
/// Settled once: a stop after a fault does not hide it, nor the reverse.
type End = Arc<std::sync::OnceLock<Gone>>;
/// Held as long as the screen works. A screen that could not be made, an
/// error and a panic all drop it, which records the fault.
struct Sound(End);
impl Drop for Sound {
    fn drop(&mut self) {
        let _ = self.0.set(Gone::Closed);
    }
}
/// Set once, when the session is ready.
type Server = Arc<std::sync::OnceLock<HostKeys>>;
#[derive(Clone)]
pub struct Session {
    pane: Arc<Mutex<u64>>,
    server: Server,
    tx: mpsc::Sender<Job>,
    end: End,
    stop: watch::Sender<bool>,
    updates: watch::Receiver<u64>,
    resume: watch::Sender<(u64, Option<bool>)>,
    // Set once under the resume lock. None seals a revoked bootstrap.
    driver: Arc<std::sync::OnceLock<Option<crate::udp::Control>>>,
    settings: watch::Sender<Option<Setting>>,
    pub(crate) forwards: Arc<crate::forward::Registry>,
}
impl Session {
    pub async fn cancel_approval(&self) -> Result<(), Closed> {
        self.turn(|d| d.approval_cancelled = true).await
    }
    pub fn begin_resume(&self, epoch: u64) {
        self.resume.send_if_modified(|s| {
            if epoch <= s.0 || (s.1 == Some(false) && self.driver.get().is_some()) {
                return false;
            }
            if let Some(Some(control)) = self.driver.get() {
                control.suspend();
            }
            *s = (epoch, None);
            true
        });
    }
    pub fn reconcile_resume(&self, epoch: u64, authorized: bool) {
        self.resume.send_if_modified(|s| {
            if s.0 != epoch || s.1.is_some() {
                return false;
            }
            s.1 = Some(authorized);
            if let Some(Some(control)) = self.driver.get() {
                if authorized {
                    control.resume();
                } else {
                    control.revoke();
                }
            }
            true
        });
    }
    pub(crate) fn stopped(&self) -> bool {
        *self.stop.borrow()
    }
    pub(crate) fn approved(&self) -> bool {
        !self.stopped() && self.resume.borrow().1 == Some(true)
    }
    pub(crate) async fn await_review(&self) {
        let mut stop = self.stop.subscribe();
        let mut review = self.resume.subscribe();
        tokio::select! {
            _=stop.wait_for(|v|*v)=>{},
            _=review.wait_for(|v|v.1.is_some())=>{},
        }
    }
    pub(crate) fn publish_pane(&self, sample: u64) {
        *self.pane.lock().unwrap() = sample;
    }
    /// The server this terminal is on, by the key that each hop of its own
    /// connection showed, whatever the host trusts by now. Every further
    /// connection made for it has to reach the same one. `None` before the
    /// terminal is ready and for one without a secure shell connection to
    /// its host. Stays after the end.
    pub(crate) fn server(&self) -> Option<HostKeys> {
        self.server.get().cloned()
    }
    /// [`Self::server`], as soon as the terminal is ready. `None` if it ends
    /// before that, or has none.
    pub async fn server_once_ready(&self) -> Option<HostKeys> {
        let mut updates = self.updates.clone();
        loop {
            updates.borrow_and_update();
            let connecting = |d: &mut Display| !d.established && d.display_code == 0;
            if !self.turn(connecting).await.unwrap_or(false) {
                return self.server();
            }
            if updates.changed().await.is_err() {
                return self.server();
            }
        }
    }
    #[cfg(test)]
    pub(crate) fn pane_sample(&self) -> u64 {
        *self.pane.lock().unwrap()
    }
    pub fn stop(&self) {
        let _ = self.end.set(Gone::Stopped);
        self.stop.send_replace(true);
        if let Some(Some(control)) = self.driver.get() {
            control.close();
        }
        // Forwards lose admission with the session, whoever stops it.
        self.forwards.close();
    }
    /// Resolves once the session is told to stop.
    pub fn stopping(&self) -> impl Future<Output = ()> + Send + 'static {
        let mut stop = self.stop.subscribe();
        async move {
            let _ = stop.wait_for(|v| *v).await;
        }
    }
    /// Inserts `text` at the ordered entry if the context is still
    /// `expected` there and at its dequeue. `claim` decides the insert once
    /// against a withdrawal: whichever changes it first wins.
    pub async fn attach_insert(
        &self,
        text: String,
        expected: Context,
        claim: Arc<AttachClaim>,
    ) -> InputResult {
        let (receipt, result) = oneshot::channel();
        let input = moke_vt::engine::VtInput::Paste { text };
        if self
            .turn(move |d| d.insert_claimed(input, expected, receipt, claim))
            .await
            .is_err()
        {
            return InputResult::Closed;
        }
        result.await.unwrap_or(InputResult::Closed)
    }
    pub async fn turn<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Display) -> T + Send + 'static,
    ) -> Result<T, Closed> {
        if *self.stop.borrow() {
            return Err(Closed);
        }
        let (tx, rx) = oneshot::channel();
        self.tx
            .send(Box::new(move |d| {
                let _ = tx.send(f(d));
            }))
            .await
            .map_err(|_| Closed)?;
        rx.await.map_err(|_| Closed)
    }
    /// Replaces the link setting the host chose last. Accepted while the
    /// session connects and while it is ready; only the latest value counts.
    pub fn configure(&self, setting: Setting) {
        self.settings.send_replace(Some(setting));
    }
    /// The link's private control while the session is ready.
    pub async fn extension(&self) -> Option<Arc<dyn std::any::Any + Send + Sync>> {
        self.turn(|d| d.extension.clone()).await.ok().flatten()
    }
    /// The first snapshot past `after`.
    pub async fn next(&self, after: u64) -> Result<Snapshot, Gone> {
        let mut updates = self.updates.clone();
        let live = updates.wait_for(|v| *v > after).await.is_ok();
        let snapshot = if live {
            self.turn(move |d| d.snapshot(after)).await
        } else {
            Err(Closed)
        };
        // A stop is recorded before anything it ends. Without one this is a
        // fault, though the unwinding screen may not have recorded it yet.
        snapshot.map_err(|Closed| *self.end.get_or_init(|| Gone::Closed))
    }
}

/// One attachment insert, decided once: the ordered entry claims it at its
/// dequeue, its batch may withdraw it before then.
#[derive(Debug, Default)]
pub struct AttachClaim(std::sync::atomic::AtomicU8);
const PENDING: u8 = 0;
const CLAIMED: u8 = 1;
const WITHDRAWN: u8 = 2;
impl AttachClaim {
    pub fn new() -> Arc<Self> {
        Arc::default()
    }
    fn swap(&self, to: u8) -> bool {
        self.0
            .compare_exchange(PENDING, to, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
    }
    fn claim(&self) -> bool {
        self.swap(CLAIMED)
    }
    fn pending(&self) -> bool {
        self.0.load(Ordering::Acquire) == PENDING
    }
    /// Withdraws a pending insert. `false` once claimed: it is written.
    pub fn withdraw(&self) -> bool {
        self.swap(WITHDRAWN)
    }
    pub fn claimed(&self) -> bool {
        self.0.load(Ordering::Acquire) == CLAIMED
    }
}

/// An owner admitted together with a session, started once both are admitted.
pub struct Companion {
    pub op: OperationId,
    pub start: Box<dyn FnOnce() + Send>,
}

impl Port {
    /// Admits one terminal session whose link comes from `connector`.
    pub async fn open_session(
        &self,
        op: OperationId,
        seed: Seed,
        membership: Membership,
        connector: Connector,
    ) -> Result<Admission, Closed> {
        self.admit(op, seed, membership, connector, None).await
    }
    /// Admits a session and its companion in one transition, or neither.
    pub async fn open_guarded(
        &self,
        op: OperationId,
        seed: Seed,
        membership: Membership,
        connector: Connector,
        companion: Companion,
    ) -> Result<Admission, Closed> {
        self.admit(op, seed, membership, connector, Some(companion))
            .await
    }
    async fn admit(
        &self,
        op: OperationId,
        mut seed: Seed,
        membership: Membership,
        connector: Connector,
        companion: Option<Companion>,
    ) -> Result<Admission, Closed> {
        if seed.id.is_empty() || seed.id.len() > 4096 {
            return Ok(Admission::Invalid);
        }
        // A data or control connection runs on the runtime of the kernel that
        // owns this port.
        if let Membership::Data(executor) | Membership::Control(executor) = &membership
            && executor.handle().id() != self.handle.id()
        {
            return Ok(Admission::Invalid);
        }
        let port = self.clone();
        self.launch(move |l| {
            let admitted = l.tmux.run(|t| match &membership {
                Membership::Absent => !t.listed(&seed),
                Membership::Data(_) => t.registered(&seed, false),
                Membership::Control(_) => t.registered(&seed, true),
            });
            if admitted == Some(false) {
                return Admission::Invalid;
            }
            let result = match &companion {
                None => l.open_screen(op),
                Some(c) => l.open_pair(op, c.op),
            };
            if result != Admission::Accepted {
                return result;
            }
            if let Some(c) = companion {
                (c.start)();
            }
            let (tx, rx) = mpsc::channel(64);
            let (stop, cancel) = watch::channel(false);
            let (changed, updates) = watch::channel(0);
            let (resume, review) = watch::channel((0, Some(true)));
            let (settings, configured) = watch::channel(None);
            let pane = Arc::new(Mutex::new(0));
            let server = Server::default();
            let end = End::default();
            // Ready may follow at once, so the automatic forwards are in place first.
            let forwards =
                crate::forward::Registry::new(port.handle.clone(), std::mem::take(&mut seed.forwards));
            l.sessions.insert(
                op,
                Session {
                    pane: pane.clone(),
                    server: server.clone(),
                    tx,
                    end: end.clone(),
                    stop,
                    updates,
                    resume,
                    driver: Arc::default(),
                    settings,
                    forwards: forwards.clone(),
                },
            );
            let joined = match membership {
                Membership::Absent => None,
                Membership::Data(executor) => Some((executor, false)),
                Membership::Control(executor) => Some((executor, true)),
            };
            if let Some((executor, mosh)) = joined {
                let session = l.sessions[&op].clone();
                l.tmux
                    .run(|t| t.attach(op, &seed, session, port.clone(), executor, mosh));
            }
            let task = port.handle.spawn(run_screen(
                port.clone(),
                op,
                seed,
                connector,
                Inbox {
                    rx,
                    end,
                    cancel,
                    review,
                    pane,
                    server,
                    settings: configured,
                    forwards,
                },
                changed,
            ));
            // The supervisor owns the final receipt if there never was a screen,
            // or if its future unwinds before it can notify the application or
            // while serving EOF.
            port.handle.clone().spawn(async move {
                if !matches!(task.await, Ok(Some(()))) {
                    let _ = port
                        .dispatch(move |l, _| l.close(op, Outcome::EngineFault))
                        .await;
                }
            });
            result
        })
        .await
    }
    pub async fn session(&self, op: OperationId) -> Result<Option<Session>, Closed> {
        self.dispatch(move |l, _| l.sessions.get(&op).cloned())
            .await
    }
}

async fn run_screen(
    port: Port,
    op: OperationId,
    seed: Seed,
    connector: Connector,
    mut inbox: Inbox,
    changed: watch::Sender<u64>,
) -> Option<()> {
    let sound = Sound(inbox.end.clone());
    let mut display = Display::new(&seed, port.clone(), changed).ok()?;
    display.sound = Some(sound);
    display.pane = inbox.pane.clone();
    let result = operate(&mut display, &mut inbox, op, &port, &seed, connector).await;
    // After an error the display only shows what it still has.
    let _sound = display.sound.take().filter(|_| result.is_ok());
    display.access = None;
    display.insert.take();
    display.asking.take();
    display.claim.take();
    display.queue = Writes::default();
    let outcome = match inbox.end.get() {
        Some(Gone::Stopped) => {
            display.stage = Stage::Ended;
            Outcome::Cancelled
        }
        Some(Gone::Closed) => {
            display.stage = Stage::EngineFault;
            Outcome::EngineFault
        }
        None if display.stage == Stage::Ended => Outcome::Succeeded,
        None => Outcome::Denied,
    };
    display.dirty();
    let elsewhere = matches!(display.failure, Some(SshError::OtherHostKey));
    let _ = port
        .dispatch(move |l, _| {
            if elsewhere {
                l.tmux.run(|t| t.lifecycle(op, Lifecycle::OtherServer));
            }
            l.close(op, outcome)
        })
        .await;
    // EOF leaves a readable terminal until the application disposes it.
    while !*inbox.cancel.borrow() {
        tokio::select! {
            biased;
            _=inbox.cancel.changed()=>break,
            job=inbox.rx.recv()=>match job{Some(job)=>job(&mut display),None=>break},
        }
    }
    Some(())
}

struct Inbox {
    pane: Arc<Mutex<u64>>,
    server: Server,
    rx: mpsc::Receiver<Job>,
    end: End,
    cancel: watch::Receiver<bool>,
    review: watch::Receiver<(u64, Option<bool>)>,
    settings: watch::Receiver<Option<Setting>>,
    forwards: Arc<crate::forward::Registry>,
}

/// Runs one turn. It reports an error only to its caller, so one that left
/// the terminal unusable has to end the session here.
fn perform(d: &mut Display, job: Job) -> moke_vt::Result<()> {
    job(d);
    if d.sound.is_none() {
        return Err(moke_vt::Error::Native);
    }
    Ok(())
}

fn advance(
    d: &mut Display,
    progress: crate::platform::Progress,
    reason: &mut Option<String>,
) -> moke_vt::Result<()> {
    match progress {
        crate::platform::Progress::Stage(stage) => {
            d.stage = stage;
            d.dirty();
            Ok(())
        }
        // It goes on from the lines about the connection, without a gap.
        crate::platform::Progress::Notice(line) => {
            let clean: String = line.chars().filter(|c| !c.is_control()).collect();
            d.feed(format!("{clean}\r\n").into_bytes())
        }
        crate::platform::Progress::Ask(question) => d.ask(question),
        crate::platform::Progress::Failure(line) => {
            // A localized diagnostic is plain text, never terminal controls.
            let clean: String = line
                .chars()
                .filter(|c| !c.is_control() || matches!(c, '\n' | '\r'))
                .take(4096)
                .collect();
            if !clean.trim().is_empty() {
                *reason = Some(clean);
            }
            Ok(())
        }
    }
}

async fn operate(
    d: &mut Display,
    inbox: &mut Inbox,
    op: OperationId,
    port: &Port,
    seed: &Seed,
    connector: Connector,
) -> moke_vt::Result<()> {
    let Some((closer, live)) = establish(d, inbox, op, port, seed, connector).await? else {
        return Ok(());
    };
    let result = serve(d, inbox, op, port, seed, live).await;
    // Every exit from an established link revokes borrowing and closes it once.
    d.access = None;
    d.extension = None;
    drop(closer);
    if d.stage != Stage::Closing {
        d.stage = Stage::Draining;
    }
    // However the link ended, its driver draws nothing more.
    let left = match d.presentation.take() {
        Some(_) => d.leave_drawn_mode(),
        None => Ok(()),
    };
    let exit_notice = result?;
    left?;
    if d.stage != Stage::Closing {
        if let (Some(command), Some(code)) = (exit_notice, d.exit)
            && code != 0
        {
            d.local(
                &seed
                    .text
                    .command_exit
                    .replace("{code}", &code.to_string())
                    .replace("{command}", &command),
            )?;
        }
        match d.display_code {
            0 => d.local(&seed.text.normal)?,
            // The link came up but the connection failed. Say why, as before it came up.
            ..0 => {
                let line = seed.text.errors.get(&d.failure_key);
                d.local(line.unwrap_or(&seed.text.failed))?;
            }
            _ => {
                d.local(&seed.text.disconnected)?;
                d.local(&seed.text.interrupted)?;
            }
        }
        d.apply(Mutation::Eof)?;
    }
    d.stage = Stage::Ended;
    Ok(())
}

/// Runs the connector. A failure is shown and ends the session; `None` also
/// covers cancellation.
async fn establish(
    d: &mut Display,
    inbox: &mut Inbox,
    op: OperationId,
    port: &Port,
    seed: &Seed,
    connector: Connector,
) -> moke_vt::Result<Option<(Closer, Live)>> {
    let (notices, mut messages) = mpsc::channel(4);
    let (size, latest) = watch::channel(seed.size);
    let platform = Arc::new(Platform {
        port: port.clone(),
        root: op,
        target: Arc::new(seed.target.clone()),
        epoch: SessionNetworkEpoch(seed.epoch),
        notices,
        approval: DialApproval::new(port),
            dial: crate::platform::NetworkDial::session(port, op, op),
        seen: d.seen.clone(),
    });
    let mut opening = connector(Opening {
        platform,
        size: latest,
        settings: inbox.settings.clone(),
        stop: inbox.cancel.clone(),
    });
    let mut reason = None;
    let result = loop {
        if d.approval_cancelled {
            break Err(Failure::from(SshError::TailscaleAuth {
                kind: moke_ssh::TailscaleAuthKind::Cancelled,
                detail: String::new(),
            }));
        }
        if *inbox.cancel.borrow() {
            return Ok(None);
        }
        tokio::select! {
            _=inbox.cancel.changed()=>return Ok(None),
            Some(job)=inbox.rx.recv()=>{perform(d,job)?;size.send_replace(d.size);},
            Some(line)=messages.recv()=>advance(d,line,&mut reason)?,
            result=&mut opening=>break result.map(|live| (Closer(live.link.clone()), live)),
        }
    };
    drop(opening);
    while let Ok(line) = messages.try_recv() {
        advance(d, line, &mut reason)?;
    }
    if *inbox.cancel.borrow() {
        return Ok(None);
    }
    match result {
        Ok(established) => Ok(Some(established)),
        Err(failure) => {
            d.stage = d.stage.finish(failure.rejected);
            d.failure = Some(failure.error);
            d.failure_key = failure.key.clone();
            d.display_code = -1;
            d.local(
                reason
                    .as_ref()
                    .or_else(|| seed.text.errors.get(&failure.key))
                    .unwrap_or(&seed.text.failed),
            )?;
            d.apply(Mutation::Eof)?;
            Ok(None)
        }
    }
}

/// Applies one chunk in order. `false` ends the link, as the peer can no
/// longer be answered.
fn absorb(
    d: &mut Display,
    origin: Origin,
    login: &mut Login,
    chunk: Chunk,
) -> moke_vt::Result<bool> {
    let unanswerable = |d: &mut Display, replies| {
        d.failure = Some(SshError::Protocol {
            reason: format!("{replies} replies exceed their budget"),
        });
        d.display_code = 1;
        Ok(false)
    };
    // Replies keep their order; the size the peer asked for follows them.
    let answered = d.queue.wire(d.stage, chunk.wire) == InputResult::Accepted;
    if answered && chunk.size_due {
        d.queue.resize(pty(d.size), true);
    }
    // Negotiation alone neither reaches the screen nor starts the login timer.
    if !chunk.display.is_empty() {
        if origin != Origin::Rendered {
            login.remote(d.now());
        }
        // Output writes nothing but its replies.
        let refused = d.rejected_writes;
        d.feed(chunk.display)?;
        if answered && d.rejected_writes != refused {
            return unanswerable(d, "terminal");
        }
    }
    // What came along with the question is shown before the session ends.
    if !answered {
        return unanswerable(d, "link");
    }
    Ok(true)
}

/// Ready loop. Returns the exit notice command once the link has ended.
async fn serve(
    d: &mut Display,
    inbox: &mut Inbox,
    op: OperationId,
    port: &Port,
    seed: &Seed,
    mut live: Live,
) -> moke_vt::Result<Option<String>> {
    let ready = live.tmux.take();
    match live.origin {
        Origin::Remote => {}
        Origin::Console => d.apply(Mutation::Console)?,
        // A drawn screen settles into local history instead of an alternate screen.
        Origin::Rendered => d.apply(Mutation::PrimaryOnly(true))?,
    }
    d.presentation = live.link.presentation();
    let mut health = d.presentation.as_ref().map(crate::udp::Control::health);
    d.hear(health.as_mut().map(|rx| *rx.borrow_and_update()));
    if d.presentation.is_some() {
        d.predictor = Some(Default::default());
        d.enter_drawn_mode()?;
    }
    d.nonce = ready.as_ref().and_then(|r| r.nonce.clone());
    d.capability = ready.as_ref().and_then(|r| r.capability);
    d.ready = ready.clone();
    let dial = live.dial.take();
    if let Some(server) = live.server.take() {
        let _ = inbox.server.set(server);
    }
    d.queue.resize(pty(d.size), false);
    d.access = live.lend.take().map(|lender| {
        let openings = Arc::new(tokio::sync::Semaphore::new(64));
        borrow::Access {
            _grant: inbox.forwards.grant(&lender, openings),
            lender,
            openings: Arc::new(tokio::sync::Semaphore::new(borrow::OPENINGS)),
            scope: seed.scope(),
            system: live.system,
        }
    });
    d.extension = live.extension.take();
    d.established = true;
    d.stage = Stage::Ready;
    d.dirty();
    live.login.ready(d.now());
    port.dispatch(move |l, _| {
        l.connected(op);
        if let Some(ready) = ready {
            l.tmux
                .run(|t| t.lifecycle(op, Lifecycle::Ready(ready, dial)));
        }
    })
    .await
    .map_err(|_| moke_vt::Error::Closed)?;
    let mut writing: Option<Io<Result<(), WriteError>>> = None;
    let mut reading: Option<Io<Result<Received, SshError>>> = None;
    let mut draining = false;
    let mut broken = false;
    let mut initial_size = true;
    let mut next_resize = Duration::ZERO;
    let mut unsettled = None;
    let mut told = Duration::ZERO;
    let mut unanswered = false;
    loop {
        if *inbox.cancel.borrow() {
            d.stage = Stage::Closing;
            break;
        }
        let authorized = inbox.review.borrow_and_update().1;
        if authorized == Some(false) {
            live.login = Login::default();
        }
        if authorized == Some(true)
            && let Some(bytes) = live.login.due(d.now())
        {
            d.generated(bytes, Source::Login);
        }
        d.expire_predictions();
        if d.status.settle(d.context.visible, d.now()) {
            d.dirty();
        }
        if std::mem::take(&mut d.unsettled) {
            let since = *unsettled.get_or_insert(d.now());
            next_resize = (d.now() + STAYS).min(since + AT_LAST);
            unanswered = false;
        }
        // Leave the marker in place so adjacent changes replace it without moving
        // the deadline. Input, replies and forced reports end the wait immediately.
        let writable = !broken && writing.is_none();
        if writable {
            d.queue.discard_stale_attachments(d.context);
        }
        let defer = writable && d.queue.can_defer_resize() && d.now() < next_resize;
        // Reports of focus come last, once all else is written: what was read
        // meanwhile may say that nobody asks any more.
        let next = (writable && !defer)
            .then(|| d.queue.take(d.context).or_else(|| d.report_focus()))
            .flatten();
        if let Some(item) = next {
            if let Write::Resize { forced, .. } = item {
                let now = d.now();
                d.terminal().told(now < told + ANSWERS);
                told = now;
                unsettled = None;
                // Neither the ready size nor negotiation consumes the first change.
                if !initial_size && !forced {
                    next_resize = d.now() + live.link.resize_interval();
                    unanswered = d.terminal().covered();
                }
                initial_size = false;
            }
            if let Write::Data(_, Source::Attachment(expected)) = item {
                let Some(receipt) = d.insert.take() else {
                    continue;
                };
                let claim = d.claim.take();
                #[cfg(test)]
                if let Some((entered, resume)) = d.before_claim.take() {
                    let _ = entered.send(());
                    let _ = tokio::time::timeout(Duration::from_secs(10), resume).await;
                }
                // Keep both guards through the claim. Neither publish_pane
                // nor stop's send_replace can change the sample or stop flag
                // until the writer has competed with withdrawal.
                let accepted = {
                    let pane = d.pane.lock().unwrap();
                    let stopped = inbox.cancel.borrow();
                    !*stopped && expected.sample == *pane && claim.as_ref().is_none_or(|c| c.claim())
                };
                if !accepted {
                    let _ = receipt.send(InputResult::Stale);
                    continue;
                }
                if receipt.send(InputResult::Accepted).is_err() && claim.is_none() {
                    continue;
                }
            }
            if let Write::Data(bytes, source) = &item {
                d.hand_over(bytes, *source);
            }
            let link = live.link.clone();
            writing = Some(match item {
                Write::Data(mut text, Source::Submit) if text.len() > 1 => Box::pin(async move {
                    // Keep the final return a separate keystroke without letting
                    // another input or a window change interleave.
                    let enter = text.split_off(text.len() - 1);
                    link.clone()
                        .write(Write::Data(text, Source::Submit))
                        .await?;
                    tokio::time::sleep(Duration::from_millis(40)).await;
                    link.write(Write::Data(enter, Source::Submit)).await
                }),
                item => link.write(item),
            });
        }
        let wait = live
            .login
            .deadline
            .filter(|_| authorized == Some(true))
            .into_iter()
            .chain(defer.then_some(next_resize))
            .chain(d.prediction_due())
            .chain(d.status.deadline())
            // Unless it waits for the link or for a size, which end by themselves.
            .chain(d.focus.deadline().filter(|_| !broken && !defer && writing.is_none()))
            .min()
            .map(|v| v.saturating_sub(d.now()));
        let read = reading.get_or_insert_with(|| live.link.clone().read());
        tokio::select! {
            _=inbox.cancel.changed()=>{d.stage=Stage::Closing;break;}
            _=inbox.review.changed()=>{},
            result = async { health.as_mut().unwrap().changed().await }, if health.is_some() => {
                if result.is_err() {
                    health = None;
                }
                d.hear(health.as_mut().map(|rx| *rx.borrow_and_update()));
                d.dirty();
            }
            Some(job)=inbox.rx.recv()=>perform(d,job)?,
            _=async {if let Some(left)=wait {tokio::time::sleep(left).await}else{std::future::pending().await}}=>{},
            result=async{writing.as_mut().unwrap().await}, if writing.is_some()=>{
                writing=None;
                match result {
                    Ok(()) => d.check_taken(),
                    // A peer may close its write window before we read the last data.
                    Err(WriteError::Fatal(_)) => broken=true,
                    Err(WriteError::Recoverable) => {}
                }
            }
            result=read=>{
                reading=None;
                match result {
                    Ok(Received::Draining) => {
                        if !draining {
                            draining = true;
                            health = None;
                            d.mosh = None;
                            broken = true;
                            writing = None;
                            live.login = Login::default();
                            d.stage = Stage::Draining;
                            d.queue = Writes::default();
                            d.stop_predicting();
                            d.claim.take();
                            if let Some(insert) = d.insert.take() {
                                let _ = insert.send(InputResult::Closed);
                            }
                            d.ready = None;
                            d.access = None;
                            d.extension = None;
                            inbox.forwards.close();
                            d.dirty();
                            end_observation(port, op).await?;
                        }
                    }
                    Ok(Received::Paint(offer)) => d.paint(offer)?,
                    Ok(Received::Output(chunk))=>{
                        // The peer has come to the last size, so the next one
                        // does not wait in line there. Negotiation says nothing
                        // of that.
                        if !chunk.display.is_empty() && std::mem::take(&mut unanswered) {
                            next_resize = d.now();
                        }
                        if !absorb(d,live.origin,&mut live.login,chunk)? {break;}
                        tokio::task::yield_now().await;
                    }
                    Ok(Received::Ended{exit})=>{
                        d.exit=exit;
                        break;
                    }
                    Ok(Received::Unanswered) => {
                        // Nothing remote was ever shown: a failed connection
                        // rather than an ended one, with a line of its own.
                        d.failure = Some(SshError::Io {
                            kind: moke_ssh::IoKind::Timeout,
                        });
                        d.failure_key = "Unanswered".into();
                        d.display_code = -1;
                        break;
                    }
                    Err(error)=>{d.failure=Some(error);d.display_code=1;break;}
                }
            }
        }
    }
    if !draining {
        end_observation(port, op).await?;
    }
    Ok(live.exit_notice.take())
}

async fn end_observation(port: &Port, op: OperationId) -> moke_vt::Result<()> {
    port.dispatch(move |l, _| {
        l.tmux.run(|t| t.lifecycle(op, Lifecycle::Ended));
    })
    .await
    .map_err(|_| moke_vt::Error::Closed)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn test_start() -> Start {
        use moke_domain::{RouteAuth, RouteEndpoint};
        Start {
            id: "test".into(),
            epoch: 0,
            observer: None,
            startup: None,
            target: EffectiveTarget {
                host: RouteHost {
                    id: "s".into(),
                    telnet: false,
                    use_mosh: false,
                    auth: RouteAuth::Password,
                    network_id: String::new(),
                    jump_id: String::new(),
                    endpoint: RouteEndpoint {
                        address: String::new(),
                        port: 22,
                        username: String::new(),
                    },
                },
                jump: None,
                network: None,
            },
            suppress_login: true,
            observe_default: false,
            cursor: 0,
            palette: None,
            server: None,
            forwards: Vec::new(),
            size: Size {
                cols: 80,
                rows: 24,
                cell_width: 8,
                cell_height: 16,
            },
            text: Text {
                connecting: String::new(),
                failed: String::new(),
                errors: Default::default(),
                disconnected: String::new(),
                normal: String::new(),
                interrupted: String::new(),
                command_exit: String::new(),
            },
        }
    }

    #[tokio::test(start_paused = true)]
    async fn registration_precedes_open_and_resume_checks_the_latest_generation() {
        let handle = tokio::runtime::Handle::current();
        let port = Port::start(
            &handle,
            1,
            Arc::new(crate::port::SystemClock(tokio::time::Instant::now())),
        );
        let executor = SshExecutor::new(handle);
        let op = OperationId {
            instance: 1,
            serial: 1,
        };
        assert!(port.dispatch(|l, _| !l.tmux.started()).await.unwrap());
        port.tmux_start().await.unwrap();
        // Even if the start producer wins, it cannot emit an unregistered Ready.
        assert_eq!(
            port.open_ssh(op, executor.clone(), test_start())
                .await
                .unwrap(),
            Admission::Invalid
        );
        let spec = test_start();
        let scope = moke_domain::TmuxScope {
            connection_id: spec.id.clone(),
            network_epoch: 0,
            target_stamp: moke_domain::tmux_target_stamp(&spec.target.host, None, None),
        };
        let reg = moke_domain::tmux_machine::TmuxRegistration {
            scope,
            host_id: "s".into(),
            network_id: None,
            intent: moke_domain::TmuxIntent::None,
            ready: None,
            ticket: 0,
            persistent: false,
            uses_mosh: false,
            ssh_fallback: false,
        };
        assert!(
            port.tmux_fact(moke_domain::tmux_machine::TmuxInput::Register { connection: reg })
                .await
                .unwrap()
                .accepted
        );
        assert_eq!(
            port.open_ssh(op, executor, spec).await.unwrap(),
            Admission::Accepted
        );
        let session = port.session(op).await.unwrap().unwrap();
        session.begin_resume(2);
        session.reconcile_resume(1, true);
        assert!(!session.approved());
        session.reconcile_resume(2, true);
        session.await_review().await;
        assert!(session.approved());
        session.begin_resume(3);
        session.stop();
        session.await_review().await;
        assert!(!session.approved());
    }

    #[test]
    fn what_happens_while_connecting_goes_right_below_the_first_lines() {
        let kernel = crate::Kernel::new();
        let mut seed = test_start().split().0;
        seed.text.connecting = "to the host\r\nthrough a network".into();
        let mut d = Display::new(&seed, kernel.port.clone(), watch::channel(0).0).unwrap();
        for line in ["key \x1b[2Jtrusted", "port 60001"] {
            let notice = crate::platform::Progress::Notice(line.into());
            advance(&mut d, notice, &mut None).unwrap();
        }
        assert_eq!(
            d.terminal().transcript_text().unwrap().trim_end(),
            "\nto the host\nthrough a network\nkey [2Jtrusted\nport 60001"
        );
    }

    #[test]
    fn full_write_queue_keeps_the_latest_size_and_does_not_signal_a_view_gap() {
        let kernel = crate::Kernel::new();
        let mut d = Display::new(
            &test_start().split().0,
            kernel.port.clone(),
            watch::channel(0).0,
        )
        .unwrap();
        d.stage = Stage::Ready;
        let context = Context::default();
        for _ in 0..8192 {
            d.generated(vec![1], Source::Reply);
        }
        assert_eq!(d.rejected_writes, 0);
        d.generated(vec![2], Source::Reply);
        d.generated(vec![3], Source::Login);
        assert_eq!(d.rejected_writes, 2);
        assert!(!d.snapshot(0).gap);
        // A chunk without replies still reaches the screen and queues the
        // size the peer asked for. A real reply is still refused.
        let chunk = Chunk {
            display: b"shown".to_vec(),
            size_due: true,
            ..Chunk::default()
        };
        assert!(absorb(&mut d, Origin::Remote, &mut Login::default(), chunk).unwrap());
        assert_eq!((d.queue.pending(), d.failure.clone()), (8193, None));
        assert!(d.terminal.transcript_text().unwrap().contains("shown"));
        assert_eq!(d.queue.wire(d.stage, vec![4]), InputResult::Busy);
        let mut size = d.size;
        for cols in [100, 120] {
            size.cols = cols;
            d.control(Mutation::Resize { size, anchor: None }).unwrap();
            assert_eq!(d.size, size);
            assert_eq!(
                d.terminal
                    .read_rows(d.terminal.version(), 0, 1)
                    .unwrap()
                    .size
                    .cols,
                cols
            );
        }
        // The size waits behind the queued replies instead of being refused.
        for _ in 0..8192 {
            assert!(matches!(
                d.queue.take(context),
                Some(Write::Data(_, Source::Reply))
            ));
        }
        assert_eq!(
            d.queue.take(context),
            Some(Write::Resize {
                size: pty(size),
                forced: true
            })
        );
        assert!(d.queue.take(context).is_none());
        assert_eq!(
            d.input(Input::Bytes(vec![1]), Source::User),
            InputResult::Accepted
        );
    }

    #[test]
    fn panic_after_ready_closes_the_root_and_allows_disposal() {
        let kernel = crate::Kernel::new();
        let port = &kernel.port;
        let op = OperationId {
            instance: port.instance(),
            serial: 1,
        };
        let spec = test_start();
        kernel.handle().block_on(async {
            tokio::time::timeout(Duration::from_secs(5), async {
                assert_eq!(
                    port.open_ssh(op, kernel.ssh.clone(), spec).await.unwrap(),
                    Admission::Accepted
                );
                let session = port.session(op).await.unwrap().unwrap();
                // Hold the actual handshake at Prepare. Exercise the late-fault
                // case by delivering the ready receipt before injecting a panic.
                let request = port.next_control().await.unwrap();
                let Notice::Request { id, .. } = request.items[0] else {
                    panic!()
                };
                assert!(port.ack(op.instance, request.sequence).await.unwrap());
                port.dispatch(move |l, _| l.connected(op)).await.unwrap();
                assert!(port.dispatch(|l, _| !l.tmux.started()).await.unwrap());
                let ready = port.next_control().await.unwrap();
                assert!(port.ack(op.instance, ready.sequence).await.unwrap());
                assert!(
                    session
                        .turn::<()>(|_| panic!("injected failure"))
                        .await
                        .is_err()
                );
                let mut ended = false;
                let mut interrupted = false;
                while !ended || !interrupted {
                    let batch = port.next_control().await.unwrap();
                    for item in batch.items {
                        match item {
                            Notice::Terminal { op: root, outcome } if root == op => {
                                assert!(!ended);
                                assert_eq!(outcome, Outcome::EngineFault);
                                ended = true;
                            }
                            Notice::Interrupt { id: child } if child == id => {
                                assert_eq!(
                                    port.host_answer(id, HostAnswer::Failed).await.unwrap(),
                                    Decision::Rejected
                                );
                                interrupted = true;
                            }
                            _ => {}
                        }
                    }
                    assert!(port.ack(op.instance, batch.sequence).await.unwrap());
                }
                // Its reader hears of the fault even if a stop came since.
                session.stop();
                assert_eq!(session.next(0).await.err(), Some(Gone::Closed));
                assert!(port.dispose(op).await.unwrap());
                assert!(port.session(op).await.unwrap().is_none());
            })
            .await
            .unwrap();
        });
    }

    #[test]
    fn pty_dimensions_cover_the_whole_pane() {
        let pane = pty(Size {
            cols: 60,
            rows: 47,
            cell_width: 18,
            cell_height: 40,
        });
        assert_eq!(
            (pane.cols, pane.rows, pane.px, pane.py),
            (60, 47, 1080, 1880)
        );
    }
    #[test]
    fn appearance_and_feed_replay_in_ingress_order() {
        fn replay(reset_first: bool) -> u16 {
            let size = Size {
                cols: 12,
                rows: 4,
                cell_width: 8,
                cell_height: 16,
            };
            let mut terminal = Terminal::new(size, 2000).unwrap();
            let mut apply = |m| terminal.apply_mutation("s".into(), m).unwrap();
            let feed = Mutation::Feed {
                bytes: b"ordered\x1b[?1000h".to_vec(),
                visible: false,
                visibility_epoch: 1,
            };
            if reset_first {
                apply(Mutation::Reset);
            }
            apply(Mutation::Palette(Box::new([[42; 3]; 259])));
            apply(feed);
            let mut state = apply(Mutation::CursorStyle(2));
            if !reset_first {
                state = apply(Mutation::Reset);
            }
            assert!(terminal.transcript_text().unwrap().contains("ordered"));
            state.mouse_mode
        }
        assert_eq!(replay(true), 1000);
        assert_eq!(replay(false), 0);
    }
}
