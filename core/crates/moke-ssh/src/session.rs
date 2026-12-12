// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A single authenticated SSH connection.
//!
//! Direct TCP and password authentication only; network dialing, jump hosts, key and
//! approval-based authentication and cancellation build on this type.

use std::sync::Arc;
use std::time::Duration;

use russh::client::{self, Handle};
use russh::keys::PublicKeyOrCertificate;
use russh::{ChannelMsg, Disconnect};
use tokio::net::TcpStream;
use tokio::time::timeout;

use crate::error::{IoKind, SshError};
use crate::hostkey::{HostKeyInfo, HostKeyVerdict, HostKeyVerifier};

/// Where to connect and as whom.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    pub host: String,
    pub port: u16,
    pub user: String,
}

/// Authentication material, read at handshake time.
pub enum Credential {
    Password(String),
}

/// Connection timing.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ConnectOptions {
    /// Name resolution plus TCP connect.
    pub connect_timeout: Duration,
    /// SSH handshake, host key decision and authentication.
    pub handshake_timeout: Duration,
    /// Keepalive request interval once connected.
    pub keepalive_interval: Duration,
}

impl Default for ConnectOptions {
    fn default() -> Self {
        Self {
            connect_timeout: Duration::from_secs(15),
            handshake_timeout: Duration::from_secs(30),
            keepalive_interval: Duration::from_secs(30),
        }
    }
}

/// Result of a finished remote command.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExecOutput {
    /// `None` when the server closed the channel without reporting a status.
    pub exit_status: Option<u32>,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
}

struct ClientHandler {
    verifier: Arc<dyn HostKeyVerifier>,
}

impl client::Handler for ClientHandler {
    type Error = SshError;

    async fn check_server_key(&mut self, key: &PublicKeyOrCertificate) -> Result<bool, SshError> {
        let info = HostKeyInfo::from_server_key(key);
        let verifier = Arc::clone(&self.verifier);
        let verdict = tokio::task::spawn_blocking(move || verifier.verify(&info))
            .await
            .map_err(|_| SshError::Callback)?;
        match verdict {
            HostKeyVerdict::Trust => Ok(true),
            HostKeyVerdict::Reject => Err(SshError::HostKeyRejected),
            HostKeyVerdict::Changed => Err(SshError::HostKeyChanged),
        }
    }
}

fn client_config(options: &ConnectOptions) -> client::Config {
    client::Config {
        keepalive_interval: Some(options.keepalive_interval),
        // Keepalives are sent but a missing reply never ends the session.
        keepalive_max: 0,
        nodelay: true,
        ..Default::default()
    }
}

async fn dial(host: &str, port: u16) -> Result<TcpStream, SshError> {
    let addrs: Vec<_> = tokio::net::lookup_host((host, port))
        .await
        .map_err(|_| SshError::Io {
            kind: IoKind::UnknownHost,
        })?
        .collect();
    let mut last = SshError::Io {
        kind: IoKind::UnknownHost,
    };
    for addr in addrs {
        match TcpStream::connect(addr).await {
            Ok(stream) => return Ok(stream),
            Err(e) => last = e.into(),
        }
    }
    Err(last)
}

/// An authenticated connection. Dropping it closes the transport.
pub struct SshSession {
    handle: Handle<ClientHandler>,
}

impl SshSession {
    /// Connects directly over TCP, verifies the host key and authenticates.
    pub async fn connect(
        target: &Target,
        credential: Credential,
        verifier: Arc<dyn HostKeyVerifier>,
        options: &ConnectOptions,
    ) -> Result<Self, SshError> {
        let stream = timeout(options.connect_timeout, dial(&target.host, target.port)).await??;
        let config = Arc::new(client_config(options));
        let handler = ClientHandler { verifier };
        timeout(options.handshake_timeout, async move {
            let mut handle = client::connect_stream(config, stream, handler).await?;
            let Credential::Password(password) = credential;
            let auth = handle
                .authenticate_password(target.user.as_str(), password)
                .await?;
            if !auth.success() {
                return Err(SshError::AuthFailed);
            }
            Ok(Self { handle })
        })
        .await?
    }

    /// Runs `command` on a new channel and collects its output until the channel closes.
    pub async fn exec(&self, command: &str) -> Result<ExecOutput, SshError> {
        let mut channel = self.handle.channel_open_session().await?;
        channel.exec(true, command).await?;
        let mut out = ExecOutput {
            exit_status: None,
            stdout: Vec::new(),
            stderr: Vec::new(),
        };
        while let Some(msg) = channel.wait().await {
            match msg {
                ChannelMsg::Data { data } => out.stdout.extend_from_slice(&data),
                ChannelMsg::ExtendedData { data, ext: 1 } => out.stderr.extend_from_slice(&data),
                ChannelMsg::ExitStatus { exit_status } => out.exit_status = Some(exit_status),
                ChannelMsg::Failure => return Err(SshError::protocol("exec request refused")),
                _ => {}
            }
        }
        Ok(out)
    }

    /// Whether the transport has ended.
    pub fn is_closed(&self) -> bool {
        self.handle.is_closed()
    }

    /// Sends a disconnect; errors are ignored because the session is being discarded.
    pub async fn close(&self) {
        let _ = self
            .handle
            .disconnect(Disconnect::ByApplication, "", "en")
            .await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::runtime::block_on;

    struct Never;

    impl HostKeyVerifier for Never {
        fn verify(&self, _: &HostKeyInfo) -> HostKeyVerdict {
            unreachable!("no handshake should take place")
        }
    }

    fn connect_to(host: &str, port: u16) -> Result<SshSession, SshError> {
        let target = Target {
            host: host.into(),
            port,
            user: "nobody".into(),
        };
        block_on(SshSession::connect(
            &target,
            Credential::Password(String::new()),
            Arc::new(Never),
            &ConnectOptions::default(),
        ))
    }

    #[test]
    fn closed_port_is_refused() {
        // Bind then drop to obtain a local port with no listener.
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        assert_eq!(
            connect_to("127.0.0.1", port).err(),
            Some(SshError::Io {
                kind: IoKind::Refused
            })
        );
    }

    #[test]
    fn unresolvable_name_is_unknown_host() {
        assert_eq!(
            connect_to("name.invalid", 22).err(),
            Some(SshError::Io {
                kind: IoKind::UnknownHost
            })
        );
    }

    #[test]
    fn non_ssh_peer_is_a_protocol_error() {
        use std::io::Write;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let _ = socket.write_all(b"HTTP/1.1 400 Bad Request\r\n\r\n");
        });
        let err = connect_to("127.0.0.1", port).err().unwrap();
        server.join().unwrap();
        assert!(
            matches!(err, SshError::Protocol { .. } | SshError::Io { .. }),
            "{err:?}"
        );
    }
}
