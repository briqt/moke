// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A file page: one lazily dialed connection and serial jobs. Every job keeps
//! its own retry rule: browsing reconnects once, a first connect, an export
//! and a probe never do, and a change may reconnect for its read-only
//! precheck but runs once. Closing revokes admission first: queued work never
//! starts, a running change is driven to its classified end and its result
//! kept by serial, and the connection is aborted.
use super::{
    fault::{Dialed, FileError, refused},
    local::{CreateKind, Lane, Local, Opened},
    registry::{Claim, Retained},
    remote::{Connection, Connector, Remote, RemoteFile, Stop, connect_expecting},
};
use crate::executor::{Owner, Phase, Pools, Rejection, Work};
use moke_domain::{
    EntryKind, PreviewFormat, PreviewRead, TransferDigest, entry_kind, join_remote_path,
    normalize_remote_path, permissions_text, plan_preview, remote_name, safe_entry_name,
    stands_for_directory, trim_entry_name, valid_entry_name,
};
use moke_ssh::{
    HostKeys, IoKind, SftpAttrs, SshError,
    save::{SaveEvidence, SaveRequest, SaveResult},
};
use std::{
    io::Write as _,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
use tokio::{
    sync::{mpsc, oneshot, watch},
    time::timeout,
};

const READ: u32 = 1;
const WRITE: u32 = 2;
const CREAT: u32 = 8;
const EXCL: u32 = 32;
/// A short cooperative interval for small reads.
const BUFFER: u32 = 32 * 1024;
/// One pipelined read of a file that is only compared.
const CHECK_BATCH: u64 = 512 * 1024;
pub const MAX_DELETE_DEPTH: usize = 64;
const NO_SUCH_FILE: u32 = 2;
const FAILURE: u32 = 4;
const FILE_ALREADY_EXISTS: u32 = 11;
const QUEUE: usize = 16;
/// How long the precheck of a change waits on a connection an earlier job
/// left, which may have died without a sign.
const REUSED_CHECK: Duration = Duration::from_secs(10);

/// One entry of a listing.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Entry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_link: bool,
    pub size: i64,
    pub mtime: i64,
    pub permissions: String,
    /// As the server told it, the entry's type included.
    pub mode: Option<u32>,
}

/// A directory as it was listed. A link on the way to it that is pointed
/// elsewhere, before or during a change, takes nothing along.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Directory {
    /// The path it was asked for by, which it is shown with.
    pub path: String,
    /// The path what it holds is changed below: its own, free of links, where
    /// that surely names the same directory, otherwise `path`.
    pub own: String,
    /// Where its server says that `path` leads, or `None` if it does not say.
    /// Nothing is changed once it says another place.
    pub leads: Option<String>,
}
impl Directory {
    /// Where the entry `name` is changed.
    fn entry(&self, name: &str) -> String {
        join_remote_path(&self.own, name)
    }
    /// The path the entry `name` is shown with.
    fn shown(&self, name: &str) -> String {
        join_remote_path(&self.path, name)
    }

    /// The answer to `question` about something in it, if its path still
    /// leads to it. Both are asked at once.
    async fn look<R: Remote, T>(
        &self,
        remote: &R,
        question: impl Future<Output = Result<T, FileError>>,
    ) -> Result<T, FileError> {
        let Some(leads) = &self.leads else {
            return question.await;
        };
        let (now, answer) = tokio::join!(remote.canonicalize(&self.path), question);
        match now {
            Ok(now) if now == *leads => answer,
            Err(error) if !refused(&error) => Err(operation(error)),
            // It leads elsewhere, or its server does not tell any more.
            Ok(_) | Err(_) => Err(FileError::Stale),
        }
    }

    /// Asked before each step of a deletion that takes many: whether it still
    /// goes on in here. Below its own path it does. Where `path` has to do, a
    /// link on the way may be pointed elsewhere at any time, and this costs a
    /// round trip. One that is turned after the answer is not noticed, nor is
    /// anything on a server that does not say where a path leads.
    async fn hold<R: Remote>(&self, remote: &R) -> Result<(), FileError> {
        if self.leads.as_ref() == Some(&self.own) {
            return Ok(());
        }
        let held = self.look(remote, async { Ok(()) }).await;
        held.map_err(partly_deleted)
    }
}

/// What a directory holds and who said so.
#[derive(Debug, PartialEq, Eq)]
pub struct Listing {
    pub directory: Directory,
    pub entries: Vec<Entry>,
    pub server: HostKeys,
}

/// The identity a resumable transfer compares.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Stat {
    pub size: i64,
    pub mtime: i64,
    pub is_dir: bool,
}

/// What the viewer and the editor know about a file. A link that its server
/// cannot resolve for saving still previews, without evidence.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Snapshot {
    pub path: String,
    pub attrs: SftpAttrs,
    pub link: bool,
    pub evidence: Option<SaveEvidence>,
    /// Who said so. What is read of the file comes from there as well.
    pub server: HostKeys,
}
impl Snapshot {
    pub fn size(&self) -> i64 {
        self.attrs.size.map_or(-1, |s| s as i64)
    }
    pub fn is_dir(&self) -> bool {
        entry_kind(self.attrs.mode) == EntryKind::Directory
    }
}

#[derive(Debug)]
pub enum Preview {
    Confirm {
        snapshot: Snapshot,
        format: PreviewFormat,
        soft: i64,
        text: bool,
    },
    OversizedText {
        snapshot: Snapshot,
        hard: i64,
    },
    OversizedMedia {
        snapshot: Snapshot,
        format: PreviewFormat,
        hard: i64,
    },
    Binary {
        snapshot: Snapshot,
    },
    /// Editable text, read into memory; `size` is the length read.
    Text {
        snapshot: Snapshot,
        format: PreviewFormat,
        size: i64,
        bytes: Vec<u8>,
    },
    /// A private copy the host receives by `token`.
    Stored {
        snapshot: Snapshot,
        format: PreviewFormat,
        size: i64,
        token: u64,
        text: bool,
    },
}

#[derive(Debug)]
pub struct Tail {
    pub snapshot: Snapshot,
    pub offset: i64,
    pub bytes: Vec<u8>,
}

/// Progress of the latest content read.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Progress {
    pub read: u64,
    pub loaded: i64,
    pub total: i64,
}

/// A change to the remote file system, kept by the caller's serial. All but a
/// save are made in a directory that was listed, while its path leads there.
pub enum Change {
    Mkdir {
        dir: Directory,
        name: String,
    },
    Create {
        dir: Directory,
        name: String,
    },
    Rename {
        dir: Directory,
        current: String,
        name: String,
    },
    /// Deletes the entry itself, a real directory with all it holds.
    Delete {
        dir: Directory,
        name: String,
        /// What it was listed with.
        mode: Option<u32>,
    },
    Save {
        request: SaveRequest,
        /// The connection of the question this save answers. It is sent
        /// over no other, and none is made for it.
        answers: Option<u64>,
    },
}

#[derive(Debug)]
pub enum Changed {
    Done,
    /// The entry's path after a rename.
    Path(String),
    Created(Snapshot),
    Exists,
    /// A typed name failed validation before any request.
    Invalid,
    Saved {
        result: SaveResult,
        /// The digest of the file a check found, for the question that
        /// follows. A save that writes never reads the file.
        content: Option<[u8; 32]>,
        /// The connection it ran on, for the answer to its question.
        connection: u64,
    },
}

pub type Kept = Arc<Result<Changed, FileError>>;

type Reply<T> = oneshot::Sender<Result<T, FileError>>;

enum Job {
    Connect(Reply<()>),
    Home(Reply<String>),
    Canonicalize(String, Reply<String>),
    List(String, Reply<Listing>),
    Stat(String, Reply<Option<Stat>>),
    Inspect(Directory, String, HostKeys, Reply<Option<SftpAttrs>>),
    Snapshot(String, Reply<Snapshot>),
    Preview {
        path: String,
        confirmed: bool,
        read: u64,
        server: Option<HostKeys>,
        reply: Reply<Preview>,
    },
    Tail(String, Option<HostKeys>, Reply<Tail>),
    Export {
        path: String,
        name: String,
        read: u64,
        server: HostKeys,
        reply: Reply<u64>,
    },
    Probe(String, Reply<Option<String>>),
    Change {
        serial: u64,
        server: HostKeys,
        change: Change,
    },
}

impl Job {
    /// A read whose requester left before it started is skipped.
    fn abandoned(&self) -> bool {
        match self {
            Self::Connect(r) => r.is_closed(),
            Self::Probe(_, r) => r.is_closed(),
            Self::Home(r) => r.is_closed(),
            Self::Canonicalize(_, r) => r.is_closed(),
            Self::List(_, r) => r.is_closed(),
            Self::Stat(_, r) => r.is_closed(),
            Self::Inspect(_, _, _, r) => r.is_closed(),
            Self::Snapshot(_, r) => r.is_closed(),
            Self::Preview { reply, .. } => reply.is_closed(),
            Self::Tail(_, _, r) => r.is_closed(),
            Self::Export { reply, .. } => reply.is_closed(),
            Self::Change { .. } => false,
        }
    }
}

/// The requester of one streaming job. [Actor::streaming] marks it left;
/// its signal also stops a dial the job started.
struct Leave<'a> {
    signal: watch::Sender<bool>,
    /// Whether the requester is gone, before the mark.
    gone: &'a (dyn Fn() -> bool + Sync),
}
impl<'a> Leave<'a> {
    fn new(gone: &'a (dyn Fn() -> bool + Sync)) -> Self {
        Self {
            signal: watch::Sender::new(false),
            gone,
        }
    }
    /// Checked between steps of the job.
    fn left(&self) -> bool {
        *self.signal.borrow()
    }
    /// Checked before a connection is used and before a retry.
    fn active(&self) -> bool {
        !self.left() && !(self.gone)()
    }
    fn mark(&self) {
        self.signal.send_replace(true);
    }
    fn stop(&self) -> Stop {
        Stop::on(self.signal.subscribe())
    }
    async fn wait(&self) {
        self.stop().wait().await
    }
}

/// The handle of one page. Closing and draining go through its root.
pub struct Page {
    owner: Owner,
    jobs: mpsc::Sender<Job>,
    kept: Arc<Mutex<Retained<Kept>>>,
    notice: Arc<Mutex<Option<String>>>,
    progress: watch::Receiver<Progress>,
}

impl Page {
    /// Starts the page of `owner`. `notice` is where its dialer records a
    /// trusted host key's notice.
    pub fn open<C: Connector, L: Local>(
        owner: Owner,
        connector: C,
        local: L,
        lane: Lane,
        pools: &'static Pools,
        notice: Arc<Mutex<Option<String>>>,
        handle: &tokio::runtime::Handle,
    ) -> Result<Self, FileError> {
        let worker = owner.enter().ok_or(FileError::Gone)?;
        let (jobs, rx) = mpsc::channel(QUEUE);
        let kept = Arc::new(Mutex::new(Retained::default()));
        let (progressed, progress) = watch::channel(Progress::default());
        let actor = Actor {
            owner: owner.clone(),
            connector,
            local,
            lane,
            pools,
            link: Mutex::new(None),
            dial_host: AtomicBool::new(false),
            kept: kept.clone(),
            progress: progressed,
        };
        handle.spawn(async move {
            let _worker = worker;
            actor.run(rx).await;
        });
        Ok(Self {
            owner,
            jobs,
            kept,
            notice,
            progress,
        })
    }

    fn open_page(&self) -> bool {
        self.owner.phase() == Phase::Open
    }

    /// A closed page takes no new job; kept results stay readable.
    async fn ask<T>(&self, job: impl FnOnce(Reply<T>) -> Job) -> Result<T, FileError> {
        if !self.open_page() {
            return Err(FileError::Gone);
        }
        let (tx, rx) = oneshot::channel();
        self.jobs.try_send(job(tx)).map_err(|e| match e {
            mpsc::error::TrySendError::Full(_) => FileError::Busy,
            mpsc::error::TrySendError::Closed(_) => FileError::Gone,
        })?;
        rx.await.map_err(|_| FileError::Gone)?
    }
    /// Connects once without retrying a failed handshake.
    pub async fn connect(&self) -> Result<(), FileError> {
        self.ask(Job::Connect).await
    }
    pub async fn home(&self) -> Result<String, FileError> {
        self.ask(Job::Home).await
    }
    pub async fn canonicalize(&self, path: String) -> Result<String, FileError> {
        self.ask(|r| Job::Canonicalize(path, r)).await
    }
    pub async fn list(&self, path: String) -> Result<Listing, FileError> {
        self.ask(|r| Job::List(path, r)).await
    }
    pub async fn stat(&self, path: String) -> Result<Option<Stat>, FileError> {
        self.ask(|r| Job::Stat(path, r)).await
    }
    /// The entry `name` of `dir` itself, not a link's target, or `None` when
    /// missing. Only `server` is asked, where a file is about to be put.
    pub async fn inspect(
        &self,
        dir: Directory,
        name: String,
        server: HostKeys,
    ) -> Result<Option<SftpAttrs>, FileError> {
        self.ask(|r| Job::Inspect(dir, name, server, r)).await
    }
    pub async fn snapshot(&self, path: String) -> Result<Snapshot, FileError> {
        self.ask(|r| Job::Snapshot(path, r)).await
    }
    /// `read` groups the private copies this read creates.
    pub async fn preview(
        &self,
        path: String,
        confirmed: bool,
        read: u64,
        server: Option<HostKeys>,
    ) -> Result<Preview, FileError> {
        self.ask(|reply| Job::Preview {
            path,
            confirmed,
            read,
            server,
            reply,
        })
        .await
    }
    pub async fn tail(&self, path: String, server: Option<HostKeys>) -> Result<Tail, FileError> {
        self.ask(|r| Job::Tail(path, server, r)).await
    }
    /// Copies a file into a private copy named `name`; returns its token. It
    /// is read from `server`, where it was found, and nobody else.
    pub async fn export(
        &self,
        path: String,
        name: String,
        read: u64,
        server: HostKeys,
    ) -> Result<u64, FileError> {
        self.ask(|reply| Job::Export {
            path,
            name,
            read,
            server,
            reply,
        })
        .await
    }
    /// Standard output of `command` on this page's connection, if it
    /// succeeded.
    pub async fn probe(&self, command: String) -> Result<Option<String>, FileError> {
        self.ask(|r| Job::Probe(command, r)).await
    }
    /// Runs `change` once for `serial`; a repeated serial returns the kept
    /// result instead of running again. `server` is who showed what is
    /// changed. The change is made there and nowhere else.
    pub async fn change(
        &self,
        serial: u64,
        server: HostKeys,
        change: Change,
    ) -> Result<Kept, FileError> {
        if !self.open_page() {
            return self.outcome(serial).await.ok_or(FileError::Gone);
        }
        let claim = self.kept.lock().unwrap().claim(serial);
        match claim {
            Claim::Done(kept) => return Ok(kept),
            Claim::Wait(rx) => return rx.await.map_err(|_| FileError::Gone),
            Claim::Busy => return Err(FileError::Busy),
            Claim::Run => {}
        }
        let job = Job::Change {
            serial,
            server,
            change,
        };
        if let Err(e) = self.jobs.try_send(job) {
            let refused = match e {
                mpsc::error::TrySendError::Full(_) => FileError::Busy,
                mpsc::error::TrySendError::Closed(_) => FileError::Gone,
            };
            self.kept
                .lock()
                .unwrap()
                .finish(serial, Arc::new(Err(refused.clone())));
            return Err(refused);
        }
        self.outcome(serial).await.ok_or(FileError::Gone)
    }
    /// The kept result of `serial`, waiting while it runs.
    pub async fn outcome(&self, serial: u64) -> Option<Kept> {
        let kept = self.kept.lock().unwrap().outcome(serial)?;
        match kept {
            Claim::Done(kept) => Some(kept),
            Claim::Wait(rx) => rx.await.ok(),
            Claim::Run | Claim::Busy => None,
        }
    }
    pub fn ack(&self, serial: u64) -> bool {
        self.kept.lock().unwrap().ack(serial)
    }
    /// Takes the notice of the last dial, once.
    pub fn notice(&self) -> Option<String> {
        self.notice.lock().unwrap().take()
    }
    pub fn progress(&self) -> watch::Receiver<Progress> {
        self.progress.clone()
    }
}

struct Actor<C: Connector, L> {
    owner: Owner,
    connector: C,
    local: L,
    /// Reserves each private copy's root resource and descriptor slot.
    lane: Lane,
    pools: &'static Pools,
    link: Mutex<Option<Connection<C::Remote>>>,
    /// Whether the host failed the last dial with a reason of its own.
    dial_host: AtomicBool,
    kept: Arc<Mutex<Retained<Kept>>>,
    progress: watch::Sender<Progress>,
}

fn operation(error: SshError) -> FileError {
    FileError::operation(error)
}

impl<C: Connector, L: Local> Actor<C, L> {
    async fn run(&self, mut rx: mpsc::Receiver<Job>) {
        loop {
            let job = tokio::select! {
                biased;
                _ = self.owner.cancelled() => break,
                job = rx.recv() => match job {
                    Some(job) => job,
                    None => break,
                },
            };
            if job.abandoned() {
                continue;
            }
            let serve = self.serve(job);
            tokio::pin!(serve);
            let mut retired = false;
            loop {
                tokio::select! {
                    _ = &mut serve => break,
                    // Driven to its end on an aborted connection.
                    _ = self.owner.cancelled(), if !retired => {
                        retired = true;
                        self.retire();
                    }
                }
            }
        }
        // A sender that already holds a slot may still deliver after the
        // close: every accepted change ends with a result, none runs.
        rx.close();
        while let Some(job) = rx.recv().await {
            if let Job::Change { serial, .. } = job {
                self.keep(serial, Err(FileError::Gone));
            }
        }
        self.retire();
    }

    fn open(&self) -> bool {
        self.owner.phase() == Phase::Open
    }
    fn retire(&self) {
        drop(self.link.lock().unwrap().take());
    }
    fn keep(&self, serial: u64, result: Result<Changed, FileError>) {
        self.kept.lock().unwrap().finish(serial, Arc::new(result));
    }

    /// The page's connection, dialing one if needed. A dial that `stop`
    /// asked to end is cancelled, and a connection it made is closed before
    /// it is installed.
    async fn client(&self, stop: &Stop) -> Result<Arc<C::Remote>, FileError> {
        self.client_of(stop, None).await
    }

    /// [Self::client], leading to `server` when there is one. A dial made
    /// here turns away from any other before it logs in. What is connected
    /// already was perhaps dialed for another job, so the connection is
    /// asked in any case, and one that leads elsewhere is let go: the next
    /// dial may find the right server at the address again.
    async fn client_of(
        &self,
        stop: &Stop,
        server: Option<&HostKeys>,
    ) -> Result<Arc<C::Remote>, FileError> {
        if !self.open() {
            return Err(FileError::Gone);
        }
        let held = self.link.lock().unwrap().as_ref().map(Connection::remote);
        let remote = match held {
            Some(remote) => remote,
            None => match connect_expecting(&self.owner, &self.connector, stop, server).await {
                Err(_) if stop.requested() => return Err(FileError::Cancelled),
                Ok(connection) => {
                    self.dial_host.store(false, Ordering::Release);
                    let remote = connection.remote();
                    *self.link.lock().unwrap() = Some(connection);
                    remote
                }
                Err(Dialed {
                    error: SshError::OtherHostKey,
                    ..
                }) => return Err(FileError::OtherServer),
                Err(Dialed { error, host, dial }) => {
                    self.dial_host.store(host, Ordering::Release);
                    return Err(FileError::Connect { error, dial });
                }
            },
        };
        if server.is_some_and(|s| !s.same_servers(&remote.host_keys())) {
            self.retire();
            return Err(FileError::OtherServer);
        }
        Ok(remote)
    }

    /// The connection the next job would use without dialing.
    fn connected(&self) -> Option<u64> {
        self.link.lock().unwrap().as_ref().map(Connection::number)
    }

    fn retryable(&self, error: &FileError, active: &(dyn Fn() -> bool + Sync)) -> bool {
        self.open() && active() && error.browse_retry(self.dial_host.load(Ordering::Acquire))
    }

    /// Runs `work`, reconnecting once for a failure a new connection may fix.
    /// Work starts on a connection only while `active` holds.
    async fn browse<T, F, Fut>(
        &self,
        active: &(dyn Fn() -> bool + Sync),
        stop: &Stop,
        work: F,
    ) -> Result<T, FileError>
    where
        F: Fn(Arc<C::Remote>) -> Fut,
        Fut: Future<Output = Result<T, FileError>>,
    {
        self.browse_of(None, active, stop, work).await
    }

    /// [Self::browse] on `server` when there is one, and on no other.
    async fn browse_of<T, F, Fut>(
        &self,
        server: Option<&HostKeys>,
        active: &(dyn Fn() -> bool + Sync),
        stop: &Stop,
        work: F,
    ) -> Result<T, FileError>
    where
        F: Fn(Arc<C::Remote>) -> Fut,
        Fut: Future<Output = Result<T, FileError>>,
    {
        let attempt = async || {
            if !active() {
                return Err(FileError::Cancelled);
            }
            let remote = self.client_of(stop, server).await?;
            if !active() {
                return Err(FileError::Cancelled);
            }
            work(remote).await
        };
        match attempt().await {
            Err(error) if self.retryable(&error, active) => {
                self.retire();
                attempt().await
            }
            result => result,
        }
    }

    /// A read-only precheck that may reconnect once, then `mutate` once
    /// with what the precheck saw. Only the precheck is ever given up: it
    /// can be asked again elsewhere, whatever becomes of it. An answer to a
    /// question asked on connection `answers` goes over that one or not at
    /// all, and every change to `server` and no other.
    async fn change<T, V, P, PF, M, MF>(
        &self,
        answers: Option<u64>,
        server: &HostKeys,
        precheck: P,
        mutate: M,
    ) -> Result<T, FileError>
    where
        P: Fn(Arc<C::Remote>) -> PF,
        PF: Future<Output = Result<V, FileError>>,
        M: FnOnce(Arc<C::Remote>, V) -> MF,
        MF: Future<Output = Result<T, FileError>>,
    {
        if answers.is_some() && answers != self.connected() {
            return Err(FileError::OtherConnection);
        }
        let checked = async {
            let reused = self.connected().is_some();
            let remote = self.client_of(&Stop::default(), Some(server)).await?;
            let check = precheck(remote.clone());
            let seen = if reused {
                let late = SshError::Io {
                    kind: IoKind::Timeout,
                };
                let answer = timeout(REUSED_CHECK, check).await;
                answer.unwrap_or_else(|_| Err(operation(late)))?
            } else {
                check.await?
            };
            Ok((remote, seen))
        };
        let (remote, seen) = match checked.await {
            Ok(checked) => checked,
            Err(error) if self.retryable(&error, &|| true) => {
                self.retire();
                if answers.is_some() {
                    return Err(FileError::OtherConnection);
                }
                let remote = self.client_of(&Stop::default(), Some(server)).await?;
                let seen = precheck(remote.clone()).await?;
                (remote, seen)
            }
            Err(error) => return Err(error),
        };
        mutate(remote, seen).await
    }

    async fn serve(&self, job: Job) {
        match job {
            Job::Connect(reply) => {
                let _ = reply.send(self.client(&Stop::default()).await.map(|_| ()));
            }
            Job::Home(reply) => {
                let active = || !reply.is_closed();
                let result = self
                    .browse(&active, &Stop::default(), |r| async move {
                        r.canonicalize(".").await.map_err(operation)
                    })
                    .await;
                let _ = reply.send(result);
            }
            Job::Canonicalize(path, reply) => {
                let active = || !reply.is_closed();
                let result = self
                    .browse(&active, &Stop::default(), |r| {
                        let path = path.clone();
                        async move { r.canonicalize(&path).await.map_err(operation) }
                    })
                    .await;
                let _ = reply.send(result);
            }
            Job::List(path, reply) => {
                let active = || !reply.is_closed();
                let result = self
                    .browse(&active, &Stop::default(), |r| list(r, path.clone()))
                    .await;
                let _ = reply.send(result);
            }
            Job::Stat(path, reply) => {
                let active = || !reply.is_closed();
                let result = self
                    .browse(&active, &Stop::default(), |r| stat(r, path.clone()))
                    .await;
                let _ = reply.send(result);
            }
            Job::Inspect(dir, name, server, reply) => {
                let active = || !reply.is_closed();
                let path = dir.entry(&name);
                let (dir, path) = (&dir, &path);
                let result = self
                    .browse_of(Some(&server), &active, &Stop::default(), |r| async move {
                        dir.look(&*r, lstat_or_none(&*r, path)).await
                    })
                    .await;
                let _ = reply.send(result);
            }
            Job::Snapshot(path, reply) => {
                let active = || !reply.is_closed();
                let result = self
                    .browse(&active, &Stop::default(), |r| snapshot(r, path.clone()))
                    .await;
                let _ = reply.send(result);
            }
            Job::Preview {
                path,
                confirmed,
                read,
                server,
                reply,
            } => {
                let reply = Mutex::new(reply);
                let gone = || reply.lock().unwrap().is_closed();
                let leave = Leave::new(&gone);
                let work = self.preview(&path, confirmed, read, server.as_ref(), &leave);
                let result = self.streaming(&reply, &leave, work).await;
                self.deliver(reply, result);
            }
            Job::Tail(path, server, reply) => {
                let reply = Mutex::new(reply);
                let gone = || reply.lock().unwrap().is_closed();
                let leave = Leave::new(&gone);
                let active = || leave.active();
                let stop = leave.stop();
                let work = self.browse_of(server.as_ref(), &active, &stop, |r| {
                    tail(r, path.clone(), &leave)
                });
                let result = self.streaming(&reply, &leave, work).await;
                self.deliver(reply, result);
            }
            Job::Export {
                path,
                name,
                read,
                server,
                reply,
            } => {
                let reply = Mutex::new(reply);
                let gone = || reply.lock().unwrap().is_closed();
                let leave = Leave::new(&gone);
                let work = self.export(&path, name, read, &server, &leave);
                let result = self.streaming(&reply, &leave, work).await;
                self.deliver(reply, result);
            }
            Job::Probe(command, reply) => {
                let result = match self.client(&Stop::default()).await {
                    Ok(remote) => Ok(remote.exec(&command).await),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            Job::Change {
                serial,
                server,
                change,
            } => {
                let result = self.apply(&server, change).await;
                self.keep(serial, result);
            }
        }
    }

    async fn apply(&self, server: &HostKeys, change: Change) -> Result<Changed, FileError> {
        match change {
            Change::Mkdir { dir, name } => {
                if !valid_entry_name(&name) {
                    return Ok(Changed::Invalid);
                }
                let path = dir.entry(trim_entry_name(&name));
                self.change(
                    None,
                    server,
                    |r| {
                        let dir = dir.clone();
                        async move { dir.look(&*r, lstat(&*r, &dir.own)).await }
                    },
                    |r, _| async move {
                        r.mkdir(&path, None).await.map_err(operation)?;
                        Ok(Changed::Done)
                    },
                )
                .await
            }
            Change::Create { dir, name } => {
                if !valid_entry_name(&name) {
                    return Ok(Changed::Invalid);
                }
                let name = trim_entry_name(&name);
                let (path, shown) = (dir.entry(name), dir.shown(name));
                self.change(
                    None,
                    server,
                    |r| {
                        let dir = dir.clone();
                        async move { dir.look(&*r, lstat(&*r, &dir.own)).await }
                    },
                    |r, _| create(r, path, shown),
                )
                .await
            }
            Change::Rename { dir, current, name } => {
                // The name arrives trimmed, as the rename dialog checked it.
                if !safe_entry_name(&current)
                    || !valid_entry_name(&name)
                    || trim_entry_name(&name) != name
                {
                    return Ok(Changed::Invalid);
                }
                let (old, new, shown) = (dir.entry(&current), dir.entry(&name), dir.shown(&name));
                if old == new {
                    return Ok(Changed::Path(shown));
                }
                let source = old.clone();
                self.change(
                    None,
                    server,
                    move |r| {
                        let (dir, old) = (dir.clone(), source.clone());
                        async move { dir.look(&*r, lstat(&*r, &old)).await }
                    },
                    |r, _| async move {
                        r.rename(&old, &new, false).await.map_err(operation)?;
                        Ok(Changed::Path(shown))
                    },
                )
                .await
            }
            Change::Delete { dir, name, mode } => {
                if !safe_entry_name(&name) {
                    return Ok(Changed::Invalid);
                }
                let path = dir.entry(&name);
                let (listed, target) = (dir.clone(), path.clone());
                self.change(
                    None,
                    server,
                    move |r| {
                        let (dir, path) = (listed.clone(), target.clone());
                        async move {
                            let now = dir.look(&*r, lstat(&*r, &path)).await?;
                            // The user was asked about the type that was listed.
                            if same_type(mode, now.mode) {
                                Ok(())
                            } else {
                                Err(FileError::Stale)
                            }
                        }
                    },
                    |r, ()| async move {
                        if entry_kind(mode) == EntryKind::Directory {
                            delete_tree(&*r, &dir, path, 0).await?;
                        } else {
                            r.remove(&path).await.map_err(operation)?;
                        }
                        Ok(Changed::Done)
                    },
                )
                .await
            }
            Change::Save { request, answers } => {
                let path = request.path.clone();
                self.change(
                    answers,
                    server,
                    |r| {
                        let path = path.clone();
                        async move { lstat_or_none(&*r, &path).await.map(|_| ()) }
                    },
                    |r, _| async move {
                        let connection = self.connected().unwrap_or_default();
                        let review = request.review_only;
                        let result = r.save_text(request).await;
                        let content = match &result {
                            SaveResult::Conflict { observed, .. } if review => {
                                content_digest(&*r, observed).await
                            }
                            _ => None,
                        };
                        Ok(Changed::Saved {
                            result,
                            content,
                            connection,
                        })
                    },
                )
                .await
            }
        }
    }

    fn report(&self, read: u64, loaded: i64, total: i64) {
        self.progress.send_replace(Progress {
            read,
            loaded,
            total,
        });
    }

    async fn preview(
        &self,
        path: &str,
        confirmed: bool,
        read: u64,
        server: Option<&HostKeys>,
        leave: &Leave<'_>,
    ) -> Result<Preview, FileError> {
        let active = || leave.active();
        let stop = leave.stop();
        let snapshot = self
            .browse_of(server, &active, &stop, |r| snapshot(r, path.to_owned()))
            .await?;
        if snapshot.is_dir() {
            return Err(FileError::Directory);
        }
        // Each step may connect again. All of it is of one file, though.
        let server = Some(&snapshot.server);
        let name = remote_name(path);
        let size = snapshot.size();
        let plan = plan_preview(&name, size, confirmed, None);
        let text = match plan.read {
            PreviewRead::Confirm => {
                return Ok(Preview::Confirm {
                    snapshot,
                    format: plan.format,
                    soft: plan.soft_bytes,
                    text: false,
                });
            }
            PreviewRead::OversizedMedia => {
                return Ok(Preview::OversizedMedia {
                    snapshot,
                    format: plan.format,
                    hard: plan.hard_bytes,
                });
            }
            PreviewRead::StreamMedia => false,
            PreviewRead::Probe => {
                let probed = self
                    .browse_of(server, &active, &stop, |r| {
                        let snapshot = snapshot.clone();
                        async move {
                            with_file(&*r, path, |file| {
                                probe_text(file, snapshot, confirmed, read, self, leave)
                            })
                            .await
                        }
                    })
                    .await;
                match probed {
                    Ok(Some(preview)) => return Ok(preview),
                    Ok(None) => true,
                    Err(error) => {
                        if matches!(error, FileError::Cancelled) {
                            self.retire();
                        }
                        return Err(error);
                    }
                }
            }
            _ => {
                return Err(operation(SshError::Protocol {
                    reason: "unexpected preview plan".into(),
                }));
            }
        };
        // Each pass writes a new private copy; a failed pass's copy is
        // closed here and never named to the host.
        let stored = self
            .browse_of(server, &active, &stop, |r| {
                let format = plan.format;
                async move {
                    let reservation = self.lane.reserve(&self.owner)?;
                    let opened = self
                        .local
                        .create(CreateKind::Cache { format }, read, reservation)
                        .await?;
                    let token = opened.token;
                    let written = with_file(&*r, path, |file| {
                        self.stream(file, opened, Some(plan.hard_bytes), read, size, leave)
                    })
                    .await?;
                    Ok(written.map(|w| (w, token)))
                }
            })
            .await;
        match stored {
            Ok(None) if text => Ok(Preview::OversizedText {
                snapshot,
                hard: plan.hard_bytes,
            }),
            Ok(None) => Ok(Preview::OversizedMedia {
                snapshot,
                format: plan.format,
                hard: plan.hard_bytes,
            }),
            Ok(Some((written, token))) => Ok(Preview::Stored {
                snapshot,
                format: plan.format,
                size: written as i64,
                token,
                text,
            }),
            Err(error) => Err(error),
        }
    }

    async fn export(
        &self,
        path: &str,
        name: String,
        read: u64,
        server: &HostKeys,
        leave: &Leave<'_>,
    ) -> Result<u64, FileError> {
        let (active, stop) = (|| leave.active(), leave.stop());
        // As for a preview, each pass writes a new private copy.
        self.browse_of(Some(server), &active, &stop, |r| {
            let kind = CreateKind::Shared { name: name.clone() };
            async move {
                let reservation = self.lane.reserve(&self.owner)?;
                let opened = self.local.create(kind, read, reservation).await?;
                let token = opened.token;
                with_file(&*r, path, |file| {
                    self.stream(file, opened, None, read, -1, leave)
                })
                .await?;
                Ok(token)
            }
        })
        .await
    }

    /// Runs a streaming job. A requester that leaves is seen before the job
    /// steps again: the connection retires at once, waking a read blocked on
    /// it, and a dial in flight is asked to stop. The job still runs to its
    /// end, local work included, and never dials again.
    async fn streaming<T, U>(
        &self,
        reply: &Mutex<Reply<U>>,
        leave: &Leave<'_>,
        work: impl Future<Output = T>,
    ) -> T {
        tokio::pin!(work);
        let mut closed = std::future::poll_fn(|cx| reply.lock().unwrap().poll_closed(cx));
        loop {
            tokio::select! {
                biased;
                _ = &mut closed, if !leave.left() => {
                    leave.mark();
                    self.retire();
                }
                result = &mut work => return result,
            }
        }
    }

    /// A result the requester can no longer take retires the connection,
    /// which may still be busy with what it left.
    fn deliver<U>(&self, reply: Mutex<Reply<U>>, result: Result<U, FileError>) {
        if reply.into_inner().unwrap().send(result).is_err() {
            self.retire();
        }
    }

    /// Copies a remote file into `opened` under a file pool permit. `None`
    /// when it grows beyond `limit`. A requester that leaves ends the copy.
    async fn stream<F: RemoteFile>(
        &self,
        file: Arc<F>,
        opened: Opened,
        limit: Option<i64>,
        read: u64,
        total: i64,
        leave: &Leave<'_>,
    ) -> Result<Option<u64>, FileError> {
        // A requester that leaves withdraws the wait for a permit.
        let _permit = tokio::select! {
            biased;
            _ = leave.wait() => return Err(FileError::Cancelled),
            permit = self.pools.acquire(Work::File, &self.owner) => permit,
        }
        .map_err(|e| match e {
            Rejection::Busy => FileError::Busy,
            Rejection::Closed => FileError::Cancelled,
        })?;
        let syncable = opened.syncable;
        let mut descriptor = opened.descriptor;
        let mut position: u64 = 0;
        self.report(read, 0, total);
        loop {
            if leave.left() {
                return Err(FileError::Cancelled);
            }
            let bytes = file.read_at(position, BUFFER).await.map_err(operation)?;
            if bytes.is_empty() {
                break;
            }
            position += bytes.len() as u64;
            if limit.is_some_and(|limit| position as i64 > limit) {
                return Ok(None);
            }
            let (back, written) = tokio::task::spawn_blocking(move || {
                let mut target = descriptor.file();
                let written = target.write_all(&bytes);
                (descriptor, written)
            })
            .await
            .map_err(|_| FileError::Cancelled)?;
            descriptor = back;
            written.map_err(|_| FileError::Local {
                kind: super::fault::LocalRefusal::Other,
            })?;
            self.report(read, position as i64, total);
        }
        tokio::task::spawn_blocking(move || descriptor.close(syncable))
            .await
            .map_err(|_| FileError::Cancelled)?
            .map_err(|_| FileError::Local {
                kind: super::fault::LocalRefusal::Other,
            })?;
        Ok(Some(position))
    }
}

/// Opens `path` for reading, runs `work` and confirms the close. A failed
/// close fails a successful read.
async fn with_file<R: Remote, T, W, WF>(remote: &R, path: &str, work: W) -> Result<T, FileError>
where
    W: FnOnce(Arc<R::File>) -> WF,
    WF: Future<Output = Result<T, FileError>>,
{
    let file = Arc::new(remote.open(path, READ, None).await.map_err(operation)?);
    let result = work(file.clone()).await;
    let closed = file.close().await;
    let value = result?;
    closed.map_err(operation)?;
    Ok(value)
}

/// The digest of an observed file, or `None` when it is missing, larger than
/// text the editor opens, no longer as long as observed, or cannot be read.
/// It authorizes nothing: a write still depends on the observed attributes
/// alone.
async fn content_digest<R: Remote>(remote: &R, observed: &SaveEvidence) -> Option<[u8; 32]> {
    let name = remote_name(&observed.path);
    let limit = plan_preview(&name, 0, false, None).editable_text_bytes as u64;
    let size = observed
        .attrs
        .as_ref()?
        .size
        .filter(|size| *size <= limit)?;
    with_file(remote, &observed.path, |file| async move {
        let mut digest = TransferDigest::default();
        let mut position = 0;
        while position < size {
            let length = (size - position).min(CHECK_BATCH) as u32;
            let chunk = file.read_at(position, length).await.map_err(operation)?;
            if chunk.is_empty() {
                return Ok(None);
            }
            position += chunk.len() as u64;
            digest.update(&chunk);
        }
        let end = file.read_at(size, 1).await.map_err(operation)?.is_empty();
        Ok(end.then(|| digest.finish()))
    })
    .await
    .ok()
    .flatten()
}

/// Reads the text probe and, for editable text, the rest into memory.
/// `None` switches to a private copy, also when the file grew meanwhile.
async fn probe_text<F: RemoteFile, C: Connector, L: Local>(
    file: Arc<F>,
    snapshot: Snapshot,
    confirmed: bool,
    read: u64,
    actor: &Actor<C, L>,
    leave: &Leave<'_>,
) -> Result<Option<Preview>, FileError> {
    let name = remote_name(&snapshot.path);
    let size = snapshot.size();
    let first = plan_preview(&name, size, confirmed, None);
    let probe_bytes = first.probe_bytes as usize;
    let mut bytes = Vec::with_capacity(probe_bytes);
    while bytes.len() < probe_bytes {
        if leave.left() {
            return Err(FileError::Cancelled);
        }
        let chunk = file
            .read_at(bytes.len() as u64, (probe_bytes - bytes.len()) as u32)
            .await
            .map_err(operation)?;
        if chunk.is_empty() {
            break;
        }
        bytes.extend_from_slice(&chunk);
    }
    if leave.left() {
        return Err(FileError::Cancelled);
    }
    let plan = plan_preview(&name, size, confirmed, Some(&bytes));
    match plan.read {
        PreviewRead::Binary => return Ok(Some(Preview::Binary { snapshot })),
        PreviewRead::Confirm => {
            return Ok(Some(Preview::Confirm {
                snapshot,
                format: plan.format,
                soft: plan.soft_bytes,
                text: true,
            }));
        }
        PreviewRead::OversizedText => {
            return Ok(Some(Preview::OversizedText {
                snapshot,
                hard: plan.hard_bytes,
            }));
        }
        PreviewRead::StreamText => return Ok(None),
        PreviewRead::MemoryText => {}
        _ => {
            return Err(operation(SshError::Protocol {
                reason: "unexpected text preview plan".into(),
            }));
        }
    }
    let mut position = bytes.len() as i64;
    actor.report(read, position, size);
    loop {
        if leave.left() {
            return Err(FileError::Cancelled);
        }
        let chunk = file
            .read_at(position as u64, BUFFER)
            .await
            .map_err(operation)?;
        if chunk.is_empty() {
            break;
        }
        position += chunk.len() as i64;
        if position > plan.editable_text_bytes {
            return Ok(None);
        }
        bytes.extend_from_slice(&chunk);
        actor.report(read, position, size);
    }
    Ok(Some(Preview::Text {
        snapshot,
        format: plan.format,
        size: position,
        bytes,
    }))
}

async fn tail<R: Remote>(
    remote: Arc<R>,
    path: String,
    leave: &Leave<'_>,
) -> Result<Tail, FileError> {
    if leave.left() {
        return Err(FileError::Cancelled);
    }
    let snapshot = snapshot(remote.clone(), path.clone()).await?;
    if snapshot.is_dir() {
        return Err(FileError::Directory);
    }
    let name = remote_name(&path);
    let limit = plan_preview(&name, snapshot.size(), false, None).tail_read_bytes as i64;
    let offset = (snapshot.size() - limit).max(0);
    let bytes = with_file(&*remote, &path, |file| async move {
        let mut bytes = Vec::new();
        let mut remaining = limit;
        while remaining > 0 {
            if leave.left() {
                return Err(FileError::Cancelled);
            }
            let chunk = file
                .read_at(
                    offset as u64 + bytes.len() as u64,
                    remaining.min(BUFFER as i64) as u32,
                )
                .await
                .map_err(operation)?;
            if chunk.is_empty() {
                break;
            }
            remaining -= chunk.len() as i64;
            bytes.extend_from_slice(&chunk);
        }
        if leave.left() {
            return Err(FileError::Cancelled);
        }
        Ok(bytes)
    })
    .await?;
    Ok(Tail {
        snapshot,
        offset,
        bytes,
    })
}

/// Raw listing entries converted between two yields, counted before any is
/// filtered out, so that a huge directory never holds a runtime thread.
const YIELD_EVERY: usize = 1024;

async fn list<R: Remote>(remote: Arc<R>, path: String) -> Result<Listing, FileError> {
    // Asked in one go, for where it leads first. Most servers answer in order:
    // if a link is pointed elsewhere in between, that is then found out of date
    // before anything is changed. One pointed there and back is not noticed.
    let (told, raw) = tokio::join!(remote.canonicalize(&path), remote.list(&path));
    let raw = raw.map_err(operation)?;
    let leads = match told {
        Ok(leads) => Some(leads),
        // A path that is not text says as little as none.
        Err(SshError::Protocol { .. }) => None,
        Err(error) if refused(&error) => None,
        Err(error) => return Err(operation(error)),
    };
    let own = match &leads {
        Some(real) if stands_for(&*remote, real, &path).await? => real.clone(),
        _ => path.clone(),
    };
    let mut entries = Vec::new();
    for (index, item) in raw.into_iter().enumerate() {
        if index > 0 && index % YIELD_EVERY == 0 {
            tokio::task::yield_now().await;
        }
        if !safe_entry_name(&item.name) {
            continue;
        }
        let child = join_remote_path(&path, &item.name);
        let link = entry_kind(item.attrs.mode) == EntryKind::Symlink;
        // A listing shows the link itself; only navigation needs its target.
        let is_dir = entry_kind(item.attrs.mode) == EntryKind::Directory
            || link
                && remote
                    .stat(&child)
                    .await
                    .is_ok_and(|a| entry_kind(a.mode) == EntryKind::Directory);
        entries.push(Entry {
            permissions: permissions_text(item.attrs.mode, false),
            name: item.name,
            path: child,
            is_dir,
            is_link: link,
            size: item.attrs.size.map_or(-1, |s| s as i64),
            mtime: item.attrs.mtime.map_or(-1, i64::from),
            mode: item.attrs.mode,
        });
    }
    Ok(Listing {
        directory: Directory { path, own, leads },
        entries,
        server: remote.host_keys(),
    })
}

/// Whether `real` surely names the directory `path`, which it was resolved
/// from. Not every server resolves a path the way it opens it.
async fn stands_for<R: Remote>(remote: &R, real: &str, path: &str) -> Result<bool, FileError> {
    if !stands_for_directory(path, real) {
        return Ok(false);
    }
    if real == normalize_remote_path(path) {
        return Ok(true);
    }
    match tokio::join!(remote.stat(path), remote.stat(real)) {
        (Ok(shown), Ok(own)) => {
            Ok(shown == own && own.mtime.is_some() && entry_kind(own.mode) == EntryKind::Directory)
        }
        (Err(error), _) | (_, Err(error)) if !refused(&error) => Err(operation(error)),
        _ => Ok(false),
    }
}

/// Whether an entry still has the type it was `listed` with. A server that
/// tells no types when it lists gives nothing to compare: such an entry is
/// shown as a file, and what is there now is removed by itself. If that is a
/// link, it goes and its target stays, as with one that was listed as such.
fn same_type(listed: Option<u32>, now: Option<u32>) -> bool {
    const TYPE: u32 = 0o170000;
    listed.is_none_or(|listed| now.is_some_and(|now| (listed ^ now) & TYPE == 0))
}

/// What is reported once some of a directory may be gone already.
fn partly_deleted(error: FileError) -> FileError {
    match error {
        FileError::Stale => FileError::PartlyDeleted,
        error => error,
    }
}

fn missing(error: &SshError) -> bool {
    matches!(error, SshError::Sftp { status } if *status == NO_SUCH_FILE)
}

async fn lstat<R: Remote>(remote: &R, path: &str) -> Result<SftpAttrs, FileError> {
    remote.lstat(path).await.map_err(operation)
}

async fn lstat_or_none<R: Remote>(remote: &R, path: &str) -> Result<Option<SftpAttrs>, FileError> {
    match remote.lstat(path).await {
        Ok(attrs) => Ok(Some(attrs)),
        Err(error) if missing(&error) => Ok(None),
        Err(error) => Err(operation(error)),
    }
}

async fn stat<R: Remote>(remote: Arc<R>, path: String) -> Result<Option<Stat>, FileError> {
    let Some(entry) = lstat_or_none(&*remote, &path).await? else {
        return Ok(None);
    };
    let attrs = if entry_kind(entry.mode) == EntryKind::Symlink {
        remote.stat(&path).await.map_err(operation)?
    } else {
        entry
    };
    Ok(Some(Stat {
        size: attrs.size.map_or(-1, |s| s as i64),
        mtime: attrs.mtime.map_or(-1, i64::from),
        is_dir: entry_kind(attrs.mode) == EntryKind::Directory,
    }))
}

async fn snapshot<R: Remote>(remote: Arc<R>, path: String) -> Result<Snapshot, FileError> {
    let evidence = match remote.save_evidence(&path).await {
        Ok(evidence) => evidence,
        Err(SshError::Cancelled) => return Err(FileError::Cancelled),
        Err(error) => {
            // A server without link resolution still previews a link.
            let entry = remote.lstat(&path).await.map_err(operation)?;
            if entry_kind(entry.mode) != EntryKind::Symlink {
                return Err(operation(error));
            }
            let attrs = remote.stat(&path).await.map_err(operation)?;
            return Ok(Snapshot {
                path,
                attrs,
                link: true,
                evidence: None,
                server: remote.host_keys(),
            });
        }
    };
    let Some(attrs) = evidence.attrs.clone() else {
        return Err(operation(SshError::Sftp {
            status: NO_SUCH_FILE,
        }));
    };
    Ok(Snapshot {
        path,
        attrs,
        link: evidence.link.is_some(),
        evidence: Some(evidence),
        server: remote.host_keys(),
    })
}

/// Creates an empty file exclusively, failing on any existing entry. It is
/// known by the path it is `shown` with from then on. Its evidence still names
/// the directory it is in, so a draft of it is saved nowhere else unasked.
async fn create<R: Remote>(
    remote: Arc<R>,
    path: String,
    shown: String,
) -> Result<Changed, FileError> {
    if lstat_or_none(&*remote, &path).await?.is_some() {
        return Ok(Changed::Exists);
    }
    match remote.open(&path, WRITE | CREAT | EXCL, None).await {
        Ok(file) => file.close().await.map_err(operation)?,
        Err(SshError::Sftp { status }) if status == FILE_ALREADY_EXISTS => {
            return Ok(Changed::Exists);
        }
        // SFTP v3 servers report an existing name as a generic failure.
        Err(SshError::Sftp { status }) if status == FAILURE => {
            if lstat_or_none(&*remote, &path)
                .await
                .ok()
                .flatten()
                .is_some()
            {
                return Ok(Changed::Exists);
            }
            return Err(operation(SshError::Sftp { status }));
        }
        Err(error) => return Err(operation(error)),
    }
    let mut created = snapshot(remote, path).await?;
    if let Some(evidence) = &mut created.evidence {
        evidence.path.clone_from(&shown);
    }
    created.path = shown;
    Ok(Changed::Created(created))
}

/// Deletes a real directory post-order. Children are typed by the listing
/// itself, so a link is removed and never followed.
async fn delete_tree<R: Remote>(
    remote: &R,
    listed: &Directory,
    dir: String,
    depth: usize,
) -> Result<(), FileError> {
    if depth >= MAX_DELETE_DEPTH {
        return Err(operation(SshError::Protocol {
            reason: "maximum directory depth exceeded".into(),
        }));
    }
    let entries = remote.list(&dir).await.map_err(operation)?;
    for child in entries {
        if child.name == "." || child.name == ".." {
            continue;
        }
        if !safe_entry_name(&child.name) {
            return Err(operation(SshError::Protocol {
                reason: "invalid remote directory entry name".into(),
            }));
        }
        let path = join_remote_path(&dir, &child.name);
        listed.hold(remote).await?;
        if entry_kind(child.attrs.mode) == EntryKind::Directory {
            // The listing may be older than the entry: enter only a directory
            // that is still real, without following a link.
            let now = remote.lstat(&path).await.map_err(operation)?;
            if entry_kind(now.mode) != EntryKind::Directory {
                return Err(FileError::PartlyDeleted);
            }
            Box::pin(delete_tree(remote, listed, path, depth + 1)).await?;
        } else {
            remote.remove(&path).await.map_err(operation)?;
        }
    }
    listed.hold(remote).await?;
    remote.rmdir(&dir).await.map_err(operation)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::files::{
        fake::{Fs, HOME, reset},
        local::{Descriptor, Reservation},
    };
    use moke_ssh::{
        IoKind,
        save::{SaveReason, SaveStage},
    };
    use std::{
        future::Future,
        os::fd::OwnedFd,
        path::PathBuf,
        sync::atomic::AtomicU64,
        task::{Context, Waker},
        time::Duration,
    };
    use tokio::runtime::Handle;

    /// Private copies in a temporary directory, named by token.
    struct TempLocal {
        dir: PathBuf,
        lane: Lane,
        next: AtomicU64,
    }
    impl Local for Arc<TempLocal> {
        async fn create(
            &self,
            _: CreateKind,
            _: u64,
            reservation: Reservation,
        ) -> Result<Opened, FileError> {
            let token = self.next.fetch_add(1, Ordering::AcqRel) + 1;
            let path = self.dir.join(token.to_string());
            let file = std::fs::File::create(&path).unwrap();
            Ok(Opened {
                descriptor: Descriptor::adopt(OwnedFd::from(file), reservation, self.lane.clone()),
                resource: token,
                uri: path.display().to_string(),
                token,
                seekable: true,
                syncable: true,
                adapted: false,
                actual_tree: None,
                size: None,
                modified: None,
            })
        }
    }
    impl Drop for TempLocal {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    struct Harness {
        fs: Arc<Fs>,
        owner: Owner,
        page: Arc<Page>,
        local: Arc<TempLocal>,
        pools: &'static Pools,
    }
    fn harness() -> Harness {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let fs = Fs::new();
        let pools: &'static Pools = Box::leak(Box::new(Pools::new(Handle::current(), 1, 2, 1)));
        let dir = std::env::temp_dir().join(format!(
            "moke-files-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::AcqRel)
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let local = Arc::new(TempLocal {
            dir,
            lane: Lane::new(pools.cleanup().clone()),
            next: AtomicU64::new(0),
        });
        let owner = Owner::default();
        let page = Page::open(
            owner.clone(),
            fs.connector(),
            local.clone(),
            local.lane.clone(),
            pools,
            Arc::default(),
            &Handle::current(),
        )
        .unwrap();
        Harness {
            fs,
            owner,
            page: Arc::new(page),
            local,
            pools,
        }
    }
    fn timeout() -> SshError {
        SshError::Io {
            kind: IoKind::Timeout,
        }
    }
    fn status(status: u32) -> SshError {
        SshError::Sftp { status }
    }
    fn server(key: &str) -> HostKeys {
        HostKeys {
            target: key.into(),
            jump: None,
        }
    }
    /// A directory whose server does not say where its path leads.
    fn unresolved(path: &str) -> Directory {
        Directory {
            path: path.into(),
            own: path.into(),
            leads: None,
        }
    }
    fn split(path: &str) -> (Directory, String) {
        (
            unresolved(&moke_domain::remote_parent(path)),
            remote_name(path),
        )
    }
    fn mkdir_at(path: &str) -> Change {
        let (dir, name) = split(path);
        Change::Mkdir { dir, name }
    }
    fn delete_at(path: &str, mode: Option<u32>) -> Change {
        let (dir, name) = split(path);
        Change::Delete { dir, name, mode }
    }
    fn save(request: SaveRequest) -> Change {
        Change::Save {
            request,
            answers: None,
        }
    }
    /// Polls once so the job is queued, then leaves.
    fn leave<F: Future>(future: F) {
        let mut future = Box::pin(future);
        assert!(
            future
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop()))
                .is_pending()
        );
    }

    #[tokio::test(start_paused = true)]
    async fn each_page_job_keeps_its_previous_retry_rule() {
        crate::files::fake::bounded(check_retry_rules()).await;
    }

    async fn check_retry_rules() {
        let Harness {
            fs, page, local, ..
        } = harness();
        // A first connect is tried once.
        fs.fail_dial(Dialed {
            error: timeout(),
            host: false,
            dial: Some(5),
        });
        assert_eq!(
            page.connect().await,
            Err(FileError::Connect {
                error: timeout(),
                dial: Some(5)
            })
        );
        assert_eq!(fs.calls("connect"), 1);
        // A browse does not redial a refusal the host reported...
        fs.fail_dial(Dialed {
            error: SshError::Callback,
            host: true,
            dial: None,
        });
        assert!(page.home().await.is_err());
        assert_eq!(fs.calls("connect"), 2);
        // ...nor a server that waits for the user, who would get one more
        // request to approve...
        fs.fail_dial(Dialed {
            error: SshError::AuthInput,
            host: false,
            dial: None,
        });
        assert!(page.home().await.is_err());
        assert_eq!(fs.calls("connect"), 3);
        // ...but redials a failed network once.
        fs.fail_dial(Dialed {
            error: timeout(),
            host: false,
            dial: None,
        });
        assert_eq!(page.home().await.unwrap(), HOME);
        assert_eq!((fs.calls("connect"), fs.connections()), (5, 1));
        // A dropped connection is replaced once; a live server status is final.
        fs.fail("canonicalize", reset());
        assert_eq!(page.canonicalize("/home".into()).await.unwrap(), "/home");
        assert_eq!((fs.connections(), fs.aborts()), (2, 1));
        fs.fail("opendir", status(2));
        assert_eq!(
            page.list("/nope".into()).await,
            Err(FileError::Operation { error: status(2) })
        );
        fs.fail("opendir", reset());
        fs.fail("opendir", reset());
        assert!(page.list(HOME.into()).await.is_err());
        assert_eq!(fs.connections(), 3);
        // A probe connects once and swallows its own failure.
        fs.exec_output(Some("/srv"));
        assert_eq!(page.probe("pwd".into()).await, Ok(Some("/srv".into())));
        fs.fail("exec", reset());
        assert_eq!(page.probe("pwd".into()).await, Ok(None));
        // An export is replayed once as well, into a copy of its own. A
        // server that answers has the last word.
        fs.file("/home/u/f", b"abc");
        let export = |read| page.export("/home/u/f".into(), "f".into(), read, server("first"));
        let connections = fs.connections();
        fs.fail("read", reset());
        let token = export(1).await.unwrap();
        assert_eq!((fs.connections(), token), (connections + 1, 2));
        assert_eq!(
            std::fs::read(local.dir.join(token.to_string())).unwrap(),
            b"abc"
        );
        fs.fail("read", reset());
        fs.fail("read", reset());
        assert_eq!(export(2).await, Err(operation(reset())));
        assert_eq!(fs.connections(), connections + 2);
        fs.fail("open", status(3));
        assert_eq!(export(3).await, Err(operation(status(3))));
        let connections = fs.connections();
        // A change may reconnect for its precheck, but runs once.
        fs.fail("lstat", reset());
        fs.fail("mkdir", reset());
        let kept = page
            .change(1, server("first"), mkdir_at("/home/u/d"))
            .await
            .unwrap();
        assert!(matches!(*kept, Err(FileError::Operation { .. })));
        assert_eq!((fs.calls("mkdir"), fs.connections()), (1, connections + 1));
        // The same serial returns the kept result and never runs again.
        let again = page
            .change(1, server("first"), mkdir_at("/home/u/d"))
            .await
            .unwrap();
        assert!(Arc::ptr_eq(&kept, &again));
        assert_eq!(fs.calls("mkdir"), 1);
        assert!(page.ack(1));
        let kept = page
            .change(2, server("first"), mkdir_at("/home/u/d"))
            .await
            .unwrap();
        assert!(matches!(*kept, Ok(Changed::Done)));
    }

    #[tokio::test(start_paused = true)]
    async fn only_the_precheck_of_a_change_gives_up_a_silent_connection() {
        crate::files::fake::bounded(check_silent_connection()).await;
    }

    async fn check_silent_connection() {
        let Harness { fs, page, .. } = harness();
        let change = |serial| {
            let page = page.clone();
            let path = format!("/home/u/d{serial}");
            tokio::spawn(async move { page.change(serial, server("first"), mkdir_at(&path)).await })
        };
        let long = REUSED_CHECK * 2;
        // A connection just made has shown that it works.
        fs.hold("lstat");
        let first = change(1);
        fs.entered("lstat", 1).await;
        tokio::time::sleep(long).await;
        assert_eq!(fs.connections(), 1);
        fs.release("lstat");
        assert!(matches!(*first.await.unwrap().unwrap(), Ok(Changed::Done)));

        fs.hold("lstat");
        fs.hold("mkdir");
        let started = tokio::time::Instant::now();
        let second = change(2);
        fs.entered("lstat", 2).await;
        tokio::time::sleep(REUSED_CHECK / 2).await;
        assert_eq!(fs.connections(), 1);
        fs.entered("lstat", 3).await;
        assert_eq!(started.elapsed().as_secs(), REUSED_CHECK.as_secs());
        assert_eq!((fs.connections(), fs.aborts()), (2, 1));
        tokio::time::sleep(long).await;
        fs.release("lstat");
        // The write is never given up, however long its answer takes.
        fs.entered("mkdir", 2).await;
        tokio::time::sleep(long).await;
        fs.release("mkdir");
        assert!(matches!(*second.await.unwrap().unwrap(), Ok(Changed::Done)));
        assert_eq!((fs.connections(), fs.calls("mkdir")), (2, 2));
    }

    #[tokio::test(start_paused = true)]
    async fn leaving_a_read_never_leaks_a_handle() {
        crate::files::fake::bounded(check_read_cleanup()).await;
    }

    async fn check_read_cleanup() {
        let Harness {
            fs, page, local, ..
        } = harness();
        page.connect().await.unwrap();
        // A queued read whose requester left is skipped.
        fs.hold("canonicalize");
        let home = tokio::spawn({
            let page = page.clone();
            async move { page.home().await }
        });
        fs.entered("canonicalize", 1).await;
        leave(page.list(HOME.into()));
        fs.release("canonicalize");
        assert_eq!(home.await.unwrap().unwrap(), HOME);
        page.stat(HOME.into()).await.unwrap();
        assert_eq!(fs.calls("opendir"), 0);
        // A listing in flight finishes and closes its directory handle.
        fs.hold("readdir");
        let listing = tokio::spawn({
            let page = page.clone();
            async move { page.list(HOME.into()).await }
        });
        fs.entered("readdir", 1).await;
        listing.abort();
        let _ = listing.await;
        fs.release("readdir");
        page.stat(HOME.into()).await.unwrap();
        let (opened, closed) = fs.handles();
        assert_eq!((opened, closed, fs.aborts()), (1, 1, 0));
        // A content read whose requester leaves retires the connection.
        fs.file("/home/u/a.png", &vec![7u8; 100_000]);
        fs.hold("read");
        let preview = tokio::spawn({
            let page = page.clone();
            async move { page.preview("/home/u/a.png".into(), false, 3, None).await }
        });
        fs.entered("read", 1).await;
        preview.abort();
        let _ = preview.await;
        // The read is never released: leaving alone aborts the connection
        // under it, and the next job runs on a new one.
        tokio::time::timeout(Duration::from_secs(60), page.stat(HOME.into()))
            .await
            .expect("leaving wakes the blocked read")
            .unwrap();
        let (opened, closed) = fs.handles();
        assert_eq!(
            (opened, closed, fs.aborts(), fs.connections()),
            (2, 2, 1, 2)
        );
        fs.release("read");
        // The abandoned copy was closed and never named.
        assert_eq!(local.next.load(Ordering::Acquire), 1);
        // A completed preview names the copy it wrote.
        let Preview::Stored {
            token, size, text, ..
        } = page
            .preview("/home/u/a.png".into(), false, 4, None)
            .await
            .unwrap()
        else {
            panic!()
        };
        assert_eq!((token, size, text), (2, 100_000, false));
        assert_eq!(std::fs::read(local.dir.join("2")).unwrap().len(), 100_000);
        assert_eq!(page.progress().borrow().loaded, 100_000);
        let (opened, closed) = fs.handles();
        assert_eq!(opened, closed);
    }

    #[tokio::test(start_paused = true)]
    async fn closing_during_a_save_reports_each_stage_as_the_save_does() {
        crate::files::fake::bounded(close_during_save()).await;
    }

    async fn close_during_save() {
        let stages = [
            SaveResult::NotWritten {
                stage: SaveStage::Write,
                reason: SaveReason::Failed,
                temporary_left: true,
            },
            SaveResult::Unknown {
                stage: SaveStage::Rename,
                temporary_left: true,
            },
            SaveResult::PossiblyPartial {
                stage: SaveStage::Write,
            },
        ];
        for (index, stage) in stages.into_iter().enumerate() {
            let Harness {
                fs, owner, page, ..
            } = harness();
            fs.file("/home/u/t.txt", b"old");
            page.connect().await.unwrap();
            let expected = format!("{stage:?}");
            fs.aborted_save(stage);
            fs.hold("save");
            let request = SaveRequest {
                path: "/home/u/t.txt".into(),
                expected: SaveEvidence {
                    path: "/home/u/t.txt".into(),
                    attrs: None,
                    link: None,
                    recreate_mask: None,
                    folder: None,
                },
                bytes: b"new".to_vec(),
                review_only: false,
            };
            let saving = tokio::spawn({
                let page = page.clone();
                async move { page.change(1, server("first"), save(request)).await }
            });
            fs.entered("save", 1).await;
            let queued = tokio::spawn({
                let page = page.clone();
                async move { page.change(2, server("first"), mkdir_at("/home/u/q")).await }
            });
            tokio::task::yield_now().await;
            // Closing aborts the connection under the running save.
            owner.revoke();
            // Bounded: a save left on a live connection would wait forever.
            let kept = tokio::time::timeout(Duration::from_secs(60), saving)
                .await
                .expect("the save ends once its connection is aborted")
                .unwrap()
                .unwrap();
            let Ok(Changed::Saved { result, .. }) = &*kept else {
                panic!("{index}: {kept:?}")
            };
            assert_eq!(format!("{result:?}"), expected);
            let queued = queued.await.unwrap().unwrap();
            assert!(matches!(*queued, Err(FileError::Gone)), "{index}");
            owner.reclaimed().await;
            assert_eq!(fs.aborts(), 1);
            // Kept, never replayed, and the queued change never ran.
            let again = page.outcome(1).await.unwrap();
            assert!(Arc::ptr_eq(&kept, &again));
            assert_eq!((fs.calls("save"), fs.calls("mkdir")), (1, 0));
            assert!(!fs.log().iter().any(|l| l.starts_with("save")));
        }
    }

    fn draft(path: &str) -> SaveRequest {
        SaveRequest {
            path: path.into(),
            expected: SaveEvidence {
                path: path.into(),
                attrs: None,
                link: None,
                recreate_mask: None,
                folder: None,
            },
            bytes: b"draft".to_vec(),
            review_only: false,
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_draft_goes_only_to_the_server_its_text_came_from() {
        crate::files::fake::bounded(keep_to_the_server()).await;
    }

    async fn keep_to_the_server() {
        let keys = |target: &str, jump: &str| HostKeys {
            target: target.into(),
            jump: Some(jump.into()),
        };
        // The target is another machine, or only the jump host is.
        for other in [keys("second", "gateway"), keys("first", "another gateway")] {
            let Harness { fs, page, .. } = harness();
            let path = "/home/u/t.txt";
            fs.file(path, b"text");
            fs.host_keys(keys("first", "gateway"));
            let Preview::Text { snapshot, .. } =
                page.preview(path.into(), false, 1, None).await.unwrap()
            else {
                panic!("not text")
            };
            let server = snapshot.server;
            // The connection breaks under a listing. Its requester leaves
            // while the address is dialed again, where other keys are shown
            // by now, and the save is asked for before anybody knows.
            fs.host_keys(other);
            fs.fail("opendir", reset());
            fs.hold("connect");
            let listing = tokio::spawn({
                let page = page.clone();
                async move { page.list(HOME.into()).await }
            });
            fs.entered("connect", 2).await;
            listing.abort();
            let _ = listing.await;
            let send = |serial| {
                let page = page.clone();
                let (server, change) = (server.clone(), save(draft(path)));
                tokio::spawn(async move { page.change(serial, server, change).await })
            };
            let sent = send(1);
            tokio::task::yield_now().await;
            fs.release("connect");
            let kept = sent.await.unwrap().unwrap();
            assert!(matches!(*kept, Err(FileError::OtherServer)), "{kept:?}");
            assert_eq!((fs.connections(), fs.calls("save")), (2, 0));
            // Its own dial says what it expects and comes to no connection,
            // nor does the one after a check that failed.
            let kept = send(2).await.unwrap().unwrap();
            assert!(matches!(*kept, Err(FileError::OtherServer)));
            assert_eq!((fs.calls("connect"), fs.connections()), (3, 2));
            page.list(HOME.into()).await.unwrap();
            let kept = {
                // Only what is connected already is right.
                fs.host_keys(keys("first", "gateway"));
                fs.fail("opendir", reset());
                page.list(HOME.into()).await.unwrap();
                fs.host_keys(keys("second", "another gateway"));
                fs.fail("lstat", reset());
                send(3).await.unwrap().unwrap()
            };
            assert!(matches!(*kept, Err(FileError::OtherServer)));
            assert_eq!((fs.connections(), fs.calls("save")), (4, 0));
            // Nor is the text read again anywhere else, over a connection
            // made for it or one that is there.
            // Nor is it handed to another application from there.
            let read = |id| page.preview(path.into(), false, id, Some(server.clone()));
            let end = || page.tail(path.into(), Some(server.clone()));
            let hand = |id| page.export(path.into(), "t.txt".into(), id, server.clone());
            let seen = fs.calls("open");
            for id in [2, 3] {
                assert!(matches!(read(id).await, Err(FileError::OtherServer)));
                page.list(HOME.into()).await.unwrap();
                assert!(matches!(hand(id + 10).await, Err(FileError::OtherServer)));
                page.list(HOME.into()).await.unwrap();
                assert!(matches!(end().await, Err(FileError::OtherServer)));
            }
            page.list(HOME.into()).await.unwrap();
            assert!(matches!(read(4).await, Err(FileError::OtherServer)));
            assert_eq!(fs.calls("open"), seen);
            // The right servers are back.
            fs.host_keys(keys("first", "gateway"));
            let kept = send(4).await.unwrap().unwrap();
            assert!(matches!(*kept, Ok(Changed::Saved { .. })), "{kept:?}");
            assert_eq!(fs.calls("save"), 1);
            assert!(matches!(read(5).await, Ok(Preview::Text { .. })));
            assert_eq!(end().await.unwrap().bytes, b"draft");
            // The connection breaks while the file is handed on, and the next
            // one may lead elsewhere again.
            hand(15).await.unwrap();
            fs.fail("read", reset());
            hand(16).await.unwrap();
            fs.fail("read", reset());
            fs.hold("read");
            let begun = fs.calls("read");
            let (handed, ()) = tokio::join!(hand(17), async {
                fs.entered("read", begun + 1).await;
                fs.host_keys(keys("second", "gateway"));
                fs.release("read");
            });
            assert!(matches!(handed, Err(FileError::OtherServer)));
        }
        assert!(!HostKeys::default().same_servers(&HostKeys::default()));
        // Known are all hops there are, or it is not enough to go by.
        let direct = HostKeys {
            target: "first".into(),
            jump: None,
        };
        assert!(direct.complete(false) && keys("first", "gateway").complete(true));
        for (partial, jump) in [
            (HostKeys::default(), false),
            (direct, true),
            (keys("first", "gateway"), false),
            (keys("first", ""), true),
            (keys("", "gateway"), true),
        ] {
            assert!(!partial.complete(jump), "{partial:?}");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn what_is_shown_of_a_file_is_of_the_server_it_names() {
        crate::files::fake::bounded(show_one_server()).await;
    }

    async fn show_one_server() {
        let Harness { fs, page, .. } = harness();
        fs.file("/home/u/t.txt", b"text");
        fs.file("/home/u/t.bin", b"\0\x01\x02\x03");
        fs.file("/home/u/a.png", &[7u8; 100]);
        let shown = |name: &'static str| {
            let page = page.clone();
            async move {
                let path = format!("/home/u/{name}");
                if name == "tail" {
                    let tail = page.tail("/home/u/t.txt".into(), None).await?;
                    return Ok(tail.snapshot);
                }
                Ok(match page.preview(path, false, 1, None).await? {
                    Preview::Text { snapshot, .. }
                    | Preview::Binary { snapshot }
                    | Preview::Stored { snapshot, .. } => snapshot,
                    other => panic!("{other:?}"),
                })
            }
        };
        for name in ["t.txt", "t.bin", "a.png", "tail"] {
            for key in ["first", "second"] {
                // Every connection may be to another machine.
                fs.host_keys(server(key));
                fs.fail("opendir", reset());
                page.list(HOME.into()).await.unwrap();
                assert_eq!(shown(name).await.unwrap().server, server(key), "{name}");
            }
            // The machine changes after the file was looked at and before it
            // is read. A tail does both again on the new connection.
            fs.host_keys(server("first"));
            fs.fail("open", reset());
            let read: Result<Snapshot, FileError> = shown(name).await;
            if name == "tail" {
                assert_eq!(read.unwrap().server, server("first"));
            } else {
                assert!(
                    matches!(read, Err(FileError::OtherServer)),
                    "{name}: {read:?}"
                );
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_change_goes_only_to_the_server_that_listed_it() {
        crate::files::fake::bounded(change_where_it_was_listed()).await;
    }

    async fn change_where_it_was_listed() {
        let Harness { fs, page, .. } = harness();
        fs.dir("/home/u/empty");
        fs.file("/home/u/a", b"a");
        // An empty directory tells as well who it is of.
        let listed = page.list("/home/u/empty".into()).await.unwrap();
        assert_eq!(
            (listed.entries.len(), &listed.server),
            (0, &server("first"))
        );
        let changes: [fn() -> Change; 4] = [
            || delete_at("/home/u/a", Some(0o100644)),
            || Change::Rename {
                dir: unresolved(HOME),
                current: "a".into(),
                name: "b".into(),
            },
            || Change::Create {
                dir: unresolved(HOME),
                name: "new".into(),
            },
            || mkdir_at("/home/u/made"),
        ];
        let asked = |fs: &Fs| ["lstat", "remove", "rename", "open", "mkdir"].map(|op| fs.calls(op));
        let before = asked(&fs);
        fs.host_keys(server("second"));
        let mut serial = 0;
        for connected in [false, true] {
            for change in changes {
                // The address leads to another machine. Either the change has
                // to dial, or a listing was let on to that machine before.
                fs.fail("opendir", reset());
                assert_eq!(
                    page.list(HOME.into()).await.unwrap().server,
                    server("second")
                );
                if !connected {
                    fs.fail("opendir", reset());
                    fs.fail("opendir", reset());
                    page.list(HOME.into()).await.unwrap_err();
                }
                let dialed = fs.connections();
                serial += 1;
                let kept = page
                    .change(serial, listed.server.clone(), change())
                    .await
                    .unwrap();
                assert!(matches!(*kept, Err(FileError::OtherServer)), "{kept:?}");
                assert_eq!(fs.connections(), dialed);
                page.list(HOME.into()).await.unwrap();
                let upload = page
                    .inspect(unresolved(HOME), "a".into(), listed.server.clone())
                    .await;
                assert!(matches!(upload, Err(FileError::OtherServer)));
            }
        }
        // Nor is one made for a listing whose server is not known.
        page.list(HOME.into()).await.unwrap();
        serial += 1;
        let unknown = page.change(serial, server(""), changes[0]());
        assert!(matches!(
            *unknown.await.unwrap(),
            Err(FileError::OtherServer)
        ));
        assert_eq!(asked(&fs), before);
        // The machine that listed it is back.
        fs.host_keys(server("first"));
        for change in changes.into_iter().rev() {
            serial += 1;
            let kept = page.change(serial, listed.server.clone(), change());
            let kept = kept.await.unwrap();
            if matches!(change(), Change::Delete { .. }) {
                // It was renamed just now.
                assert!(
                    matches!(*kept, Err(FileError::Operation { .. })),
                    "{kept:?}"
                );
            } else {
                assert!(kept.is_ok(), "{kept:?}");
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn an_answer_stays_on_the_connection_of_its_question() {
        crate::files::fake::bounded(answer_questions()).await;
    }

    async fn answer_questions() {
        let Harness { fs, page, .. } = harness();
        let path = "/home/u/t.txt";
        fs.file(path, b"text");
        let serial = AtomicU64::new(0);
        let send = |answers| {
            let page = page.clone();
            let serial = serial.fetch_add(1, Ordering::AcqRel) + 1;
            let change = Change::Save {
                request: draft(path),
                answers,
            };
            tokio::spawn(async move { page.change(serial, server("first"), change).await.unwrap() })
        };
        let ask = async || {
            fs.save_result(SaveResult::Conflict {
                observed: draft(path).expected,
                temporary_left: false,
            });
            let kept = send(None).await.unwrap();
            let Ok(Changed::Saved { connection, .. }) = *kept else {
                panic!("{kept:?}")
            };
            Some(connection)
        };
        // Found broken, silent, or replaced for another job meanwhile.
        for ended in ["broken", "silent", "replaced"] {
            let question = ask().await;
            let (connections, saves) = (fs.connections(), fs.calls("save"));
            match ended {
                "broken" => fs.fail("lstat", reset()),
                "silent" => fs.hold("lstat"),
                _ => {
                    fs.fail("opendir", reset());
                    page.list(HOME.into()).await.unwrap();
                }
            }
            let dialed = fs.connections();
            let kept = send(question).await.unwrap();
            assert!(
                matches!(*kept, Err(FileError::OtherConnection)),
                "{ended}: {kept:?}"
            );
            assert_eq!((fs.connections(), fs.calls("save")), (dialed, saves));
            assert_eq!(dialed - connections, usize::from(ended == "replaced"));
            fs.release("lstat");
        }
        // The question asked again can be answered.
        let question = ask().await;
        let connections = fs.connections();
        let kept = send(question).await.unwrap();
        assert!(
            matches!(*kept, Ok(Changed::Saved { connection, .. }) if Some(connection) == question)
        );
        assert_eq!(fs.connections(), connections);
    }

    #[tokio::test(start_paused = true)]
    async fn only_a_check_reads_the_file_it_found() {
        crate::files::fake::bounded(check_found_content()).await;
    }

    async fn check_found_content() {
        let Harness { fs, page, .. } = harness();
        let path = "/home/u/t.txt";
        let limit = plan_preview("t.txt", 0, false, None).editable_text_bytes as u64;
        let serial = AtomicU64::new(0);
        let check = async |review_only, size: Option<u64>| {
            let evidence = SaveEvidence {
                path: path.into(),
                attrs: size.map(|size| SftpAttrs {
                    size: Some(size),
                    mtime: Some(1),
                    uid: None,
                    gid: None,
                    mode: Some(0o100600),
                }),
                link: None,
                recreate_mask: None,
                folder: None,
            };
            fs.save_result(SaveResult::Conflict {
                observed: evidence.clone(),
                temporary_left: false,
            });
            let request = SaveRequest {
                path: path.into(),
                expected: evidence,
                bytes: Vec::new(),
                review_only,
            };
            let serial = serial.fetch_add(1, Ordering::AcqRel) + 1;
            let kept = page
                .change(serial, server("first"), save(request))
                .await
                .unwrap();
            let Ok(Changed::Saved {
                result: SaveResult::Conflict { .. },
                content,
                ..
            }) = &*kept
            else {
                panic!("{kept:?}")
            };
            *content
        };
        // Several batches, the last one short.
        let bytes: Vec<u8> = (0..1_200_000u32).map(|i| i as u8).collect();
        fs.file(path, &bytes);
        let mut whole = TransferDigest::default();
        whole.update(&bytes);
        let size = Some(bytes.len() as u64);
        assert_eq!(check(true, size).await, Some(whole.finish()));
        let reads = fs.calls("read");
        assert_eq!(check(false, size).await, None);
        assert_eq!(check(true, Some(limit + 1)).await, None);
        assert_eq!(check(true, None).await, None);
        assert_eq!(fs.calls("read"), reads);
        // The question is asked even when nothing can be said about the file.
        fs.fail("read", reset());
        assert_eq!(check(true, size).await, None);
        // Another length than the one the question shows: it says nothing.
        assert_eq!(check(true, size.map(|n| n + 1)).await, None);
        assert_eq!(check(true, size.map(|n| n - 1)).await, None);
        fs.file(path, b"");
        assert_eq!(check(true, size).await, None);
        let (opened, closed) = fs.handles();
        assert_eq!(opened, closed);
    }

    #[tokio::test(start_paused = true)]
    async fn delete_is_post_order_bounded_and_never_follows_links() {
        crate::files::fake::bounded(delete_tree()).await;
    }

    async fn delete_tree() {
        let Harness { fs, page, .. } = harness();
        fs.dir("/etc");
        fs.file("/etc/passwd", b"x");
        fs.dir("/home/u/t");
        fs.dir("/home/u/t/a");
        fs.file("/home/u/t/a/f", b"1");
        fs.file("/home/u/t/g", b"2");
        fs.link("/home/u/t/l", "/etc");
        const DIR: u32 = 0o040755;
        let delete = |serial, path: &str, mode| {
            let page = page.clone();
            let change = delete_at(path, Some(mode));
            async move { page.change(serial, server("first"), change).await.unwrap() }
        };
        assert!(matches!(
            *delete(1, "/home/u/t", DIR).await,
            Ok(Changed::Done)
        ));
        let log = fs.log();
        let at = |entry: &str| log.iter().position(|l| l == entry).unwrap();
        assert!(at("remove /home/u/t/a/f") < at("rmdir /home/u/t/a"));
        assert_eq!(log.last().unwrap(), "rmdir /home/u/t");
        assert!(log.contains(&"remove /home/u/t/l".to_owned()));
        assert!(fs.node("/etc/passwd").is_some());
        // A directory the user saw that is a link now is not traversed.
        fs.dir("/home/u/v");
        fs.link("/home/u/v", "/etc");
        let opened = fs.calls("opendir");
        assert!(matches!(
            *delete(10, "/home/u/v", DIR).await,
            Err(FileError::Stale)
        ));
        assert_eq!(fs.calls("opendir"), opened);
        assert!(matches!(
            fs.node("/home/u/v"),
            Some(crate::files::fake::Node::Link { .. })
        ));
        // Nor is a child that became a link after its directory was listed.
        fs.dir("/home/u/w");
        fs.dir("/home/u/w/c");
        fs.file("/home/u/w/c/f", b"");
        let opened = fs.calls("opendir");
        let looked = fs.calls("lstat");
        fs.hold("readdir");
        let deleting = tokio::spawn(delete(11, "/home/u/w", DIR));
        fs.entered("readdir", 1 + fs.calls("readdir")).await;
        fs.hold("lstat");
        fs.release("readdir");
        // The precheck looked once; this look is the one before entering the child.
        tokio::time::timeout(Duration::from_secs(60), fs.entered("lstat", looked + 2))
            .await
            .expect("the child is looked at again before it is entered");
        fs.link("/home/u/w/c", "/etc");
        fs.release("lstat");
        assert!(matches!(
            *deleting.await.unwrap(),
            Err(FileError::PartlyDeleted)
        ));
        assert_eq!(fs.calls("opendir"), opened + 1);
        assert!(fs.node("/etc/passwd").is_some());
        assert!(!fs.log().iter().any(|l| l.contains("/etc")));
        // A link to a directory is removed itself.
        fs.link("/home/u/l", "/etc");
        assert!(matches!(
            *delete(2, "/home/u/l", 0o120777).await,
            Ok(Changed::Done)
        ));
        assert_eq!(fs.log().last().unwrap(), "remove /home/u/l");
        assert!(fs.node("/etc").is_some());
        // 64 nested directories are deleted; 65 are refused before any removal.
        let nest = |root: &str, levels: usize| {
            let mut path = root.to_owned();
            for level in 0..levels {
                if level > 0 {
                    path = format!("{path}/d");
                }
                fs.dir(&path);
            }
        };
        nest("/home/u/ok", 64);
        assert!(matches!(
            *delete(3, "/home/u/ok", DIR).await,
            Ok(Changed::Done)
        ));
        nest("/home/u/deep", 65);
        let before = fs.log().len();
        assert!(matches!(
            *delete(4, "/home/u/deep", DIR).await,
            Err(FileError::Operation { .. })
        ));
        assert_eq!(fs.log().len(), before);
        // An entry name that cannot be addressed safely stops the deletion.
        fs.dir("/home/u/x");
        fs.file("/home/u/x/a\0b", b"");
        assert!(delete(5, "/home/u/x", DIR).await.is_err());
        assert!(fs.node("/home/u/x").is_some());
        // Typed names are checked before any request; creation is exclusive.
        let create = |serial, name: &str| {
            let page = page.clone();
            let name = name.to_owned();
            async move {
                page.change(
                    serial,
                    server("first"),
                    Change::Create {
                        dir: unresolved(HOME),
                        name,
                    },
                )
                .await
                .unwrap()
            }
        };
        assert!(matches!(*create(6, "a/b").await, Ok(Changed::Invalid)));
        fs.file("/home/u/e", b"");
        assert!(matches!(*create(7, "e").await, Ok(Changed::Exists)));
        let Ok(Changed::Created(snapshot)) = &*create(8, " n ").await else {
            panic!()
        };
        assert_eq!(snapshot.path, "/home/u/n");
        let renamed = page
            .change(
                9,
                server("first"),
                Change::Rename {
                    dir: unresolved(HOME),
                    current: "n".into(),
                    name: "m".into(),
                },
            )
            .await
            .unwrap();
        assert!(matches!(&*renamed, Ok(Changed::Path(p)) if p == "/home/u/m"));
        let (opened, closed) = fs.handles();
        assert_eq!(opened, closed);
    }

    #[tokio::test(start_paused = true)]
    async fn only_what_was_asked_about_is_deleted() {
        crate::files::fake::bounded(delete_what_was_listed()).await;
    }

    async fn delete_what_was_listed() {
        let Harness { fs, page, .. } = harness();
        fs.dir("/etc");
        let path = "/home/u/e";
        type Put = fn(&Fs, &str);
        let kinds: [(&str, Put); 3] = [
            ("file", |fs, path| fs.file(path, b"x")),
            ("dir", |fs, path| fs.dir(path)),
            ("link", |fs, path| fs.link(path, "/etc")),
        ];
        let mut serial = 0;
        for (listed, put) in kinds {
            for (now, replace) in kinds {
                put(&fs, path);
                let entries = page.list(HOME.into()).await.unwrap().entries;
                let entry = entries.into_iter().find(|e| e.path == path).unwrap();
                assert_eq!(entry.is_link, listed == "link");
                // Between the question and its answer.
                replace(&fs, path);
                let looks = fs.calls("lstat");
                let log = fs.log().len();
                serial += 1;
                let delete = delete_at(&entry.path, entry.mode);
                let kept = page.change(serial, server("first"), delete).await.unwrap();
                assert_eq!(fs.calls("lstat"), looks + 1);
                let case = format!("{listed} {now}: {kept:?}");
                if listed == now {
                    assert!(matches!(*kept, Ok(Changed::Done)), "{case}");
                    assert!(fs.node(path).is_none(), "{case}");
                } else {
                    assert!(matches!(*kept, Err(FileError::Stale)), "{case}");
                    assert!(fs.node(path).is_some(), "{case}");
                    assert_eq!(fs.log().len(), log, "{case}");
                }
            }
        }
        assert!(fs.node("/etc").is_some());
        // A listing without types shows a link as a file. It goes by itself.
        fs.link(path, "/etc");
        let kept = page
            .change(100, server("first"), delete_at(path, None))
            .await
            .unwrap();
        assert!(matches!(*kept, Ok(Changed::Done)), "{kept:?}");
        assert_eq!(fs.log().last().unwrap(), "remove /home/u/e");
        assert!(fs.node("/etc").is_some());
        // Types nobody told are no reason to refuse what always worked; one
        // that was told and is not any more leaves nothing to go by.
        assert!(same_type(None, None) && same_type(None, Some(0o100600)));
        assert!(!same_type(Some(0o100600), None));
        assert!(!same_type(Some(0o010600), Some(0o140600)));
    }

    /// Two directories that hold the same names, and a link to the first.
    fn releases(fs: &Fs) {
        for name in ["a", "b"] {
            let dir = format!("/srv/{name}");
            fs.dir(&dir);
            fs.file(&format!("{dir}/notes"), b"x");
            fs.dir(&format!("{dir}/cache"));
            fs.file(&format!("{dir}/cache/{name}1"), b"x");
            fs.file(&format!("{dir}/cache/{name}2"), b"x");
        }
        fs.link("/srv/current", "/srv/a");
    }

    #[tokio::test(start_paused = true)]
    async fn a_change_stays_in_the_directory_that_was_listed() {
        crate::files::fake::bounded(change_below_a_link()).await;
    }

    async fn change_below_a_link() {
        let Harness { fs, page, .. } = harness();
        releases(&fs);
        let shown = "/srv/current";
        let serial = AtomicU64::new(0);
        let send = |change| {
            let page = page.clone();
            let serial = serial.fetch_add(1, Ordering::AcqRel) + 1;
            tokio::spawn(async move { page.change(serial, server("first"), change).await.unwrap() })
        };
        let list = async || {
            let listed = page.list(shown.into()).await.unwrap();
            assert_eq!(listed.directory.path, shown);
            assert!(
                listed
                    .entries
                    .iter()
                    .any(|e| e.path == "/srv/current/cache")
            );
            listed.directory
        };
        let changes: [fn(Directory) -> Change; 4] = [
            |dir| Change::Mkdir {
                dir,
                name: "made".into(),
            },
            |dir| Change::Create {
                dir,
                name: "new".into(),
            },
            |dir| Change::Rename {
                dir,
                current: "notes".into(),
                name: "old".into(),
            },
            |dir| Change::Delete {
                dir,
                name: "cache".into(),
                mode: Some(0o040755),
            },
        ];
        let first = list().await;
        assert_eq!(first.own, "/srv/a");

        // The link is pointed elsewhere while the user is asked, or the
        // server does not tell any more where it leads.
        fs.link(shown, "/srv/b");
        let (paths, log) = (fs.paths(), fs.log());
        for change in changes {
            let kept = send(change(first.clone())).await.unwrap();
            assert!(matches!(*kept, Err(FileError::Stale)), "{kept:?}");
        }
        let upload = page.inspect(first.clone(), "notes".into(), server("first"));
        assert_eq!(upload.await, Err(FileError::Stale));
        fs.link(shown, "/srv/a");
        for told in [NO_SUCH_FILE, 3, FAILURE, 8] {
            fs.fail("canonicalize", status(told));
            let kept = send(changes[3](first.clone())).await.unwrap();
            assert!(matches!(*kept, Err(FileError::Stale)), "{told}: {kept:?}");
        }
        assert_eq!((fs.paths(), fs.log()), (paths, log));

        // Listed again it is the second one, still shown by the same paths.
        fs.link(shown, "/srv/b");
        let second = list().await;
        assert_eq!(second.own, "/srv/b");
        let upload = page.inspect(second.clone(), "notes".into(), server("first"));
        assert!(upload.await.unwrap().is_some());
        for change in changes {
            let kept = send(change(second.clone())).await.unwrap();
            match &*kept {
                Ok(Changed::Done) => {}
                Ok(Changed::Path(path)) => assert_eq!(path, "/srv/current/old"),
                Ok(Changed::Created(new)) => {
                    let evidence = new.evidence.as_ref().unwrap();
                    assert_eq!(
                        (&*new.path, &*evidence.path),
                        ("/srv/current/new", &*new.path)
                    );
                    // A draft of it stays with the directory it is in.
                    assert_eq!(evidence.folder.as_deref(), Some("/srv/b"));
                }
                _ => panic!("{kept:?}"),
            }
        }
        let holds = |dir: &str| {
            let below = format!("{dir}/");
            let paths = fs.paths();
            let names = paths.iter().filter_map(|p| p.strip_prefix(&below));
            names.collect::<Vec<_>>().join(" ")
        };
        assert_eq!(holds("/srv/a"), "cache cache/a1 cache/a2 notes");
        assert_eq!(holds("/srv/b"), "made new old");

        // Pointed elsewhere in the middle of a deletion.
        releases(&fs);
        let first = list().await;
        let removed = fs.calls("remove");
        fs.hold("remove");
        let deleting = send(changes[3](first));
        fs.entered("remove", removed + 1).await;
        fs.link(shown, "/srv/b");
        fs.release("remove");
        assert!(matches!(*deleting.await.unwrap(), Ok(Changed::Done)));
        assert_eq!(holds("/srv/a"), "notes");
        assert_eq!(
            holds("/srv/b"),
            "cache cache/b1 cache/b2 made new notes old"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_server_that_cannot_tell_where_a_path_leads_loses_nothing() {
        crate::files::fake::bounded(change_without_real_paths()).await;
    }

    async fn change_without_real_paths() {
        let Harness { fs, page, .. } = harness();
        fs.dir("/srv");
        fs.link("/proc/7/root", "/srv/a");
        let whole = |dir| Change::Delete {
            dir,
            name: "cache".into(),
            mode: Some(0o040755),
        };
        let mut serial = 0;
        let mut delete = async |dir: &Directory| {
            serial += 1;
            let change = whole(dir.clone());
            let kept = page.change(serial, server("first"), change).await.unwrap();
            assert!(matches!(*kept, Ok(Changed::Done)), "{dir:?}: {kept:?}");
            assert!(fs.node("/srv/a/cache").is_none());
        };
        let not_text = SshError::Protocol { reason: "x".into() };
        // No such request, not allowed, or not text. Nothing can be compared.
        for (path, told) in [
            ("/srv/a", status(8)),
            ("/srv/a", status(3)),
            ("/srv/current", not_text),
        ] {
            releases(&fs);
            fs.fail("canonicalize", told);
            let listed = page.list(path.into()).await.unwrap().directory;
            assert_eq!(listed, unresolved(path));
            let asked = fs.calls("canonicalize");
            delete(&listed).await;
            assert_eq!(fs.calls("canonicalize"), asked);
        }
        // What it tells may be another directory, or a name of no use. It
        // still shows when the path leads elsewhere.
        for path in ["/srv/current", "/proc/7/root"] {
            releases(&fs);
            if path == "/srv/current" {
                fs.fail("stat", status(NO_SUCH_FILE));
            }
            let listed = page.list(path.into()).await.unwrap().directory;
            assert_eq!(listed.own, path);
            assert_eq!(listed.leads.as_deref(), Some("/srv/a"));
            let name = "notes".to_owned();
            fs.link(path, "/srv/b");
            let elsewhere = page.inspect(listed.clone(), name.clone(), server("first"));
            assert_eq!(elsewhere.await, Err(FileError::Stale));
            fs.link(path, "/srv/a");
            let back = page.inspect(listed.clone(), name, server("first"));
            assert!(back.await.unwrap().is_some());
            // Pointed elsewhere after the first of two files is gone.
            let removed = fs.calls("remove");
            fs.hold("remove");
            let deleting = tokio::spawn({
                let (page, dir) = (page.clone(), listed.clone());
                async move {
                    page.change(100 + removed as u64, server("first"), whole(dir))
                        .await
                }
            });
            fs.entered("remove", removed + 1).await;
            fs.hold("canonicalize");
            let asked = fs.calls("canonicalize");
            fs.release("remove");
            fs.entered("canonicalize", asked + 1).await;
            fs.link(path, "/srv/b");
            fs.release("canonicalize");
            let kept = deleting.await.unwrap().unwrap();
            assert!(matches!(*kept, Err(FileError::PartlyDeleted)), "{kept:?}");
            assert_eq!(fs.calls("remove"), removed + 1);
            for (path, left) in [
                ("a/cache/a1", false),
                ("a/cache/a2", true),
                ("b/cache/b1", true),
            ] {
                assert_eq!(fs.node(&format!("/srv/{path}")).is_some(), left, "{path}");
            }
            fs.link(path, "/srv/a");
            delete(&listed).await;
        }
        // A connection that broke says nothing about the server.
        releases(&fs);
        let connections = fs.connections();
        fs.fail("canonicalize", reset());
        let listed = page.list("/srv/current".into()).await.unwrap().directory;
        assert_eq!(listed.own, "/srv/a");
        assert_eq!(fs.connections(), connections + 1);
        fs.fail("canonicalize", reset());
        delete(&listed).await;
        assert_eq!(fs.connections(), connections + 2);
    }

    #[tokio::test(start_paused = true)]
    async fn where_a_path_leads_is_asked_along_with_the_rest() {
        crate::files::fake::bounded(ask_together()).await;
    }

    async fn ask_together() {
        let Harness { fs, page, .. } = harness();
        fs.dir("/srv");
        releases(&fs);
        for (path, more) in [("/srv/a", 0), ("/srv/current", 2)] {
            let (opened, stats) = (fs.calls("opendir"), fs.calls("stat"));
            fs.hold("canonicalize");
            let listing = tokio::spawn({
                let page = page.clone();
                async move { page.list(path.into()).await.unwrap().directory }
            });
            fs.entered("opendir", opened + 1).await;
            fs.release("canonicalize");
            let dir = listing.await.unwrap();
            assert_eq!(fs.calls("stat") - stats, more);

            let (looked, renamed) = (fs.calls("lstat"), fs.calls("rename"));
            fs.hold("canonicalize");
            let renaming = tokio::spawn({
                let page = page.clone();
                let change = Change::Rename {
                    dir,
                    current: "notes".into(),
                    name: format!("notes{more}"),
                };
                async move { page.change(more as u64, server("first"), change).await }
            });
            fs.entered("lstat", looked + 1).await;
            assert_eq!(fs.calls("rename"), renamed);
            fs.release("canonicalize");
            assert!(renaming.await.unwrap().unwrap().is_ok());
            fs.file("/srv/a/notes", b"x");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_closed_page_finishes_every_accepted_change() {
        crate::files::fake::bounded(close_with_queued_changes()).await;
    }

    async fn close_with_queued_changes() {
        let Harness {
            fs, owner, page, ..
        } = harness();
        page.connect().await.unwrap();
        let kept = page
            .change(1, server("first"), mkdir_at("/home/u/a"))
            .await
            .unwrap();
        // A sender holds a slot across the close, as an interrupted caller would.
        let slot = page.jobs.reserve().await.unwrap();
        assert!(matches!(page.kept.lock().unwrap().claim(2), Claim::Run));
        owner.revoke();
        // The entry refuses new work at once, even before the page drains.
        assert!(matches!(
            page.change(3, server("first"), mkdir_at("/home/u/c")).await,
            Err(FileError::Gone)
        ));
        assert_eq!(page.home().await, Err(FileError::Gone));
        for _ in 0..8 {
            tokio::task::yield_now().await;
        }
        // Still draining: the slot may yet deliver.
        assert_eq!(owner.phase(), Phase::Revoked);
        slot.send(Job::Change {
            serial: 2,
            server: server("first"),
            change: mkdir_at("/home/u/b"),
        });
        let late = tokio::time::timeout(Duration::from_secs(60), page.outcome(2))
            .await
            .expect("an accepted change always ends")
            .unwrap();
        assert!(matches!(*late, Err(FileError::Gone)));
        owner.reclaimed().await;
        assert_eq!(fs.calls("mkdir"), 1);
        // Kept results stay readable after the close.
        let again = page
            .change(1, server("first"), mkdir_at("/home/u/a"))
            .await
            .unwrap();
        assert!(Arc::ptr_eq(&kept, &again));
    }

    #[tokio::test(start_paused = true)]
    async fn a_reader_that_leaves_lets_go_of_its_dial_and_its_permit_wait() {
        crate::files::fake::bounded(cancel_reader()).await;
    }

    async fn cancel_reader() {
        let Harness {
            fs,
            page,
            local,
            pools,
            ..
        } = harness();
        fs.file("/home/u/f", b"abc");
        // A content read that leaves during the dial stops it: the late
        // connection is closed once, before any use.
        fs.hold("connect");
        let export = tokio::spawn({
            let page = page.clone();
            async move {
                page.export("/home/u/f".into(), "f".into(), 1, server("first"))
                    .await
            }
        });
        fs.entered("connect", 1).await;
        export.abort();
        let _ = export.await;
        fs.release("connect");
        tokio::time::timeout(Duration::from_secs(10), page.stat(HOME.into()))
            .await
            .expect("the next job runs")
            .unwrap();
        assert_eq!((fs.connections(), fs.aborts()), (2, 1));
        assert_eq!(
            (fs.calls("open"), local.next.load(Ordering::Acquire)),
            (0, 0)
        );
        // Leaving while every file permit is busy elsewhere: the wait is
        // withdrawn well before its limit, and the permits stay where they are.
        let other = Owner::default();
        let busy = [
            pools.acquire(Work::File, &other).await.unwrap(),
            pools.acquire(Work::File, &other).await.unwrap(),
        ];
        let export = tokio::spawn({
            let page = page.clone();
            async move {
                page.export("/home/u/f".into(), "f".into(), 2, server("first"))
                    .await
            }
        });
        fs.entered("open", 1).await;
        assert_eq!(local.next.load(Ordering::Acquire), 1);
        export.abort();
        let _ = export.await;
        tokio::time::timeout(Duration::from_secs(10), page.stat(HOME.into()))
            .await
            .expect("leaving withdraws the permit wait")
            .unwrap();
        let (opened, closed) = fs.handles();
        assert_eq!((opened, closed, fs.calls("read")), (1, 1, 0));
        drop(busy);

        // A listing whose requester left during the dial keeps the
        // connection for the next job but never starts on it.
        let Harness { fs, page, .. } = harness();
        fs.hold("connect");
        let listing = tokio::spawn({
            let page = page.clone();
            async move { page.list(HOME.into()).await }
        });
        fs.entered("connect", 1).await;
        listing.abort();
        let _ = listing.await;
        fs.release("connect");
        page.stat(HOME.into()).await.unwrap();
        assert_eq!((fs.calls("opendir"), fs.connections()), (0, 1));
    }

    #[tokio::test(start_paused = true)]
    async fn a_text_that_grows_moves_to_disk_and_one_past_its_limit_is_never_named() {
        crate::files::fake::bounded(grow_text()).await;
    }

    async fn grow_text() {
        let Harness {
            fs, page, local, ..
        } = harness();
        page.connect().await.unwrap();
        // A small text grows past the editable size while it is probed: the
        // read starts over into a private copy.
        fs.file("/home/u/g.txt", b"abc");
        fs.hold("read");
        let preview = tokio::spawn({
            let page = page.clone();
            async move { page.preview("/home/u/g.txt".into(), false, 1, None).await }
        });
        fs.entered("read", 1).await;
        fs.file("/home/u/g.txt", &vec![b'a'; 6_000_000]);
        fs.release("read");
        let Preview::Stored {
            size, text, token, ..
        } = preview.await.unwrap().unwrap()
        else {
            panic!("not stored")
        };
        assert_eq!((size, text), (6_000_000, true));
        assert_eq!(
            std::fs::read(local.dir.join(token.to_string()))
                .unwrap()
                .len(),
            6_000_000
        );
        // One that grows past the hard limit is reported oversized; its copy
        // is closed and never named.
        fs.file("/home/u/h.txt", &vec![b'a'; 6_000_000]);
        let reads = fs.calls("read");
        fs.hold("read");
        let preview = tokio::spawn({
            let page = page.clone();
            async move { page.preview("/home/u/h.txt".into(), false, 2, None).await }
        });
        fs.entered("read", reads + 1).await;
        fs.file("/home/u/h.txt", &vec![b'a'; 50_000_001]);
        fs.release("read");
        assert!(matches!(
            preview.await.unwrap().unwrap(),
            Preview::OversizedText {
                hard: 50_000_000,
                ..
            }
        ));
        assert_eq!(local.next.load(Ordering::Acquire), 2);
        let (opened, closed) = fs.handles();
        assert_eq!(opened, closed);
    }

    /// Leaves a request once its job reached `op`: the requester goes away and
    /// `op` completes before the job is polled again.
    async fn leave_at<F: Future>(fs: &Fs, op: &'static str, count: usize, request: F) {
        let mut request = Box::pin(request);
        assert!(
            request
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop()))
                .is_pending()
        );
        fs.entered(op, count).await;
        drop(request);
        fs.release(op);
    }

    #[tokio::test(start_paused = true)]
    async fn a_requester_that_left_is_seen_before_the_job_steps_again() {
        crate::files::fake::bounded(leave_during_read()).await;
    }

    async fn leave_during_read() {
        let Harness {
            fs, page, local, ..
        } = harness();
        fs.file("/home/u/a.png", &vec![7u8; 100_000]);
        // The departure and the read's completion are both ready when the job
        // is polled again; whichever a select would poll first, the departure
        // wins every time, so nothing read after it reaches the copy.
        for read in 1..=24 {
            let reads = fs.calls("read");
            fs.hold("read");
            leave_at(
                &fs,
                "read",
                reads + 1,
                page.preview("/home/u/a.png".into(), false, read, None),
            )
            .await;
            tokio::time::timeout(Duration::from_secs(10), page.stat(HOME.into()))
                .await
                .expect("the next job runs")
                .unwrap();
            let progress = *page.progress().borrow();
            assert_eq!((progress.read, progress.loaded), (read, 0), "read {read}");
            let copy = local
                .dir
                .join(local.next.load(Ordering::Acquire).to_string());
            assert_eq!(std::fs::metadata(copy).unwrap().len(), 0, "read {read}");
        }
        let (opened, closed) = fs.handles();
        assert_eq!(opened, closed);
    }

    /// Runs `op` of a streaming job while its requester leaves on another
    /// thread, all inside one poll of the job.
    fn leave_inside(fs: &Fs, op: &'static str, request: impl Future + Send + 'static) {
        let (reached, at) = std::sync::mpsc::channel();
        let (go, wait) = std::sync::mpsc::channel::<()>();
        fs.stall(op, move || {
            reached.send(()).unwrap();
            wait.recv_timeout(Duration::from_secs(10))
                .unwrap_or_else(|_| panic!("the requester never left during {op}"));
        });
        let mut request = Box::pin(request);
        assert!(
            request
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop()))
                .is_pending()
        );
        at.recv_timeout(Duration::from_secs(10))
            .unwrap_or_else(|_| panic!("the job never reached {op}"));
        drop(request);
        go.send(()).unwrap();
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_result_nobody_takes_retires_the_connection() {
        crate::files::fake::bounded(leave_after_result()).await;
    }

    async fn leave_after_result() {
        let Harness { fs, page, .. } = harness();
        page.connect().await.unwrap();
        fs.file("/home/u/t.log", b"line\n");
        // The tail finishes in the very poll its requester left in, so only
        // the failed delivery sees the departure.
        leave_inside(&fs, "close", {
            let page = page.clone();
            async move { page.tail("/home/u/t.log".into(), None).await }
        });
        tokio::time::timeout(Duration::from_secs(10), page.stat(HOME.into()))
            .await
            .expect("the next job runs")
            .unwrap();
        assert_eq!((fs.aborts(), fs.connections()), (1, 2));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_requester_that_left_is_not_retried_for() {
        crate::files::fake::bounded(leave_before_retry()).await;
    }

    async fn leave_before_retry() {
        let Harness { fs, page, .. } = harness();
        page.connect().await.unwrap();
        fs.file("/home/u/t.log", b"line\n");
        // The first attempt fails in the poll its requester left in: no
        // departure was marked yet, but the retry checks the receiver.
        fs.fail("evidence", reset());
        leave_inside(&fs, "evidence", {
            let page = page.clone();
            async move { page.tail("/home/u/t.log".into(), None).await }
        });
        tokio::time::timeout(Duration::from_secs(10), page.stat(HOME.into()))
            .await
            .expect("the next job runs")
            .unwrap();
        assert_eq!((fs.calls("evidence"), fs.connections()), (1, 2));
    }

    #[tokio::test(start_paused = true)]
    async fn a_large_listing_yields_while_it_is_converted() {
        crate::files::fake::bounded(count_listing_polls()).await;
    }

    async fn count_listing_polls() {
        let Harness { fs, page, .. } = harness();
        fs.dir("/home/u/big");
        // Names a listing filters out still count toward the budget.
        for i in 0..2100 {
            fs.file(&format!("/home/u/big/x\0{i}"), b"");
        }
        for i in 0..5 {
            fs.file(&format!("/home/u/big/ok{i}"), b"");
        }
        let entries = page.list("/home/u/big".into()).await.unwrap().entries;
        assert_eq!(entries.len(), 5);
        // The listing itself is ready at once; each pending poll is one yield.
        let remote = Arc::new(
            fs.connector()
                .connect(Owner::default(), Stop::default(), None)
                .await
                .unwrap(),
        );
        let mut listing = Box::pin(list(remote, "/home/u/big".into()));
        let mut polls = 0;
        let entries = loop {
            polls += 1;
            assert!(polls <= 3, "listing failed to complete in three polls");
            if let std::task::Poll::Ready(result) = listing
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop()))
            {
                break result.unwrap();
            }
        };
        assert_eq!((entries.entries.len(), polls), (5, 3));
    }
}
