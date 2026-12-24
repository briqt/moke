// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Scripted channel messages for failure and timing cases independent of system tools.

mod common;
use common::block_on;
use moke_ssh::DialTicket;
use moke_ssh::hooks::{AsyncHooks, Expecting, GatewayLease, Hook};

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use moke_ssh::{
    ChannelRead, ConnectOptions, Credential, Hop, HostKeyInfo, HostKeyVerdict, HostKeys, IoKind,
    Pty, SshConnect, SshError, SshSession, Target,
};
use russh::{Channel, ChannelId, keys::ssh_key::private::Ed25519Keypair, server};
use tokio::time::timeout;

const PTY: Pty = Pty {
    cols: 80,
    rows: 32,
    px: 720,
    py: 640,
};

const MIB: usize = 1024 * 1024;
const BLOCK: usize = 32 * 1024;
const FORWARD_BURST: usize = 12 * MIB;
const SHELL_BURST: usize = 32 * MIB;

fn burst(session: &mut server::Session, id: ChannelId, len: usize) -> Result<(), russh::Error> {
    for block in 0..len / BLOCK {
        session.data(id, vec![(block % 251) as u8; BLOCK])?;
    }
    Ok(())
}

fn verify_chunk(chunk: ChannelRead, count: &mut usize) {
    let ChannelRead::Data(data) = chunk else {
        panic!("unexpected EOF")
    };
    assert!(!data.is_empty());
    let mut remaining = data.as_slice();
    while !remaining.is_empty() {
        let n = remaining.len().min(BLOCK - *count % BLOCK);
        let expected = (*count / BLOCK % 251) as u8;
        assert!(
            remaining[..n].iter().all(|&b| b == expected),
            "wrong bytes at {}",
            *count
        );
        remaining = &remaining[n..];
        *count += n;
    }
}

struct Peer;

impl AsyncHooks for Peer {
    fn before_dial(&self, _: Hop) -> Hook<()> {
        Box::pin(async { Ok(()) })
    }
    fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
        Box::pin(async { Ok(None) })
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        unreachable!()
    }
    fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
        Box::pin(async { Ok(HostKeyVerdict::Trust) })
    }
    fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        Box::pin(async { Ok(Credential::None) })
    }
    fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
        Box::pin(async { Ok(()) })
    }
}

#[derive(Default)]
struct Server {
    echo: Option<ChannelId>,
    controls: Option<Arc<Credits>>,
    /// Whether the opens for commands never get a reply.
    silent: bool,
    /// How many channels it grants for a terminal or a command, if not any
    /// number. It refuses further ones, or leaves them unanswered if `silent`.
    grants: Option<usize>,
    /// Forwarding opens to `unanswered` and silent ones, without a reply.
    unanswered: Vec<server::ChannelOpenHandle>,
    /// How each request for a subsystem ends, the last one first.
    subsystems: Vec<Subsystem>,
    /// The channel whose menu waits for a choice, whatever is typed.
    menu: Option<ChannelId>,
    /// The channel that is served by version 2.
    old: Option<ChannelId>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Subsystem {
    Refused,
    /// The program that should serve it ends at once.
    Ended,
    /// The login shows its menu instead and waits for a choice.
    Menu,
    /// It speaks version 2.
    Old,
    Lost,
    /// The connection is lost at the first byte.
    LostLater,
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
        let granted = match &mut self.grants {
            Some(left) => {
                let granted = *left > 0;
                *left = left.saturating_sub(1);
                granted
            }
            None => !self.silent,
        };
        if granted {
            reply.accept().await;
        } else if self.silent {
            self.unanswered.push(reply);
        }
        Ok(())
    }

    async fn channel_open_direct_tcpip(
        &mut self,
        channel: Channel<server::Msg>,
        host: &str,
        _: u32,
        _: &str,
        _: u32,
        reply: server::ChannelOpenHandle,
        _: &mut server::Session,
    ) -> Result<(), Self::Error> {
        if host == "unanswered" {
            self.unanswered.push(reply);
            return Ok(());
        }
        if let Some(controls) = &self.controls {
            controls.streams.lock().unwrap().push(channel.id());
        }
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
            b"probe" => {
                session.channel_success(id)?;
                session.data(id, b"yes".as_slice())?;
                session.exit_status_request(id, 0)?;
                session.close(id)
            }
            _ => session.channel_failure(id),
        }
    }

    async fn subsystem_request(
        &mut self,
        id: ChannelId,
        _: &str,
        session: &mut server::Session,
    ) -> Result<(), Self::Error> {
        match self.subsystems.pop().unwrap() {
            Subsystem::Refused => session.channel_failure(id),
            Subsystem::Ended => {
                session.channel_success(id)?;
                session.exit_status_request(id, 127)?;
                session.eof(id)?;
                session.close(id)
            }
            Subsystem::Menu => {
                self.menu = Some(id);
                session.channel_success(id)?;
                session.data(id, b"\r\n 1) web-01\r\n 2) quit\r\nSelect: ".as_slice())
            }
            Subsystem::Old => {
                self.old = Some(id);
                session.channel_success(id)
            }
            Subsystem::Lost => session.disconnect(russh::Disconnect::ByApplication, "", "en"),
            Subsystem::LostLater => session.channel_success(id),
        }
    }

    async fn data(
        &mut self,
        id: ChannelId,
        data: &[u8],
        session: &mut server::Session,
    ) -> Result<(), Self::Error> {
        const SFTP_INIT: &[u8] = &[0, 0, 0, 5, 1, 0, 0, 0, 3];
        match data {
            _ if self.menu == Some(id) => Ok(()),
            SFTP_INIT if self.old == Some(id) => {
                session.data(id, [0, 0, 0, 5, 2, 0, 0, 0, 2].as_slice())
            }
            SFTP_INIT => session.disconnect(russh::Disconnect::ByApplication, "", "en"),
            b"pause" => {
                tokio::time::sleep(Duration::from_secs(11)).await;
                Ok(())
            }
            b"early-eof" | b"early-close" => {
                session.data(id, vec![0x41; 64 * 1024])?;
                if data == b"early-eof" {
                    session.eof(id)?;
                }
                session.close(id)
            }
            b"eof-only" => session.eof(id),
            b"disconnect" => session.disconnect(russh::Disconnect::ByApplication, "", "en"),
            b"flood" => burst(session, id, 18 * MIB),
            b"forward-burst" => burst(session, id, FORWARD_BURST),
            b"terminal-flood" => burst(session, id, SHELL_BURST),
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
    with_server(Server::default(), check);
}

fn with_server(server: Server, check: impl AsyncFnOnce(SshSession)) {
    with_config(peer_config(), server, check);
}

fn with_config(config: Arc<server::Config>, server: Server, check: impl AsyncFnOnce(SshSession)) {
    block_on(async {
        timeout(Duration::from_secs(16), async {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = listener.local_addr().unwrap().port();
            let task = tokio::spawn(async move {
                let (socket, _) = listener.accept().await.unwrap();
                let run = server::run_stream(config, socket, server).await.unwrap();
                let _ = run.await;
            });
            let session = SshConnect::with_provider(
                Target {
                    host: "127.0.0.1".into(),
                    port,
                    user: "user".into(),
                },
                None,
                ConnectOptions::default(),
                Arc::new(Peer),
            );
            check(session.connect(common::executor()).await.unwrap()).await;
            task.await.unwrap();
        })
        .await
        .unwrap();
    });
}

#[test]
fn the_server_that_comes_with_windows_is_known_by_its_name() {
    for (name, console) in [
        ("SSH-2.0-OpenSSH_for_Windows_9.5", true),
        ("SSH-2.0-OpenSSH_9.5", false),
        ("SSH-2.0-OpenSSH_for_WindowsLike_9.5", false),
    ] {
        let config = server::Config {
            server_id: russh::SshId::Standard(name.into()),
            ..Arc::into_inner(peer_config()).unwrap()
        };
        with_config(Arc::new(config), Server::default(), async |session| {
            assert_eq!(session.console_host(), console, "{name}");
            session.close();
        });
    }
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
fn a_silent_route_can_look_alive_but_fails_the_bounded_probe() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        assert!(session.ping().await);
        shell.write(b"pause").await.unwrap();
        let start = std::time::Instant::now();
        assert!(!session.ping().await);
        assert!(start.elapsed() >= Duration::from_secs(10));
        assert!(session.alive());
        session.close();
        assert!(!session.ping().await);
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
fn a_server_without_sftp_is_not_a_lost_connection() {
    for lost in [Subsystem::Lost, Subsystem::LostLater] {
        let server = Server {
            subsystems: vec![
                lost,
                Subsystem::Old,
                Subsystem::Menu,
                Subsystem::Ended,
                Subsystem::Refused,
            ],
            ..Default::default()
        };
        with_server(server, async |session| {
            for case in [
                Subsystem::Refused,
                Subsystem::Ended,
                Subsystem::Menu,
                Subsystem::Old,
            ] {
                let error = session.open_sftp().await.err().unwrap();
                assert_eq!(error, SshError::NoSftp, "{case:?}");
                assert!(session.alive());
            }
            let reset = SshError::Io {
                kind: IoKind::Reset,
            };
            assert_eq!(session.open_sftp().await.err(), Some(reset), "{lost:?}");
        });
    }
}

/// A gateway may grant one channel in all, whatever is done with it, and a menu
/// may never end a command.
#[test]
fn a_terminal_starts_whatever_the_server_does_with_the_probe() {
    let one = |silent| Server {
        silent,
        grants: Some(1),
        ..Default::default()
    };
    for (case, server, probe, answered, waits) in [
        ("answers", Server::default(), "probe", true, false),
        ("refuses the command", Server::default(), "none", false, false),
        ("never ends it", Server::default(), "pending", false, true),
        ("refuses a second channel", one(false), "probe", false, false),
        ("says nothing to it", one(true), "probe", false, true),
    ] {
        with_server(server, async |session| {
            let from = std::time::Instant::now();
            let mut answer = None;
            let shell = session.open_probed_shell(probe, |text| {
                answer = text;
                (PTY, Some("exit".into()))
            });
            let shell = timeout(Duration::from_secs(5), shell)
                .await
                .unwrap_or_else(|_| panic!("{case}: it waits for the probe"))
                .unwrap_or_else(|error| panic!("{case}: {error}"));
            assert_eq!(answer.as_deref(), answered.then_some("yes"), "{case}");
            assert_eq!(from.elapsed() >= Duration::from_secs(3), waits, "{case}");
            let first = shell.read(1024).await.unwrap();
            assert!(matches!(first, ChannelRead::Data(_)), "{case}: {first:?}");
            session.close();
        });
    }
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
fn peer_close_during_upload_keeps_buffered_response_and_accepts_shutdown() {
    with_session(async |session| {
        for request in [b"early-eof".as_slice(), b"early-close"] {
            let stream = session.open_direct_tcpip("test", 80).await.unwrap();
            stream.write(request).await.unwrap();
            // Synchronize with the channel close before consuming the response.
            while stream.write(b"body").await.is_ok() {
                tokio::task::yield_now().await;
            }
            assert!(stream.peer_closed_cleanly());
            stream.shutdown_write().await.unwrap();
            let mut response = Vec::new();
            while let ChannelRead::Data(bytes) = stream.read(4096).await.unwrap() {
                response.extend(bytes);
            }
            assert_eq!(response, vec![0x41; 64 * 1024]);
            stream.finish();
            assert!(session.alive());
        }
    });
}

#[test]
fn a_full_peer_close_is_observable_without_reading_and_end_of_input_is_not() {
    with_session(async |session| {
        let stream = session.open_direct_tcpip("test", 80).await.unwrap();
        stream.write(b"eof-only").await.unwrap();
        while let ChannelRead::Data(_) = stream.read(4096).await.unwrap() {}
        tokio::select! {
            biased;
            _ = stream.closed() => panic!("end of input is not a close"),
            _ = std::future::ready(()) => {}
        }
        stream.write(b"still open").await.unwrap();
        let closing = session.open_direct_tcpip("test", 80).await.unwrap();
        closing.write(b"early-close").await.unwrap();
        closing.closed().await;
        assert!(closing.peer_closed_cleanly());
        let mut response = Vec::new();
        while let ChannelRead::Data(bytes) = closing.read(4096).await.unwrap() {
            response.extend(bytes);
        }
        assert_eq!(response, vec![0x41; 64 * 1024]);
        assert!(session.alive());
    });
}

#[test]
fn lost_transport_does_not_turn_a_failed_upload_into_a_peer_close() {
    with_session(async |session| {
        let stream = session.open_direct_tcpip("test", 80).await.unwrap();
        stream.write(b"disconnect").await.unwrap();
        session.wait_disconnected().await;
        assert!(stream.read(1).await.is_err());
        assert!(!stream.peer_closed_cleanly());
        assert!(stream.shutdown_write().await.is_err());
    });
}

#[test]
fn completed_forward_waits_for_peer_close_after_drop_but_eventually_closes() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        shell.write(b"ready").await.unwrap();
        assert_eq!(
            shell.read(32).await.unwrap(),
            ChannelRead::Data(b"ready".to_vec())
        );
        let stream = session.open_direct_tcpip("test", 80).await.unwrap();
        stream.write(b"eof-only").await.unwrap();
        stream.shutdown_write().await.unwrap();
        assert!(matches!(
            stream.read(32).await.unwrap(),
            ChannelRead::Eof { .. }
        ));
        stream.finish();
        drop(stream);

        // The server sends a marker only when it receives our CLOSE.
        assert!(
            timeout(Duration::from_millis(200), shell.read(32))
                .await
                .is_err()
        );
        assert!(session.ping().await);
        assert_eq!(
            timeout(Duration::from_secs(4), shell.read(32))
                .await
                .unwrap()
                .unwrap(),
            ChannelRead::Data(b"pong".to_vec())
        );
        assert!(session.alive());
    });
}

/// Reports when the holder lets go.
struct Released(Option<tokio::sync::oneshot::Sender<()>>);
impl Drop for Released {
    fn drop(&mut self) {
        let _ = self.0.take().map(|tx| tx.send(()));
    }
}

#[test]
fn a_pending_forward_open_keeps_its_hold_after_the_caller_leaves_until_the_route_ends() {
    with_session(async |session| {
        let (tx, mut released) = tokio::sync::oneshot::channel();
        let mut opening =
            Box::pin(session.open_direct_tcpip_holding("unanswered", 80, Released(Some(tx))));
        // The caller starts the open and stops waiting before any reply.
        tokio::select! {
            biased;
            _ = &mut opening => panic!("the open was never answered"),
            _ = std::future::ready(()) => {}
        }
        drop(opening);
        let answered = session.open_direct_tcpip("test", 80).await.unwrap();
        drop(answered);
        assert!(released.try_recv().is_err());
        session.close();
        timeout(Duration::from_secs(5), released).await.unwrap().unwrap();
    });
}

#[test]
fn a_pending_command_open_keeps_its_hold_after_the_caller_leaves_until_the_route_ends() {
    let server = Server {
        silent: true,
        ..Server::default()
    };
    with_server(server, async |session| {
        let (tx, mut released) = tokio::sync::oneshot::channel();
        let mut opening = Box::pin(session.open_exec_holding(Released(Some(tx))));
        tokio::select! {
            biased;
            _ = &mut opening => panic!("the open was never answered"),
            _ = std::future::ready(()) => {}
        }
        drop(opening);
        // The server has the open by the time it answers this.
        assert!(session.ping().await);
        assert!(released.try_recv().is_err());
        session.close();
        timeout(Duration::from_secs(5), released)
            .await
            .unwrap()
            .unwrap();
    });
}

#[test]
fn unfinished_forward_does_not_wait_for_a_peer_close() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        shell.write(b"ready").await.unwrap();
        assert_eq!(
            shell.read(32).await.unwrap(),
            ChannelRead::Data(b"ready".to_vec())
        );
        let stream = session.open_direct_tcpip("test", 80).await.unwrap();
        stream.write(b"eof-only").await.unwrap();
        assert!(matches!(
            stream.read(32).await.unwrap(),
            ChannelRead::Eof { .. }
        ));
        stream.finish();
        drop(stream);
        assert_eq!(
            timeout(Duration::from_secs(1), shell.read(32))
                .await
                .unwrap()
                .unwrap(),
            ChannelRead::Data(b"pong".to_vec())
        );
        assert!(session.alive());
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

        let other = session.open_direct_tcpip("test", 80).await.unwrap();
        let (tx, rx) = tokio::sync::oneshot::channel();
        tunnel.on_eviction(move || {
            let _ = tx.send(());
        });
        tunnel.write(b"flood").await.unwrap();
        assert_eq!(
            shell.read(32).await.unwrap(),
            ChannelRead::Data(b"pong".to_vec())
        );
        rx.await.unwrap();
        assert!(tunnel.evicted());
        assert!(!tunnel.peer_closed_cleanly());
        assert!(tunnel.shutdown_write().await.is_err());
        assert!(!other.evicted());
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
        other.write(b"still open").await.unwrap();
        assert_eq!(
            other.read(32).await.unwrap(),
            ChannelRead::Data(b"still open".to_vec())
        );
        assert!(session.alive());
    });
}

#[test]
fn channel_closes_survive_a_congested_session_queue() {
    with_session(async |session| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        let marker = session.open_direct_tcpip("test", 80).await.unwrap();
        marker.write(b"ready").await.unwrap();
        assert_eq!(
            marker.read(32).await.unwrap(),
            ChannelRead::Data(b"ready".to_vec())
        );
        let mut streams = Vec::new();
        for _ in 0..24 {
            streams.push(session.open_direct_tcpip("test", 80).await.unwrap());
        }

        // Stall the session reader, then enqueue more CLOSEs than the
        // shared sender can hold. Each peer CLOSE produces one pong.
        shell.write(b"terminal-flood").await.unwrap();
        let mut count = 0;
        verify_chunk(shell.read(32768).await.unwrap(), &mut count);
        tokio::time::sleep(Duration::from_millis(250)).await;
        let expected = b"pong".repeat(streams.len());
        drop(streams);
        tokio::time::sleep(Duration::from_millis(1500)).await;
        while count < SHELL_BURST {
            verify_chunk(shell.read(32768).await.unwrap(), &mut count);
        }
        let mut markers = Vec::new();
        while markers.len() < expected.len() {
            let ChannelRead::Data(data) = marker.read(1024).await.unwrap() else {
                panic!("marker stream closed early")
            };
            markers.extend(data);
        }
        assert_eq!(markers, expected);
        assert!(session.alive());
    });
}

#[test]
fn a_briefly_paused_forward_delivers_the_whole_burst() {
    with_session(async |session| {
        let tunnel = session.open_direct_tcpip("test", 80).await.unwrap();
        let before = session.received_bytes();
        tunnel.write(b"forward-burst").await.unwrap();
        tokio::time::sleep(Duration::from_secs(1)).await;
        // Count inbound activity before the application starts reading.
        assert!(session.received_bytes() > before);
        let mut count = 0;
        while count < FORWARD_BURST {
            verify_chunk(tunnel.read(32768).await.unwrap(), &mut count);
        }
        assert_eq!(count, FORWARD_BURST);
        tunnel.write(b"after").await.unwrap();
        assert_eq!(
            tunnel.read(32).await.unwrap(),
            ChannelRead::Data(b"after".to_vec())
        );
    });
}

async fn paused_terminal_recovers(session: SshSession) {
    let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
    let tunnel = session.open_direct_tcpip("test", 80).await.unwrap();
    tunnel.write(b"ready").await.unwrap();
    assert_eq!(
        tunnel.read(32).await.unwrap(),
        ChannelRead::Data(b"ready".to_vec())
    );

    shell.write(b"terminal-flood").await.unwrap();
    let mut count = 0;
    verify_chunk(shell.read(32768).await.unwrap(), &mut count);
    // Pause long enough to fill the terminal buffer and block the session
    // reader. During that pause, the forward may slow down but must survive.
    tokio::time::sleep(Duration::from_secs(1)).await;
    let forward = async {
        tunnel.write(b"forward-burst").await.unwrap();
        let mut received = 0;
        while received < FORWARD_BURST {
            verify_chunk(tunnel.read(32768).await.unwrap(), &mut received);
        }
        assert_eq!(received, FORWARD_BURST);
    };
    let resume = async {
        tokio::time::sleep(Duration::from_millis(100)).await;
        while count < SHELL_BURST {
            verify_chunk(shell.read(32768).await.unwrap(), &mut count);
        }
        assert_eq!(count, SHELL_BURST);
    };
    tokio::join!(forward, resume);
    tunnel.write(b"after").await.unwrap();
    assert_eq!(
        tunnel.read(32).await.unwrap(),
        ChannelRead::Data(b"after".to_vec())
    );
    shell.write(b"echo").await.unwrap();
    assert_eq!(
        shell.read(32).await.unwrap(),
        ChannelRead::Data(b"echo".to_vec())
    );
    assert!(session.alive());
}

#[test]
fn terminal_backpressure_preserves_output_and_forward() {
    with_session(paused_terminal_recovers);
}

#[test]
fn terminal_backpressure_through_jump_preserves_output_and_forward() {
    block_on(with_jump(false, None, async |session, _, _| {
        paused_terminal_recovers(session).await;
    }));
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

#[test]
fn a_route_names_its_peer_only_when_it_dialed_the_target_itself() {
    with_session(async |session| {
        let peer = session
            .direct_peer()
            .expect("a direct route names its peer");
        assert_eq!(peer.ip(), std::net::Ipv4Addr::LOCALHOST);
        assert_ne!(peer.port(), 0);
    });
    // The first socket reached the jump host, not the target.
    block_on(with_jump(false, None, async |session, _, _| {
        assert_eq!(session.direct_peer(), None);
    }));
}

// Run the target SSH endpoint inside the jump server's direct channel. Either
// remote can now disconnect an otherwise idle route on demand.
struct Jump {
    ready: Option<tokio::sync::oneshot::Sender<server::Handle>>,
    fragmented: bool,
    controls: Option<Arc<Credits>>,
    delay_grant: bool,
}

#[derive(Default)]
struct Credits {
    streams: Mutex<Vec<ChannelId>>,
    armed: AtomicBool,
    due: tokio::sync::Notify,
    withhold: bool,
}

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
        let ready = self.ready.take().unwrap();
        let fragmented = self.fragmented;
        let server = Server {
            controls: self.controls.clone(),
            ..Default::default()
        };
        tokio::spawn(async move {
            let target = if fragmented {
                // Split each 32 KiB echo into at least 128 messages, enough
                // to fill the jump channel's queue before a window adjustment.
                let (input, mut output) = tokio::io::split(channel.into_stream());
                let (tx, rx) = tokio::io::duplex(1024 * 1024);
                tokio::spawn(async move {
                    let mut fragments = tokio::io::BufReader::with_capacity(256, rx);
                    let _ = tokio::io::copy_buf(&mut fragments, &mut output).await;
                });
                server::run_stream(peer_config(), tokio::io::join(input, tx), server).await
            } else {
                server::run_stream(peer_config(), channel.into_stream(), server).await
            }
            .unwrap();
            let _ = ready.send(target.handle());
            let _ = target.await;
        });
        Ok(())
    }

    fn adjust_window(&mut self, _: ChannelId, current: u32) -> u32 {
        if let Some(controls) = &self.controls
            && controls.armed.swap(false, Ordering::AcqRel)
        {
            controls.due.notify_one();
            if controls.withhold {
                // The next adjustment requires remaining credit < target / 2.
                // A target of one suppresses all further grants.
                return 1;
            }
            self.delay_grant = true;
        }
        current
    }

    async fn data(
        &mut self,
        _: ChannelId,
        _: &[u8],
        _: &mut server::Session,
    ) -> Result<(), Self::Error> {
        if std::mem::take(&mut self.delay_grant) {
            // Hold the queued WINDOW_ADJUST before the server flushes it.
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
        Ok(())
    }
}

async fn with_jump(
    fragmented: bool,
    controls: Option<Arc<Credits>>,
    check: impl AsyncFnOnce(SshSession, server::Handle, server::Handle),
) {
    timeout(Duration::from_secs(43), async {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let hop = Target {
            host: "127.0.0.1".into(),
            port: listener.local_addr().unwrap().port(),
            user: "user".into(),
        };
        let (tx, target) = tokio::sync::oneshot::channel();
        let server = async move {
            let (socket, _) = listener.accept().await.unwrap();
            let mut config = peer_config();
            if fragmented || controls.is_some() {
                Arc::get_mut(&mut config).unwrap().window_size = 64 * 1024;
            }
            server::run_stream(
                config,
                socket,
                Jump {
                    ready: Some(tx),
                    fragmented,
                    controls,
                    delay_grant: false,
                },
            )
            .await
        };
        let connect = SshConnect::with_provider(
            hop.clone(),
            Some(hop),
            ConnectOptions::default(),
            Arc::new(Peer),
        );
        let (jump, session) = tokio::join!(server, connect.connect(common::executor()));
        let jump = jump.unwrap();
        let session = session.unwrap();
        assert!(session.alive());
        check(session, jump.handle(), target.await.unwrap()).await;
        let _ = jump.await;
    })
    .await
    .unwrap();
}

/// Answers `verdict` about every key and notes what was asked of each hop.
struct Asked {
    verdict: HostKeyVerdict,
    log: Mutex<Vec<(Hop, &'static str)>>,
}
impl Asked {
    fn note(&self, hop: Hop, what: &'static str) {
        self.log.lock().unwrap().push((hop, what));
    }
}
impl AsyncHooks for Asked {
    fn before_dial(&self, hop: Hop) -> Hook<()> {
        Peer.before_dial(hop)
    }
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
        Peer.open_dial(hop)
    }
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>> {
        Peer.dial_error(ticket)
    }
    fn verify_host_key(&self, hop: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
        self.note(hop, "trust");
        // The jump host is the expected one wherever the target is asked for.
        let verdict = match hop {
            Hop::Jump => HostKeyVerdict::Trust,
            Hop::Target => self.verdict,
        };
        Box::pin(async move { Ok(verdict) })
    }
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        self.note(hop, "credentials");
        Peer.credentials(hop, cancelled)
    }
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()> {
        Peer.auth_banner(hop, text)
    }
}

/// Dials the target through the jump host, both showing the same key.
async fn dial_two_hops(server: HostKeys, asked: &Arc<Asked>) -> Result<HostKeys, SshError> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let hop = Target {
        host: "127.0.0.1".into(),
        port: listener.local_addr().unwrap().port(),
        user: "user".into(),
    };
    let (ready, _target) = tokio::sync::oneshot::channel();
    let serving = tokio::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        let jump = Jump {
            ready: Some(ready),
            fragmented: false,
            controls: None,
            delay_grant: false,
        };
        if let Ok(session) = server::run_stream(peer_config(), socket, jump).await {
            let _ = session.await;
        }
    });
    let hooks = Arc::new(Expecting {
        server,
        hooks: asked.clone(),
    });
    let connect =
        SshConnect::with_provider(hop.clone(), Some(hop), ConnectOptions::default(), hooks);
    let route = connect.connect(common::executor()).await;
    let keys = route.as_ref().map(SshSession::host_keys);
    let ended = keys.map_err(Clone::clone);
    drop(route);
    serving.abort();
    ended
}

#[test]
fn a_hop_with_another_key_is_asked_for_nothing() {
    block_on(async {
        timeout(Duration::from_secs(30), async {
            let mut both = None;
            with_jump(false, None, async |session, jump, _| {
                both = Some(session.host_keys());
                session.close();
                let _ = jump
                    .disconnect(
                        russh::Disconnect::ByApplication,
                        String::new(),
                        String::new(),
                    )
                    .await;
            })
            .await;
            let both = both.unwrap();
            assert_eq!(both.jump.as_ref(), Some(&both.target));
            let target = HostKeys {
                target: "SHA256:another".into(),
                ..both.clone()
            };
            let jump = HostKeys {
                jump: Some("SHA256:another".into()),
                ..both.clone()
            };
            let first = [(Hop::Jump, "trust"), (Hop::Jump, "credentials")];
            // Nothing recorded, so the host would trust it on first use, or
            // another key recorded, so it would say that it changed.
            for verdict in [HostKeyVerdict::Trust, HostKeyVerdict::Changed] {
                for (server, before) in [(&target, first.as_slice()), (&jump, &[])] {
                    let asked = Arc::new(Asked {
                        verdict,
                        log: Mutex::default(),
                    });
                    let ended = dial_two_hops(server.clone(), &asked).await;
                    assert_eq!(ended, Err(SshError::OtherHostKey));
                    assert_eq!(*asked.log.lock().unwrap(), before);
                }
            }
            // The expected keys leave everything to the host as before.
            let asked = Arc::new(Asked {
                verdict: HostKeyVerdict::Trust,
                log: Mutex::default(),
            });
            assert_eq!(dial_two_hops(both.clone(), &asked).await, Ok(both));
            let second = [(Hop::Target, "trust"), (Hop::Target, "credentials")];
            assert_eq!(*asked.log.lock().unwrap(), [first, second].concat());
        })
        .await
        .unwrap();
    });
}

#[test]
fn either_remote_disconnect_wakes_an_idle_route_and_late_waiters() {
    for stop_jump in [true, false] {
        block_on(with_jump(false, None, async |session, jump, target| {
            let disconnect = async {
                let handle = if stop_jump { jump } else { target };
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
        }));
    }
}

#[test]
fn upload_and_echo_through_a_small_jump_window() {
    block_on(with_jump(true, None, async |session, _, _| {
        let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
        let payload: Vec<u8> = (0..4 * 1024 * 1024).map(|i| (i % 251) as u8).collect();
        let receive = async {
            let mut count = 0;
            while count < payload.len() {
                let ChannelRead::Data(data) = shell.read(32768).await.unwrap() else {
                    panic!("early EOF")
                };
                assert_eq!(data, payload[count..count + data.len()]);
                count += data.len();
            }
        };
        let (result, ()) = tokio::join!(shell.write(&payload), receive);
        result.unwrap();
        session.close();
    }));
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Grant {
    Delayed,
    Overload,
    Withheld,
    Cancel,
}

fn pressure(grant: Grant) {
    let credits = Arc::new(Credits {
        withhold: matches!(grant, Grant::Withheld | Grant::Cancel),
        ..Default::default()
    });
    block_on(with_jump(
        false,
        Some(credits.clone()),
        async |session, _, target| {
            const DOWNLOADS: usize = 6;
            let shell = session.open_shell(PTY, Some("pending")).await.unwrap();
            let mut streams = Vec::new();
            for _ in 0..DOWNLOADS {
                streams.push(session.open_direct_tcpip("test", 80).await.unwrap());
            }
            let ids = credits.streams.lock().unwrap().clone();
            assert_eq!(ids.len(), DOWNLOADS);
            credits.armed.store(true, Ordering::Release);

            let upload = async {
                for i in 0..1024 {
                    shell.write(&vec![(i % 251) as u8; BLOCK]).await?;
                }
                Ok::<_, SshError>(())
            };
            let echo = async {
                let mut count = 0;
                while count < 1024 * BLOCK {
                    verify_chunk(shell.read(BLOCK as u32).await?, &mut count);
                }
                assert_eq!(count, 1024 * BLOCK);
                Ok::<_, SshError>(())
            };
            let window_due = tokio::sync::Notify::new();
            let closed = tokio::sync::Notify::new();
            let download = async {
                credits.due.notified().await;
                window_due.notify_one();
                // Deliver 16 MiB per stream in ordered waves. Six 1 MiB
                // waves fit the reserve; six 2 MiB waves can exhaust it.
                let blocks = if grant == Grant::Delayed {
                    MIB / BLOCK
                } else {
                    2 * MIB / BLOCK
                };
                let mut counts = [0; DOWNLOADS];
                for first in (0..16 * MIB / BLOCK).step_by(blocks) {
                    let mut target_closed = false;
                    for block in first..first + blocks {
                        for id in &ids {
                            let sent = tokio::select! {
                                biased;
                                _ = closed.notified() => {
                                    target_closed = true;
                                    break;
                                }
                                sent = target.data(*id, vec![(block % 251) as u8; BLOCK]) => sent,
                            };
                            if sent.is_err() {
                                assert!(
                                    grant != Grant::Delayed,
                                    "target send failed while session should remain alive"
                                );
                                target_closed = true;
                                break;
                            }
                        }
                        if target_closed {
                            break;
                        }
                    }
                    if target_closed {
                        // The route was closed or reset; let client reads surface
                        // the client-side error instead of waiting on the mock server.
                        for stream in &streams {
                            while matches!(stream.read(BLOCK as u32).await?, ChannelRead::Data(_)) {}
                        }
                        panic!("target send failed without closing client streams");
                    }
                    for (stream, count) in streams.iter().zip(&mut counts) {
                        let end = (first + blocks) * BLOCK;
                        while *count < end {
                            verify_chunk(stream.read(BLOCK as u32).await?, count);
                        }
                        assert_eq!(*count, end);
                    }
                }
                Ok::<_, SshError>(())
            };

            let start = std::time::Instant::now();
            tokio::pin!(upload, echo, download);
            match grant {
                Grant::Delayed | Grant::Overload | Grant::Withheld => {
                    match tokio::try_join!(upload, echo, download) {
                        Ok(_) => {
                            assert!(grant != Grant::Withheld);
                            assert!(start.elapsed() >= Duration::from_millis(250));
                            assert!(session.alive());
                        }
                        Err(SshError::Io {
                            kind: IoKind::Reset,
                        }) if grant != Grant::Delayed => {
                            assert!(
                                (29..=40).contains(&start.elapsed().as_secs()),
                                "unexpected reset at {:?}",
                                start.elapsed()
                            );
                            session.wait_disconnected().await;
                            assert!(!session.alive());
                        }
                        Err(error) => panic!("unexpected transfer failure: {error:?}"),
                    }
                    session.close();
                }
                Grant::Cancel => {
                    {
                        let traffic =
                            async { tokio::try_join!(&mut upload, &mut echo, &mut download) };
                        tokio::select! {
                            result = traffic => panic!("traffic ended before close: {result:?}"),
                            _ = window_due.notified() => {}
                        }
                    }
                    assert!(!credits.armed.load(Ordering::Acquire));
                    // Close must return while credit is still withheld, without driving traffic.
                    let closing = tokio::task::spawn_blocking(move || {
                        session.close();
                        session
                    });
                    let session = timeout(Duration::from_secs(5), closing)
                        .await
                        .unwrap()
                        .unwrap();
                    assert!(!session.alive());
                    // Stop feeding the mock server once the client has closed the route.
                    closed.notify_one();
                    let (uploaded, echoed, downloaded) = timeout(Duration::from_secs(1), async {
                        tokio::join!(upload, echo, download)
                    })
                    .await
                    .unwrap();
                    assert_eq!(uploaded.unwrap_err(), SshError::Cancelled);
                    assert_eq!(echoed.unwrap_err(), SshError::Cancelled);
                    assert_eq!(downloaded.unwrap_err(), SshError::Cancelled);
                }
            }
        },
    ));
}

#[test]
fn delayed_jump_credit_preserves_concurrent_upload_echo_and_downloads() {
    pressure(Grant::Delayed);
}

#[test]
fn closing_a_jump_with_no_credit_releases_blocked_transfers() {
    pressure(Grant::Cancel);
}

#[test]
#[ignore = "waits for the full 30 second jump safety timeout"]
fn exhausted_jump_reserve_without_credit_times_out() {
    pressure(Grant::Withheld);
}

#[test]
#[ignore = "can take the full 30 second jump safety timeout"]
fn overloaded_jump_with_delayed_credit_finishes_or_disconnects() {
    pressure(Grant::Overload);
}
