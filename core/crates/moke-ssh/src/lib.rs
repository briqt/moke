// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! SSH client core built on `russh`.
//!
//! The crate owns the async runtime, the transport and the protocol state; callers only see
//! the types defined here, so `russh` / `russh-sftp` types never cross the crate boundary and
//! upstream API changes stay contained in this crate.

mod auth;
mod channel;
mod dial;
pub mod error;
mod exec;
pub mod hooks;
pub mod hostkey;
pub mod keys;
pub mod runtime;
pub mod session;
mod sftp;

pub use channel::{ByteStream, ChannelRead, Pty, ShellChannel};
pub use error::{IoKind, SshError, TailscaleAuthKind};
pub use exec::{ExecChannel, ExecOutcome};
pub use hooks::{DialTicket, Hop, SshHooks};
pub use hostkey::{HostKeyInfo, HostKeyVerdict};
pub use session::{ConnectOptions, Credential, SshConnect, SshSession, Target};

pub use sftp::save;
pub use sftp::transfer::UploadCheckpoint;
pub use sftp::{SftpAttrs, SftpClient, SftpEntry, SftpFile};

/// Version of this crate, for diagnostics.
pub fn version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
