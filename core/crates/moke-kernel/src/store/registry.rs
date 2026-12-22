// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{
    exec::{Executor, Message, ReadPolicy},
    host::{Blobs, Host},
    *,
};
use crate::{
    control::{Admission, OperationId},
    port::Port,
};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{mpsc, oneshot, watch};

const LIMIT: usize = 64;
type Receipt = watch::Sender<Option<StoreResult>>;
struct Slot {
    result: Receipt,
    expires: Option<Duration>,
}
struct Binding {
    root: OperationId,
    high: u64,
    tx: mpsc::Sender<Message>,
    stop: watch::Sender<bool>,
    done: watch::Receiver<bool>,
    slots: HashMap<u64, Slot>,
    flows: HashMap<u64, watch::Sender<bool>>,
    reads: u64,
    /// Operations the kernel submitted itself.
    own: u64,
}
/// The first number of the kernel's own operations. A host's numbers stay
/// below it, so neither side can retire or repeat the other's.
const OWN: u64 = 1 << 63;
impl Binding {
    /// Admits an operation with a new number, or not at all.
    fn accept(
        &mut self,
        serial: u64,
        flow: bool,
        message: impl FnOnce(Option<watch::Receiver<bool>>) -> Message,
    ) -> bool {
        if self.slots.len() >= LIMIT || self.flows.len() >= LIMIT {
            return false;
        }
        let Ok(permit) = self.tx.try_reserve() else {
            return false;
        };
        self.slots.insert(
            serial,
            Slot {
                result: watch::channel(None).0,
                expires: None,
            },
        );
        let cancel = flow.then(|| {
            let (tx, rx) = watch::channel(false);
            self.flows.insert(serial, tx);
            rx
        });
        permit.send(message(cancel));
        true
    }
}
#[derive(Default)]
struct State {
    binding: Option<Binding>,
    last_root: Option<OperationId>,
}
#[derive(Default, Clone)]
pub struct Storage(Arc<Mutex<State>>);

impl Storage {
    pub(crate) fn transfer_blocks(&self) -> Option<TransferBlocks> {
        let state = self.0.lock().unwrap();
        let b = state.binding.as_ref().filter(|b| !*b.stop.borrow())?;
        Some(TransferBlocks {
            tx: b.tx.clone(),
            done: b.done.clone(),
        })
    }

    pub(super) fn active_root(&self) -> Option<OperationId> {
        self.0.lock().unwrap().binding.as_ref().map(|b| b.root)
    }
    pub fn open(&self, port: &Port, root: OperationId) -> Admission {
        self.bind(
            port,
            root,
            Host {
                port: port.clone(),
                root,
            },
        )
    }
    pub(super) fn bind(&self, port: &Port, root: OperationId, backend: impl Blobs) -> Admission {
        let mut state = self.0.lock().unwrap();
        if root.instance != port.instance() || root.serial == 0 || root.serial >= OWN {
            return Admission::Invalid;
        }
        if state.binding.is_some() {
            return Admission::Busy;
        }
        if state
            .last_root
            .is_some_and(|last| root.serial <= last.serial)
        {
            return Admission::Retired;
        }
        state.last_root = Some(root);
        let (tx, rx) = mpsc::channel(LIMIT);
        let (stop, shutdown) = watch::channel(false);
        let (end, done) = watch::channel(false);
        state.binding = Some(Binding {
            root,
            high: root.serial,
            tx,
            stop,
            done,
            slots: HashMap::new(),
            flows: HashMap::new(),
            reads: 0,
            own: 0,
        });
        let worker = Executor::new(port.clone(), self.clone(), root, backend);
        port.handle.spawn(async move {
            worker.run(rx, shutdown).await;
            end.send_replace(true);
        });
        Admission::Accepted
    }
    pub async fn finish(&self, root: OperationId) -> bool {
        let mut done = {
            let state = self.0.lock().unwrap();
            let Some(b) = state.binding.as_ref().filter(|b| b.root == root) else {
                // A caller may lose the receipt after the final detach.
                return state.binding.is_none() && state.last_root == Some(root);
            };
            b.stop.send_replace(true);
            for cancel in b.flows.values() {
                cancel.send_replace(true);
            }
            b.done.clone()
        };
        if done.wait_for(|v| *v).await.is_err() {
            return false;
        }
        let mut state = self.0.lock().unwrap();
        let retired = state.binding.take_if(|b| b.root == root);
        drop(state);
        drop(retired);
        true
    }
    pub fn submit(&self, root: OperationId, id: OperationId, edit: StoreEdit) -> Admission {
        self.admit(root, id, edit.flow_key().is_some(), |cancel| {
            Message::Submit(id, Box::new(edit), cancel)
        })
    }
    pub fn backup(&self, root: OperationId, id: OperationId, command: BackupCommand) -> Admission {
        self.admit(root, id, true, |cancel| {
            Message::Backup(id, command, cancel.expect("flow"))
        })
    }
    fn admit(
        &self,
        root: OperationId,
        id: OperationId,
        flow: bool,
        message: impl FnOnce(Option<watch::Receiver<bool>>) -> Message,
    ) -> Admission {
        let mut state = self.0.lock().unwrap();
        let Some(b) = state
            .binding
            .as_mut()
            .filter(|b| b.root == root && !*b.stop.borrow())
        else {
            return Admission::Retired;
        };
        if id.instance != root.instance || id.serial == 0 || id.serial >= OWN {
            return Admission::Invalid;
        }
        if b.slots.contains_key(&id.serial) {
            return Admission::Duplicate;
        }
        if id.serial <= b.high {
            return Admission::Retired;
        }
        if !b.accept(id.serial, flow, message) {
            return Admission::Busy;
        }
        b.high = id.serial;
        Admission::Accepted
    }
    /// Submits an operation of the kernel's own on the binding `root`. Its
    /// result, cancellation and retirement work like a host's.
    pub(super) fn submit_own(
        &self,
        root: OperationId,
        edit: StoreEdit,
    ) -> Result<OperationId, StoreStatus> {
        let mut state = self.0.lock().unwrap();
        let b = state
            .binding
            .as_mut()
            .filter(|b| b.root == root && !*b.stop.borrow())
            .ok_or(StoreStatus::Cancelled)?;
        let id = OperationId {
            instance: root.instance,
            serial: OWN + b.own,
        };
        let flow = edit.flow_key().is_some();
        let message = |cancel| Message::Submit(id, Box::new(edit), cancel);
        if !b.accept(id.serial, flow, message) {
            return Err(StoreStatus::Busy);
        }
        b.own += 1;
        Ok(id)
    }
    pub fn cancel(&self, root: OperationId, id: OperationId) -> bool {
        let state = self.0.lock().unwrap();
        let Some(binding) = state
            .binding
            .as_ref()
            .filter(|b| b.root == root && id.instance == root.instance)
        else {
            return false;
        };
        let Some(cancel) = binding.flows.get(&id.serial) else {
            return false;
        };
        cancel.send_replace(true);
        // Wake the executor so it drops waiters that have left. If its queue
        // is full it already has a reason to run.
        let _ = binding.tx.try_send(Message::Cancelled);
        true
    }

    pub(super) async fn step(&self, root: OperationId, step: flows::Step) -> StoreResult {
        let (tx, rx) = oneshot::channel();
        {
            let state = self.0.lock().unwrap();
            let Some(b) = state
                .binding
                .as_ref()
                .filter(|b| b.root == root && !*b.stop.borrow())
            else {
                return StoreStatus::Cancelled.into();
            };
            if b.tx.try_send(Message::Step(Box::new(step), tx)).is_err() {
                return StoreStatus::Busy.into();
            }
        }
        rx.await.unwrap_or_else(|_| StoreStatus::Cancelled.into())
    }
    pub(super) fn publish(&self, id: OperationId, value: StoreResult, now: Duration) {
        let tx = {
            let mut state = self.0.lock().unwrap();
            if let Some(b) = &mut state.binding {
                b.flows.remove(&id.serial);
            }
            let Some(slot) = state
                .binding
                .as_mut()
                .and_then(|b| b.slots.get_mut(&id.serial))
            else {
                return;
            };
            slot.expires = Some(now + Duration::from_secs(60));
            slot.result.clone()
        };
        tx.send_replace(Some(value));
    }
    /// Numbers a physical read before it starts, in one order with admission.
    pub(super) fn begin_read(&self) -> u64 {
        let mut state = self.0.lock().unwrap();
        state.binding.as_mut().map_or(0, |b| {
            b.reads += 1;
            b.reads
        })
    }
    pub(super) fn expire(&self, now: Duration) -> Option<Duration> {
        let mut state = self.0.lock().unwrap();
        let b = state.binding.as_mut()?;
        let expired: Vec<_> = b
            .slots
            .extract_if(|_, slot| slot.expires.is_some_and(|t| t <= now))
            .collect();
        let next = b.slots.values().filter_map(|slot| slot.expires).min();
        drop(state);
        drop(expired);
        next.map(|t| t.saturating_sub(now).min(Duration::from_secs(2)))
    }
    pub async fn result(&self, root: OperationId, id: OperationId) -> Option<StoreResult> {
        let mut rx = {
            let state = self.0.lock().unwrap();
            let b = state
                .binding
                .as_ref()
                .filter(|b| b.root == root && id.instance == root.instance)?;
            b.slots.get(&id.serial)?.result.subscribe()
        };
        let value = rx.wait_for(Option::is_some).await.ok()?.clone();
        self.retire(root, id);
        value
    }
    pub fn retire(&self, root: OperationId, id: OperationId) {
        let removed = self
            .0
            .lock()
            .unwrap()
            .binding
            .as_mut()
            .filter(|b| b.root == root && id.instance == root.instance)
            .and_then(|b| b.slots.remove(&id.serial));
        drop(removed);
    }
    pub async fn view(
        &self,
        root: OperationId,
        names: Vec<Block>,
        wait: bool,
        refresh: bool,
    ) -> Option<StoreView> {
        let policy = if wait {
            ReadPolicy::Wait
        } else {
            ReadPolicy::Immediate
        };
        self.read_view(root, names, policy, refresh).await
    }
    pub(super) async fn read_view(
        &self,
        root: OperationId,
        names: Vec<Block>,
        policy: ReadPolicy,
        refresh: bool,
    ) -> Option<StoreView> {
        if names.len() > 6 || names.contains(&Block::Transfers) {
            return None;
        }
        let (tx, rx) = oneshot::channel();
        {
            let state = self.0.lock().unwrap();
            let b = state
                .binding
                .as_ref()
                .filter(|b| b.root == root && !*b.stop.borrow())?;
            b.tx.try_send(Message::View {
                names,
                policy,
                refresh,
                since: b.reads,
                tx,
            })
            .ok()?;
        }
        rx.await.ok()
    }
}

// This handle stays on the original executor even if the application is rebound.
pub(crate) struct TransferBlocks {
    tx: mpsc::Sender<Message>,
    done: watch::Receiver<bool>,
}

impl TransferBlocks {
    pub async fn request(&self, run: u64, op: TransferBlock) -> Result<StoreReply, StoreStatus> {
        let (tx, rx) = oneshot::channel();
        self.tx
            .send(Message::Transfers(run, op, tx))
            .await
            .map_err(|_| StoreStatus::Cancelled)?;
        rx.await.unwrap_or(Err(StoreStatus::Cancelled))
    }

    pub async fn seal(&self, run: u64) {
        loop {
            match self.request(run, TransferBlock::Seal).await {
                Ok(StoreReply::Sealed) => return,
                _ if self.tx.is_closed() => {
                    // Retirement also fences every subround. Channel close alone is insufficient.
                    let _ = self.done.clone().wait_for(|done| *done).await;
                    return;
                }
                _ => tokio::time::sleep(Duration::from_millis(500)).await,
            }
        }
    }
}
