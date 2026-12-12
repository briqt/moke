// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Tests against a disposable OpenSSH server with password login enabled, for example a
//! throwaway container published on a random local port. Ignored by default; run with
//!
//! ```text
//! MOKE_SSH_IT=127.0.0.1:2222 MOKE_SSH_IT_USER=<user> MOKE_SSH_IT_PASS=<password> \
//!     cargo test -p moke-ssh --test it_docker -- --ignored
//! ```

use std::sync::{Arc, Mutex};

use moke_ssh::runtime::block_on;
use moke_ssh::{
    ConnectOptions, Credential, HostKeyInfo, HostKeyVerdict, HostKeyVerifier, SshError, SshSession,
    Target,
};

struct Server {
    target: Target,
    password: String,
}

fn server() -> Server {
    let addr = std::env::var("MOKE_SSH_IT").expect("set MOKE_SSH_IT=host:port");
    let (host, port) = addr
        .rsplit_once(':')
        .expect("MOKE_SSH_IT must be host:port");
    Server {
        target: Target {
            host: host.trim_matches(['[', ']']).to_owned(),
            port: port.parse().expect("MOKE_SSH_IT port"),
            user: std::env::var("MOKE_SSH_IT_USER").expect("set MOKE_SSH_IT_USER"),
        },
        password: std::env::var("MOKE_SSH_IT_PASS").expect("set MOKE_SSH_IT_PASS"),
    }
}

/// Answers with a fixed verdict and records every key it was shown.
struct Fixed {
    verdict: HostKeyVerdict,
    seen: Mutex<Vec<HostKeyInfo>>,
}

impl Fixed {
    fn new(verdict: HostKeyVerdict) -> Arc<Self> {
        Arc::new(Self {
            verdict,
            seen: Mutex::new(Vec::new()),
        })
    }
}

impl HostKeyVerifier for Fixed {
    fn verify(&self, key: &HostKeyInfo) -> HostKeyVerdict {
        self.seen.lock().unwrap().push(key.clone());
        self.verdict
    }
}

fn connect(server: &Server, password: &str, verifier: Arc<Fixed>) -> Result<SshSession, SshError> {
    block_on(SshSession::connect(
        &server.target,
        Credential::Password(password.to_owned()),
        verifier,
        &ConnectOptions::default(),
    ))
}

#[test]
#[ignore = "needs a disposable SSH server, see MOKE_SSH_IT"]
fn password_login_runs_a_command() {
    let server = server();
    let verifier = Fixed::new(HostKeyVerdict::Trust);
    let session = connect(&server, &server.password, Arc::clone(&verifier)).unwrap();

    let out = block_on(session.exec("echo ok")).unwrap();
    assert_eq!(out.stdout, b"ok\n");
    assert_eq!(out.exit_status, Some(0));

    let out = block_on(session.exec("echo err >&2; exit 3")).unwrap();
    assert_eq!(out.stderr, b"err\n");
    assert_eq!(out.exit_status, Some(3));

    block_on(session.close());

    let seen = verifier.seen.lock().unwrap();
    assert_eq!(seen.len(), 1);
    assert!(seen[0].fingerprint().starts_with("SHA256:"));
}

#[test]
#[ignore = "needs a disposable SSH server, see MOKE_SSH_IT"]
fn wrong_password_is_auth_failed() {
    let server = server();
    let wrong = format!("{}-wrong", server.password);
    let err = connect(&server, &wrong, Fixed::new(HostKeyVerdict::Trust)).err();
    assert_eq!(err, Some(SshError::AuthFailed));
}

#[test]
#[ignore = "needs a disposable SSH server, see MOKE_SSH_IT"]
fn host_key_verdicts_stop_the_handshake() {
    let server = server();
    let err = connect(
        &server,
        &server.password,
        Fixed::new(HostKeyVerdict::Reject),
    )
    .err();
    assert_eq!(err, Some(SshError::HostKeyRejected));
    let err = connect(
        &server,
        &server.password,
        Fixed::new(HostKeyVerdict::Changed),
    )
    .err();
    assert_eq!(err, Some(SshError::HostKeyChanged));
}
