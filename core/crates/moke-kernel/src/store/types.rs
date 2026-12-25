// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{
    RouteHost, RouteNetwork, SshConfigImport, SshConfigImported, SshConfigPreview,
    tmux_machine::TmuxStep,
};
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
    Transfers,
}

#[derive(Clone)]
pub enum TransferBlock {
    Read,
    Backup { version: u64 },
    Write { seq: u64, bytes: StoreBytes },
    Seal,
}

#[derive(Clone)]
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

#[derive(Clone)]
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
impl StoreCall {
    pub(crate) fn accepts(&self, reply: &StoreReply) -> bool {
        use StoreReply::*;
        if let Self::Transfers { op, .. } = self {
            return match reply {
                Io | Refused => true,
                Present { .. } | Missing { .. } | TransferReset => {
                    matches!(op, TransferBlock::Read)
                }
                Durable { .. } | Conflict => matches!(
                    op,
                    TransferBlock::Write { .. } | TransferBlock::Backup { .. }
                ),
                Sealed => matches!(op, TransferBlock::Seal),
                _ => false,
            };
        }
        match reply {
            TransferReset => false,
            Io | Refused => true,
            TrustRolledBack | TrustUnconfirmed => matches!(
                self,
                Self::Write {
                    name: Block::Trust,
                    ..
                } | Self::Resolve {
                    name: Block::Trust,
                    ..
                }
            ),
            Present { .. } | Missing { .. } => matches!(self, Self::Read { .. }),
            Sealed => matches!(self, Self::Seal { .. }),
            NotApplied => matches!(self, Self::Resolve { .. }),
            Unreadable => !matches!(self, Self::Seal { .. }),
            _ => matches!(self, Self::Write { .. } | Self::Resolve { .. }),
        }
    }
}

#[derive(Clone)]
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
    /// Hosts of an SSH configuration, as chosen from a preview.
    SshConfigImport {
        request: SshConfigImport,
    },
    /// A saved key for several hosts at once.
    HostKeyUse {
        ids: Vec<String>,
        key_id: String,
    },
}

#[derive(Clone)]
pub enum SshConfigReply {
    Ready {
        preview: SshConfigPreview,
    },
    /// The text is no configuration anybody uses.
    TooLarge,
    /// The saved hosts cannot be read, so nobody can tell which are new.
    Unreadable,
    Unavailable,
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
pub struct Prepared {
    pub id: String,
    pub revision: i32,
    pub epoch: u64,
    pub tailnet: bool,
    pub control_url: String,
    pub invalid_control: bool,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NetworkCleanupResult {
    Cleared { logged_out: bool },
    Unfinished,
    Failed,
    Absent,
}
#[derive(Clone)]
pub struct StoreResult {
    pub prepared: Option<Prepared>,
    pub cleanup: Option<NetworkCleanupResult>,
    pub conflicts: Vec<String>,
    pub status: StoreStatus,
    pub value: Option<StoreBytes>,
    pub epoch: Option<u64>,
    pub imported: Option<SshConfigImported>,
}
impl From<StoreStatus> for StoreResult {
    fn from(status: StoreStatus) -> Self {
        Self {
            prepared: None,
            cleanup: None,
            conflicts: Vec::new(),
            status,
            value: None,
            epoch: None,
            imported: None,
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
