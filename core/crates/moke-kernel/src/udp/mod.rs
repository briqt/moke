// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A single datagram owner. The ordered client, the display consumer and
//! the resource owner have separate completion and cancellation signals.

mod controls;
mod cpu;
mod path;
mod relay;

pub use controls::{Client, Control, Event, Offer, Reader, Refresh, Target, Write, Writer};
pub use moke_mosh::Status as MoshStatus;
pub use path::Request;
pub use relay::LocalAuth;

/// Latest observation only. A path change or wake is not a server reply.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MoshHealth {
    pub status: MoshStatus,
    pub age_seconds: u64,
    pub path: u64,
    pub resumes: u64,
    /// Why datagrams have not been leaving this device for a while.
    pub send_failure: Option<MoshSendFailure>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MoshSendFailure {
    /// This device has no network to send over.
    NoNetwork,
    /// The network is there, but does not reach the server.
    HostUnreachable,
}

/// Moving between networks, or turning one off and on again, fails for a
/// moment. Only a failure that lasts longer, in milliseconds, is worth telling.
const TELL_FAILURE: u64 = 2500;

/// Pause after a failed read, in milliseconds. The socket may stay readable.
const READ_AGAIN: u64 = 250;

use crate::{
    clock::Clock,
    executor::{Owner, Pools},
};
use controls::{Entry, Facts, Flight, Ports};
use cpu::{Job, Output, Task};
use moke_domain::local_relay;
use moke_mosh::{
    Assembly, Change, Error, Grid, Input, Peer, Pending, Phase, Receipt, SendResult, Time,
    Transport, Visibility,
};
use moke_vt::replica::{Budget, Layout, Surface};
use path::{INTERVAL, Sockets};
use std::{collections::VecDeque, future::pending, io, net::SocketAddr, sync::Arc, time::Duration};
use tokio::sync::{mpsc, oneshot};
use zeroize::Zeroizing;

fn sample(clock: &dyn Clock) -> Time {
    let t = clock.sample();
    Time {
        elapsed: t.elapsed.as_millis() as u64,
        runnable: t.runnable.as_millis() as u64,
    }
}

/// Where the datagrams go.
pub enum Route {
    /// Straight to the server. The driver changes local ports itself.
    Direct(SocketAddr),
    /// Through the local relay of a lease listening on loopback `port`.
    /// Each datagram is wrapped for it under `auth`, from the sending
    /// socket's own port; replies arrive unwrapped. The relay's network
    /// side is refreshed by the lease owner on requests sent to `refresh`.
    Relay {
        port: u16,
        auth: LocalAuth,
        refresh: mpsc::Sender<Refresh>,
    },
}

pub struct Config {
    pub route: Route,
    pub key: Zeroizing<Vec<u8>>,
    pub layout: Layout,
    pub clock: Arc<dyn Clock>,
    pub budget: Budget,
}

struct Batch {
    packets: VecDeque<Vec<u8>>,
    until: u64,
}

struct Backend {
    requests: mpsc::Sender<Refresh>,
    schedule: path::Refresh,
    blocked: bool,
    pending: Option<(Request, oneshot::Receiver<bool>)>,
    completed: Option<(Request, Result<bool, Error>)>,
}

struct Display {
    surface: Option<Surface>,
    receipt: Option<Flight>,
    dirty: bool,
    final_sent: bool,
    retry: Option<(u64, u64)>,
}

#[cfg(test)]
#[derive(Default)]
pub(crate) struct Trace {
    pub sent: std::sync::atomic::AtomicUsize,
    pub received: std::sync::atomic::AtomicUsize,
    pub group: std::sync::Mutex<Option<(u64, Vec<u64>)>>,
    pub send: Refusal,
    pub receive: Refusal,
    pub bind: Refusal,
    /// The steps that came to their end in each turn of the driver.
    pub steps: std::sync::Mutex<Vec<Vec<&'static str>>>,
}

/// While set, a socket call fails like this instead of happening.
#[cfg(test)]
#[derive(Default)]
pub(crate) struct Refusal {
    pub kind: std::sync::Mutex<Option<io::ErrorKind>>,
    pub count: std::sync::atomic::AtomicUsize,
}

#[cfg(test)]
impl Refusal {
    fn next(&self) -> Option<io::Error> {
        let kind = (*self.kind.lock().unwrap())?;
        self.count
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        Some(kind.into())
    }
}

pub struct Driver {
    #[cfg(test)]
    trace: Option<Arc<Trace>>,
    ports: Ports,
    clock: Arc<dyn Clock>,
    peer: Peer,
    sockets: Option<Sockets>,
    backend: Option<Backend>,
    /// The relay lease's key, when datagrams go through a local relay.
    seal: Option<LocalAuth>,
    view: Display,
    write: Option<Entry>,
    batch: Option<Batch>,
    /// Why the latest send failed, and since when sends have.
    failing: Option<(MoshSendFailure, u64)>,
    /// Nothing is read before these times: from the current port, from the old.
    deaf: [u64; 2],
    assembly: Option<(Assembly, u64)>,
    path: u64,
    resume: u64,
    layout: Layout,
    closing: bool,
    owner: Owner,
}

impl Driver {
    #[cfg(test)]
    pub(crate) fn observed(mut self, trace: Arc<Trace>) -> Self {
        self.sockets.as_mut().unwrap().trace = Some(trace.clone());
        self.trace = Some(trace);
        self
    }
    pub async fn open(config: Config, pools: &Pools) -> Result<(Self, Client), Error> {
        let owner = Owner::default();
        let permit = tokio::time::timeout(Duration::from_secs(10), cpu::acquire(pools, &owner))
            .await
            .map_err(|_| Error::Limit)??;
        let Output::Open(result) = cpu::start(permit, &owner, Job::Open(config.budget))?.await?
        else {
            unreachable!()
        };
        let surface = result.map_err(|_| Error::Limit)?;
        let now = sample(&*config.clock);
        let transport = Transport::new(config.key, now)?;
        let layout = config.layout;
        let peer = Peer::new(
            transport,
            Grid {
                cols: layout.cols,
                rows: layout.rows,
            },
            now,
        )?;
        let (sockets, seal, refresh) = match config.route {
            Route::Direct(target) => (Sockets::new(target, now.elapsed), None, None),
            Route::Relay {
                port,
                auth,
                refresh,
            } => (Sockets::relay(port, now.elapsed), Some(auth), Some(refresh)),
        };
        let sockets = sockets.map_err(|_| Error::Closed)?;
        let (ports, client) = Ports::new(layout);
        Ok((
            Self {
                ports,
                #[cfg(test)]
                trace: None,
                clock: config.clock,
                peer,
                sockets: Some(sockets),
                backend: refresh.map(|requests| Backend {
                    requests,
                    schedule: Default::default(),
                    blocked: false,
                    pending: None,
                    completed: None,
                }),
                seal,
                view: Display {
                    surface: Some(surface),
                    receipt: None,
                    dirty: false,
                    final_sent: false,
                    retry: None,
                },
                batch: None,
                failing: None,
                deaf: [0; 2],
                write: None,
                assembly: None,
                path: 0,
                resume: 0,
                layout,
                closing: false,
                owner,
            },
            client,
        ))
    }

    /// The caller owns this future independently of the session reader.
    /// Its completion includes the last worker and the duplicate reply window.
    pub async fn run(mut self, pools: &Pools) -> Result<(), Error> {
        let owner = self.owner.clone();
        let result = self.drive(pools).await;
        self.ports.end(result);
        owner.revoke();
        drop(self);
        owner.reclaimed().await;
        result
    }

    fn abandon_batch(&mut self, now: Time) {
        if self.batch.take().is_some() {
            self.peer.sent(now, SendResult::Lost);
        }
    }

    fn probe(&mut self, now: Time) {
        self.abandon_batch(now);
        self.peer.path_changed(now);
    }

    fn route(&mut self, now: Time, facts: Facts) -> Result<u64, Error> {
        let mut delay = u64::MAX;
        let changed = self.path != facts.path;
        let resumed = self.resume != facts.resume;
        self.resume = facts.resume;
        self.path = facts.path;
        if changed || resumed {
            self.peer.woken(now);
            self.deaf = [0; 2];
        }
        let sockets = self.sockets.as_mut().unwrap();
        sockets.expire(now.elapsed);
        if let Some((_, until)) = sockets.old.as_ref() {
            delay = *until - now.elapsed;
        }
        if self.peer.phase() != Phase::Active {
            return Ok(delay);
        }
        let reply = self.peer.last_reply();
        if let Some(backend) = &mut self.backend {
            // Reconcile the wake and the reply against one observation.
            // A successful refresh settles the outstanding wake as well.
            backend.blocked |= changed
                || resumed
                    && backend
                        .schedule
                        .blocks_resume(now.elapsed, self.path, reply);
            let refreshed = match backend.completed.take() {
                Some((request, result)) => backend.schedule.finish(request, self.path, result?),
                None => false,
            };
            if refreshed {
                backend.blocked = false;
            }
            let needed = backend.blocked;
            if let Some(request) = backend
                .schedule
                .start(now.elapsed, self.path, reply, needed)
            {
                let (tx, rx) = oneshot::channel();
                backend
                    .requests
                    .try_send(Refresh { request, reply: tx })
                    .map_err(|_| Error::Closed)?;
                backend.pending = Some((request, rx));
            }
            if let Some(at) = backend.schedule.due(self.path, reply, needed) {
                delay = delay.min(at.saturating_sub(now.elapsed));
            }
            if changed || resumed || refreshed {
                sockets.generation += 1;
                if backend.blocked {
                    self.abandon_batch(now);
                } else {
                    self.probe(now);
                }
            }
        } else {
            let at = reply.max(sockets.changed).saturating_add(INTERVAL);
            if changed || now.elapsed >= at {
                sockets.switch(now.elapsed);
                self.deaf = [0; 2];
                self.probe(now);
                delay = delay.min(INTERVAL);
            } else {
                delay = delay.min(at - now.elapsed);
                if resumed {
                    sockets.generation += 1;
                    self.probe(now);
                }
            }
        }
        Ok(delay)
    }

    fn refresh_result(&mut self, result: Result<bool, oneshot::error::RecvError>) {
        let backend = self.backend.as_mut().unwrap();
        let (request, _) = backend.pending.take().unwrap();
        // Leave the request outstanding in the schedule until route
        // observes the current path and the session is runnable again.
        backend.completed = Some((request, result.map_err(|_| Error::Closed)));
    }

    /// Keys end with the active phase, in the very step that ends it. A turn
    /// that starts in between may have to wait for a pause to be over.
    fn stop_sending(&mut self, now: Time) {
        if self.peer.phase() == Phase::Active {
            return;
        }
        if self.ports.draining.is_some() {
            self.abandon_batch(now);
            self.write = None;
            self.ports.drain();
        }
        if let Some(backend) = &mut self.backend {
            backend.pending = None;
        }
    }
    fn blocked(&self) -> bool {
        self.peer.phase() == Phase::Active && self.backend.as_ref().is_some_and(|b| b.blocked)
    }

    fn admit(&mut self, now: Time) {
        let Some(entry) = self.write.take() else {
            return;
        };
        if entry.reply.is_closed() {
            return;
        }
        let input = match &entry.write {
            Write::Keys(bytes) => Input::Keys(bytes),
            Write::Resize(size) => Input::Resize(*size),
        };
        match self.peer.input(now, input) {
            Err(Error::Busy) => self.write = Some(entry),
            result => {
                match (result, &entry.write) {
                    (Ok(()), Write::Keys(bytes)) => self.ports.take(bytes.len()),
                    (Err(error), _) if self.peer.phase() == Phase::Active => {
                        self.peer.interrupt(error);
                    }
                    _ => {}
                }
                let _ = entry.reply.send(result);
            }
        }
    }

    fn transmit(&mut self, now: Time, facts: Facts) -> Result<(), Error> {
        if self.batch.as_ref().is_some_and(|b| now.runnable >= b.until) {
            self.abandon_batch(now);
        }
        if self.batch.is_none() && self.peer.delay_ms(now) == Some(0) {
            let mut padding = [0; 17];
            getrandom::getrandom(&mut padding).map_err(|_| Error::Closed)?;
            let len = usize::from(padding[16]) % 17;
            if let Some(packets) = self.peer.poll(now, &padding[..len])? {
                #[cfg(test)]
                if let Some(trace) = &self.trace
                    && packets.len() > 1
                {
                    let ids = packets
                        .iter()
                        .map(|p| u64::from_be_bytes(p[..8].try_into().unwrap()))
                        .collect();
                    trace
                        .group
                        .lock()
                        .unwrap()
                        .get_or_insert((self.peer.last_group(), ids));
                }
                self.batch = Some(Batch {
                    packets: packets.into(),
                    until: now.runnable.saturating_add(100),
                });
            }
        }
        let Some(batch) = &mut self.batch else {
            return Ok(());
        };
        let sockets = self.sockets.as_ref().unwrap();
        // At most eight datagrams (9600 bytes) per turn. A blocked write
        // leaves read readiness, revocation and all clocks in the select.
        for _ in 0..8 {
            let live = self.ports.facts.borrow();
            if *live != facts {
                return Ok(());
            }
            let bytes = batch.packets.front().unwrap();
            let framed;
            let wire = match &self.seal {
                Some(auth) => {
                    let (from, to) = (sockets.port, sockets.target.port());
                    framed = local_relay::seal(auth.expose(), from, to, bytes);
                    &framed
                }
                None => bytes,
            };
            #[cfg(test)]
            let refused = self.trace.as_ref().and_then(|t| t.send.next());
            #[cfg(not(test))]
            let refused = None;
            let sent = match refused {
                Some(error) => Err(error),
                None => sockets.current.try_send_to(wire, sockets.target),
            };
            let failure = sent.as_ref().err().and_then(unreachable);
            let result = match sent {
                Ok(n) if n == wire.len() => {
                    #[cfg(test)]
                    if let Some(trace) = &self.trace {
                        trace
                            .sent
                            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                    }
                    batch.packets.pop_front();
                    // One datagram is enough to know that sending works.
                    self.failing = None;
                    if !batch.packets.is_empty() {
                        continue;
                    }
                    SendResult::Sent
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => return Ok(()),
                Err(e) if too_large(&e) => SendResult::TooLarge,
                // Whatever the reason, it may be gone the next time.
                _ => SendResult::Lost,
            };
            self.peer.sent(now, result);
            self.batch = None;
            let since = self.failing.map_or(now.runnable, |(_, since)| since);
            self.failing = failure.map(|reason| (reason, since));
            break;
        }
        Ok(())
    }

    fn completed(
        &mut self,
        now: Time,
        output: Output,
        current: bool,
    ) -> Result<Option<(Pending, u64)>, Error> {
        let generation = self
            .sockets
            .as_ref()
            .filter(|_| current && !self.blocked())
            .map(|s| s.generation);
        #[cfg(test)]
        if let Some(trace) = &self.trace {
            let step = match &output {
                Output::Open(_) => "open",
                Output::Decoded(..) => "read",
                Output::Restored(..) => "store",
                Output::Drawn(..) => "draw",
            };
            trace.steps.lock().unwrap().last_mut().unwrap().push(step);
        }
        match output {
            Output::Open(_) => unreachable!(),
            Output::Decoded(result, origin) => {
                if let Ok(Some(work)) = self.peer.begin(now, generation == Some(origin), result) {
                    return Ok(Some((work, origin)));
                }
            }
            Output::Restored(mut surface, work, result, origin) => {
                let mut result = Some(result);
                let latest = surface.latest();
                let tail = self
                    .peer
                    .finish(now, work, generation == Some(origin), |update| {
                        let candidate = result.take().unwrap();
                        match candidate.and_then(|candidate| {
                            surface.install(
                                update.base,
                                update.number,
                                update.discard,
                                update.visibility.0,
                                candidate,
                            )
                        }) {
                            Ok(()) => Receipt::Stored,
                            Err(moke_vt::Error::Limit) => Receipt::Full,
                            Err(_) => Receipt::Invalid,
                        }
                    });
                self.view.dirty |= surface.latest() != latest;
                self.view.surface = Some(surface);
                if let Ok(Some(tail)) = tail {
                    return Ok(Some((tail, origin)));
                }
            }
            Output::Drawn(surface, result, layout, last) => {
                self.view.surface = Some(surface);
                self.view.dirty |= layout != self.layout;
                match result {
                    Err(moke_vt::Error::Limit) => {
                        let start = self.view.retry.map_or(now.runnable, |r| r.0);
                        if now.runnable.saturating_sub(start) >= INTERVAL {
                            return Err(Error::Limit);
                        }
                        self.view.retry = Some((start, now.runnable.saturating_add(50)));
                        self.view.dirty = true;
                    }
                    Err(_) => return Err(Error::Malformed),
                    Ok(paint) => {
                        self.view.retry = None;
                        if let Some(paint) = paint
                            && !self.closing
                        {
                            let guard = self.owner.reserve_resource().ok_or(Error::Closed)?;
                            let target = paint.echo().map(|number| Target {
                                echoed: self.peer.echoed(number),
                                interval_ms: self.peer.interval_ms(),
                            });
                            self.view.receipt = Some(self.ports.offer(paint, target, last, guard)?);
                        }
                    }
                }
            }
        }
        Ok(None)
    }

    fn wants_draw(&self, now: Time, final_screen: bool) -> bool {
        !self.closing
            && self.view.receipt.is_none()
            && !self.view.final_sent
            && (self.view.dirty || final_screen)
            && self.peer.latest() != 0
            && self.view.retry.is_none_or(|(_, at)| now.runnable >= at)
    }

    /// The next step for a state that leaves the screen as it is, like the
    /// regular ones of a quiet server. It is over at once: no worker is woken.
    fn light(&mut self, restore: &mut Option<(Pending, u64)>, draw: bool) -> Option<Job> {
        let surface = &mut self.view.surface;
        if let Some((work, _)) = restore {
            let plain = |change: &Change| matches!(change, Change::Echo(_));
            if !work.changes().iter().all(plain) {
                return None;
            }
            let (work, origin) = restore.take()?;
            return Some(Job::Restore(surface.take()?, work, origin));
        }
        if !draw || !surface.as_ref()?.settled(self.layout) {
            return None;
        }
        self.view.dirty = false;
        Some(Job::Draw(surface.take()?, self.layout, false))
    }

    // Hold the view observation only across the nonblocking read. In
    // particular, a focus change cannot move an already read fragment
    // into the new visibility epoch.
    fn read(&mut self, current: bool) {
        let mut buf = [0; 2049];
        let (data, now, facts) = {
            let facts = self.ports.facts.borrow();
            if facts.paused || facts.revoked {
                return;
            }
            // Read in the same observation: nothing can be withdrawn between
            // this time and the packet, which is then judged by both.
            let now = sample(&*self.clock);
            let sockets = self.sockets.as_ref().unwrap();
            let socket = if current {
                &sockets.current
            } else {
                let (old, until) = sockets.old.as_ref().unwrap();
                if now.elapsed >= *until {
                    return;
                }
                old
            };
            #[cfg(test)]
            let refused = self.trace.as_ref().and_then(|t| t.receive.next());
            #[cfg(not(test))]
            let refused = None;
            let data = match refused {
                Some(error) => Err(error),
                None => socket.try_recv_from(&mut buf),
            };
            (data, now, *facts)
        };
        self.receive(data, &buf, current, now, facts);
    }

    fn receive(
        &mut self,
        data: io::Result<(usize, SocketAddr)>,
        buf: &[u8],
        current: bool,
        now: Time,
        facts: Facts,
    ) {
        let (len, source) = match data {
            Ok(read) => read,
            Err(error) => {
                if error.kind() != io::ErrorKind::WouldBlock {
                    let port = usize::from(!current);
                    self.deaf[port] = now.runnable.saturating_add(READ_AGAIN);
                }
                return;
            }
        };
        let sockets = self.sockets.as_ref().unwrap();
        if source != sockets.target || len > 2048 {
            return;
        }
        let visibility = Visibility(facts.visible);
        let current = current && facts.path == self.path && facts.resume == self.resume;
        if let Ok(Some(group)) =
            self.peer
                .collect(now, current && !self.blocked(), visibility, &buf[..len])
        {
            #[cfg(test)]
            if let Some(trace) = &self.trace {
                trace
                    .received
                    .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            }
            self.assembly = Some((group, sockets.generation));
        }
    }

    async fn drive(&mut self, pools: &Pools) -> Result<(), Error> {
        let mut task: Option<Task> = None;
        let owner = self.owner.clone();
        let mut waiting = None;
        let mut decode = None;
        let mut restore = None;
        let mut deadline: Option<u64> = None;
        let mut due = u64::MAX;
        let mut completed = None;
        let authority = self.ports.facts.clone();
        let mut turns = 0;
        let mut controls_open = true;
        loop {
            if turns == 16 {
                tokio::task::yield_now().await;
                turns = 0;
            }
            turns += 1;
            #[cfg(test)]
            if let Some(trace) = &self.trace {
                trace.steps.lock().unwrap().push(Vec::new());
            }
            // The time comes first, so whatever was published before a deadline
            // is seen no later than the deadline itself.
            let now = sample(&*self.clock);
            let facts = *self.ports.facts.borrow_and_update();
            let ended = self.ports.end.is_none();
            let abandoned =
                !ended && (facts.closed || !controls_open || self.ports.paint.is_closed());
            // Once the end is out, only answers to a repeated shutdown remain.
            // Losing leave to send them stops the driver but not that outcome.
            if ended && (facts.revoked || facts.paused) {
                self.peer.settle();
            }
            // A withdrawn link ends for that reason, not for a deadline that
            // passed before this turn. An end already reached stays as it is.
            if facts.revoked {
                self.peer.interrupt(Error::Closed);
            }
            if abandoned && !self.closing {
                self.closing = true;
                self.write = None;
                self.view.receipt = None;
                self.ports.end(Err(Error::Closed));
                self.abandon_batch(now);
                if facts.paused {
                    return Err(Error::Closed);
                }
                self.peer.close(now);
            }
            // The process or the device stood still, and may not be told so.
            let late = now.elapsed > due.saturating_add(1000);
            if late {
                self.peer.woken(now);
            }
            self.peer.tick(now);
            if facts.paused && !matches!(self.peer.phase(), Phase::Interrupted | Phase::Finished) {
                waiting = None;
                if self.closing || ended {
                    return Err(Error::Closed);
                }
                // A pause holds back datagrams and input, never a deadline: the
                // review may take longer than the session may last. The next
                // turn samples the time again and ends an expired session.
                let delay = self.peer.timer_ms(now).unwrap_or(u64::MAX);
                tokio::select! {
                    changed = self.ports.facts.changed() => controls_open = changed.is_ok(),
                    _ = self.ports.paint.closed() => return Err(Error::Closed),
                    _ = wait(delay) => (),
                }
                continue;
            }
            if deadline.is_some_and(|until| now.runnable >= until) {
                // A process that stood still had no chance to get a worker.
                if late {
                    deadline = None;
                } else {
                    self.peer.interrupt(Error::Limit);
                }
            }
            if completed.is_some() {
                let live = authority.borrow();
                if *live != facts {
                    continue;
                }
                let output = completed.take().unwrap();
                let current = self.path == facts.path && self.resume == facts.resume;
                restore = self.completed(now, output, current)?;
            }
            self.stop_sending(now);
            let phase = self.peer.phase();
            let stopped = matches!(phase, Phase::Finished | Phase::Interrupted);
            let final_screen = stopped || phase == Phase::Linger || self.peer.latest() == u64::MAX;
            if stopped {
                restore = None;
                decode = None;
                deadline = None;
                self.sockets = None;
                self.batch = None;
                self.assembly = None;
                self.backend = None;
                // The lease key goes with the transport; a final receipt or
                // a held screen keeps neither.
                self.seal = None;
            }
            let result = if phase == Phase::Interrupted {
                Err(self.peer.fault().unwrap_or(Error::Closed))
            } else {
                Ok(())
            };
            if stopped || phase == Phase::Linger {
                if !self.closing && (self.peer.latest() == 0 || self.view.final_sent) {
                    self.ports.end(result);
                }
                if stopped && self.ports.end.is_none() {
                    return result;
                }
            }
            if self.layout != facts.layout {
                self.layout = facts.layout;
                self.view.dirty = true;
            }
            let mut delay = u64::MAX;
            if !stopped {
                // Recheck under the publication lock before issuing a refresh
                // or taking ownership of input. No lock spans an await.
                let live = authority.borrow();
                if *live != facts {
                    continue;
                }
                match self.route(now, facts) {
                    Ok(wait) => delay = wait,
                    Err(error) => {
                        self.peer.interrupt(error);
                        continue;
                    }
                }
                self.admit(now);
                drop(live);
                if self.peer.phase() != phase {
                    continue;
                }
                if self.blocked() {
                    delay = delay.min(self.peer.timer_ms(now).unwrap_or(0));
                } else {
                    if let Err(error) = self.transmit(now, facts) {
                        self.peer.interrupt(error);
                        continue;
                    }
                    if self.peer.phase() != phase {
                        continue;
                    }
                    delay = delay.min(self.peer.delay_ms(now).unwrap_or(0));
                }
                if let Some(batch) = &self.batch {
                    delay = delay.min(batch.until.saturating_sub(now.runnable));
                }
            }
            let (status, age) = self.peer.status_with_age(now);
            if age > 0 {
                delay = delay.min(1000 - age % 1000);
            }
            let health = MoshHealth {
                status,
                age_seconds: age / 1000,
                path: self.path,
                resumes: self.resume,
                // Needs no timer: every retry and waited second comes by here.
                send_failure: self
                    .failing
                    .filter(|(_, since)| now.runnable.saturating_sub(*since) >= TELL_FAILURE)
                    .map(|(reason, _)| reason),
            };
            self.ports.status.send_if_modified(|value| {
                let changed = *value != health;
                *value = health;
                changed
            });
            let draw = self.wants_draw(now, final_screen);
            // Keep one queued decode and one receive slot. Both groups
            // stay charged while a worker or its permit is outstanding.
            if task.is_none()
                && restore.is_none()
                && !draw
                && decode.is_none()
                && let Some((group, origin)) = self.assembly.take()
            {
                match group.glance() {
                    Ok(result) => completed = Some(Output::Decoded(result, origin)),
                    Err(group) => decode = Some((group, origin)),
                }
            }
            if task.is_none() && !final_screen && completed.is_none() {
                completed = self.light(&mut restore, draw).map(Job::run);
            }
            if completed.is_some() {
                // The steps left for this state follow in the same turn if
                // they are light too. Before the next state, or if anything
                // else has changed, a new turn looks at everything again.
                while self.peer.phase() == Phase::Active {
                    let live = authority.borrow();
                    if *live != facts {
                        break;
                    }
                    let output = completed.take().unwrap();
                    let restored = matches!(output, Output::Restored(..));
                    let current = self.path == facts.path && self.resume == facts.resume;
                    restore = self.completed(now, output, current)?;
                    drop(live);
                    self.stop_sending(now);
                    if self.peer.phase() != Phase::Active || restored && restore.is_some() {
                        break;
                    }
                    let draw = self.wants_draw(now, false);
                    completed = self.light(&mut restore, draw).map(Job::run);
                    if completed.is_none() {
                        break;
                    }
                }
                continue;
            }
            if task.is_none() && (restore.is_some() || draw || decode.is_some()) {
                waiting.get_or_insert_with(|| Box::pin(cpu::acquire(pools, &owner)));
                // Once interrupted, only the final display can still need
                // a slot. Its receipt has no protocol timeout.
                if !stopped {
                    let until =
                        *deadline.get_or_insert_with(|| now.runnable.saturating_add(INTERVAL));
                    delay = delay.min(until - now.runnable);
                }
            } else {
                waiting = None;
                deadline = None;
            }
            if task.is_none()
                && !draw
                && !self.closing
                && let Some((_, retry)) = self.view.retry
            {
                delay = delay.min(retry.saturating_sub(now.runnable));
            }
            let sockets = self.sockets.as_ref();
            let read = sockets.is_some() && self.assembly.is_none();
            let left = self.deaf.map(|until| until.saturating_sub(now.runnable));
            for left in left.into_iter().filter(|left| read && *left > 0) {
                delay = delay.min(left);
            }
            let refreshing = self.backend.as_ref().is_some_and(|b| b.pending.is_some());
            let can_confirm = self.view.surface.is_some() && self.view.receipt.is_some();
            due = now.elapsed.saturating_add(delay);
            tokio::select! {
                changed = self.ports.facts.changed(), if controls_open => controls_open = changed.is_ok(),
                _ = self.ports.paint.closed(), if !ended => (),
                entry = self.ports.writes.recv(), if self.write.is_none() && phase == Phase::Active
                    && !self.ports.writes.is_closed() => self.write = entry,
                _ = async { self.write.as_mut().unwrap().reply.closed().await }, if self.write.is_some() => self.write = None,
                _ = async { sockets.unwrap().current.writable().await }, if self.batch.is_some() => (),
                _ = async { sockets.unwrap().current.readable().await }, if read && left[0] == 0 => self.read(true),
                _ = async { sockets.unwrap().old.as_ref().unwrap().0.readable().await },
                    if read && left[1] == 0 && sockets.is_some_and(|s| s.old.is_some()) => self.read(false),
                result = async { waiting.as_mut().unwrap().await }, if waiting.is_some() => {
                    waiting = None;
                    let permit = match result {
                        Ok(permit) => permit,
                        Err(error) => {
                            self.peer.interrupt(error);
                            continue;
                        }
                    };
                    let live = authority.borrow();
                    if *live != facts || deadline.is_some_and(|at| sample(&*self.clock).runnable >= at) {
                        continue;
                    }
                    deadline = None;
                    let job = if let Some((work, origin)) = restore.take() {
                        Job::Restore(self.view.surface.take().unwrap(), work, origin)
                    } else if draw {
                        self.view.dirty = false;
                        Job::Draw(self.view.surface.take().unwrap(), self.layout, final_screen)
                    } else {
                        let (group, origin) = decode.take().unwrap();
                        Job::Decode(group, origin)
                    };
                    task = Some(cpu::start(permit, &owner, job)?);
                }
                result = async { task.as_mut().unwrap().await }, if task.is_some() => {
                    task = None;
                    completed = Some(result?);
                }
                result = async { (&mut self.view.receipt.as_mut().unwrap().reply).await }, if can_confirm => {
                    let last = self.view.receipt.take().unwrap().last;
                    if let Ok(receipt) = result {
                        self.view.surface.as_mut().unwrap().confirm(receipt).map_err(|_|Error::Malformed)?;
                        self.view.final_sent = last;
                    } else {
                        self.view.dirty = true;
                    }
                }
                result = async { (&mut self.backend.as_mut().unwrap().pending.as_mut().unwrap().1).await }, if refreshing => {
                    self.refresh_result(result);
                }
                _ = wait(delay) => (),
            }
        }
    }
}

async fn wait(delay: u64) {
    if delay == u64::MAX {
        pending::<()>().await;
    }
    tokio::time::sleep(Duration::from_millis(delay)).await
}

/// What a failed send says about the way to the server, if anything.
fn unreachable(error: &io::Error) -> Option<MoshSendFailure> {
    use io::ErrorKind::*;
    // EHOSTDOWN for the supported socket ABIs. It has no kind of its own.
    let down = if cfg!(target_vendor = "apple") {
        64
    } else if cfg!(windows) {
        10064
    } else {
        112
    };
    match error.kind() {
        // The last is how a system keeps an application off the network.
        NetworkUnreachable | NetworkDown | AddrNotAvailable | PermissionDenied => {
            Some(MoshSendFailure::NoNetwork)
        }
        HostUnreachable => Some(MoshSendFailure::HostUnreachable),
        _ => (error.raw_os_error() == Some(down)).then_some(MoshSendFailure::HostUnreachable),
    }
}

fn too_large(error: &io::Error) -> bool {
    // EMSGSIZE for the supported socket ABIs.
    let code = if cfg!(target_vendor = "apple") {
        40
    } else if cfg!(windows) {
        10040
    } else {
        90
    };
    error.raw_os_error() == Some(code)
}

#[cfg(test)]
pub(crate) fn offered(
    paint: moke_vt::replica::Paint,
    layout: Layout,
    epoch: u64,
) -> (
    Control,
    Offer,
    impl Future<Output = Option<moke_vt::replica::Confirmation>>,
) {
    let (ports, mut client) = Ports::new(layout);
    client.control.view(layout, Some(epoch));
    let guard = Owner::default().reserve_resource().unwrap();
    let mut flight = ports.offer(paint, None, false, guard).unwrap();
    let offer = client.reader.paint.try_recv().unwrap();
    (client.control, offer, async move {
        (&mut flight.reply).await.ok()
    })
}

/// A control whose link takes as many key bytes as the caller says.
#[cfg(test)]
pub(crate) fn test_taking() -> (Control, impl Fn(usize) + Send + Sync) {
    let (ports, client) = Ports::new(Layout {
        cols: 80,
        rows: 24,
        epoch: 1,
    });
    (client.control, move |keys| ports.take(keys))
}

#[cfg(test)]
pub(crate) fn test_control() -> Control {
    test_health().0
}

#[cfg(test)]
pub(crate) fn test_health() -> (Control, tokio::sync::watch::Sender<MoshHealth>) {
    let (ports, client) = Ports::new(Layout {
        cols: 80,
        rows: 24,
        epoch: 1,
    });
    (client.control, ports.status)
}

#[cfg(test)]
pub(crate) mod tests;
