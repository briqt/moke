// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Hosts of an OpenSSH client configuration: which there are, where each of them leads, and how
//! they become saved hosts.
//!
//! The text is all this works with. No file is opened, no command is run and no name is looked up,
//! so it can say less than ssh in places. Whatever it cannot answer about where a connection goes
//! keeps the host from being imported, with the reason.

mod import;
mod jump;
mod list;
mod parse;
mod program;
mod resolve;
#[cfg(test)]
mod tests;

pub use import::{import_ssh_config, preview_ssh_config, use_key};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigFile {
    /// A path, or no more than the name if that is all there is. Empty for text that was pasted.
    pub name: String,
    pub content: Vec<u8>,
}

/// What the text alone does not tell.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SshConfigContext {
    /// The user name for hosts that name none. Empty as long as nobody has said it.
    pub username: String,
    /// The home folder the files belong to, and who they belong to. Empty when unknown.
    pub home: String,
    pub local_user: String,
    /// The configuration of the system, which ssh reads after each of the user's.
    pub system: Vec<SshConfigFile>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SshConfigError {
    /// More text or more hosts than any real configuration has.
    TooLarge,
}

/// Everything there is to show before an import.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigPreview {
    /// Goes back with the choices. The import is refused if this list would look different by then,
    /// or if any saved host has been added, removed or led elsewhere.
    pub revision: String,
    pub groups: Vec<SshConfigGroup>,
    /// Hosts that only serve code repositories. Left out of the groups, but they can be chosen.
    pub code_hosts: Vec<SshConfigRow>,
    /// Hosts the configuration gives no user name. They log in with the one that was asked for,
    /// and cannot be imported before that.
    pub without_username: Vec<String>,
    /// Private key files that have to be chosen here after the import.
    pub keys: Vec<SshConfigKey>,
    /// Settings of the hosts to import that have no effect here.
    pub unused: Vec<String>,
    /// How many times `Include` names a file that was not given, or that is included too deep.
    pub missing_includes: u32,
    pub skipped: Vec<SshConfigSkipped>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigGroup {
    /// From the name of the file. Empty if the main file has none.
    pub name: String,
    pub rows: Vec<SshConfigRow>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigRow {
    /// Names the row in a choice.
    pub id: u32,
    pub name: String,
    pub aliases: Vec<String>,
    pub address: String,
    pub port: i32,
    /// Empty if the configuration names none and nobody has said it yet.
    pub username: String,
    /// The hosts on the way, the first one first. Instead, a saved one that is used but is not
    /// where the file has it: its network and address.
    pub via: Vec<String>,
    pub status: SshConfigStatus,
    /// Whether it is chosen at first.
    pub checked: bool,
    /// What choosing it can do, the usual one first. Empty if it cannot be chosen.
    pub actions: Vec<SshConfigAction>,
    /// The row of its jump host, if that is imported along with it whether chosen or not.
    pub brings: Option<u32>,
    /// The row of its jump host, if that has to be chosen first: a saved host has the same name,
    /// and only the user knows whether it is the same one.
    pub waits_for: Option<u32>,
    /// The saved host that the status speaks of.
    pub saved_name: String,
    /// What differs from the saved host.
    pub changes: Vec<SshConfigChange>,
    pub problem: Option<SshConfigProblem>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SshConfigStatus {
    New,
    /// Known by its name, and nothing has changed.
    Imported,
    /// Another name, or not imported, but it leads to the same place.
    SameAsSaved,
    /// Imported before, and the configuration has changed since.
    Changed,
    /// The same, but the saved host was changed as well.
    ChangedBoth,
    /// A saved host happens to have this name and leads somewhere else.
    SameName,
    NeedsUsername,
    /// It cannot be imported. The problem tells why.
    Unsupported,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SshConfigAction {
    Add,
    Update,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigChange {
    pub field: SshConfigField,
    /// Empty stands for a direct connection, a question mark for one whose jump host is missing.
    pub from: String,
    pub to: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SshConfigField {
    Address,
    Port,
    Username,
    Route,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigProblem {
    /// The jump host that has the problem. Empty if it is the host itself.
    pub jump: String,
    pub reason: SshConfigReason,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SshConfigReason {
    /// It uses a setting that cannot be carried out here.
    Setting { name: String },
    /// The line that sets this cannot be read, or its value cannot be used.
    Line {
        name: String,
        file: String,
        line: u32,
    },
    /// It needs this many jump hosts, and one is all that is possible.
    JumpChain { count: u32 },
    /// The jump hosts lead back to where they started.
    JumpLoop,
    /// The configuration itself refuses the connection, with these words.
    Refused { message: String },
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigKey {
    pub path: String,
    /// The last part of the path, or all of it if that would be the same for two.
    pub name: String,
    /// The rows that need it once they are imported.
    pub rows: Vec<u32>,
}

/// Lines that were passed over because they make no sense.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigSkipped {
    pub file: String,
    pub lines: Vec<u32>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigImport {
    pub files: Vec<SshConfigFile>,
    /// As in the preview.
    pub username: String,
    pub revision: String,
    pub choices: Vec<SshConfigChoice>,
    pub now: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigChoice {
    pub row: u32,
    pub action: SshConfigAction,
}

/// The saved hosts an import has touched, by ID.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SshConfigImported {
    /// Includes the jump hosts that came along.
    pub added: Vec<String>,
    pub updated: Vec<String>,
    /// The private keys they still need, one for each file.
    pub keys: Vec<SshConfigKeyUse>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SshConfigKeyUse {
    pub path: String,
    /// As in the preview.
    pub name: String,
    /// The saved hosts that use it: their IDs, and as many names.
    pub hosts: Vec<String>,
    pub names: Vec<String>,
}
