// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_ssh::{HostKeys, SftpAttrs, save::*};

#[uniffi::remote(Record)]
pub struct HostKeys {
    pub target: String,
    pub jump: Option<String>,
}

#[uniffi::remote(Record)]
pub struct SftpAttrs {
    pub size: Option<u64>,
    pub mtime: Option<u32>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub mode: Option<u32>,
}

#[uniffi::remote(Record)]
pub struct SaveLink {
    pub raw: String,
    pub resolved: String,
}

#[uniffi::remote(Record)]
pub struct SaveEvidence {
    pub path: String,
    pub attrs: Option<SftpAttrs>,
    pub link: Option<SaveLink>,
    /// Only a conflict with a missing entry can authorize recreation.
    pub recreate_mask: Option<u32>,
    /// Where the server says that the directory of `path` leads, if it does.
    #[uniffi(default = None)]
    pub folder: Option<String>,
}

#[uniffi::remote(Record)]
pub struct SaveRequest {
    pub path: String,
    pub expected: SaveEvidence,
    pub bytes: Vec<u8>,
    pub review_only: bool,
}

#[uniffi::remote(Enum)]
pub enum SaveStage {
    Verify,
    Create,
    Open,
    Write,
    Permissions,
    Close,
    Rename,
    Truncate,
    Cleanup,
}

#[uniffi::remote(Enum)]
pub enum SaveField {
    Size,
    Mtime,
    Mode,
}

#[uniffi::remote(Enum)]
pub enum SaveReason {
    MissingAttributes {
        fields: Vec<SaveField>,
    },
    InvalidTarget,
    Denied,
    Failed,
    /// Its owner or group can neither be kept nor passed on.
    Ownership,
}

#[uniffi::remote(Enum)]
pub enum SaveResult {
    Conflict {
        observed: SaveEvidence,
        temporary_left: bool,
    },
    NotWritten {
        stage: SaveStage,
        reason: SaveReason,
        temporary_left: bool,
    },
    Committed {
        snapshot: SaveEvidence,
    },
    CommittedNeedsRefresh {
        reason: SaveReason,
    },
    PossiblyPartial {
        stage: SaveStage,
    },
    Unknown {
        stage: SaveStage,
        temporary_left: bool,
    },
}
