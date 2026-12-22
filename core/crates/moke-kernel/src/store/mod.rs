// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Conditional commits apply to one physical store at a time.

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Version(pub u64);

#[derive(Debug, PartialEq, Eq)]
pub enum Snapshot<T> {
    Unreadable,
    Missing(Version),
    Values(Version, T),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CommitId(pub u64);

pub struct Commit<E> {
    pub id: CommitId,
    pub expected: Version,
    pub edits: E,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Outcome {
    Durable(Version),
    Unchanged,
    Conflict,
    Unreadable,
    Failed,
    Unknown,
}

/// Decide inside the transaction using fresh authorization and original values.
/// A submitted write with an unknown outcome fences all overlapping edits.
pub fn check<T>(
    current: &Snapshot<T>,
    expected: Version,
    fenced: bool,
    authorize: impl FnOnce(&Snapshot<T>) -> bool,
) -> Result<(), Outcome> {
    if fenced {
        return Err(Outcome::Unknown);
    }
    let (Snapshot::Missing(version) | Snapshot::Values(version, _)) = current else {
        return Err(Outcome::Unreadable);
    };
    if *version != expected || !authorize(current) {
        return Err(Outcome::Conflict);
    }
    Ok(())
}

mod catalog;
mod edit;
mod exec;
mod host;
mod flows;
mod login;
mod registry;
mod sync;
pub use sync::{BackupCommand,SyncCall,SyncReply,DavOp};
mod types;
pub use host::{Proof, TrustGates};
pub use registry::Storage;
pub(crate) use registry::TransferBlocks;
pub use types::*;
#[cfg(test)]
mod tests;
