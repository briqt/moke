// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Local files the host hands over as descriptors. A descriptor has exactly
//! one owner at any time: the host until the ledger action that converts its
//! offer, a kernel [Descriptor] from then on. What a descriptor holds of its
//! root and of the descriptor budget is reserved before the request and kept
//! until the descriptor is actually closed.
use super::fault::{FileError, LocalRefusal};
use crate::{
    control::{Ledger, OperationId},
    executor::{Cleanup, Guard, Owner},
    platform::{HostAnswer, HostRequest},
    port::Port,
};
use moke_domain::PreviewFormat;
use moke_ssh::SshError;
use std::{
    fs::File,
    future::Future,
    io,
    mem::ManuallyDrop,
    os::fd::{FromRawFd, IntoRawFd, OwnedFd, RawFd},
    sync::Arc,
};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

pub type Close = Arc<dyn Fn(OwnedFd) -> io::Result<()> + Send + Sync>;

/// Handed-over descriptors one kernel keeps open at most, closing ones
/// included.
pub const DESCRIPTORS: usize = 64;

/// How the kernel closes descriptors it owns, and how many may be open.
#[derive(Clone)]
pub struct Lane {
    cleanup: Cleanup,
    close: Close,
    budget: Arc<Semaphore>,
}
impl Lane {
    pub fn new(cleanup: Cleanup) -> Self {
        Self {
            cleanup,
            close: Arc::new(close),
            budget: Arc::new(Semaphore::new(DESCRIPTORS)),
        }
    }
    #[cfg(test)]
    pub(crate) fn with(cleanup: Cleanup, limit: usize, close: Close) -> Self {
        Self {
            cleanup,
            close,
            budget: Arc::new(Semaphore::new(limit)),
        }
    }
    /// Reserves, before asking the host, what one descriptor holds until it
    /// is closed: a resource of `owner`, so that its root is not reclaimed
    /// first, and a slot of the budget. A full budget refuses the request.
    pub fn reserve(&self, owner: &Owner) -> Result<Reservation, FileError> {
        let slot = self
            .budget
            .clone()
            .try_acquire_owned()
            .map_err(|_| FileError::Busy)?;
        let guard = owner.reserve_resource().ok_or(FileError::Gone)?;
        Ok(Reservation {
            _slot: slot,
            _guard: guard,
        })
    }
}

/// A root's resource and a budget slot, held by one descriptor until closed.
pub struct Reservation {
    // Fields drop in declaration order. Return the slot before the last
    // resource guard wakes anyone waiting for the root to drain.
    _slot: OwnedSemaphorePermit,
    _guard: Guard,
}

/// The descriptor a file answer hands over. It cannot be copied, and safe
/// code makes one only by giving up an [OwnedFd]. Until the kernel adopts it,
/// its host keeps the close: dropping one made from an owned descriptor closes
/// it, and the host closes a detached one itself once its offer is released.
///
/// A number or a borrowed descriptor is not one:
///
/// ```compile_fail,E0277
/// use std::os::fd::AsRawFd;
/// let file = std::fs::File::open("/dev/null").unwrap();
/// let fd = moke_kernel::files::local::HostFd::from(file.as_raw_fd());
/// ```
///
/// ```compile_fail,E0277
/// use std::os::fd::AsFd;
/// let file = std::fs::File::open("/dev/null").unwrap();
/// let fd = moke_kernel::files::local::HostFd::from(file.as_fd());
/// ```
pub struct HostFd {
    fd: RawFd,
    owned: bool,
}

impl From<OwnedFd> for HostFd {
    fn from(fd: OwnedFd) -> Self {
        Self {
            fd: fd.into_raw_fd(),
            owned: true,
        }
    }
}

impl HostFd {
    /// A descriptor number a host outside Rust detached for its answer.
    ///
    /// # Safety
    ///
    /// Nothing in this process may own `fd` or close it, except that host
    /// once the offer of the answer `fd` comes with is released or the answer
    /// is refused. Converting that offer moves the descriptor to the kernel.
    pub unsafe fn detached(fd: RawFd) -> Self {
        Self { fd, owned: false }
    }

    /// Takes the descriptor over.
    ///
    /// # Safety
    ///
    /// The offer of the answer this descriptor came with must have converted.
    unsafe fn adopt(self) -> OwnedFd {
        let this = ManuallyDrop::new(self);
        // SAFETY: from `From<OwnedFd>`, this value is the only owner; a
        // detached number has no other owner once its offer converted.
        unsafe { OwnedFd::from_raw_fd(this.fd) }
    }
}

impl Drop for HostFd {
    fn drop(&mut self) {
        if self.owned {
            // SAFETY: made from an owned descriptor and never adopted.
            drop(unsafe { OwnedFd::from_raw_fd(self.fd) });
        }
    }
}

/// One descriptor the host handed over with the offer of one request. The
/// kernel owns nothing of it until [Self::adopt] converts that offer.
pub struct Handoff {
    op: OperationId,
    resource: u64,
    fd: HostFd,
}

/// Whether a handoff can carry `fd` for `resource`: any open descriptor
/// number, and a resource the host named.
fn carries(resource: u64, fd: RawFd) -> bool {
    fd >= 0 && resource != 0
}

impl Handoff {
    /// `None` for a descriptor or resource number no handoff can carry.
    ///
    /// # Safety
    ///
    /// `fd` must be the descriptor of the delivered answer to `op` offering
    /// `resource`: converting that offer is what ends the host's close.
    unsafe fn new(op: OperationId, resource: u64, fd: HostFd) -> Option<Self> {
        carries(resource, fd.fd).then_some(Self { op, resource, fd })
    }

    /// Converts the offer this handoff names and takes its descriptor, in the
    /// one ledger action that decides who owns it. `None` when that offer is
    /// closed or names another resource: the host keeps the descriptor.
    pub(crate) fn adopt(
        self,
        ledger: &mut Ledger,
        reservation: Reservation,
        lane: Lane,
    ) -> Option<Descriptor> {
        if !ledger.adopt_offer(self.op, self.resource) {
            return None;
        }
        // SAFETY: only `new` builds a handoff, binding this descriptor to the
        // delivered offer, which just converted.
        let fd = unsafe { self.fd.adopt() };
        Some(Descriptor::adopt(fd, reservation, lane))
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
/// Its reservation is released only after the close.
pub struct Descriptor {
    file: Option<File>,
    reservation: Option<Reservation>,
    lane: Lane,
}
impl Descriptor {
    pub(crate) fn adopt(fd: OwnedFd, reservation: Reservation, lane: Lane) -> Self {
        Self {
            file: Some(File::from(fd)),
            reservation: Some(reservation),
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
        drop(self.reservation.take());
        synced.and(closed)
    }
}
impl Drop for Descriptor {
    fn drop(&mut self) {
        if let Some(file) = self.file.take() {
            let close = self.lane.close.clone();
            let reservation = self.reservation.take();
            self.lane.cleanup.run(move || {
                let _ = close(OwnedFd::from(file));
                drop(reservation);
            });
        }
    }
}

/// How the host opens a local file the user chose.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OpenMode {
    Read,
    ReadWrite,
}

/// A local file the kernel asks the host to create.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CreateKind {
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
    /// Requires a host finish receipt for a copy or a retained error channel.
    pub adapted: bool,
    pub actual_tree: Option<String>,
    pub size: Option<u64>,
    pub modified: Option<i64>,
}

/// Local files for one root. `read` groups the private copies of one read so
/// that the host keeps only the one the result names. The caller reserves
/// what the descriptor will hold.
pub trait Local: Send + Sync + 'static {
    fn create(
        &self,
        kind: CreateKind,
        read: u64,
        reservation: Reservation,
    ) -> impl Future<Output = Result<Opened, FileError>> + Send;
}

/// The local files of one root, asked of its host. A descriptor comes back
/// only through the ledger action that converts the offer of its own request.
#[derive(Clone)]
pub struct HostFiles {
    pub port: Port,
    pub root: OperationId,
    pub lane: Lane,
}
impl HostFiles {
    pub(super) async fn receive(
        &self,
        request: HostRequest,
        reservation: Reservation,
    ) -> Result<Opened, FileError> {
        let other = FileError::Local {
            kind: LocalRefusal::Other,
        };
        let (answer, mut child) = self
            .port
            .ask(self.root, request)
            .await
            .map_err(|e| match e {
                SshError::Cancelled => FileError::Cancelled,
                _ => other.clone(),
            })?;
        let HostAnswer::File {
            resource,
            fd,
            uri,
            token,
            seekable,
            syncable,
            adapted,
            actual_tree,
            size,
            modified,
        } = answer
        else {
            return Err(match answer {
                HostAnswer::Refused { reason } => FileError::Local { kind: reason },
                _ => other,
            });
        };
        // SAFETY: `ask` returns only an answer the ledger accepted and
        // delivered for `child.op`, whose offer names `resource`.
        let handoff = unsafe { Handoff::new(child.op, resource, fd) }.ok_or(other)?;
        let descriptor = self
            .port
            .adopt(handoff, reservation, self.lane.clone())
            .await
            .map_err(|_| FileError::Gone)?
            .ok_or(FileError::Cancelled)?;
        child.armed = false;
        Ok(Opened {
            descriptor,
            resource,
            uri,
            token,
            seekable,
            syncable,
            adapted,
            actual_tree,
            size,
            modified,
        })
    }
}
impl Local for HostFiles {
    async fn create(
        &self,
        kind: CreateKind,
        read: u64,
        reservation: Reservation,
    ) -> Result<Opened, FileError> {
        self.receive(HostRequest::FileCreate { kind, read }, reservation)
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        control::{Decision, Notice, RequestId},
        executor::{Phase, Pools},
        files::registry::{Kind, Registry},
        platform::{Child, HostAnswer, HostRequest},
        port::{Port, SystemClock},
    };
    use std::os::{fd::IntoRawFd, unix::net::UnixStream};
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

    /// A descriptor this test owns, as the host's detached one would be.
    fn handoff(op: OperationId, resource: u64) -> (Handoff, RawFd) {
        let (a, _) = UnixStream::pair().unwrap();
        let fd = a.into_raw_fd();
        // SAFETY: `fd` was just detached here; this test closes it unless the
        // kernel adopts it.
        let fd = (unsafe { HostFd::detached(fd) }, fd);
        // SAFETY: only `adopt` binds a handoff to an offer in these tests.
        (unsafe { Handoff::new(op, resource, fd.0) }.unwrap(), fd.1)
    }

    /// Records each closed number, then really closes it.
    fn recording(pools: &Pools, limit: usize) -> (Lane, mpsc::UnboundedReceiver<RawFd>) {
        let (closing, closes) = mpsc::unbounded_channel::<RawFd>();
        let lane = Lane::with(
            pools.cleanup().clone(),
            limit,
            Arc::new(move |fd: OwnedFd| {
                use std::os::fd::AsRawFd;
                closing.send(fd.as_raw_fd()).unwrap();
                drop(fd);
                Ok(())
            }),
        );
        (lane, closes)
    }

    #[test]
    fn a_handoff_closes_only_a_descriptor_it_was_given() {
        use std::io::Read;
        // Given up by a Rust host and never adopted: dropping it closes it.
        let (a, mut peer) = UnixStream::pair().unwrap();
        peer.set_nonblocking(true).unwrap();
        drop(HostFd::from(OwnedFd::from(a)));
        assert_eq!(
            peer.read(&mut [0u8]).ok(),
            Some(0),
            "an owned descriptor leaked"
        );
        // A detached number stays with its host.
        let (a, mut peer) = UnixStream::pair().unwrap();
        let fd = a.into_raw_fd();
        // SAFETY: this test is the host and closes `fd` below.
        drop(unsafe { HostFd::detached(fd) });
        peer.set_nonblocking(true).unwrap();
        let open = peer.read(&mut [0u8]).unwrap_err().kind() == io::ErrorKind::WouldBlock;
        assert!(open, "a detached descriptor was closed");
        // SAFETY: the peer saw no end, so `fd` still names this socket.
        drop(unsafe { OwnedFd::from_raw_fd(fd) });
    }

    #[test]
    fn a_handoff_carries_any_open_descriptor_number() {
        assert!(carries(5, 0));
        assert!(!carries(5, -1));
        assert!(!carries(0, 3));
    }

    #[tokio::test(start_paused = true)]
    async fn a_descriptor_has_exactly_one_owner() {
        crate::files::fake::bounded(check_handoffs()).await;
    }

    async fn check_handoffs() {
        let port = Port::start(
            &Handle::current(),
            12,
            Arc::new(SystemClock(tokio::time::Instant::now())),
        );
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let (lane, mut closes) = recording(&pools, 8);
        let owner = Owner::default();
        let mut seen = Vec::new();
        let mut requests = Vec::new();

        // Adoption converts the offer: no Release, and one close.
        let (mut child, id) = offer(&port, 5, &mut seen).await;
        let (handed, fd) = handoff(child.op, 5);
        let reservation = lane.reserve(&owner).unwrap();
        let descriptor = port
            .adopt(handed, reservation, lane.clone())
            .await
            .unwrap()
            .unwrap();
        child.armed = false;
        drop(child);
        drop(descriptor);
        settle(&pools).await;
        assert_eq!(closes.try_recv().ok(), Some(fd));
        drain(&port, &mut seen).await;
        assert_eq!(released(&seen, id), 0);
        requests.push(id);

        // Converted, but the waiter is gone before the ledger answers it.
        let (child, id) = offer(&port, 6, &mut seen).await;
        let (handed, fd) = handoff(child.op, 6);
        {
            let reservation = lane.reserve(&owner).unwrap();
            let mut adopting = Box::pin(port.adopt(handed, reservation, lane.clone()));
            let polled = adopting
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop()));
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
        let (handed, fd) = handoff(child.op, 7);
        {
            let reservation = lane.reserve(&owner).unwrap();
            let mut adopting = Box::pin(port.adopt(handed, reservation, lane.clone()));
            let polled = adopting
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop()));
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

        // A handoff naming another resource is not this offer's: the host keeps it.
        let (child, id) = offer(&port, 8, &mut seen).await;
        let (handed, fd) = handoff(child.op, 9);
        let reservation = lane.reserve(&owner).unwrap();
        assert!(
            port.adopt(handed, reservation, lane.clone())
                .await
                .unwrap()
                .is_none()
        );
        drop(child);
        drain(&port, &mut seen).await;
        assert_eq!(released(&seen, id), 1);
        // SAFETY: the host closes what it still owns.
        drop(unsafe { <OwnedFd as std::os::fd::FromRawFd>::from_raw_fd(fd) });
        requests.push(id);

        // Closed after the answer and before adoption: the host keeps it.
        let (child, id) = offer(&port, 10, &mut seen).await;
        port.cancel(child.op).await.unwrap();
        let (handed, fd) = handoff(child.op, 10);
        let reservation = lane.reserve(&owner).unwrap();
        assert!(
            port.adopt(handed, reservation, lane.clone())
                .await
                .unwrap()
                .is_none()
        );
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
        assert!(matches!(
            order.as_slice(),
            [Notice::Release { .. }, Notice::Terminal { .. }]
        ));
        // SAFETY: the host closes what it still owns.
        drop(unsafe { <OwnedFd as std::os::fd::FromRawFd>::from_raw_fd(fd) });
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
            port.host_answer(
                id,
                HostAnswer::Relay {
                    resource: 11,
                    port: 1
                }
            )
            .await
            .unwrap(),
            Decision::Rejected
        );
        drain(&port, &mut seen).await;
        assert!(seen.contains(&Notice::Handoff {
            id,
            resource: 11,
            accepted: false
        }));
        requests.push(id);

        // Every request returns its slot once disposed; no reservation is left.
        settle(&pools).await;
        assert!(closes.try_recv().is_err());
        for id in requests {
            assert!(port.dispose(id.owner).await.unwrap(), "{id:?}");
            assert_eq!(port.operation(id.owner).await.unwrap(), None);
        }
        owner.revoke();
        assert_eq!(owner.phase(), Phase::Reclaimed);
    }

    #[tokio::test(start_paused = true)]
    async fn a_created_file_comes_back_through_its_own_request() {
        crate::files::fake::bounded(create_through_host()).await;
    }

    async fn create_through_host() {
        let port = Port::start(
            &Handle::current(),
            12,
            Arc::new(SystemClock(tokio::time::Instant::now())),
        );
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let (lane, mut closes) = recording(&pools, 8);
        let owner = Owner::default();
        let files = HostFiles {
            port: port.clone(),
            root: ROOT,
            lane: lane.clone(),
        };
        let mut seen = Vec::new();
        // Answers the next request with `answer`, once it saw the request.
        async fn host(
            port: &Port,
            seen: &mut Vec<Notice>,
            answer: impl FnOnce(RequestId, HostRequest) -> HostAnswer,
        ) -> RequestId {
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
            let (request, _) = port.host_request(id).await.unwrap().unwrap();
            let decision = port.host_answer(id, answer(id, request)).await.unwrap();
            assert_eq!(decision, Decision::Accepted);
            id
        }

        let creating = tokio::spawn({
            let files = files.clone();
            let reservation = lane.reserve(&owner).unwrap();
            async move {
                files
                    .create(CreateKind::Shared { name: "a".into() }, 7, reservation)
                    .await
            }
        });
        let (ours, mut peer) = UnixStream::pair().unwrap();
        peer.set_nonblocking(true).unwrap();
        let fd = std::os::fd::AsRawFd::as_raw_fd(&ours);
        let handed = HostFd::from(OwnedFd::from(ours));
        let id = host(&port, &mut seen, |id, request| {
            assert!(matches!(
                request,
                HostRequest::FileCreate {
                    kind: CreateKind::Shared { .. },
                    read: 7
                }
            ));
            HostAnswer::File {
                resource: id.owner.serial,
                fd: handed,
                uri: "u".into(),
                token: 3,
                seekable: false,
                syncable: false,
                adapted: false,
                actual_tree: None,
                size: None,
                modified: None,
            }
        })
        .await;
        let opened = creating.await.unwrap().unwrap();
        assert_eq!(
            (opened.resource, opened.token, opened.uri.as_str()),
            (id.owner.serial, 3, "u")
        );
        std::io::Write::write_all(&mut opened.descriptor.file(), b"x").unwrap();
        let mut byte = [0u8];
        std::io::Read::read_exact(&mut peer, &mut byte).unwrap();
        assert_eq!(&byte, b"x");
        drop(opened);
        settle(&pools).await;
        assert_eq!(closes.try_recv().ok(), Some(fd));
        drain(&port, &mut seen).await;
        assert_eq!(released(&seen, id), 0);

        // A refusal hands nothing over.
        let refused = tokio::spawn({
            let files = files.clone();
            let reservation = lane.reserve(&owner).unwrap();
            async move {
                files
                    .create(CreateKind::Shared { name: "b".into() }, 8, reservation)
                    .await
                    .err()
            }
        });
        host(&port, &mut seen, |_, _| HostAnswer::Refused {
            reason: LocalRefusal::Busy,
        })
        .await;
        assert_eq!(
            refused.await.unwrap(),
            Some(FileError::Local {
                kind: LocalRefusal::Busy
            })
        );
        settle(&pools).await;
        assert!(closes.try_recv().is_err());
    }

    #[tokio::test]
    async fn a_root_keeps_its_quota_until_its_descriptor_is_closed() {
        use std::time::Duration;
        const LIMIT: Duration = Duration::from_secs(10);

        // Sample the budget synchronously at the wake. By the time the
        // draining task runs again the close could have returned its slot.
        struct OnReclaim(Arc<Semaphore>, mpsc::UnboundedSender<usize>);
        impl std::task::Wake for OnReclaim {
            fn wake(self: Arc<Self>) {
                self.1.send(self.0.available_permits()).unwrap();
            }
        }

        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let (lane, mut closes) = recording(&pools, 1);
        let files = Registry::default();
        let owner = files.admit(ROOT, Kind::Page, None).unwrap();
        let reservation = lane.reserve(&owner).unwrap();
        let (a, _) = UnixStream::pair().unwrap();
        let fd = std::os::fd::AsRawFd::as_raw_fd(&a);
        let descriptor = Descriptor::adopt(OwnedFd::from(a), reservation, lane.clone());
        // The budget is spent until that descriptor is closed.
        assert_eq!(lane.reserve(&Owner::default()).err(), Some(FileError::Busy));
        // A stuck close holds the lane.
        let (open, gate) = std::sync::mpsc::channel::<()>();
        pools.cleanup().run(move || {
            gate.recv_timeout(LIMIT).expect("close gate never opened");
        });
        drop(descriptor);
        files.cancel(ROOT);
        assert_eq!(owner.phase(), Phase::WorkersExited);
        let (send, mut observed) = mpsc::unbounded_channel();
        let wake = Waker::from(Arc::new(OnReclaim(lane.budget.clone(), send)));
        let draining = files.drain(ROOT);
        tokio::pin!(draining);
        assert!(
            draining
                .as_mut()
                .poll(&mut Context::from_waker(&wake))
                .is_pending()
        );
        open.send(()).unwrap();
        tokio::time::timeout(LIMIT, async {
            assert_eq!(observed.recv().await, Some(1));
            assert!(draining.await);
        })
        .await
        .expect("descriptor did not release its root");
        assert_eq!(closes.try_recv().ok(), Some(fd));
        assert!(closes.try_recv().is_err());
        assert!(lane.reserve(&Owner::default()).is_ok());
    }

    #[tokio::test(start_paused = true)]
    async fn a_failed_close_fails_the_write() {
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let owner = Owner::default();
        let lane = Lane::with(
            pools.cleanup().clone(),
            2,
            Arc::new(|fd: OwnedFd| {
                drop(fd);
                Err(io::Error::other("injected"))
            }),
        );
        let (a, _) = UnixStream::pair().unwrap();
        let descriptor = Descriptor::adopt(
            OwnedFd::from(a),
            lane.reserve(&owner).unwrap(),
            lane.clone(),
        );
        assert!(descriptor.close(false).is_err());
        let lane = Lane::new(pools.cleanup().clone());
        let (a, _) = UnixStream::pair().unwrap();
        let descriptor = Descriptor::adopt(OwnedFd::from(a), lane.reserve(&owner).unwrap(), lane);
        assert!(descriptor.close(false).is_ok());
        owner.revoke();
        assert_eq!(owner.phase(), Phase::Reclaimed);
    }
}
