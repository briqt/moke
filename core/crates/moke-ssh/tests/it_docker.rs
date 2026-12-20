// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Use disposable servers with distinct host keys. Set MOKE_SSH_IT to host:port,
//! MOKE_SSH_IT_USER and MOKE_SSH_IT_PASS to the test credentials, then run
//! `cargo test -p moke-ssh --test it_docker -- --ignored`. Additional endpoints
//! use the same credentials. BEHIND is the address as seen from JUMP.

mod common;
use common::block_on;
use moke_ssh::DialTicket;
use moke_ssh::hooks::{AsyncHooks, GatewayLease, Hook};

use std::sync::{Arc, Mutex};
use std::time::Duration;

use moke_ssh::{
    ConnectOptions, Credential, ExecOutcome, Hop, HostKeyInfo, HostKeyVerdict, SshConnect,
    SshError, SshSession, Target,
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
        let connect = SshConnect::with_provider(
            endpoint(host),
            jump.map(endpoint),
            ConnectOptions::default(),
            self.clone(),
        );
        block_on(connect.connect(common::executor()))
    }
}

impl AsyncHooks for Hooks {
    fn before_dial(&self, _: Hop) -> Hook<()> {
        Box::pin(async { Ok(()) })
    }
    fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
        Box::pin(async { Ok(None) })
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        unreachable!()
    }
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict> {
        assert!(key.fingerprint().starts_with("SHA256:"));
        if hop == Hop::Target
            && self
                .pinned
                .lock()
                .unwrap()
                .get_or_insert_with(|| key.clone())
                != &key
        {
            return Box::pin(async { Ok(HostKeyVerdict::Changed) });
        }
        Box::pin(async { Ok(HostKeyVerdict::Trust) })
    }
    fn credentials(&self, hop: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        self.reads.lock().unwrap().push(hop);
        Box::pin(std::future::ready(Ok((self.credential)())))
    }
    fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
        Box::pin(async { Ok(()) })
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
    assert!(block_on(session.ping()));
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
    assert!(!block_on(session.ping()));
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
#[ignore = "needs MOKE_SSH_IT_ED25519 authorized on both JUMP and BEHIND"]
fn shared_jump_key_still_checks_credentials_at_each_hop() {
    let hooks = Hooks::new(|| Credential::Key {
        pem: std::fs::read_to_string(var("MOKE_SSH_IT_ED25519")).unwrap(),
        passphrase: Some(var("MOKE_SSH_IT_PASSPHRASE")),
    });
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
    // Expire with output in flight, then immediately reuse the same session.
    let late = block_on(channel.run(
        "head -c 67108864 /dev/zero; sleep 2",
        Duration::from_millis(100),
        false,
    ))
    .unwrap();
    assert_eq!(late, ExecOutcome::StillOpen);
    assert!(block_on(channel.run("echo retry", Duration::from_secs(1), false)).is_err());
    check_login(session);
}

const PTY: moke_ssh::Pty = moke_ssh::Pty {
    cols: 80,
    rows: 24,
    px: 800,
    py: 480,
};

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn pty_resize_input_exit_and_login_shell() {
    use moke_ssh::ChannelRead;
    let session = Hooks::password().connect("MOKE_SSH_IT", None).unwrap();
    block_on(async {
        tokio::time::timeout(Duration::from_secs(10), async {
            let command =
                "echo \"$TERM\"; stty size; read v; printf '[%s]' \"$v\"; stty size; exit 37";
            let shell = session.open_shell(PTY, Some(command)).await.unwrap();
            let mut output = Vec::new();
            let mut resized = false;
            loop {
                match shell.read(5).await.unwrap() {
                    ChannelRead::Data(data) => {
                        assert!(!data.is_empty() && data.len() <= 5);
                        output.extend_from_slice(&data);
                        if !resized && output.windows(5).any(|s| s == b"24 80") {
                            shell
                                .resize(moke_ssh::Pty {
                                    cols: 97,
                                    rows: 35,
                                    px: 970,
                                    py: 700,
                                })
                                .await
                                .unwrap();
                            shell.write(b"received\r").await.unwrap();
                            resized = true;
                        }
                    }
                    ChannelRead::Eof { exit_status } => {
                        assert_eq!(exit_status, Some(37));
                        break;
                    }
                }
            }
            let output = String::from_utf8(output).unwrap();
            assert!(output.contains("xterm-256color"));
            assert!(output.contains("[received]35 97"), "{output:?}");
            shell.close();
            let login = session.open_shell(PTY, None).await.unwrap();
            login.write(b"exit 12\r").await.unwrap();
            while let ChannelRead::Data(_) = login.read(8192).await.unwrap() {}
            assert_eq!(
                login.read(1).await.unwrap(),
                ChannelRead::Eof {
                    exit_status: Some(12)
                }
            );
        })
        .await
        .unwrap();
    });
    check_login(session);
}

async fn http(session: &SshSession) {
    use moke_ssh::ChannelRead;
    let server = endpoint("MOKE_SSH_IT_TUNNEL");
    let tunnel = session
        .open_direct_tcpip(&server.host, server.port)
        .await
        .unwrap();
    tunnel.write(b"GET / HTTP/1.0\r\n\r\n").await.unwrap();
    tunnel.shutdown_write().await.unwrap();
    let mut output = Vec::new();
    while let ChannelRead::Data(data) = tunnel.read(4096).await.unwrap() {
        output.extend_from_slice(&data);
    }
    assert!(output.starts_with(b"HTTP/1."));
    assert!(output.windows(5).any(|w| w == b" 200 "));
    tunnel.close();
}

#[test]
#[ignore = "needs MOKE_SSH_IT and an HTTP server reachable from it at MOKE_SSH_IT_TUNNEL"]
fn same_connection_forwards_during_terminal_output() {
    use moke_ssh::ChannelRead;
    let session = Hooks::password().connect("MOKE_SSH_IT", None).unwrap();
    block_on(async {
        tokio::time::timeout(Duration::from_secs(60), async {
            // A burst can sit entirely in the terminal's buffer while another
            // channel receives a reply on this very connection.
            let slow = session
                .open_shell(PTY, Some("head -c 786432 /dev/zero"))
                .await
                .unwrap();
            tokio::time::sleep(Duration::from_millis(150)).await;
            http(&session).await;
            let mut count = 0;
            while let ChannelRead::Data(data) = slow.read(4096).await.unwrap() {
                count += data.len();
            }
            assert_eq!(count, 786432);

            let shell = session
                .open_shell(PTY, Some("head -c 104857600 /dev/zero"))
                .await
                .unwrap();
            let ChannelRead::Data(first) = shell.read(8192).await.unwrap() else {
                panic!("early EOF")
            };
            let drain = async {
                let mut count = first.len();
                while let ChannelRead::Data(data) = shell.read(32768).await.unwrap() {
                    assert!(data.iter().all(|b| *b == 0));
                    count += data.len();
                    if count % (1024 * 1024) == 0 {
                        tokio::time::sleep(Duration::from_millis(2)).await;
                    }
                }
                assert_eq!(count, 104857600);
            };
            tokio::join!(drain, http(&session));
            http(&session).await;
        })
        .await
        .unwrap();
    });
    check_login(session);
}
