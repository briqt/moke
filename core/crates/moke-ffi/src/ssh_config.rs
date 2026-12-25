// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::Kernel;
use moke_domain::*;
use moke_kernel::{control::OperationId, store::SshConfigReply};

#[uniffi::remote(Record)]
pub struct SshConfigFile {
    pub name: String,
    pub content: Vec<u8>,
}

#[uniffi::remote(Record)]
pub struct SshConfigPreview {
    pub revision: String,
    pub groups: Vec<SshConfigGroup>,
    pub code_hosts: Vec<SshConfigRow>,
    pub without_username: Vec<String>,
    pub keys: Vec<SshConfigKey>,
    pub unused: Vec<String>,
    pub missing_includes: u32,
    pub skipped: Vec<SshConfigSkipped>,
}

#[uniffi::remote(Record)]
pub struct SshConfigGroup {
    pub name: String,
    pub rows: Vec<SshConfigRow>,
}

#[uniffi::remote(Record)]
pub struct SshConfigRow {
    pub id: u32,
    pub name: String,
    pub aliases: Vec<String>,
    pub address: String,
    pub port: i32,
    pub username: String,
    pub via: Vec<String>,
    pub status: SshConfigStatus,
    pub checked: bool,
    pub actions: Vec<SshConfigAction>,
    pub brings: Option<u32>,
    pub waits_for: Option<u32>,
    pub saved_name: String,
    pub changes: Vec<SshConfigChange>,
    pub problem: Option<SshConfigProblem>,
}

#[uniffi::remote(Enum)]
pub enum SshConfigStatus {
    New,
    Imported,
    SameAsSaved,
    Changed,
    ChangedBoth,
    SameName,
    NeedsUsername,
    Unsupported,
}

#[uniffi::remote(Enum)]
pub enum SshConfigAction {
    Add,
    Update,
}

#[uniffi::remote(Record)]
pub struct SshConfigChange {
    pub field: SshConfigField,
    pub from: String,
    pub to: String,
}

#[uniffi::remote(Enum)]
pub enum SshConfigField {
    Address,
    Port,
    Username,
    Route,
}

#[uniffi::remote(Record)]
pub struct SshConfigProblem {
    pub jump: String,
    pub reason: SshConfigReason,
}

#[uniffi::remote(Enum)]
pub enum SshConfigReason {
    Setting {
        name: String,
    },
    Line {
        name: String,
        file: String,
        line: u32,
    },
    JumpChain {
        count: u32,
    },
    JumpLoop,
    Refused {
        message: String,
    },
}

#[uniffi::remote(Record)]
pub struct SshConfigKey {
    pub path: String,
    pub name: String,
    pub rows: Vec<u32>,
}

#[uniffi::remote(Record)]
pub struct SshConfigSkipped {
    pub file: String,
    pub lines: Vec<u32>,
}

#[uniffi::remote(Record)]
pub struct SshConfigImport {
    pub files: Vec<SshConfigFile>,
    pub username: String,
    pub revision: String,
    pub choices: Vec<SshConfigChoice>,
    pub now: i64,
}

#[uniffi::remote(Record)]
pub struct SshConfigChoice {
    pub row: u32,
    pub action: SshConfigAction,
}

#[uniffi::remote(Record)]
pub struct SshConfigImported {
    pub added: Vec<String>,
    pub updated: Vec<String>,
    pub keys: Vec<SshConfigKeyUse>,
}

#[uniffi::remote(Record)]
pub struct SshConfigKeyUse {
    pub path: String,
    pub name: String,
    pub hosts: Vec<String>,
    pub names: Vec<String>,
}

#[uniffi::remote(Enum)]
pub enum SshConfigReply {
    Ready { preview: SshConfigPreview },
    TooLarge,
    Unreadable,
    Unavailable,
}

#[uniffi::export]
impl Kernel {
    /// What importing the files would mean for the saved hosts. Carried out by
    /// [StoreEdit::SshConfigImport].
    pub async fn ssh_config_preview(
        &self,
        root: OperationId,
        files: Vec<SshConfigFile>,
        username: String,
    ) -> SshConfigReply {
        crate::runtime::kernel()
            .store
            .preview_ssh_config(&self.0, root, files, username)
            .await
    }
}
