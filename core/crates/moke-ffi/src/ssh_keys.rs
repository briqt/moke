// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_ssh::keys;

#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum SshKeyError {
    Empty,
    PassphraseRequired,
    WrongPassphrase,
    Invalid,
}

impl From<keys::KeyError> for SshKeyError {
    fn from(e: keys::KeyError) -> Self {
        match e {
            keys::KeyError::Empty => Self::Empty,
            keys::KeyError::PassphraseRequired => Self::PassphraseRequired,
            keys::KeyError::WrongPassphrase => Self::WrongPassphrase,
            keys::KeyError::Invalid => Self::Invalid,
        }
    }
}

#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct SshKeyInfo {
    pub private_key_pem: String,
    pub public_key: String,
    pub fingerprint: String,
    pub algorithm_label: String,
    pub comment: String,
}

impl From<keys::KeyInfo> for SshKeyInfo {
    fn from(k: keys::KeyInfo) -> Self {
        Self {
            private_key_pem: k.private_key_pem,
            public_key: k.public_key,
            fingerprint: k.fingerprint,
            algorithm_label: k.algorithm_label,
            comment: k.comment,
        }
    }
}

#[derive(uniffi::Enum, Debug, Clone, PartialEq, Eq)]
pub enum SshKeyInspection {
    Valid { key: SshKeyInfo },
    Rejected { error: SshKeyError },
}

#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum SshKeyAlgorithm {
    Ed25519,
    Rsa4096,
}

/// The key decrypted for a loader that only reads plain keys.
#[derive(uniffi::Enum, Debug, Clone, PartialEq, Eq)]
pub enum SshKeyPlain {
    Pem { utf8: Vec<u8> },
    Rejected { error: SshKeyError },
}

/// Validates a private key and describes it; see the `keys` module for accepted formats.
#[uniffi::export]
pub fn ssh_key_inspect(
    pem: String,
    passphrase: String,
    comment_override: Option<String>,
) -> SshKeyInspection {
    match keys::inspect(&pem, &passphrase, comment_override.as_deref()) {
        Ok(key) => SshKeyInspection::Valid { key: key.into() },
        Err(e) => SshKeyInspection::Rejected { error: e.into() },
    }
}

/// Generates an `openssh-key-v1` key pair; `None` only if randomness or verification fails.
#[uniffi::export]
pub fn ssh_key_generate(
    algorithm: SshKeyAlgorithm,
    passphrase: String,
    comment: String,
) -> Option<SshKeyInfo> {
    let algorithm = match algorithm {
        SshKeyAlgorithm::Ed25519 => keys::KeyAlgorithm::Ed25519,
        SshKeyAlgorithm::Rsa4096 => keys::KeyAlgorithm::Rsa4096,
    };
    keys::generate(algorithm, &passphrase, &comment)
        .ok()
        .map(Into::into)
}

#[uniffi::export]
pub fn ssh_key_is_encrypted(pem: String) -> bool {
    keys::is_encrypted(&pem)
}

#[uniffi::export]
pub fn ssh_key_kind_label(pem: String) -> String {
    keys::guess_kind_label(&pem).to_owned()
}

#[uniffi::export]
pub fn ssh_key_sanitize_comment(comment: String) -> String {
    keys::sanitize_comment(&comment)
}

#[uniffi::export]
pub fn ssh_key_with_comment_if_blank(
    public_key: String,
    comment: String,
    fallback: String,
) -> String {
    keys::with_comment_if_blank(&public_key, &comment, &fallback)
}

#[uniffi::export]
pub fn ssh_key_unencrypted_pem(pem: String, passphrase: String) -> SshKeyPlain {
    match keys::to_unencrypted_pem(&pem, &passphrase) {
        Ok(text) => SshKeyPlain::Pem {
            utf8: text.as_bytes().to_vec(),
        },
        Err(e) => SshKeyPlain::Rejected { error: e.into() },
    }
}
