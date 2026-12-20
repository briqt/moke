// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Key handling against a frozen corpus of throwaway keys. `golden.json` records, for every
//! file and passphrase, the public key line, fingerprint, algorithm label, comment or error
//! the app produced before key handling moved here.

use std::collections::{HashMap, HashSet};
use std::num::NonZeroUsize;
use std::path::PathBuf;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::time::Instant;

use moke_ssh::keys::{self, KeyAlgorithm, KeyError, KeyInfo};
use russh::keys::ssh_key::HashAlg;
use serde_json::Value;

/// Cases whose result intentionally differs from the frozen one: file, passphrase (`None`
/// for every passphrase) and the expected outcome, an error name or the fingerprint.
///
/// - A PKCS #8 key on secp256k1 used to be shown as an ECDSA P-256 key with a public key
///   that is not a P-256 point; it is now rejected.
/// - A SEC1 key whose embedded public point is compressed used to be rejected; the public
///   point is now recomputed from the private scalar (fingerprint as `ssh-keygen -l` prints it).
/// - PBES2 with single DES is unsupported; that is now reported as an invalid key instead of a
///   wrong passphrase.
/// - PKCS #5 v1.5 (PBES1) used the low byte of each passphrase character; the UTF-8 bytes are
///   now used, as OpenSSL does when it writes such a file.
const DEVIATIONS: &[(&str, Option<&str>, &str)] = &[
    ("osl-ec-k256-p8-plain", None, "INVALID_KEY"),
    (
        "osl-ec256-compressed-plain",
        None,
        "SHA256:5tWYIiVxl5TbCoOqBY8NeomZqMDH4212ZG30D3G/VpU",
    ),
    ("osl-rsa-p8-pbes2-des", Some("wrong-pass"), "INVALID_KEY"),
    ("osl-rsa-p8-pbes2-des", Some("pw-test"), "INVALID_KEY"),
    (
        "uni-osl-p8-pbes1-md5-des",
        Some("p\u{e4}ssw\u{f6}rd \u{5bc6}\u{7801} \u{2713}"),
        "SHA256:/iSSiQI6FiEYEJiM+8UfUeH7XhFjdNjZek6jM2DRlTo",
    ),
];

fn deviation(file: &str, passphrase: &str) -> Option<&'static str> {
    DEVIATIONS
        .iter()
        .find(|(f, p, _)| *f == file && p.is_none_or(|p| p == passphrase))
        .map(|(_, _, outcome)| *outcome)
}

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/keys")
}

fn read(path: &str) -> String {
    std::fs::read_to_string(fixtures().join(path)).unwrap_or_else(|e| panic!("{path}: {e}"))
}

fn error_name(error: KeyError) -> &'static str {
    match error {
        KeyError::Empty => "EMPTY_KEY",
        KeyError::PassphraseRequired => "PASSPHRASE_REQUIRED",
        KeyError::WrongPassphrase => "WRONG_PASSPHRASE",
        KeyError::Invalid => "INVALID_KEY",
    }
}

fn run_parallel<T, R, F>(items: &[T], work: F) -> Vec<R>
where
    T: Sync,
    R: Send,
    F: Fn(&T) -> R + Sync,
{
    if items.is_empty() {
        return Vec::new();
    }
    let workers = std::thread::available_parallelism()
        .map(NonZeroUsize::get)
        .unwrap_or(1)
        .min(items.len())
        .max(1);
    if workers == 1 {
        return items.iter().map(work).collect();
    }
    struct PanicSignal<'a>(&'a AtomicBool);
    impl Drop for PanicSignal<'_> {
        fn drop(&mut self) {
            if std::thread::panicking() {
                self.0.store(true, Ordering::Relaxed);
            }
        }
    }
    let next = AtomicUsize::new(0);
    let failed = AtomicBool::new(false);
    std::thread::scope(|scope| {
        let handles: Vec<_> = (0..workers)
            .map(|_| {
                scope.spawn(|| {
                    let _signal = PanicSignal(&failed);
                    let mut out = Vec::new();
                    loop {
                        if failed.load(Ordering::Relaxed) {
                            break;
                        }
                        let idx = next.fetch_add(1, Ordering::Relaxed);
                        let Some(item) = items.get(idx) else {
                            break;
                        };
                        out.push((idx, work(item)));
                    }
                    out
                })
            })
            .collect();
        let mut results = Vec::with_capacity(items.len());
        let mut first_panic = None;
        for handle in handles {
            match handle.join() {
                Ok(part) => results.extend(part),
                Err(payload) => {
                    failed.store(true, Ordering::Relaxed);
                    if first_panic.is_none() {
                        first_panic = Some(payload);
                    }
                }
            }
        }
        if let Some(payload) = first_panic {
            std::panic::resume_unwind(payload);
        }
        results.sort_unstable_by_key(|(idx, _)| *idx);
        results.into_iter().map(|(_, value)| value).collect()
    })
}

struct GoldenCorpus {
    golden: Value,
    pems: HashMap<String, String>,
    unique_pairs: Vec<(String, String)>,
    inspected: HashMap<(String, String), Result<KeyInfo, KeyError>>,
}

/// Loads `golden.json`, reads each corpus file once, and runs `keys::inspect` once per unique
/// `(file, passphrase)` pair so the inspection and loader tests share the KDF work.
fn golden_corpus() -> &'static GoldenCorpus {
    static CORPUS: OnceLock<GoldenCorpus> = OnceLock::new();
    CORPUS.get_or_init(|| {
        let golden: Value = serde_json::from_str(&read("golden.json")).unwrap();
        let mut pems = HashMap::new();
        let mut seen = HashSet::new();
        let mut unique_pairs = Vec::new();
        for case in golden["cases"].as_array().unwrap() {
            let file = case["file"].as_str().unwrap().to_owned();
            let passphrase = case["passphrase"].as_str().unwrap().to_owned();
            pems.entry(file.clone())
                .or_insert_with(|| read(&format!("corpus/{file}")));
            if seen.insert((file.clone(), passphrase.clone())) {
                unique_pairs.push((file, passphrase));
            }
        }
        for f in golden["files"].as_array().unwrap() {
            let file = f["file"].as_str().unwrap().to_owned();
            pems.entry(file.clone())
                .or_insert_with(|| read(&format!("corpus/{file}")));
        }
        let results = run_parallel(&unique_pairs, |(file, passphrase)| {
            keys::inspect(&pems[file], passphrase, None)
        });
        let inspected = unique_pairs.iter().cloned().zip(results).collect();
        GoldenCorpus {
            golden,
            pems,
            unique_pairs,
            inspected,
        }
    })
}

#[test]
fn inspect_matches_golden() {
    let corpus = golden_corpus();
    let golden = &corpus.golden;
    let mut mismatches = Vec::new();
    let cases = golden["cases"].as_array().unwrap();
    for case in cases {
        let file = case["file"].as_str().unwrap();
        let passphrase = case["passphrase"].as_str().unwrap();
        let comment = case["comment"].as_str();
        let expected = &case["result"];
        let pem = &corpus.pems[file];
        let owned;
        let got = match comment {
            None => &corpus.inspected[&(file.to_owned(), passphrase.to_owned())],
            Some(_) => {
                owned = keys::inspect(pem, passphrase, comment);
                &owned
            }
        };
        let tag = format!("{file} [{passphrase:?}, {comment:?}]");
        if let Some(outcome) = deviation(file, passphrase) {
            let actual = got
                .as_ref()
                .map_or_else(|e| error_name(*e), |k| k.fingerprint.as_str());
            if actual != outcome {
                mismatches.push(format!("{tag}: deviation expects {outcome}, got {actual}"));
            }
            continue;
        }
        match (got, expected["error"].as_str()) {
            (Err(e), Some(want)) if error_name(*e) == want => {}
            (Err(e), want) => mismatches.push(format!("{tag}: got {e:?}, want {want:?}")),
            (Ok(_), Some(want)) => mismatches.push(format!("{tag}: got Ok, want {want}")),
            (Ok(k), None) => {
                let fallback =
                    keys::with_comment_if_blank(&k.public_key, &k.comment, " fall\u{7}back ");
                for (field, actual) in [
                    ("publicKey", k.public_key.as_str()),
                    ("fingerprint", &k.fingerprint),
                    ("algorithmLabel", &k.algorithm_label),
                    ("comment", &k.comment),
                    ("withFallback", &fallback),
                ] {
                    if expected[field].as_str() != Some(actual) {
                        mismatches.push(format!(
                            "{tag}: {field} = {actual:?}, want {}",
                            expected[field]
                        ));
                    }
                }
                if k.private_key_pem != keys::normalize_pem(pem) {
                    mismatches.push(format!(
                        "{tag}: private key text is not the normalized input"
                    ));
                }
            }
        }
    }
    for f in golden["files"].as_array().unwrap() {
        let file = f["file"].as_str().unwrap();
        let pem = &corpus.pems[file];
        if f["encrypted"].as_bool() != Some(keys::is_encrypted(pem)) {
            mismatches.push(format!("{file}: is_encrypted differs"));
        }
        if f["kind"].as_str() != Some(keys::guess_kind_label(pem)) {
            mismatches.push(format!("{file}: kind = {}", keys::guess_kind_label(pem)));
        }
    }
    for c in golden["comments"].as_array().unwrap() {
        let input = c["input"].as_str().unwrap();
        let actual = keys::sanitize_comment(input);
        if c["sanitized"].as_str() != Some(actual.as_str()) {
            mismatches.push(format!("comment {input:?} -> {actual:?}"));
        }
    }
    assert!(
        mismatches.is_empty(),
        "{} mismatches:\n{}",
        mismatches.len(),
        mismatches.join("\n")
    );
    assert!(cases.len() > 400);
}

#[test]
fn authentication_loader_matches_inspection_for_the_entire_corpus() {
    let corpus = golden_corpus();
    run_parallel(&corpus.unique_pairs, |(file, passphrase)| {
        let pem = &corpus.pems[file];
        let info = match &corpus.inspected[&(file.clone(), passphrase.clone())] {
            Ok(info) => info,
            Err(e) => {
                assert_eq!(
                    keys::load_private_key(pem, Some(passphrase)).err(),
                    Some(*e),
                    "{file}"
                );
                return;
            }
        };
        let key = keys::load_private_key(pem, Some(passphrase)).unwrap();
        let fingerprint = key.public_key().fingerprint(HashAlg::Sha256).to_string();
        assert_eq!(fingerprint, info.fingerprint, "{file}");
        let message = b"authentication key check";
        let signed = key.sign("moke", HashAlg::Sha512, message);
        // A security-key file contains only a handle. Without its token the
        // correct result is refusal, even though the public key is available.
        if info.public_key.starts_with("sk-") {
            assert!(signed.is_err(), "{file}");
            return;
        }
        let signature = signed.unwrap_or_else(|e| panic!("{file}: {e}"));
        key.public_key()
            .verify("moke", message, &signature)
            .unwrap_or_else(|e| panic!("{file}: {e}"));
    });
}

/// Every accepted key type can sign, DSA included.
#[test]
fn loaded_keys_sign_and_verify() {
    for (file, passphrase) in [
        ("py-dsa-pkcs1-plain", None),
        ("pem-dsa-enc", Some("pw-test")),
        ("ppk3-dsa1024-enc", Some("pw-test")),
        ("ossh-ed25519-enc", Some("pw-test")),
        ("ossh-rsa2048-plain", None),
        ("p8-ecdsa256-enc", Some("pw-test")),
        ("osl-ec384-sec1-aes256", Some("pw-test")),
        ("ppk2-ecdsa521-plain", None),
    ] {
        let key = keys::load_private_key(&read(&format!("corpus/{file}")), passphrase).unwrap();
        let message = b"moke key signature check";
        let signature = key
            .sign("moke", HashAlg::Sha512, message)
            .unwrap_or_else(|e| panic!("{file}: {e}"));
        key.public_key()
            .verify("moke", message, &signature)
            .unwrap_or_else(|e| panic!("{file}: {e}"));
    }
    assert_eq!(
        keys::load_private_key("", None).unwrap_err(),
        KeyError::Empty
    );
    assert_eq!(
        keys::load_private_key(&read("corpus/ossh-ed25519-enc"), None).unwrap_err(),
        KeyError::PassphraseRequired
    );
}

fn header_fields(pem: &str) -> (String, String, Vec<u8>) {
    let body: String = pem.lines().filter(|l| !l.starts_with("-----")).collect();
    let raw = base64_decode(&body);
    let mut at = 15;
    let mut field = || {
        let len = u32::from_be_bytes(raw[at..at + 4].try_into().unwrap()) as usize;
        let out = raw[at + 4..at + 4 + len].to_vec();
        at += 4 + len;
        out
    };
    let cipher = String::from_utf8(field()).unwrap();
    let kdf = String::from_utf8(field()).unwrap();
    (cipher, kdf, field())
}

fn base64_decode(s: &str) -> Vec<u8> {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = Vec::new();
    let (mut acc, mut bits) = (0u32, 0);
    for c in s.bytes().filter(|c| *c != b'=') {
        acc = (acc << 6) | ALPHABET.iter().position(|a| *a == c).unwrap() as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
    }
    out
}

#[test]
fn generated_keys_use_the_expected_format() {
    for (algorithm, label, prefix) in [
        (KeyAlgorithm::Ed25519, "Ed25519", "ssh-ed25519 "),
        (KeyAlgorithm::Rsa4096, "RSA 4096", "ssh-rsa "),
    ] {
        let plain = keys::generate(algorithm, "", "work\nlaptop").unwrap();
        assert!(
            plain
                .private_key_pem
                .starts_with("-----BEGIN OPENSSH PRIVATE KEY-----\n")
        );
        assert!(
            plain
                .private_key_pem
                .ends_with("\n-----END OPENSSH PRIVATE KEY-----")
        );
        assert!(plain.private_key_pem.lines().all(|l| l.len() <= 70));
        assert_eq!(plain.algorithm_label, label);
        assert!(plain.public_key.starts_with(prefix));
        assert_eq!(plain.comment, "work laptop");
        assert!(plain.public_key.ends_with(" work laptop"));
        assert!(plain.fingerprint.starts_with("SHA256:"));
        let (cipher, kdf, options) = header_fields(&plain.private_key_pem);
        assert_eq!(
            (cipher.as_str(), kdf.as_str(), options.len()),
            ("none", "none", 0)
        );

        let pass = "  correct horse  ";
        let enc = keys::generate(algorithm, pass, "").unwrap();
        assert_eq!(enc.comment, "");
        assert!(keys::is_encrypted(&enc.private_key_pem));
        let (cipher, kdf, options) = header_fields(&enc.private_key_pem);
        assert_eq!((cipher.as_str(), kdf.as_str()), ("aes256-ctr", "bcrypt"));
        assert_eq!(options.len(), 4 + 16 + 4, "16-byte salt");
        assert_eq!(
            u32::from_be_bytes(options[20..24].try_into().unwrap()),
            16,
            "rounds"
        );
        assert_eq!(
            keys::inspect(&enc.private_key_pem, "", None),
            Err(KeyError::PassphraseRequired)
        );
        assert_eq!(
            keys::inspect(&enc.private_key_pem, "wrong", None),
            Err(KeyError::WrongPassphrase)
        );
        let opened = keys::inspect(&enc.private_key_pem, pass, None).unwrap();
        assert_eq!(opened.fingerprint, enc.fingerprint);
        for (generated, password) in [(&plain, None), (&enc, Some(pass))] {
            let key = keys::load_private_key(&generated.private_key_pem, password).unwrap();
            let public = ssh_key::PublicKey::from_openssh(&generated.public_key).unwrap();
            let message = b"generated key signature check";
            let signature = key.sign("moke", HashAlg::Sha512, message).unwrap();
            public.verify("moke", message, &signature).unwrap();
        }
    }
}

#[test]
fn input_size_limits() {
    let oversized = format!(
        "-----BEGIN OPENSSH PRIVATE KEY-----\n{}\n-----END OPENSSH PRIVATE KEY-----",
        "A".repeat(260 * 1024)
    );
    assert_eq!(
        keys::inspect(&oversized, "pass", None),
        Err(KeyError::Invalid)
    );
    let huge_blank = " ".repeat(1024 * 1024 + 1);
    assert_eq!(keys::inspect(&huge_blank, "", None), Err(KeyError::Empty));
    assert!(!keys::is_encrypted(&huge_blank));
}

/// Inputs that would make key derivation or DSA set-up expensive are refused before that work.
#[test]
fn costly_parameters_are_rejected_quickly() {
    let pass = "pw-test";
    for (file, passphrase) in [
        // First block asks for 8192 bcrypt rounds behind a non-canonical BEGIN line.
        ("dos-ossh-shadowed-rounds", pass),
        ("dos-ossh-shadowed-rounds", ""),
        // PPK asking for 512 MiB of Argon2 memory with an OpenSSH block in its comment.
        ("dos-ppk-argon2-behind-openssh-comment", pass),
        ("dos-ppk-argon2-behind-openssh-comment", ""),
        // DSA with a 16384-bit p.
        ("dos-p8-dsa-p16384", ""),
    ] {
        let pem = read(&format!("corpus/{file}"));
        let start = Instant::now();
        assert_eq!(
            keys::inspect(&pem, passphrase, None),
            Err(KeyError::Invalid),
            "{file}"
        );
        assert_eq!(
            keys::load_private_key(&pem, Some(passphrase)).err(),
            Some(KeyError::Invalid),
            "{file}"
        );
        let elapsed = start.elapsed();
        println!("{file} [{passphrase:?}]: rejected in {elapsed:?}");
        assert!(elapsed.as_millis() < 500, "{file} took {elapsed:?}");
    }
    assert!(keys::is_encrypted(&read(
        "corpus/dos-ppk-argon2-behind-openssh-comment"
    )));
}

/// Prints the mean RSA-4096 generation time; run with `--ignored --nocapture`.
#[test]
#[ignore]
fn rsa_4096_generation_time() {
    let runs = 10;
    let start = Instant::now();
    for _ in 0..runs {
        keys::generate(KeyAlgorithm::Rsa4096, "", "").unwrap();
    }
    println!("RSA-4096 mean over {runs}: {:?}", start.elapsed() / runs);
}

#[test]
fn ppk_line_counts_allow_trailing_whitespace() {
    for (file, passphrase) in [
        ("ppk2-rsa2048-plain", None),
        ("ppk3-rsa2048-enc", Some("pw-test")),
    ] {
        let pem = read(&format!("corpus/{file}"));
        let expected = keys::load_private_key(&pem, passphrase).unwrap();
        let changed = pem
            .lines()
            .map(|line| {
                if line.starts_with("Public-Lines: ") {
                    format!("{line} \t")
                } else {
                    line.to_string()
                }
            })
            .collect::<Vec<_>>()
            .join("\n");
        let actual = keys::load_private_key(&changed, passphrase).unwrap();
        assert_eq!(actual.public_key(), expected.public_key());
    }
}
