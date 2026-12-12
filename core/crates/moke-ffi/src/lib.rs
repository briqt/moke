// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Unified UniFFI export surface (`libmoke_core`) aggregating pure-Rust domain crates.

mod attachment;
mod lists;
mod pty;
mod restore;
mod route;
mod tmux_probe;
mod sync;
mod telnet;
mod text;

pub use attachment::*;
pub use lists::*;
pub use pty::*;
pub use restore::*;
pub use route::*;
pub use tmux_probe::*;
pub use sync::*;
pub use telnet::*;
pub use text::*;

uniffi::setup_scaffolding!("moke_core");
