// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! `openssh-key-v1` private keys.

use ssh_key::private::KeypairData;
use ssh_key::{Cipher, PrivateKey};
use zeroize::Zeroizing;

use super::text::{sanitize_comment, strip_whitespace};
use super::wire::Reader;
use super::{Fail, Loaded, decode_base64};

pub(crate) const BEGIN: &str = "-----BEGIN OPENSSH PRIVATE KEY-----";
const END: &str = "-----END OPENSSH PRIVATE KEY-----";
const MAGIC: &[u8] = b"openssh-key-v1\0";
const SALT_BYTES: std::ops::RangeInclusive<usize> = 8..=64;
const BCRYPT_ROUNDS: std::ops::RangeInclusive<u32> = 1..=1024;

/// Binary body between the first `BEGIN` marker and the `END` marker after it.
fn body_bytes(pem: &str) -> Option<Zeroizing<Vec<u8>>> {
    let start = pem.find(BEGIN)? + BEGIN.len();
    let end = start + pem[start..].find(END)?;
    let b64 = strip_whitespace(&pem[start..end]);
    if b64.is_empty() {
        return None;
    }
    decode_base64(&b64).map(Zeroizing::new)
}

/// The cipher name in the key header, if the text holds an `openssh-key-v1` body.
pub(crate) fn cipher_name(pem: &str) -> Option<String> {
    let bytes = body_bytes(pem)?;
    let mut r = Reader::new(&bytes);
    if r.raw(MAGIC.len())? != MAGIC {
        return None;
    }
    Some(String::from_utf8_lossy(r.bytes()?).into_owned())
}

/// `none` needs no KDF; otherwise only bcrypt with a sane salt and round count.
fn kdf_ok(bytes: &[u8]) -> bool {
    let check = || -> Option<bool> {
        let mut r = Reader::new(bytes);
        if r.raw(MAGIC.len())? != MAGIC {
            return Some(false);
        }
        let cipher = r.bytes()?;
        let kdf = r.bytes()?;
        let options = r.bytes()?;
        if cipher == b"none" {
            return Some(kdf == b"none" && options.is_empty());
        }
        if kdf != b"bcrypt" {
            return Some(false);
        }
        let mut o = Reader::new(options);
        let salt = o.bytes()?;
        let rounds = o.u32()?;
        Some(
            o.remaining() == 0
                && SALT_BYTES.contains(&salt.len())
                && BCRYPT_ROUNDS.contains(&rounds),
        )
    };
    check().unwrap_or(false)
}

/// KDF bounds of the first `BEGIN OPENSSH PRIVATE KEY` block anywhere in the text.
pub(crate) fn has_safe_kdf_anywhere(pem: &str) -> bool {
    body_bytes(pem).is_some_and(|b| kdf_ok(&b))
}

/// KDF bounds of the block [`load`] reads; text it cannot read passes, as loading fails anyway.
pub(crate) fn has_safe_kdf(pem: &str) -> bool {
    extract(pem).is_none_or(|b| kdf_ok(&b))
}

/// The cipher name of the block [`load`] reads.
pub(crate) fn loaded_cipher_name(pem: &str) -> Option<String> {
    let bytes = extract(pem)?;
    let mut r = Reader::new(&bytes);
    if r.raw(MAGIC.len())? != MAGIC {
        return None;
    }
    Some(String::from_utf8_lossy(r.bytes()?).into_owned())
}

/// The body from the first `-----BEGIN` line, which must name an OpenSSH key, to the next
/// `-----END` line.
fn extract(pem: &str) -> Option<Zeroizing<Vec<u8>>> {
    let mut lines = pem.split('\n');
    let begin = lines.by_ref().find(|l| l.starts_with("-----BEGIN"))?;
    if !begin.ends_with("OPENSSH PRIVATE KEY-----") {
        return None;
    }
    let mut body = Zeroizing::new(String::new());
    for line in lines {
        if line.starts_with("-----END") {
            if !line.ends_with("OPENSSH PRIVATE KEY-----") {
                return None;
            }
            return decode_base64(&strip_whitespace(&body)).map(Zeroizing::new);
        }
        body.push_str(line);
    }
    None
}

fn fail(error: &ssh_key::Error) -> Fail {
    match error {
        ssh_key::Error::Crypto => Fail::Decrypt,
        _ => Fail::Invalid,
    }
}

pub(crate) fn load(pem: &str, passphrase: &str) -> Result<Loaded, Fail> {
    let raw = extract(pem).ok_or(Fail::Invalid)?;
    // Bounds are checked again on exactly the bytes that get decrypted.
    if !kdf_ok(&raw) {
        return Err(Fail::Invalid);
    }
    let key = PrivateKey::from_bytes(&raw).map_err(|e| fail(&e))?;
    let cipher = key.cipher();
    let key = if key.is_encrypted() {
        key.decrypt(passphrase.as_bytes()).map_err(|e| fail(&e))?
    } else {
        key
    };
    match key.key_data() {
        KeypairData::Ed25519(_)
        | KeypairData::Rsa(_)
        | KeypairData::Ecdsa(_)
        | KeypairData::SkEd25519(_)
        | KeypairData::SkEcdsaSha2NistP256(_) => {}
        // DSA is accepted from PEM, PKCS #8 and PPK only.
        _ => return Err(Fail::Invalid),
    }
    // The embedded comment is shown for unencrypted keys and the AES CTR / CBC ciphers.
    let comment = match cipher {
        Cipher::None
        | Cipher::Aes128Ctr
        | Cipher::Aes192Ctr
        | Cipher::Aes256Ctr
        | Cipher::Aes128Cbc
        | Cipher::Aes192Cbc
        | Cipher::Aes256Cbc => sanitize_comment(&String::from_utf8_lossy(key.comment().as_bytes())),
        _ => String::new(),
    };
    Ok(Loaded {
        keypair: key.key_data().clone(),
        comment,
    })
}
