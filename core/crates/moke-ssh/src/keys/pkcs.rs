// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! PEM private keys: PKCS #1 RSA, SEC1 EC and DSA structures (plain or with a legacy
//! `Proc-Type` header) and PKCS #8 (plain or password-encrypted).

use num_bigint::BigUint;
use ssh_key::private::{
    DsaKeypair, DsaPrivateKey, EcdsaKeypair, Ed25519Keypair, KeypairData, RsaKeypair, RsaPrivateKey,
};
use ssh_key::public::{DsaPublicKey, RsaPublicKey};
use ssh_key::{Cipher, Mpint};
use zeroize::Zeroizing;

use super::der::{Der, oid};
use super::pem::{PemBlock, PemReader};
use super::text::{parse_dek_info, strip_whitespace, trim};
use super::{Fail, Loaded, decode_base64, rc};

pub(crate) const ENCRYPTED_PKCS8_BEGIN: &str = "-----BEGIN ENCRYPTED PRIVATE KEY-----";
pub(crate) const PLAIN_PKCS8_BEGIN: &str = "-----BEGIN PRIVATE KEY-----";

/// Upper bound for PBKDF1 / PBKDF2 / PKCS #12 iteration counts.
const MAX_ITERATIONS: u64 = 10_000_000;
/// Upper bound for scrypt memory (`128 * N * r` bytes), matching the PPK Argon2 bound.
const MAX_SCRYPT_BYTES: u128 = 256 * 1024 * 1024;

const RSA_LABEL: &str = "RSA PRIVATE KEY";
const DSA_LABEL: &str = "DSA PRIVATE KEY";
const EC_LABEL: &str = "EC PRIVATE KEY";

// ---------------------------------------------------------------------------------------------
// Key structures

struct RsaParts<'a> {
    n: &'a [u8],
    e: &'a [u8],
    d: &'a [u8],
    p: &'a [u8],
    q: &'a [u8],
    qinv: &'a [u8],
}

fn parse_pkcs1(der: &[u8]) -> Option<RsaParts<'_>> {
    let mut outer = Der::new(der);
    let mut s = outer.sequence()?;
    if s.small_uint()? != 0 {
        return None;
    }
    let n = s.uint()?;
    let e = s.uint()?;
    let d = s.uint()?;
    let p = s.uint()?;
    let q = s.uint()?;
    let _dp = s.uint()?;
    let _dq = s.uint()?;
    let qinv = s.uint()?;
    (s.is_empty() && outer.is_empty()).then_some(RsaParts {
        n,
        e,
        d,
        p,
        q,
        qinv,
    })
}

fn mpint(bytes: &[u8]) -> Option<Mpint> {
    Mpint::from_bytes(bytes).ok()
}

fn rsa_keypair(r: &RsaParts<'_>) -> Option<KeypairData> {
    let public = RsaPublicKey::new(mpint(r.e)?, mpint(r.n)?).ok()?;
    let private = RsaPrivateKey::new(mpint(r.d)?, mpint(r.qinv)?, mpint(r.p)?, mpint(r.q)?).ok()?;
    Some(KeypairData::Rsa(RsaKeypair::new(public, private).ok()?))
}

struct DsaParts<'a> {
    p: &'a [u8],
    q: &'a [u8],
    g: &'a [u8],
    y: Vec<u8>,
    x: &'a [u8],
}

/// `SEQUENCE { 0, p, q, g, y, x }`.
fn parse_dsa_traditional(der: &[u8]) -> Option<DsaParts<'_>> {
    let mut outer = Der::new(der);
    let mut s = outer.sequence()?;
    if s.small_uint()? != 0 {
        return None;
    }
    let (p, q, g, y, x) = (s.uint()?, s.uint()?, s.uint()?, s.uint()?, s.uint()?);
    (s.is_empty() && outer.is_empty()).then(|| DsaParts {
        p,
        q,
        g,
        y: y.to_vec(),
        x,
    })
}

fn dsa_keypair(d: &DsaParts<'_>) -> Option<KeypairData> {
    let public = DsaPublicKey::new(mpint(d.p)?, mpint(d.q)?, mpint(d.g)?, mpint(&d.y)?).ok()?;
    let private = DsaPrivateKey::new(mpint(d.x)?).ok()?;
    Some(KeypairData::Dsa(DsaKeypair::new(public, private).ok()?))
}

/// SEC1 `ECPrivateKey`: the private scalar and the named curve, when present.
fn parse_sec1(der: &[u8]) -> Option<(&[u8], Option<&[u8]>)> {
    let mut outer = Der::new(der);
    let mut s = outer.sequence()?;
    if s.small_uint()? != 1 {
        return None;
    }
    let scalar = s.octets()?;
    let mut curve = None;
    while let Some((tag, content, _)) = s.any() {
        if tag == 0xa0 {
            curve = Some(Der::new(content).oid()?);
        }
    }
    (s.is_empty() && outer.is_empty()).then_some((scalar, curve))
}

/// An ECDSA key pair from its private scalar; the public point is recomputed.
fn ec_keypair(curve: &[u8], scalar: &[u8]) -> Option<KeypairData> {
    let keypair = if curve == oid::P256 {
        let sk = p256::SecretKey::from_slice(scalar).ok()?;
        EcdsaKeypair::NistP256 {
            public: sk.public_key().into(),
            private: sk.into(),
        }
    } else if curve == oid::P384 {
        let sk = p384::SecretKey::from_slice(scalar).ok()?;
        EcdsaKeypair::NistP384 {
            public: sk.public_key().into(),
            private: sk.into(),
        }
    } else if curve == oid::P521 {
        let sk = p521::SecretKey::from_slice(scalar).ok()?;
        EcdsaKeypair::NistP521 {
            public: sk.public_key().into(),
            private: sk.into(),
        }
    } else {
        return None;
    };
    Some(KeypairData::Ecdsa(keypair))
}

/// PKCS #8 `PrivateKeyInfo` (v1 or v2).
struct PrivateKeyInfo<'a> {
    algorithm: &'a [u8],
    params: Option<super::der::Element<'a>>,
    key: &'a [u8],
}

fn parse_private_key_info(der: &[u8]) -> Option<PrivateKeyInfo<'_>> {
    let mut outer = Der::new(der);
    let mut s = outer.sequence()?;
    if s.small_uint()? > 1 {
        return None;
    }
    let (algorithm, params) = s.algorithm()?;
    let key = s.octets()?;
    while !s.is_empty() {
        let (tag, _, _) = s.any()?;
        if tag & 0x80 == 0 {
            return None;
        }
    }
    outer.is_empty().then_some(PrivateKeyInfo {
        algorithm,
        params,
        key,
    })
}

fn ed25519_from_info(info: &PrivateKeyInfo<'_>) -> Option<KeypairData> {
    let seed = Der::new(info.key).octets()?;
    let seed: &[u8; 32] = seed.try_into().ok()?;
    Some(KeypairData::Ed25519(Ed25519Keypair::from_seed(seed)))
}

fn keypair_from_info(info: &PrivateKeyInfo<'_>) -> Option<KeypairData> {
    let alg = info.algorithm;
    if alg == oid::RSA {
        rsa_keypair(&parse_pkcs1(info.key)?)
    } else if alg == oid::EC {
        let (scalar, inner_curve) = parse_sec1(info.key)?;
        let curve = match info.params {
            Some((super::der::OID, content, _)) => content,
            _ => inner_curve?,
        };
        ec_keypair(curve, scalar)
    } else if alg == oid::DSA {
        let (_, params, _) = info.params?;
        let mut pqg = Der::new(params);
        let (p, q, g) = (pqg.uint()?, pqg.uint()?, pqg.uint()?);
        let x = Der::new(info.key).uint()?;
        // Bound the sizes before the modular exponentiation.
        if !super::dsa_bounds_ok(p, q, x) {
            return None;
        }
        let modulus = BigUint::from_bytes_be(p);
        if modulus.bits() == 0 {
            return None;
        }
        let y = BigUint::from_bytes_be(g)
            .modpow(&BigUint::from_bytes_be(x), &modulus)
            .to_bytes_be();
        dsa_keypair(&DsaParts { p, q, g, y, x })
    } else if alg == oid::ED25519 {
        ed25519_from_info(info)
    } else {
        None
    }
}

// ---------------------------------------------------------------------------------------------
// Plain PEM

/// The first PEM block of the text, read as a private key.
pub(crate) fn load_plain(pem: &str) -> Result<Loaded, Fail> {
    let block = PemReader::first(pem).ok().flatten().ok_or(Fail::Invalid)?;
    let body = Zeroizing::new(block.body);
    let keypair = match block.label.as_str() {
        RSA_LABEL => parse_pkcs1(&body).and_then(|r| rsa_keypair(&r)),
        DSA_LABEL => parse_dsa_traditional(&body).and_then(|d| dsa_keypair(&d)),
        EC_LABEL => parse_sec1(&body).and_then(|(scalar, curve)| ec_keypair(curve?, scalar)),
        "PRIVATE KEY" => parse_private_key_info(&body).and_then(|i| keypair_from_info(&i)),
        _ => None,
    };
    keypair.map(Loaded::bare).ok_or(Fail::Invalid)
}

/// An unencrypted PKCS #8 Ed25519 key in the first PEM block; `None` when that block is
/// anything else, so the caller falls back to format detection.
pub(crate) fn load_plain_ed25519(pem: &str) -> Option<Result<Loaded, Fail>> {
    let block = PemReader::first(pem).ok()??;
    let body = Zeroizing::new(block.body);
    if block.label != "PRIVATE KEY" {
        return None;
    }
    let info = parse_private_key_info(&body)?;
    if info.algorithm != oid::ED25519 {
        return None;
    }
    Some(
        ed25519_from_info(&info)
            .map(Loaded::bare)
            .ok_or(Fail::Invalid),
    )
}

// ---------------------------------------------------------------------------------------------
// Legacy `Proc-Type: 4,ENCRYPTED`

/// The outer markers, one supported `DEK-Info` and a body that fills whole cipher blocks.
fn has_valid_proc_type_envelope(pem: &str) -> bool {
    let lines: Vec<&str> = pem.split('\n').collect();
    let is_begin = |l: &&str| l.starts_with("-----BEGIN ") && l.ends_with(" PRIVATE KEY-----");
    let is_end = |l: &&str| l.starts_with("-----END ") && l.ends_with(" PRIVATE KEY-----");
    let (Some(begin), Some(end)) = (
        lines.iter().position(is_begin),
        lines.iter().rposition(is_end),
    ) else {
        return false;
    };
    if end <= begin + 2 {
        return false;
    }
    let mut dek = None;
    let mut body_start = None;
    for (i, line) in lines.iter().enumerate().take(end).skip(begin + 1) {
        let line = trim(line);
        if line.is_empty() {
            body_start = Some(i + 1);
            break;
        }
        if let Some(found) = parse_dek_info(line) {
            dek = Some(found);
        }
    }
    let Some((cipher, iv)) = dek else {
        return false;
    };
    let block = match cipher.as_str() {
        "AES-128-CBC" | "AES-192-CBC" | "AES-256-CBC" => 16,
        "DES-EDE3-CBC" | "DES-CBC" => 8,
        _ => return false,
    };
    let Some(start) = body_start.filter(|s| *s < end) else {
        return false;
    };
    if iv.len() != block * 2 {
        return false;
    }
    let b64: String = lines[start..end]
        .iter()
        .map(|l| strip_whitespace(l))
        .collect();
    !b64.is_empty()
        && decode_base64(&b64).is_some_and(|raw| !raw.is_empty() && raw.len().is_multiple_of(block))
}

/// OpenSSL `EVP_BytesToKey` with MD5 and one iteration.
fn evp_bytes_to_key(password: &[u8], salt: &[u8], len: usize) -> Zeroizing<Vec<u8>> {
    let mut out = Zeroizing::new(Vec::with_capacity(len + 16));
    let mut prev: Option<[u8; 16]> = None;
    while out.len() < len {
        let mut ctx = md5::Context::new();
        if let Some(p) = prev {
            ctx.consume(p);
        }
        ctx.consume(password);
        ctx.consume(salt);
        let digest = ctx.finalize().0;
        out.extend_from_slice(&digest);
        prev = Some(digest);
    }
    out.truncate(len);
    out
}

/// CBC decryption followed by PKCS #7 padding removal.
fn cbc_decrypt(
    cipher: Cipher,
    key: &[u8],
    iv: &[u8],
    data: &[u8],
    block: usize,
) -> Option<Zeroizing<Vec<u8>>> {
    if data.is_empty() || !data.len().is_multiple_of(block) {
        return None;
    }
    let mut buf = Zeroizing::new(data.to_vec());
    cipher.decrypt(key, iv, &mut buf, None).ok()?;
    unpad(buf, block)
}

pub(super) fn unpad(mut buf: Zeroizing<Vec<u8>>, block: usize) -> Option<Zeroizing<Vec<u8>>> {
    let pad = usize::from(*buf.last()?);
    if pad == 0
        || pad > block
        || pad > buf.len()
        || buf[buf.len() - pad..]
            .iter()
            .any(|b| usize::from(*b) != pad)
    {
        return None;
    }
    let len = buf.len() - pad;
    buf.truncate(len);
    Some(buf)
}

/// Single DES as triple DES with three equal keys.
fn des_as_tdes(key: &[u8]) -> Zeroizing<Vec<u8>> {
    Zeroizing::new([key, key, key].concat())
}

fn proc_type_decrypt(block: &PemBlock, passphrase: &str) -> Option<Zeroizing<Vec<u8>>> {
    let (alg, iv_hex) = block.header("DEK-Info")?.split_once(',')?;
    let iv = decode_hex(iv_hex.trim())?;
    let (cipher, key_len, block_len) = match alg.trim() {
        "AES-128-CBC" => (Cipher::Aes128Cbc, 16, 16),
        "AES-192-CBC" => (Cipher::Aes192Cbc, 24, 16),
        "AES-256-CBC" => (Cipher::Aes256Cbc, 32, 16),
        "DES-EDE3-CBC" => (Cipher::TdesCbc, 24, 8),
        "DES-CBC" => (Cipher::TdesCbc, 8, 8),
        _ => return None,
    };
    if iv.len() != block_len {
        return None;
    }
    let key = evp_bytes_to_key(passphrase.as_bytes(), &iv[..8], key_len);
    let key = if key_len == 8 { des_as_tdes(&key) } else { key };
    cbc_decrypt(cipher, &key, &iv, &block.body, block_len)
}

/// The first PEM block of a supported type marked `Proc-Type: 4,ENCRYPTED`, decrypted.
pub(crate) fn load_proc_type(pem: &str, passphrase: &str) -> Result<Loaded, Fail> {
    if !has_valid_proc_type_envelope(pem) {
        return Err(Fail::Invalid);
    }
    let mut reader = PemReader::new(pem);
    let block = loop {
        match reader.next_block() {
            Ok(Some(b))
                if matches!(b.label.as_str(), RSA_LABEL | DSA_LABEL | EC_LABEL)
                    && b.header("Proc-Type") == Some("4,ENCRYPTED") =>
            {
                break b;
            }
            Ok(Some(_)) => {}
            _ => return Err(Fail::Invalid),
        }
    };
    let label = block.label.clone();
    let plain = proc_type_decrypt(&block, passphrase).ok_or(Fail::Decrypt)?;
    drop(block);
    // A structure that does not parse after decryption also means a wrong passphrase.
    let keypair = match label.as_str() {
        RSA_LABEL => rsa_keypair(&parse_pkcs1(&plain).ok_or(Fail::Decrypt)?),
        DSA_LABEL => dsa_keypair(&parse_dsa_traditional(&plain).ok_or(Fail::Decrypt)?),
        _ => {
            let (scalar, curve) = parse_sec1(&plain).ok_or(Fail::Decrypt)?;
            curve.and_then(|c| ec_keypair(c, scalar))
        }
    };
    keypair.map(Loaded::bare).ok_or(Fail::Invalid)
}

fn decode_hex(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok())
        .collect()
}

// ---------------------------------------------------------------------------------------------
// Encrypted PKCS #8

/// The first PEM block must be an `EncryptedPrivateKeyInfo`.
pub(crate) fn load_encrypted_pkcs8(pem: &str, passphrase: &str) -> Result<Loaded, Fail> {
    let block = match PemReader::first(pem) {
        Err(_) => return Err(Fail::Invalid),
        Ok(Some(b)) if b.label == "ENCRYPTED PRIVATE KEY" => b,
        Ok(_) => return Err(Fail::Decrypt),
    };
    let mut outer = Der::new(&block.body);
    let mut s = outer.sequence().ok_or(Fail::Invalid)?;
    let (scheme, params) = s.algorithm().ok_or(Fail::Invalid)?;
    let data = s.octets().ok_or(Fail::Invalid)?;
    if !s.is_empty() || !outer.is_empty() {
        return Err(Fail::Invalid);
    }
    let plain = pbe_decrypt(scheme, params.map(|(_, _, whole)| whole), data, passphrase)?;
    let info = parse_private_key_info(&plain).ok_or(Fail::Decrypt)?;
    keypair_from_info(&info)
        .map(Loaded::bare)
        .ok_or(Fail::Invalid)
}

#[derive(Clone, Copy)]
enum Hash {
    Md5,
    Sha1,
}

#[derive(Clone, Copy)]
enum Bulk {
    Des,
    /// RC2 with the given effective key bits.
    Rc2(usize),
}

fn salt_and_iterations(params: Option<&[u8]>) -> Result<(&[u8], u64), Fail> {
    let mut outer = Der::new(params.ok_or(Fail::Invalid)?);
    let mut s = outer.sequence().ok_or(Fail::Invalid)?;
    let salt = s.octets().ok_or(Fail::Invalid)?;
    let iterations = s.small_uint().ok_or(Fail::Invalid)?;
    if !(1..=MAX_ITERATIONS).contains(&iterations) {
        return Err(Fail::Invalid);
    }
    Ok((salt, iterations))
}

fn pbe_decrypt(
    scheme: &[u8],
    params: Option<&[u8]>,
    data: &[u8],
    passphrase: &str,
) -> Result<Zeroizing<Vec<u8>>, Fail> {
    if let Some(arc) = oid::pkcs5_arc(scheme) {
        return match arc {
            13 => pbes2(params, data, passphrase),
            3 => pbes1(Hash::Md5, Bulk::Des, params, data, passphrase),
            6 => pbes1(Hash::Md5, Bulk::Rc2(64), params, data, passphrase),
            10 => pbes1(Hash::Sha1, Bulk::Des, params, data, passphrase),
            11 => pbes1(Hash::Sha1, Bulk::Rc2(64), params, data, passphrase),
            // Unsupported schemes are not a passphrase problem.
            _ => Err(Fail::Invalid),
        };
    }
    if let Some(arc) = oid::pkcs12_arc(scheme) {
        return pkcs12(arc, params, data, passphrase);
    }
    Err(Fail::Invalid)
}

fn pbes2(params: Option<&[u8]>, data: &[u8], passphrase: &str) -> Result<Zeroizing<Vec<u8>>, Fail> {
    use pkcs5::der::Decode;
    use pkcs5::pbes2::{Kdf, Parameters};
    // Malformed or unsupported parameters (such as single DES) are not a passphrase problem.
    let params = Parameters::from_der(params.ok_or(Fail::Invalid)?).map_err(|_| Fail::Invalid)?;
    match &params.kdf {
        Kdf::Pbkdf2(p) if !(1..=MAX_ITERATIONS).contains(&u64::from(p.iteration_count)) => {
            return Err(Fail::Invalid);
        }
        Kdf::Scrypt(p) => {
            // scrypt holds 128 * r * N bytes for ROMix plus 128 * r * p for its blocks.
            let bytes = u128::from(p.cost_parameter)
                .saturating_add(u128::from(p.parallelization))
                .saturating_mul(128)
                .saturating_mul(u128::from(p.block_size));
            if bytes > MAX_SCRYPT_BYTES || p.parallelization > 16 {
                return Err(Fail::Invalid);
            }
        }
        _ => {}
    }
    params
        .decrypt(passphrase.as_bytes(), data)
        .map(Zeroizing::new)
        .map_err(|_| Fail::Decrypt)
}

fn digest(hash: Hash, data: &[u8]) -> Zeroizing<Vec<u8>> {
    Zeroizing::new(match hash {
        Hash::Md5 => md5::compute(data).0.to_vec(),
        Hash::Sha1 => {
            use sha1::Digest;
            sha1::Sha1::digest(data).to_vec()
        }
    })
}

/// PKCS #5 v1.5 (PBKDF1 with DES-CBC or RC2-CBC).
fn pbes1(
    hash: Hash,
    bulk: Bulk,
    params: Option<&[u8]>,
    data: &[u8],
    passphrase: &str,
) -> Result<Zeroizing<Vec<u8>>, Fail> {
    let (salt, iterations) = salt_and_iterations(params)?;
    if salt.len() != 8 {
        return Err(Fail::Invalid);
    }
    let seed = Zeroizing::new([passphrase.as_bytes(), salt].concat());
    let mut t = digest(hash, &seed);
    for _ in 1..iterations {
        t = digest(hash, &t);
    }
    let (key, iv) = (&t[..8], &t[8..16]);
    let plain = match bulk {
        Bulk::Des => cbc_decrypt(Cipher::TdesCbc, &des_as_tdes(key), iv, data, 8),
        Bulk::Rc2(bits) => rc::rc2_cbc_decrypt(key, bits, iv, data).and_then(|b| unpad(b, 8)),
    };
    plain.ok_or(Fail::Decrypt)
}

/// PKCS #12 key derivation (RFC 7292 appendix B) with SHA-1.
fn pkcs12_kdf(
    id: u8,
    password: &[u8],
    salt: &[u8],
    iterations: u64,
    len: usize,
) -> Zeroizing<Vec<u8>> {
    const U: usize = 20;
    const V: usize = 64;
    let fill = |src: &[u8]| -> Zeroizing<Vec<u8>> {
        let n = V * src.len().div_ceil(V);
        Zeroizing::new(src.iter().cycle().take(n).copied().collect())
    };
    let mut i = Zeroizing::new([fill(salt).as_slice(), fill(password).as_slice()].concat());
    let d = [id; V];
    let mut out = Zeroizing::new(Vec::with_capacity(len + U));
    while out.len() < len {
        let block = Zeroizing::new([&d[..], &i[..]].concat());
        let mut a = digest(Hash::Sha1, &block);
        for _ in 1..iterations {
            a = digest(Hash::Sha1, &a);
        }
        out.extend_from_slice(&a);
        let b: Zeroizing<Vec<u8>> = Zeroizing::new(a.iter().cycle().take(V).copied().collect());
        for chunk in i.chunks_mut(V) {
            let mut carry = 1u16;
            for k in (0..V).rev() {
                let sum = u16::from(chunk[k]) + u16::from(b[k]) + carry;
                chunk[k] = sum as u8;
                carry = sum >> 8;
            }
        }
    }
    out.truncate(len);
    out
}

/// PKCS #12 password-based encryption (`1.2.840.113549.1.12.1.n`).
fn pkcs12(
    arc: u8,
    params: Option<&[u8]>,
    data: &[u8],
    passphrase: &str,
) -> Result<Zeroizing<Vec<u8>>, Fail> {
    let (salt, iterations) = salt_and_iterations(params)?;
    let mut password = Zeroizing::new(Vec::with_capacity(passphrase.len() * 2 + 2));
    for unit in passphrase.encode_utf16() {
        password.extend_from_slice(&unit.to_be_bytes());
    }
    password.extend_from_slice(&[0, 0]);
    let key = |len: usize| pkcs12_kdf(1, &password, salt, iterations, len);
    let iv = || pkcs12_kdf(2, &password, salt, iterations, 8);
    let plain = match arc {
        1 => Some(rc::rc4(&key(16), data)),
        2 => Some(rc::rc4(&key(5), data)),
        3 => cbc_decrypt(Cipher::TdesCbc, &key(24), &iv(), data, 8),
        4 => {
            let k = key(16);
            let k3 = Zeroizing::new([&k[..], &k[..8]].concat());
            cbc_decrypt(Cipher::TdesCbc, &k3, &iv(), data, 8)
        }
        5 => rc::rc2_cbc_decrypt(&key(16), 128, &iv(), data).and_then(|b| unpad(b, 8)),
        6 => rc::rc2_cbc_decrypt(&key(5), 40, &iv(), data).and_then(|b| unpad(b, 8)),
        _ => return Err(Fail::Invalid),
    };
    plain.ok_or(Fail::Decrypt)
}
