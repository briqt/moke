// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The control connection of one mosh session: connected on demand, shared
//! by commands and forwards, retired when idle or unresponsive.
use crate::session::{Hold, Io, Lend, Unreached};
use moke_ssh::{ExecOutcome, SshError, SshSession};
use std::{
    future::Future,
    sync::{Arc, Mutex, Weak},
    time::Duration,
};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};
use tokio::time::{Instant, timeout_at};

/// How long a command may take on a responsive connection.
pub(crate) const COMMAND: Duration = Duration::from_secs(10);

/// Commands, which are repeated for as long as a screen shows their results,
/// look for the server again only this long after another one answered.
const LOOK_AGAIN: Duration = Duration::from_secs(60);

/// A connection as the slot sees it.
pub(crate) trait Conn: Send + Sync + 'static {
    fn alive(&self) -> bool;
    /// All bytes received so far, including forwarded traffic.
    fn received(&self) -> u64;
    fn ping(self: Arc<Self>) -> Io<bool>;
    fn close(&self);
    /// Runs one command while `permit` covers its channel, including a late
    /// open. `Err` when the command stalled or the transport failed; a
    /// refused channel is a reply.
    fn run(self: Arc<Self>, script: String, permit: OwnedSemaphorePermit)
    -> Io<Result<Option<String>, ()>>;
    /// Runs a script whose output nobody needs, by `by`, opening its channel
    /// included. `false` only when it certainly never reached the server: its
    /// channel did not open.
    fn submit(self: Arc<Self>, script: String, by: Instant) -> Io<bool>;
}

impl Conn for SshSession {
    fn alive(&self) -> bool {
        SshSession::alive(self)
    }
    fn received(&self) -> u64 {
        self.received_bytes()
    }
    fn ping(self: Arc<Self>) -> Io<bool> {
        Box::pin(async move { SshSession::ping(&self).await })
    }
    fn close(&self) {
        SshSession::close(self);
    }
    fn run(
        self: Arc<Self>,
        script: String,
        permit: OwnedSemaphorePermit,
    ) -> Io<Result<Option<String>, ()>> {
        Box::pin(async move {
            let (channel, _permit) = match self.open_exec_holding(permit).await {
                Ok(opened) => opened,
                Err(SshError::Io { .. } | SshError::Cancelled) => return Err(()),
                Err(_) => return Ok(None),
            };
            match channel.run(&script, Duration::from_secs(10), false).await {
                Ok(ExecOutcome::Closed {
                    exit_status: Some(0),
                    stdout,
                    ..
                }) => Ok(stdout),
                Ok(ExecOutcome::Closed { .. }) => Ok(None),
                Ok(ExecOutcome::StillOpen) | Err(_) => Err(()),
            }
        })
    }
    fn submit(self: Arc<Self>, script: String, by: Instant) -> Io<bool> {
        Box::pin(async move {
            // A channel that opens later is closed unclaimed, so the script
            // never reaches it.
            let Ok(Ok(channel)) = timeout_at(by, self.open_exec()).await else {
                return false;
            };
            let limit = by.saturating_duration_since(Instant::now());
            let _ = channel.run(&script, limit, false).await;
            true
        })
    }
}

/// Runs a cleanup script at most once. Only a channel that certainly never
/// opened on the held connection lets one fresh connection try again; a
/// script that may have run is never sent twice. Each try has until `by`,
/// and never less than a command.
pub(crate) async fn clean<C: Conn, D: Future<Output = Option<Arc<C>>>>(
    held: Option<Arc<C>>,
    dial: impl FnOnce() -> D,
    script: String,
    by: Instant,
) {
    let by = || by.max(Instant::now() + COMMAND);
    if let Some(conn) = held {
        let sent = conn.alive() && conn.clone().submit(script.clone(), by()).await;
        conn.close();
        if sent {
            return;
        }
    }
    if let Some(conn) = dial().await {
        conn.clone().submit(script, by()).await;
        conn.close();
    }
}

pub(crate) type Dial<C> = Box<dyn Fn() -> Io<Result<Arc<C>, Unreached>> + Send + Sync>;

struct State<C> {
    current: Option<Arc<C>>,
    holds: usize,
    busy: usize,
    closed: bool,
    timer: u64,
    /// Another server answered the latest dial, at this time.
    elsewhere: Option<Instant>,
    /// The server asks for input to sign in, so there is no other connection.
    asks: bool,
}

pub(crate) struct Slot<C: Conn> {
    me: Weak<Self>,
    state: Mutex<State<C>>,
    dialing: tokio::sync::Mutex<()>,
    dial: Dial<C>,
    /// Shared by command channels and forwards on this connection.
    openings: Arc<Semaphore>,
    idle: Duration,
    handle: tokio::runtime::Handle,
}

impl<C: Conn> Slot<C> {
    pub(crate) fn new(
        dial: Dial<C>,
        openings: usize,
        idle: Duration,
        handle: tokio::runtime::Handle,
    ) -> Arc<Self> {
        Arc::new_cyclic(|me| Self {
            me: me.clone(),
            state: Mutex::new(State {
                current: None,
                holds: 0,
                busy: 0,
                closed: false,
                timer: 0,
                elsewhere: None,
                asks: false,
            }),
            dialing: tokio::sync::Mutex::new(()),
            dial,
            openings: Arc::new(Semaphore::new(openings)),
            idle,
            handle,
        })
    }

    /// Adopts an already authenticated connection.
    pub(crate) fn put(&self, conn: Arc<C>) {
        let mut state = self.state.lock().unwrap();
        if state.closed || state.current.is_some() {
            drop(state);
            conn.close();
            return;
        }
        state.current = Some(conn);
        self.schedule(&mut state);
    }

    /// Removes the connection without closing it. The caller closes it.
    pub(crate) fn take(&self) -> Option<Arc<C>> {
        let mut state = self.state.lock().unwrap();
        state.timer += 1;
        state.holds = 0;
        state.current.take()
    }

    /// Closes the slot. A connection that arrives later is closed at once.
    pub(crate) fn close(&self) {
        let current = {
            let mut state = self.state.lock().unwrap();
            state.closed = true;
            state.timer += 1;
            state.holds = 0;
            state.current.take()
        };
        if let Some(conn) = current {
            conn.close();
        }
    }

    /// `repeated` work does not dial for a while after another server
    /// answered. It is told so again instead.
    async fn connection(&self, repeated: bool) -> Result<Arc<C>, Unreached> {
        let live = |state: &State<C>| {
            state
                .current
                .as_ref()
                .filter(|c| c.alive())
                .cloned()
        };
        {
            let state = self.state.lock().unwrap();
            if state.closed {
                return Err(Unreached::Failed);
            }
            if let Some(conn) = live(&state) {
                return Ok(conn);
            }
        }
        let _dialing = self.dialing.lock().await;
        let stale = {
            let mut state = self.state.lock().unwrap();
            if state.closed {
                return Err(Unreached::Failed);
            }
            if let Some(conn) = live(&state) {
                return Ok(conn);
            }
            if repeated && state.elsewhere.is_some_and(|at| at.elapsed() < LOOK_AGAIN) {
                return Err(Unreached::OtherServer);
            }
            if state.asks {
                return Err(Unreached::Asks);
            }
            state.holds = 0;
            state.current.take()
        };
        if let Some(conn) = stale {
            conn.close();
        }
        let dialed = (self.dial)().await;
        let mut state = self.state.lock().unwrap();
        let other = matches!(dialed, Err(Unreached::OtherServer));
        state.elsewhere = other.then(Instant::now);
        state.asks = matches!(dialed, Err(Unreached::Asks));
        let fresh = dialed?;
        if state.closed {
            drop(state);
            fresh.close();
            return Err(Unreached::Failed);
        }
        state.current = Some(fresh.clone());
        Ok(fresh)
    }

    /// Starts the idle timer once nothing uses the connection.
    fn schedule(&self, state: &mut State<C>) {
        if state.closed || state.busy > 0 || state.holds > 0 || state.current.is_none() {
            return;
        }
        state.timer += 1;
        let timer = state.timer;
        let (Some(slot), idle) = (self.me.upgrade(), self.idle) else {
            return;
        };
        // A hold may be released on any thread.
        self.handle.spawn(async move {
            tokio::time::sleep(idle).await;
            let expired = {
                let mut state = slot.state.lock().unwrap();
                if state.timer != timer || state.busy > 0 || state.holds > 0 {
                    return;
                }
                state.current.take()
            };
            if let Some(conn) = expired {
                conn.close();
            }
        });
    }

    /// A stalled command retires its connection unless a forward still
    /// shows it is answering. A late reply cannot pin a replacement.
    async fn check(&self, conn: &Arc<C>, before: u64) {
        let borrowed = {
            let state = self.state.lock().unwrap();
            state.holds > 0
                && state
                    .current
                    .as_ref()
                    .is_some_and(|c| Arc::ptr_eq(c, conn))
        };
        if borrowed && conn.alive() {
            let responsive = conn.received() != before
                || conn.clone().ping().await
                || conn.received() != before;
            if responsive && conn.alive() {
                return;
            }
        }
        {
            let mut state = self.state.lock().unwrap();
            if !state
                .current
                .as_ref()
                .is_some_and(|c| Arc::ptr_eq(c, conn))
            {
                return;
            }
            state.current = None;
            state.holds = 0;
            state.timer += 1;
        }
        conn.close();
    }

    /// Runs `work` on the slot's runtime, whatever context the caller polls
    /// from. Dropping the wait cancels the work; a result nobody takes any
    /// more is released there.
    async fn on_runtime<T: Send + 'static>(
        &self,
        work: impl Future<Output = Result<T, Unreached>> + Send + 'static,
    ) -> Result<T, Unreached> {
        struct Abort<T>(tokio::task::JoinHandle<T>);
        impl<T> Drop for Abort<T> {
            fn drop(&mut self) {
                self.0.abort();
            }
        }
        let mut task = Abort(self.handle.spawn(work));
        (&mut task.0).await.unwrap_or(Err(Unreached::Failed))
    }

    /// Runs one command, connecting first when needed.
    pub(crate) async fn run(self: &Arc<Self>, script: String) -> Result<String, Unreached> {
        let me = self.clone();
        self.on_runtime(async move { me.run_here(script).await })
            .await
    }

    /// A connection to forward through, connecting first when needed.
    pub(crate) async fn borrow(self: &Arc<Self>) -> Result<(Arc<C>, Hold), Unreached> {
        let me = self.clone();
        self.on_runtime(async move { me.borrow_here().await }).await
    }

    async fn run_here(&self, script: String) -> Result<String, Unreached> {
        struct Busy<'a, C: Conn>(&'a Slot<C>);
        impl<C: Conn> Drop for Busy<'_, C> {
            fn drop(&mut self) {
                let mut state = self.0.state.lock().unwrap();
                state.busy -= 1;
                self.0.schedule(&mut state);
            }
        }
        // Commands and forwards share the opens; when all are taken the
        // command is refused instead of waiting, and leaves the idle timer
        // as it was.
        let permit = self.openings.clone().try_acquire_owned();
        let permit = permit.map_err(|_| Unreached::Failed)?;
        {
            let mut state = self.state.lock().unwrap();
            state.busy += 1;
            state.timer += 1;
        }
        let _busy = Busy(self);
        let conn = self.connection(true).await?;
        let before = conn.received();
        match conn.clone().run(script, permit).await {
            Ok(output) => output.ok_or(Unreached::Failed),
            Err(()) => {
                self.check(&conn, before).await;
                Err(Unreached::Failed)
            }
        }
    }

    async fn borrow_here(&self) -> Result<(Arc<C>, Hold), Unreached> {
        struct Holding<C: Conn> {
            slot: Weak<Slot<C>>,
            conn: Arc<C>,
        }
        impl<C: Conn> Drop for Holding<C> {
            fn drop(&mut self) {
                let Some(slot) = self.slot.upgrade() else {
                    return;
                };
                let mut state = slot.state.lock().unwrap();
                if state.holds > 0
                    && state
                        .current
                        .as_ref()
                        .is_some_and(|c| Arc::ptr_eq(c, &self.conn))
                {
                    state.holds -= 1;
                    slot.schedule(&mut state);
                }
            }
        }
        let conn = self.connection(false).await?;
        let mut state = self.state.lock().unwrap();
        if state.closed
            || !state
                .current
                .as_ref()
                .is_some_and(|c| Arc::ptr_eq(c, &conn))
        {
            return Err(Unreached::Failed);
        }
        state.holds += 1;
        state.timer += 1;
        let hold: Hold = Box::new(Holding {
            slot: self.me.clone(),
            conn: conn.clone(),
        });
        Ok((conn, hold))
    }

    /// Channel opens shared by commands and forwards on this connection.
    pub(crate) fn openings(&self) -> Arc<Semaphore> {
        self.openings.clone()
    }

    #[cfg(test)]
    pub(crate) fn current(&self) -> Option<Arc<C>> {
        self.state.lock().unwrap().current.clone()
    }
}

impl Lend for Slot<SshSession> {
    fn command(&self, script: String) -> Io<Result<String, Unreached>> {
        let slot = self.me.upgrade().ok_or(Unreached::Failed);
        Box::pin(async move { slot?.run(script).await })
    }
    fn hold(&self) -> Io<Result<(Arc<SshSession>, Hold), Unreached>> {
        let slot = self.me.upgrade().ok_or(Unreached::Failed);
        Box::pin(async move { slot?.borrow().await })
    }
    fn hold_here(&self) -> Io<Result<(Arc<SshSession>, Hold), Unreached>> {
        let slot = self.me.upgrade().ok_or(Unreached::Failed);
        Box::pin(async move { slot?.borrow_here().await })
    }
    fn openings(&self) -> Option<Arc<Semaphore>> {
        Some(Slot::openings(self))
    }
}
