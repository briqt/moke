// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Trust-on-first-use rules for SSH host keys. Storage, prompts and locking stay with the host;
//! these functions only decide, so every platform applies the same order and commit condition.

/// What a stored fingerprint means for the key the server just presented.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum HostKeyDecision {
    /// Nothing stored for this target: ask (or auto-trust), then commit against an empty record.
    FirstUse,
    /// The stored fingerprint matches.
    Trust,
    /// The stored value is the legacy digest of this same server key: replace it silently.
    MigrateLegacy,
    /// A different key is stored: refuse the connection and offer to clear the saved one.
    Changed { saved: String },
}

/// Decide in a fixed order. The empty record is checked first so two absent values can never
/// look like a matching legacy digest.
pub fn host_key_decision(
    stored: Option<&str>,
    fingerprint: &str,
    legacy_fingerprint: Option<&str>,
) -> HostKeyDecision {
    match stored {
        None => HostKeyDecision::FirstUse,
        Some(saved) if saved == fingerprint => HostKeyDecision::Trust,
        Some(saved) if legacy_fingerprint == Some(saved) => HostKeyDecision::MigrateLegacy,
        Some(saved) => HostKeyDecision::Changed {
            saved: saved.to_owned(),
        },
    }
}

/// Outcome of a compare-and-set on one fingerprint record.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum FingerprintCommit {
    /// The record still holds the expected value: write `next`.
    Write,
    /// The record already holds `next`; nothing to write.
    AlreadyDone,
    /// The record changed since it was read; do not write.
    Conflict { current: Option<String> },
}

/// Compare-and-set rule shared by handshakes, clearing and restore. `None` means no record.
pub fn fingerprint_commit(
    current: Option<&str>,
    expected: Option<&str>,
    next: Option<&str>,
) -> FingerprintCommit {
    if current == next {
        FingerprintCommit::AlreadyDone
    } else if current == expected {
        FingerprintCommit::Write
    } else {
        FingerprintCommit::Conflict {
            current: current.map(str::to_owned),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const FP: &str = "SHA256:new";
    const LEGACY: &str = "SHA256:legacy";

    #[test]
    fn empty_record_is_first_use_even_without_a_legacy_digest() {
        assert_eq!(host_key_decision(None, FP, None), HostKeyDecision::FirstUse);
        assert_eq!(
            host_key_decision(None, FP, Some(LEGACY)),
            HostKeyDecision::FirstUse
        );
    }

    #[test]
    fn stored_values_decide_trust_migration_or_change() {
        assert_eq!(
            host_key_decision(Some(FP), FP, None),
            HostKeyDecision::Trust
        );
        assert_eq!(
            host_key_decision(Some(FP), FP, Some(FP)),
            HostKeyDecision::Trust
        );
        assert_eq!(
            host_key_decision(Some(LEGACY), FP, Some(LEGACY)),
            HostKeyDecision::MigrateLegacy
        );
        assert_eq!(
            host_key_decision(Some(LEGACY), FP, None),
            HostKeyDecision::Changed {
                saved: LEGACY.into()
            }
        );
        assert_eq!(
            host_key_decision(Some("SHA256:old"), FP, Some(LEGACY)),
            HostKeyDecision::Changed {
                saved: "SHA256:old".into()
            }
        );
    }

    #[test]
    fn commit_writes_only_over_the_expected_value() {
        use FingerprintCommit::*;
        assert_eq!(fingerprint_commit(None, None, Some(FP)), Write);
        assert_eq!(fingerprint_commit(Some(FP), None, Some(FP)), AlreadyDone);
        assert_eq!(
            fingerprint_commit(Some("SHA256:a"), None, Some(FP)),
            Conflict {
                current: Some("SHA256:a".into())
            }
        );
        assert_eq!(
            fingerprint_commit(Some(LEGACY), Some(LEGACY), Some(FP)),
            Write
        );
        assert_eq!(
            fingerprint_commit(Some("SHA256:old"), Some("SHA256:old"), None),
            Write
        );
        assert_eq!(
            fingerprint_commit(None, Some("SHA256:old"), None),
            AlreadyDone
        );
        assert_eq!(
            fingerprint_commit(Some("SHA256:b"), Some("SHA256:old"), None),
            Conflict {
                current: Some("SHA256:b".into())
            }
        );
        assert_eq!(
            fingerprint_commit(None, Some("SHA256:old"), Some(FP)),
            Conflict { current: None }
        );
    }
}
