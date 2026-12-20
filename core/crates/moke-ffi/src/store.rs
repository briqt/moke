// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::Kernel;
use moke_kernel::{
    control::{Admission, OperationId},
    store::*,
};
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
}
#[uniffi::remote(Enum)]
pub enum StoreCall {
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
    Present { version: u64, bytes: StoreBytes },
    Missing { version: u64 },
    Durable { version: u64 },
    Unreadable,
    Conflict,
    SealFailed,
    Io,
    Refused,
    NotApplied,
    Sealed,
}
#[uniffi::remote(Enum)]
pub enum StoreEdit {
    Replace {
        name: Block,
        expected: u64,
        doc: Option<StoreBytes>,
    },
    EpochAdvance {
        network: String,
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
pub struct StoreResult {
    pub status: StoreStatus,
    pub value: Option<StoreBytes>,
    pub epoch: Option<u64>,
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

#[uniffi::export]
impl Kernel {
    pub async fn store_open(&self, root: OperationId) -> Admission {
        crate::legacy::kernel().store.open(&self.0, root)
    }
    pub async fn store_finish(&self, root: OperationId) -> bool {
        crate::legacy::kernel().store.finish(root).await
    }
    pub async fn store_submit(
        &self,
        root: OperationId,
        id: OperationId,
        edit: StoreEdit,
    ) -> Admission {
        crate::legacy::kernel().store.submit(root, id, edit)
    }
    pub async fn store_result(&self, root: OperationId, id: OperationId) -> Option<StoreResult> {
        crate::legacy::kernel().store.result(root, id).await
    }
    pub async fn store_retire(&self, root: OperationId, id: OperationId) {
        crate::legacy::kernel().store.retire(root, id)
    }
    pub async fn store_view(
        &self,
        root: OperationId,
        names: Vec<Block>,
        wait: bool,
    ) -> Option<StoreView> {
        crate::legacy::kernel()
            .store
            .view(root, names, wait, false)
            .await
    }
    pub async fn store_refresh(&self, root: OperationId, name: Block) -> Option<StoreView> {
        crate::legacy::kernel()
            .store
            .view(root, vec![name], false, true)
            .await
    }
}
