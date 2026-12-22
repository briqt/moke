// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Server host key identity and the trust decision hook.
//!
//! The fingerprint is SHA-256 over the SSH wire encoding of the public key; for a host
//! certificate it is taken from the certified public key, matching the fingerprints the app
//! already stores.

use russh::keys::ssh_key::Fingerprint;
use russh::keys::ssh_key::public::{EcdsaPublicKey, KeyData};
use russh::keys::ssh_key::sha2::{Digest, Sha256};
use russh::keys::{HashAlg, PublicKey, PublicKeyOrCertificate};
use russh::{cipher, kex, mac};

use crate::{error::SshError, hooks::Hop};

/// Retain the existing preference for larger ECDSA curves on hosts with several keys.
/// Certificate trust is pinned to the enclosed host key as for an ordinary key.
pub(crate) fn preferred() -> russh::Preferred {
    use russh::keys::ssh_key::{Algorithm, EcdsaCurve};
    let mut preferred = russh::Preferred::default();
    preferred.key.to_mut().sort_by_key(|a| match a {
        Algorithm::Ed25519 => 0,
        Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP521,
        } => 1,
        Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP384,
        } => 2,
        Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP256,
        } => 3,
        _ => 4,
    });
    preferred.host_key_certificates = preferred.key.clone();

    // Keep every default ahead of the compatibility choices. Negotiate once,
    // without retrying a failed handshake with different algorithms.
    preferred
        .kex
        .to_mut()
        .extend([kex::DH_G1_SHA1, kex::DH_G14_SHA1]);
    preferred.cipher.to_mut().extend([
        cipher::AES_128_CBC,
        cipher::AES_192_CBC,
        cipher::AES_256_CBC,
        cipher::AES_128_GCM,
        cipher::TRIPLE_DES_CBC,
    ]);
    preferred
        .mac
        .to_mut()
        .extend([mac::HMAC_SHA1, mac::HMAC_SHA1_ETM]);
    preferred
}

/// What the host is asked to trust.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostKeyInfo {
    /// SSH algorithm name of the public key, such as `ssh-ed25519`.
    pub key_type: String,
    /// SHA-256 of the public key's SSH wire encoding.
    pub sha256: [u8; 32],
    /// Legacy SHA-256 of the same key encoded as X.509 SubjectPublicKeyInfo.
    pub legacy_spki_sha256: Option<String>,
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
            legacy_spki_sha256: spki(key)
                .map(|der| Fingerprint::Sha256(Sha256::digest(der).into()).to_string()),
        }
    }

    /// The fingerprint in OpenSSH display form, `SHA256:<base64 without padding>`.
    pub fn fingerprint(&self) -> String {
        Fingerprint::Sha256(self.sha256).to_string()
    }
}

/// The fingerprint each hop of a connection was verified with.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct HostKeys {
    pub target: String,
    pub jump: Option<String>,
}
impl HostKeys {
    /// Whether `hop` showed `fingerprint`. An unknown key matches nothing.
    pub fn shown_by(&self, hop: Hop, fingerprint: &str) -> bool {
        let known = match hop {
            Hop::Target => Some(self.target.as_str()),
            Hop::Jump => self.jump.as_deref(),
        };
        !fingerprint.is_empty() && known == Some(fingerprint)
    }
    /// Whether the key of every hop is known, `jump` saying whether there are
    /// two.
    pub fn complete(&self, jump: bool) -> bool {
        !self.target.is_empty()
            && match &self.jump {
                Some(key) => jump && !key.is_empty(),
                None => !jump,
            }
    }
    /// Whether both lead to the same servers over the same hops.
    pub fn same_servers(&self, other: &Self) -> bool {
        self.shown_by(Hop::Target, &other.target)
            && match &other.jump {
                Some(key) => self.shown_by(Hop::Jump, key),
                None => self.jump.is_none(),
            }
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

// Only encode public values already decoded by the SSH parser. DER lengths are
// definite and minimal, and a positive INTEGER sometimes needs a leading zero.
fn der(tag: u8, value: &[u8]) -> Vec<u8> {
    let mut out = vec![tag];
    if value.len() < 128 {
        out.push(value.len() as u8);
    } else {
        let len = value.len().to_be_bytes();
        let n = value.len().leading_zeros() as usize / 8;
        out.push(0x80 | (len.len() - n) as u8);
        out.extend_from_slice(&len[n..]);
    }
    out.extend_from_slice(value);
    out
}

fn integer(bytes: &[u8]) -> Vec<u8> {
    if bytes.is_empty() || bytes[0] >= 128 {
        der(2, &[&[0][..], bytes].concat())
    } else {
        der(2, bytes)
    }
}

fn spki(key: &KeyData) -> Option<Vec<u8>> {
    let (algorithm, bits) = match key {
        KeyData::Ed25519(k) => (vec![6, 3, 43, 101, 112], k.0.to_vec()),
        KeyData::Rsa(k) => (
            // rsaEncryption with NULL parameters.
            vec![6, 9, 42, 134, 72, 134, 247, 13, 1, 1, 1, 5, 0],
            der(
                0x30,
                &[integer(k.n().as_bytes()), integer(k.e().as_bytes())].concat(),
            ),
        ),
        KeyData::Ecdsa(k) => {
            let curve: &[u8] = match k {
                EcdsaPublicKey::NistP256(_) => &[42, 134, 72, 206, 61, 3, 1, 7],
                EcdsaPublicKey::NistP384(_) => &[43, 129, 4, 0, 34],
                EcdsaPublicKey::NistP521(_) => &[43, 129, 4, 0, 35],
            };
            let mut alg = vec![6, 7, 42, 134, 72, 206, 61, 2, 1]; // id-ecPublicKey
            alg.extend(der(6, curve));
            (alg, k.as_sec1_bytes().to_vec())
        }
        KeyData::Dsa(k) => {
            let mut alg = vec![6, 7, 42, 134, 72, 206, 56, 4, 1];
            let params = [k.p(), k.q(), k.g()].map(|v| integer(v.as_bytes()));
            alg.extend(der(0x30, &params.concat()));
            (alg, integer(k.y().as_bytes()))
        }
        _ => return None,
    };
    let mut bit_string = vec![0]; // no unused bits
    bit_string.extend(bits);
    Some(der(
        0x30,
        &[der(0x30, &algorithm), der(3, &bit_string)].concat(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compatibility_algorithms_follow_all_defaults() {
        let base = russh::Preferred::default();
        let prefs = preferred();
        assert_eq!(
            prefs.kex.strip_prefix(base.kex.as_ref()),
            Some([kex::DH_G1_SHA1, kex::DH_G14_SHA1].as_slice())
        );
        assert_eq!(
            prefs.cipher.strip_prefix(base.cipher.as_ref()),
            Some(
                [
                    cipher::AES_128_CBC,
                    cipher::AES_192_CBC,
                    cipher::AES_256_CBC,
                    cipher::AES_128_GCM,
                    cipher::TRIPLE_DES_CBC,
                ]
                .as_slice()
            )
        );
        assert_eq!(
            prefs.mac.strip_prefix(base.mac.as_ref()),
            Some([mac::HMAC_SHA1, mac::HMAC_SHA1_ETM].as_slice())
        );
    }

    // Throwaway keys; fingerprints as printed by `ssh-keygen -lf`.
    const ED25519: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMy1lo7CjNSoWnX+sMU5VckXR4LhG8/uQg2h23X+hNvx";
    const ECDSA: &str = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBCrghKKV74Cy1DyIOKdx8tszWj9ragK2yxI2ZszfvzpnKbyML0+VZTQTjr+fZjYk2a8Xg4JjMMkNaKFXsiBzKEo= comment";

    #[test]
    fn legacy_hashes_match_independently_encoded_spki() {
        const RSA: &str = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQCxsqEnXn3xG2RdMYuXz9qL7Qb8qZwhwbZ/Sj5vR3DnsjHNG9nFWtPtGMzIEq3uNQpUIQ9YC5FoGmo6bQ2f8vX6aMScfGaioEIVqBVQ0H6nnUjnrvYaEV/EA/utgBaC7NHQfydoHTmDkNT5elov3/HeK3jZIMOd9IQsgznu+GDySSrQ8Ljo8PFwjrGyBachBo5ycT9nE35IUYlFRxX4OnBIHneTNHP1M8NpnIgJPUC6WYYJ4cfRh/kGILNtjudJzetHimSPDHSRbPu5jVIZKBhTbGs6fk5opdgvRvBGcKo/NKSDFyf+BHsFTFYcegucnJqkVmJi1bKRW+hi+fIIA7nV";
        for (key, fingerprint) in [
            (
                ED25519,
                "SHA256:yPd6snA/4oqHHbsNW9n/FV4wIQx7B5GlibwFR+eS43o",
            ),
            (ECDSA, "SHA256:KyE8Z4h2o1D9iBAZLO0QZQHfacNtyUyoXK6tNH1FwS8"),
            (RSA, "SHA256:i2sIY+lsNSUz5SXCL6uNeJ3ob+omXKRyltW0AOl5NxQ"),
        ] {
            let info = HostKeyInfo::from_openssh(key).unwrap();
            assert_eq!(info.legacy_spki_sha256.as_deref(), Some(fingerprint));
        }
    }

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
    fn reissued_host_certificates_keep_the_enclosed_key_identity() {
        use ssh_key::certificate::{Builder, CertType};
        use ssh_key::private::Ed25519Keypair;

        let key = PublicKey::from_openssh(ED25519).unwrap();
        let expected = HostKeyInfo::from_openssh(ED25519).unwrap();
        for seed in [1, 2] {
            let ca = ssh_key::PrivateKey::from(Ed25519Keypair::from_seed(&[seed; 32]));
            let mut builder =
                Builder::new([seed; 16], key.key_data().clone(), 0, u64::MAX).unwrap();
            builder.cert_type(CertType::Host).unwrap();
            builder.all_principals_valid().unwrap();
            let cert = builder.sign(&ca).unwrap();
            let presented = PublicKeyOrCertificate::Certificate(cert);
            assert_eq!(HostKeyInfo::from_server_key(&presented), expected);
        }
    }

    #[test]
    fn rejects_malformed_lines() {
        assert!(matches!(
            HostKeyInfo::from_openssh("ssh-ed25519 not-base64"),
            Err(SshError::Protocol { .. })
        ));
    }
}
