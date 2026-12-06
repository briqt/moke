// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! `.mokesync` v1 envelope encryption: Argon2id (v0x13) key derivation + AES-256-GCM with full-header AAD.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params, Version};
use std::fmt;
use zeroize::Zeroizing;

pub const FORMAT_VERSION: u8 = 1;
const MAGIC: &[u8; 8] = b"MOKESYNC";
const KDF_ARGON2ID: u8 = 1;
const KEY_BYTES: usize = 32;
const SALT_BYTES: usize = 16;
const NONCE_BYTES: usize = 12;
const TAG_BYTES: usize = 16;

const MAX_MEMORY_KIB: u32 = 256 * 1024;
const MAX_ITERATIONS: u32 = 16;
const MAX_PARALLELISM: u8 = 8;

/// Argon2id parameters stored in the `.mokesync` header.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KdfParams {
    pub memory_kib: u32,
    pub iterations: u32,
    pub parallelism: u8,
}

impl Default for KdfParams {
    fn default() -> Self {
        Self::DEFAULT
    }
}

impl KdfParams {
    pub const DEFAULT: Self = Self {
        memory_kib: 64 * 1024,
        iterations: 3,
        parallelism: 1,
    };

    fn validate(self) -> Result<(), SyncCryptoError> {
        let p = u32::from(self.parallelism);
        if !(1..=u32::from(MAX_PARALLELISM)).contains(&p)
            || !(1..=MAX_ITERATIONS).contains(&self.iterations)
            || self.memory_kib < 8 * p
            || self.memory_kib > MAX_MEMORY_KIB
        {
            return Err(SyncCryptoError::Corrupt);
        }
        Ok(())
    }
}

/// Failure categories surfaced to the UI for `.mokesync` inspection and decryption.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncCryptoError {
    NotBackup,
    NewerFormat,
    WrongPassword,
    Corrupt,
}

impl fmt::Display for SyncCryptoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let code = match self {
            Self::NotBackup => "NOT_BACKUP",
            Self::NewerFormat => "NEWER_FORMAT",
            Self::WrongPassword => "WRONG_PASSWORD",
            Self::Corrupt => "CORRUPT",
        };
        f.write_str(code)
    }
}

impl std::error::Error for SyncCryptoError {}

struct ParsedHeader<'a> {
    params: KdfParams,
    salt: &'a [u8],
    nonce: &'a [u8; NONCE_BYTES],
    header_len: usize,
}

fn encode_header(params: KdfParams, salt: &[u8], nonce: &[u8; NONCE_BYTES]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + 1 + 1 + 4 + 4 + 1 + 1 + salt.len() + 1 + NONCE_BYTES);
    out.extend_from_slice(MAGIC);
    out.push(FORMAT_VERSION);
    out.push(KDF_ARGON2ID);
    out.extend_from_slice(&params.memory_kib.to_be_bytes());
    out.extend_from_slice(&params.iterations.to_be_bytes());
    out.push(params.parallelism);
    out.push(salt.len() as u8);
    out.extend_from_slice(salt);
    out.push(NONCE_BYTES as u8);
    out.extend_from_slice(nonce);
    out
}

fn parse_header(blob: &[u8]) -> Result<ParsedHeader<'_>, SyncCryptoError> {
    if blob.len() < MAGIC.len() || &blob[..MAGIC.len()] != MAGIC {
        return Err(SyncCryptoError::NotBackup);
    }
    let mut pos = MAGIC.len();
    let read_u8 = |pos: &mut usize| -> Result<u8, SyncCryptoError> {
        let b = *blob.get(*pos).ok_or(SyncCryptoError::Corrupt)?;
        *pos += 1;
        Ok(b)
    };
    let read_i32_u32 = |pos: &mut usize| -> Result<u32, SyncCryptoError> {
        let bytes: [u8; 4] = blob
            .get(*pos..*pos + 4)
            .ok_or(SyncCryptoError::Corrupt)?
            .try_into()
            .map_err(|_| SyncCryptoError::Corrupt)?;
        *pos += 4;
        let signed = i32::from_be_bytes(bytes);
        if signed < 0 {
            return Err(SyncCryptoError::Corrupt);
        }
        Ok(signed as u32)
    };

    let format = read_u8(&mut pos)?;
    if format > FORMAT_VERSION {
        return Err(SyncCryptoError::NewerFormat);
    }
    if format < 1 {
        return Err(SyncCryptoError::Corrupt);
    }

    let kdf = read_u8(&mut pos)?;
    if kdf != KDF_ARGON2ID {
        return Err(SyncCryptoError::NewerFormat);
    }

    let memory_kib = read_i32_u32(&mut pos)?;
    let iterations = read_i32_u32(&mut pos)?;
    let parallelism = read_u8(&mut pos)?;
    let params = KdfParams {
        memory_kib,
        iterations,
        parallelism,
    };
    params.validate()?;

    let salt_len = usize::from(read_u8(&mut pos)?);
    if salt_len < 8 {
        return Err(SyncCryptoError::Corrupt);
    }
    let salt = blob
        .get(pos..pos + salt_len)
        .ok_or(SyncCryptoError::Corrupt)?;
    pos += salt_len;

    let nonce_len = usize::from(read_u8(&mut pos)?);
    if nonce_len != NONCE_BYTES {
        return Err(SyncCryptoError::Corrupt);
    }
    let nonce: &[u8; NONCE_BYTES] = blob
        .get(pos..pos + NONCE_BYTES)
        .ok_or(SyncCryptoError::Corrupt)?
        .try_into()
        .map_err(|_| SyncCryptoError::Corrupt)?;
    pos += NONCE_BYTES;

    if blob.len().saturating_sub(pos) < TAG_BYTES {
        return Err(SyncCryptoError::Corrupt);
    }

    Ok(ParsedHeader {
        params,
        salt,
        nonce,
        header_len: pos,
    })
}

fn derive_key(
    password: &str,
    salt: &[u8],
    params: KdfParams,
) -> Result<Zeroizing<[u8; KEY_BYTES]>, SyncCryptoError> {
    params.validate()?;
    let argon_params = Params::new(
        params.memory_kib,
        params.iterations,
        u32::from(params.parallelism),
        Some(KEY_BYTES),
    )
    .map_err(|_| SyncCryptoError::Corrupt)?;
    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, argon_params);
    let mut key = Zeroizing::new([0u8; KEY_BYTES]);
    argon2
        .hash_password_into(password.as_bytes(), salt, &mut *key)
        .map_err(|_| SyncCryptoError::Corrupt)?;
    Ok(key)
}

pub fn encrypt_with_entropy(
    plain: &[u8],
    password: &str,
    params: KdfParams,
    salt: &[u8; SALT_BYTES],
    nonce: &[u8; NONCE_BYTES],
) -> Result<Vec<u8>, SyncCryptoError> {
    params.validate()?;
    let header = encode_header(params, salt, nonce);
    let key = derive_key(password, salt, params)?;
    let cipher = Aes256Gcm::new_from_slice(&*key).map_err(|_| SyncCryptoError::Corrupt)?;
    let ct = cipher
        .encrypt(
            Nonce::from_slice(nonce),
            Payload {
                msg: plain,
                aad: &header,
            },
        )
        .map_err(|_| SyncCryptoError::Corrupt)?;
    let mut out = Vec::with_capacity(header.len() + ct.len());
    out.extend_from_slice(&header);
    out.extend_from_slice(&ct);
    Ok(out)
}

/// Encrypt `plain` into a `.mokesync` v1 envelope using OS CSPRNG salt & nonce.
pub fn encrypt(plain: &[u8], password: &str, params: KdfParams) -> Result<Vec<u8>, SyncCryptoError> {
    let mut salt = [0u8; SALT_BYTES];
    let mut nonce = [0u8; NONCE_BYTES];
    getrandom::getrandom(&mut salt).map_err(|_| SyncCryptoError::Corrupt)?;
    getrandom::getrandom(&mut nonce).map_err(|_| SyncCryptoError::Corrupt)?;
    encrypt_with_entropy(plain, password, params, &salt, &nonce)
}

/// Decrypt a `.mokesync` v1 envelope, authenticating the entire header as AAD.
pub fn decrypt(blob: &[u8], password: &str) -> Result<Vec<u8>, SyncCryptoError> {
    let parsed = parse_header(blob)?;
    let key = derive_key(password, parsed.salt, parsed.params)?;
    let cipher = Aes256Gcm::new_from_slice(&*key).map_err(|_| SyncCryptoError::Corrupt)?;
    cipher
        .decrypt(
            Nonce::from_slice(parsed.nonce),
            Payload {
                msg: &blob[parsed.header_len..],
                aad: &blob[..parsed.header_len],
            },
        )
        .map_err(|_| SyncCryptoError::WrongPassword)
}

/// Validate `.mokesync` header and return its KDF parameters without needing the password.
pub fn inspect(blob: &[u8]) -> Result<KdfParams, SyncCryptoError> {
    Ok(parse_header(blob)?.params)
}

#[cfg(test)]
mod tests {
    use super::*;

    const FAST: KdfParams = KdfParams {
        memory_kib: 64,
        iterations: 1,
        parallelism: 1,
    };

    fn decode_hex(hex: &str) -> Vec<u8> {
        (0..hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn decrypts_v025_bouncycastle_wire_vector_identically() {
        // Generated by BouncyCastle Argon2BytesGenerator (ARGON2_id v0x13, m=64KiB, t=2, p=1) + JCE AES/GCM/NoPadding.
        let vector = decode_hex(
            "4d4f4b4553594e430101000000400000000201100102030405060708090a0b0c0d0e0f100c1112131415161718191a1b1cd0113c1379153d9ed0f7b32e694f8bb2cb553c05e4598e9d12a928d83ab326c27680",
        );
        let inspected = inspect(&vector).expect("inspect v0.2.5 vector");
        assert_eq!(
            inspected,
            KdfParams {
                memory_kib: 64,
                iterations: 2,
                parallelism: 1,
            }
        );
        let plain = decrypt(&vector, "correct-horse-密码").expect("decrypt v0.2.5 vector");
        assert_eq!(plain, b"{\"v\":1,\"hosts\":[]}");

        // Re-encrypting with the exact same salt & nonce must produce the exact same bytes!
        let salt: [u8; 16] = (1u8..=16).collect::<Vec<_>>().try_into().unwrap();
        let nonce: [u8; 12] = (17u8..=28).collect::<Vec<_>>().try_into().unwrap();
        let reencoded =
            encrypt_with_entropy(b"{\"v\":1,\"hosts\":[]}", "correct-horse-密码", inspected, &salt, &nonce)
                .unwrap();
        assert_eq!(reencoded, vector);
    }

    #[test]
    fn roundtrip_and_tamper_detection() {
        let plain = "{\"hosts\":[\"密码 p@ss\"]}".as_bytes();
        let a = encrypt(plain, "correct horse", FAST).unwrap();
        let b = encrypt(plain, "correct horse", FAST).unwrap();
        assert_ne!(a, b);
        assert_eq!(decrypt(&a, "correct horse").unwrap(), plain);
        assert_eq!(decrypt(&a, "wrong password"), Err(SyncCryptoError::WrongPassword));

        let mut header_tampered = a.clone();
        header_tampered[13] = header_tampered[13].wrapping_add(1);
        assert_eq!(decrypt(&header_tampered, "correct horse"), Err(SyncCryptoError::WrongPassword));

        let mut body_tampered = a.clone();
        let last = body_tampered.len() - 1;
        body_tampered[last] ^= 1;
        assert_eq!(decrypt(&body_tampered, "correct horse"), Err(SyncCryptoError::WrongPassword));
    }

    #[test]
    fn rejects_non_backup_truncated_newer_and_excessive_params() {
        assert_eq!(decrypt(b"hello", "pw"), Err(SyncCryptoError::NotBackup));
        let valid = encrypt(b"x", "pw", FAST).unwrap();
        assert_eq!(decrypt(&valid[..20], "pw"), Err(SyncCryptoError::Corrupt));

        let mut huge = valid.clone();
        huge[10] = 0x7f;
        assert_eq!(decrypt(&huge, "pw"), Err(SyncCryptoError::Corrupt));

        let mut newer = valid;
        newer[8] = FORMAT_VERSION + 1;
        assert_eq!(decrypt(&newer, "pw"), Err(SyncCryptoError::NewerFormat));
    }
}
