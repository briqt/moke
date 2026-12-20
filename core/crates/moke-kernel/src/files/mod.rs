// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! File pages, transfers and attachments. Each owner opens its own SFTP
//! connections and never borrows a terminal's.
pub mod attach;
#[cfg(test)]
mod fake;
pub mod fault;
pub mod local;
pub mod page;
pub mod registry;
pub mod remote;

pub use fault::{Dialed, FileError, LocalRefusal};
pub use registry::Registry;

mod checkpoint;
pub mod queue;
pub mod targets;
pub mod transfer;
