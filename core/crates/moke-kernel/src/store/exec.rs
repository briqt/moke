// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{host::Blobs, *};
use crate::{control::OperationId, port::Port};
use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, atomic::Ordering},
    time::Duration,
};
use tokio::{
    sync::{mpsc, oneshot, watch},
    task::JoinSet,
};

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum ReadPolicy {
    Immediate,
    /// Immediate, but a block an earlier read could not open is read again.
    Retry,
    Wait,
    Backup,
}

pub(super) enum Message {
    Transfers(
        u64,
        TransferBlock,
        oneshot::Sender<Result<StoreReply, StoreStatus>>,
    ),
    Cancelled,
    Backup(OperationId, BackupCommand, watch::Receiver<bool>),
    Submit(OperationId, Box<StoreEdit>, Option<watch::Receiver<bool>>),
    Step(Box<flows::Step>, oneshot::Sender<StoreResult>),
    View {
        names: Vec<Block>,
        policy: ReadPolicy,
        refresh: bool,
        // Physical reads already started when the caller asked.
        since: u64,
        tx: oneshot::Sender<StoreView>,
    },
}

#[derive(Default)]
pub(super) struct Cache {
    pub blocks: HashMap<Block, BlockView>,
    pub epochs: HashMap<String, u64>,
    pub physical: HashMap<Block, u64>,
    pub pending: HashSet<Block>,
    pub trust_reserved: bool,
    revision: u64,
    // The number of the latest physical read of each block.
    reads: HashMap<Block, u64>,
}

impl Block {
    pub(super) fn route(self) -> bool {
        matches!(self, Self::Hosts | Self::Networks | Self::Keys)
    }
}

impl Cache {
    fn snapshot(&self, name: Block) -> BlockView {
        self.blocks.get(&name).cloned().unwrap_or(BlockView {
            name,
            state: if self.pending.contains(&name) {
                ReadState::Pending
            } else {
                ReadState::Failed
            },
            revision: 0,
            bytes: None,
        })
    }
    fn set(&mut self, name: Block, version: u64, bytes: Option<StoreBytes>) {
        self.revision += 1;
        self.physical.insert(name, version);
        self.blocks.insert(
            name,
            BlockView {
                name,
                state: if bytes.is_some() {
                    ReadState::Values
                } else {
                    ReadState::Missing
                },
                revision: self.revision,
                bytes,
            },
        );
    }
    /// Whether the block's latest read started before a view that knew of
    /// `since` reads was requested, and could not open it. Views queued
    /// behind a failing read share the next one instead of each repeating it.
    fn unreadable_before(&self, name: Block, since: u64) -> bool {
        self.blocks
            .get(&name)
            .is_some_and(|block| block.state == ReadState::Unreadable)
            && self.reads.get(&name).is_none_or(|read| *read <= since)
    }
    fn forget(&mut self, name: Block) {
        self.blocks.remove(&name);
        self.physical.remove(&name);
    }
}

// Resolution ends the old write's claim on its route. Only a successful
// reload makes the block itself readable again.
enum Resolution {
    Stopped(Block, StoreStatus, Vec<(String, bool)>),
    Reloaded(Block, StoreReply),
}

pub(super) struct Executor<B> {
    port: Port,
    registry: Storage,
    root: OperationId,
    backend: Arc<B>,
    cache: Cache,
    commit: u64,
    resolving: JoinSet<Resolution>,
    parked: Vec<Message>,
    // Only one write to this block can be unresolved. Its result must not
    // compete with ordinary views for admission after the host has stopped.
    removal: Option<oneshot::Sender<StoreResult>>,
    tasks: JoinSet<(OperationId, StoreResult)>,
    session: Arc<tokio::sync::Mutex<sync::Session>>,
    serial: flows::Serial,
    notifications: JoinSet<(String, u64)>,
    notifying: HashSet<String>,
}

impl<B: Blobs> Executor<B> {
    pub(super) fn new(port: Port, registry: Storage, root: OperationId, backend: B) -> Self {
        Self {
            port,
            registry,
            root,
            backend: Arc::new(backend),
            cache: Cache::default(),
            commit: 0,
            resolving: JoinSet::new(),
            parked: vec![],
            removal: None,
            tasks: JoinSet::new(),
            session: Default::default(),
            serial: flows::Serial::default(),
            notifications: JoinSet::new(),
            notifying: HashSet::new(),
        }
    }
    pub(super) async fn run(
        mut self,
        mut rx: mpsc::Receiver<Message>,
        mut stop: watch::Receiver<bool>,
    ) {
        loop {
            self.parked.retain(|msg| match msg {
                Message::View { tx, .. } => !tx.is_closed(),
                _ => false,
            });
            let expiry = self.registry.expire(self.port.clock.sample().elapsed);
            tokio::select! {
                biased;
                _=stop.changed()=>break,
                Some(done)=self.tasks.join_next(), if !self.tasks.is_empty()=>{
                    let (id, result) = done.expect("storage flow");
                    self.registry.publish(id, result, self.port.clock.sample().elapsed);
                }
                Some(done)=self.notifications.join_next(), if !self.notifications.is_empty()=>{
                    let (network, epoch) = done.expect("network epoch delivery");
                    self.notifying.remove(&network);
                    let latest = self.cache.epochs[&network];
                    if latest > epoch {
                        self.notify_epoch(network,latest);
                    }
                }
                Some(done)=self.resolving.join_next(), if !self.resolving.is_empty()=>{
                    match done.expect("store resolution") {
                        Resolution::Stopped(name, status, membership) => {
                            if status == StoreStatus::Saved {
                                for (id, present) in membership {
                                    self.port.network.membership(&id, present);
                                }
                            }
                            // Resolve returns the original write outcome or fences a write
                            // that never ran. Neither requires a readable snapshot.
                            if name == Block::Networks && let Some(tx) = self.removal.take() {
                                let _ = tx.send(status.into());
                            }
                            if name == Block::Transfers {
                                // A new checkpoint uses the host's last durable sequence and
                                // physical version. A second first read would violate its fence.
                                self.cache.pending.remove(&name);
                                continue;
                            }
                            if name == Block::Trust {
                                self.cache.trust_reserved = false;
                            }
                            self.resolving.spawn(reload(
                                self.backend.clone(), self.port.clone(), name, self.root.serial,
                            ));
                        }
                        Resolution::Reloaded(name, reply) => {
                            self.install(name, reply);
                            self.cache.pending.remove(&name);
                            for msg in std::mem::take(&mut self.parked) {
                                self.receive(msg).await;
                            }
                        }
                    }
                }
                _=tokio::time::sleep(expiry.unwrap_or_default()), if expiry.is_some()=>{},
                event=rx.recv()=>match event{Some(msg)=>self.receive(msg).await,None=>break}
            }
        }
        rx.close();
        self.parked.clear();
        self.removal.take();
        while let Ok(msg) = rx.try_recv() {
            if let Message::Submit(id, _, _) | Message::Backup(id, _, _) = msg {
                self.registry.publish(
                    id,
                    StoreStatus::Cancelled.into(),
                    self.port.clock.sample().elapsed,
                );
            }
        }
        while self.tasks.join_next().await.is_some() {}
        self.resolving.shutdown().await;
        self.notifications.shutdown().await;
        // The platform serializes sealing with every actual edit, including a
        // detached one whose reply was lost. No new root until it acknowledges.
        loop {
            match self
                .backend
                .request(StoreCall::Seal {
                    round: self.root.serial,
                })
                .await
            {
                Ok(StoreReply::Sealed) => break,
                _ => tokio::time::sleep(Duration::from_millis(500)).await,
            }
        }
    }
    // Acknowledgements run independently of storage. A slow host needs only
    // the highest pending epoch for each network, even if the caller retires.
    fn notify_epoch(&mut self, network: String, epoch: u64) {
        if !self.notifying.insert(network.clone()) {
            return;
        }
        let backend = self.backend.clone();
        self.notifications.spawn(async move {
            backend.revoked(network.clone(), epoch).await;
            (network, epoch)
        });
    }
    async fn receive(&mut self, msg: Message) {
        match msg {
            Message::Cancelled => {}
            Message::Transfers(run, op, tx) => {
                let result = self.transfer_block(run, op).await;
                let _ = tx.send(result);
            }
            Message::Backup(id, command, cancel) => {
                let session = self.session.clone();
                let available = session.clone().try_lock_owned().ok();
                // A page can leave while its preview is being cancelled. Only
                // release waits its turn, then checks the original file ID.
                if available.is_none() && !matches!(command, BackupCommand::Close { .. }) {
                    self.registry.publish(
                        id,
                        StoreStatus::Busy.into(),
                        self.port.clock.sample().elapsed,
                    );
                    return;
                };
                let flow = flows::Flow::new(
                    self.registry.clone(),
                    id.serial,
                    self.root,
                    self.port.clone(),
                    self.backend.clone(),
                    cancel,
                );
                let gates = self.serial.clone();
                self.tasks.spawn(async move {
                    let mut session = match available {
                        Some(guard) => guard,
                        None => session.lock_owned().await,
                    };
                    let result = flow.backup(command, &mut session, gates).await;
                    (id, result.unwrap_or_else(StoreResult::from))
                });
            }
            Message::Submit(id, edit, Some(cancel)) => {
                // A new flow must not cancel login or start any step while a
                // block it reads is still being reloaded.
                if edit
                    .flow_reads()
                    .iter()
                    .any(|name| self.cache.pending.contains(name))
                {
                    self.registry.publish(
                        id,
                        StoreStatus::Busy.into(),
                        self.port.clock.sample().elapsed,
                    );
                    return;
                }
                let lock = self.serial.for_edit(&edit);
                let flow = flows::Flow::new(
                    self.registry.clone(),
                    id.serial,
                    self.root,
                    self.port.clone(),
                    self.backend.clone(),
                    cancel,
                );
                self.tasks
                    .spawn(async move { (id, flow.run(*edit, lock).await) });
            }
            Message::Step(step, tx) => {
                if tx.is_closed() {
                    return;
                }
                // A route write cannot wait behind an unresolved verification.
                if step.cancelled() {
                    let _ = tx.send(StoreStatus::Cancelled.into());
                } else if !step.matches(&self.cache) {
                    let _ = tx.send(StoreStatus::Conflict.into());
                } else if let Some(write) = step.edit {
                    let removing = write.holds_removal();
                    let result = match write {
                        flows::StepWrite::Edit(edit) => self.commit_edit(*edit, false).await,
                        flows::StepWrite::Document(doc) => self.commit_document(doc).await,
                    };
                    if removing
                        && result.status == StoreStatus::Unknown
                        && self.cache.pending.contains(&Block::Networks)
                    {
                        self.removal = Some(tx);
                    } else {
                        let _ = tx.send(result);
                    }
                } else {
                    let _ = tx.send(StoreStatus::Unchanged.into());
                }
            }
            Message::Submit(id, edit, None) => {
                let result = self.apply(*edit).await;
                self.registry
                    .publish(id, result, self.port.clock.sample().elapsed);
            }
            Message::View {
                names,
                policy,
                refresh,
                since,
                tx,
            } => {
                if tx.is_closed() {
                    return;
                }
                // A backup must not wait for another operation's fingerprint
                // write. Check before parking, including on every resumption.
                if policy == ReadPolicy::Backup
                    && ((self.cache.trust_reserved && names.iter().any(|n| n.route()))
                        || (names.contains(&Block::Trust)
                            && self.cache.pending.contains(&Block::Trust)))
                {
                    return;
                }
                if matches!(policy, ReadPolicy::Wait | ReadPolicy::Backup)
                    && names.iter().any(|n| self.cache.pending.contains(n))
                {
                    if self.parked.len() < 64 {
                        self.parked.push(Message::View {
                            names,
                            policy,
                            refresh,
                            since,
                            tx,
                        });
                    }
                    return;
                }
                for name in &names {
                    // These callers ask again until their blocks are readable,
                    // so an earlier failure to open one cannot answer them.
                    // No operation repeats its read of the sync settings, so the
                    // next one does.
                    let retry = (matches!(policy, ReadPolicy::Wait | ReadPolicy::Retry)
                        || *name == Block::Sync)
                        && self.cache.unreadable_before(*name, since);
                    if !self.cache.pending.contains(name)
                        && (refresh || retry || !self.cache.blocks.contains_key(name))
                    {
                        // A transport refusal or missing answer leaves the whole
                        // read indeterminate. A definite I/O failure is per catalog.
                        if matches!(
                            self.load(*name).await,
                            Err(StoreStatus::Busy | StoreStatus::Unknown)
                        ) {
                            return;
                        }
                    }
                }
                let _ = tx.send(StoreView {
                    blocks: names.into_iter().map(|n| self.cache.snapshot(n)).collect(),
                    epochs: self.cache.epochs.clone(),
                    lineage: self.port.lineage.load(Ordering::SeqCst),
                });
            }
        }
    }
    fn advance(&self) {
        self.port.lineage.fetch_add(1, Ordering::SeqCst);
    }
    fn install(&mut self, name: Block, reply: StoreReply) {
        // A refresh still reads and opens the file. Reuse a successful parse
        // only for the same physical value, preserving synthesized record IDs.
        let version = match &reply {
            StoreReply::Present { version, .. } => Some((*version, ReadState::Values)),
            StoreReply::Missing { version } => Some((*version, ReadState::Missing)),
            _ => None,
        };
        if let Some((version, state)) = version
            && !self.cache.pending.contains(&name)
            && self.cache.physical.get(&name) == Some(&version)
            && self
                .cache
                .blocks
                .get(&name)
                .is_some_and(|old| old.state == state)
        {
            return;
        }
        let reply = match reply {
            StoreReply::Present { version, bytes } => {
                match edit::canonical(name, bytes.as_ref(), &self.port) {
                    Ok(bytes) => StoreReply::Present {
                        version,
                        bytes: bytes.into(),
                    },
                    Err(_) if name == Block::Sync => {
                        // Not absent: they may open next time. The version is
                        // kept, so they can also be entered anew.
                        self.cache.set(name, version, None);
                        let block = self.cache.blocks.get_mut(&name).unwrap();
                        block.state = ReadState::Unreadable;
                        return;
                    }
                    Err(_) => StoreReply::Unreadable,
                }
            }
            other => other,
        };
        let before = self
            .cache
            .blocks
            .get(&name)
            .map(|block| (block.state, self.cache.physical.get(&name).copied()));
        match reply {
            StoreReply::Present { version, bytes } => self.cache.set(name, version, Some(bytes)),
            StoreReply::Missing { version } => self.cache.set(name, version, None),
            StoreReply::Unreadable => {
                self.cache.forget(name);
                self.cache.blocks.insert(
                    name,
                    BlockView {
                        name,
                        state: ReadState::Unreadable,
                        revision: 0,
                        bytes: None,
                    },
                );
            }
            _ => self.cache.forget(name),
        }
        let after = self
            .cache
            .blocks
            .get(&name)
            .map(|block| (block.state, self.cache.physical.get(&name).copied()));
        if before.is_some() && before != after && name.route() {
            self.advance();
        }
        if before != after && name == Block::Networks {
            self.port.network.stored();
        }
    }
    async fn load(&mut self, name: Block) -> Result<(), StoreStatus> {
        self.cache.reads.insert(name, self.registry.begin_read());
        let result = self
            .backend
            .request(StoreCall::Read {
                name,
                round: self.root.serial,
            })
            .await;
        let error = result.as_ref().err().copied().unwrap_or(StoreStatus::Io);
        self.install(name, result.unwrap_or(StoreReply::Io));
        match self.cache.snapshot(name).state {
            ReadState::Missing | ReadState::Values => Ok(()),
            // An edit can replace what it has the version of.
            ReadState::Unreadable if self.cache.physical.contains_key(&name) => Ok(()),
            ReadState::Unreadable => Err(StoreStatus::Unreadable),
            _ => Err(error),
        }
    }
    async fn transfer_block(
        &mut self,
        run: u64,
        op: TransferBlock,
    ) -> Result<StoreReply, StoreStatus> {
        let name = Block::Transfers;
        let writing = matches!(op, TransferBlock::Write { .. });
        if writing && self.cache.pending.contains(&name) {
            return Err(StoreStatus::Unknown);
        }
        let round = self.root.serial;
        let commit = if writing {
            self.commit += 1;
            self.commit
        } else {
            0
        };
        let result = self
            .backend
            .request(StoreCall::Transfers {
                round,
                run,
                commit,
                op,
            })
            .await;
        if writing && matches!(result, Err(StoreStatus::Unknown)) {
            self.cache.pending.insert(name);
            self.resolving.spawn(resolve(
                self.backend.clone(),
                self.port.clone(),
                name,
                round,
                commit,
                vec![],
            ));
        }
        result
    }

    async fn apply(&mut self, edit: StoreEdit) -> StoreResult {
        let trust = matches!(
            edit,
            StoreEdit::TrustSet {
                waiter: Some(_),
                ..
            }
        );
        let mut result = self.commit_edit(edit, true).await;
        if trust {
            result.status = match result.status {
                StoreStatus::Busy
                | StoreStatus::Unknown
                | StoreStatus::Unreadable
                | StoreStatus::Io => StoreStatus::Unavailable,
                other => other,
            }
        }
        result
    }
    async fn commit_edit(&mut self, edit: StoreEdit, retry: bool) -> StoreResult {
        let (reads, write) = edit.blocks();
        if write == Some(Block::Transfers) || reads.contains(&Block::Transfers) {
            return StoreStatus::Invalid.into();
        }
        if self.cache.trust_reserved && write.is_none_or(Block::route) {
            return StoreStatus::Busy.into();
        }
        if reads.iter().any(|n| self.cache.pending.contains(n)) {
            return StoreStatus::Unknown.into();
        }
        for attempt in 0..2 {
            for &name in &reads {
                if !self.cache.physical.contains_key(&name)
                    && let Err(reason) = self.load(name).await
                {
                    return reason.into();
                }
            }
            if let StoreEdit::EpochAdvance { network } = &edit {
                if network.is_empty() {
                    return StoreStatus::Invalid.into();
                }
                self.advance();
                let epoch = self.cache.epochs.entry(network.clone()).or_default();
                *epoch += 1;
                let current = *epoch;
                self.notify_epoch(network.clone(), current);
                return StoreResult {
                    epoch: Some(current),
                    ..StoreStatus::Saved.into()
                };
            }
            let name = write.expect("write target");
            let change = match edit.evaluate(&self.cache, &self.port) {
                Ok(change) => change,
                Err(result) => return result,
            };
            let result = self.persist(name, change).await;
            if result.status == StoreStatus::Conflict && attempt == 0 && retry && edit.retryable() {
                continue;
            }
            return result;
        }
        unreachable!()
    }

    async fn commit_document(&mut self, doc: flows::Document) -> StoreResult {
        let name = doc.name;
        if self.cache.trust_reserved && name.route() {
            return StoreStatus::Busy.into();
        }
        if !self.cache.physical.contains_key(&name) || self.cache.pending.contains(&name) {
            return StoreStatus::Conflict.into();
        }
        if !doc.cleaned.is_empty() {
            if name != Block::Networks {
                return StoreStatus::Invalid.into();
            }
            let Ok(current) = edit::networks(self.cache.raw(name), &self.port) else {
                return StoreStatus::Unreadable.into();
            };
            for proof in doc.cleaned {
                let mut rows = current.iter().filter(|n| n.record.id == proof.id);
                if rows
                    .next()
                    .is_none_or(|n| n.record.revision != proof.revision)
                    || rows.next().is_some()
                    || self.cache.epochs.get(&proof.id) != Some(&proof.epoch)
                {
                    return StoreStatus::Conflict.into();
                }
            }
        }
        self.persist(
            name,
            edit::Change {
                bytes: Some(doc.bytes),
                waiter: None,
                result: StoreStatus::Saved.into(),
            },
        )
        .await
    }

    async fn persist(&mut self, name: Block, change: edit::Change) -> StoreResult {
        if name.route() {
            self.advance()
        }
        let mut membership = Vec::new();
        if name == Block::Networks {
            let before = edit::networks(self.cache.raw(name), &self.port);
            let after = edit::networks(
                change.bytes.as_ref().expect("network document").as_ref(),
                &self.port,
            );
            let ids =
                |rows: Vec<moke_domain::store::Stored<moke_domain::store::RestoreNetwork>>| {
                    rows.into_iter()
                        .map(|v| v.record.id)
                        .collect::<HashSet<_>>()
                };
            let (Ok(before), Ok(after)) = (before, after) else {
                return StoreStatus::Unreadable.into();
            };
            let (before, after) = (ids(before), ids(after));
            for id in before.symmetric_difference(&after) {
                membership.push((id.clone(), after.contains(id)));
                if before.contains(id) || self.cache.epochs.contains_key(id) {
                    let next = self.cache.epochs.get(id).copied().unwrap_or(0) + 1;
                    self.cache.epochs.insert(id.clone(), next);
                    self.notify_epoch(id.clone(), next);
                }
            }
        }
        self.commit += 1;
        let round = self.root.serial;
        let commit = self.commit;
        let request = StoreCall::Write {
            name,
            round,
            commit,
            expected: self.cache.physical[&name],
            bytes: change.bytes.clone(),
            waiter: change.waiter,
        };
        let reply = self.backend.request(request).await;
        let status = match reply {
            Ok(StoreReply::Durable { version }) => {
                self.cache.set(name, version, change.bytes);
                for (id, present) in membership {
                    self.port.network.membership(&id, present);
                }
                if name == Block::Networks {
                    self.port.network.stored();
                }
                return change.result;
            }
            Err(StoreStatus::Busy) => return StoreStatus::Busy.into(),
            Ok(reply) => {
                write_status(&reply, change.waiter.is_some()).unwrap_or(StoreStatus::Unknown)
            }
            Err(_) => StoreStatus::Unknown,
        };
        self.cache.forget(name);
        // Only a mismatch before claiming the proof permits another decision.
        if change.waiter.is_some() && status == StoreStatus::Conflict {
            return StoreStatus::Unavailable.into();
        }
        if status == StoreStatus::Unknown {
            self.cache.pending.insert(name);
            self.cache.trust_reserved |= change.waiter.is_some();
            self.resolving.spawn(resolve(
                self.backend.clone(),
                self.port.clone(),
                name,
                round,
                commit,
                membership,
            ));
        }
        status.into()
    }
}

fn write_status(reply: &StoreReply, claimed: bool) -> Option<StoreStatus> {
    Some(match reply {
        StoreReply::Durable { .. } => StoreStatus::Saved,
        StoreReply::Conflict => StoreStatus::Conflict,
        StoreReply::Unreadable => StoreStatus::Unreadable,
        StoreReply::Refused => StoreStatus::Cancelled,
        StoreReply::SealFailed => StoreStatus::Encryption,
        StoreReply::TrustRolledBack if claimed => StoreStatus::NotSaved,
        StoreReply::TrustRolledBack | StoreReply::Io | StoreReply::NotApplied => StoreStatus::Io,
        StoreReply::TrustUnconfirmed => StoreStatus::Unknown,
        _ => return None,
    })
}

async fn resolve(
    backend: Arc<impl Blobs>,
    port: Port,
    name: Block,
    round: u64,
    commit: u64,
    membership: Vec<(String, bool)>,
) -> Resolution {
    let mut delay = Duration::from_millis(500);
    loop {
        if let Ok(reply) = backend
            .request(StoreCall::Resolve {
                name,
                round,
                commit,
            })
            .await
            && let Some(status) = write_status(&reply, false)
        {
            return Resolution::Stopped(name, status, membership);
        }
        backoff(&port, &mut delay).await;
    }
}

async fn reload(backend: Arc<impl Blobs>, port: Port, name: Block, round: u64) -> Resolution {
    let mut delay = Duration::from_millis(500);
    loop {
        if let Ok(reply @ (StoreReply::Present { .. } | StoreReply::Missing { .. })) =
            backend.request(StoreCall::Read { name, round }).await
        {
            return Resolution::Reloaded(name, reply);
        }
        backoff(&port, &mut delay).await;
    }
}

async fn backoff(port: &Port, delay: &mut Duration) {
    let until = port.clock.sample().elapsed + *delay;
    while let Some(left) = until
        .checked_sub(port.clock.sample().elapsed)
        .filter(|d| !d.is_zero())
    {
        tokio::time::sleep(left.min(Duration::from_secs(2))).await;
    }
    *delay = (*delay * 2).min(Duration::from_secs(30));
}
