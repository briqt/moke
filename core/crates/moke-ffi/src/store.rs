// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::Kernel;
use moke_domain::{
    RouteHost, RouteNetwork, SshConfigImport, SshConfigImported, tmux_machine::TmuxStep,
};
use moke_kernel::{
    control::{Admission, OperationId},
    store::*,
};
use moke_sync::restore_plan::RestoreOptions;
use std::collections::HashMap;

uniffi::custom_type!(StoreBytes, Vec<u8>, {remote,
    lower: |v| v.as_ref().to_vec(),
    try_lift: |bytes| Ok(StoreBytes::from(bytes)),
});
#[uniffi::remote(Enum)]
pub enum Block {
    Hosts,
    Networks,
    Keys,
    Trust,
    Layout,
    Sync,
    Transfers,
}
#[uniffi::remote(Enum)]
pub enum TransferBlock {
    Read,
    Backup { version: u64 },
    Write { seq: u64, bytes: StoreBytes },
    Seal,
}

#[uniffi::remote(Enum)]
pub enum StoreCall {
    Transfers {
        round: u64,
        run: u64,
        commit: u64,
        op: TransferBlock,
    },
    Read {
        name: Block,
        round: u64,
    },
    Write {
        name: Block,
        round: u64,
        commit: u64,
        expected: u64,
        bytes: Option<StoreBytes>,
        waiter: Option<u64>,
    },
    Resolve {
        name: Block,
        round: u64,
        commit: u64,
    },
    Seal {
        round: u64,
    },
}
#[uniffi::remote(Enum)]
pub enum StoreReply {
    TransferReset,
    Present { version: u64, bytes: StoreBytes },
    Missing { version: u64 },
    Durable { version: u64 },
    Unreadable,
    Conflict,
    SealFailed,
    TrustRolledBack,
    TrustUnconfirmed,
    Io,
    Refused,
    NotApplied,
    Sealed,
}
#[uniffi::remote(Enum)]
#[allow(
    clippy::large_enum_variant,
    reason = "Edits cross the bindings by value and enter a bounded queue."
)]
pub enum StoreEdit {
    KeysMigrate {
        now: i64,
    },
    Maintain {
        now: i64,
    },
    NetworkPrepare {
        expected: RouteNetwork,
    },
    NetworkLogout {
        expected: RouteNetwork,
        preview: Option<StoreBytes>,
    },
    NetworkDelete {
        expected: RouteNetwork,
    },
    HostPut {
        entry: StoreBytes,
        editing: bool,
        base: Option<StoreBytes>,
    },
    HostDuplicate {
        source: String,
        id: String,
        suffix: String,
    },
    HostDelete {
        id: String,
    },
    HostRemove {
        id: String,
    },
    HostTouch {
        id: String,
        at: i64,
    },
    HostReorder {
        ids: Vec<String>,
    },
    TmuxForget {
        network: String,
    },
    TmuxRemember {
        step: TmuxStep,
        captured: RouteHost,
        persistent: bool,
        session: String,
    },
    NetworkPut {
        entry: StoreBytes,
        editing: bool,
    },
    NetworkRemove {
        id: String,
        expected: StoreBytes,
        epoch: u64,
    },
    NetworkAdvance {
        id: String,
    },
    KeyPut {
        entry: StoreBytes,
        editing: bool,
        base: Option<StoreBytes>,
    },
    KeyRemove {
        id: String,
    },
    LayoutSet {
        order: Option<Vec<String>>,
        collapsed: Option<Vec<String>>,
    },
    LayoutMerge {
        incoming: Vec<String>,
    },
    SyncPut {
        entry: StoreBytes,
    },
    SyncRecord {
        entry: StoreBytes,
        at: i64,
    },
    SyncClear,
    TrustSet {
        key: String,
        expected: Option<String>,
        waiter: Option<u64>,
    },
    EpochAdvance {
        network: String,
    },
    SshConfigImport {
        request: SshConfigImport,
    },
    HostKeyUse {
        ids: Vec<String>,
        key_id: String,
    },
}
#[uniffi::remote(Enum)]
pub enum StoreStatus {
    Saved,
    Unchanged,
    Conflict,
    Unreadable,
    Missing,
    Invalid,
    Encryption,
    Io,
    Unknown,
    Busy,
    Cancelled,
    DuplicateName,
    TailnetLimit,
    Unavailable,
    AlreadyDone,
    NotSaved,
}
#[uniffi::remote(Record)]
pub struct Prepared {
    pub id: String,
    pub revision: i32,
    pub epoch: u64,
    pub tailnet: bool,
    pub control_url: String,
    pub invalid_control: bool,
}
#[uniffi::remote(Enum)]
pub enum NetworkCleanupResult {
    Cleared { logged_out: bool },
    Unfinished,
    Failed,
    Absent,
}
#[uniffi::remote(Record)]
pub struct StoreResult {
    pub prepared: Option<Prepared>,
    pub cleanup: Option<NetworkCleanupResult>,
    pub conflicts: Vec<String>,
    pub status: StoreStatus,
    pub value: Option<StoreBytes>,
    pub epoch: Option<u64>,
    #[uniffi(default = None)]
    pub imported: Option<SshConfigImported>,
}
#[uniffi::remote(Enum)]
pub enum ReadState {
    Values,
    Missing,
    Unreadable,
    Pending,
    Failed,
}
#[uniffi::remote(Record)]
pub struct BlockView {
    pub name: Block,
    pub state: ReadState,
    pub revision: u64,
    pub bytes: Option<StoreBytes>,
}
#[uniffi::remote(Record)]
pub struct StoreView {
    pub blocks: Vec<BlockView>,
    pub epochs: HashMap<String, u64>,
    pub lineage: u64,
}

#[uniffi::remote(Enum)]
pub enum BackupCommand {
    Clear,
    Configure {
        settings: StoreBytes,
        reuse_password: bool,
    },
    List,
    Upload,
    Download {
        name: String,
        etag: Option<String>,
    },
    Delete {
        name: String,
        etag: Option<String>,
    },
    Open {
        bytes: StoreBytes,
        password: Option<StoreBytes>,
    },
    Preview {
        file: u64,
        options: RestoreOptions,
        settings: bool,
    },
    Apply {
        preview: u64,
    },
    Close {
        file: u64,
    },
}
#[uniffi::remote(Enum)]
pub enum DavOp {
    Ensure,
    List,
    Create { name: String, bytes: StoreBytes },
    Get { name: String },
    Delete { name: String, etag: Option<String> },
}
#[uniffi::remote(Enum)]
pub enum SyncCall {
    Dav {
        config: StoreBytes,
        op: DavOp,
    },
    PrefsExport,
    PrefsImport {
        expected: StoreBytes,
        values: StoreBytes,
        expected_language: String,
        language: Option<String>,
    },
    DeviceInfo,
    NetworkRemovalsFinished {
        operation: u64,
        offline: Vec<String>,
    },
}
#[uniffi::remote(Enum)]
pub enum SyncReply {
    Listed {
        files: StoreBytes,
    },
    Created,
    Exists,
    Body {
        bytes: StoreBytes,
        etag: Option<String>,
    },
    Done,
    DavFailed {
        failure: String,
        status: i32,
    },
    Exported {
        values: StoreBytes,
        language: String,
    },
    Imported {
        preferences: StoreStatus,
        language: StoreStatus,
    },
    Device {
        version: String,
        platform: String,
        device: String,
        created_at: String,
    },
}

#[uniffi::export]
impl Kernel {
    pub async fn store_backup(
        &self,
        root: OperationId,
        id: OperationId,
        command: BackupCommand,
    ) -> Admission {
        crate::runtime::kernel().store.backup(root, id, command)
    }
    pub async fn store_open(&self, root: OperationId, default_control: String) -> Admission {
        if !self.0.set_default_control(default_control) {
            return Admission::Invalid;
        }
        let kernel = crate::runtime::kernel();
        let result = kernel.store.open(&self.0, root);
        if result == Admission::Accepted {
            kernel.files.rebind(root);
        }
        result
    }
    pub async fn store_finish(&self, root: OperationId) -> bool {
        crate::runtime::kernel().store.finish(root).await
    }
    pub async fn store_submit(
        &self,
        root: OperationId,
        id: OperationId,
        edit: StoreEdit,
    ) -> Admission {
        crate::runtime::kernel().store.submit(root, id, edit)
    }
    pub async fn store_result(&self, root: OperationId, id: OperationId) -> Option<StoreResult> {
        crate::runtime::kernel().store.result(root, id).await
    }
    pub async fn store_cancel(&self, root: OperationId, id: OperationId) -> bool {
        crate::runtime::kernel().store.cancel(root, id)
    }
    pub async fn store_retire(&self, root: OperationId, id: OperationId) {
        crate::runtime::kernel().store.retire(root, id)
    }
    pub async fn store_view(
        &self,
        root: OperationId,
        names: Vec<Block>,
        wait: bool,
    ) -> Option<StoreView> {
        crate::runtime::kernel()
            .store
            .view(root, names, wait, false)
            .await
    }
    pub async fn store_refresh(&self, root: OperationId, name: Block) -> Option<StoreView> {
        crate::runtime::kernel()
            .store
            .view(root, vec![name], false, true)
            .await
    }
}
