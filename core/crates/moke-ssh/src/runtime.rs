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
    fn spawned_tasks_run_on_named_workers() {
        let name = block_on(async {
            tokio::spawn(async { std::thread::current().name().map(str::to_owned) })
                .await
                .unwrap()
        });
        assert_eq!(name.as_deref(), Some(THREAD_NAME));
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
