// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! In-memory record and edit rules, independent of the persistence adapter.
mod edits;
mod migrate;
pub use migrate::*;
mod records;
pub use edits::*;
pub(crate) use edits::folded;
pub use records::*;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    Unreadable,
    Missing,
    Invalid,
    Conflict,
    DuplicateName,
    TailnetLimit,
}
#[cfg(test)]
mod tests;
mod bundle;
pub use bundle::*;
