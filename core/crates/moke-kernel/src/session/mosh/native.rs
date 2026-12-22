// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Datagram client and lease owner. No display operation owns the driver.
use super::{
    Cell, Hooks, HostAnswer, HostRequest, Platform, Session, SshError,
    client::{Client, ClientError, ClientEvent, Launch, Launcher, Reclaim},
};
use crate::{
    executor::Pools,
    identity::{SessionNetworkEpoch, current_route},
    network::{
        Binding, Boxed, Grant, Holder, HolderKind, RelayLease, Review,
        actor::{RelayResult, RelaySession},
        bridge::RelayAuth,
    },
    session::Io,
    udp,
};
use moke_domain::{RouteNetworkConfig, network::codes::NetCode};
use moke_ssh::Pty;
use std::{sync::Arc, time::Duration};
use tokio::sync::{Mutex, mpsc, oneshot, watch};
use zeroize::Zeroizing;

impl Session {
    // The holder cancels bootstrap only when no driver has taken ownership yet.
    fn revoke_driver(&self) -> bool {
        let mut installed = false;
        self.resume.send_modify(|review| {
            review.1 = Some(false);
            if let Some(control) = self.driver.get_or_init(|| None) {
                installed = true;
                control.revoke();
            }
        });
        installed
    }

    fn relay_session(&self) -> RelaySession {
        RelaySession {
            resume: self.resume.subscribe(),
            stop: self.stop.subscribe(),
        }
    }

    fn install_driver(&self, control: &udp::Control) -> bool {
        let review = self.resume.borrow();
        if self.driver.set(Some(control.clone())).is_err() {
            control.revoke();
            return false;
        }
        match review.1 {
            None => control.suspend(),
            Some(false) => control.revoke(),
            _ => {}
        }
        true
    }

    fn deliver_driver<T>(&self, tx: oneshot::Sender<T>, link: T) {
        // Keep the read side through the handoff itself. Revocation owns the
        // write side both before installation and after it.
        let review = self.resume.borrow();
        let stopped = self.stop.borrow();
        if !*stopped && review.1 != Some(false) {
            let _ = tx.send(link);
        }
    }
}

#[cfg(test)]
use std::sync::atomic::Ordering;

struct Route {
    platform: Arc<Platform>,
    background: bool,
    /// The host refused the latest read and already said why on the terminal.
    explained: bool,
}

impl Review for Route {
    fn review(&mut self) -> Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move {
            let p = &self.platform;
            let request = HostRequest::Route {
                jump: false,
                approval: None,
            };
            self.explained = false;
            let answer = p.port.ask(p.root, request).await;
            let (answer, _) = answer.map_err(crate::platform::review_error)?;
            let (target, epoch, lineage) = match answer {
                HostAnswer::Route {
                    target,
                    epoch,
                    lineage,
                } => (target, epoch, lineage),
                HostAnswer::Failure { message, code } => {
                    // Refresh outlives the connection progress reader. Only the
                    // request and the session determine whether it was cancelled.
                    if !self.background {
                        let line = crate::platform::Progress::Failure(message);
                        p.notices.send(line).await.map_err(|_| NetCode::Cancelled)?;
                        self.explained = true;
                    }
                    return Err(code.map_or(NetCode::Internal, |code| NetCode::parse(&code)));
                }
                _ => return Err(NetCode::Internal),
            };
            if !current_route(&p.target, p.epoch, &target, SessionNetworkEpoch(epoch)) {
                return Err(NetCode::RouteChanged);
            }
            let network = target.network.ok_or(NetCode::RouteChanged)?;
            let binding = match network.config {
                RouteNetworkConfig::Proxy {
                    proxy_type,
                    host,
                    port,
                } => {
                    if !proxy_type.eq_ignore_ascii_case("SOCKS5") {
                        return Err(NetCode::ProxyNoUdp);
                    }
                    Binding::Proxy {
                        kind: proxy_type.to_ascii_lowercase(),
                        host,
                        port: port.try_into().map_err(|_| NetCode::InvalidArgument)?,
                    }
                }
                RouteNetworkConfig::Tailscale { control_url } => Binding::Tailnet {
                    control: control_url,
                },
                RouteNetworkConfig::InvalidControl => return Err(NetCode::InvalidArgument),
            };
            Ok(Grant {
                network: network.id,
                revision: network.revision,
                binding,
                epoch,
                lineage,
            })
        })
    }
}

impl Route {
    /// The outcome of one step of opening the link. A refusal the host gave
    /// with a line of its own keeps that line; any other failure goes to the
    /// host for its wording and the way out.
    async fn explain<T>(&self, result: Result<T, NetCode>) -> Result<T, SshError> {
        match result {
            Err(code) if self.explained => Err(SshError::Dial {
                code: code.as_str().into(),
            }),
            result => self.platform.diagnosed(result).await,
        }
    }
}

pub(super) struct Setup {
    session: Session,
    route: Route,
    relay: Option<Arc<RelayLease>>,
    /// Path changes since the relay began to open.
    paths: Option<watch::Receiver<u64>>,
    auth: Option<udp::LocalAuth>,
    #[cfg(test)]
    pub(super) hooks: Arc<Hooks>,
}

impl Setup {
    pub(super) async fn new(platform: Arc<Platform>, _hooks: Arc<Hooks>) -> Result<Self, SshError> {
        let session = platform
            .port
            .session(platform.root)
            .await
            .ok()
            .flatten()
            .ok_or(SshError::Cancelled)?;
        Ok(Self {
            session,
            route: Route {
                platform,
                background: false,
                explained: false,
            },
            relay: None,
            paths: None,
            auth: None,
            #[cfg(test)]
            hooks: _hooks,
        })
    }

    pub(super) fn port(&self) -> Option<u16> {
        self.relay.as_ref().map(|lease| lease.port)
    }

    pub(super) async fn open(
        &mut self,
        cell: &Cell,
        host: &str,
        port: u16,
    ) -> Result<Option<String>, SshError> {
        let net = self.route.platform.port.network.clone();
        let grant = self.route.review().await;
        let mut grant = self.route.explain(grant).await?;
        let literal = if matches!(grant.binding, Binding::Tailnet { .. }) {
            let ip = net.resolve(grant, host, port, &mut self.route).await;
            let ip = self.route.explain(ip).await?;
            let fresh = self.route.review().await;
            grant = self.route.explain(fresh).await?;
            Some(ip)
        } else {
            None
        };
        let session = self.session.clone();
        let holder = Holder {
            root: cell.guard_root,
            kind: HolderKind::Guard,
            revoke: Arc::new(move || {
                if !session.revoke_driver() {
                    session.stop();
                }
            }),
        };
        let target = literal.as_deref().unwrap_or(host);
        // The relay reaches its network now, long before the driver runs.
        self.paths = net.paths();
        *cell.local_relay.lock().unwrap() = super::LocalRelay::Opening;
        let lease = net
            .open_relay(holder, grant, target.to_owned(), &mut self.route)
            .await;
        let lease = Arc::new(self.route.explain(lease).await?);
        *cell.local_relay.lock().unwrap() = super::LocalRelay::Held(lease.clone());
        self.relay = Some(lease);
        Ok(literal)
    }

    pub(super) async fn start(&mut self, port: u16) -> Result<(), SshError> {
        let Some(lease) = &self.relay else {
            return Ok(());
        };
        let auth = udp::LocalAuth::generate().map_err(|_| SshError::Callback)?;
        let started = lease
            .start_local(
                port,
                RelayAuth::new(auth.expose().to_vec()),
                self.session.relay_session(),
                &mut self.route,
            )
            .await;
        self.route.explain(started).await?;
        self.auth = Some(auth);
        Ok(())
    }

    async fn refresh(&mut self, mut requests: mpsc::Receiver<udp::Refresh>, control: udp::Control) {
        let Some(lease) = &self.relay else { return };
        self.route.background = true;
        let mut backend = 1;
        while let Some(mut pending) = requests.recv().await {
            let request = pending.request.id;
            let mut retry = false;
            let usable = loop {
                let attempt = async {
                    if retry {
                        tokio::time::sleep(Duration::from_millis(500)).await;
                    }
                    lease
                        .refresh_local(
                            backend,
                            request,
                            self.session.relay_session(),
                            &mut self.route,
                        )
                        .await
                };
                let result = tokio::select! {
                    biased;
                    _ = pending.cancelled() => return,
                    result = attempt => result,
                };
                match refresh_action(result, backend, self.session.stopped()) {
                    // Both paths retain the original request and backend.
                    RefreshAction::Check | RefreshAction::RetryAdmission => retry = true,
                    RefreshAction::Advance(next) => {
                        backend = next;
                        break true;
                    }
                    RefreshAction::Fail => break false,
                    RefreshAction::Revoke => {
                        control.revoke();
                        return;
                    }
                    RefreshAction::Stop => return,
                }
            };
            pending.finish(usable);
        }
    }
}

enum RefreshAction {
    Check,
    RetryAdmission,
    Advance(u64),
    Fail,
    Revoke,
    Stop,
}

// A refusal at the gate says nothing about a previous submission. A bridge
// error is a final answer for this number, even when its code is BUSY.
fn refresh_action(
    result: Result<RelayResult, NetCode>,
    backend: u64,
    stopped: bool,
) -> RefreshAction {
    use NetCode::*;
    use RefreshAction::*;
    let from_gate = result.is_err();
    match result {
        Ok(RelayResult::Backend(0) | RelayResult::Unknown) => Check,
        Ok(RelayResult::NotSent) => RetryAdmission,
        Ok(RelayResult::Backend(next)) if next > backend => Advance(next),
        Ok(RelayResult::Backend(_)) => Fail,
        Err(code) | Ok(RelayResult::Failed(code)) => match code {
            Busy | Internal if from_gate => RetryAdmission,
            Cancelled if from_gate && stopped => Stop,
            Cancelled | RouteChanged if from_gate => Revoke,
            InvalidArgument => Revoke,
            Busy | Timeout | Cancelled | RouteChanged | NotInitialized | NotStarted
            | AlreadyStarted | Limit | NeedsLogin | NeedsMachineAuth | LoginExpired | NotReady
            | NotInTailnet | NameNotFound | ProxyUnreachable | ProxyAuth | ProxyRefused
            | ProxyTls | ProxyNoUdp | TargetRefused | TargetUnreachable | PeerCapMismatch
            | Internal | ControlChanged => Fail,
        },
    }
}

pub(super) struct Native {
    pub pools: Pools,
}

fn grid(size: Pty) -> moke_mosh::Grid {
    moke_mosh::Grid {
        cols: size.cols as u16,
        rows: size.rows as u16,
    }
}
fn unavailable() -> ClientError {
    ClientError("datagram link unavailable".into())
}

struct Running {
    reader: Mutex<udp::Reader>,
    writer: Mutex<udp::Writer>,
    control: udp::Control,
    #[cfg(test)]
    pub(super) hooks: Arc<Hooks>,
}

impl Drop for Running {
    fn drop(&mut self) {
        self.control.close();
    }
}

impl Client for Running {
    fn presentation(&self) -> Option<udp::Control> {
        Some(self.control.clone())
    }
    fn next(self: Arc<Self>) -> Io<Result<ClientEvent, ClientError>> {
        Box::pin(async move {
            let event = self.reader.lock().await.next().await;
            #[cfg(test)]
            match &event {
                udp::Event::Draining => self.hooks.draining.store(true, Ordering::Release),
                udp::Event::Paint(_) if self.hooks.draining.load(Ordering::Acquire) => {
                    if let Some(gate) = &self.hooks.tail {
                        gate.pass().await;
                    }
                }
                _ => {}
            };
            Ok(ClientEvent::Presentation(event))
        })
    }
    fn send(self: Arc<Self>, bytes: Vec<u8>) -> Io<Result<(), ClientError>> {
        Box::pin(async move {
            self.writer
                .lock()
                .await
                .send(udp::Write::Keys(Zeroizing::new(bytes)))
                .await
                .map_err(|_| unavailable())
        })
    }
    fn resize(self: Arc<Self>, size: Pty) -> Io<Result<(), ClientError>> {
        Box::pin(async move {
            self.writer
                .lock()
                .await
                .send(udp::Write::Resize(grid(size)))
                .await
                .map_err(|_| unavailable())
        })
    }
    fn quit(&self) {
        self.control.close();
    }
}

// If the independent worker unwinds the guard still observes one abnormal exit.
struct Exit(Option<Reclaim>);
impl Drop for Exit {
    fn drop(&mut self) {
        if let Some(reclaim) = &self.0 {
            reclaim.exited(1);
        }
    }
}

impl Launcher for Native {
    fn launch(&self, launch: Launch, reclaim: Reclaim) -> Io<Result<Arc<dyn Client>, ClientError>> {
        let pools = self.pools.clone();
        let (tx, rx) = oneshot::channel();
        // Even cancellation during CPU admission must not strand an open job.
        tokio::spawn(async move {
            let Some(mut setup) = launch.setup else {
                return;
            };
            // A direct link opens its socket below, so only later changes matter to it.
            let mut paths = match setup.relay {
                Some(_) => setup.paths.take(),
                None => setup.route.platform.port.network.paths(),
            };
            let (refresh, requests) = mpsc::channel(1);
            let route = match (&setup.relay, setup.auth.take()) {
                (None, None) => udp::Route::Direct(launch.endpoint),
                (Some(lease), Some(auth)) => udp::Route::Relay {
                    port: lease.port,
                    auth,
                    refresh,
                },
                _ => return,
            };
            let size = grid(launch.size);
            let config = udp::Config {
                route,
                key: launch.key.0,
                layout: moke_vt::replica::Layout {
                    cols: size.cols,
                    rows: size.rows,
                    epoch: 1,
                },
                clock: setup.route.platform.port.clock.clone(),
                budget: setup.route.platform.port.screen_budget.clone(),
            };
            let (driver, client) = match udp::Driver::open(config, &pools).await {
                Ok(opened) => opened,
                Err(error) => {
                    let _ = tx.send(Err(ClientError(format!("{error:?}"))));
                    return;
                }
            };
            let control = client.control;
            if !setup.session.install_driver(&control) {
                return;
            }
            let cancelled = setup.session.stopped()
                || tx.is_closed()
                || setup.session.resume.borrow().1 == Some(false);
            if cancelled {
                control.revoke();
            }
            #[cfg(test)]
            let driver = driver.observed(setup.hooks.trace.clone());
            let link: Arc<dyn Client> = Arc::new(Running {
                reader: Mutex::new(client.reader),
                writer: Mutex::new(client.writer),
                control: control.clone(),
                #[cfg(test)]
                hooks: setup.hooks.clone(),
            });
            reclaim.spawned();
            let mut exit = Exit(Some(reclaim));
            #[cfg(test)]
            let fail = setup.hooks.fail_after_open;
            #[cfg(not(test))]
            let fail = false;
            if !fail && !cancelled {
                setup.session.deliver_driver(tx, Ok(link));
            } else {
                drop(link);
                drop(tx);
            }
            // Every change so far counts as one, before the first datagram.
            if let Some(paths) = &mut paths
                && paths.has_changed().unwrap_or(false)
            {
                paths.borrow_and_update();
                control.path_changed();
            }
            let result = {
                let refresh = setup.refresh(requests, control.clone());
                let drive = driver.run(&pools);
                tokio::pin!(drive, refresh);
                let mut refreshing = true;
                loop {
                    tokio::select! {
                        result=&mut drive=>break result,
                        _=&mut refresh, if refreshing=>refreshing=false,
                        changed=async{paths.as_mut().unwrap().changed().await},if paths.is_some()=>{
                            if changed.is_err() {paths=None} else {control.path_changed()}
                        }
                    }
                }
            };
            drop(setup);
            let reclaim = exit.0.take().unwrap();
            reclaim.exited(if result.is_ok() { 0 } else { 1 });
        });
        // Without an answer the session ended before it could take the link.
        Box::pin(async move { rx.await.unwrap_or_else(|_| Err(ClientError("Stopped".into()))) })
    }
}

#[cfg(test)]
mod tests;
