// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! SSH private keys: import, validation, generation, `authorized_keys` lines and fingerprints.
//!
//! Accepted input: `openssh-key-v1` (every OpenSSH cipher), PKCS #1 / SEC1 / DSA PEM (plain or
//! with a legacy `Proc-Type` AES or DES header), PKCS #8 (plain, PBES1, PBES2 or PKCS #12
//! password-based encryption) and PuTTY `.ppk` v2 / v3. Key types: Ed25519, RSA, ECDSA
//! P-256/384/521, DSA (read only) and FIDO security keys. Untrusted KDF work parameters are
//! bounded before any key derivation runs.

mod der;
mod generate;
mod openssh;
mod pem;
mod pkcs;
mod ppk;
mod rc;
mod text;
mod wire;

use ssh_key::encoding::{Encode, base64::Base64, base64::Encoding};
use ssh_key::private::KeypairData;
use ssh_key::public::KeyData;
use ssh_key::{EcdsaCurve, HashAlg, LineEnding, PrivateKey};
use zeroize::Zeroizing;

pub use generate::{GenerateError, generate};
pub use text::{normalize_pem, sanitize_comment};

pub(crate) use text::starts_with_ignore_case;

/// Why a private key was not accepted.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyError {
    /// Nothing but whitespace was given.
    Empty,
    /// The key is encrypted and no passphrase was given.
    PassphraseRequired,
    /// The passphrase does not decrypt the key.
    WrongPassphrase,
    /// Not a supported private key, or its parameters are out of bounds.
    Invalid,
}

/// A validated private key and everything shown about it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KeyInfo {
    /// The input with a leading byte order mark removed, `\n` line endings and outer whitespace trimmed.
    pub private_key_pem: String,
    /// `authorized_keys` line: `<type> <base64> [comment]`.
    pub public_key: String,
    /// `SHA256:<base64>` as printed by `ssh-keygen -l`.
    pub fingerprint: String,
    /// Short algorithm name such as `Ed25519` or `RSA 4096`.
    pub algorithm_label: String,
    /// Cleaned comment, possibly empty.
    pub comment: String,
}

/// Key types offered for local generation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyAlgorithm {
    Ed25519,
    Rsa4096,
}

const MAX_RAW_UTF16: usize = 1024 * 1024;
const MAX_KEY_UTF16: usize = 256 * 1024;

/// Why loading failed, before the passphrase decides how to report it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Fail {
    Invalid,
    /// Decryption or its integrity check failed.
    Decrypt,
}

pub(crate) struct Loaded {
    pub(crate) keypair: KeypairData,
    /// Embedded comment, already cleaned.
    pub(crate) comment: String,
}

impl Loaded {
    pub(crate) fn bare(keypair: KeypairData) -> Self {
        Self {
            keypair,
            comment: String::new(),
        }
    }
}

/// Validates a private key in memory and describes it. `comment_override` replaces the
/// embedded comment (it is cleaned first; an empty override clears it).
pub fn inspect(
    pem: &str,
    passphrase: &str,
    comment_override: Option<&str>,
) -> Result<KeyInfo, KeyError> {
    let (mut normalized, loaded) = load_keypair(pem, passphrase)?;
    let public = PublicParts::of(&loaded.keypair).ok_or(KeyError::Invalid)?;
    let comment = comment_override.map_or(loaded.comment, sanitize_comment);
    Ok(KeyInfo {
        private_key_pem: std::mem::take(&mut *normalized),
        public_key: public.line(&comment),
        fingerprint: public.fingerprint,
        algorithm_label: public.label,
        comment,
    })
}

/// Whether the key needs a passphrase. Malformed input counts as not encrypted.
pub fn is_encrypted(pem: &str) -> bool {
    text::utf16_len(pem) <= MAX_RAW_UTF16
        && is_encrypted_normalized(&Zeroizing::new(normalize_pem(pem)))
}

/// A coarse format name for keys that could not be validated.
pub fn guess_kind_label(pem: &str) -> &'static str {
    if pem.contains("OPENSSH PRIVATE KEY") {
        "OpenSSH"
    } else if pem.contains("RSA PRIVATE KEY") {
        "RSA"
    } else if pem.contains("EC PRIVATE KEY") {
        "ECDSA"
    } else if pem.contains("DSA PRIVATE KEY") {
        "DSA"
    } else if pem.contains("PuTTY-User-Key-File") {
        "PPK"
    } else if pem.contains("PRIVATE KEY") {
        "PKCS#8"
    } else {
        "SSH"
    }
}

/// The public key line, with `fallback` appended as its comment when the key has none.
pub fn with_comment_if_blank(public_key: &str, comment: &str, fallback: &str) -> String {
    if !text::is_blank(comment) {
        return public_key.to_owned();
    }
    let clean = sanitize_comment(fallback);
    if clean.is_empty() {
        public_key.to_owned()
    } else {
        format!("{public_key} {clean}")
    }
}

/// The key decrypted into a plain form older loaders read: unencrypted `openssh-key-v1`,
/// or a traditional `DSA PRIVATE KEY` block for DSA. Accepts exactly what [`inspect`] accepts.
pub fn to_unencrypted_pem(pem: &str, passphrase: &str) -> Result<Zeroizing<String>, KeyError> {
    let (_, loaded) = load_keypair(pem, passphrase)?;
    PublicParts::of(&loaded.keypair).ok_or(KeyError::Invalid)?;
    if let KeypairData::Dsa(dsa) = &loaded.keypair {
        let public = dsa.public();
        let der = Zeroizing::new(der::encode_uint_sequence(&[
            &[0],
            public.p().as_bytes(),
            public.q().as_bytes(),
            public.g().as_bytes(),
            public.y().as_bytes(),
            dsa.private().as_bytes(),
        ]));
        return Ok(Zeroizing::new(pem_armor("DSA PRIVATE KEY", &der)));
    }
    PrivateKey::new(loaded.keypair, "")
        .and_then(|key| key.to_openssh(LineEnding::LF))
        .map_err(|_| KeyError::Invalid)
}

/// Decodes a private key for authentication. Accepts exactly what [`inspect`] accepts, with
/// the same input and KDF bounds; `None` and an empty passphrase are the same.
pub fn load_private_key(pem: &str, passphrase: Option<&str>) -> Result<PrivateKey, KeyError> {
    let (_, loaded) = load_keypair(pem, passphrase.unwrap_or_default())?;
    PublicParts::of(&loaded.keypair).ok_or(KeyError::Invalid)?;
    PrivateKey::new(loaded.keypair, loaded.comment.as_str()).map_err(|_| KeyError::Invalid)
}

/// Normalizes, bounds-checks and decodes a private key.
fn load_keypair(pem: &str, passphrase: &str) -> Result<(Zeroizing<String>, Loaded), KeyError> {
    if text::utf16_len(pem) > MAX_RAW_UTF16 {
        return Err(if text::is_blank(pem) {
            KeyError::Empty
        } else {
            KeyError::Invalid
        });
    }
    let normalized = Zeroizing::new(normalize_pem(pem));
    if normalized.is_empty() {
        return Err(KeyError::Empty);
    }
    if text::utf16_len(&normalized) > MAX_KEY_UTF16 || !has_safe_kdf_parameters(&normalized) {
        return Err(KeyError::Invalid);
    }
    if passphrase.is_empty() && is_encrypted_normalized(&normalized) {
        return Err(KeyError::PassphraseRequired);
    }
    match load(&normalized, passphrase) {
        Ok(Loaded {
            keypair: KeypairData::Dsa(dsa),
            ..
        }) if !dsa_bounds_ok(
            dsa.public().p().as_bytes(),
            dsa.public().q().as_bytes(),
            dsa.private().as_bytes(),
        ) =>
        {
            Err(KeyError::Invalid)
        }
        Ok(loaded) => Ok((normalized, loaded)),
        Err(Fail::Invalid) => Err(KeyError::Invalid),
        Err(Fail::Decrypt) if passphrase.is_empty() => Err(KeyError::PassphraseRequired),
        Err(Fail::Decrypt) => Err(KeyError::WrongPassphrase),
    }
}

fn is_encrypted_normalized(pem: &str) -> bool {
    if pem.contains(pkcs::ENCRYPTED_PKCS8_BEGIN) || text::has_proc_type_encrypted(pem) {
        return true;
    }
    let ppk_encrypted = || {
        ppk::headers(pem)
            .and_then(|h| h.get("encryption").cloned())
            .is_some_and(|e| !e.eq_ignore_ascii_case("none"))
    };
    match detect(pem) {
        Format::Ppk => return ppk::loaded_encryption(pem).unwrap_or_else(ppk_encrypted),
        Format::OpenSsh => {
            if let Some(cipher) = openssh::loaded_cipher_name(pem) {
                return cipher != "none";
            }
        }
        Format::Pem | Format::Unknown => {}
    }
    if let Some(cipher) = openssh::cipher_name(pem) {
        return cipher != "none";
    }
    ppk_encrypted()
}

/// Rejects KDF work and memory parameters outside safe bounds before anything derives a key:
/// those of any embedded OpenSSH or PPK header, and those of the block that will be loaded.
fn has_safe_kdf_parameters(pem: &str) -> bool {
    let embedded = if pem.contains(openssh::BEGIN) {
        openssh::has_safe_kdf_anywhere(pem)
    } else {
        ppk::headers(pem).is_none_or(|headers| ppk::has_safe_kdf(pem, &headers))
    };
    let loaded = match detect(pem) {
        Format::OpenSsh => openssh::has_safe_kdf(pem),
        Format::Ppk => ppk::has_safe_loaded_kdf(pem),
        Format::Pem | Format::Unknown => true,
    };
    embedded && loaded
}

/// Upper bounds for DSA domain parameters (FIPS 186 sizes) so deriving or using a key stays cheap.
const MAX_DSA_P_BITS: usize = 3072;
const MAX_DSA_Q_BITS: usize = 256;

/// `p` and `q` within bounds and `0 < x < q`, all as big-endian magnitudes.
pub(crate) fn dsa_bounds_ok(p: &[u8], q: &[u8], x: &[u8]) -> bool {
    fn strip(v: &[u8]) -> &[u8] {
        &v[v.iter().position(|b| *b != 0).unwrap_or(v.len())..]
    }
    let (q, x) = (strip(q), strip(x));
    let q_bits = bit_length(q);
    bit_length(p) <= MAX_DSA_P_BITS
        && (1..=MAX_DSA_Q_BITS).contains(&q_bits)
        && !x.is_empty()
        && (x.len(), x) < (q.len(), q)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Format {
    OpenSsh,
    Pem,
    Ppk,
    Unknown,
}

/// Format named by the first non-blank line.
fn detect(pem: &str) -> Format {
    let Some(header) = pem
        .split('\n')
        .map(text::trim_ascii_controls)
        .find(|l| !l.is_empty())
    else {
        return Format::Unknown;
    };
    if header.starts_with("-----BEGIN") && header.ends_with("PRIVATE KEY-----") {
        if header.contains("OPENSSH PRIVATE KEY-----") {
            Format::OpenSsh
        } else {
            Format::Pem
        }
    } else if header.starts_with("PuTTY-User-Key-File-") {
        Format::Ppk
    } else {
        Format::Unknown
    }
}

fn load(pem: &str, passphrase: &str) -> Result<Loaded, Fail> {
    if pem.contains(pkcs::ENCRYPTED_PKCS8_BEGIN) {
        return pkcs::load_encrypted_pkcs8(pem, passphrase);
    }
    if text::has_proc_type_encrypted(pem) {
        return pkcs::load_proc_type(pem, passphrase);
    }
    if pem.contains(pkcs::PLAIN_PKCS8_BEGIN)
        && let Some(loaded) = pkcs::load_plain_ed25519(pem)
    {
        return loaded;
    }
    match detect(pem) {
        Format::OpenSsh => openssh::load(pem, passphrase),
        Format::Pem => pkcs::load_plain(pem),
        Format::Ppk => ppk::load(pem, passphrase),
        Format::Unknown => Err(Fail::Invalid),
    }
}

/// Standard padded base64; ASCII whitespace is ignored.
pub(crate) fn decode_base64(b64: &str) -> Option<Zeroizing<Vec<u8>>> {
    let mut compact = Zeroizing::new(String::with_capacity(b64.len()));
    compact.extend(b64.chars().filter(|c| !c.is_ascii_whitespace()));
    // A decoder can partially fill its destination before rejecting malformed text.
    let mut bytes = Zeroizing::new(vec![0; compact.len().div_ceil(4) * 3]);
    let len = Base64::decode(compact.as_bytes(), &mut bytes).ok()?.len();
    bytes.truncate(len);
    Some(bytes)
}

fn pem_armor(label: &str, der: &[u8]) -> String {
    let b64 = Zeroizing::new(Base64::encode_string(der));
    let mut out = String::with_capacity(b64.len() + b64.len().div_ceil(64) + label.len() * 2 + 40);
    out.push_str(&format!("-----BEGIN {label}-----\n"));
    for chunk in b64.as_bytes().chunks(64) {
        out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
        out.push('\n');
    }
    out.push_str(&format!("-----END {label}-----\n"));
    out
}

/// Number of significant bits of a big-endian magnitude.
fn bit_length(magnitude: &[u8]) -> usize {
    let start = magnitude.iter().position(|b| *b != 0);
    start.map_or(0, |i| {
        (magnitude.len() - i - 1) * 8 + (8 - magnitude[i].leading_zeros() as usize)
    })
}

struct PublicParts {
    algorithm: String,
    blob_base64: String,
    fingerprint: String,
    label: String,
}

impl PublicParts {
    fn of(keypair: &KeypairData) -> Option<Self> {
        let label = match keypair {
            KeypairData::Ed25519(_) => "Ed25519".to_owned(),
            KeypairData::Rsa(rsa) => format!("RSA {}", bit_length(rsa.public().n().as_bytes())),
            KeypairData::Ecdsa(ec) => match ec.curve() {
                EcdsaCurve::NistP256 => "ECDSA P-256".to_owned(),
                EcdsaCurve::NistP384 => "ECDSA P-384".to_owned(),
                EcdsaCurve::NistP521 => "ECDSA P-521".to_owned(),
            },
            KeypairData::Dsa(dsa) => format!("DSA {}", bit_length(dsa.public().p().as_bytes())),
            KeypairData::SkEd25519(_) => "SK-Ed25519".to_owned(),
            KeypairData::SkEcdsaSha2NistP256(_) => "SK-ECDSA".to_owned(),
            _ => return None,
        };
        let key = KeyData::try_from(keypair).ok()?;
        let blob = key.encode_vec().ok()?;
        Some(Self {
            algorithm: key.algorithm().as_str().to_owned(),
            blob_base64: Base64::encode_string(&blob),
            fingerprint: key.fingerprint(HashAlg::Sha256).to_string(),
            label,
        })
    }

    fn line(&self, comment: &str) -> String {
        let clean = sanitize_comment(comment);
        if clean.is_empty() {
            format!("{} {}", self.algorithm, self.blob_base64)
        } else {
            format!("{} {} {clean}", self.algorithm, self.blob_base64)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bit_length_counts_significant_bits() {
        assert_eq!(bit_length(&[]), 0);
        assert_eq!(bit_length(&[0, 0x01]), 1);
        assert_eq!(bit_length(&[0x80, 0]), 16);
        assert_eq!(bit_length(&[0, 0x7f, 0xff]), 15);
    }

    #[test]
    fn detects_format_from_first_non_blank_line() {
        assert_eq!(
            detect("\n  -----BEGIN OPENSSH PRIVATE KEY-----\nx"),
            Format::OpenSsh
        );
        assert_eq!(detect("-----BEGIN EC PRIVATE KEY-----"), Format::Pem);
        assert_eq!(detect("PuTTY-User-Key-File-3: ssh-ed25519"), Format::Ppk);
        assert_eq!(detect("text\n-----BEGIN PRIVATE KEY-----"), Format::Unknown);
    }

    #[test]
    fn appends_fallback_comment_only_when_blank() {
        assert_eq!(with_comment_if_blank("k AAAA c", "c", "x"), "k AAAA c");
        assert_eq!(
            with_comment_if_blank("k AAAA", "", " x\u{7}y "),
            "k AAAA x y"
        );
        assert_eq!(with_comment_if_blank("k AAAA", "", "\n"), "k AAAA");
    }
}
