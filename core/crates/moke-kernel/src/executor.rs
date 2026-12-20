// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Quotas are held by the actual workers, not by the futures observing them.
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::runtime::Handle;
use tokio::sync::{OwnedSemaphorePermit, Semaphore, mpsc, watch};
use tokio::task::JoinHandle;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    Open,
    Revoked,
    WorkersExited,
    Reclaimed,
}

#[derive(Default)]
struct State {
    revoked: bool,
    workers: usize,
    resources: usize,
}
impl State {
    fn phase(&self) -> Phase {
        if !self.revoked {
            Phase::Open
        } else if self.workers > 0 {
            Phase::Revoked
        } else if self.resources > 0 {
            Phase::WorkersExited
        } else {
            Phase::Reclaimed
        }
    }
}

#[derive(Clone)]
pub struct Owner(watch::Sender<State>);
impl Default for Owner {
    fn default() -> Self {
        Self(watch::Sender::new(State::default()))
    }
}

impl Owner {
    pub fn revoke(&self) {
        self.0.send_modify(|s| s.revoked = true);
    }
    pub fn phase(&self) -> Phase {
        self.0.borrow().phase()
    }
    pub async fn cancelled(&self) {
        let mut rx = self.0.subscribe();
        let _ = rx.wait_for(|s| s.revoked).await;
    }
    pub async fn reclaimed(&self) {
        let mut rx = self.0.subscribe();
        let _ = rx.wait_for(|s| s.phase() == Phase::Reclaimed).await;
    }
    fn register(&self, resource: bool) -> Option<Guard> {
        self.0
            .send_if_modified(|s| {
                if s.revoked {
                    return false;
                }
                if resource {
                    s.resources += 1;
                } else {
                    s.workers += 1;
                }
                true
            })
            .then(|| Guard {
                owner: self.clone(),
                resource,
            })
    }
    /// Reserve before acquisition. Move this guard into cleanup even on cancellation.
    pub fn reserve_resource(&self) -> Option<Guard> {
        self.register(true)
    }
    /// Counts a worker that holds no pool permit, such as an owner's own
    /// task, until the guard drops. `None` once revoked.
    pub fn enter(&self) -> Option<Guard> {
        self.register(false)
    }
}

#[must_use]
pub struct Guard {
    owner: Owner,
    resource: bool,
}
impl Drop for Guard {
    fn drop(&mut self) {
        self.owner.0.send_modify(|s| {
            if self.resource {
                s.resources -= 1;
            } else {
                s.workers -= 1;
            }
        });
    }
}

#[derive(Clone, Copy)]
pub enum Work {
    Cpu,
    File,
    Network,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Rejection {
    Busy,
    Closed,
}

/// How long work waits for a busy pool before it is refused.
pub const ACQUIRE_LIMIT: std::time::Duration = std::time::Duration::from_secs(30);

/// One pool and the owners of the workers that hold its permits.
#[derive(Clone)]
struct Pool {
    permits: Arc<Semaphore>,
    capacity: usize,
    holders: Arc<Mutex<Holders>>,
}
#[derive(Default)]
struct Holders {
    next: u64,
    owners: HashMap<u64, Owner>,
}
impl Pool {
    fn new(size: usize) -> Self {
        Self {
            permits: Arc::new(Semaphore::new(size)),
            capacity: size,
            holders: Arc::default(),
        }
    }
    fn hold(&self, permit: OwnedSemaphorePermit, worker: Guard) -> Permit {
        let mut holders = self.holders.lock().unwrap();
        holders.next += 1;
        let id = holders.next;
        holders.owners.insert(id, worker.owner.clone());
        Permit {
            _permit: permit,
            _worker: worker,
            holders: self.holders.clone(),
            id,
        }
    }
    /// Every permit is held by a registered worker whose owner has already
    /// let go: such a worker may never return, so waiting for it is
    /// pointless. A permit passing to a waiter that has not registered yet
    /// is not stranded.
    fn stranded(&self) -> bool {
        let holders = self.holders.lock().unwrap();
        holders.owners.len() == self.capacity
            && holders
                .owners
                .values()
                .all(|owner| owner.phase() != Phase::Open)
    }
}

/// A worker's pool permit. The owner counts the worker until it is dropped.
#[must_use]
pub struct Permit {
    _permit: OwnedSemaphorePermit,
    _worker: Guard,
    holders: Arc<Mutex<Holders>>,
    id: u64,
}
impl Drop for Permit {
    fn drop(&mut self) {
        self.holders.lock().unwrap().owners.remove(&self.id);
    }
}

type Job = Box<dyn FnOnce() + Send>;

/// The reserved cleanup lane: one serial worker outside every business pool.
/// It only closes, finishes and deletes what an owner gave up, so revocation
/// and reclamation never wait for a full pool. A job that cannot run any more
/// is dropped, which releases what it holds.
#[derive(Clone)]
pub struct Cleanup(mpsc::UnboundedSender<Job>);
impl Cleanup {
    fn start(handle: &Handle) -> Self {
        let (tx, mut rx) = mpsc::unbounded_channel::<Job>();
        let runner = handle.clone();
        handle.spawn(async move {
            while let Some(job) = rx.recv().await {
                let _ = runner.spawn_blocking(job).await;
            }
        });
        Self(tx)
    }
    pub fn run(&self, job: impl FnOnce() + Send + 'static) {
        let _ = self.0.send(Box::new(job));
    }
}

#[derive(Clone)]
pub struct Pools {
    handle: Handle,
    cpu: Pool,
    file: Pool,
    network: Pool,
    cleanup: Cleanup,
}

impl Pools {
    pub fn new(handle: Handle, cpu: usize, file: usize, network: usize) -> Self {
        let cleanup = Cleanup::start(&handle);
        Self {
            handle,
            cpu: Pool::new(cpu),
            file: Pool::new(file),
            network: Pool::new(network),
            cleanup,
        }
    }
    fn pool(&self, kind: Work) -> &Pool {
        match kind {
            Work::Cpu => &self.cpu,
            Work::File => &self.file,
            Work::Network => &self.network,
        }
    }
    pub fn cleanup(&self) -> &Cleanup {
        &self.cleanup
    }
    pub fn start<T: Send + 'static>(
        &self,
        owner: &Owner,
        kind: Work,
        action: impl FnOnce() -> T + Send + 'static,
    ) -> Result<JoinHandle<Option<T>>, Rejection> {
        let pool = self.pool(kind);
        let permit = pool
            .permits
            .clone()
            .try_acquire_owned()
            .map_err(|_| Rejection::Busy)?;
        let worker = owner.register(false).ok_or(Rejection::Closed)?;
        let slot = pool.hold(permit, worker);
        Ok(self.handle.spawn_blocking(move || {
            let slot = slot;
            (slot._worker.owner.phase() == Phase::Open).then(action)
        }))
    }
    /// Waits for a permit for one worker of `owner`. Revocation ends the
    /// wait at once; a pool still busy after [ACQUIRE_LIMIT], or whose every
    /// permit is held by a worker its owner already gave up, refuses.
    pub async fn acquire(&self, kind: Work, owner: &Owner) -> Result<Permit, Rejection> {
        let pool = self.pool(kind);
        if owner.phase() != Phase::Open {
            return Err(Rejection::Closed);
        }
        if pool.stranded() {
            return Err(Rejection::Busy);
        }
        let permit = tokio::select! {
            biased;
            _ = owner.cancelled() => return Err(Rejection::Closed),
            permit = tokio::time::timeout(ACQUIRE_LIMIT, pool.permits.clone().acquire_owned()) => {
                permit.map_err(|_| Rejection::Busy)?.map_err(|_| Rejection::Closed)?
            }
        };
        let worker = owner.register(false).ok_or(Rejection::Closed)?;
        Ok(pool.hold(permit, worker))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;
    #[test]
    fn revocation_does_not_return_a_running_workers_permit() {
        let rt = crate::runtime();
        let pools = Pools::new(rt.handle().clone(), 1, 1, 1);
        let a = Owner::default();
        let b = Owner::default();
        let cleanup = a.reserve_resource().unwrap();
        let (started, entered) = std::sync::mpsc::channel();
        let (release, gate) = std::sync::mpsc::channel();
        let task = pools
            .start(&a, Work::File, move || {
                started.send(()).unwrap();
                gate.recv_timeout(Duration::from_secs(10)).unwrap()
            })
            .unwrap();
        entered.recv_timeout(Duration::from_secs(5)).unwrap();
        a.revoke();
        task.abort();
        assert_eq!(a.phase(), Phase::Revoked);
        assert_eq!(
            pools.start(&b, Work::File, || ()).unwrap_err(),
            Rejection::Busy
        );
        let other = pools.start(&b, Work::Network, || 42).unwrap();
        assert_eq!(rt.block_on(other).unwrap(), Some(42));
        release.send(()).unwrap();
        rt.block_on(task).unwrap();
        assert_eq!(a.phase(), Phase::WorkersExited);
        drop(cleanup);
        assert_eq!(a.phase(), Phase::Reclaimed);
        rt.shutdown_timeout(Duration::from_secs(2));
    }

    #[tokio::test(start_paused = true)]
    async fn a_waiting_worker_yields_to_revocation_and_never_blocks_cleanup() {
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let holder = Owner::default();
        let held = pools.acquire(Work::File, &holder).await.unwrap();
        assert_eq!(holder.phase(), Phase::Open);
        // A waiter yields at once to the revocation of its owner.
        let waiter = Owner::default();
        let pending = {
            let waiter = waiter.clone();
            let pools = &pools;
            async move { pools.acquire(Work::File, &waiter).await.map(|_| ()) }
        };
        let revoke = async {
            tokio::task::yield_now().await;
            waiter.revoke();
        };
        let (result, ()) = tokio::join!(pending, revoke);
        assert_eq!(result, Err(Rejection::Closed));
        assert_eq!(waiter.phase(), Phase::Reclaimed);
        // The reserved lane runs while every file permit is taken.
        let (done, ran) = tokio::sync::oneshot::channel();
        pools.cleanup().run(move || done.send(()).unwrap());
        ran.await.unwrap();
        // A pool that stays busy refuses after the bound.
        let late = Owner::default();
        let started = tokio::time::Instant::now();
        assert_eq!(
            pools.acquire(Work::File, &late).await.err(),
            Some(Rejection::Busy)
        );
        assert_eq!(started.elapsed(), ACQUIRE_LIMIT);
        // Once its only holder was given up, nobody waits for that worker.
        holder.revoke();
        assert_eq!(holder.phase(), Phase::Revoked);
        let started = tokio::time::Instant::now();
        assert_eq!(
            pools.acquire(Work::File, &late).await.err(),
            Some(Rejection::Busy)
        );
        assert_eq!(started.elapsed(), Duration::ZERO);
        drop(held);
        assert_eq!(holder.phase(), Phase::Reclaimed);
        let next = pools.acquire(Work::File, &late).await.unwrap();
        assert_eq!(late.phase(), Phase::Open);
        drop(next);
    }

    #[tokio::test(start_paused = true)]
    async fn a_permit_passing_to_a_waiter_is_not_stranded() {
        use std::task::{Context, Poll, Waker};
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let poll = |f: &mut std::pin::Pin<Box<dyn Future<Output = Result<Permit, Rejection>> + '_>>| {
            f.as_mut().poll(&mut Context::from_waker(Waker::noop()))
        };
        let (a, b, c) = (Owner::default(), Owner::default(), Owner::default());
        let held = pools.acquire(Work::File, &a).await.unwrap();
        let mut second: std::pin::Pin<Box<dyn Future<Output = _>>> =
            Box::pin(pools.acquire(Work::File, &b));
        assert!(poll(&mut second).is_pending());
        // The permit goes to the waiting worker, which has not registered yet.
        drop(held);
        let mut third: std::pin::Pin<Box<dyn Future<Output = _>>> =
            Box::pin(pools.acquire(Work::File, &c));
        assert!(poll(&mut third).is_pending());
        let Poll::Ready(Ok(permit)) = poll(&mut second) else {
            panic!()
        };
        drop(permit);
        assert!(matches!(poll(&mut third), Poll::Ready(Ok(_))));
    }
}
