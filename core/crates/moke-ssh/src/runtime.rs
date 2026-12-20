// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Connection-scoped dispatch and cleanup on the embedding runtime.

use crate::channel::ForwardBudget;
use std::future::Future;
use std::sync::{Arc, mpsc};
use tokio::{
    runtime::Handle,
    sync::{Semaphore, watch},
    task::JoinHandle,
};

/// All work derived from a connection, including late returns, stays on its owner.
#[derive(Clone)]
pub struct SshExecutor(Arc<Execution>);

struct Execution {
    handle: Handle,
    forwards: Arc<ForwardBudget>,
    close_waiters: Semaphore,
    derivation: Arc<Semaphore>,
    tasks: watch::Sender<usize>,
    evictions: mpsc::Sender<Cleanup>,
}

struct Task(watch::Sender<usize>);
impl Drop for Task {
    fn drop(&mut self) {
        self.0.send_modify(|n| *n -= 1);
    }
}

type Cleanup = Box<dyn FnOnce() + Send>;

// Socket interruption must progress even when all blocking threads are busy.
fn cleanup_lane(name: &str) -> mpsc::Sender<Cleanup> {
    let (tx, rx) = mpsc::channel::<Cleanup>();
    std::thread::Builder::new()
        .name(name.to_owned())
        .spawn(move || {
            for work in rx {
                let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(work));
            }
        })
        .expect("cannot start cleanup worker");
    tx
}

impl SshExecutor {
    pub fn new(handle: Handle) -> Self {
        Self(Arc::new(Execution {
            handle,
            forwards: Arc::new(ForwardBudget::new(64 * 1024 * 1024)),
            close_waiters: Semaphore::new(64),
            derivation: Arc::new(Semaphore::new(1)),
            tasks: watch::Sender::new(0),
            evictions: cleanup_lane("moke-stream-close"),
        }))
    }
    pub fn handle(&self) -> &Handle {
        &self.0.handle
    }
    pub(crate) fn forwards(&self) -> Arc<ForwardBudget> {
        self.0.forwards.clone()
    }
    pub(crate) fn close_waiters(&self) -> &Semaphore {
        &self.0.close_waiters
    }
    pub(crate) fn derivation(&self) -> Arc<Semaphore> {
        self.0.derivation.clone()
    }
    fn register(&self) -> Task {
        self.0.tasks.send_modify(|n| *n += 1);
        Task(self.0.tasks.clone())
    }
    /// The caller must stop admission and release outstanding handles first.
    pub async fn drained(&self) {
        let mut count = self.0.tasks.subscribe();
        let _ = count.wait_for(|n| *n == 0).await;
    }
    pub(crate) fn spawn<F>(&self, f: F) -> JoinHandle<F::Output>
    where
        F: Future + Send + 'static,
        F::Output: Send + 'static,
    {
        let task = self.register();
        self.handle().spawn(async move {
            let _task = task;
            f.await
        })
    }
    pub(crate) fn blocking<T: Send + 'static>(
        &self,
        f: impl FnOnce() -> T + Send + 'static,
    ) -> JoinHandle<T> {
        let task = self.register();
        self.handle().spawn_blocking(move || {
            let _task = task;
            f()
        })
    }
    pub(crate) fn evict(&self, f: impl FnOnce() + Send + 'static) {
        let task = self.register();
        self.0
            .evictions
            .send(Box::new(move || {
                let _task = task;
                f()
            }))
            .expect("cleanup worker unavailable");
    }
}

#[cfg(test)]
pub(crate) use crate::fixture::{block_on, executor};

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn blocked_hook_does_not_hold_cleanup_or_other_instances() {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .max_blocking_threads(1)
            .enable_all()
            .build()
            .unwrap();
        let a = SshExecutor::new(rt.handle().clone());
        let b = SshExecutor::new(rt.handle().clone());
        assert!(!Arc::ptr_eq(&a.forwards(), &b.forwards()));
        let slot = a.derivation().try_acquire_owned().unwrap();
        assert_eq!(b.derivation().available_permits(), 1);
        let (ready, start) = mpsc::channel();
        let (release, gate) = mpsc::channel();
        let task = a.blocking(move || {
            let _slot = slot;
            ready.send(()).unwrap();
            gate.recv_timeout(Duration::from_secs(10)).unwrap()
        });
        start.recv_timeout(Duration::from_secs(5)).unwrap();
        let (tx, rx) = mpsc::channel();
        a.evict(move || tx.send(()).unwrap());
        rx.recv_timeout(Duration::from_secs(5)).unwrap();
        assert_eq!(a.derivation().available_permits(), 0);
        release.send(()).unwrap();
        rt.block_on(task).unwrap();
        rt.block_on(a.drained());
        assert_eq!(a.derivation().available_permits(), 1);
        rt.shutdown_timeout(Duration::from_secs(2));
    }
}
