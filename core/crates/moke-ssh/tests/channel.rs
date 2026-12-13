// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Scripted channel messages for failure and timing cases independent of system tools.

use std::sync::Arc;
use std::time::Duration;

use moke_ssh::{
    ChannelRead, ConnectOptions, Credential, Hop, HostKeyInfo, HostKeyVerdict, IoKind, Pty,
    SshConnect, SshError, SshHooks, SshSession, Target, runtime::block_on,
};
use russh::{Channel, ChannelId, keys::ssh_key::private::Ed25519Keypair, server};
use tokio::time::timeout;

const PTY: Pty = Pty {
    cols: 80,
    rows: 32,
    px: 720,
    py: 640,
};

struct Peer;

impl SshHooks for Peer {
    fn before_dial(&self, _: Hop) -> Result<(), SshError> {
        Ok(())
    }
    fn verify_host_key(&self, _: Hop, _: &HostKeyInfo) -> Result<HostKeyVerdict, SshError> {
        Ok(HostKeyVerdict::Trust)
    }
    fn credentials(&self, _: Hop) -> Result<Credential, SshError> {
        Ok(Credential::None)
    }
}

#[derive(Default)]
struct Server {
    echo: Option<ChannelId>,
}

impl server::Handler for Server {
    type Error = russh::Error;

    async fn auth_none(&mut self, _: &str) -> Result<server::Auth, Self::Error> {
        Ok(server::Auth::Accept)
    }

    async fn channel_open_session(
        &mut self,
        _: Channel<server::Msg>,
        reply: server::ChannelOpenHandle,
        _: &mut server::Session,
    ) -> Result<(), Self::Error> {
        reply.accept().await;
        Ok(())
    }

    async fn channel_open_direct_tcpip(
        &mut self,
        _: Channel<server::Msg>,
        _: &str,
        _: u32,
        _: &str,
        _: u32,
        reply: server::ChannelOpenHandle,
        _: &mut server::Session,
    ) -> Result<(), Self::Error> {
        reply.accept().await;
        Ok(())
    }

    async fn pty_request(
        &mut self,
        id: ChannelId,
        term: &str,
        cols: u32,
        rows: u32,
        px: u32,
        py: u32,
        _: &[(russh::Pty, u32)],
        session: &mut server::Session,
    ) -> Result<(), Self::Error> {
        if term != "xterm-256color" || (Pty { cols, rows, px, py }) != PTY {
            return session.channel_failure(id);
        }
        session.channel_success(id)
    }

    async fn exec_request(
        &mut self,
        id: ChannelId,
        data: &[u8],
        session: &mut server::Session,
    ) -> Result<(), Self::Error> {
        match data {
            b"exit" => {
                session.data(id, b"early".as_slice())?;
                session.channel_success(id)?;
                session.data(id, b"-late".as_slice())?;
                session.extended_data(id, 1, b"-stderr".as_slice())?;
                session.eof(id)?;
                session.exit_status_request(id, 19)?;
                session.close(id)
            }
            b"eof-first" | b"status-first" => {
                session.channel_success(id)?;
                if data == b"eof-first" {
                    session.eof(id)?;
                    session.exit_status_request(id, 23)
                } else {
                    session.exit_status_request(id, 23)?;
                    session.eof(id)
                }
            }
            b"pending" => session.channel_success(id),
            _ => session.channel_failure(id),
        }
    }

    async fn data(
        &mut self,
        id: ChannelId,
        data: &[u8],
        session: &mut server::Session,
    ) -> Result<(), Self::Error> {
        match data {
            b"disconnect" => session.disconnect(russh::Disconnect::ByApplication, "", "en"),
            b"flood" => session.data(id, vec![0; 3 * 1024 * 1024]),
            b"terminal-flood" => session.data(id, vec![0; 130 * 1024 * 1024]),
            _ => {
                self.echo = Some(id);
                session.data(id, data.to_vec())
            }
        }
    }

    async fn channel_close(
        &mut self,
        id: ChannelId,
        session: &mut server::Session,
    ) -> Result<(), Self::Error> {
        if let Some(echo) = self.echo
            && echo != id
        {
            // A marker is sent only after the blocked channel has been closed
            // by the client and a subsequent server keepalive has been answered.
            let (ping, pong) = tokio::sync::oneshot::channel();
            session.send_ping(ping)?;
            let handle = session.handle();
            tokio::spawn(async move {
                if pong.await.is_ok() {
                    let _ = handle.data(echo, b"pong".as_slice()).await;
                }
            });
        }
        Ok(())
    }
}

fn peer_config() -> Arc<server::Config> {
    Arc::new(server::Config {
        keys: vec![Ed25519Keypair::from_seed(&[2; 32]).into()],
        auth_rejection_time: Duration::ZERO,
        ..Default::default()
    })
}

fn with_session(check: impl AsyncFnOnce(SshSession)) {
    block_on(async {
        timeout(Duration::from_secs(8), async {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = listener.local_addr().unwrap().port();
            let task = tokio::spawn(async move {
                let (socket, _) = listener.accept().await.unwrap();
                let run = server::run_stream(peer_config(), socket, Server::default())
                    .await
                    .unwrap();
                let _ = run.await;
            });
            let session = SshConnect::new(
                Target {
                    host: "127.0.0.1".into(),
                    port,
                    user: "user".into(),
                },
                None,
                ConnectOptions::default(),
                Arc::new(Peer),
            );
            check(session.connect().await.unwrap()).await;
            task.await.unwrap();
        })
        .await
        .unwrap();
    });
}

#[test]
fn shell_requires_pty_and_command_success_and_drains_before_exit() {
    with_session(async |session| {
        let bad = Pty { cols: 1, ..PTY };
        assert!(session.open_shell(bad, Some("exit")).await.is_err());
        assert!(session.open_shell(PTY, Some("refused")).await.is_err());
        let shell = session.open_shell(PTY, Some("exit")).await.unwrap();
        assert!(shell.read(0).await.is_err());
        let mut output = Vec::new();
        loop {
            match shell.read(3).await.unwrap() {
                ChannelRead::Data(data) => output.extend_from_slice(&data),
                ChannelRead::Eof { exit_status } => {
                    assert_eq!(exit_status, Some(19));
                    break;
                }
            }
        }
        assert_eq!(output, b"early-late-stderr");
    });
}

#[test]
fn cancelling_pending_reads_does_not_close_the_other_channel() {
    with_session(async |session| {
        let first = session.open_shell(PTY, Some("pending")).await.unwrap();
        let second = session.open_shell(PTY, Some("pending")).await.unwrap();
        let (read, ()) = tokio::join!(first.read(1), async {
            tokio::task::yield_now().await;
            first.close();
            first.close();
        });
        assert_eq!(read.unwrap_err(), SshError::Cancelled);
        assert!(session.alive());
        let (read, ()) = tokio::join!(second.read(1), async {
            tokio::task::yield_now().await;
            session.close();
        });
        assert_eq!(read.unwrap_err(), SshError::Cancelled);
    });
}

#[test]
fn transport_loss_is_not_channel_eof() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        shell.write(b"disconnect").await.unwrap();
        session.wait_disconnected().await;
        assert!(!session.alive());
        assert_eq!(
            shell.read(1).await.unwrap_err(),
            SshError::Io {
                kind: IoKind::Reset
            }
        );
    });
}

#[test]
fn completed_command_returns_without_waiting_for_channel_close() {
    with_session(async |session| {
        for order in ["status-first", "eof-first"] {
            let shell = session.open_shell(PTY, Some(order)).await.unwrap();
            let exit = timeout(Duration::from_secs(1), shell.read(1))
                .await
                .expect("both EOF and exit status arrived");
            assert_eq!(
                exit.unwrap(),
                ChannelRead::Eof {
                    exit_status: Some(23)
                }
            );
        }
    });
}

#[test]
fn unread_forward_does_not_block_terminal_or_keepalives() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        let tunnel = session.open_direct_tcpip("test", 80).await.unwrap();
        shell.write(b"ready").await.unwrap();
        assert_eq!(
            shell.read(32).await.unwrap(),
            ChannelRead::Data(b"ready".to_vec())
        );

        tunnel.write(b"flood").await.unwrap();
        assert_eq!(
            shell.read(32).await.unwrap(),
            ChannelRead::Data(b"pong".to_vec())
        );
        shell.write(b"input").await.unwrap();
        assert_eq!(
            shell.read(32).await.unwrap(),
            ChannelRead::Data(b"input".to_vec())
        );
        assert_eq!(
            tunnel.read(1).await.unwrap_err(),
            SshError::Io {
                kind: IoKind::Reset
            }
        );
        assert!(session.alive());
    });
}

#[test]
fn unread_terminal_does_not_block_forward_or_keepalives() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        let tunnel = session.open_direct_tcpip("test", 80).await.unwrap();
        tunnel.write(b"ready").await.unwrap();
        assert_eq!(
            tunnel.read(32).await.unwrap(),
            ChannelRead::Data(b"ready".to_vec())
        );

        shell.write(b"terminal-flood").await.unwrap();
        assert_eq!(
            tunnel.read(32).await.unwrap(),
            ChannelRead::Data(b"pong".to_vec())
        );
        tunnel.write(b"input").await.unwrap();
        assert_eq!(
            tunnel.read(32).await.unwrap(),
            ChannelRead::Data(b"input".to_vec())
        );
        assert_eq!(
            shell.read(1).await.unwrap_err(),
            SshError::Io {
                kind: IoKind::Reset
            }
        );
        assert!(session.alive());
    });
}

#[test]
fn closing_a_channel_does_not_end_the_connection_but_closing_the_session_wakes_all_waiters() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        shell.close();
        assert!(
            timeout(Duration::from_millis(50), session.wait_disconnected())
                .await
                .is_err()
        );
        let close = async {
            tokio::task::yield_now().await;
            session.close();
        };
        tokio::join!(
            session.wait_disconnected(),
            session.wait_disconnected(),
            close
        );
        assert!(!session.alive());
        session.wait_disconnected().await;
    });
}

// Run the target SSH endpoint inside the jump server's direct channel. Either
// remote can now disconnect an otherwise idle route on demand.
struct Jump(Option<tokio::sync::oneshot::Sender<server::Handle>>);

impl server::Handler for Jump {
    type Error = russh::Error;

    async fn auth_none(&mut self, _: &str) -> Result<server::Auth, Self::Error> {
        Ok(server::Auth::Accept)
    }

    async fn channel_open_direct_tcpip(
        &mut self,
        channel: Channel<server::Msg>,
        _: &str,
        _: u32,
        _: &str,
        _: u32,
        reply: server::ChannelOpenHandle,
        _: &mut server::Session,
    ) -> Result<(), Self::Error> {
        reply.accept().await;
        let ready = self.0.take().unwrap();
        tokio::spawn(async move {
            let target =
                server::run_stream(peer_config(), channel.into_stream(), Server::default())
                    .await
                    .unwrap();
            let _ = ready.send(target.handle());
            let _ = target.await;
        });
        Ok(())
    }
}

#[test]
fn either_remote_disconnect_wakes_an_idle_route_and_late_waiters() {
    block_on(async {
        for stop_jump in [true, false] {
            timeout(Duration::from_secs(8), async {
                let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
                let hop = Target {
                    host: "127.0.0.1".into(),
                    port: listener.local_addr().unwrap().port(),
                    user: "user".into(),
                };
                let (tx, target_handle) = tokio::sync::oneshot::channel();
                let server = async move {
                    let (socket, _) = listener.accept().await.unwrap();
                    server::run_stream(peer_config(), socket, Jump(Some(tx))).await
                };
                let connect = SshConnect::new(
                    hop.clone(),
                    Some(hop),
                    ConnectOptions::default(),
                    Arc::new(Peer),
                );
                let (jump, session) = tokio::join!(server, connect.connect());
                let jump = jump.unwrap();
                let session = session.unwrap();
                let target = target_handle.await.unwrap();
                assert!(session.alive());
                let disconnect = async {
                    let handle = if stop_jump { jump.handle() } else { target };
                    tokio::task::yield_now().await;
                    handle
                        .disconnect(
                            russh::Disconnect::ByApplication,
                            String::new(),
                            String::new(),
                        )
                        .await
                        .unwrap();
                };
                tokio::join!(session.wait_disconnected(), disconnect);
                assert!(!session.alive());
                session.wait_disconnected().await;
                session.close();
                let _ = jump.await;
            })
            .await
            .unwrap();
        }
    });
}
