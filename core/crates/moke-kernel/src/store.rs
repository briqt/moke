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

/// Implementations serialize edits, preserve unrelated keys and only return
/// Durable after persistence. A cancelled observer cannot revoke a submitted edit.
pub trait Store {
    type Key;
    type Values;
    type Edits;
    fn read_batch(&self, keys: &[Self::Key]) -> Snapshot<Self::Values>;
    fn commit(
        &mut self,
        change: Commit<Self::Edits>,
        authorize: impl FnOnce(&Snapshot<Self::Values>) -> bool,
    ) -> Outcome;
    /// Resolve only after the old write has stopped or a version fence excludes it.
    fn resolve_unknown(&mut self, id: CommitId) -> Outcome;
}
