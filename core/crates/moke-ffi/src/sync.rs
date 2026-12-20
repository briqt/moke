// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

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
