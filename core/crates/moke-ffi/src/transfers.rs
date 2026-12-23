// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{CheckpointState, TransferDestination, TransferResult};
use moke_kernel::{
    control::OperationId,
    files::{
        queue::{Failure as TransferProblem, Row as TransferRow, Version as FileVersion},
        transfer::TransferCall,
    },
};
use moke_ssh::HostKeys;

#[uniffi::remote(Enum)]
pub enum TransferProblem {
    Text(String),
    Interrupted,
    Destination { upload: bool, missing: bool },
    OtherServer,
    Result(TransferResult),
    OtherFolder,
}

#[uniffi::remote(Record)]
pub struct TransferRow {
    pub id: String,
    pub host: String,
    pub label: String,
    pub upload: bool,
    pub path: String,
    pub name: String,
    pub uri: String,
    pub tree: String,
    pub actual_tree: Option<String>,
    pub total: Option<i64>,
    pub done: i64,
    pub state: CheckpointState,
    pub error: Option<TransferProblem>,
    pub size: Option<i64>,
    pub modified: Option<i64>,
    pub verified: Option<bool>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub append: bool,
    pub created: i64,
    pub destination: Option<TransferDestination>,
    pub server: Option<HostKeys>,
    pub folder: Option<String>,
    pub restart: Option<u64>,
    pub left: Option<FileVersion>,
}
#[uniffi::remote(Record)]
pub struct FileVersion {
    pub length: u64,
    pub modified: i64,
}

#[uniffi::remote(Enum)]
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
        problems: Vec<TransferProblem>,
    },
    Explain {
        root: OperationId,
        notice: Option<String>,
    },
    DrainPipes,
    Drain,
    Measure {
        uri: String,
    },
    Discard {
        uri: String,
        length: u64,
        modified: i64,
    },
}

use crate::{FileError, runtime::kernel};
use moke_kernel::files::{
    queue::{
        Command as TransferCommand, Completion as TransferCompletion, Discarded as TransferDiscard,
        Leftover as TransferLeftover, Snapshot as TransferUpdate, Storage as CheckpointStorage,
    },
    registry::Stamp as FileStamp,
    transfer::Transfers,
};
use std::{collections::HashMap, sync::Arc};

#[uniffi::remote(Enum)]
pub enum TransferCommand {
    Cancel { id: String },
    Interrupt,
    Remove { id: String },
    Clear,
    RetryStorage,
}
#[uniffi::remote(Enum)]
pub enum CheckpointStorage {
    Loading,
    ReadFailed,
    Ready(u64),
    Pending { seq: u64, io: bool },
}
#[uniffi::remote(Enum)]
pub enum TransferLeftover {
    Owned,
    Kept,
    Deleting,
}
#[uniffi::remote(Enum)]
pub enum TransferDiscard {
    Deleted,
    Kept,
    Failed,
    Unchanged,
}
#[uniffi::remote(Record)]
pub struct TransferCompletion {
    pub sequence: u64,
    pub host: String,
    pub directory: String,
}
#[uniffi::remote(Record)]
pub struct TransferUpdate {
    pub revision: u64,
    pub storage: CheckpointStorage,
    pub rows: Vec<TransferRow>,
    pub leftovers: HashMap<String, TransferLeftover>,
    pub discarded: Option<u64>,
    pub reset: bool,
    pub completed: u64,
    pub events: Vec<TransferCompletion>,
    pub networks: Vec<String>,
}

#[derive(uniffi::Record)]
pub struct TransferStamp {
    pub binding: OperationId,
    pub network: String,
    pub epoch: u64,
}
impl From<TransferStamp> for FileStamp {
    fn from(value: TransferStamp) -> Self {
        Self {
            binding: value.binding,
            network: value.network,
            epoch: moke_kernel::identity::SessionNetworkEpoch(value.epoch),
        }
    }
}
#[derive(uniffi::Record)]
pub struct TransferItem {
    pub row: TransferRow,
    pub approval: Option<moke_ssh::SftpAttrs>,
}
#[derive(uniffi::Object)]
pub struct TransferQueue(Arc<Transfers>);

#[uniffi::export]
pub async fn start_transfers(
    root: OperationId,
    downloads: String,
) -> Result<Arc<TransferQueue>, FileError> {
    let k = kernel();
    if root.instance != k.port.instance() || root.serial == 0 || root.serial >= 1 << 63 {
        return Err(FileError::Gone);
    }
    Transfers::start(k, root, downloads)
        .map(|q| Arc::new(TransferQueue(q)))
        .ok_or(FileError::Busy)
}
#[uniffi::export]
pub async fn transfer_issue(root: OperationId) -> Result<(), FileError> {
    Err(kernel()
        .files
        .issue(root)
        .map(Into::into)
        .unwrap_or(FileError::Gone))
}

#[uniffi::export]
impl TransferQueue {
    pub async fn enqueue(
        &self,
        items: Vec<TransferItem>,
        stamp: Option<TransferStamp>,
    ) -> Result<(), FileError> {
        self.0
            .rows(items.len(), move |registry, run| {
                let rows = items.into_iter().map(|v| (v.row, v.approval)).collect();
                registry.enqueue(run, rows, stamp.map(Into::into))
            })
            .await
            .ok_or(FileError::Gone)?
            .map_err(|_| FileError::Busy)
    }
    pub async fn retry(&self, id: String, restart: Option<u64>, stamp: Option<TransferStamp>) {
        kernel()
            .files
            .retry(self.0.run, &id, restart, stamp.map(Into::into));
    }
    pub async fn command(&self, command: TransferCommand) {
        kernel().files.command(self.0.run, command)
    }
    /// Delete a failed download's own file, then remove its row. The wait
    /// lasts as long as the host's deletion; other calls may pass it.
    pub async fn discard(&self, id: String) -> TransferDiscard {
        self.0.discard(id).await
    }
    pub async fn snapshot(&self) -> Option<TransferUpdate> {
        self.0
            .rows(0, |registry, run| registry.snapshot(run))
            .await
            .flatten()
    }
    pub async fn after(&self, revision: u64) -> Option<TransferUpdate> {
        let files = &kernel().files;
        let mut watch = files.changes();
        let current = *watch.borrow_and_update();
        if current <= revision && files.running(self.0.run) {
            watch.changed().await.ok()?;
        }
        self.snapshot().await
    }
    pub async fn stop(&self) {
        self.0.stop().await
    }
}
