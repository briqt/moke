// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Process-wide async runtime for every SSH connection.
//!
//! Created on first use and never shut down: connections end with the process. Synchronous
//! entry points run their future on the caller's thread through [`block_on`]; spawned tasks
//! (transport readers, keepalives) run on the shared worker threads.

use std::future::Future;
use std::sync::OnceLock;

use tokio::runtime::{Builder, Runtime};

/// Number of runtime worker threads.
pub const WORKER_THREADS: usize = 2;

/// Name given to every runtime thread.
pub const THREAD_NAME: &str = "moke-ssh-rt";

static RUNTIME: OnceLock<Runtime> = OnceLock::new();

/// Returns the shared runtime, creating it on first use.
///
/// # Panics
///
/// Panics if the operating system refuses to start the runtime threads.
pub fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            .worker_threads(WORKER_THREADS)
            .thread_name(THREAD_NAME)
            .enable_io()
            .enable_time()
            .build()
            .expect("failed to start the SSH runtime")
    })
}

/// Runs `future` to completion on the calling thread, inside the shared runtime.
///
/// Must be called from a plain (non-runtime) thread; blocking callbacks that the future waits
/// for are expected to be dispatched with `spawn_blocking`.
pub fn block_on<F: Future>(future: F) -> F::Output {
    runtime().block_on(future)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn runtime_is_shared_and_sized() {
        assert!(std::ptr::eq(runtime(), runtime()));
        assert_eq!(runtime().metrics().num_workers(), WORKER_THREADS);
    }

    #[test]
    fn block_on_drives_timers() {
        let waited = block_on(async {
            let start = tokio::time::Instant::now();
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
            start.elapsed()
        });
        assert!(waited >= std::time::Duration::from_millis(5));
    }
}

use crate::channel::ForwardBudget;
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
    tickets: mpsc::Sender<Cleanup>,
    evictions: mpsc::Sender<Cleanup>,
}

struct Task(watch::Sender<usize>);
impl Drop for Task {
    fn drop(&mut self) {
        self.0.send_modify(|n| *n -= 1);
    }
}

type Cleanup = Box<dyn FnOnce() + Send>;

// Ticket returns and socket interruption must progress even when all regular
// blocking threads are waiting for the host.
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
            tickets: cleanup_lane("moke-ticket-return"),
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
    fn cleanup(&self, lane: &mpsc::Sender<Cleanup>, f: impl FnOnce() + Send + 'static) {
        let task = self.register();
        lane.send(Box::new(move || {
            let _task = task;
            f()
        }))
        .expect("cleanup worker unavailable");
    }
    pub(crate) fn return_ticket(&self, f: impl FnOnce() + Send + 'static) {
        self.cleanup(&self.0.tickets, f)
    }
    pub(crate) fn evict(&self, f: impl FnOnce() + Send + 'static) {
        self.cleanup(&self.0.evictions, f)
    }
}

pub fn executor() -> SshExecutor {
    static EXECUTOR: OnceLock<SshExecutor> = OnceLock::new();
    EXECUTOR
        .get_or_init(|| SshExecutor::new(runtime().handle().clone()))
        .clone()
}
