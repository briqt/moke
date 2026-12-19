// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! File pages, transfers and attachments. Each owner opens its own SFTP
//! connections and never borrows a terminal's.
pub mod registry;

pub use registry::Registry;
