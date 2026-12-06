// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Unified UniFFI export surface (`libmoke_core`) aggregating pure-Rust domain crates.

use std::fmt;

uniffi::setup_scaffolding!("moke_core");

// ---------------- Telnet (`moke-telnet`) ----------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiTelnetCharset {
    Utf8,
    Gb18030,
}

impl From<FfiTelnetCharset> for moke_telnet::Charset {
    fn from(value: FfiTelnetCharset) -> Self {
        match value {
            FfiTelnetCharset::Utf8 => moke_telnet::Charset::Utf8,
            FfiTelnetCharset::Gb18030 => moke_telnet::Charset::Gb18030,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiTelnetBackspace {
    Del,
    CtrlH,
}

impl From<FfiTelnetBackspace> for moke_telnet::Backspace {
    fn from(value: FfiTelnetBackspace) -> Self {
        match value {
            FfiTelnetBackspace::Del => moke_telnet::Backspace::Del,
            FfiTelnetBackspace::CtrlH => moke_telnet::Backspace::CtrlH,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiTelnetInboundChunk {
    pub terminal_utf8: Vec<u8>,
    pub wire_reply: Vec<u8>,
    pub naws_requested: bool,
}

impl From<moke_telnet::InboundChunk> for FfiTelnetInboundChunk {
    fn from(chunk: moke_telnet::InboundChunk) -> Self {
        Self {
            terminal_utf8: chunk.terminal_utf8,
            wire_reply: chunk.wire_reply,
            naws_requested: chunk.naws_requested,
        }
    }
}

#[derive(uniffi::Object)]
pub struct FfiTelnetEngine {
    inner: moke_telnet::Engine,
}

#[uniffi::export]
impl FfiTelnetEngine {
    #[uniffi::constructor]
    pub fn new(
        initial_charset: FfiTelnetCharset,
        initial_backspace: FfiTelnetBackspace,
        initial_columns: i32,
        initial_rows: i32,
        terminal_type: String,
    ) -> Self {
        Self {
            inner: moke_telnet::Engine::new(
                initial_charset.into(),
                initial_backspace.into(),
                initial_columns,
                initial_rows,
                &terminal_type,
            ),
        }
    }

    pub fn build_initial_greeting(&self) -> Vec<u8> {
        self.inner.build_initial_greeting()
    }

    pub fn set_charset(&self, next: FfiTelnetCharset) {
        self.inner.set_charset(next.into());
    }

    pub fn set_backspace(&self, next: FfiTelnetBackspace) {
        self.inner.set_backspace(next.into());
    }

    pub fn encode_current_naws_if_enabled(&self) -> Vec<u8> {
        self.inner.encode_current_naws_if_enabled()
    }

    pub fn update_window_size(&self, new_columns: i32, new_rows: i32) -> Vec<u8> {
        self.inner.update_window_size(new_columns, new_rows)
    }

    pub fn process_inbound(
        &self,
        wire: Vec<u8>,
        defer_naws_to_send_queue: bool,
    ) -> FfiTelnetInboundChunk {
        self.inner
            .process_inbound(&wire, defer_naws_to_send_queue)
            .into()
    }

    pub fn encode_outbound(&self, utf8_bytes: Vec<u8>) -> Vec<u8> {
        self.inner.encode_outbound(&utf8_bytes)
    }
}

#[uniffi::export]
pub fn telnet_escape_raw_iac(data: Vec<u8>) -> Vec<u8> {
    moke_telnet::escape_raw_iac(&data)
}

// ---------------- PTY Subprocess (`moke-pty`) ----------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiPtySubprocess {
    pub master_fd: i32,
    pub pid: i32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum FfiPtyError {
    InvalidArgument { reason: String },
    OpenPty { reason: String },
    Fork { reason: String },
    WindowSize { reason: String },
    WaitPid { reason: String },
    UnsupportedPlatform,
}

impl fmt::Display for FfiPtyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidArgument { reason } => write!(f, "invalid pty argument: {reason}"),
            Self::OpenPty { reason } => write!(f, "pty setup failed: {reason}"),
            Self::Fork { reason } => write!(f, "pty fork failed: {reason}"),
            Self::WindowSize { reason } => write!(f, "pty window resize failed: {reason}"),
            Self::WaitPid { reason } => write!(f, "waitpid failed: {reason}"),
            Self::UnsupportedPlatform => write!(f, "pty subprocesses are unsupported on this OS"),
        }
    }
}

impl std::error::Error for FfiPtyError {}

impl From<moke_pty::PtyError> for FfiPtyError {
    fn from(err: moke_pty::PtyError) -> Self {
        match err {
            moke_pty::PtyError::InvalidArgument(reason) => Self::InvalidArgument { reason },
            moke_pty::PtyError::OpenPty(reason) => Self::OpenPty { reason },
            moke_pty::PtyError::Fork(reason) => Self::Fork { reason },
            moke_pty::PtyError::WindowSize(reason) => Self::WindowSize { reason },
            moke_pty::PtyError::WaitPid(reason) => Self::WaitPid { reason },
            moke_pty::PtyError::UnsupportedPlatform => Self::UnsupportedPlatform,
        }
    }
}

#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn pty_spawn_subprocess(
    cmd: String,
    cwd: String,
    args: Vec<String>,
    env_vars: Vec<String>,
    rows: i32,
    columns: i32,
    cell_width: i32,
    cell_height: i32,
) -> Result<FfiPtySubprocess, FfiPtyError> {
    let sub = moke_pty::spawn_subprocess(
        &cmd,
        &cwd,
        &args,
        &env_vars,
        rows,
        columns,
        cell_width,
        cell_height,
    )?;
    Ok(FfiPtySubprocess {
        master_fd: sub.master_fd,
        pid: sub.pid,
    })
}

#[uniffi::export]
pub fn pty_set_window_size(
    fd: i32,
    rows: i32,
    columns: i32,
    cell_width: i32,
    cell_height: i32,
) -> Result<(), FfiPtyError> {
    Ok(moke_pty::set_window_size(
        fd,
        rows,
        columns,
        cell_width,
        cell_height,
    )?)
}

#[uniffi::export]
pub fn pty_wait_for(pid: i32) -> Result<i32, FfiPtyError> {
    Ok(moke_pty::wait_for(pid)?)
}

#[uniffi::export]
pub fn pty_close_fd(fd: i32) {
    moke_pty::close_fd(fd);
}

// ---------------- Sync Crypto, Backup Names & SemVer (`moke-sync`) ----------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiKdfParams {
    pub memory_kib: i32,
    pub iterations: i32,
    pub parallelism: i32,
}

impl TryFrom<FfiKdfParams> for moke_sync::crypto::KdfParams {
    type Error = moke_sync::crypto::SyncCryptoError;

    fn try_from(v: FfiKdfParams) -> Result<Self, Self::Error> {
        let memory_kib =
            u32::try_from(v.memory_kib).map_err(|_| moke_sync::crypto::SyncCryptoError::Corrupt)?;
        let iterations =
            u32::try_from(v.iterations).map_err(|_| moke_sync::crypto::SyncCryptoError::Corrupt)?;
        let parallelism =
            u8::try_from(v.parallelism).map_err(|_| moke_sync::crypto::SyncCryptoError::Corrupt)?;
        Ok(Self {
            memory_kib,
            iterations,
            parallelism,
        })
    }
}

impl From<moke_sync::crypto::KdfParams> for FfiKdfParams {
    fn from(p: moke_sync::crypto::KdfParams) -> Self {
        Self {
            memory_kib: p.memory_kib as i32,
            iterations: p.iterations as i32,
            parallelism: i32::from(p.parallelism),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum FfiSyncCryptoError {
    NotBackup,
    NewerFormat,
    WrongPassword,
    Corrupt,
}

impl fmt::Display for FfiSyncCryptoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::NotBackup => f.write_str("NOT_BACKUP"),
            Self::NewerFormat => f.write_str("NEWER_FORMAT"),
            Self::WrongPassword => f.write_str("WRONG_PASSWORD"),
            Self::Corrupt => f.write_str("CORRUPT"),
        }
    }
}

impl std::error::Error for FfiSyncCryptoError {}

impl From<moke_sync::crypto::SyncCryptoError> for FfiSyncCryptoError {
    fn from(err: moke_sync::crypto::SyncCryptoError) -> Self {
        match err {
            moke_sync::crypto::SyncCryptoError::NotBackup => Self::NotBackup,
            moke_sync::crypto::SyncCryptoError::NewerFormat => Self::NewerFormat,
            moke_sync::crypto::SyncCryptoError::WrongPassword => Self::WrongPassword,
            moke_sync::crypto::SyncCryptoError::Corrupt => Self::Corrupt,
        }
    }
}

#[uniffi::export]
pub fn sync_encrypt(
    plain: Vec<u8>,
    password: String,
    params: FfiKdfParams,
) -> Result<Vec<u8>, FfiSyncCryptoError> {
    let kdf = moke_sync::crypto::KdfParams::try_from(params)?;
    Ok(moke_sync::crypto::encrypt(&plain, &password, kdf)?)
}

#[uniffi::export]
pub fn sync_encrypt_with_entropy(
    plain: Vec<u8>,
    password: String,
    params: FfiKdfParams,
    salt: Vec<u8>,
    nonce: Vec<u8>,
) -> Result<Vec<u8>, FfiSyncCryptoError> {
    let kdf = moke_sync::crypto::KdfParams::try_from(params)?;
    let salt_arr: [u8; 16] = salt
        .try_into()
        .map_err(|_| FfiSyncCryptoError::Corrupt)?;
    let nonce_arr: [u8; 12] = nonce
        .try_into()
        .map_err(|_| FfiSyncCryptoError::Corrupt)?;
    Ok(moke_sync::crypto::encrypt_with_entropy(
        &plain, &password, kdf, &salt_arr, &nonce_arr,
    )?)
}

#[uniffi::export]
pub fn sync_decrypt(blob: Vec<u8>, password: String) -> Result<Vec<u8>, FfiSyncCryptoError> {
    Ok(moke_sync::crypto::decrypt(&blob, &password)?)
}

#[uniffi::export]
pub fn sync_inspect(blob: Vec<u8>) -> Result<FfiKdfParams, FfiSyncCryptoError> {
    Ok(moke_sync::crypto::inspect(&blob)?.into())
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiParsedBackupName {
    pub year: i32,
    pub month: u8,
    pub day: u8,
    pub hour: u8,
    pub minute: u8,
    pub second: u8,
    pub device: String,
    pub platform: String,
    pub version: String,
}

#[uniffi::export]
pub fn backup_name_sanitize(raw: String) -> String {
    moke_sync::backup_name::sanitize_segment(&raw)
}

#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn backup_name_build(
    year: i32,
    month: u8,
    day: u8,
    hour: u8,
    minute: u8,
    second: u8,
    device: String,
    version: String,
    platform: String,
    suffix: i32,
) -> String {
    moke_sync::backup_name::build_backup_name(
        year, month, day, hour, minute, second, &device, &version, &platform, suffix,
    )
}

#[uniffi::export]
pub fn backup_name_is_backup(name: String) -> bool {
    moke_sync::backup_name::is_backup_name(&name)
}

#[uniffi::export]
pub fn backup_name_parse(name: String) -> Option<FfiParsedBackupName> {
    moke_sync::backup_name::parse_backup_name(&name).map(|p| FfiParsedBackupName {
        year: p.year,
        month: p.month,
        day: p.day,
        hour: p.hour,
        minute: p.minute,
        second: p.second,
        device: p.device,
        platform: p.platform,
        version: p.version,
    })
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiReleaseCandidate {
    pub tag: String,
    pub url: String,
    pub prerelease: bool,
    pub draft: bool,
}

#[uniffi::export]
pub fn semver_is_newer(candidate: String, current: String) -> bool {
    moke_sync::semver::is_version_newer(&candidate, &current)
}

#[uniffi::export]
pub fn semver_pick_latest(
    entries: Vec<FfiReleaseCandidate>,
    include_prerelease: bool,
) -> Option<FfiReleaseCandidate> {
    let mapped: Vec<moke_sync::semver::ReleaseCandidate> = entries
        .into_iter()
        .map(|e| moke_sync::semver::ReleaseCandidate {
            tag: e.tag,
            url: e.url,
            prerelease: e.prerelease,
            draft: e.draft,
        })
        .collect();
    moke_sync::semver::pick_latest_release(&mapped, include_prerelease).map(|r| {
        FfiReleaseCandidate {
            tag: r.tag,
            url: r.url,
            prerelease: r.prerelease,
            draft: r.draft,
        }
    })
}
