// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Unified UniFFI export surface (`libmoke_core`) aggregating pure-Rust domain crates.

mod attachment;
mod extra_keys;
mod files;
mod glyph;
mod host_form;
mod host_trust;
mod kernel;
mod lists;
mod network;
mod preview;
mod restore;
mod route;
mod runtime;
mod session_title;
mod sftp;
mod ssh;
mod ssh_config;
mod ssh_keys;
mod store;
mod sync;
mod telnet;
mod text;
mod tmux_identity;
mod tmux_machine;
mod tmux_plan;
mod tmux_probe;
mod tmux_runtime;
mod tmux_wire;
mod transfer_plan;
mod transfers;

pub use attachment::*;
pub use extra_keys::*;
pub use files::*;
pub use glyph::*;
pub use host_form::*;
pub use host_trust::*;
pub use kernel::*;
pub use lists::*;
pub use network::*;
pub use preview::*;
pub use restore::*;
pub use route::*;
pub use session_title::*;
pub use sftp::*;
pub use ssh::*;
pub use ssh_config::*;
pub use ssh_keys::*;
pub use store::*;
pub use sync::*;
pub use telnet::*;
pub use text::*;
pub use tmux_identity::*;
pub use tmux_machine::*;
pub use tmux_plan::*;
pub use tmux_probe::*;
pub use tmux_runtime::*;
pub use tmux_wire::*;
pub use transfer_plan::*;

uniffi::setup_scaffolding!("moke_core");

#[cfg(feature = "vt")]
mod forward;
#[cfg(feature = "vt")]
mod local;
#[cfg(feature = "vt")]
mod mosh;
#[cfg(feature = "vt")]
mod vt;

#[cfg(all(test, feature = "vt"))]
#[uniffi::export]
pub fn vt_link_probe() -> bool {
    moke_vt::link_probe()
}
