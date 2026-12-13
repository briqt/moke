// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Use disposable servers with distinct host keys. Set MOKE_SSH_IT to host:port,
//! MOKE_SSH_IT_USER and MOKE_SSH_IT_PASS to the test credentials, then run
//! `cargo test -p moke-ssh --test it_docker -- --ignored`. Additional endpoints
//! use the same credentials. BEHIND is the address as seen from JUMP.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use moke_ssh::runtime::block_on;
use moke_ssh::{
    ConnectOptions, Credential, ExecOutcome, Hop, HostKeyInfo, HostKeyVerdict, SshConnect,
    SshError, SshHooks, SshSession, Target,
};

fn var(name: &str) -> String {
    std::env::var(name).unwrap_or_else(|_| panic!("set {name}"))
}

fn endpoint(name: &str) -> Target {
    let addr = var(name);
    let (host, port) = addr.rsplit_once(':').expect("expected host:port");
    Target {
        host: host.trim_matches(['[', ']']).to_owned(),
        port: port.parse().expect("port"),
        user: var("MOKE_SSH_IT_USER"),
    }
}

struct Hooks {
    pinned: Mutex<Option<HostKeyInfo>>,
    reads: Mutex<Vec<Hop>>,
    credential: fn() -> Credential,
}

impl Hooks {
    fn new(credential: fn() -> Credential) -> Arc<Self> {
        Arc::new(Self {
            pinned: Mutex::new(None),
            reads: Mutex::new(Vec::new()),
            credential,
        })
    }

    fn password() -> Arc<Self> {
        Self::new(|| Credential::Password(var("MOKE_SSH_IT_PASS")))
    }

    fn connect(self: &Arc<Self>, host: &str, jump: Option<&str>) -> Result<SshSession, SshError> {
        let connect = SshConnect::new(
            endpoint(host),
            jump.map(endpoint),
            ConnectOptions::default(),
            self.clone(),
        );
        block_on(connect.connect())
    }
}

impl SshHooks for Hooks {
    fn before_dial(&self, _: Hop) -> Result<(), SshError> {
        Ok(())
    }
    fn verify_host_key(&self, hop: Hop, key: &HostKeyInfo) -> Result<HostKeyVerdict, SshError> {
        assert!(key.fingerprint().starts_with("SHA256:"));
        if hop == Hop::Target
            && self
                .pinned
                .lock()
                .unwrap()
                .get_or_insert_with(|| key.clone())
                != key
        {
            return Ok(HostKeyVerdict::Changed);
        }
        Ok(HostKeyVerdict::Trust)
    }
    fn credentials(&self, hop: Hop) -> Result<Credential, SshError> {
        self.reads.lock().unwrap().push(hop);
        Ok((self.credential)())
    }
}

fn run(session: &SshSession, command: &str) -> ExecOutcome {
    block_on(async {
        let channel = session.open_exec().await.unwrap();
        channel
            .run(command, Duration::from_secs(10), true)
            .await
            .unwrap()
    })
}

fn check_login(session: SshSession) {
    assert!(session.alive());
    assert_eq!(
        run(&session, "echo ok"),
        ExecOutcome::Closed {
            exit_status: Some(0),
            stdout: Some("ok\n".into()),
            stderr: Some(String::new()),
        }
    );
    session.close();
    session.close();
    assert!(!session.alive());
    assert!(matches!(
        block_on(session.open_exec()),
        Err(SshError::Cancelled)
    ));
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn password_login_runs_a_command() {
    let hooks = Hooks::password();
    let session = hooks.connect("MOKE_SSH_IT", None).unwrap();
    assert_eq!(
        run(&session, "echo err >&2; exit 3"),
        ExecOutcome::Closed {
            exit_status: Some(3),
            stdout: Some(String::new()),
            stderr: Some("err\n".into()),
        },
    );
    check_login(session);
    assert_eq!(*hooks.reads.lock().unwrap(), [Hop::Target]);
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn wrong_password_is_auth_failed() {
    let hooks = Hooks::new(|| Credential::Password(var("MOKE_SSH_IT_PASS") + "-wrong"));
    assert_eq!(
        hooks.connect("MOKE_SSH_IT", None).err(),
        Some(SshError::AuthFailed)
    );
    assert_eq!(*hooks.reads.lock().unwrap(), [Hop::Target]);
}

#[test]
#[ignore = "needs a keyboard-interactive-only MOKE_SSH_IT_KI"]
fn keyboard_interactive_uses_the_same_password() {
    let hooks = Hooks::password();
    check_login(hooks.connect("MOKE_SSH_IT_KI", None).unwrap());
    assert_eq!(*hooks.reads.lock().unwrap(), [Hop::Target]);
}

#[test]
#[ignore = "needs MOKE_SSH_IT_ED25519 and MOKE_SSH_IT_RSA key paths and MOKE_SSH_IT_PASSPHRASE"]
fn encrypted_private_keys() {
    fn key(name: &str) -> Credential {
        Credential::Key {
            pem: std::fs::read_to_string(var(name)).unwrap(),
            passphrase: Some(var("MOKE_SSH_IT_PASSPHRASE")),
        }
    }
    let ed = Hooks::new(|| key("MOKE_SSH_IT_ED25519"));
    let rsa = Hooks::new(|| key("MOKE_SSH_IT_RSA"));
    for hooks in [ed, rsa] {
        check_login(hooks.connect("MOKE_SSH_IT", None).unwrap());
    }
}

#[test]
#[ignore = "needs MOKE_SSH_IT_KEYS with the corpus public keys and ssh-dss enabled"]
fn imported_keys_authenticate_on_the_session_path() {
    fn key(file: &str) -> Credential {
        let dir =
            std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/keys/corpus");
        Credential::Key {
            pem: std::fs::read_to_string(dir.join(file)).unwrap(),
            passphrase: Some("pw-test".to_owned()),
        }
    }
    for hooks in [
        Hooks::new(|| key("ppk3-rsa2048-enc")),
        Hooks::new(|| key("ppk2-rsa2048-enc")),
        Hooks::new(|| key("pem-dsa-enc")),
        Hooks::new(|| key("ossh-ed25519-enc")),
    ] {
        check_login(hooks.connect("MOKE_SSH_IT_KEYS", None).unwrap());
        assert_eq!(*hooks.reads.lock().unwrap(), [Hop::Target]);
    }
}

#[test]
#[ignore = "needs MOKE_SSH_IT and MOKE_SSH_IT_JUMP with different host keys"]
fn changed_host_key_stops_before_credentials() {
    let hooks = Hooks::password();
    check_login(hooks.connect("MOKE_SSH_IT", None).unwrap());
    let err = hooks.connect("MOKE_SSH_IT_JUMP", None).err();
    assert_eq!(err, Some(SshError::HostKeyChanged));
    assert_eq!(*hooks.reads.lock().unwrap(), [Hop::Target]);
}

#[test]
#[ignore = "needs MOKE_SSH_IT_JUMP and MOKE_SSH_IT_BEHIND"]
fn jump_authenticates_each_hop_once() {
    let hooks = Hooks::password();
    check_login(
        hooks
            .connect("MOKE_SSH_IT_BEHIND", Some("MOKE_SSH_IT_JUMP"))
            .unwrap(),
    );
    assert_eq!(*hooks.reads.lock().unwrap(), [Hop::Jump, Hop::Target]);
}

#[test]
#[ignore = "needs MOKE_SSH_IT_LEGACY limited to group14-sha1, aes128-cbc and hmac-sha1"]
fn legacy_server_accepts_a_command() {
    let session = Hooks::password()
        .connect("MOKE_SSH_IT_LEGACY", None)
        .unwrap();
    assert_eq!(session.kex_algorithm(), Some("diffie-hellman-group14-sha1"));
    check_login(session);
}

#[test]
#[ignore = "needs MOKE_SSH_IT_MLKEM"]
fn negotiated_hybrid_key_exchange() {
    let session = Hooks::password()
        .connect("MOKE_SSH_IT_MLKEM", None)
        .unwrap();
    assert_eq!(session.kex_algorithm(), Some("mlkem768x25519-sha256"));
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn commands_are_bounded_and_single_use() {
    let session = Hooks::password().connect("MOKE_SSH_IT", None).unwrap();
    let overflow = run(&session, "head -c 262145 /dev/zero; echo err >&2");
    assert_eq!(
        overflow,
        ExecOutcome::Closed {
            exit_status: Some(0),
            stdout: None,
            stderr: Some("err\n".into()),
        }
    );
    let invalid = run(&session, "printf '\\377'; head -c 262145 /dev/zero >&2");
    assert_eq!(
        invalid,
        ExecOutcome::Closed {
            exit_status: Some(0),
            stdout: None,
            stderr: None,
        }
    );
    let channel = block_on(session.open_exec()).unwrap();
    let late = block_on(channel.run("sleep 2", Duration::from_millis(50), false)).unwrap();
    assert_eq!(late, ExecOutcome::StillOpen);
    assert!(block_on(channel.run("echo retry", Duration::from_secs(1), false)).is_err());
    check_login(session);
}
