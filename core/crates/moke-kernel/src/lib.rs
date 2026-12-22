// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

pub mod clock;
pub mod control;
pub mod executor;
pub mod files;
#[cfg(feature = "vt")]
pub mod forward;
pub mod identity;
pub mod network;
pub mod platform;
pub mod port;
pub mod projection;
pub mod rules;
#[cfg(feature = "vt")]
pub mod session;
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
    pub store: store::Storage,
    pub port: port::Port,
    pub pools: executor::Pools,
    pub ssh: moke_ssh::runtime::SshExecutor,
    pub files: std::sync::Arc<files::Registry>,
    /// Closes and counts the local descriptors of every file owner.
    pub lane: files::local::Lane,
    /// The network runtime; unbound until the host opens a network root.
    pub network: network::Network,
    runtime: Runtime,
}
impl Kernel {
    pub fn new() -> Self {
        let runtime = runtime();
        let pools = executor::Pools::new(runtime.handle().clone(), 2, 4, 4);
        let ssh = moke_ssh::runtime::SshExecutor::new(runtime.handle().clone());
        let mut identity = [0u8; 8];
        getrandom::getrandom(&mut identity).expect("cannot generate instance identity");
        let port = port::Port::start(
            runtime.handle(),
            u64::from_ne_bytes(identity),
            std::sync::Arc::new(port::SystemClock(tokio::time::Instant::now())),
        );
        let lane = files::local::Lane::new(pools.cleanup().clone());
        Self {
            store: store::Storage::default(),
            files: files::Registry::with_network(port.network.clone()),
            network: port.network.clone(),
            port,
            runtime,
            pools,
            ssh,
            lane,
        }
    }
    pub fn files_cancel(&self, root: control::OperationId) -> Option<executor::Phase> {
        self.network.cancel_files(&self.files, root)
    }
    pub async fn files_drain(&self, root: control::OperationId) -> bool {
        self.network.drain_files(&self.files, root).await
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
        let op = crate::control::OperationId {
            instance: a.port.instance(),
            serial: 1,
        };
        use crate::control::{Admission, ReplyKind};
        assert_eq!(
            a.handle()
                .block_on(a.port.submit(op, ReplyKind::Handle, 1, 1000)),
            Ok(Admission::Accepted)
        );
        assert_eq!(
            b.handle()
                .block_on(b.port.submit(op, ReplyKind::Handle, 1, 1000)),
            Ok(Admission::Invalid)
        );
        assert_eq!(b.handle().block_on(b.port.cancel(op)), Ok(None));
        a.shutdown();
        let task = b
            .handle()
            .spawn(async { tokio::runtime::Handle::current().id() });
        assert_eq!(b.handle().block_on(task).unwrap(), b.handle().id());
        b.shutdown();
    }
}
pub mod tmux;
#[cfg(feature = "vt")]
pub mod udp;
