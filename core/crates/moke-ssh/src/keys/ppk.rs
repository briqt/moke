// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! PuTTY `.ppk` private keys, format versions 2 and 3.

use std::collections::HashMap;

use ssh_key::encoding::{Decode, Decoder};
use ssh_key::private::{
    DsaKeypair, DsaPrivateKey, EcdsaKeypair, Ed25519Keypair, Ed25519PrivateKey, KeypairData,
    RsaKeypair, RsaPrivateKey,
};
use ssh_key::public::{EcdsaPublicKey, KeyData};
use ssh_key::{Mpint, PrivateKey};
use zeroize::Zeroizing;

use super::text::{sanitize_comment, trim};
use super::{Fail, Loaded, decode_base64, starts_with_ignore_case};

const MAGIC: &str = "PuTTY-User-Key-File-";
const ARGON2_MEMORY_KIB: std::ops::RangeInclusive<i32> = 8..=256 * 1024;
const ARGON2_PASSES: std::ops::RangeInclusive<i32> = 1..=64;
const ARGON2_PARALLELISM: std::ops::RangeInclusive<i32> = 1..=8;

/// `Name: value` lines of a `.ppk` file, names lower-cased; later lines win.
pub(crate) fn headers(pem: &str) -> Option<HashMap<String, String>> {
    if !starts_with_ignore_case(pem, MAGIC) {
        return None;
    }
    let mut out = HashMap::new();
    for line in pem.split('\n') {
        if let Some(sep) = line.find(": ").filter(|i| *i > 0) {
            out.insert(
                line[..sep].to_lowercase(),
                trim(&line[sep + 2..]).to_owned(),
            );
        }
    }
    Some(out)
}

/// Encrypted v3 files (or any file naming a KDF) must carry bounded Argon2 parameters.
pub(crate) fn has_safe_kdf(pem: &str, headers: &HashMap<String, String>) -> bool {
    let Some(encryption) = headers.get("encryption") else {
        return false;
    };
    if encryption.eq_ignore_ascii_case("none") {
        return true;
    }
    let v3 = starts_with_ignore_case(pem, "PuTTY-User-Key-File-3:");
    if !v3 && !headers.contains_key("key-derivation") {
        return true;
    }
    let int = |name: &str| headers.get(name).and_then(|v| v.parse::<i32>().ok());
    matches!(
        (int("argon2-memory"), int("argon2-passes"), int("argon2-parallelism")),
        (Some(m), Some(t), Some(p))
            if ARGON2_MEMORY_KIB.contains(&m) && ARGON2_PASSES.contains(&t) && ARGON2_PARALLELISM.contains(&p)
    )
}

struct Parsed<'a> {
    version: u32,
    values: HashMap<&'a str, &'a str>,
    public: Zeroizing<Vec<u8>>,
    private: Zeroizing<Vec<u8>>,
}

fn parse(pem: &str) -> Option<Parsed<'_>> {
    let mut lines = pem.split('\n');
    let mut version = None;
    let mut values = HashMap::new();
    let mut public = None;
    let mut private = None;
    while let Some(line) = lines.next() {
        let Some(sep) = line.find(": ").filter(|i| *i > 0) else {
            continue;
        };
        let (key, value) = (&line[..sep], &line[sep + 2..]);
        if let Some(v) = key.strip_prefix(MAGIC) {
            if version.replace(v.parse::<u32>().ok()?).is_some() {
                return None;
            }
        } else if key == "Public-Lines" || key == "Private-Lines" {
            let count: usize = value.trim_end().parse().ok()?;
            let capacity = lines.clone().take(count).map(str::len).sum();
            let mut b64 = Zeroizing::new(String::with_capacity(capacity));
            for _ in 0..count {
                b64.push_str(lines.next()?);
            }
            let bytes = decode_base64(&b64)?;
            if key == "Public-Lines" {
                public = Some(bytes);
            } else {
                private = Some(bytes);
            }
        } else {
            values.insert(key, value);
        }
    }
    matches!(version, Some(2 | 3)).then_some(())?;
    Some(Parsed {
        version: version?,
        values,
        public: public?,
        private: private?,
    })
}

impl Parsed<'_> {
    fn encrypted(&self) -> Option<bool> {
        match self.values.get("Encryption").copied()? {
            "none" => Some(false),
            "aes256-cbc" => Some(true),
            _ => None,
        }
    }

    /// Argon2 parameters as the decryptor will read them, whenever it would run Argon2.
    fn kdf_ok(&self) -> bool {
        if self.encrypted() != Some(true) {
            return true;
        }
        if self.version != 3 && !self.values.contains_key("Key-Derivation") {
            return true;
        }
        let int = |name: &str| self.values.get(name).and_then(|v| v.parse::<i32>().ok());
        matches!(
            (int("Argon2-Memory"), int("Argon2-Passes"), int("Argon2-Parallelism")),
            (Some(m), Some(t), Some(p))
                if ARGON2_MEMORY_KIB.contains(&m) && ARGON2_PASSES.contains(&t) && ARGON2_PARALLELISM.contains(&p)
        )
    }
}

/// Match the loader's case-sensitive field, even when a later header with
/// different capitalization would override it in the display header map.
pub(crate) fn loaded_encryption(pem: &str) -> Option<bool> {
    parse(pem)?.encrypted()
}

/// KDF bounds of the file as [`load`] reads it; text it cannot read passes, as loading fails anyway.
pub(crate) fn has_safe_loaded_kdf(pem: &str) -> bool {
    parse(pem).is_none_or(|parsed| parsed.kdf_ok())
}

pub(crate) fn load(pem: &str, passphrase: &str) -> Result<Loaded, Fail> {
    let parsed = parse(pem).ok_or(Fail::Invalid)?;
    // Bounds are checked again on exactly the values the decryptor will use.
    if !parsed.kdf_ok() {
        return Err(Fail::Invalid);
    }
    let keypair = if parsed.encrypted().ok_or(Fail::Invalid)? {
        decode_encrypted(pem, passphrase)?
    } else {
        decode_plain(&parsed.public, &parsed.private).ok_or(Fail::Invalid)?
    };
    let comment = headers(pem)
        .and_then(|h| h.get("comment").map(|c| sanitize_comment(c)))
        .unwrap_or_default();
    Ok(Loaded { keypair, comment })
}

/// Decrypts and authenticates the private blob; a MAC mismatch means a wrong passphrase.
fn decode_encrypted(pem: &str, passphrase: &str) -> Result<KeypairData, Fail> {
    // Normalize only line counts. Whitespace in comments or KDF values is significant.
    // Only the final line could gain a newline. Preallocate to avoid leaving
    // private material in a buffer freed during growth.
    let mut clean = Zeroizing::new(String::with_capacity(pem.len() + 1));
    for line in pem.split_inclusive('\n') {
        if line.starts_with("Public-Lines: ") || line.starts_with("Private-Lines: ") {
            clean.push_str(line.trim_end());
            clean.push('\n');
        } else {
            clean.push_str(line);
        }
    }
    // The parser requires ownership of a String. Its passphrase copy and
    // decryption buffers cannot be erased by the caller after the handoff.
    match PrivateKey::from_ppk(&clean, Some(passphrase.to_owned())) {
        Ok(key) => Ok(key.key_data().clone()),
        Err(error) if error.to_string().contains("incorrect MAC") => Err(Fail::Decrypt),
        Err(_) => Err(Fail::Invalid),
    }
}

/// Unencrypted files are taken as they are; their MAC is not checked.
fn decode_plain(public: &[u8], private: &[u8]) -> Option<KeypairData> {
    let key = KeyData::decode(&mut Decoder::new(public).ok()?).ok()?;
    let r = &mut Decoder::new(private).ok()?;
    Some(match key {
        KeyData::Rsa(public) => {
            let d = Mpint::decode(r).ok()?;
            let p = Mpint::decode(r).ok()?;
            let q = Mpint::decode(r).ok()?;
            let iqmp = Mpint::decode(r).ok()?;
            let private = RsaPrivateKey::new(d, iqmp, p, q).ok()?;
            KeypairData::Rsa(RsaKeypair::new(public, private).ok()?)
        }
        KeyData::Dsa(public) => {
            let x = Mpint::decode(r).ok()?;
            KeypairData::Dsa(DsaKeypair::new(public, DsaPrivateKey::new(x).ok()?).ok()?)
        }
        KeyData::Ed25519(public) => {
            let bytes = Zeroizing::new(Vec::<u8>::decode(r).ok()?);
            let seed: &[u8; 32] = bytes.as_slice().try_into().ok()?;
            KeypairData::Ed25519(Ed25519Keypair {
                public,
                private: Ed25519PrivateKey::from_bytes(seed),
            })
        }
        KeyData::Ecdsa(public) => {
            let scalar = Mpint::decode(r).ok()?;
            let keypair = ec_keypair(&public, scalar.as_bytes())?;
            KeypairData::Ecdsa(keypair)
        }
        _ => return None,
    })
}

fn ec_keypair(public: &EcdsaPublicKey, scalar: &[u8]) -> Option<EcdsaKeypair> {
    match public {
        EcdsaPublicKey::NistP256(point) => Some(EcdsaKeypair::NistP256 {
            public: *point,
            private: p256::SecretKey::from_slice(scalar).ok()?.into(),
        }),
        EcdsaPublicKey::NistP384(point) => Some(EcdsaKeypair::NistP384 {
            public: *point,
            private: p384::SecretKey::from_slice(scalar).ok()?.into(),
        }),
        EcdsaPublicKey::NistP521(point) => Some(EcdsaKeypair::NistP521 {
            public: *point,
            private: p521::SecretKey::from_slice(scalar).ok()?.into(),
        }),
    }
}
