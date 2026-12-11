// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::fmt;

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
    let salt_arr: [u8; 16] = salt.try_into().map_err(|_| FfiSyncCryptoError::Corrupt)?;
    let nonce_arr: [u8; 12] = nonce.try_into().map_err(|_| FfiSyncCryptoError::Corrupt)?;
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
