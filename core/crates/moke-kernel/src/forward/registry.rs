// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Runs one session's forwards. One leaf lock decides; replies, views,
//! aborts and new tasks happen only after it is released.
use super::lease::{Lease, Provider, Tunnel, share};
use super::listen::{Acceptor, Binder, Local, Loopback};
use super::table::{Launch, Out, Settled, Table};
use super::{Conclusion, Target, View, pipe};
use crate::control::Admission;
use crate::session::{Lender, Unreached};
use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::task::{Context, Poll};
use tokio::runtime::Handle;
use tokio::sync::{OwnedSemaphorePermit, Semaphore, watch};
use tokio::task::{AbortHandle, JoinSet};

/// Listener tasks per session. A stopped one counts until it has exited.
pub(crate) const LISTENERS: usize = 64;
/// Forwarded connections per session, across its listeners.
pub(crate) const CONNECTIONS: usize = 256;

struct Run {
    abort: Option<AbortHandle>,
    revoked: bool,
}

struct Source {
    epoch: u64,
    provider: Arc<dyn Provider>,
    openings: Arc<Semaphore>,
}

struct Inner {
    table: Table,
    source: Option<Source>,
    epochs: u64,
    /// Every launched generation until its task has released everything.
    runs: HashMap<u64, Run>,
    /// The connection of each active generation, to tell whether it still works.
    tunnels: HashMap<u64, Arc<dyn Tunnel>>,
}

/// What one decision leaves to do once the lock is released.
pub(crate) struct Effects {
    aborts: Vec<AbortHandle>,
    view: Option<Arc<View>>,
    concluded: bool,
    launches: Vec<Pack>,
}
impl Effects {
    fn is_empty(&self) -> bool {
        self.aborts.is_empty() && self.view.is_none() && !self.concluded && self.launches.is_empty()
    }
}

/// A generation about to start. Its guard was counted under the lock, so
/// whatever happens to the pack, the generation settles exactly once.
struct Pack {
    launch: Launch,
    provider: Arc<dyn Provider>,
    openings: Arc<Semaphore>,
    guard: Guard,
}

/// The forwards of one session, created with its admission.
pub(crate) struct Registry {
    me: Weak<Registry>,
    handle: Handle,
    binder: Arc<dyn Binder>,
    inner: Mutex<Inner>,
    view: watch::Sender<Arc<View>>,
    concluded: watch::Sender<u64>,
    tasks: watch::Sender<usize>,
    listeners: Arc<Semaphore>,
    connections: Arc<Semaphore>,
    /// Holds a listener that stopped accepting before it winds down.
    #[cfg(test)]
    pub(crate) winding: watch::Sender<bool>,
}

impl Registry {
    pub(crate) fn new(handle: Handle, auto: Vec<u16>) -> Arc<Self> {
        Self::with_binder(handle, &auto, Arc::new(Loopback))
    }

    pub(crate) fn with_binder(handle: Handle, auto: &[u16], binder: Arc<dyn Binder>) -> Arc<Self> {
        Arc::new_cyclic(|me| Self {
            me: me.clone(),
            handle,
            binder,
            inner: Mutex::new(Inner {
                table: Table::new(auto),
                source: None,
                epochs: 0,
                runs: HashMap::new(),
                tunnels: HashMap::new(),
            }),
            view: watch::Sender::new(Arc::new(View::default())),
            concluded: watch::Sender::new(0),
            tasks: watch::Sender::new(0),
            listeners: Arc::new(Semaphore::new(LISTENERS)),
            connections: Arc::new(Semaphore::new(CONNECTIONS)),
            #[cfg(test)]
            winding: watch::Sender::new(false),
        })
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        // A poisoned table is still consistent: every input completes its
        // transition before anything can panic.
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn me(&self) -> Arc<Self> {
        self.me.upgrade().expect("registry is shared")
    }

    /// Decides under the lock. Nothing wakes, aborts or starts until the
    /// returned effects are applied.
    fn decide<T>(&self, f: impl FnOnce(&mut Inner) -> T) -> (T, Effects) {
        let mut inner = self.lock();
        let value = f(&mut inner);
        let out = inner.table.flush();
        let effects = self.effects(&mut inner, out);
        (value, effects)
    }

    fn effects(&self, inner: &mut Inner, out: Out) -> Effects {
        let mut aborts = Vec::new();
        for generation in out.aborts {
            inner.tunnels.remove(&generation);
            if let Some(run) = inner.runs.get_mut(&generation) {
                run.revoked = true;
                aborts.extend(run.abort.clone());
            }
        }
        let mut launches = Vec::new();
        for launch in out.launches {
            let source = inner
                .source
                .as_ref()
                .filter(|s| s.epoch == launch.epoch)
                .expect("a launch has the source of its grant");
            let pack = Pack {
                provider: source.provider.clone(),
                openings: source.openings.clone(),
                guard: Guard::new(&self.me(), Some(launch.generation)),
                launch,
            };
            inner.runs.insert(
                pack.launch.generation,
                Run {
                    abort: None,
                    revoked: false,
                },
            );
            launches.push(pack);
        }
        Effects {
            aborts,
            view: out.view.map(Arc::new),
            concluded: out.concluded,
            launches,
        }
    }

    /// Runs effects outside the lock, from a task of this registry or an
    /// entry point of the host.
    fn apply(&self, effects: Effects) {
        for abort in effects.aborts {
            abort.abort();
        }
        for pack in effects.launches {
            self.launch(pack);
        }
        if let Some(view) = effects.view {
            self.publish(view);
        }
        if effects.concluded {
            self.concluded.send_modify(|n| *n += 1);
        }
    }

    /// Runs effects on the runtime, for callers that must not run them in
    /// place: a ledger transition or a drop on the session task.
    fn detach(&self, effects: Effects) {
        if effects.is_empty() {
            return;
        }
        let me = self.me();
        self.handle.spawn(async move { me.apply(effects) });
    }

    /// Views only move forward, and the closed view is final.
    fn publish(&self, view: Arc<View>) {
        self.view.send_if_modified(|current| {
            if current.closed || view.revision <= current.revision {
                return false;
            }
            *current = view;
            true
        });
    }

    fn launch(&self, pack: Pack) {
        let generation = pack.launch.generation;
        let revoked = self.lock().runs.get(&generation).is_none_or(|r| r.revoked);
        if revoked {
            return;
        }
        // A listener that has not exited yet still counts against the limit.
        let Ok(permit) = self.listeners.clone().try_acquire_owned() else {
            let (_, effects) = self.decide(|i| i.table.settle(generation, Settled::Failed));
            self.apply(effects);
            return;
        };
        let Pack {
            launch,
            provider,
            openings,
            guard,
        } = pack;
        let work = attempt(self.me(), launch, provider, openings, permit);
        let task = self.handle.spawn(Owned::new(work, guard));
        let abort = task.abort_handle();
        let revoked = match self.lock().runs.get_mut(&generation) {
            Some(run) => {
                run.abort = Some(abort.clone());
                run.revoked
            }
            None => true,
        };
        if revoked {
            abort.abort();
        }
    }

    fn settle(&self, generation: u64, settled: Settled) {
        let (_, effects) = self.decide(|i| i.table.settle(generation, settled));
        self.apply(effects);
    }

    fn evicted(&self) {
        let (_, effects) = self.decide(|i| i.table.evicted());
        self.apply(effects);
    }

    pub(crate) fn start(&self, request: u64, target: Target, local: Option<u16>) -> Admission {
        let (admission, effects) = self.decide(|i| {
            let admission = i.table.admit(request, &target, false);
            if admission == Admission::Accepted {
                let tunnels = &i.tunnels;
                let alive = |g: u64| tunnels.get(&g).is_some_and(|t| t.alive());
                i.table.start(request, target, local, &alive);
            }
            admission
        });
        self.apply(effects);
        admission
    }

    pub(crate) fn stop(&self, request: u64, target: Target) -> Admission {
        let (admission, effects) = self.decide(|i| {
            let admission = i.table.admit(request, &target, true);
            if admission == Admission::Accepted {
                i.table.stop(request, &target);
            }
            admission
        });
        self.apply(effects);
        admission
    }

    /// Waits until `request` is no longer pending. `None` for one never
    /// admitted or already forgotten.
    pub(crate) async fn outcome(&self, request: u64) -> Option<Conclusion> {
        let mut concluded = self.concluded.subscribe();
        loop {
            match self.lock().table.outcome(request) {
                None => return None,
                Some(Some(conclusion)) => return Some(conclusion),
                Some(None) => {}
            }
            concluded.changed().await.ok()?;
        }
    }

    pub(crate) fn forget(&self, request: u64) {
        let ((), effects) = self.decide(|i| i.table.forget(request));
        self.apply(effects);
    }

    /// Whether `generation` may still start working. Checked on its first
    /// poll, before it borrows anything; a later revocation aborts it.
    fn claim(&self, generation: u64) -> bool {
        self.lock()
            .runs
            .get(&generation)
            .is_some_and(|r| !r.revoked)
    }

    /// The listener of `generation` accepts no more.
    fn lost(&self, generation: u64) {
        let ((), effects) = self.decide(|i| {
            i.tunnels.remove(&generation);
            i.table.lost(generation);
        });
        self.apply(effects);
    }

    /// The first view after revision `after`, or the closed one.
    pub(crate) async fn view(&self, after: u64) -> View {
        let mut views = self.view.subscribe();
        let view = views
            .wait_for(|v| v.closed || v.revision > after)
            .await
            .expect("the registry keeps its view");
        (**view).clone()
    }

    fn closing(&self) -> Effects {
        let ((), effects) = self.decide(|i| {
            i.source = None;
            i.table.close();
        });
        effects
    }

    /// Withdraws admission at once, from wherever the session is stopped.
    pub(crate) fn close(&self) {
        let effects = self.closing();
        self.detach(effects);
    }

    /// Closes and returns once every task is gone and the closed view is out.
    pub(crate) async fn close_and_wait(&self) {
        let effects = self.closing();
        self.apply(effects);
        self.idle().await;
        let mut views = self.view.subscribe();
        let _ = views.wait_for(|v| v.closed).await;
    }

    /// Every listener and connection task has exited.
    pub(crate) async fn idle(&self) {
        let mut tasks = self.tasks.subscribe();
        let _ = tasks.wait_for(|n| *n == 0).await;
    }

    /// Grants forwarding through `lender` until the returned token drops.
    pub(crate) fn grant(&self, lender: &Lender, openings: Arc<Semaphore>) -> Grant {
        let (provider, openings) = share(lender, openings);
        self.authorize(provider, openings)
    }

    pub(crate) fn authorize(&self, provider: Arc<dyn Provider>, openings: Arc<Semaphore>) -> Grant {
        let (epoch, effects) = self.decide(|i| {
            i.epochs += 1;
            let epoch = i.epochs;
            i.source = Some(Source {
                epoch,
                provider,
                openings,
            });
            i.table.grant(epoch);
            epoch
        });
        self.apply(effects);
        Grant {
            registry: self.me(),
            epoch,
        }
    }

    fn revoke(&self, epoch: u64) {
        let ((), effects) = self.decide(|i| {
            if i.source.as_ref().is_some_and(|s| s.epoch == epoch) {
                i.source = None;
            }
            i.table.revoke(epoch);
        });
        self.detach(effects);
    }

    /// A lease for crate tests, borrowed under the current grant.
    #[cfg(test)]
    pub(crate) async fn lease(&self) -> Option<Lease> {
        let (provider, openings) = {
            let inner = self.lock();
            let source = inner.source.as_ref()?;
            (source.provider.clone(), source.openings.clone())
        };
        let (tunnel, hold) = provider.borrow().await.ok()?;
        Some(Lease {
            tunnel,
            openings,
            _hold: hold,
        })
    }

    #[cfg(test)]
    pub(crate) fn granted(&self) -> bool {
        self.lock().source.is_some()
    }

    #[cfg(test)]
    pub(crate) fn closed(&self) -> bool {
        self.lock().table.is_closed()
    }

    #[cfg(test)]
    pub(crate) fn tasks(&self) -> usize {
        *self.tasks.borrow()
    }

    #[cfg(test)]
    pub(crate) fn waiting(&self) -> usize {
        self.lock().table.waiting()
    }

    #[cfg(test)]
    pub(crate) fn free_connections(&self) -> usize {
        self.connections.available_permits()
    }

    #[cfg(test)]
    pub(crate) fn try_lock_free(&self) -> bool {
        self.inner.try_lock().is_ok()
    }

    #[cfg(test)]
    pub(crate) fn decide_start(&self, request: u64, target: Target) -> (Admission, Effects) {
        self.decide(|i| {
            let admission = i.table.admit(request, &target, false);
            if admission == Admission::Accepted {
                i.table.start(request, target, None, &|_| false);
            }
            admission
        })
    }

    #[cfg(test)]
    pub(crate) fn decide_stop(&self, request: u64, target: Target) -> (Admission, Effects) {
        self.decide(|i| {
            let admission = i.table.admit(request, &target, true);
            if admission == Admission::Accepted {
                i.table.stop(request, &target);
            }
            admission
        })
    }

    #[cfg(test)]
    pub(crate) fn decide_evicted(&self) -> Effects {
        self.decide(|i| i.table.evicted()).1
    }

    #[cfg(test)]
    pub(crate) fn run(&self, effects: Effects) {
        self.apply(effects);
    }
}

/// Permission to forward through one ready link. Dropping it revokes that
/// permission, on every exit path including unwinding.
pub(crate) struct Grant {
    registry: Arc<Registry>,
    epoch: u64,
}
impl Drop for Grant {
    fn drop(&mut self) {
        self.registry.revoke(self.epoch);
    }
}

/// Counts one task of the registry until it has dropped everything it owned.
/// For a generation it also reports the end, after the listener is gone.
struct Guard {
    registry: Arc<Registry>,
    generation: Option<u64>,
}
impl Guard {
    fn new(registry: &Arc<Registry>, generation: Option<u64>) -> Self {
        // Counting up never satisfies a waiter, so it notifies nobody.
        registry.tasks.send_if_modified(|n| {
            *n += 1;
            false
        });
        Self {
            registry: registry.clone(),
            generation,
        }
    }
}
impl Drop for Guard {
    fn drop(&mut self) {
        if let Some(generation) = self.generation {
            let ((), effects) = self.registry.decide(|i| {
                i.runs.remove(&generation);
                i.tunnels.remove(&generation);
                i.table.finished(generation);
            });
            self.registry.apply(effects);
        }
        self.registry.tasks.send_if_modified(|n| {
            *n -= 1;
            *n == 0
        });
    }
}

/// A task whose work is dropped before its guard, also when aborted.
struct Owned {
    work: Option<Pin<Box<dyn Future<Output = ()> + Send>>>,
    _guard: Guard,
}
impl Owned {
    fn new(work: impl Future<Output = ()> + Send + 'static, guard: Guard) -> Self {
        Self {
            work: Some(Box::pin(work)),
            _guard: guard,
        }
    }
}
impl Future for Owned {
    type Output = ();
    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<()> {
        if let Some(work) = self.work.as_mut() {
            if work.as_mut().poll(cx).is_pending() {
                return Poll::Pending;
            }
            self.work = None;
        }
        Poll::Ready(())
    }
}

/// Borrows, binds, settles and serves one generation. A requested port that
/// is taken falls back to one the system chooses.
async fn attempt(
    registry: Arc<Registry>,
    launch: Launch,
    provider: Arc<dyn Provider>,
    openings: Arc<Semaphore>,
    _permit: OwnedSemaphorePermit,
) {
    let generation = launch.generation;
    // Revoked after it was queued: nothing is borrowed.
    if !registry.claim(generation) {
        return;
    }
    let (tunnel, hold) = match provider.borrow().await {
        Ok(borrowed) => borrowed,
        Err(why) => {
            let settled = match why {
                Unreached::OtherServer => Settled::OtherServer,
                Unreached::Unfinished | Unreached::Asks | Unreached::Failed => Settled::Failed,
            };
            registry.settle(generation, settled);
            return;
        }
    };
    let lease = Lease {
        tunnel,
        openings,
        _hold: hold,
    };
    let bound = registry
        .binder
        .bind(launch.local.unwrap_or(0))
        .or_else(|error| match launch.local {
            Some(_) => registry.binder.bind(0),
            None => Err(error),
        });
    let Ok(acceptor) = bound else {
        registry.settle(generation, Settled::Failed);
        return;
    };
    let local = acceptor.port();
    let (keep, effects) = registry.decide(|i| {
        let alive = lease.tunnel.alive();
        let keep = i.table.settle(generation, Settled::Bound { local, alive });
        if keep {
            i.tunnels.insert(generation, lease.tunnel.clone());
        }
        keep
    });
    registry.apply(effects);
    if keep {
        serve(&registry, &launch, &lease, acceptor).await;
    }
}

/// Accepts until the connection ends. Opens are serial per listener, as
/// before; a refused or unaffordable connection resets alone.
async fn serve(
    registry: &Arc<Registry>,
    launch: &Launch,
    lease: &Lease,
    mut acceptor: Box<dyn Acceptor>,
) {
    let target = &launch.target;
    let mut pipes = JoinSet::new();
    loop {
        tokio::select! {
            biased;
            _ = lease.tunnel.disconnected() => break,
            Some(_) = pipes.join_next(), if !pipes.is_empty() => {}
            accepted = acceptor.accept() => {
                let Ok(socket) = accepted else { break };
                let local = Local::new(socket);
                let Ok(connection) = registry.connections.clone().try_acquire_owned() else {
                    continue;
                };
                let Ok(opening) = lease.openings.clone().try_acquire_owned() else {
                    continue;
                };
                let opened = tokio::select! {
                    biased;
                    _ = lease.tunnel.disconnected() => break,
                    opened = lease.tunnel.open(&target.host, target.port, opening) => opened,
                };
                let Ok(channel) = opened else { continue };
                let owner = registry.clone();
                let work = async move {
                    let _connection = connection;
                    if pipe::pipe(local, channel).await.evicted {
                        owner.evicted();
                    }
                };
                pipes.spawn_on(Owned::new(work, Guard::new(registry, None)), &registry.handle);
            }
        }
    }
    // Not reused from here on, while its connections wind down.
    registry.lost(launch.generation);
    #[cfg(test)]
    {
        let mut held = registry.winding.subscribe();
        let _ = held.wait_for(|held| !*held).await;
    }
    pipes.abort_all();
    while pipes.join_next().await.is_some() {}
    // The port is free before the generation reports its end.
    drop(acceptor);
}
