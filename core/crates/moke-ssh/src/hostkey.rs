// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Server host key identity and the trust decision hook.
//!
//! The fingerprint is SHA-256 over the SSH wire encoding of the public key; for a host
//! certificate it is taken from the certified public key, matching the fingerprints the app
//! already stores.

use russh::keys::ssh_key::Fingerprint;
use russh::keys::ssh_key::public::KeyData;
use russh::keys::{HashAlg, PublicKey, PublicKeyOrCertificate};

use crate::error::SshError;

/// What the host is asked to trust.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostKeyInfo {
    /// SSH algorithm name of the public key, such as `ssh-ed25519`.
    pub key_type: String,
    /// SHA-256 of the public key's SSH wire encoding.
    pub sha256: [u8; 32],
}

impl HostKeyInfo {
    /// Parses an OpenSSH public key line (`<type> <base64> [comment]`).
    pub fn from_openssh(line: &str) -> Result<Self, SshError> {
        let key = PublicKey::from_openssh(line.trim())
            .map_err(|_| SshError::protocol("invalid public key"))?;
        Ok(Self::from_key_data(key.key_data()))
    }

    pub(crate) fn from_server_key(key: &PublicKeyOrCertificate) -> Self {
        match key {
            PublicKeyOrCertificate::PublicKey { key, .. } => Self::from_key_data(key.key_data()),
            PublicKeyOrCertificate::Certificate(cert) => Self::from_key_data(cert.public_key()),
        }
    }

    fn from_key_data(key: &KeyData) -> Self {
        let sha256 = key
            .fingerprint(HashAlg::Sha256)
            .sha256()
            .expect("SHA-256 fingerprint has a SHA-256 digest");
        Self {
            key_type: key.algorithm().as_str().to_owned(),
            sha256,
        }
    }

    /// The fingerprint in OpenSSH display form, `SHA256:<base64 without padding>`.
    pub fn fingerprint(&self) -> String {
        Fingerprint::Sha256(self.sha256).to_string()
    }
}

/// The host's answer about a server key.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HostKeyVerdict {
    Trust,
    Reject,
    /// A different key is recorded for this host.
    Changed,
}

/// Decides whether a server key is trusted.
///
/// Called on a blocking thread, so an implementation may wait for the user.
pub trait HostKeyVerifier: Send + Sync {
    fn verify(&self, key: &HostKeyInfo) -> HostKeyVerdict;
}

#[cfg(test)]
mod tests {
    use super::*;

    // Throwaway keys; fingerprints as printed by `ssh-keygen -lf`.
    const ED25519: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMy1lo7CjNSoWnX+sMU5VckXR4LhG8/uQg2h23X+hNvx";
    const ECDSA: &str = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBCrghKKV74Cy1DyIOKdx8tszWj9ragK2yxI2ZszfvzpnKbyML0+VZTQTjr+fZjYk2a8Xg4JjMMkNaKFXsiBzKEo= comment";

    #[test]
    fn fingerprints_match_openssh() {
        let ed = HostKeyInfo::from_openssh(ED25519).unwrap();
        assert_eq!(ed.key_type, "ssh-ed25519");
        assert_eq!(
            ed.fingerprint(),
            "SHA256:HWqcR/6Vhn9V5B+7Rzxu6Ve3kyuI82mjC82vDoarTEo"
        );

        let ec = HostKeyInfo::from_openssh(ECDSA).unwrap();
        assert_eq!(ec.key_type, "ecdsa-sha2-nistp256");
        assert_eq!(
            ec.fingerprint(),
            "SHA256:OaHRr5vGI60XuZ4sPvZiHMawflbb0HpPMC5NdNrDJdU"
        );
    }

    #[test]
    fn server_key_uses_the_same_fingerprint() {
        let key = PublicKey::from_openssh(ED25519).unwrap();
        let info = HostKeyInfo::from_server_key(&PublicKeyOrCertificate::PublicKey {
            key,
            hash_alg: None,
        });
        assert_eq!(info, HostKeyInfo::from_openssh(ED25519).unwrap());
    }

    #[test]
    fn rejects_malformed_lines() {
        assert!(matches!(
            HostKeyInfo::from_openssh("ssh-ed25519 not-base64"),
            Err(SshError::Protocol { .. })
        ));
    }
}
