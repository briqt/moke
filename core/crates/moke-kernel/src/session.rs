// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One ordered terminal owner. Connection, writer and display never wait on a view.
mod borrow;
mod display;
use crate::{
    control::*,
    identity::SessionNetworkEpoch,
    platform::{Platform, SshAnswer, SshRequest},
    port::{Closed, Port},
    rules::*,
};
pub use borrow::Forward;
pub use display::{Display, Input, Snapshot};
use moke_domain::{EffectiveTarget, RouteHost, TmuxCapability, tmux_capability, tmux_plan};
use moke_ssh::{
    ChannelRead, ConnectOptions, ExecOutcome, Pty, ShellChannel, SshConnect, SshError, SshSession,
    Target, runtime::SshExecutor,
};
use moke_vt::{Size, Terminal, engine::Mutation};
use std::sync::atomic::{AtomicU64, Ordering};
use std::{pin::Pin, sync::Arc, time::Duration};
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
pub struct Start {
    pub id: String,
    pub target: EffectiveTarget,
    pub epoch: u64,
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub observe_default: bool,
    pub suppress_login: bool,
    pub text: Text,
    pub size: Size,
    pub cursor: u8,
    pub palette: Option<moke_vt::Palette>,
}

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
type WriteFuture = Pin<Box<dyn Future<Output = Result<(), SshError>> + Send>>;
type Job = Box<dyn FnOnce(&mut Display) + Send>;
#[derive(Clone)]
pub struct Session {
    pub(crate) pane: Arc<AtomicU64>,
    tx: mpsc::Sender<Job>,
    stop: watch::Sender<bool>,
    updates: watch::Receiver<u64>,
    resume: watch::Sender<(u64, Option<bool>)>,
}
impl Session {
    pub async fn cancel_approval(&self) -> Result<(), Closed> {
        self.turn(|d| d.approval_cancelled = true).await
    }
    pub fn begin_resume(&self, epoch: u64) {
        self.resume.send_if_modified(|s| {
            if epoch <= s.0 {
                return false;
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
    pub fn stop(&self) {
        self.stop.send_replace(true);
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
    pub async fn next(&self, after: u64) -> Result<Snapshot, Closed> {
        let mut updates = self.updates.clone();
        updates.wait_for(|v| *v > after).await.map_err(|_| Closed)?;
        self.turn(move |d| d.snapshot(after)).await
    }
}

impl Port {
    pub async fn open_ssh(
        &self,
        op: OperationId,
        executor: SshExecutor,
        spec: Start,
    ) -> Result<Admission, Closed> {
        if spec.id.is_empty() || spec.id.len() > 4096 || executor.handle().id() != self.handle.id()
        {
            return Ok(Admission::Invalid);
        }
        let port = self.clone();
        self.launch(move |l| {
            if let Some(t) = &l.tmux
                && !t.registered(&spec)
            {
                return Admission::Invalid;
            }
            let result = l.open_screen(op);
            if result != Admission::Accepted {
                return result;
            }
            let (tx, rx) = mpsc::channel(64);
            let (stop, cancel) = watch::channel(false);
            let (changed, updates) = watch::channel(0);
            let (resume, review) = watch::channel((0, Some(true)));
            let pane = Arc::new(AtomicU64::new(0));
            l.sessions.insert(
                op,
                Session {
                    pane: pane.clone(),
                    tx,
                    stop,
                    updates,
                    resume,
                },
            );
            if let Some(t) = &mut l.tmux {
                t.attach(
                    op,
                    &spec,
                    l.sessions[&op].clone(),
                    port.clone(),
                    executor.clone(),
                );
            }
            let task = port.handle.spawn(run_screen(
                port.clone(),
                op,
                executor,
                spec,
                Inbox {
                    rx,
                    cancel,
                    review,
                    pane,
                },
                changed,
            ));
            // The supervisor owns the final receipt even if the screen future
            // unwinds before it can notify the application or while serving EOF.
            port.handle.clone().spawn(async move {
                if task.await.is_err() {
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
    executor: SshExecutor,
    spec: Start,
    mut inbox: Inbox,
    changed: watch::Sender<u64>,
) {
    let Ok(mut display) = Display::new(&spec, port.clone(), changed) else {
        let _ = port
            .dispatch(move |l, _| l.close(op, Outcome::EngineFault))
            .await;
        return;
    };
    display.pane = inbox.pane.clone();
    let result = operate(&mut display, &mut inbox, op, &port, executor, &spec).await;
    display.access = None;
    display.insert.take();
    display.queue = Writes::default();
    let outcome = if *inbox.cancel.borrow() {
        display.stage = Stage::Ended;
        Outcome::Cancelled
    } else if result.is_err() {
        display.stage = Stage::EngineFault;
        Outcome::EngineFault
    } else if display.stage == Stage::Ended {
        Outcome::Succeeded
    } else {
        Outcome::Denied
    };
    display.dirty();
    let _ = port.dispatch(move |l, _| l.close(op, outcome)).await;
    // EOF leaves a readable terminal until the application disposes it.
    while !*inbox.cancel.borrow() {
        tokio::select! {
            biased;
            _=inbox.cancel.changed()=>break,
            job=inbox.rx.recv()=>match job{Some(job)=>job(&mut display),None=>break},
        }
    }
}

struct Inbox {
    pane: Arc<AtomicU64>,
    rx: mpsc::Receiver<Job>,
    cancel: watch::Receiver<bool>,
    review: watch::Receiver<(u64, Option<bool>)>,
}
struct Connected {
    route: Arc<SshSession>,
    channel: Arc<ShellChannel>,
    login: Login,
    command: Option<String>,
    nonce: Option<String>,
    capability: Option<TmuxCapability>,
}
impl Drop for Connected {
    fn drop(&mut self) {
        self.channel.close();
        self.route.close();
    }
}

pub(crate) fn address(host: &RouteHost) -> Result<Target, SshError> {
    let e = &host.endpoint;
    if host.telnet || !(1..=65535).contains(&e.port) {
        return Err(SshError::Callback);
    }
    Ok(Target {
        host: e.address.clone(),
        port: e.port as u16,
        user: e.username.clone(),
    })
}

pub(crate) async fn command(route: &SshSession, command: &str) -> Option<String> {
    let channel = route.open_exec().await.ok()?;
    match channel
        .run(command, Duration::from_secs(10), false)
        .await
        .ok()?
    {
        ExecOutcome::Closed {
            exit_status: Some(0),
            stdout,
            ..
        } => stdout,
        _ => None,
    }
}

async fn connect(
    spec: &Start,
    platform: Arc<Platform>,
    executor: SshExecutor,
    size: watch::Receiver<Size>,
) -> Result<Connected, SshError> {
    let SshAnswer::Commands {
        startup,
        login,
        trust_wait,
    } = platform.ask(SshRequest::Prepare).await?
    else {
        return Err(SshError::Callback);
    };
    let attempt = SshConnect::with_provider(
        address(&spec.target.host)?,
        spec.target.jump.as_ref().map(address).transpose()?,
        ConnectOptions {
            keepalive: true,
            trust_wait,
        },
        platform.clone(),
    );
    let route = Arc::new(attempt.connect(executor).await?);
    platform.ask(SshRequest::Authenticated).await?;
    let override_command = spec.startup.as_ref().filter(|s| !s.trim().is_empty());
    let original = override_command.cloned().or(startup);
    let mut launch = original.clone();
    let mut nonce = None;
    let mut capability = None;
    if let Some(token) = spec
        .observer
        .as_ref()
        .filter(|_| spec.observe_default || override_command.is_some())
    {
        let probe = command(&route, &tmux_plan::capability()).await;
        let result = probe
            .as_deref()
            .map(tmux_capability)
            .unwrap_or(TmuxCapability::Failure);
        capability = Some(result);
        if result == TmuxCapability::Supported
            && let Some(wrapper) = tmux_plan::launch(token, original.as_deref())
        {
            launch = Some(wrapper);
            nonce = Some(token.clone());
        }
    }
    let window = pty(*size.borrow());
    let channel = Arc::new(route.open_shell(window, launch.as_deref()).await?);
    Ok(Connected {
        route,
        channel,
        nonce,
        capability,
        login: Login::new(login, spec.suppress_login || spec.startup.is_some()),
        command: original.filter(|_| spec.startup.is_none()),
    })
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
        crate::platform::Progress::Notice(line) => d.local(&line),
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
    executor: SshExecutor,
    spec: &Start,
) -> moke_vt::Result<()> {
    let (notices, mut messages) = mpsc::channel(4);
    let (size, latest) = watch::channel(spec.size);
    let platform = Arc::new(Platform {
        port: port.clone(),
        root: op,
        target: Arc::new(spec.target.clone()),
        epoch: SessionNetworkEpoch(spec.epoch),
        notices,
    });
    let mut opening = Box::pin(connect(spec, platform, executor, latest));
    let mut reason = None;
    let result = loop {
        if d.approval_cancelled {
            break Err(SshError::TailscaleAuth {
                kind: moke_ssh::TailscaleAuthKind::Cancelled,
                detail: String::new(),
            });
        }
        if *inbox.cancel.borrow() {
            return Ok(());
        }
        tokio::select! {
            _=inbox.cancel.changed()=>return Ok(()),
            Some(job)=inbox.rx.recv()=>{job(d);size.send_replace(d.size);},
            Some(line)=messages.recv()=>advance(d,line,&mut reason)?,
            result=&mut opening=>break result,
        }
    };
    drop(opening);
    while let Ok(line) = messages.try_recv() {
        advance(d, line, &mut reason)?;
    }
    if *inbox.cancel.borrow() {
        return Ok(());
    }
    let mut live = match result {
        Ok(live) => live,
        Err(error) => {
            d.stage = d.stage.finish(matches!(
                error,
                SshError::HostKeyRejected | SshError::HostKeyChanged
            ));
            let key = match &error {
                SshError::Io { kind } => format!("{kind:?}"),
                SshError::AuthFailed => "Auth".into(),
                SshError::TailscaleAuth { kind, .. } => format!("{kind:?}"),
                SshError::Protocol { .. } => "Protocol".into(),
                _ => String::new(),
            };
            d.failure = Some(error);
            d.display_code = -1;
            d.local(
                reason
                    .as_ref()
                    .or_else(|| spec.text.errors.get(&key))
                    .unwrap_or(&spec.text.failed),
            )?;
            d.apply(Mutation::Eof)?;
            return Ok(());
        }
    };
    d.nonce = live.nonce.clone();
    d.capability = live.capability;
    d.queue.resize(pty(d.size));
    d.access = Some(borrow::Access {
        route: live.route.clone(),
        scope: moke_domain::TmuxScope {
            connection_id: spec.id.clone(),
            network_epoch: spec.epoch as i64,
            target_stamp: moke_domain::tmux_target_stamp(
                &spec.target.host,
                spec.target.jump.as_ref(),
                spec.target.network.as_ref(),
            ),
        },
        openings: Arc::new(tokio::sync::Semaphore::new(64)),
    });
    d.established = true;
    d.stage = Stage::Ready;
    d.dirty();
    let ready = moke_domain::tmux_machine::TmuxReady {
        nonce: d.nonce.clone(),
        capability: d.capability,
        require_owner: false,
    };
    port.dispatch(move |l, _| {
        l.connected(op);
        if let Some(t) = &mut l.tmux {
            t.lifecycle(op, Some(ready));
        }
    })
    .await
    .map_err(|_| moke_vt::Error::Closed)?;
    let mut writing: Option<WriteFuture> = None;
    let mut broken = false;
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
        if !broken
            && writing.is_none()
            && let Some(item) = d.queue.take(d.context)
        {
            if let Write::Data(_, Source::Attachment(expected)) = item {
                let Some(receipt) = d.insert.take() else {
                    continue;
                };
                if expected.sample != d.pane.load(Ordering::Acquire) {
                    let _ = receipt.send(InputResult::Stale);
                    continue;
                }
                if receipt.send(InputResult::Accepted).is_err() {
                    continue;
                }
            }
            let shell = live.channel.clone();
            writing = Some(Box::pin(async move {
                match item {
                    Write::Resize(size) => shell.resize(size).await,
                    Write::Data(bytes, Source::Submit) if bytes.len() > 1 => {
                        // Keep the final return a separate keystroke without letting
                        // another input or a window change interleave.
                        let (text, enter) = bytes.split_at(bytes.len() - 1);
                        shell.write(text).await?;
                        tokio::time::sleep(Duration::from_millis(40)).await;
                        shell.write(enter).await
                    }
                    Write::Data(bytes, _) => shell.write(&bytes).await,
                }
            }));
        }
        let wait = live
            .login
            .deadline
            .filter(|_| authorized == Some(true))
            .map(|v| v.saturating_sub(d.now()));
        tokio::select! {
            _=inbox.cancel.changed()=>{d.stage=Stage::Closing;break;}
            _=inbox.review.changed()=>{},
            Some(job)=inbox.rx.recv()=>job(d),
            _=async {if let Some(left)=wait {tokio::time::sleep(left).await}else{std::future::pending().await}}=>{},
            result=async{writing.as_mut().unwrap().await}, if writing.is_some()=>{
                writing=None;
                // A peer may close its write window before we read the last data.
                broken=result.is_err();
            }
            read=live.channel.read(32*1024)=>match read {
                Ok(ChannelRead::Data(bytes))=>{
                    live.login.remote(d.now());
                    d.feed(bytes)?;
                    tokio::task::yield_now().await;
                }
                Ok(ChannelRead::Eof{exit_status})=>{d.exit=exit_status;break;}
                Err(error)=>{d.failure=Some(error);d.display_code=1;break;}
            }
        }
    }
    port.dispatch(move |l, _| {
        if let Some(t) = &mut l.tmux {
            t.lifecycle(op, None);
        }
    })
    .await
    .map_err(|_| moke_vt::Error::Closed)?;
    d.access = None;
    drop(writing);
    let command = live.command.take();
    drop(live);
    if d.stage != Stage::Closing {
        d.stage = Stage::Draining;
        if let (Some(command), Some(code)) = (command, d.exit)
            && code != 0
        {
            d.local(
                &spec
                    .text
                    .command_exit
                    .replace("{code}", &code.to_string())
                    .replace("{command}", &command),
            )?;
        }
        if d.display_code == 1 {
            d.local(&spec.text.disconnected)?;
            d.local(&spec.text.interrupted)?;
        } else {
            d.local(&spec.text.normal)?;
        }
        d.apply(Mutation::Eof)?;
    }
    d.stage = Stage::Ended;
    Ok(())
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
        assert!(port.dispatch(|l, _| l.tmux.is_none()).await.unwrap());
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
    fn full_write_queue_keeps_the_latest_size_and_does_not_signal_a_view_gap() {
        let kernel = crate::Kernel::new();
        let mut d = Display::new(&test_start(), kernel.port.clone(), watch::channel(0).0).unwrap();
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
        let Some(Write::Resize(window)) = d.queue.take(context) else {
            panic!("missing size")
        };
        assert_eq!(window, pty(size));
        for _ in 0..8192 {
            assert!(matches!(
                d.queue.take(context),
                Some(Write::Data(_, Source::Reply))
            ));
        }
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
                assert!(port.dispatch(|l, _| l.tmux.is_none()).await.unwrap());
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
                                    port.ssh_answer(id, SshAnswer::Failed).await.unwrap(),
                                    Decision::Rejected
                                );
                                interrupted = true;
                            }
                            _ => {}
                        }
                    }
                    assert!(port.ack(op.instance, batch.sequence).await.unwrap());
                }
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
