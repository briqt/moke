// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Generated keys against a disposable OpenSSH server. Ignored by default; two steps:
//!
//! ```text
//! MOKE_KEYS_IT_DIR=<dir> cargo test -p moke-ssh --test it_keys -- --ignored write_generated_keys
//! # start a throwaway server trusting the `<dir>/*.pub` lines, then:
//! MOKE_KEYS_IT_DIR=<dir> MOKE_SSH_IT=127.0.0.1:2222 MOKE_SSH_IT_USER=<user> \
//!     cargo test -p moke-ssh --test it_keys -- --ignored generated_keys_authenticate
//! ```

mod common;
use common::block_on;

use std::path::PathBuf;
use std::sync::Arc;

use moke_ssh::keys::{self, KeyAlgorithm};
use russh::client;
use russh::keys::{HashAlg, PrivateKeyWithHashAlg, PublicKeyOrCertificate};

const PASSPHRASE: &str = "it passphrase";
const KEYS: [(&str, KeyAlgorithm, &str); 3] = [
    ("ed25519", KeyAlgorithm::Ed25519, PASSPHRASE),
    ("ed25519-plain", KeyAlgorithm::Ed25519, ""),
    ("rsa4096", KeyAlgorithm::Rsa4096, PASSPHRASE),
];

fn dir() -> PathBuf {
    PathBuf::from(std::env::var("MOKE_KEYS_IT_DIR").expect("set MOKE_KEYS_IT_DIR"))
}

#[test]
#[ignore = "writes keys for a disposable SSH server, see MOKE_KEYS_IT_DIR"]
fn write_generated_keys() {
    let dir = dir();
    std::fs::create_dir_all(&dir).unwrap();
    for (name, algorithm, passphrase) in KEYS {
        let key = keys::generate(algorithm, passphrase, &format!("it-{name}")).unwrap();
        std::fs::write(dir.join(name), &key.private_key_pem).unwrap();
        std::fs::write(
            dir.join(format!("{name}.pub")),
            format!("{}\n", key.public_key),
        )
        .unwrap();
    }
}

struct AnyHostKey;

impl client::Handler for AnyHostKey {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        _key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        Ok(true)
    }
}

#[test]
#[ignore = "needs a disposable SSH server, see MOKE_SSH_IT"]
fn generated_keys_authenticate() {
    let addr = std::env::var("MOKE_SSH_IT").expect("set MOKE_SSH_IT=host:port");
    let user = std::env::var("MOKE_SSH_IT_USER").expect("set MOKE_SSH_IT_USER");
    for (name, _, passphrase) in KEYS {
        let pem = std::fs::read_to_string(dir().join(name)).unwrap();
        let key = keys::load_private_key(&pem, Some(passphrase)).unwrap();
        let ok = block_on(async {
            let config = Arc::new(client::Config::default());
            let mut handle = client::connect(config, addr.as_str(), AnyHostKey)
                .await
                .unwrap();
            let hash = handle.best_supported_rsa_hash().await.unwrap().flatten();
            let key = PrivateKeyWithHashAlg::new(Arc::new(key), hash.or(Some(HashAlg::Sha256)));
            let auth = handle
                .authenticate_publickey(user.as_str(), key)
                .await
                .unwrap();
            auth.success()
        });
        assert!(ok, "{name} was not accepted");
    }
    // A key the server does not trust is refused.
    let stranger = keys::generate(KeyAlgorithm::Ed25519, "", "").unwrap();
    let key = keys::load_private_key(&stranger.private_key_pem, None).unwrap();
    let refused = block_on(async {
        let mut handle = client::connect(
            Arc::new(client::Config::default()),
            addr.as_str(),
            AnyHostKey,
        )
        .await
        .unwrap();
        let auth = handle
            .authenticate_publickey(
                user.as_str(),
                PrivateKeyWithHashAlg::new(Arc::new(key), None),
            )
            .await
            .unwrap();
        !auth.success()
    });
    assert!(refused);
}
