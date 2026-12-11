// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Unified UniFFI export surface (`libmoke_core`) aggregating pure-Rust domain crates.

mod pty;
mod restore;
mod sync;
mod telnet;

pub use pty::*;
pub use restore::*;
pub use sync::*;
pub use telnet::*;

uniffi::setup_scaffolding!("moke_core");
