// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A queue run has one checkpoint writer and one current attempt. A cancelled
//! attempt can drain in parallel, keeping its destination and quota until exit.
use super::{
    Dialed, FileError, LocalRefusal, Registry,
    attach::Sources,
    checkpoint,
    fault::{network_lost, refused},
    local::{CreateKind, HostFiles, OpenMode, Opened},
    queue::{Discard, Discarded, Failure, Job, Removal, Row, Sent, Storage, Ticket, Version},
    registry::Stamp,
    remote::{Connector, Dialer, Remote, RemoteFile, SshHandshake, Stop, connect_expecting},
    targets::{Evidence, Key, Operation, Outcome, Purpose, Refused},
};
use crate::{
    Kernel,
    control::OperationId,
    executor::{Owner, Phase, Work},
    identity::SessionNetworkEpoch,
    platform::{HostAnswer as Answer, HostRequest},
    port::Unanswered,
    store::{StoreReply, TransferBlock, TransferBlocks},
};
use moke_domain::{
    EffectiveTarget, RouteNetworkConfig, TransferAction, TransferDigest, TransferEffect,
    TransferFacts, TransferInput, TransferPlan, TransferResult as ResultKind, TransferSource,
    TransferStage, UPLOAD_BATCH_BYTES, finish_transfer, plan_transfer, remote_parent,
    transfer_authorized,
};
use moke_ssh::{HostKeys, SftpAttrs, SshError};
use std::{
    io::{Read, Seek, SeekFrom, Write},
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{sync::watch, time::Instant};

#[derive(Clone)]
pub enum TransferCall {
    Attempt {
        run: u64,
        task: String,
        attempt: u64,
        host: String,
        upload: bool,
        uri: String,
        tree: String,
        name: String,
    },
    Destination {
        host: String,
    },
    Localize {
        problems: Vec<Failure>,
    },
    Explain {
        root: OperationId,
        notice: Option<String>,
    },
    DrainPipes,
    Drain,
    /// The length now of an entry the queue created in system downloads, and
    /// when its file last changed, in nanoseconds. Refused as missing when
    /// the entry is gone.
    Measure {
        uri: String,
    },
    /// Delete that entry if its file still has `length` and last changed at
    /// `modified`. The host measures it again right before deleting, which
    /// catches a change since the last measurement but not a program writing
    /// at that very moment. Done once the entry is gone, answered with the
    /// new measurement when it differs, refused while the entry is still
    /// there after trying. A plain failure means that the request ended
    /// before anything was tried.
    Discard {
        uri: String,
        length: u64,
        modified: i64,
    },
}
impl TransferCall {
    pub(crate) fn accepts(&self, a: &Answer) -> bool {
        matches!(
            (self, a),
            (_, Answer::Failed | Answer::Failure { .. })
                | (Self::Attempt { .. }, Answer::Attempt { .. })
                | (Self::Destination { .. }, Answer::Destination { .. })
                | (Self::Localize { .. }, Answer::Localized { .. })
                | (Self::Explain { .. }, Answer::Explained { .. })
                | (
                    Self::Measure { .. } | Self::Discard { .. },
                    Answer::Stat { .. } | Answer::Refused { .. }
                )
                | (
                    Self::DrainPipes | Self::Drain | Self::Discard { .. },
                    Answer::Done
                )
        )
    }
    fn request(self) -> HostRequest {
        HostRequest::Transfer { call: self }
    }
}

pub fn stamp(binding: OperationId, target: &EffectiveTarget, epoch: u64) -> Option<Stamp> {
    target.network.as_ref().map(|n| Stamp {
        binding,
        network: n.id.clone(),
        epoch: SessionNetworkEpoch(epoch),
    })
}

fn authorized(row: &Row, target: &EffectiveTarget) -> bool {
    let mut destination = row.destination.clone();
    // A login to the tailnet raises its revision and may lead to another
    // account. A task that turns away from any other server is let pass.
    if row.server.is_some()
        && let (Some(d), Some(n)) = (&mut destination, &target.network)
        && matches!(n.config, RouteNetworkConfig::Tailscale { .. })
    {
        d.network_revision = Some(n.revision);
    }
    row.host == target.host.id
        && transfer_authorized(
            destination.as_ref(),
            target.host.telnet,
            target.host.endpoint.clone(),
            target.jump.as_ref().map(|j| j.endpoint.clone()),
            target.network.as_ref(),
        )
}

pub struct Transfers {
    kernel: &'static Kernel,
    root: OperationId,
    pub run: u64,
    finished: watch::Sender<bool>,
    bulk: Owner,
    blocks: TransferBlocks,
    downloads: String,
}
impl Transfers {
    pub fn start(
        kernel: &'static Kernel,
        root: OperationId,
        downloads: String,
    ) -> Option<Arc<Self>> {
        let blocks = kernel.store.transfer_blocks()?;
        let run = kernel.files.start_queue(&downloads)?;
        let this = Arc::new(Self {
            kernel,
            root,
            run,
            finished: watch::Sender::new(false),
            bulk: Owner::default(),
            blocks,
            downloads,
        });
        let worker = this.clone();
        kernel.handle().spawn(async move {
            tokio::join!(worker.checkpoints(), worker.pump());
            worker.blocks.seal(worker.run).await;
            worker.finished.send_replace(true);
        });
        Some(this)
    }
    /// Delete a failed download's own file, then remove its row. Registered
    /// before the first wait, so a command that follows finds the row held.
    /// The work finishes on the runtime even if the caller goes away.
    pub async fn discard(&self, id: String) -> Discarded {
        let (kernel, root) = (self.kernel, self.root);
        let discard = match kernel.files.begin_discard(self.run, &id) {
            Ok(discard) => discard,
            Err(outcome) => return outcome,
        };
        kernel
            .handle()
            .spawn(delete(&kernel.files, &kernel.port, root, discard))
            .await
            .unwrap_or(Discarded::Failed)
    }
    pub async fn stop(&self) {
        self.kernel.files.stop_queue(self.run);
        self.bulk.revoke();
        let _ = self.finished.subscribe().wait_for(|v| *v).await;
    }
    /// Keep large restores, checkpoint copies and foreign projections off
    /// the runtime workers. Never hold the admission lock while awaiting a slot.
    pub async fn rows<T: Send + 'static>(
        &self,
        incoming: usize,
        work: impl FnOnce(&Registry, u64) -> T + Send + 'static,
    ) -> Option<T> {
        let kernel = self.kernel;
        let run = self.run;
        let owner = self.bulk.clone();
        kernel
            .handle()
            .spawn(async move {
                let count = kernel.files.book.lock().unwrap().queue.entries.len();
                if count.saturating_add(incoming) <= 1024 {
                    return Some(work(&kernel.files, run));
                }
                loop {
                    if owner.phase() != Phase::Open {
                        return None;
                    }
                    if let Ok(permit) = kernel.pools.acquire(Work::Cpu, &owner).await {
                        return tokio::task::spawn_blocking(move || {
                            let _permit = permit;
                            work(&kernel.files, run)
                        })
                        .await
                        .ok();
                    }
                    tokio::select! {
                        _=owner.cancelled()=>return None,
                        _=tokio::time::sleep(crate::platform::RETRY)=>(),
                    }
                }
            })
            .await
            .ok()
            .flatten()
    }
    async fn restore_rows(&self) -> Result<checkpoint::Loaded, ()> {
        let reply = self
            .blocks
            .request(self.run, TransferBlock::Read)
            .await
            .map_err(|_| ())?;
        match reply {
            StoreReply::Missing { .. } => Ok(checkpoint::Loaded::default()),
            StoreReply::Present { bytes, version } => {
                let downloads = self.downloads.clone();
                let loaded = self
                    .rows(bytes.as_ref().len(), move |_, _| {
                        checkpoint::decode(bytes.as_ref(), &downloads)
                    })
                    .await
                    .ok_or(())?;
                // The original must have a durable backup before the queue can
                // produce a snapshot without what was not taken over.
                let loaded = match loaded {
                    Some(loaded) if loaded.discarded.is_none() => return Ok(loaded),
                    Some(loaded) => loaded,
                    None => checkpoint::Loaded {
                        reset: true,
                        ..Default::default()
                    },
                };
                let backup = TransferBlock::Backup { version };
                if !matches!(self.blocks.request(self.run, backup).await,
                    Ok(StoreReply::Durable { version: saved }) if version == saved)
                {
                    return Err(());
                }
                Ok(loaded)
            }
            StoreReply::TransferReset => Ok(checkpoint::Loaded {
                reset: true,
                ..Default::default()
            }),
            _ => Err(()),
        }
    }

    async fn save_rows(&self, seq: u64, mut rows: Vec<Row>) -> Result<(), bool> {
        // Keep error descriptions in the system language. The host only
        // translates the pending messages, never the checkpoint rows.
        let problems: Vec<_> = rows
            .iter()
            .filter_map(|r| r.error.as_ref())
            .filter(|e| !matches!(e, Failure::Text(_)))
            .cloned()
            .collect();
        if !problems.is_empty() {
            let count = problems.len();
            let call = TransferCall::Localize { problems };
            let Ok((Answer::Localized { messages }, _)) =
                self.kernel.port.ask(self.root, call.request()).await
            else {
                return Err(false);
            };
            if messages.len() != count {
                return Err(false);
            }
            let issues = rows
                .iter_mut()
                .filter(|r| !matches!(r.error, None | Some(Failure::Text(_))));
            for (row, text) in issues.zip(messages) {
                row.error = Some(Failure::Text(text));
            }
        }
        let bytes = self
            .rows(rows.len(), move |_, _| {
                checkpoint::encode(&rows).into_bytes().into()
            })
            .await
            .ok_or(false)?;
        if !self.kernel.files.running(self.run) {
            return Err(false);
        }
        match self
            .blocks
            .request(self.run, TransferBlock::Write { seq, bytes })
            .await
        {
            Ok(StoreReply::Durable { .. }) => Ok(()),
            Ok(StoreReply::Io) => Err(true),
            _ => Err(false),
        }
    }

    async fn checkpoints(&self) {
        let registry = &self.kernel.files;
        let mut signal = registry.changes();
        let mut delay = Duration::from_millis(500);
        loop {
            signal.borrow_and_update();
            let Some((loading, checkpoint, retry)) = self
                .rows(0, |registry, _| {
                    let book = registry.book.lock().unwrap();
                    let q = &book.queue;
                    (
                        matches!(q.storage, Storage::Loading | Storage::ReadFailed),
                        q.checkpoint(),
                        q.retry_storage,
                    )
                })
                .await
            else {
                return;
            };
            if !registry.running(self.run) {
                return;
            }
            let failed = if loading {
                let loaded = self.restore_rows().await;
                let count = loaded.as_ref().map_or(0, |l| l.rows.len());
                let Some(failed) = self
                    .rows(count, move |registry, run| {
                        let mut book = registry.book.lock().unwrap();
                        let q = &mut book.queue;
                        if !q.live(run) {
                            return false;
                        }
                        if let Ok(loaded) = loaded {
                            q.restore(run, loaded.rows, loaded.discarded, loaded.reset);
                            false
                        } else {
                            q.storage = Storage::ReadFailed;
                            true
                        }
                    })
                    .await
                else {
                    return;
                };
                failed
            } else if let Some((seq, rows)) = checkpoint {
                let saved = self.save_rows(seq, rows).await;
                registry
                    .book
                    .lock()
                    .unwrap()
                    .queue
                    .saved(self.run, seq, saved);
                saved.is_err()
            } else {
                let _ = signal.changed().await;
                continue;
            };
            registry.notify();
            if !failed {
                delay = Duration::from_millis(500);
                continue;
            }
            let until = Instant::now() + delay;
            loop {
                signal.borrow_and_update();
                {
                    let b = registry.book.lock().unwrap();
                    if !b.queue.live(self.run) || b.queue.retry_storage != retry {
                        break;
                    }
                }
                if tokio::time::timeout_at(until, signal.changed())
                    .await
                    .is_err()
                {
                    break;
                }
            }
            delay = (delay * 2).min(Duration::from_secs(30));
        }
    }
    async fn pump(&self) {
        let files = &self.kernel.files;
        let mut signal = files.changes();
        let mut tasks = tokio::task::JoinSet::new();
        loop {
            signal.borrow_and_update();
            if !files.book.lock().unwrap().queue.live(self.run) {
                break;
            }
            if tasks.len() < super::registry::ATTEMPTS
                && let Some(job) = files.claim_task(self.run)
            {
                let kernel = self.kernel;
                let root = self.root;
                tasks.spawn(async move { acquire(kernel, root, job).await });
            }
            tokio::select! {
                _=signal.changed()=>(),
                Some(result)=tasks.join_next(),if !tasks.is_empty()=>{result.expect("transfer worker failed");}
            }
        }
        while let Some(result) = tasks.join_next().await {
            result.expect("transfer worker failed");
        }
    }
}

async fn delete(
    files: &Registry,
    port: &crate::port::Port,
    root: OperationId,
    discard: Discard,
) -> Discarded {
    let removal = remove_partial(port, root, &discard).await;
    files.settle_discard(discard, removal)
}

/// Ask the host to delete a file only after measuring that it is still the one
/// the task left. A deletion the host took on is waited for however long it
/// runs. Only a request the host never took ends without its answer.
async fn remove_partial(port: &crate::port::Port, root: OperationId, discard: &Discard) -> Removal {
    let uri = || discard.uri.clone();
    let checked = |length: Option<u64>, modified: Option<i64>| {
        let length = length.ok_or(Removal::Stuck)?;
        modified
            .map(|modified| Version { length, modified })
            .filter(|now| discard.left.holds(*now))
            .ok_or(Removal::Changed)
    };
    let measured = port
        .try_ask(root, TransferCall::Measure { uri: uri() }.request())
        .await;
    let found = match measured {
        Ok((
            Answer::Stat {
                length, modified, ..
            },
            _,
        )) => checked(length, modified),
        Ok((
            Answer::Refused {
                reason: LocalRefusal::Missing,
            },
            _,
        )) => Err(Removal::Gone),
        Ok((Answer::Refused { .. }, _)) => Err(Removal::Stuck),
        Ok(_) | Err(_) => Err(Removal::NotRun),
    };
    let Version { length, modified } = match found {
        Ok(found) => found,
        Err(removal) => return removal,
    };
    let call = TransferCall::Discard {
        uri: uri(),
        length,
        modified,
    };
    match port.try_ask(root, call.request()).await {
        Ok((
            Answer::Done
            | Answer::Refused {
                reason: LocalRefusal::Missing,
            },
            _,
        )) => Removal::Gone,
        // Not deleted, since the file changed after it was measured.
        Ok((
            Answer::Stat {
                length, modified, ..
            },
            _,
        )) => checked(length, modified).err().unwrap_or(Removal::NotRun),
        Ok((Answer::Refused { .. }, _)) => Removal::Stuck,
        Ok(_) | Err(_) => Removal::NotRun,
    }
}

fn settle(files: &Registry, t: &Ticket, result: Result<i64, Failure>, attrs: Option<SftpAttrs>) {
    if files.book.lock().unwrap().queue.settle(t, result, attrs) {
        files.notify()
    }
}

/// Let the next one have what an attempt held, once all of it was closed.
fn leave(files: &Registry, t: &Ticket, written: &Mutex<Written>) {
    let w = std::mem::take(&mut *written.lock().unwrap());
    let mut b = files.book.lock().unwrap();
    b.queue.leave(t, &w.uri, w.left, w.changed);
    b.targets.exit(t);
}

async fn acquire(kernel: &'static Kernel, source: OperationId, job: Job) {
    let registry = &kernel.files;
    let t = &job.ticket;
    let row = &job.row;
    let request = TransferCall::Attempt {
        run: t.run,
        task: t.task.clone(),
        attempt: t.attempt,
        host: row.host.clone(),
        upload: row.upload,
        uri: row.uri.clone(),
        tree: row.tree.clone(),
        name: row.name.clone(),
    };
    let mut changes = registry.changes();
    let retired = async {
        loop {
            changes.borrow_and_update();
            if registry.book.lock().unwrap().queue.current(t).is_none() {
                return;
            }
            let _ = changes.changed().await;
        }
    };
    let answer = tokio::select! {
        biased;
        _=retired=>return,
        answer=kernel.port.ask(source,request.request())=>answer
    };
    let (resource, target, epoch, binding, child) = match answer {
        Ok((
            Answer::Attempt {
                resource,
                target,
                epoch,
                binding,
            },
            child,
        )) => (resource, target, epoch, binding, child),
        Ok((Answer::Failure { message, .. }, _)) => {
            return settle(registry, t, Err(Failure::Text(message)), None);
        }
        _ => return settle(registry, t, Err(row.changed()), None),
    };
    if !authorized(row, &target) {
        return settle(registry, t, Err(row.changed()), None);
    }
    let root = OperationId {
        instance: source.instance,
        serial: resource,
    };
    let Ok(owner) = registry.accept_attempt(t, root, stamp(binding, &target, epoch)) else {
        return settle(registry, t, Err(Failure::Interrupted), None);
    };
    let worker = owner.enter();
    let local = HostFiles {
        port: kernel.port.clone(),
        root,
        lane: kernel.lane.clone(),
    };
    let target = Arc::new(target);
    let connector = Dialer {
        port: kernel.port.clone(),
        root,
        target: target.clone(),
        epoch,
        handshake: SshHandshake {
            target,
            executor: kernel.ssh.clone(),
        },
        notice: Arc::default(),
    };
    let attempt = Attempt {
        job: &job,
        files: registry,
        owner: &owner,
        local: &local,
        pools: &kernel.pools,
        started: Instant::now(),
        written: Arc::default(),
    };
    let written = attempt.written.clone();
    let (result, observed) = attempt.run(&connector).await;
    let result = match result {
        Ok(pos) => Ok(pos),
        Err(Error::Reason(f)) => Err(f),
        Err(Error::File(error) | Error::Lost(error)) => {
            let notice = connector.notice.lock().unwrap().take();
            registry.book.lock().unwrap().errors.insert(root, error);
            let reply = kernel
                .port
                .ask(root, TransferCall::Explain { root, notice }.request())
                .await;
            registry.book.lock().unwrap().errors.remove(&root);
            Err(match reply {
                Ok((Answer::Explained { text }, _)) => Failure::Text(text),
                _ => Failure::Result(ResultKind::Unverifiable),
            })
        }
    };
    settle(registry, t, result, observed);
    kernel.files_cancel(root);
    drop(worker);
    drain_attempt(&owner, |call| drain_host(&kernel.port, root, call)).await;
    while !kernel.files_drain(root).await && registry.lookup(root).is_some() {
        tokio::time::sleep(crate::platform::RETRY).await;
    }
    leave(registry, t, &written);
    registry.notify();
    drop(child);
}

async fn drain_attempt<F: Future<Output = ()>>(
    owner: &Owner,
    mut send: impl FnMut(TransferCall) -> F,
) {
    // Pipes must unblock workers first. A direct provider must not see a
    // close until both the writer and the duplicate's cleanup have exited.
    send(TransferCall::DrainPipes).await;
    owner.reclaimed().await;
    send(TransferCall::Drain).await;
}

async fn drain_host(port: &crate::port::Port, root: OperationId, call: TransferCall) {
    // The host seals the copy group before it waits. A lost answer can
    // safely be requested again, and never grants the next writer a turn.
    loop {
        match port.try_ask(root, call.clone().request()).await {
            Ok((Answer::Done, _)) | Err(Unanswered::Closed) => break,
            _ => tokio::time::sleep(crate::platform::RETRY).await,
        }
    }
}

#[derive(Debug)]
enum Error {
    Reason(Failure),
    File(FileError),
    /// The network failed before the server answered the first question.
    /// Nothing was changed there or here, so the attempt may begin again.
    Lost(FileError),
}
type ResultOf<T> = Result<T, Error>;
fn confirm() -> Error {
    Error::Reason(Failure::Result(ResultKind::NeedsConfirmation))
}
fn interrupted() -> Error {
    Error::Reason(Failure::Interrupted)
}
fn unverified() -> Error {
    Error::Reason(Failure::Result(ResultKind::Unverifiable))
}
fn changed() -> Error {
    Error::Reason(Failure::Result(ResultKind::Changed))
}
fn failed(stage: TransferStage, confirmed: i64, effect: TransferEffect) -> Error {
    Error::Reason(Failure::Result(ResultKind::Failed {
        stage,
        confirmed,
        effect,
    }))
}
impl From<FileError> for Error {
    fn from(e: FileError) -> Self {
        Self::File(e)
    }
}
impl From<SshError> for Error {
    fn from(e: SshError) -> Self {
        Self::File(FileError::operation(e))
    }
}
impl From<Refused> for Error {
    fn from(_: Refused) -> Self {
        confirm()
    }
}
struct Attempt<'a> {
    job: &'a Job,
    files: &'a Registry,
    owner: &'a Owner,
    local: &'a HostFiles,
    pools: &'a crate::executor::Pools,
    started: Instant,
    /// Kept by the writer itself, which may outlive a cancelled attempt.
    written: Arc<Mutex<Written>>,
}
/// The local file of a download.
#[derive(Default)]
struct Written {
    uri: String,
    /// What it was like after the last write, if every write to it so far was
    /// one of this task.
    left: Option<Version>,
    /// Something else wrote to it. What this task wrote may be gone.
    changed: bool,
}
impl Written {
    /// Whether the file is still as this task left it, as far as that is
    /// known. A longer one than was noted last is not as noted, but the app
    /// may have been killed after it had written more. Then nothing is known.
    fn check(&mut self, now: Option<Version>) -> ResultOf<()> {
        match (self.left, now) {
            (Some(left), Some(now)) if left.length < now.length => self.left = None,
            (Some(left), now) if !now.is_some_and(|now| left.holds(now)) => {
                self.changed = true;
                return Err(confirm());
            }
            _ => (),
        }
        Ok(())
    }
}
/// `None` for what is no file, as when a provider takes a stream.
fn version(file: &std::fs::File) -> Option<Version> {
    use std::os::unix::fs::MetadataExt;
    let data = file.metadata().ok().filter(|m| m.is_file())?;
    let modified = data.mtime().checked_mul(1_000_000_000)?;
    Some(Version {
        length: data.len(),
        modified: modified.checked_add(data.mtime_nsec())?,
    })
}

/// The answer to the first question of an attempt that changed nothing yet.
fn first<T>(answer: ResultOf<T>) -> ResultOf<T> {
    answer.map_err(|e| match e {
        Error::File(FileError::Operation { error }) if network_lost(&error) => {
            Error::Lost(FileError::Operation { error })
        }
        e => e,
    })
}

async fn inspect(remote: &impl Remote, path: &str) -> ResultOf<Option<SftpAttrs>> {
    match remote.lstat(path).await {
        Ok(a)
            if a.mode.is_some_and(|m| m & 0o170000 == 0o100000)
                && a.size.is_some()
                && a.mtime.is_some() =>
        {
            Ok(Some(a))
        }
        Ok(_) => Err(unverified()),
        Err(SshError::Sftp { status: 2 }) => Ok(None),
        Err(e) => Err(e.into()),
    }
}

fn outcome<T>(result: &Result<T, SshError>) -> Outcome {
    match result {
        Ok(_) => Outcome::Done,
        Err(SshError::Sftp { .. }) => Outcome::Failed,
        _ => Outcome::Unknown,
    }
}

impl Attempt<'_> {
    fn ticket(&self) -> &Ticket {
        &self.job.ticket
    }
    fn check(&self) -> ResultOf<()> {
        if self.owner.phase() == Phase::Open {
            Ok(())
        } else {
            Err(interrupted())
        }
    }
    /// Whether the task still leads to the same place, asked before anything
    /// is written. Only another place can say that it does not. Without one,
    /// as when the process was suspended meanwhile or the host cannot tell,
    /// nothing is known, so it is asked again, a few times at most.
    async fn destination(&self) -> ResultOf<()> {
        let row = &self.job.row;
        for left in (0..3).rev() {
            self.check()?;
            let request = TransferCall::Destination {
                host: row.host.clone(),
            };
            let port = &self.local.port;
            match port.try_ask(self.local.root, request.request()).await {
                Ok((
                    Answer::Destination {
                        target,
                        binding,
                        epoch,
                    },
                    _,
                )) => {
                    let same = stamp(binding, &target, epoch) == self.job.stamp
                        && authorized(row, &target);
                    if !same {
                        return Err(Error::Reason(row.changed()));
                    }
                    return self.check();
                }
                Ok(_) | Err(Unanswered::Refused) if left > 0 => {
                    tokio::time::sleep(crate::platform::RETRY).await;
                }
                Ok(_) | Err(Unanswered::Refused | Unanswered::Dropped) => (),
                Err(Unanswered::Closed) => break,
            }
        }
        Err(interrupted())
    }
    /// Whether an upload still goes to the folder it was selected for, however
    /// long it waited. A link on the way to that may be pointed elsewhere by
    /// now, or stand in its place. If that happens after the answer, a new
    /// file may still be made there.
    async fn folder(&self, remote: &impl Remote) -> ResultOf<()> {
        let row = &self.job.row;
        let Some(folder) = &row.folder else {
            return Ok(());
        };
        match remote.canonicalize(&remote_parent(&row.path)).await {
            Ok(now) if now == *folder => Ok(()),
            Err(error) if !refused(&error) => Err(error.into()),
            Ok(_) | Err(_) => Err(Error::Reason(Failure::OtherFolder)),
        }
    }
    async fn claim(&self, key: Key) -> ResultOf<()> {
        let mut signal = self.files.changes();
        tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                signal.borrow_and_update();
                {
                    let mut b = self.files.book.lock().unwrap();
                    self.check()?;
                    if b.queue.current(self.ticket()).is_none() {
                        return Err(interrupted());
                    }
                    match b.targets.claim(&key, self.ticket()) {
                        Ok(()) => return Ok(()),
                        Err(Refused::Wait) => (),
                        Err(e) => return Err(e.into()),
                    }
                }
                let _ = signal.changed().await;
            }
        })
        .await
        .map_err(|_| confirm())?
    }
    fn evidence<T>(&self, action: impl FnOnce(&mut Evidence) -> ResultOf<T>) -> ResultOf<T> {
        let mut b = self.files.book.lock().unwrap();
        self.check()?;
        if b.queue.current(self.ticket()).is_none() {
            return Err(interrupted());
        }
        action(b.targets.held(self.ticket())?)
    }
    fn begin(&self, p: Purpose, op: Operation) -> ResultOf<()> {
        self.evidence(|e| Ok(e.begin(self.ticket(), p, op)?))
    }
    fn end(&self, status: Outcome) {
        if let Ok(e) = self.files.book.lock().unwrap().targets.held(self.ticket()) {
            e.end(status)
        }
    }
    fn update(&self, edit: impl FnOnce(&mut super::queue::Entry)) -> ResultOf<()> {
        if !self
            .files
            .book
            .lock()
            .unwrap()
            .queue
            .update(self.ticket(), edit)
        {
            return Err(interrupted());
        }
        self.files.notify();
        Ok(())
    }
    fn progress(&self, pos: i64) {
        if self.files.book.lock().unwrap().queue.progress(
            self.ticket(),
            pos,
            self.started.elapsed(),
        ) {
            self.files.notify()
        }
    }
    async fn stat(&self, uri: &str) -> ResultOf<(TransferSource, Option<i64>)> {
        self.check()?;
        let result = self
            .local
            .port
            .ask(self.local.root, HostRequest::FileStat { uri: uri.into() })
            .await;
        match result {
            Ok((
                Answer::Stat {
                    size,
                    modified,
                    length,
                },
                _,
            )) => Ok((
                TransferSource {
                    path: uri.into(),
                    size: bounded_size(size)?,
                    modified,
                    uid: None,
                    gid: None,
                },
                bounded_size(length)?,
            )),
            Ok((Answer::Refused { reason }, _)) => Err(FileError::Local { kind: reason }.into()),
            _ => Err(unverified()),
        }
    }
    async fn local_open(&self, request: HostRequest) -> ResultOf<Opened> {
        self.check()?;
        let reservation = self.local.lane.reserve(self.owner)?;
        Ok(self.local.receive(request, reservation).await?)
    }
    async fn blocking<T: Send + 'static>(
        &self,
        f: impl FnOnce() -> ResultOf<T> + Send + 'static,
    ) -> ResultOf<T> {
        let permit = self
            .pools
            .acquire(Work::File, self.owner)
            .await
            .map_err(|_| FileError::Busy)?;
        self.check()?;
        tokio::task::spawn_blocking(move || {
            let _permit = permit;
            f()
        })
        .await
        .map_err(|_| unverified())?
    }
    async fn close(&self, opened: Opened, write: bool, pos: i64) -> ResultOf<()> {
        let sync = write && opened.syncable;
        self.blocking(move || {
            opened
                .descriptor
                .close(sync)
                .map_err(|_| failed(TransferStage::Close, pos, TransferEffect::Unknown))
        })
        .await?;
        if opened.adapted {
            self.local.finish(opened.resource).await?
        }
        Ok(())
    }
}
fn bounded_size(n: Option<u64>) -> ResultOf<Option<i64>> {
    n.map(i64::try_from).transpose().map_err(|_| unverified())
}
fn checked(plan: TransferPlan) -> ResultOf<TransferPlan> {
    match plan.action {
        TransferAction::Confirm => Err(confirm()),
        TransferAction::Changed => Err(changed()),
        TransferAction::Unverifiable => Err(unverified()),
        _ => Ok(plan),
    }
}
fn finished(
    plan: &TransferPlan,
    pos: i64,
    source_size: Option<i64>,
    target_size: Option<i64>,
) -> ResultOf<i64> {
    match finish_transfer(TransferFacts {
        start: plan.offset,
        pos,
        expected: plan.total,
        eof: true,
        closed: true,
        source_size,
        target_size,
        stop: None,
        failure: None,
        effect: TransferEffect::PossiblyPartial,
    }) {
        ResultKind::Completed { pos } => Ok(pos),
        other => Err(Error::Reason(Failure::Result(other))),
    }
}

// A host receipt can guard a direct file as well as a copy. Only the former
// supports seeking and synchronizing writes on the actual destination.
fn can_position(opened: &Opened) -> bool {
    opened.seekable && (!opened.adapted || opened.syncable)
}

fn unreadable() -> Error {
    Error::File(FileError::Local {
        kind: LocalRefusal::Unreadable,
    })
}

// Sample and position the same descriptor used for the subsequent copy. A
// failure to read says nothing about the contents, unlike a file that ends.
fn position(opened: &Opened, length: i64, plan: &TransferPlan) -> ResultOf<Vec<u8>> {
    use std::os::unix::fs::FileExt;
    let fault = |e: std::io::Error| match e.kind() {
        std::io::ErrorKind::UnexpectedEof => confirm(),
        _ => unreadable(),
    };
    let mut fd = opened.descriptor.file();
    let metadata = fd.metadata().map_err(fault)?;
    if !can_position(opened) || !metadata.is_file() || metadata.len() != length as u64 {
        return Err(confirm());
    }
    let offset = plan.offset as u64;
    let mut sample = vec![0; plan.sample_size as usize];
    fd.read_exact_at(&mut sample, offset - u64::from(plan.sample_size))
        .map_err(fault)?;
    if fd.seek(SeekFrom::Start(offset)).map_err(|_| confirm())? != offset {
        return Err(confirm());
    }
    Ok(sample)
}

/// Whether it can only be read from its start, and its provider tells
/// afterwards whether that was all of it.
fn streams(opened: &Opened) -> bool {
    !opened.seekable && opened.adapted
}

/// The next bytes, at most `limit`. None are left at the end.
fn read_next(opened: &Opened, limit: i64) -> std::io::Result<Vec<u8>> {
    let mut bytes = vec![0; limit.min(UPLOAD_BATCH_BYTES) as usize];
    let n = opened.descriptor.file().read(&mut bytes)?;
    bytes.truncate(n);
    Ok(bytes)
}

/// Bytes of a source that were read but not sent.
struct Block {
    /// What is left of it. `None` if these are its last bytes, which its
    /// provider confirmed.
    input: Option<Opened>,
    bytes: Vec<u8>,
    /// What the server has once it confirmed them.
    sent: Sent,
}

fn temporary(path: &str) -> ResultOf<String> {
    let mut bytes = [0; 16];
    getrandom::getrandom(&mut bytes).map_err(|_| unverified())?;
    let parent = path.rfind('/').map_or("", |n| &path[..=n]);
    Ok(format!(
        "{parent}.transfer-{:032x}",
        u128::from_ne_bytes(bytes)
    ))
}

/// Only a complete, closed upload can supply evidence for removal by name.
struct Temporary {
    path: String,
    before_close: SftpAttrs,
    digest: [u8; 32],
    chmod: Option<u32>,
}

impl Temporary {
    async fn cleanup(self, remote: &impl Remote) {
        let deadline = Instant::now() + Duration::from_secs(3);
        let _ = tokio::time::timeout_at(deadline, self.discard(remote, deadline)).await;
    }

    async fn discard(self, remote: &impl Remote, deadline: Instant) -> ResultOf<()> {
        let mut expected = self.before_close;
        let Some(size) = expected.size else {
            return Ok(());
        };
        if expected.uid.zip(expected.gid).is_none() || expected.mode.is_none() {
            return Ok(());
        }
        let Some(current) = inspect(remote, &self.path).await? else {
            return Ok(());
        };
        // A cancelled chmod may have succeeded without returning its reply.
        if let Some(mode) = self.chmod
            && current.mode == Some(0o100000 | mode)
        {
            expected.mode = current.mode;
        }
        if current != expected {
            return Ok(());
        }

        // Equal attributes alone do not identify the temporary. Read the
        // entire file through one handle and recheck both the handle and name.
        let file = remote.open(&self.path, 1, None).await?;
        if file.stat().await? != expected {
            return Ok(());
        }
        let mut digest = TransferDigest::default();
        let mut pos = 0;
        while pos < size {
            let length = (size - pos).min(64 * 1024) as u32;
            let data = file.read_at(pos, length).await?;
            if data.is_empty() || data.len() > length as usize {
                return Ok(());
            }
            digest.update(&data);
            pos += data.len() as u64;
            tokio::task::yield_now().await;
        }
        if !file.read_at(pos, 1).await?.is_empty()
            || digest.finish() != self.digest
            || file.stat().await? != expected
        {
            return Ok(());
        }
        file.close().await?;
        if remote.lstat(&self.path).await? == expected {
            // The final reply and the timer can become ready in the same poll.
            if Instant::now() >= deadline {
                return Ok(());
            }
            remote.remove(&self.path).await?;
        }
        Ok(())
    }
}

impl Attempt<'_> {
    /// Before anything is read or written: a task stays with its server.
    fn keep_to(&self, reached: HostKeys) -> ResultOf<()> {
        let row = &self.job.row;
        let jump = row.destination.as_ref().is_some_and(|d| d.jump.is_some());
        match &row.server {
            Some(server) if server.same_servers(&reached) => Ok(()),
            Some(_) => Err(Error::Reason(Failure::OtherServer)),
            None if reached.complete(jump) => self.update(|e| e.row.server = Some(reached)),
            None => Err(unverified()),
        }
    }

    /// Runs on a connection of its own, and once more on another one if the
    /// network failed before anything was changed. The second one has to lead
    /// to the same place, and to the same server if one was reached.
    async fn run<C: Connector>(&self, connector: &C) -> (ResultOf<i64>, Option<SftpAttrs>) {
        let mut server = self.job.row.server.clone();
        let ended = self.run_once(connector, &mut server).await;
        if !matches!(ended.0, Err(Error::Lost(_))) {
            return ended;
        }
        let same = tokio::select! {
            biased;
            _ = self.owner.cancelled() => Err(interrupted()),
            same = self.destination() => same,
        };
        match same {
            Ok(()) => self.run_once(connector, &mut server).await,
            Err(error) => (Err(error), None),
        }
    }

    async fn run_once<C: Connector>(
        &self,
        connector: &C,
        server: &mut Option<HostKeys>,
    ) -> (ResultOf<i64>, Option<SftpAttrs>) {
        let stop = Stop::default();
        let error = match connect_expecting(self.owner, connector, &stop, server.as_ref()).await {
            Ok(connection) => {
                server.get_or_insert_with(|| connection.host_keys());
                return self.execute(&*connection).await;
            }
            Err(Dialed {
                error: SshError::OtherHostKey,
                ..
            }) => Error::Reason(Failure::OtherServer),
            Err(Dialed { error, dial, .. }) => {
                let lost = network_lost(&error);
                let error = FileError::Connect { error, dial };
                if lost {
                    Error::Lost(error)
                } else {
                    Error::File(error)
                }
            }
        };
        (Err(error), None)
    }

    async fn execute(&self, remote: &impl Remote) -> (ResultOf<i64>, Option<SftpAttrs>) {
        if let Err(error) = self.keep_to(remote.host_keys()) {
            return (Err(error), None);
        }
        if !self.job.row.upload {
            let result = tokio::select! {
                biased;
                _ = self.owner.cancelled() => Err(interrupted()),
                result = self.download(remote) => result,
            };
            return (result, None);
        }
        let result = self.upload(remote).await;
        if matches!(
            result,
            Err(Error::Reason(Failure::Result(
                ResultKind::NeedsConfirmation
            )))
        ) {
            tokio::select! {
                biased;
                _ = self.owner.cancelled() => (Err(interrupted()), None),
                observed = inspect(remote, &self.job.row.path) => match observed {
                    Ok(attrs) => (result, attrs),
                    Err(_) => (Err(unverified()), None),
                },
            }
        } else {
            (result, None)
        }
    }

    async fn upload(&self, remote: &impl Remote) -> ResultOf<i64> {
        let mut staged = None;
        let result = tokio::select! {
            biased;
            _ = self.owner.cancelled() => Err(interrupted()),
            value = self.upload_inner(remote, &mut staged) => value,
        };
        // The queue may already have cancelled the task, but the target
        // remains held until this worker exits. An unresolved rename owns
        // its source until the next replacement isolates it.
        if result.is_err()
            && let Some(tmp) = staged
        {
            let discard = self
                .files
                .book
                .lock()
                .unwrap()
                .targets
                .held(self.ticket())
                .is_ok_and(|e| e.can_discard_temporary());
            if discard {
                tmp.cleanup(remote).await;
            }
        }
        result
    }

    async fn upload_inner(
        &self,
        remote: &impl Remote,
        staged: &mut Option<Temporary>,
    ) -> ResultOf<i64> {
        let row = &self.job.row;
        let path = &row.path;
        self.claim(Key::remote(
            row.destination.clone().ok_or_else(unverified)?,
            remote.host_keys().target,
            path,
        ))
        .await?;
        let (source, _) = self.stat(&row.uri).await?;
        let dirty = self.evidence(|e| Ok(e.dirty()))?;
        let purpose = if dirty && (self.job.restart || self.job.replace.is_some()) {
            Purpose::Replace
        } else if row.done > 0 || dirty {
            Purpose::Resume
        } else {
            Purpose::Write
        };
        let (rename, batches) = self.evidence(|e| {
            e.guard(self.ticket(), purpose)?;
            Ok((e.rename().map(str::to_owned), e.retained()))
        })?;
        let current = if purpose == Purpose::Replace
            && let Some(old) = rename
        {
            first(self.folder(remote).await)?;
            self.isolate(remote, &old).await?;
            inspect(remote, path).await?
        } else {
            let (folder, current) = tokio::join!(self.folder(remote), inspect(remote, path));
            first(folder)?;
            first(current)?
        };
        if purpose == Purpose::Replace && current != self.job.replace {
            return Err(confirm());
        }
        let first_replay = purpose == Purpose::Resume && row.done == 0;
        let plan = if first_replay {
            let Some((0, bytes)) = batches.first() else {
                return Err(confirm());
            };
            let length = source.size.ok_or_else(confirm)?;
            if self.job.saved.as_ref() != Some(&source)
                || source.modified.is_none()
                || row.total != Some(length)
                || length < bytes.len() as i64
            {
                return Err(confirm());
            }
            // An unacknowledged first batch has no confirmed tail to sample.
            // It does not grant permission to replace the destination.
            TransferPlan {
                action: TransferAction::Resume,
                offset: 0,
                total: Some(length),
                sample_size: 0,
            }
        } else {
            checked(plan_transfer(TransferInput {
                upload: true,
                done: row.done,
                expected: row.total,
                source: source.clone(),
                saved: self.job.saved.clone(),
                target_exists: current.is_some(),
                target_size: bounded_size(current.as_ref().and_then(|a| a.size))?,
                replace_confirmed: self.job.replace.is_some(),
                append_supported: true,
            }))?
        };
        let expected = if purpose == Purpose::Resume {
            current.as_ref()
        } else {
            self.job.replace.as_ref()
        };
        self.update(|e| {
            e.row.total = plan.total;
            // A rejected create can leave a snapshot without any retained
            // writes. A new write must bind its own source before the first batch.
            if purpose != Purpose::Resume {
                e.saved = Some(source.clone());
                e.sent = Sent::default();
            }
        })?;
        let input = self
            .local_open(HostRequest::FileOpen {
                uri: row.uri.clone(),
                mode: OpenMode::Read,
            })
            .await?;
        let mut sent = if purpose == Purpose::Resume {
            self.job.sent.clone()
        } else {
            Sent::default()
        };
        sent.streamed |= streams(&input);
        self.update(|e| e.sent.streamed = sent.streamed)?;
        let (input, sample, batches) = if purpose == Purpose::Resume {
            let (input, sample) = self.reach(input, plan, &batches).await?;
            (input, sample, batches)
        } else {
            (input, vec![], vec![])
        };
        // Nothing is changed there before this source was read. One that only
        // claims to be readable would cost the file it was to replace.
        let mut resent = sent.clone();
        for (_, bytes) in &batches {
            resent.push(bytes);
        }
        let replaces = purpose == Purpose::Write && current.is_some();
        let next = self
            .first_block(input, resent, plan.total, replaces)
            .await?;
        if self.stat(&row.uri).await?.0 != source {
            return Err(confirm());
        }
        self.destination().await?;
        // Getting the source ready may have taken long, and what is opened next
        // is written to.
        self.folder(remote).await?;
        if purpose == Purpose::Replace {
            let tmp = temporary(path)?;
            self.evidence(|e| Ok(e.guard(self.ticket(), purpose)?))?;
            let file = remote.open(&tmp, 2 | 8 | 32, Some(0o600)).await?;
            // Whose it is decides who may read it, before anything is in it.
            let mode = match expected {
                Some(original) => file.adopt_owner(original).await?.permissions(original),
                None => None,
            };
            let pos = self
                .send(&file, next, &plan, purpose, &batches, &mut sent)
                .await?;
            let attrs = file.stat().await.ok();
            file.close()
                .await
                .map_err(|_| failed(TransferStage::Close, pos, TransferEffect::Unknown))?;
            if let Some(before_close) = attrs
                && before_close.size == Some(pos as u64)
                && plan.total.is_none_or(|total| total == pos)
            {
                *staged = Some(Temporary {
                    path: tmp.clone(),
                    before_close,
                    digest: sent.digest(),
                    chmod: None,
                });
            }
            let n = self.check_upload(remote, &tmp, &source, &plan, pos).await?;
            if let Some(mode) = mode {
                self.destination().await?;
                if let Some(temp) = staged {
                    temp.chmod = Some(mode);
                }
                remote.chmod(&tmp, mode).await?;
            }
            self.commit(remote, &tmp, path, expected).await?;
            return Ok(n);
        }
        let offset = plan.offset as u64;
        let proof = self.evidence(|e| Ok(e.proof(offset)))?;
        let file = if first_replay {
            let attrs = expected.ok_or_else(confirm)?;
            let len = attrs.size.ok_or_else(confirm)?;
            // Do not reopen by name between comparing the retained prefix,
            // repairing the length and replaying the batch.
            let file = remote
                .open(path, 1 | 2, None)
                .await
                .map_err(|_| confirm())?;
            if file.stat().await.as_ref().ok() != Some(attrs)
                || !proof.matches(&file, 0, len).await.unwrap_or(false)
                || remote.lstat(path).await.as_ref().ok() != Some(attrs)
                || file.stat().await.as_ref().ok() != Some(attrs)
            {
                return Err(confirm());
            }
            if len != 0 {
                self.begin(purpose, Operation::Destructive)?;
                let result = file.set_len(0).await;
                self.end(outcome(&result));
                result?;
            }
            file
        } else {
            self.begin(purpose, Operation::open(expected, offset))?;
            let result = remote
                .open_upload_checked(
                    path,
                    expected,
                    offset,
                    plan.total.map(|v| v as u64),
                    &sample,
                    &proof,
                )
                .await;
            self.end(outcome(&result));
            match result {
                Ok(Some(file)) => file,
                Ok(None) | Err(SshError::Sftp { status: 2 }) => return Err(confirm()),
                Err(SshError::Sftp { status: 3 }) if offset > 0 => return Err(confirm()),
                Err(e) => return Err(e.into()),
            }
        };
        let pos = self
            .send(&file, next, &plan, purpose, &batches, &mut sent)
            .await?;
        let size = bounded_size(file.stat().await?.size)?;
        file.close()
            .await
            .map_err(|_| failed(TransferStage::Close, pos, TransferEffect::Unknown))?;
        if let Some(n) = size
            && n != pos
        {
            return Err(Error::Reason(Failure::Result(ResultKind::LengthMismatch {
                expected: pos,
                actual: n,
            })));
        }
        self.check_upload(remote, path, &source, &plan, pos).await
    }
    /// Brings the source of a continued upload to the first byte that was
    /// never sent, and returns the bytes before the confirmed place, for the
    /// server's to be compared with. The batches in between are sent again
    /// from memory.
    ///
    /// A stream can only be opened anew and read up to there. Its provider may
    /// not tell when it changed, and may hand over a file the next time. So
    /// once anything came from a stream, all of what was sent has to be there
    /// still, or two versions would be joined.
    async fn reach(
        &self,
        mut input: Opened,
        plan: TransferPlan,
        batches: &[(u64, Arc<[u8]>)],
    ) -> ResultOf<(Opened, Vec<u8>)> {
        let length = plan.total.ok_or_else(confirm)?;
        let unconfirmed: i64 = batches.iter().map(|(_, bytes)| bytes.len() as i64).sum();
        let end = plan.offset + unconfirmed;
        let known = &self.job.sent;
        if !streams(&input) {
            let again = known.streamed;
            let (back, sample) = self
                .blocking(move || {
                    let sample = position(&input, length, &plan)?;
                    let next = if again { 0 } else { end as u64 };
                    let mut fd = input.descriptor.file();
                    if fd.seek(SeekFrom::Start(next)).map_err(|_| confirm())? != next {
                        return Err(confirm());
                    }
                    Ok((input, sample))
                })
                .await?;
            if !again {
                return Ok((back, sample));
            }
            input = back;
        }
        let sampled = plan.offset - i64::from(plan.sample_size);
        let mut seen = Sent::default();
        let mut pos = 0;
        let mut kept = Vec::new();
        while pos < end {
            let confirmed = pos < plan.offset;
            let limit = if confirmed { plan.offset } else { end } - pos;
            let (back, bytes, now) = self
                .blocking(move || {
                    let bytes = read_next(&input, limit).map_err(|_| unreadable())?;
                    if confirmed {
                        seen.push(&bytes);
                    }
                    Ok((input, bytes, seen))
                })
                .await?;
            (input, seen) = (back, now);
            if bytes.is_empty() {
                // Only the receipt tells a stream that ended from one that
                // broke off.
                self.close(input, false, plan.offset).await?;
                return Err(confirm());
            }
            let before = (sampled - pos).clamp(0, bytes.len() as i64) as usize;
            kept.extend_from_slice(&bytes[before..]);
            pos += bytes.len() as i64;
        }
        let again = kept.split_off(plan.sample_size as usize);
        let resent = batches.iter().flat_map(|(_, bytes)| bytes.iter());
        if !seen.same(known) || !resent.eq(&again) {
            return Err(confirm());
        }
        Ok((input, kept))
    }
    async fn check_upload(
        &self,
        remote: &impl Remote,
        path: &str,
        source: &TransferSource,
        plan: &TransferPlan,
        pos: i64,
    ) -> ResultOf<i64> {
        let attrs = inspect(remote, path).await?.ok_or_else(unverified)?;
        let end = self.stat(&source.path).await?.0;
        if source
            .modified
            .zip(end.modified)
            .is_some_and(|(a, b)| a != b)
        {
            return Err(changed());
        }
        finished(
            plan,
            pos,
            source.size.or(end.size),
            bounded_size(attrs.size)?,
        )
    }
    async fn isolate(&self, remote: &impl Remote, source: &str) -> ResultOf<()> {
        let void = temporary(source)?;
        self.destination().await?;
        self.begin(Purpose::Replace, Operation::Isolate)?;
        let result = remote.rename(source, &void, false).await;
        if matches!(result, Ok(()) | Err(SshError::Sftp { status: 2 })) {
            self.end(Outcome::Done);
            if result.is_ok() {
                let _ = remote.remove(&void).await;
            }
            return Ok(());
        }
        self.end(outcome(&result));
        Err(confirm())
    }
    async fn commit(
        &self,
        remote: &impl Remote,
        tmp: &str,
        path: &str,
        expected: Option<&SftpAttrs>,
    ) -> ResultOf<()> {
        self.destination().await?;
        // The route request may have waited for storage. Recheck the name
        // after it returns, immediately before registering the rename.
        let (folder, current) = tokio::join!(self.folder(remote), inspect(remote, path));
        folder?;
        if current?.as_ref() != expected {
            return Err(confirm());
        }
        self.begin(Purpose::Replace, Operation::Commit(tmp.into()))?;
        let result = remote.rename(tmp, path, expected.is_some()).await;
        self.end(outcome(&result));
        result.map_err(|_| confirm())
    }
    async fn send(
        &self,
        file: &impl RemoteFile,
        mut next: Option<Block>,
        plan: &TransferPlan,
        purpose: Purpose,
        batches: &[(u64, Arc<[u8]>)],
        sent: &mut Sent,
    ) -> ResultOf<i64> {
        let mut pos = plan.offset;
        for (offset, bytes) in batches {
            if *offset != pos as u64 {
                return Err(confirm());
            }
            sent.push(bytes);
            self.write_batch(file, purpose, pos, bytes.clone(), true, sent)
                .await?;
            pos += bytes.len() as i64;
        }
        while let Some(block) = next {
            *sent = block.sent;
            let end = pos + block.bytes.len() as i64;
            if let Some(expected) = plan.total
                && end > expected
            {
                return Err(Error::Reason(Failure::Result(ResultKind::LengthMismatch {
                    expected,
                    actual: end,
                })));
            }
            self.write_batch(file, purpose, pos, block.bytes.into(), false, sent)
                .await?;
            pos = end;
            let broken = failed(TransferStage::Read, pos, TransferEffect::PossiblyPartial);
            next = match block.input {
                Some(input) => {
                    self.read_on(input, sent.clone(), UPLOAD_BATCH_BYTES, broken)
                        .await?
                }
                None => None,
            };
        }
        Ok(pos)
    }
    /// What follows `sent` in a source, before anything is changed for it. If
    /// this `replaces` a file, as much is read as fits into one write, and a
    /// source that ends within that has to be whole. Only a longer one can
    /// still turn out to be incomplete after the file was emptied.
    async fn first_block(
        &self,
        mut input: Opened,
        mut sent: Sent,
        total: Option<i64>,
        replaces: bool,
    ) -> ResultOf<Option<Block>> {
        let mut bytes = Vec::new();
        loop {
            // One byte more than fits shows that it does not end where it should.
            let limit = (UPLOAD_BATCH_BYTES - bytes.len() as i64).max(1);
            let next = self
                .read_on(input, sent.clone(), limit, unreadable())
                .await?;
            let ended = next.is_none();
            let rest = next.and_then(|block| {
                bytes.extend_from_slice(&block.bytes);
                sent = block.sent;
                block.input
            });
            let length = sent.length();
            if let Some(expected) = total
                && (length > expected || ended && length != expected)
            {
                return Err(Error::Reason(Failure::Result(ResultKind::LengthMismatch {
                    expected,
                    actual: length,
                })));
            }
            let Some(rest) = rest else {
                let last = (!bytes.is_empty()).then_some(Block {
                    input: None,
                    bytes,
                    sent,
                });
                return Ok(last);
            };
            let full = bytes.len() as i64 == UPLOAD_BATCH_BYTES && total != Some(length);
            if !replaces || full {
                return Ok(Some(Block {
                    input: Some(rest),
                    bytes,
                    sent,
                }));
            }
            input = rest;
        }
    }
    /// Reads on in a source of which `sent` was read. `None` at its end, once
    /// its provider confirmed that this was all of it.
    async fn read_on(
        &self,
        input: Opened,
        mut sent: Sent,
        limit: i64,
        broken: Error,
    ) -> ResultOf<Option<Block>> {
        let (input, bytes, sent) = self
            .blocking(move || {
                let bytes = read_next(&input, limit).map_err(|_| broken)?;
                sent.push(&bytes);
                Ok((input, bytes, sent))
            })
            .await?;
        if bytes.is_empty() {
            self.close(input, false, sent.length()).await?;
            return Ok(None);
        }
        Ok(Some(Block {
            input: Some(input),
            bytes,
            sent,
        }))
    }
    async fn write_batch(
        &self,
        file: &impl RemoteFile,
        p: Purpose,
        pos: i64,
        bytes: Arc<[u8]>,
        replay: bool,
        sent: &Sent,
    ) -> ResultOf<()> {
        self.destination().await?;
        let t = self.ticket();
        let result = if p == Purpose::Replace {
            // This descriptor can affect only the fresh exclusive temporary file.
            self.evidence(|e| Ok(e.guard(t, p)?))?;
            file.write_at(pos as u64, &bytes).await
        } else {
            let proof = {
                let mut b = self.files.book.lock().unwrap();
                self.check()?;
                if b.queue.current(t).is_none() {
                    return Err(interrupted());
                }
                b.targets.batch(t, p, pos as u64, bytes.clone(), replay)?;
                b.targets.held(t)?.proof(pos as u64)
            };
            file.upload_batch(&proof, &self.job.row.path, pos as u64)
                .await
        };
        let mut b = self.files.book.lock().unwrap();
        if p != Purpose::Replace {
            let e = b.targets.held(t)?;
            // Losing the race with cancellation leaves the bytes replayable.
            let done = result.is_ok() && self.owner.phase() == Phase::Open;
            e.end(if done {
                Outcome::Done
            } else {
                Outcome::Unknown
            });
        }
        result.map_err(|_| failed(TransferStage::Write, pos, TransferEffect::Unknown))?;
        if p != Purpose::Replace && b.queue.confirm(t, sent.clone(), self.started.elapsed()) {
            self.files.notify()
        }
        Ok(())
    }
}

impl Attempt<'_> {
    async fn download(&self, remote: &impl Remote) -> ResultOf<i64> {
        let row = &self.job.row;
        let path = &row.path;
        let initial = first(remote.stat(path).await.map_err(Error::from))?;
        if initial.mode.is_some_and(|m| m & 0o170000 != 0o100000) {
            return Err(unverified());
        }
        let file = remote.open(path, 1, None).await?;
        let mut attrs = file.stat().await?;
        if !remote
            .verify_download(&file, path, &initial, 0, &[])
            .await?
        {
            return Err(changed());
        }
        attrs.size = attrs.size.or(initial.size);
        attrs.mtime = attrs.mtime.or(initial.mtime);
        attrs.mode = attrs.mode.or(initial.mode);
        if attrs.uid.zip(attrs.gid).is_none() {
            attrs.uid = initial.uid;
            attrs.gid = initial.gid;
        }
        let source = TransferSource {
            path: path.clone(),
            size: bounded_size(attrs.size)?,
            modified: attrs.mtime.map(i64::from),
            uid: attrs.uid,
            gid: attrs.gid,
        };
        let existing = !row.uri.is_empty();
        let length = if existing {
            self.claim(Key::Local(row.uri.clone())).await?;
            // The attempt before this one may only just have left it.
            let mut left = None;
            self.update(|e| left = e.row.left)?;
            *self.written.lock().unwrap() = Written {
                uri: row.uri.clone(),
                left,
                changed: false,
            };
            self.stat(&row.uri).await.map_err(|_| confirm())?.1
        } else {
            None
        };
        let plan = checked(plan_transfer(TransferInput {
            upload: false,
            done: row.done,
            expected: row.total,
            source: source.clone(),
            saved: (row.verified != Some(false)).then(|| TransferSource {
                path: path.clone(),
                size: row.size,
                modified: row.modified,
                uid: row.uid,
                gid: row.gid,
            }),
            target_exists: existing,
            target_size: length,
            replace_confirmed: false,
            append_supported: row.append,
        }))?;
        let verify = plan.action == TransferAction::Verify;
        let (mut output, sample, plan) = if existing {
            let opened = self
                .local_open(HostRequest::FileOpen {
                    uri: row.uri.clone(),
                    mode: if verify {
                        OpenMode::Read
                    } else {
                        OpenMode::ReadWrite
                    },
                })
                .await
                .map_err(|_| confirm())?;
            // The sample only shows the end of what is there. Nothing is added
            // to a file that something else wrote to, nor is it complete.
            let written = self.written.clone();
            self.blocking(move || {
                written
                    .lock()
                    .unwrap()
                    .check(version(opened.descriptor.file()))?;
                let sample = position(&opened, plan.offset, &plan).map_err(|_| confirm())?;
                Ok((opened, sample, plan))
            })
            .await?
        } else {
            self.destination().await?;
            let request = HostRequest::FileCreate {
                kind: CreateKind::Download {
                    name: row.name.clone(),
                    tree: (!row.tree.is_empty()).then(|| row.tree.clone()),
                },
                read: self.ticket().attempt,
            };
            let opened = self.local_open(request).await?;
            if opened.uri.is_empty() {
                return Err(unverified());
            }
            self.claim(Key::Local(opened.uri.clone())).await?;
            (opened, vec![], plan)
        };
        let uri = output.uri.clone();
        if existing && uri != row.uri {
            return Err(confirm());
        }
        let verified = |e: &mut super::queue::Entry| {
            e.row.total = plan.total;
            e.row.verified = Some(true);
            e.row.size = source.size;
            e.row.modified = source.modified;
            e.row.uid = source.uid;
            e.row.gid = source.gid;
        };
        if !existing {
            self.update(|e| {
                e.row.uri = uri.clone();
                e.row.append = can_position(&output);
                e.row.actual_tree.clone_from(&output.actual_tree);
                verified(e);
            })?;
            let written = self.written.clone();
            let created = uri.clone();
            output = self
                .blocking(move || {
                    let left = version(output.descriptor.file()).filter(|v| v.length == 0);
                    *written.lock().unwrap() = Written {
                        uri: created,
                        left,
                        changed: false,
                    };
                    Ok(output)
                })
                .await?;
        }
        self.destination().await?;
        if !remote
            .verify_download(&file, path, &attrs, plan.offset as u64, &sample)
            .await?
        {
            return Err(confirm());
        }
        // A file from before may be deleted with its task once this is said, so
        // its contents have to be of this source first.
        if existing {
            self.update(verified)?;
        }
        let mut pos = plan.offset;
        self.progress(pos);
        loop {
            let data = file
                .read_at(pos as u64, 128 * 1024)
                .await
                .map_err(|_| failed(TransferStage::Read, pos, TransferEffect::PossiblyPartial))?;
            if data.is_empty() {
                break;
            }
            let next = pos.checked_add(data.len() as i64).ok_or_else(unverified)?;
            if verify || plan.total.is_some_and(|n| next > n) {
                return Err(changed());
            }
            self.destination().await?;
            self.evidence(|e| Ok(e.guard(self.ticket(), Purpose::Write)?))?;
            let owner = self.owner.clone();
            let written = self.written.clone();
            output = self
                .blocking(move || {
                    let mut fd = output.descriptor.file();
                    let mut written = written.lock().unwrap();
                    // Between two writes only something else can change its length.
                    if output.seekable && fd.metadata().map_err(|_| confirm())?.len() != pos as u64
                    {
                        written.changed = true;
                        return Err(confirm());
                    }
                    let known = written.left.is_some();
                    if known {
                        written.check(version(fd))?;
                    }
                    if owner.phase() != Phase::Open {
                        return Err(interrupted());
                    }
                    let result = fd.write_all(&data);
                    written.left = version(fd).filter(|_| known);
                    result.map_err(|_| {
                        failed(TransferStage::Write, pos, TransferEffect::PossiblyPartial)
                    })?;
                    drop(written);
                    Ok(output)
                })
                .await?;
            pos = next;
            self.progress(pos);
        }
        self.close(output, !verify, pos).await?;
        let end = file.stat().await?;
        if let Some(owner) = attrs.uid.zip(attrs.gid) {
            let actual = match end.uid.zip(end.gid) {
                Some(pair) => Some(pair),
                None => {
                    let a = remote.stat(path).await?;
                    a.uid.zip(a.gid)
                }
            };
            if Some(owner) != actual {
                return Err(changed());
            }
        }
        if attrs.mtime.zip(end.mtime).is_some_and(|(a, b)| a != b) {
            return Err(changed());
        }
        file.close()
            .await
            .map_err(|_| failed(TransferStage::Close, pos, TransferEffect::Unknown))?;
        let length = self.stat(&uri).await?.1;
        if existing && length.is_none() {
            return Err(confirm());
        }
        finished(&plan, pos, bounded_size(end.size)?.or(source.size), length)
    }
}

impl Registry {
    pub fn issue(&self, root: OperationId) -> Option<FileError> {
        self.book.lock().unwrap().errors.get(&root).cloned()
    }
}

#[cfg(test)]
mod tests;
