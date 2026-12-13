// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Authentication starts only after the server's key has been accepted.

use std::sync::Arc;
use std::time::Duration;

use russh::MethodKind;
use russh::client::{AuthResult, Handle, Handler, KeyboardInteractiveAuthResponse as Challenge};
use russh::keys::PrivateKeyWithHashAlg;
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::{Credential, SshError, TailscaleAuthKind};

const APPROVAL_TIMEOUT: Duration = Duration::from_secs(300);

pub(crate) async fn authenticate<H: Handler>(
    handle: &mut Handle<H>,
    user: &str,
    credential: Credential,
    auth_timeout: Duration,
) -> Result<(), SshError> {
    match credential {
        Credential::Password(password) => {
            timeout(auth_timeout, authenticate_password(handle, user, password)).await?
        }
        Credential::Key { pem, passphrase } => {
            // Bounded local key derivation must not consume the peer's response time.
            let pem = Zeroizing::new(pem);
            let passphrase = Zeroizing::new(passphrase);
            let key = tokio::task::spawn_blocking(move || {
                crate::keys::load_private_key(&pem, passphrase.as_deref())
            })
            .await
            .map_err(|_| SshError::AuthFailed)?
            .map_err(|_| SshError::AuthFailed)?;
            timeout(auth_timeout, async {
                let hash = if key.algorithm().is_rsa() {
                    handle.best_supported_rsa_hash().await?.flatten()
                } else {
                    None
                };
                let key = PrivateKeyWithHashAlg::new(Arc::new(key), hash);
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
    loop {
        match request {
            Challenge::Success => return Ok(()),
            Challenge::Failure { .. } => return Err(SshError::AuthFailed),
            Challenge::InfoRequest { prompts, .. } => {
                let answers = prompts
                    .into_iter()
                    .map(|p| {
                        if password_prompt(&p.prompt, p.echo) {
                            password.clone()
                        } else {
                            String::new()
                        }
                    })
                    .collect();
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
mod tests {
    use super::*;
    use crate::{IoKind, runtime::block_on};
    use russh::{client, keys::PublicKeyOrCertificate, server};
    use ssh_key::private::Ed25519Keypair;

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
            // A wrong passphrase is a local failure even if the network budget is zero.
            assert_eq!(
                authenticate(&mut client, "user", credential("wrong"), Duration::ZERO).await,
                Err(SshError::AuthFailed)
            );
            // A valid key still has to meet the peer's response deadline.
            assert_eq!(
                authenticate(
                    &mut client,
                    "user",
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
