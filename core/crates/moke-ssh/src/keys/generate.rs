// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Local key generation in `openssh-key-v1` format.

use std::fmt;

use aws_lc_rs::encoding::AsDer;
use aws_lc_rs::rsa::{KeyPair, KeySize};
use ssh_key::private::{Ed25519Keypair, KeypairData, RsaKeypair, RsaPrivateKey};
use ssh_key::public::RsaPublicKey;
use ssh_key::{Cipher, Kdf, LineEnding, Mpint, PrivateKey};
use zeroize::Zeroizing;

use super::der::{Der, oid};
use super::{KeyAlgorithm, KeyInfo, inspect, sanitize_comment};

/// bcrypt-pbkdf rounds for passphrase-protected keys.
const BCRYPT_ROUNDS: u32 = 16;
const SALT_BYTES: usize = 16;

/// Key generation failed (no randomness, or the result did not verify).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GenerateError;

impl fmt::Display for GenerateError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("key generation failed")
    }
}

impl std::error::Error for GenerateError {}

fn random(buf: &mut [u8]) -> Result<(), GenerateError> {
    aws_lc_rs::rand::fill(buf).map_err(|_| GenerateError)
}

fn ed25519() -> Result<KeypairData, GenerateError> {
    let mut seed = Zeroizing::new([0u8; 32]);
    random(seed.as_mut())?;
    Ok(KeypairData::Ed25519(Ed25519Keypair::from_seed(&seed)))
}

fn rsa_4096() -> Result<KeypairData, GenerateError> {
    let pair = KeyPair::generate(KeySize::Rsa4096).map_err(|_| GenerateError)?;
    let pkcs8 = pair.as_der().map_err(|_| GenerateError)?;
    let pkcs8 = Zeroizing::new(pkcs8.as_ref().to_vec());
    let rsa = || -> Option<KeypairData> {
        let mut info = Der::new(&pkcs8).sequence()?;
        info.small_uint()?;
        let (algorithm, _) = info.algorithm()?;
        if algorithm != oid::RSA {
            return None;
        }
        let mut s = Der::new(info.octets()?).sequence()?;
        s.small_uint()?;
        let n = Mpint::from_bytes(s.uint()?).ok()?;
        let e = Mpint::from_bytes(s.uint()?).ok()?;
        let d = Mpint::from_bytes(s.uint()?).ok()?;
        let p = Mpint::from_bytes(s.uint()?).ok()?;
        let q = Mpint::from_bytes(s.uint()?).ok()?;
        s.uint()?;
        s.uint()?;
        let qinv = Mpint::from_bytes(s.uint()?).ok()?;
        let public = RsaPublicKey::new(e, n).ok()?;
        let private = RsaPrivateKey::new(d, qinv, p, q).ok()?;
        Some(KeypairData::Rsa(RsaKeypair::new(public, private).ok()?))
    };
    rsa().ok_or(GenerateError)
}

/// Generates a key pair. With a passphrase the private key is encrypted with `aes256-ctr`
/// and bcrypt-pbkdf (16 rounds). The comment is cleaned before use.
pub fn generate(
    algorithm: KeyAlgorithm,
    passphrase: &str,
    comment: &str,
) -> Result<KeyInfo, GenerateError> {
    let comment = sanitize_comment(comment);
    let keypair = match algorithm {
        KeyAlgorithm::Ed25519 => ed25519()?,
        KeyAlgorithm::Rsa4096 => rsa_4096()?,
    };
    let key = PrivateKey::new(keypair, comment.as_str()).map_err(|_| GenerateError)?;
    let key = if passphrase.is_empty() {
        key
    } else {
        let mut salt = vec![0u8; SALT_BYTES];
        random(&mut salt)?;
        let mut checkint = [0u8; 4];
        random(&mut checkint)?;
        let kdf = Kdf::Bcrypt {
            salt,
            rounds: BCRYPT_ROUNDS,
        };
        key.encrypt_with(
            Cipher::Aes256Ctr,
            kdf,
            u32::from_ne_bytes(checkint),
            passphrase,
        )
        .map_err(|_| GenerateError)?
    };
    let pem = key.to_openssh(LineEnding::LF).map_err(|_| GenerateError)?;
    inspect(&pem, passphrase, Some(&comment)).map_err(|_| GenerateError)
}
