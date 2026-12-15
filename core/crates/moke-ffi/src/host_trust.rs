// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain as domain;

#[derive(uniffi::Enum, Clone, Debug, PartialEq, Eq)]
pub enum HostKeyDecision {
    FirstUse,
    Trust,
    MigrateLegacy,
    Changed { saved: String },
}

#[derive(uniffi::Enum, Clone, Debug, PartialEq, Eq)]
pub enum FingerprintCommit {
    Write,
    AlreadyDone,
    Conflict { current: Option<String> },
}

/// At most a few calls per handshake hop; never on a data path.
#[uniffi::export]
pub fn host_key_decision(
    stored: Option<String>,
    fingerprint: String,
    legacy_fingerprint: Option<String>,
) -> HostKeyDecision {
    match domain::host_key_decision(
        stored.as_deref(),
        &fingerprint,
        legacy_fingerprint.as_deref(),
    ) {
        domain::HostKeyDecision::FirstUse => HostKeyDecision::FirstUse,
        domain::HostKeyDecision::Trust => HostKeyDecision::Trust,
        domain::HostKeyDecision::MigrateLegacy => HostKeyDecision::MigrateLegacy,
        domain::HostKeyDecision::Changed { saved } => HostKeyDecision::Changed { saved },
    }
}

#[uniffi::export]
pub fn fingerprint_commit(
    current: Option<String>,
    expected: Option<String>,
    next: Option<String>,
) -> FingerprintCommit {
    match domain::fingerprint_commit(current.as_deref(), expected.as_deref(), next.as_deref()) {
        domain::FingerprintCommit::Write => FingerprintCommit::Write,
        domain::FingerprintCommit::AlreadyDone => FingerprintCommit::AlreadyDone,
        domain::FingerprintCommit::Conflict { current } => FingerprintCommit::Conflict { current },
    }
}
