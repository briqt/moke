// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::{collections::HashMap, sync::Arc};
use zeroize::Zeroizing;

#[derive(Clone)]
pub struct StoreBytes(Arc<Zeroizing<Vec<u8>>>);

impl From<Vec<u8>> for StoreBytes {
    fn from(bytes: Vec<u8>) -> Self {
        Self(Arc::new(Zeroizing::new(bytes)))
    }
}
impl AsRef<[u8]> for StoreBytes {
    fn as_ref(&self) -> &[u8] {
        &self.0
    }
}

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
pub enum Block {
    Hosts,
    Networks,
    Keys,
    Trust,
    Layout,
    Sync,
}

#[derive(Clone)]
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

#[derive(Clone)]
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
impl StoreCall {
    pub(crate) fn accepts(&self, reply: &StoreReply) -> bool {
        use StoreReply::*;
        match reply {
            Io | Refused => true,
            Present { .. } | Missing { .. } => matches!(self, Self::Read { .. }),
            Sealed => matches!(self, Self::Seal { .. }),
            NotApplied => matches!(self, Self::Resolve { .. }),
            Unreadable => !matches!(self, Self::Seal { .. }),
            _ => matches!(self, Self::Write { .. } | Self::Resolve { .. }),
        }
    }
}

#[derive(Clone)]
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

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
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
#[derive(Clone)]
pub struct StoreResult {
    pub status: StoreStatus,
    pub value: Option<StoreBytes>,
    pub epoch: Option<u64>,
}
impl From<StoreStatus> for StoreResult {
    fn from(status: StoreStatus) -> Self {
        Self {
            status,
            value: None,
            epoch: None,
        }
    }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReadState {
    Values,
    Missing,
    Unreadable,
    Pending,
    Failed,
}
#[derive(Clone)]
pub struct BlockView {
    pub name: Block,
    pub state: ReadState,
    pub revision: u64,
    pub bytes: Option<StoreBytes>,
}
#[derive(Clone)]
pub struct StoreView {
    pub blocks: Vec<BlockView>,
    pub epochs: HashMap<String, u64>,
    pub lineage: u64,
}
