// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Local files the host hands over as descriptors. A descriptor has exactly
//! one owner at any time: the host until the ledger action that converts its
//! offer, a kernel [Descriptor] from then on.
use super::fault::FileError;
use crate::executor::Cleanup;
use moke_domain::PreviewFormat;
use std::{fs::File, future::Future, io, os::fd::OwnedFd, sync::Arc};

pub type Close = Arc<dyn Fn(OwnedFd) -> io::Result<()> + Send + Sync>;

/// How the kernel closes descriptors it owns.
#[derive(Clone)]
pub struct Lane {
    cleanup: Cleanup,
    close: Close,
}
impl Lane {
    pub fn new(cleanup: Cleanup) -> Self {
        Self {
            cleanup,
            close: Arc::new(close),
        }
    }
    #[cfg(test)]
    pub(crate) fn with_close(cleanup: Cleanup, close: Close) -> Self {
        Self { cleanup, close }
    }
}

/// Closes a descriptor and reports the result where the platform does.
pub fn close(fd: OwnedFd) -> io::Result<()> {
    #[cfg(target_os = "android")]
    {
        use std::os::fd::IntoRawFd;
        // SAFETY: the descriptor is owned and released here exactly once.
        if unsafe { libc::close(fd.into_raw_fd()) } == 0 {
            Ok(())
        } else {
            Err(io::Error::last_os_error())
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        drop(fd);
        Ok(())
    }
}

/// A local file the kernel owns. A dropped descriptor is closed exactly once
/// on the reserved cleanup lane; a worker ends normal use with [Self::close].
pub struct Descriptor {
    file: Option<File>,
    lane: Lane,
}
impl Descriptor {
    pub(crate) fn adopt(fd: OwnedFd, lane: Lane) -> Self {
        Self {
            file: Some(File::from(fd)),
            lane,
        }
    }
    pub fn file(&self) -> &File {
        self.file.as_ref().expect("descriptor already closed")
    }
    /// Syncs a regular file first if `sync`, then closes it. Either failure
    /// fails the write.
    pub fn close(mut self, sync: bool) -> io::Result<()> {
        let file = self.file.take().expect("descriptor already closed");
        let synced = if sync { file.sync_all() } else { Ok(()) };
        let closed = (self.lane.close)(OwnedFd::from(file));
        synced.and(closed)
    }
}
impl Drop for Descriptor {
    fn drop(&mut self) {
        if let Some(file) = self.file.take() {
            let close = self.lane.close.clone();
            self.lane.cleanup.run(move || {
                let _ = close(OwnedFd::from(file));
            });
        }
    }
}

/// A local file the kernel asks the host to create.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Create {
    /// A new download in the user's chosen tree, or the default directory.
    Download { name: String, tree: Option<String> },
    /// A private preview copy, received by its token.
    Cache { format: PreviewFormat },
    /// A private copy another application may read, received by its token.
    Shared { name: String },
}

/// A local file the host handed over.
pub struct Opened {
    pub descriptor: Descriptor,
    pub resource: u64,
    /// The file's actual location, which the provider may have chosen.
    pub uri: String,
    /// Names a private copy the host deletes unless it receives it.
    pub token: u64,
    pub seekable: bool,
    pub syncable: bool,
    /// A pipe the host copies through; its result comes with a finish.
    pub adapted: bool,
    pub size: Option<u64>,
    pub modified: Option<i64>,
}

/// Local files for one root. `read` groups the private copies of one read so
/// that the host keeps only the one the result names.
pub trait Local: Send + Sync + 'static {
    fn create(
        &self,
        kind: Create,
        read: u64,
    ) -> impl Future<Output = Result<Opened, FileError>> + Send;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        control::{Decision, Notice, OperationId, RequestId},
        executor::Pools,
        platform::{Child, HostAnswer, HostRequest},
        port::{Port, SystemClock},
    };
    use std::os::{
        fd::{FromRawFd, IntoRawFd, RawFd},
        unix::net::UnixStream,
    };
    use std::task::{Context, Waker};
    use tokio::{runtime::Handle, sync::mpsc};

    const ROOT: OperationId = OperationId {
        instance: 12,
        serial: 1,
    };

    /// Offers `resource` through a real request and returns its owner.
    async fn offer(port: &Port, resource: u64, seen: &mut Vec<Notice>) -> (Child, RequestId) {
        let caller = port.clone();
        let task = tokio::spawn(async move {
            caller
                .ask(ROOT, HostRequest::RelayOpen { target: "t".into() })
                .await
        });
        let id = loop {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(12, batch.sequence).await.unwrap());
            let found = batch.items.iter().find_map(|n| match n {
                Notice::Request { id, .. } => Some(*id),
                _ => None,
            });
            seen.extend(batch.items);
            if let Some(id) = found {
                break id;
            }
        };
        assert_eq!(
            port.host_answer(id, HostAnswer::Relay { resource, port: 1 })
                .await
                .unwrap(),
            Decision::Accepted
        );
        let (_, child) = task.await.unwrap().unwrap();
        (child, id)
    }

    async fn drain(port: &Port, seen: &mut Vec<Notice>) {
        while let Ok(Some(batch)) = port.dispatch(|l, _| l.next()).await {
            assert!(port.ack(12, batch.sequence).await.unwrap());
            seen.extend(batch.items);
        }
    }

    fn released(seen: &[Notice], id: RequestId) -> usize {
        seen.iter()
            .filter(|n| matches!(n, Notice::Release { id: r, .. } if *r == id))
            .count()
    }

    /// The cleanup lane is serial: once this job ran, every earlier one did.
    async fn settle(pools: &Pools) {
        let (done, ran) = tokio::sync::oneshot::channel();
        pools.cleanup().run(move || done.send(()).unwrap());
        ran.await.unwrap();
    }

    fn pipe() -> RawFd {
        let (a, _) = UnixStream::pair().unwrap();
        a.into_raw_fd()
    }

    #[tokio::test(start_paused = true)]
    async fn a_descriptor_has_exactly_one_owner() {
        let port = Port::start(
            &Handle::current(),
            12,
            Arc::new(SystemClock(tokio::time::Instant::now())),
        );
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let (closing, mut closes) = mpsc::unbounded_channel::<RawFd>();
        // Records the closed number without closing standard input.
        let lane = Lane::with_close(
            pools.cleanup().clone(),
            Arc::new(move |fd: OwnedFd| {
                closing.send(fd.into_raw_fd()).unwrap();
                Ok(())
            }),
        );
        let mut seen = Vec::new();
        let mut requests = Vec::new();

        // Descriptor 0 is valid. Adoption converts the offer: no Release.
        let (mut child, id) = offer(&port, 5, &mut seen).await;
        let descriptor = port.adopt(child.op, 0, lane.clone()).await.unwrap().unwrap();
        child.armed = false;
        drop(child);
        drop(descriptor);
        settle(&pools).await;
        assert_eq!(closes.try_recv().ok(), Some(0));
        drain(&port, &mut seen).await;
        assert_eq!(released(&seen, id), 0);
        requests.push(id);

        // Converted, but the waiter is gone before the ledger answers it.
        let (child, id) = offer(&port, 6, &mut seen).await;
        let fd = pipe();
        {
            let mut adopting = Box::pin(port.adopt(child.op, fd, lane.clone()));
            let polled = adopting.as_mut().poll(&mut Context::from_waker(Waker::noop()));
            assert!(polled.is_pending());
        }
        // The caller's armed request now cancels: after the conversion it is a no-op.
        drop(child);
        drain(&port, &mut seen).await;
        settle(&pools).await;
        assert_eq!(closes.try_recv().ok(), Some(fd));
        assert_eq!(released(&seen, id), 0);
        requests.push(id);

        // Converted and answered, but never taken.
        let (child, id) = offer(&port, 7, &mut seen).await;
        let fd = pipe();
        {
            let mut adopting = Box::pin(port.adopt(child.op, fd, lane.clone()));
            let polled = adopting.as_mut().poll(&mut Context::from_waker(Waker::noop()));
            assert!(polled.is_pending());
            // The ledger runs jobs in order: the answer is now in the channel.
            port.operation(child.op).await.unwrap();
        }
        drop(child);
        drain(&port, &mut seen).await;
        settle(&pools).await;
        assert_eq!(closes.try_recv().ok(), Some(fd));
        assert_eq!(released(&seen, id), 0);
        requests.push(id);

        // Closed after the answer and before adoption: the host keeps it.
        let (child, id) = offer(&port, 8, &mut seen).await;
        port.cancel(child.op).await.unwrap();
        let fd = pipe();
        assert!(port.adopt(child.op, fd, lane.clone()).await.unwrap().is_none());
        drop(child);
        drain(&port, &mut seen).await;
        assert_eq!(released(&seen, id), 1);
        let order: Vec<_> = seen
            .iter()
            .filter(|n| match n {
                Notice::Release { id: r, .. } => *r == id,
                Notice::Terminal { op, .. } => *op == id.owner,
                _ => false,
            })
            .collect();
        assert!(matches!(order.as_slice(), [Notice::Release { .. }, Notice::Terminal { .. }]));
        // SAFETY: the host closes what it still owns.
        drop(unsafe { OwnedFd::from_raw_fd(fd) });
        requests.push(id);

        // Refused before the answer: the handoff is refused and the kernel never adopts.
        let caller = port.clone();
        let asking = tokio::spawn(async move {
            caller
                .ask(ROOT, HostRequest::RelayOpen { target: "t".into() })
                .await
        });
        let batch = port.next_control().await.unwrap();
        assert!(port.ack(12, batch.sequence).await.unwrap());
        let Some(Notice::Request { id, .. }) = batch.items.last().copied() else {
            panic!()
        };
        asking.abort();
        let _ = asking.await;
        port.cancel(id.owner).await.unwrap();
        assert_eq!(
            port.host_answer(id, HostAnswer::Relay { resource: 9, port: 1 })
                .await
                .unwrap(),
            Decision::Rejected
        );
        drain(&port, &mut seen).await;
        assert!(seen.contains(&Notice::Handoff {
            id,
            resource: 9,
            accepted: false
        }));
        requests.push(id);

        // Every request returns its slot once disposed.
        settle(&pools).await;
        assert!(closes.try_recv().is_err());
        for id in requests {
            assert!(port.dispose(id.owner).await.unwrap(), "{id:?}");
            assert_eq!(port.operation(id.owner).await.unwrap(), None);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_failed_close_fails_the_write() {
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let lane = Lane::with_close(
            pools.cleanup().clone(),
            Arc::new(|fd: OwnedFd| {
                drop(fd);
                Err(io::Error::other("injected"))
            }),
        );
        let (a, _) = UnixStream::pair().unwrap();
        let descriptor = Descriptor::adopt(OwnedFd::from(a), lane.clone());
        assert!(descriptor.close(false).is_err());
        let (a, _) = UnixStream::pair().unwrap();
        let descriptor = Descriptor::adopt(OwnedFd::from(a), Lane::new(pools.cleanup().clone()));
        assert!(descriptor.close(false).is_ok());
    }
}
