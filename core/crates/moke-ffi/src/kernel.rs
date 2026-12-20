// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Asynchronous application dispatch. Dropping an observer never cancels an operation.
use moke_domain::EffectiveTarget;
use moke_kernel::files::{queue::Row as TransferRow,transfer::TransferCall};
use moke_kernel::files::{
    LocalRefusal,
    local::{CreateKind, HostFd, OpenMode},
};
use moke_kernel::network::bridge::{NetCall, NetReply};
use moke_kernel::platform::{self, HostRequest};
use moke_kernel::store::{NetworkCleanupResult, Prepared, StoreCall, StoreReply, SyncCall, SyncReply};
use moke_kernel::{
    control::*,
    executor::Phase,
    port::{Closed, Port},
    projection::*,
};
use std::sync::Arc;
#[uniffi::remote(Enum)]
pub enum HostRequest {
    Sync { call: SyncCall },
    NetworkCancelLogin { id: String, operation: u64 },
    NetworkCleanup { prepared: Prepared, device_name: String, deleting: bool, operation: u64 },
    NetworkRevoked {
        network: String,
        epoch: u64,
    },
    Storage {
        call: StoreCall,
    },
    Prepare,
    Route {
        jump: bool,
        approval: Option<u64>,
    },
    Gateway {
        jump: bool,
    },
    Diagnostic,
    Verify {
        jump: bool,
        algorithm: String,
        fingerprint: String,
        legacy: Option<String>,
    },
    Authenticate {
        jump: bool,
    },
    Banner {
        jump: bool,
        text: String,
        approval: Option<u64>,
    },
    Authenticated {
        approval: Option<u64>,
    },
    Resolve,
    RelayOpen {
        target: String,
    },
    RelayStart {
        resource: u64,
        port: u16,
        key: String,
    },
    FileOpen {
        uri: String,
        mode: OpenMode,
    },
    FileCreate {
        kind: CreateKind,
        read: u64,
    },
    FileStat {
        uri: String,
    },
    AttachSettle,
    FileFinish {
        resource: u64,
        ack: bool,
    },
    Transfer { call: TransferCall },
    Net {
        call: NetCall,
    },
}

#[uniffi::remote(Enum)]
pub enum OpenMode {
    Read,
    ReadWrite,
}

#[uniffi::remote(Enum)]
pub enum CreateKind {
    Download { name: String, tree: Option<String> },
    Cache { format: moke_domain::PreviewFormat },
    Shared { name: String },
}

#[uniffi::remote(Enum)]
pub enum LocalRefusal {
    Denied,
    Missing,
    Unreadable,
    Busy,
    Other,
}

/// A host's answer as it crosses the boundary. A file's `fd` is a number the
/// host detached for this answer; it becomes a kernel handoff only in
/// [Kernel::answer_host].
#[derive(uniffi::Enum)]
#[allow(
    clippy::large_enum_variant,
    reason = "The host exchanges one owned route by value per hop."
)]
pub enum HostAnswer {
    Sync { reply: SyncReply },
    NetworkCleaned { result: NetworkCleanupResult },
    Storage {
        reply: StoreReply,
    },
    Commands {
        startup: Option<String>,
        login: String,
        trust_wait: bool,
    },
    Route {
        target: EffectiveTarget,
        epoch: u64,
    },
    Ticket {
        resource: u64,
        host: String,
        port: u16,
        username: String,
        password: String,
    },
    Diagnostic {
        code: Option<String>,
    },
    Verified {
        trusted: bool,
        changed: bool,
        notice: Option<String>,
    },
    Password {
        value: String,
    },
    Key {
        pem: String,
        passphrase: Option<String>,
    },
    Approval,
    Resolved {
        address: String,
    },
    Relay {
        resource: u64,
        port: u16,
    },
    File {
        resource: u64,
        fd: i32,
        uri: String,
        token: u64,
        seekable: bool,
        syncable: bool,
        adapted: bool,
        actual_tree: Option<String>,
        size: Option<u64>,
        modified: Option<i64>,
    },
    Stat {
        size: Option<u64>,
        modified: Option<i64>,
        length: Option<u64>,
    },
    Refused {
        reason: LocalRefusal,
    },
    Settled { insert: bool },
    Net {
        reply: NetReply,
    },
    Done,
    Failed,
    Failure {
        message: String,
        code: Option<String>,
    },
    Attempt { resource: u64, target: EffectiveTarget, epoch: u64, binding: OperationId },
    Destination { target: EffectiveTarget, epoch: u64, binding: OperationId },
    Restored { rows: Vec<TransferRow>, discarded: Option<u64>, reset: bool },
    Explained { text: String },
    WriteFailed { io: bool },
}

impl HostAnswer {
    /// # Safety
    ///
    /// A file answer's `fd` must be a descriptor the host detached for this
    /// answer and closes itself only after its offer is released or the
    /// answer is refused.
    unsafe fn into_kernel(self) -> platform::HostAnswer {
        use platform::HostAnswer as K;
        match self {
            Self::Sync { reply } => K::Sync { reply },
            Self::NetworkCleaned { result } => K::NetworkCleaned { result },
            Self::Storage { reply } => K::Storage { reply },
            Self::Commands {
                startup,
                login,
                trust_wait,
            } => K::Commands {
                startup,
                login,
                trust_wait,
            },
            Self::Route { target, epoch } => K::Route { target, epoch },
            Self::Ticket {
                resource,
                host,
                port,
                username,
                password,
            } => K::Ticket {
                resource,
                host,
                port,
                username,
                password,
            },
            Self::Diagnostic { code } => K::Diagnostic { code },
            Self::Verified {
                trusted,
                changed,
                notice,
            } => K::Verified {
                trusted,
                changed,
                notice,
            },
            Self::Password { value } => K::Password { value },
            Self::Key { pem, passphrase } => K::Key { pem, passphrase },
            Self::Approval => K::Approval,
            Self::Resolved { address } => K::Resolved { address },
            Self::Relay { resource, port } => K::Relay { resource, port },
            Self::File {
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
            } => K::File {
                resource,
                // SAFETY: the caller's contract for file answers.
                fd: unsafe { HostFd::detached(fd) },
                uri,
                token,
                seekable,
                syncable,
                adapted,
                actual_tree,
                size,
                modified,
            },
            Self::Stat {
                size,
                modified,
                length,
            } => K::Stat {
                size,
                modified,
                length,
            },
            Self::Refused { reason } => K::Refused { reason },
            Self::Settled { insert } => K::Settled { insert },
            Self::Attempt {resource,target,epoch,binding} => K::Attempt {resource,target,epoch,binding},
            Self::Destination {target,epoch,binding} => K::Destination {target,epoch,binding},
            Self::Restored {rows,discarded,reset} => K::Restored {rows,discarded,reset},
            Self::Explained {text} => K::Explained {text},
            Self::WriteFailed {io} => K::WriteFailed {io},
            Self::Net { reply } => K::Net { reply },
            Self::Done => K::Done,
            Self::Failed => K::Failed,
            Self::Failure { message, code } => K::Failure { message, code },
        }
    }
}

#[derive(uniffi::Record)]
pub struct HostWork {
    pub request: HostRequest,
    pub deadline_ms: u64,
}

#[uniffi::remote(Enum)]
pub enum Phase {
    Open,
    Revoked,
    WorkersExited,
    Reclaimed,
}

#[uniffi::remote(Record)]
pub struct OperationId {
    pub instance: u64,
    pub serial: u64,
}

#[uniffi::remote(Enum)]
pub enum ReplyKind {
    Handle,
    Permission,
}

#[uniffi::remote(Record)]
pub struct RequestId {
    pub owner: OperationId,
    pub generation: u64,
    pub expected: ReplyKind,
}

#[uniffi::remote(Enum)]
pub enum PlatformReply {
    Offer { resource: u64 },
    Permission { granted: bool },
    Abandoned,
}

#[uniffi::remote(Enum)]
pub enum Decision {
    Accepted,
    Rejected,
    Invalid,
}

#[uniffi::remote(Enum)]
pub enum Admission {
    Accepted,
    Duplicate,
    Busy,
    Invalid,
    Retired,
}

#[uniffi::remote(Enum)]
pub enum Outcome {
    Pending,
    Succeeded,
    Cancelled,
    TimedOut,
    Abandoned,
    Denied,
    EngineFault,
}

#[uniffi::remote(Record)]
pub struct OperationState {
    pub outcome: Outcome,
    pub phase: Phase,
}

#[uniffi::remote(Enum)]
pub enum Notice {
    Tmux {
        sequence: u64,
    },
    Request {
        id: RequestId,
        source: u64,
    },
    Interrupt {
        id: RequestId,
    },
    Handoff {
        id: RequestId,
        resource: u64,
        accepted: bool,
    },
    Release {
        id: RequestId,
        resource: u64,
    },
    Result {
        op: OperationId,
        outcome: Outcome,
    },
    Terminal {
        op: OperationId,
        outcome: Outcome,
    },
}

#[uniffi::remote(Record)]
pub struct ControlBatch {
    pub instance: u64,
    pub sequence: u64,
    pub items: Vec<Notice>,
}

#[uniffi::remote(Record)]
pub struct Binding {
    pub owner: OperationId,
    pub view: u64,
    pub generation: u64,
}

#[uniffi::remote(Record)]
pub struct ViewSnapshot {
    pub binding: Binding,
    pub through: u64,
    pub title: String,
    pub state: OperationState,
}

#[uniffi::remote(Enum)]
pub enum Change {
    State { state: OperationState },
    Title { title: String },
    Transient { message: String, expires_ms: u64 },
}

#[uniffi::remote(Enum)]
pub enum ViewBatch {
    Delta {
        binding: Binding,
        first: u64,
        through: u64,
        changes: Vec<Change>,
    },
    Gap {
        binding: Binding,
        first: u64,
        through: u64,
    },
}

#[derive(Debug, uniffi::Error)]
pub enum KernelError {
    Closed,
}
impl std::fmt::Display for KernelError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("kernel unavailable")
    }
}
impl std::error::Error for KernelError {}
impl From<Closed> for KernelError {
    fn from(_: Closed) -> Self {
        Self::Closed
    }
}

#[derive(uniffi::Object)]
pub struct Kernel(pub(crate) Port);

#[uniffi::export]
pub async fn application_kernel() -> Arc<Kernel> {
    Arc::new(Kernel(crate::runtime::kernel().port.clone()))
}

#[uniffi::export]
impl Kernel {
    pub async fn report_resume(&self) -> Result<(), KernelError> {
        Ok(self.0.resume().await?)
    }
    /// The host dismissed the approval prompt shown for `request`.
    pub async fn dismiss_approval(&self, request: OperationId) -> bool {
        self.0.dismiss_approval(request)
    }
    pub async fn host_work(&self, id: RequestId) -> Result<Option<HostWork>, KernelError> {
        Ok(self
            .0
            .host_request(id)
            .await?
            .map(|(request, deadline_ms)| HostWork {
                request,
                deadline_ms,
            }))
    }
    /// Only the foreign host calls this: Rust code cannot reach it, so no safe
    /// Rust caller hands over a descriptor number it still owns.
    async fn answer_host(&self, id: RequestId, value: HostAnswer) -> Result<Decision, KernelError> {
        // SAFETY: the host detaches a file answer's descriptor for that
        // answer, and closes it only once its offer is released or the answer
        // is refused.
        let value = unsafe { value.into_kernel() };
        Ok(self.0.host_answer(id, value).await?)
    }
    pub async fn instance(&self) -> u64 {
        self.0.instance()
    }
    pub async fn submit(
        &self,
        op: OperationId,
        kind: ReplyKind,
        source: u64,
        timeout_ms: u64,
    ) -> Result<Admission, KernelError> {
        Ok(self.0.submit(op, kind, source, timeout_ms).await?)
    }
    pub async fn operation(&self, op: OperationId) -> Result<Option<OperationState>, KernelError> {
        Ok(self.0.operation(op).await?)
    }
    pub async fn cancel(&self, op: OperationId) -> Result<Option<OperationState>, KernelError> {
        Ok(self.0.cancel(op).await?)
    }
    pub async fn dispose(&self, op: OperationId) -> Result<bool, KernelError> {
        Ok(self.0.dispose(op).await?)
    }
    pub async fn next_control(&self) -> Result<ControlBatch, KernelError> {
        Ok(self.0.next_control().await?)
    }
    pub async fn ack(&self, instance: u64, sequence: u64) -> Result<bool, KernelError> {
        Ok(self.0.ack(instance, sequence).await?)
    }
    pub async fn reply(
        &self,
        id: RequestId,
        value: PlatformReply,
    ) -> Result<Decision, KernelError> {
        Ok(self.0.reply(id, value).await?)
    }
    pub async fn offer_status(
        &self,
        id: RequestId,
        resource: u64,
    ) -> Result<Option<Decision>, KernelError> {
        Ok(self.0.offer_status(id, resource).await?)
    }
    pub async fn bind(
        &self,
        op: OperationId,
        view: u64,
    ) -> Result<Option<ViewSnapshot>, KernelError> {
        Ok(self.0.bind(op, view).await?)
    }
    pub async fn unbind(&self, binding: Binding) -> Result<bool, KernelError> {
        Ok(self.0.unbind(binding).await?)
    }
    pub async fn snapshot(&self, binding: Binding) -> Result<Option<ViewSnapshot>, KernelError> {
        Ok(self.0.snapshot(binding).await?)
    }
    pub async fn read(
        &self,
        binding: Binding,
        after: u64,
    ) -> Result<Option<ViewBatch>, KernelError> {
        Ok(self.0.read(binding, after).await?)
    }
    /// The phase of the file owner admitted under `root`, if any. Taking
    /// over after a lost admission receipt starts here.
    pub async fn files_lookup(&self, root: OperationId) -> Option<Phase> {
        crate::runtime::kernel().files.lookup(root)
    }
    /// Revokes the file owner of `root`.
    pub async fn files_cancel(&self, root: OperationId) -> Option<Phase> {
        crate::runtime::kernel().files.cancel(root)
    }
    /// Waits until the file owner of `root` reclaimed everything, then
    /// forgets it. False when no owner was admitted under `root`.
    pub async fn files_drain(&self, root: OperationId) -> bool {
        crate::runtime::kernel().files.drain(root).await
    }
}
