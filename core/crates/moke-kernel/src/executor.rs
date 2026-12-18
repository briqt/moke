// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Quotas are held by the actual workers, not by the futures observing them.
use std::sync::Arc;
use tokio::runtime::Handle;
use tokio::sync::{Semaphore, watch};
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

pub struct Pools {
    handle: Handle,
    cpu: Arc<Semaphore>,
    file: Arc<Semaphore>,
    network: Arc<Semaphore>,
}

impl Pools {
    pub fn new(handle: Handle, cpu: usize, file: usize, network: usize) -> Self {
        Self {
            handle,
            cpu: Arc::new(Semaphore::new(cpu)),
            file: Arc::new(Semaphore::new(file)),
            network: Arc::new(Semaphore::new(network)),
        }
    }
    pub fn start<T: Send + 'static>(
        &self,
        owner: &Owner,
        kind: Work,
        action: impl FnOnce() -> T + Send + 'static,
    ) -> Result<JoinHandle<Option<T>>, Rejection> {
        let pool = match kind {
            Work::Cpu => &self.cpu,
            Work::File => &self.file,
            Work::Network => &self.network,
        };
        let permit = pool
            .clone()
            .try_acquire_owned()
            .map_err(|_| Rejection::Busy)?;
        let worker = owner.register(false).ok_or(Rejection::Closed)?;
        Ok(self.handle.spawn_blocking(move || {
            let _slot = permit;
            let _worker = worker;
            (_worker.owner.phase() == Phase::Open).then(action)
        }))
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
}
