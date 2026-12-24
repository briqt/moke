// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Authentication starts only after the server's key has been accepted.

use std::sync::Arc;
use std::time::Duration;

use crate::runtime::SshExecutor;
use aws_lc_rs::{constant_time, hmac, rand};
use russh::MethodKind;
use russh::client::{AuthResult, Handle, Handler, KeyboardInteractiveAuthResponse as Challenge};
use russh::keys::{PrivateKey, PrivateKeyWithHashAlg};
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::{Credential, Hop, IoKind, SshError, TailscaleAuthKind, session::Stop};

const APPROVAL_TIMEOUT: Duration = Duration::from_secs(300);
/// How many rounds of one conversation the saved password answers. A server
/// may ask for it twice; one that still asks after that does not take it, and
/// may lock the account or the address for trying on.
const PASSWORD_ROUNDS: usize = 2;
/// How many rounds of one conversation may ask something. Rounds that only
/// tell something do not count: a server may send them while it waits for an
/// approval, and the time for signing in limits them.
const QUESTION_ROUNDS: usize = 32;

/// Lives only on the connection attempt, never on the authenticated session.
pub(crate) struct Authentication {
    pub(crate) executor: SshExecutor,
    stop: Stop,
    disconnected: Stop,
    jump_key: Option<JumpKey>,
}

struct JumpKey {
    key: Arc<PrivateKey>,
    secret: hmac::Key,
    tag: hmac::Tag,
}

// Compare both inputs without retaining the PEM or the passphrase between hops.
// A fresh secret makes the tag usable only within this one attempt.
fn key_tag(secret: &hmac::Key, pem: &str, passphrase: &str) -> hmac::Tag {
    let mut mac = hmac::Context::with_key(secret);
    mac.update(&(pem.len() as u64).to_be_bytes());
    mac.update(pem.as_bytes());
    mac.update(passphrase.as_bytes());
    mac.sign()
}

fn check_active(stop: &Stop, disconnected: &Stop) -> Result<(), SshError> {
    if stop.stopped() {
        Err(SshError::Cancelled)
    } else if disconnected.stopped() {
        Err(SshError::Io {
            kind: IoKind::Reset,
        })
    } else {
        Ok(())
    }
}

impl Authentication {
    pub(crate) fn new(executor: SshExecutor, stop: Stop, disconnected: Stop) -> Self {
        Self {
            executor,
            stop,
            disconnected,
            jump_key: None,
        }
    }

    async fn derive<T: Send + 'static>(
        &self,
        encrypted: bool,
        work: impl FnOnce() -> Result<T, SshError> + Send + 'static,
    ) -> Result<T, SshError> {
        let stop = self.stop.clone();
        let disconnected = self.disconnected.clone();
        let derive = async move {
            let permit = if encrypted {
                Some(
                    self.executor
                        .derivation()
                        .acquire_owned()
                        .await
                        .map_err(|_| SshError::Cancelled)?,
                )
            } else {
                None
            };
            self.executor
                .blocking(move || {
                    let _permit = permit;
                    // Cancellation can race both the permit and the blocking pool's queue.
                    check_active(&stop, &disconnected)?;
                    work()
                })
                .await
                .map_err(|_| SshError::AuthFailed)?
        };
        tokio::select! {
            biased;
            _ = self.stop.cancelled() => Err(SshError::Cancelled),
            _ = self.disconnected.cancelled() => Err(SshError::Io { kind: IoKind::Reset }),
            result = derive => result,
        }
    }

    async fn load(
        &mut self,
        hop: Hop,
        pem: String,
        passphrase: Option<String>,
    ) -> Result<Arc<PrivateKey>, SshError> {
        let pem = Zeroizing::new(pem);
        let passphrase = Zeroizing::new(passphrase.unwrap_or_default());
        check_active(&self.stop, &self.disconnected)?;
        if let Some(jump) = self.jump_key.take() {
            let current = key_tag(&jump.secret, &pem, &passphrase);
            if constant_time::verify_slices_are_equal(current.as_ref(), jump.tag.as_ref()).is_ok() {
                return Ok(jump.key);
            }
        }
        let tag = if hop == Hop::Jump {
            let secret = hmac::Key::generate(hmac::HMAC_SHA256, &rand::SystemRandom::new())
                .map_err(|_| SshError::AuthFailed)?;
            let tag = key_tag(&secret, &pem, &passphrase);
            Some((secret, tag))
        } else {
            None
        };
        let key = self
            .derive(crate::keys::is_encrypted(&pem), move || {
                crate::keys::load_private_key(&pem, Some(&passphrase))
                    .map(Arc::new)
                    .map_err(|_| SshError::AuthFailed)
            })
            .await?;
        if let Some((secret, tag)) = tag {
            self.jump_key = Some(JumpKey {
                key: key.clone(),
                secret,
                tag,
            });
        }
        Ok(key)
    }

    pub(crate) async fn authenticate<H: Handler>(
        &mut self,
        handle: &mut Handle<H>,
        user: &str,
        hop: Hop,
        credential: Credential,
        auth_timeout: Duration,
    ) -> Result<(), SshError> {
        if !matches!(credential, Credential::Key { .. }) {
            self.jump_key = None;
        }
        match credential {
            Credential::Password(password) => {
                timeout(auth_timeout, authenticate_password(handle, user, password)).await?
            }
            Credential::Key { pem, passphrase } => {
                // Bounded local key derivation must not consume the peer's response time.
                let key = self.load(hop, pem, passphrase).await?;
                check_active(&self.stop, &self.disconnected)?;
                timeout(auth_timeout, async {
                    let hash = if key.algorithm().is_rsa() {
                        handle.best_supported_rsa_hash().await?.flatten()
                    } else {
                        None
                    };
                    let key = PrivateKeyWithHashAlg::new(key, hash);
                    match handle.authenticate_publickey(user, key).await? {
                        AuthResult::Success => Ok(()),
                        AuthResult::Failure { .. } => Err(SshError::AuthFailed),
                    }
                })
                .await?
            }
            Credential::None => {
                // The approval banner and disconnect text can contain a private link.
                let kind = match timeout(APPROVAL_TIMEOUT, handle.authenticate_none(user)).await {
                    Ok(Ok(AuthResult::Success)) => return Ok(()),
                    Ok(_) => TailscaleAuthKind::Rejected,
                    Err(_) => TailscaleAuthKind::TimedOut,
                };
                Err(SshError::TailscaleAuth {
                    kind,
                    detail: String::new(),
                })
            }
        }
    }
}

async fn authenticate_password<H: Handler>(
    handle: &mut Handle<H>,
    user: &str,
    password: String,
) -> Result<(), SshError> {
    match handle
        .authenticate_password(user, password.as_str())
        .await?
    {
        AuthResult::Success => return Ok(()),
        AuthResult::Failure {
            remaining_methods, ..
        } if remaining_methods.contains(&MethodKind::KeyboardInteractive) => {}
        AuthResult::Failure { .. } => return Err(SshError::AuthFailed),
    }
    let mut request = handle
        .authenticate_keyboard_interactive_start(user, None)
        .await?;
    let (mut password_rounds, mut question_rounds) = (0, 0);
    loop {
        match request {
            Challenge::Success => return Ok(()),
            Challenge::Failure { .. } => return Err(SshError::AuthFailed),
            Challenge::InfoRequest { prompts, .. } => {
                let mut asks_password = false;
                let answers: Vec<_> = prompts
                    .into_iter()
                    .map(|p| {
                        if password_prompt(&p.prompt, p.echo) {
                            asks_password = true;
                            password.clone()
                        } else {
                            String::new()
                        }
                    })
                    .collect();
                password_rounds += usize::from(asks_password);
                question_rounds += usize::from(!answers.is_empty());
                if password_rounds > PASSWORD_ROUNDS || question_rounds > QUESTION_ROUNDS {
                    return Err(SshError::AuthFailed);
                }
                request = handle
                    .authenticate_keyboard_interactive_respond(answers)
                    .await?;
            }
        }
    }
}

/// Preserve the existing response policy: hidden prompts matching
/// `.*[pP]assword(?: for .*)?:\s?\z`, with newlines allowed in the prefix.
fn password_prompt(prompt: &str, echo: bool) -> bool {
    if echo {
        return false;
    }
    let prompt = prompt
        .strip_suffix([' ', '\t', '\n', '\r', '\x0b', '\x0c'])
        .unwrap_or(prompt);
    let Some(stem) = prompt.strip_suffix(':') else {
        return false;
    };
    stem.ends_with("Password")
        || stem.ends_with("password")
        || stem.contains("Password for ")
        || stem.contains("password for ")
}

#[cfg(test)]
mod replies;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::runtime::block_on;
    use russh::{client, keys::PublicKeyOrCertificate, server};
    use ssh_key::private::Ed25519Keypair;
    use std::sync::atomic::{AtomicBool, Ordering};

    struct Peer;
    impl client::Handler for Peer {
        type Error = russh::Error;
        async fn check_server_key(
            &mut self,
            _: &PublicKeyOrCertificate,
        ) -> Result<bool, Self::Error> {
            Ok(true)
        }
    }
    impl server::Handler for Peer {
        type Error = russh::Error;
        async fn auth_publickey(
            &mut self,
            _: &str,
            _: server::VerifiedPublicKey<'_>,
        ) -> Result<server::Auth, Self::Error> {
            tokio::time::sleep(Duration::from_millis(100)).await;
            Ok(server::Auth::Accept)
        }
    }

    #[test]
    fn key_decryption_precedes_the_network_deadline() {
        block_on(async {
            let executor = SshExecutor::new(tokio::runtime::Handle::current());
            let (a, b) = tokio::io::duplex(64 * 1024);
            let config = server::Config {
                keys: vec![Ed25519Keypair::from_seed(&[1; 32]).into()],
                ..Default::default()
            };
            let (client, server) = tokio::join!(
                client::connect_stream(Arc::new(client::Config::default()), a, Peer),
                server::run_stream(Arc::new(config), b, Peer),
            );
            let mut client = client.unwrap();
            let server = server.unwrap();
            let credential = |pass: &str| Credential::Key {
                pem: include_str!("../tests/fixtures/keys/corpus/ossh-ed25519-enc").into(),
                passphrase: Some(pass.into()),
            };
            let mut auth = Authentication::new(executor.clone(), Stop::new(), Stop::new());
            // A wrong passphrase is a local failure even if the network budget is zero.
            assert_eq!(
                auth.authenticate(
                    &mut client,
                    "user",
                    Hop::Target,
                    credential("wrong"),
                    Duration::ZERO
                )
                .await,
                Err(SshError::AuthFailed)
            );
            // A valid key still has to meet the peer's response deadline.
            assert_eq!(
                auth.authenticate(
                    &mut client,
                    "user",
                    Hop::Target,
                    credential("pw-test"),
                    Duration::from_millis(10)
                )
                .await,
                Err(SshError::Io {
                    kind: IoKind::Timeout
                })
            );
            drop(client);
            let _ = timeout(Duration::from_secs(3), server).await.unwrap();
        });
    }

    #[test]
    fn cancellation_does_not_release_a_busy_worker_or_run_a_queued_derivation() {
        block_on(async {
            let executor = SshExecutor::new(tokio::runtime::Handle::current());
            let running = Authentication::new(executor.clone(), Stop::new(), Stop::new());
            let cancel = running.stop.clone();
            let (started, entered) = tokio::sync::oneshot::channel();
            let (release, gate) = std::sync::mpsc::channel();
            let worker = tokio::spawn(async move {
                running
                    .derive(true, move || {
                        started.send(()).unwrap();
                        gate.recv_timeout(Duration::from_secs(10)).unwrap();
                        Ok(())
                    })
                    .await
            });
            entered.await.unwrap();
            cancel.cancel();
            assert_eq!(
                timeout(Duration::from_secs(2), worker)
                    .await
                    .unwrap()
                    .unwrap(),
                Err(SshError::Cancelled)
            );
            assert_eq!(executor.derivation().available_permits(), 0);

            let queued = Authentication::new(executor.clone(), Stop::new(), Stop::new());
            let ran = Arc::new(AtomicBool::new(false));
            let observed = ran.clone();
            let pending = queued.derive(true, move || {
                observed.store(true, Ordering::Release);
                Ok(())
            });
            tokio::pin!(pending);
            assert!(
                timeout(Duration::from_millis(10), &mut pending)
                    .await
                    .is_err()
            );
            queued.stop.cancel();
            assert_eq!(pending.await, Err(SshError::Cancelled));
            assert_eq!(executor.derivation().available_permits(), 0);
            release.send(()).unwrap();

            let next = Authentication::new(executor.clone(), Stop::new(), Stop::new());
            next.derive(true, || Ok(())).await.unwrap();
            assert!(!ran.load(Ordering::Acquire));
            next.disconnected.cancel();
            assert_eq!(
                next.derive(true, || Ok(())).await,
                Err(SshError::Io {
                    kind: IoKind::Reset
                })
            );
        });
    }

    #[test]
    fn plain_keys_do_not_wait_for_an_encrypted_key_derivation() {
        block_on(async {
            let executor = SshExecutor::new(tokio::runtime::Handle::current());
            let _busy = executor.derivation().acquire_owned().await.unwrap();
            let mut auth = Authentication::new(executor.clone(), Stop::new(), Stop::new());
            for pem in [
                include_str!("../tests/fixtures/keys/corpus/ossh-ed25519-plain"),
                include_str!("../tests/fixtures/keys/corpus/ppk3-ed25519-plain"),
                include_str!("../tests/fixtures/keys/corpus/p8-ecdsa384-plain"),
                include_str!("../tests/fixtures/keys/corpus/pem-rsa2048-plain"),
            ] {
                timeout(
                    Duration::from_secs(2),
                    auth.load(Hop::Target, pem.into(), Some("unused".into())),
                )
                .await
                .expect("plain key waited for a derivation permit")
                .unwrap();
            }

            let encrypted = include_str!("../tests/fixtures/keys/corpus/ppk3-ed25519-enc");
            let shadowed = format!("{encrypted}\nencryption: none");
            assert!(crate::keys::is_encrypted(&shadowed));
            let pending = auth.load(Hop::Target, shadowed, Some("pw-test".into()));
            tokio::pin!(pending);
            assert!(
                timeout(Duration::from_millis(30), &mut pending)
                    .await
                    .is_err()
            );
            assert_eq!(executor.derivation().available_permits(), 0);
        });
    }

    #[test]
    fn jump_key_is_reused_once_only_for_identical_credentials() {
        block_on(async {
            let executor = SshExecutor::new(tokio::runtime::Handle::current());
            let pem = include_str!("../tests/fixtures/keys/corpus/ppk2-ed25519-enc");
            let pass = || Some("pw-test".to_owned());
            let mut auth = Authentication::new(executor.clone(), Stop::new(), Stop::new());
            let jump = auth.load(Hop::Jump, pem.into(), pass()).await.unwrap();
            let target = auth.load(Hop::Target, pem.into(), pass()).await.unwrap();
            assert!(Arc::ptr_eq(&jump, &target));
            assert!(auth.jump_key.is_none());

            let next = auth.load(Hop::Jump, pem.into(), pass()).await.unwrap();
            assert!(!Arc::ptr_eq(&jump, &next));
            assert_eq!(
                auth.load(Hop::Target, pem.into(), Some("wrong".into()))
                    .await
                    .err(),
                Some(SshError::AuthFailed)
            );
            assert!(auth.jump_key.is_none());

            let jump = auth.load(Hop::Jump, pem.into(), pass()).await.unwrap();
            let other = include_str!("../tests/fixtures/keys/corpus/pem-rsa2048-enc");
            let target = auth.load(Hop::Target, other.into(), pass()).await.unwrap();
            assert_ne!(jump.public_key(), target.public_key());
            assert!(auth.jump_key.is_none());
        });
    }

    #[test]
    fn password_only_answers_matching_hidden_prompts() {
        for prompt in [
            "Password: ",
            "password:",
            "login password for user:\t",
            "x\nPassword:",
        ] {
            assert!(password_prompt(prompt, false), "{prompt:?}");
            assert!(!password_prompt(prompt, true));
        }
        for prompt in [
            "",
            "password",
            "PASSWORD:",
            "Password:  ",
            "Password for:",
            "OTP:",
            "PIN: ",
        ] {
            assert!(!password_prompt(prompt, false), "{prompt:?}");
        }
    }
}
