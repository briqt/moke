// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_ssh::runtime::SshExecutor;
use tokio::runtime::{Builder, Runtime};

// A test may make several synchronous calls on the same live connection.
thread_local! {
    static FIXTURE:(Runtime,SshExecutor)={
        let rt=Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
        let executor=SshExecutor::new(rt.handle().clone());
        (rt,executor)
    };
}

pub fn executor() -> SshExecutor {
    FIXTURE.with(|(_, executor)| executor.clone())
}
pub fn block_on<F: Future>(f: F) -> F::Output {
    executor().handle().block_on(f)
}
