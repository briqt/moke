// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The mosh link: an SSH bootstrap, a resource guard, an on-demand control
//! connection and a replaceable local client.
mod client;
mod guard;
#[cfg(all(test, unix))]
mod it;
#[cfg_attr(not(test), allow(dead_code))]
mod native;
#[cfg(unix)]
mod pty;
mod remote;
mod slot;
#[cfg(test)]
mod tests;

use super::*;
use crate::platform::{Child, DialApproval, Progress};
use client::{ClientEvent, Launch, Launcher, Lifecycle, Reclaim};
use guard::{Effect, Event, Guard};
use moke_domain::{RouteNetworkConfig, tmux_capability, tmux_machine::TmuxReady, tmux_plan};
use moke_ssh::{ConnectOptions, ExecOutcome, IoKind, SshConnect};
pub use remote::MoshText;
use slot::Slot;
use std::net::SocketAddr;
use std::sync::Mutex;

/// The packaged client: executable, working directory and environment.
pub struct MoshClient {
    pub program: String,
    pub cwd: String,
    pub env: Vec<String>,
}

/// How a mosh terminal starts, besides its seed.
pub struct MoshOptions {
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub suppress_login: bool,
    /// `None` when no client is packaged.
    pub client: Option<MoshClient>,
    pub text: MoshText,
}

const BOOTSTRAP: Duration = Duration::from_secs(10);
/// How long a committed bootstrap is followed in all. A login shell may start
/// the server after the attempt stopped waiting; a server started even later
/// exits on its own once no client came.
const LATE: Duration = Duration::from_secs(60);
/// The background time, from the end of a bootstrap nobody waits for any
/// more, to prove its server and end it: opening both channels and running
/// both scripts on a host whose every command may be slow.
const PROOF: Duration = Duration::from_secs(60);
const RESOLVE: Duration = Duration::from_secs(15);
const IDLE: Duration = Duration::from_secs(45);
const LOGIN_DELAY: Duration = Duration::from_millis(1500);
/// Command channels and forwards one control connection may have opening.
const OPENINGS: usize = 8;

/// Test seams: pauses at decision points and the launched instance.
#[cfg(test)]
#[derive(Default)]
pub(crate) struct Hooks {
    pub(crate) trace: Arc<crate::udp::Trace>,
    pub(crate) draining: std::sync::atomic::AtomicBool,
    pub(crate) tail: Option<Gate>,
    pub(crate) late: Option<watch::Sender<bool>>,
    pub(crate) fail_after_open: bool,
    pub(crate) spawned: std::sync::atomic::AtomicUsize,
    pub(crate) exited: std::sync::atomic::AtomicUsize,
    pub(crate) reclaimed: std::sync::atomic::AtomicUsize,
    pub(crate) before_commit: Option<Gate>,
    pub(crate) after_commit: Option<Gate>,
    /// Runs before the bootstrap command, like a slow login shell.
    pub(crate) prelude: Option<String>,
    pub(crate) instance: std::sync::Mutex<Option<String>>,
    pub(crate) slot: std::sync::Mutex<Option<Arc<Slot<SshSession>>>>,
    /// Bootstrap commits, captures on the bootstrap connection and cleanups.
    pub(crate) commits: std::sync::atomic::AtomicUsize,
    pub(crate) captures: std::sync::atomic::AtomicUsize,
    pub(crate) cleanups: std::sync::atomic::AtomicUsize,
}
#[cfg(test)]
impl Hooks {
    fn count(counter: &std::sync::atomic::AtomicUsize) {
        counter.fetch_add(1, std::sync::atomic::Ordering::AcqRel);
    }
}
#[cfg(test)]
pub(crate) struct Gate {
    pub(crate) reached: watch::Sender<bool>,
    pub(crate) release: watch::Receiver<bool>,
}
#[cfg(test)]
impl Gate {
    async fn pass(&self) {
        self.reached.send_replace(true);
        let mut release = self.release.clone();
        let _ = release.wait_for(|v| *v).await;
    }
}
#[cfg(not(test))]
#[derive(Default)]
pub(crate) struct Hooks;

#[derive(Default)]
enum LocalRelay {
    #[default]
    Unused,
    // The network may already owe a return, even without a delivered lease.
    Opening,
    Held(Arc<crate::network::RelayLease>),
}

/// Shared by the connector, the bootstrap task, the client and the guard task.
struct Cell {
    guard: Mutex<Guard>,
    work: mpsc::UnboundedSender<Effect>,
    relay: Mutex<Option<Child>>,
    local_relay: Mutex<LocalRelay>,
    guard_root: OperationId,
    #[cfg(test)]
    hooks: Arc<Hooks>,
    /// Where the background budget of the bootstrap ends.
    budget: Mutex<Option<tokio::time::Instant>>,
}
impl Cell {
    fn report(&self, event: Event) {
        let effects = self.guard.lock().unwrap().apply(event);
        for effect in effects {
            let _ = self.work.send(effect);
        }
    }
}
impl Lifecycle for Cell {
    fn spawned(&self) {
        #[cfg(test)]
        Hooks::count(&self.hooks.spawned);
    }
    fn exited(&self, status: i32) {
        #[cfg(test)]
        Hooks::count(&self.hooks.exited);
        self.report(Event::Exited(status));
    }
    fn reclaimed(&self) {
        #[cfg(test)]
        Hooks::count(&self.hooks.reclaimed);
        self.report(Event::Reclaimed);
    }
}

/// Reports abandonment unless the attempt produced a ready terminal. It
/// travels inside the connector and its future, so an attempt that is
/// dropped before it ever runs is abandoned too.
struct Attempt(Arc<Cell>, bool);
impl Drop for Attempt {
    fn drop(&mut self) {
        if !self.1 {
            self.0.report(Event::Abandoned);
        }
    }
}

/// Dials the target with one authentication root. Every dial has its own
/// progress, its own approval and its own cancellation.
#[derive(Clone)]
struct Dialer {
    port: Port,
    root: OperationId,
    target: Arc<EffectiveTarget>,
    epoch: u64,
    executor: SshExecutor,
    /// The literal target address a network resolved for this session.
    dial: Arc<Mutex<Option<String>>>,
    /// One dial of this root at a time may show a prompt.
    prompts: Arc<tokio::sync::Mutex<()>>,
}

/// Takes back the prompt of a dial that did not end authenticated, whether it
/// failed or was abandoned, such as a stopped forward's. It keeps the root's
/// turn until the host answered, so that the next dial shows its prompt only
/// after this one is gone.
struct Withdraw {
    platform: Arc<Platform>,
    turn: Option<tokio::sync::OwnedMutexGuard<()>>,
}
impl Withdraw {
    /// The host answered the dial's own end of authentication.
    fn finish(mut self) {
        self.turn.take();
    }
}
impl Drop for Withdraw {
    fn drop(&mut self) {
        let Some(turn) = self.turn.take() else {
            return;
        };
        if !self.platform.approval.shown() {
            return;
        }
        let platform = self.platform.clone();
        self.platform.port.handle.spawn(async move {
            let _turn = turn;
            // The dial's progress went with it, so no stage is reported.
            platform.withdraw().await;
        });
    }
}

impl Dialer {
    async fn connect(&self, keepalive: bool) -> Option<Arc<SshSession>> {
        let turn = self.prompts.clone().lock_owned().await;
        let (notices, mut progress) = mpsc::channel(4);
        let platform = Arc::new(Platform {
            port: self.port.clone(),
            root: self.root,
            target: self.target.clone(),
            epoch: SessionNetworkEpoch(self.epoch),
            notices,
            approval: DialApproval::new(&self.port),
        });
        let withdraw = Withdraw {
            platform: platform.clone(),
            turn: Some(turn),
        };
        let mut dismissed = platform.approval.dismissed();
        let mut address = ssh::address(&self.target.host).ok()?;
        if let Some(dial) = self.dial.lock().unwrap().clone() {
            address.host = dial;
        }
        let jump = self.target.jump.as_ref().map(ssh::address).transpose().ok()?;
        let executor = self.executor.clone();
        let dialing = platform.clone();
        let dial = async move {
            let HostAnswer::Commands { trust_wait, .. } =
                dialing.ask(HostRequest::Prepare).await.ok()?
            else {
                return None;
            };
            let options = ConnectOptions {
                keepalive,
                trust_wait,
            };
            let connect = SshConnect::with_provider(address, jump, options, dialing.clone());
            let route = connect.connect(executor).await.ok()?;
            dialing.ask(dialing.authenticated()).await.ok()?;
            Some(route)
        };
        tokio::pin!(dial);
        let route = loop {
            tokio::select! {
                _ = dismissed.wait_for(|v| *v) => break None,
                route = &mut dial => break route,
                Some(_) = progress.recv() => {}
            }
        };
        // A dial that did not end authenticated leaves its prompt to the guard.
        if route.is_some() {
            withdraw.finish();
        }
        route.map(Arc::new)
    }
}

impl Port {
    /// Admits a mosh terminal and its resource guard `guard` together.
    pub async fn open_mosh(
        &self,
        op: OperationId,
        guard: OperationId,
        executor: SshExecutor,
        seed: Seed,
        mut options: MoshOptions,
    ) -> Result<Admission, Closed> {
        let launcher = options.client.take().and_then(|client| launcher(client, &self.handle));
        self.open_mosh_with(op, guard, executor, seed, options, launcher, Arc::default())
            .await
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) async fn open_mosh_with(
        &self,
        op: OperationId,
        guard: OperationId,
        executor: SshExecutor,
        seed: Seed,
        options: MoshOptions,
        launcher: Option<Arc<dyn Launcher>>,
        hooks: Arc<Hooks>,
    ) -> Result<Admission, Closed> {
        let (work, effects) = mpsc::unbounded_channel();
        let cell = Arc::new(Cell {
            guard: Mutex::default(),
            work,
            relay: Mutex::new(None),
            local_relay: Mutex::default(),
            guard_root: guard,
            #[cfg(test)]
            hooks: hooks.clone(),
            budget: Mutex::new(None),
        });
        let dialer = |root| Dialer {
            port: self.clone(),
            root,
            target: Arc::new(seed.target.clone()),
            epoch: seed.epoch,
            executor: executor.clone(),
            dial: Arc::default(),
            prompts: Arc::default(),
        };
        let session = dialer(op);
        let mut cleanup = dialer(guard);
        cleanup.dial = session.dial.clone();
        let control = session.clone();
        let slot: Arc<Slot<SshSession>> = Slot::new(
            Box::new(move || {
                let control = control.clone();
                Box::pin(async move { control.connect(true).await })
            }),
            OPENINGS,
            IDLE,
            self.handle.clone(),
        );
        #[cfg(test)]
        {
            *hooks.slot.lock().unwrap() = Some(slot.clone());
        }
        let port = self.clone();
        let (owner, room) = (cell.clone(), slot.clone());
        let counted = hooks.clone();
        let companion = Companion {
            op: guard,
            start: Box::new(move || {
                let settling = settle(port.clone(), guard, owner, room, cleanup, effects, counted);
                port.handle.spawn(settling);
            }),
        };
        let attempt = Attempt(cell.clone(), false);
        let start = Start {
            options,
            executor: executor.clone(),
            cell,
            slot,
            launcher,
            dial: session.dial,
            hooks,
        };
        let connector: Connector =
            Box::new(move |opening| Box::pin(start.connect(opening, attempt)));
        self.open_guarded(op, seed, Membership::Control(executor), connector, companion)
            .await
    }
}

#[cfg(unix)]
fn launcher(client: MoshClient, handle: &tokio::runtime::Handle) -> Option<Arc<dyn Launcher>> {
    let program = pty::Program {
        path: client.program,
        cwd: client.cwd,
        env: client.env,
    };
    Some(Arc::new(pty::PtyLauncher::new(program, handle.clone())))
}
#[cfg(not(unix))]
fn launcher(_: MoshClient, _: &tokio::runtime::Handle) -> Option<Arc<dyn Launcher>> {
    None
}

/// The guard task. It runs from admission until every resource is back,
/// independently of the session and of anyone waiting for it.
async fn settle(
    port: Port,
    op: OperationId,
    cell: Arc<Cell>,
    slot: Arc<Slot<SshSession>>,
    dialer: Dialer,
    mut effects: mpsc::UnboundedReceiver<Effect>,
    #[cfg_attr(not(test), allow(unused_variables))] hooks: Arc<Hooks>,
) {
    while let Some(effect) = effects.recv().await {
        match effect {
            Effect::Cleanup(identity) => {
                #[cfg(test)]
                Hooks::count(&hooks.cleanups);
                let script = remote::cleanup_command(&identity);
                // What is left of the bootstrap's budget, if any.
                let by = cell.budget.lock().unwrap().unwrap_or_else(tokio::time::Instant::now);
                // Prefer a connection that is still authenticated; otherwise
                // this guard's own root can still authenticate after the session.
                slot::clean(slot.take(), || dialer.connect(false), script, by).await;
                cell.report(Event::CleanedUp);
            }
            Effect::Settle => break,
        }
    }
    slot.close();
    // The relay request keeps its own slot until the host confirms closing it.
    drop(cell.relay.lock().unwrap().take());
    finish_guard(&port, op, &cell).await;
}

async fn finish_guard(port: &Port, op: OperationId, cell: &Cell) {
    let relay = std::mem::take(&mut *cell.local_relay.lock().unwrap());
    if !matches!(relay, LocalRelay::Unused) {
        if let LocalRelay::Held(lease) = relay {
            drop(lease);
        }
        port.network.seal_holder(op);
        while !port.network.settled(op, Duration::from_secs(30)).await {}
    }
    let _ = port
        .dispatch(move |l, _| l.close(op, Outcome::Succeeded))
        .await;
}

struct Start {
    options: MoshOptions,
    executor: SshExecutor,
    cell: Arc<Cell>,
    slot: Arc<Slot<SshSession>>,
    launcher: Option<Arc<dyn Launcher>>,
    dial: Arc<Mutex<Option<String>>>,
    #[cfg_attr(not(test), allow(dead_code))]
    hooks: Arc<Hooks>,
}

/// What a finished bootstrap hands back to the attempt.
enum Booted {
    Server(remote::Connect),
    Missing,
    Timeout,
    Failed(Option<u32>),
}

/// Keep identity evidence even on failure. Neither stream can serve as
/// diagnostic text: even a partial line may contain session material.
fn finished(status: Option<u32>, stdout: Option<&str>, stderr: Option<&str>) -> (Booted, Option<i32>) {
    let pid = stderr.and_then(remote::parse_pid);
    let result = match status {
        Some(0) => stdout.and_then(remote::parse_connect).map(Booted::Server).unwrap_or(Booted::Failed(None)),
        Some(127) => Booted::Missing,
        _ if stderr.is_some_and(remote::missing) => Booted::Missing,
        _ => Booted::Failed(status),
    };
    (result, pid)
}

/// Follows a committed bootstrap to its end and proves the server it
/// detached. The attempt hears a timeout after `BOOTSTRAP` and the channel
/// stays open up to `LATE`, so a server a slow login shell starts late is
/// still proven on this connection and its guard can end it. `waiting` is
/// left to the caller unless the attempt already heard the timeout.
///
/// `capture` runs the proof by the instant it is given. An attempt that
/// still waits gets it within a command, as before; otherwise the proof has
/// the background budget, whose end comes back for the cleanup to share.
async fn conclude<R, C>(
    run: impl FnOnce(Duration) -> R,
    capture: impl FnOnce(String, tokio::time::Instant) -> C,
    instance: &str,
    waiting: &mut Option<oneshot::Sender<Booted>>,
    #[cfg(test)] late: Option<&watch::Sender<bool>>,
) -> (Booted, Option<remote::Identity>, tokio::time::Instant)
where
    R: Future<Output = Result<Option<(Booted, Option<i32>)>, SshError>>,
    C: Future<Output = Option<String>>,
{
    let run = run(LATE);
    tokio::pin!(run);
    let outcome = tokio::select! {
        biased;
        outcome = &mut run => outcome,
        () = tokio::time::sleep(BOOTSTRAP) => {
            if let Some(reply) = waiting.take() {
                let _ = reply.send(Booted::Timeout);
            }
            #[cfg(test)]
            if let Some(signal) = late {signal.send_replace(true);}
            run.await
        }
    };
    let now = tokio::time::Instant::now();
    let budget = now + PROOF;
    let Ok(Some((result, pid))) = outcome
    else {
        return (Booted::Timeout, None, budget);
    };
    let waited = waiting.as_ref().is_some_and(|reply| !reply.is_closed());
    let by = if waited { now + slot::COMMAND } else { budget };
    // The identity is proven on this connection even when the bootstrap
    // failed; a failure still never starts a client.
    let identity = match pid.and_then(|pid| Some((pid, remote::capture_command(pid, instance)?))) {
        Some((pid, script)) => capture(script, by)
            .await
            .and_then(|out| remote::parse_capture(&out, pid, instance)),
        None => None,
    };
    (result, identity, budget)
}

/// Runs a proof on `route` by `by`, opening its channel included.
async fn prove(route: &SshSession, script: &str, by: tokio::time::Instant) -> Option<String> {
    let channel = tokio::time::timeout_at(by, route.open_exec()).await.ok()?.ok()?;
    let limit = by.saturating_duration_since(tokio::time::Instant::now());
    match channel.run(script, limit, false).await.ok()? {
        ExecOutcome::Closed {
            exit_status: Some(0),
            stdout,
            ..
        } => stdout,
        _ => None,
    }
}

impl Start {
    async fn connect(self, opening: Opening, mut attempt: Attempt) -> Result<Live, Failure> {
        // A mosh link has no host settings to apply.
        let Opening {
            platform,
            size,
            stop,
            settings: _,
        } = opening;
        let text = &self.options.text;
        let failed = |key: &str, line: String| {
            let platform = platform.clone();
            let key = key.to_string();
            let line = text.failure(&line);
            async move {
                let _ = platform.notices.send(Progress::Failure(line)).await;
                Failure {
                    error: SshError::Callback,
                    key,
                    rejected: false,
                }
            }
        };
        let notice = |line: String| {
            let platform = platform.clone();
            async move {
                platform
                    .notices
                    .send(Progress::Notice(line))
                    .await
                    .map_err(|_| Failure::from(SshError::Cancelled))
            }
        };
        let HostAnswer::Commands {
            startup,
            login,
            trust_wait,
        } = platform.ask(HostRequest::Prepare).await?
        else {
            return Err(SshError::Callback.into());
        };
        let Some(launcher) = self.launcher.clone() else {
            return Err(failed("MoshUnavailable", text.unavailable.clone()).await);
        };
        let target = platform.target.clone();
        let mut address = ssh::address(&target.host)?;
        // Through a network without a jump host, datagrams take a relay.
        let mut setup = if launcher.in_process() {
            Some(native::Setup::new(platform.clone(), self.hooks.clone()).await?)
        } else {
            None
        };
        let mut relay = None;
        if let (Some(network), None) = (&target.network, &target.jump) {
            notice(text.via_network.clone()).await?;
            if let Some(setup) = &mut setup {
                if let Some(literal) = setup.open(&self.cell, &address.host, address.port).await? {
                    address.host = literal.clone();
                    *self.dial.lock().unwrap() = Some(literal);
                }
            } else {
                let mut destination = address.host.clone();
                if matches!(network.config, RouteNetworkConfig::Tailscale { .. }) {
                    // The server binds to the address the bootstrap reached, so
                    // the relay and every later connection use the same one.
                    let HostAnswer::Resolved { address: literal } =
                        platform.ask(HostRequest::Resolve).await?
                    else {
                        return Err(SshError::Callback.into());
                    };
                    address.host = literal.clone();
                    destination = literal.clone();
                    *self.dial.lock().unwrap() = Some(literal);
                }
                let (answer, child) = platform
                    .exchange(HostRequest::RelayOpen {
                        target: destination,
                    })
                    .await?;
                let HostAnswer::Relay { resource, port } = answer else {
                    return Err(SshError::Callback.into());
                };
                *self.cell.relay.lock().unwrap() = Some(child);
                relay = Some((resource, port));
            }
        }
        notice(text.bootstrapping.clone()).await?;
        let connect = SshConnect::with_provider(
            address.clone(),
            target.jump.as_ref().map(ssh::address).transpose()?,
            ConnectOptions {
                keepalive: true,
                trust_wait,
            },
            platform.clone(),
        );
        let route = Arc::new(connect.connect(self.executor.clone()).await?);
        platform.ask(platform.authenticated()).await?;
        // The client takes only a numeric address. Directly, it is the one
        // this connection reached, which the server binds to; through a jump
        // host, the target as this device resolves it, before anything runs.
        let datagrams = if let Some((_, port)) = relay {
            SocketAddr::from((std::net::Ipv4Addr::LOCALHOST, port))
        } else if let Some(port) = setup.as_ref().and_then(native::Setup::port) {
            SocketAddr::from((std::net::Ipv4Addr::LOCALHOST, port))
        } else if let Some(peer) = route.direct_peer() {
            peer
        } else {
            resolve(&address.host, address.port).await?
        };
        let override_command = self.options.startup.as_ref().filter(|s| !s.trim().is_empty());
        let original = override_command.cloned().or(startup);
        let mut command = original.clone();
        let mut nonce = None;
        let mut capability = None;
        if let Some(token) = &self.options.observer {
            let probe = ssh::command(&route, &tmux_plan::capability()).await;
            let result = probe
                .as_deref()
                .map(tmux_capability)
                .unwrap_or(TmuxCapability::Failure);
            capability = Some(result);
            if result == TmuxCapability::Supported
                && let Some(wrapper) = tmux_plan::launch(token, original.as_deref())
            {
                command = Some(wrapper);
                nonce = Some(token.clone());
            }
        }
        let mut bytes = [0u8; 16];
        getrandom::getrandom(&mut bytes).map_err(|_| SshError::Callback)?;
        let instance = remote::instance_nonce(bytes);
        let script = remote::server_command(command.as_deref(), &instance).ok_or(SshError::Callback)?;
        #[cfg(test)]
        let script = format!(
            "{}{script}",
            self.hooks.prelude.as_deref().unwrap_or_default()
        );
        let channel = route.open_exec().await?;
        #[cfg(test)]
        {
            *self.hooks.instance.lock().unwrap() = Some(instance.clone());
            if let Some(gate) = &self.hooks.before_commit {
                gate.pass().await;
            }
        }
        // The stop and this decision take the same lock: a stop that already
        // returned keeps the command from ever running.
        let committed = {
            let stopped = stop.borrow();
            if !*stopped {
                self.cell.report(Event::Committed);
                #[cfg(test)]
                Hooks::count(&self.hooks.commits);
            }
            !*stopped
        };
        if !committed {
            return Err(SshError::Cancelled.into());
        }
        // From here the bootstrap task owns the connection, whatever becomes
        // of this attempt.
        let (reply, booted) = oneshot::channel();
        let cell = self.cell.clone();
        let slot = self.slot.clone();
        #[cfg(test)]
        let pause = self.hooks.after_commit.as_ref().map(|g| (g.reached.clone(), g.release.clone()));
        #[cfg(test)]
        let hooks = self.hooks.clone();
        tokio::spawn(async move {
            #[cfg(test)]
            if let Some((reached, mut release)) = pause {
                reached.send_replace(true);
                let _ = release.wait_for(|v| *v).await;
            }
            let mut waiting = Some(reply);
            let on = &route;
            #[cfg(test)]
            let late = hooks.late.clone();
            let (result, identity, budget) = conclude(
                |limit| channel.run_sensitive(&script, limit, finished),
                move |capture, by| async move {
                    #[cfg(test)]
                    Hooks::count(&hooks.captures);
                    prove(on, &capture, by).await
                },
                &instance,
                &mut waiting,
                #[cfg(test)]
                late.as_ref(),
            )
            .await;
            *cell.budget.lock().unwrap() = Some(budget);
            // The connection becomes the first control connection; a late
            // cleanup uses it too.
            slot.put(route);
            cell.report(Event::Witness(identity));
            if let Some(reply) = waiting {
                let _ = reply.send(result);
            }
            cell.report(Event::BootstrapDone);
        });
        let booted = booted.await.map_err(|_| SshError::Cancelled)?;
        let server = match booted {
            Booted::Server(server) => server,
            Booted::Missing => {
                return Err(failed("MoshServerMissing", text.server_missing.clone()).await);
            }
            Booted::Timeout => {
                return Err(failed("MoshTimeout", text.bootstrap_timeout.clone()).await);
            }
            Booted::Failed(status) => {
                return Err(failed("MoshUnparsed", text.unparsed("", status)).await);
            }
        };
        if let Some(setup) = &mut setup {
            setup.start(server.port).await?;
        } else if let Some((resource, _)) = relay {
            platform
                .ask(HostRequest::RelayStart {
                    resource,
                    port: server.port,
                    key: server.key.expose().into(),
                })
                .await?;
        }
        notice(
            text.client_starting
                .replace("{port}", &server.port.to_string()),
        )
        .await?;
        let mut endpoint = datagrams;
        if relay.is_none() && setup.as_ref().and_then(native::Setup::port).is_none() {
            endpoint.set_port(server.port);
        }
        self.cell.report(Event::Launching);
        let launch = Launch {
            endpoint,
            setup,
            key: server.key,
            size: pty(*size.borrow()),
        };
        let client = match launcher
            .launch(launch, Reclaim::new(self.cell.clone()))
            .await
        {
            Ok(client) => client,
            Err(error) => {
                let line = text.connect_failed.replace("{reason}", &error.0);
                return Err(failed("MoshConnectFailed", line).await);
            }
        };
        attempt.1 = true;
        self.cell.report(Event::Ready);
        let suppressed = self.options.suppress_login || self.options.startup.is_some();
        Ok(Live {
            link: Arc::new(Mosh { client }),
            origin: Origin::Rendered,
            login: Login::fixed(login, suppressed, LOGIN_DELAY),
            tmux: Some(TmuxReady {
                nonce,
                capability,
                require_owner: true,
            }),
            lend: Some(Lender::Pool(self.slot.clone())),
            dial: self.dial.lock().unwrap().clone(),
            exit_notice: None,
            extension: None,
        })
    }
}

/// An address as the client's numeric host: a mapped IPv4 address in its
/// own form, a scoped IPv6 address with its zone.
fn numeric(addr: SocketAddr) -> String {
    match addr {
        SocketAddr::V4(v4) => v4.ip().to_string(),
        SocketAddr::V6(v6) => match v6.ip().to_ipv4_mapped() {
            Some(v4) => v4.to_string(),
            None if v6.scope_id() != 0 => format!("{}%{}", v6.ip(), v6.scope_id()),
            None => v6.ip().to_string(),
        },
    }
}

/// An address this device resolves `host` to, as the client takes it. IPv4
/// comes first, as mosh itself prefers by default.
async fn resolve(host: &str, port: u16) -> Result<SocketAddr, SshError> {
    let unknown = SshError::Io {
        kind: IoKind::UnknownHost,
    };
    let lookup = tokio::time::timeout(RESOLVE, tokio::net::lookup_host((host, port)));
    let Ok(Ok(addrs)) = lookup.await else {
        return Err(unknown);
    };
    let addrs: Vec<SocketAddr> = addrs.collect();
    let first = addrs.iter().find(|a| a.is_ipv4()).or(addrs.first());
    first.copied().ok_or(unknown)
}

/// The link the session sees: drawn output, input, sizes and one exit.
struct Mosh {
    client: Arc<dyn client::Client>,
}
impl Link for Mosh {
    fn presentation(&self) -> Option<crate::udp::Control> {
        self.client.presentation()
    }
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            match self.client.clone().next().await {
                Ok(ClientEvent::Presentation(crate::udp::Event::Draining)) => {
                    Ok(Received::Draining)
                }
                Ok(ClientEvent::Presentation(crate::udp::Event::Paint(offer))) => {
                    Ok(Received::Paint(offer))
                }
                Ok(ClientEvent::Presentation(crate::udp::Event::Ended(result))) => result
                    .map(|_| Received::Ended {
                        exit: None,
                        client: Some(0),
                    })
                    .map_err(|_| SshError::Io {
                        kind: IoKind::Other,
                    }),
                Ok(ClientEvent::Output(display)) => Ok(Received::Output(Chunk {
                    display,
                    ..Chunk::default()
                })),
                Ok(ClientEvent::Exited(status)) => Ok(Received::Ended {
                    exit: None,
                    client: Some(status),
                }),
                Err(_) => {
                    self.client.quit();
                    Err(SshError::Io {
                        kind: IoKind::Other,
                    })
                }
            }
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>> {
        Box::pin(async move {
            match item {
                Write::Wire(_) if self.client.presentation().is_some() => {
                    Err(WriteError::Recoverable)
                }
                Write::Data(bytes, _) | Write::Wire(bytes) => {
                    self.client.clone().send(bytes).await.map_err(|_| {
                        WriteError::Fatal(SshError::Io {
                            kind: IoKind::Other,
                        })
                    })
                }
                // A size the client could not apply does not stop input.
                Write::Resize { size, .. } => self
                    .client
                    .clone()
                    .resize(size)
                    .await
                    .map_err(|_| WriteError::Recoverable),
            }
        })
    }
    fn close(&self) {
        self.client.quit();
    }
}
