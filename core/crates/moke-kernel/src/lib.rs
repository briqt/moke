// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

pub mod clock;
pub mod executor;
pub mod identity;
pub mod store;

use tokio::runtime::{Builder, Runtime};

/// The embedding layer owns shutdown and must drop this outside a worker.
pub fn runtime() -> Runtime {
    Builder::new_multi_thread()
        .worker_threads(2)
        .enable_io()
        .enable_time()
        .thread_name("moke-core")
        .build()
        .expect("cannot start runtime")
}

pub struct Kernel {
    pub pools: executor::Pools,
    pub ssh: moke_ssh::runtime::SshExecutor,
    runtime: Runtime,
}
impl Kernel {
    pub fn new() -> Self {
        let runtime = runtime();
        let pools = executor::Pools::new(runtime.handle().clone(), 2, 4, 4);
        let ssh = moke_ssh::runtime::SshExecutor::new(runtime.handle().clone());
        Self {
            runtime,
            pools,
            ssh,
        }
    }
    pub fn handle(&self) -> &tokio::runtime::Handle {
        self.runtime.handle()
    }
    #[cfg(test)]
    fn shutdown(self) {
        self.runtime
            .shutdown_timeout(std::time::Duration::from_secs(2));
    }
}
impl Default for Kernel {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn independent_owners() {
        let a = super::Kernel::new();
        let b = super::Kernel::new();
        assert_ne!(a.handle().id(), b.handle().id());
        assert_eq!(a.ssh.handle().id(), a.handle().id());
        assert_eq!(b.ssh.handle().id(), b.handle().id());
        a.shutdown();
        let task = b
            .handle()
            .spawn(async { tokio::runtime::Handle::current().id() });
        assert_eq!(b.handle().block_on(task).unwrap(), b.handle().id());
        b.shutdown();
    }
}
