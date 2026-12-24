// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A single-use connection attempt and its authenticated route.

use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::task::{Context, Poll};
use std::time::Duration;

use crate::hooks::AsyncHooks;
use crate::runtime::SshExecutor;
use russh::Channel;
use russh::client::{self, Handle};
use russh::keys::PublicKeyOrCertificate;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::watch;
use tokio::time::{Instant, timeout, timeout_at};

use crate::dial::{self, CONNECT_TIMEOUT};
use crate::{ExecChannel, Hop, HostKeyInfo, HostKeyVerdict, HostKeys, IoKind, SshError, auth};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(30);
const TRUST_TIMEOUT: Duration = Duration::from_secs(150);
const KEEPALIVE: Duration = Duration::from_secs(30);

/// How long a terminal waits for the probe beside it. That takes about three
/// round trips and the time its script runs; opening the first channel shows
/// how long a round trip is on this route.
fn probe_limit(trip: Duration) -> Duration {
    (trip * 5).clamp(Duration::from_secs(3), Duration::from_secs(10))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    pub host: String,
    pub port: u16,
    pub user: String,
}

/// Read once per hop, after key exchange. Deliberately not printable.
pub enum Credential {
    Password(String),
    Key {
        pem: String,
        passphrase: Option<String>,
    },
    None,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ConnectOptions {
    pub keepalive: bool,
    pub trust_wait: bool,
}

/// A one-way signal shared by the caller, session task and any open channels.
#[derive(Clone)]
pub(crate) struct Stop(watch::Sender<bool>);

impl Stop {
    pub(crate) fn new() -> Self {
        Self(watch::Sender::new(false))
    }

    pub(crate) fn cancel(&self) {
        self.cancel_once();
    }

    pub(crate) fn cancel_once(&self) -> bool {
        !self.0.send_replace(true)
    }

    pub(crate) fn stopped(&self) -> bool {
        *self.0.borrow()
    }

    pub(crate) async fn cancelled(&self) {
        let mut rx = self.0.subscribe();
        let _ = rx.wait_for(|closed| *closed).await;
    }
}

/// Key exchange runs in a separate task. Dropping the connect future alone cannot
/// wake that task if it is already blocked reading or writing the underlying stream.
struct Transport<S> {
    inner: S,
    received: Arc<AtomicU64>,
    cancelled: Pin<Box<dyn Future<Output = ()> + Send>>,
}

impl<S> Transport<S> {
    fn new(inner: S, stop: Stop, received: Arc<AtomicU64>) -> Self {
        Self {
            inner,
            received,
            cancelled: Box::pin(async move { stop.cancelled().await }),
        }
    }

    fn check(&mut self, cx: &mut Context<'_>) -> io::Result<()> {
        if self.cancelled.as_mut().poll(cx).is_ready() {
            // The session may poll shutdown after a failed read.
            self.cancelled = Box::pin(std::future::ready(()));
            Err(io::ErrorKind::ConnectionAborted.into())
        } else {
            Ok(())
        }
    }
}

impl<S: AsyncRead + Unpin> AsyncRead for Transport<S> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        self.check(cx)?;
        let before = buf.filled().len();
        let result = Pin::new(&mut self.inner).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = result {
            let bytes = buf.filled().len() - before;
            if bytes != 0 {
                self.received.fetch_add(bytes as u64, Ordering::Relaxed);
            }
        }
        result
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for Transport<S> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        self.check(cx)?;
        Pin::new(&mut self.inner).poll_write(cx, buf)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        self.check(cx)?;
        Pin::new(&mut self.inner).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.check(cx).is_err() {
            return Poll::Ready(Ok(()));
        }
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

struct ClientHandler {
    hooks: Arc<dyn AsyncHooks>,
    hop: Hop,
    stop: Stop,
    disconnected: Stop,
    approval: Arc<AtomicBool>,
    banner_failed: Arc<AtomicBool>,
    kex: Arc<OnceLock<String>>,
    /// How the server names its software.
    server: Arc<OnceLock<Vec<u8>>>,
    /// The key the host trusted.
    host_key: Arc<OnceLock<String>>,
}

impl Drop for ClientHandler {
    fn drop(&mut self) {
        // Both hops share this notification. A remote disconnect must not
        // turn a channel's transport error into a local cancellation.
        self.disconnected.cancel();
    }
}

impl client::Handler for ClientHandler {
    type Error = SshError;

    async fn check_server_key(&mut self, key: &PublicKeyOrCertificate) -> Result<bool, SshError> {
        let info = HostKeyInfo::from_server_key(key);
        let hooks = self.hooks.clone();
        let hop = self.hop;
        let fingerprint = info.fingerprint();
        let verdict = tokio::select! {
            biased;
            _ = self.stop.cancelled() => return Err(SshError::Cancelled),
            result = hooks.verify_host_key(hop,info) => result?,
        };
        match verdict {
            HostKeyVerdict::Trust => {
                self.host_key.get_or_init(|| fingerprint);
                Ok(true)
            }
            HostKeyVerdict::Reject => Err(SshError::HostKeyRejected),
            HostKeyVerdict::Changed => Err(SshError::HostKeyChanged),
        }
    }

    async fn kex_done(
        &mut self,
        _: Option<&[u8]>,
        names: &russh::Names,
        session: &mut client::Session,
    ) -> Result<(), SshError> {
        self.kex.get_or_init(|| names.kex.as_ref().to_owned());
        self.server.get_or_init(|| session.remote_sshid().to_vec());
        Ok(())
    }

    async fn auth_banner(&mut self, banner: &str, _: &mut client::Session) -> Result<(), SshError> {
        if !self.approval.load(Ordering::Acquire) {
            return Ok(());
        }
        let hooks = self.hooks.clone();
        let hop = self.hop;
        let text = banner.to_owned();
        tokio::select! {
            biased;
            _ = self.stop.cancelled() => Err(SshError::Cancelled),
            result = hooks.auth_banner(hop,text) => {
                if result.is_err() {
                    // The authentication handle receives a generic rejection when the handler exits.
                    self.banner_failed.store(true, Ordering::Release);
                    return Err(SshError::Callback);
                }
                Ok(())
            },
        }
    }
}

/// Scoped guard for both the pending handshake and the live session. The target
/// must be retired before the transport carrying its direct channel.
struct Route {
    target: Stop,
    jump: Stop,
}

impl Drop for Route {
    fn drop(&mut self) {
        self.target.cancel();
        self.jump.cancel();
    }
}

pub struct SshConnect {
    target: Target,
    jump: Option<Target>,
    options: ConnectOptions,
    hooks: Arc<dyn AsyncHooks>,
    stop: Stop,
    jump_stop: Stop,
    disconnected: Stop,
    started: AtomicBool,
    cancelled: AtomicBool,
}

impl SshConnect {
    pub fn with_provider(
        target: Target,
        jump: Option<Target>,
        options: ConnectOptions,
        hooks: Arc<dyn AsyncHooks>,
    ) -> Self {
        Self {
            target,
            jump,
            options,
            hooks,
            stop: Stop::new(),
            jump_stop: Stop::new(),
            disconnected: Stop::new(),
            started: AtomicBool::new(false),
            cancelled: AtomicBool::new(false),
        }
    }

    pub fn cancel(&self) {
        // A failed attempt also sets the stop when its route ends. Only this
        // flag tells a cancellation apart, so it is set first.
        self.cancelled.store(true, Ordering::Release);
        self.stop.cancel();
        self.jump_stop.cancel();
    }

    pub async fn connect(&self, executor: SshExecutor) -> Result<SshSession, SshError> {
        if self.started.swap(true, Ordering::AcqRel) {
            return Err(SshError::protocol("connection attempt already used"));
        }
        let result = tokio::select! {
            biased;
            _ = self.stop.cancelled() => Err(SshError::Cancelled),
            result = self.establish(executor) => result,
        };
        // Cancelling closes the transport, so a failure it causes, such as a
        // reset, can arrive before the cancellation is observed above.
        result.map_err(|error| {
            if self.cancelled.load(Ordering::Acquire) {
                SshError::Cancelled
            } else {
                error
            }
        })
    }

    async fn establish(&self, executor: SshExecutor) -> Result<SshSession, SshError> {
        let route = Route {
            target: self.stop.clone(),
            jump: self.jump_stop.clone(),
        };
        let (first, hop) = match &self.jump {
            Some(jump) => (jump, Hop::Jump),
            None => (&self.target, Hop::Target),
        };
        let (stream, peer) =
            dial::first_hop_peer(self.hooks.as_ref(), hop, &first.host, first.port, false).await?;
        let mut auth = auth::Authentication::new(
            executor.clone(),
            self.stop.clone(),
            self.disconnected.clone(),
        );
        let (target, jump) = if hop == Hop::Jump {
            let jump = self
                .login(stream, first, hop, &route.jump, &mut auth)
                .await?;
            self.hooks.before_dial(Hop::Target).await?;
            let channel = timeout(
                CONNECT_TIMEOUT,
                jump.handle.channel_open_direct_tcpip(
                    self.target.host.as_str(),
                    u32::from(self.target.port),
                    "127.0.0.1",
                    0,
                ),
            )
            .await??;
            let target = self
                .login(
                    crate::channel::jump_stream(executor.clone(), channel, route.jump.clone()),
                    &self.target,
                    Hop::Target,
                    &route.target,
                    &mut auth,
                )
                .await?;
            (target, Some(jump))
        } else {
            (
                self.login(stream, first, hop, &route.target, &mut auth)
                    .await?,
                None,
            )
        };
        Ok(SshSession {
            executor,
            disconnected: self.disconnected.clone(),
            route,
            target,
            // Through a jump host the first socket reaches the jump host.
            peer: if jump.is_none() { peer } else { None },
            jump,
        })
    }

    pub(crate) async fn login<S: AsyncRead + AsyncWrite + Unpin + Send + 'static>(
        &self,
        stream: S,
        endpoint: &Target,
        hop: Hop,
        stop: &Stop,
        auth: &mut auth::Authentication,
    ) -> Result<Link, SshError> {
        let config = Arc::new(client::Config {
            preferred: crate::hostkey::preferred(),
            keepalive_interval: self.options.keepalive.then_some(KEEPALIVE),
            // Keep idle routes alive without declaring them dead after a
            // missed reply. A suspended client may resume much later.
            keepalive_max: 0,
            nodelay: true,
            ..Default::default()
        });
        let kex = Arc::new(OnceLock::new());
        let server = Arc::new(OnceLock::new());
        let host_key = Arc::new(OnceLock::new());
        let approval = Arc::new(AtomicBool::new(false));
        let banner_failed = Arc::new(AtomicBool::new(false));
        let handler = ClientHandler {
            hooks: self.hooks.clone(),
            hop,
            stop: stop.clone(),
            disconnected: self.disconnected.clone(),
            approval: approval.clone(),
            banner_failed: banner_failed.clone(),
            kex: kex.clone(),
            server: server.clone(),
            host_key: host_key.clone(),
        };
        let limit = if self.options.trust_wait {
            TRUST_TIMEOUT
        } else {
            HANDSHAKE_TIMEOUT
        };
        let received = Arc::new(AtomicU64::new(0));
        let transport = Transport::new(stream, stop.clone(), received.clone());
        let mut handle =
            timeout(limit, client::connect_stream(config, transport, handler)).await??;
        let cancelled = self.stop.clone();
        let credential = self
            .hooks
            .credentials(hop, Box::new(move || cancelled.stopped()))
            .await?;
        approval.store(matches!(credential, Credential::None), Ordering::Release);
        let peer = auth::Peer {
            user: &endpoint.user,
            hop,
            hooks: self.hooks.as_ref(),
            server: server.get().map_or(&[], Vec::as_slice),
        };
        let result = auth
            .authenticate(&mut handle, &peer, credential, HANDSHAKE_TIMEOUT)
            .await;
        if banner_failed.load(Ordering::Acquire) {
            return Err(SshError::Callback);
        }
        result?;
        Ok(Link {
            received,
            handle: Arc::new(handle),
            kex,
            server,
            host_key,
        })
    }
}

pub(crate) struct Link {
    received: Arc<AtomicU64>,
    handle: Arc<Handle<ClientHandler>>,
    kex: Arc<OnceLock<String>>,
    server: Arc<OnceLock<Vec<u8>>>,
    /// The key the host trusted.
    host_key: Arc<OnceLock<String>>,
}

pub struct SshSession {
    executor: SshExecutor,
    disconnected: Stop,
    route: Route,
    target: Link,
    peer: Option<SocketAddr>,
    jump: Option<Link>,
}

impl SshSession {
    pub fn executor(&self) -> &SshExecutor {
        &self.executor
    }
    pub fn alive(&self) -> bool {
        !self.route.target.stopped()
            && !self.disconnected.stopped()
            && !self.target.handle.is_closed()
            && self.jump.as_ref().is_none_or(|j| !j.handle.is_closed())
    }

    /// Wait for either hop to end or for an explicit close, even on an idle
    /// connection without a channel reader. Late waiters return immediately.
    pub async fn wait_disconnected(&self) {
        if self.alive() {
            tokio::select! {
                _ = self.route.target.cancelled() => {},
                _ = self.disconnected.cancelled() => {},
            }
        }
    }

    /// All traffic from the target counts, including partial packets and
    /// forwarded data. An outer jump keepalive alone cannot prove target progress.
    pub fn received_bytes(&self) -> u64 {
        self.target.received.load(Ordering::Relaxed)
    }

    /// Probe a suspect control route. Do not impose a missed-heartbeat policy
    /// on idle sessions or wait for a blocked transport after cancellation.
    pub async fn ping(&self) -> bool {
        tokio::select! {
            biased;
            _ = self.wait_disconnected() => false,
            reply = timeout(Duration::from_secs(10), self.target.handle.send_ping()) => {
                // A dropped reply sender can also end the wait during teardown.
                matches!(reply, Ok(Ok(()))) && self.alive()
            }
        }
    }

    /// The address this route reached its target at, when it dialed the
    /// target itself: not through a jump host and not through a gateway.
    pub fn direct_peer(&self) -> Option<SocketAddr> {
        self.peer
    }

    /// Name of the initial key exchange negotiated with the final endpoint.
    pub fn kex_algorithm(&self) -> Option<&str> {
        self.target.kex.get().map(String::as_str)
    }

    /// Whether the final endpoint is the server that comes with Windows. It
    /// runs every terminal inside a console host of its own.
    pub fn console_host(&self) -> bool {
        let server = self.target.server.get();
        server.is_some_and(|id| id.starts_with(b"SSH-2.0-OpenSSH_for_Windows_"))
    }

    /// The keys this very connection was verified with, whatever the host
    /// trusts by now.
    pub fn host_keys(&self) -> HostKeys {
        let key = |link: &Link| link.host_key.get().cloned().unwrap_or_default();
        HostKeys {
            target: key(&self.target),
            jump: self.jump.as_ref().map(key),
        }
    }

    pub async fn open_exec(&self) -> Result<ExecChannel, SshError> {
        // The receiver can time out while the peer is still opening the
        // channel. Keep receiving the reply and close any unclaimed channel.
        let stop = self.route.target.clone();
        let handle = self.target.handle.clone();
        let executor = self.executor.clone();
        let task = self.executor.spawn(async move {
            tokio::select! {
                biased;
                _ = stop.cancelled() => Err(SshError::Cancelled),
                channel = handle.channel_open_session() => Ok(ExecChannel::new(executor, channel?, stop)),
            }
        });
        timeout(HANDSHAKE_TIMEOUT, task)
            .await?
            .map_err(|_| SshError::protocol("command channel task failed"))?
    }

    /// Opens a command channel. `hold` stays with the pending open, also after
    /// the caller stopped waiting, until the open completes or the route
    /// ends; the caller keeps it while using the channel.
    pub async fn open_exec_holding<T: Send + 'static>(
        &self,
        hold: T,
    ) -> Result<(ExecChannel, T), SshError> {
        let stop = self.route.target.clone();
        let handle = self.target.handle.clone();
        let executor = self.executor.clone();
        let task = self.executor.spawn(async move {
            let channel = tokio::select! {
                biased;
                _ = stop.cancelled() => Err(SshError::Cancelled),
                channel = handle.channel_open_session() => channel.map_err(SshError::from),
            };
            Ok((ExecChannel::new(executor, channel?, stop), hold))
        });
        timeout(HANDSHAKE_TIMEOUT, task)
            .await?
            .map_err(|_| SshError::protocol("command channel task failed"))?
    }

    pub async fn open_shell(
        &self,
        pty: crate::Pty,
        command: Option<&str>,
    ) -> Result<crate::ShellChannel, SshError> {
        let end = Instant::now() + HANDSHAKE_TIMEOUT;
        let channel = self.terminal_channel(end).await?;
        self.start_shell(end, channel, pty, command).await
    }

    /// Opens a terminal that starts with what `choose` makes of the output of
    /// `probe`, a command that runs beside it. The terminal's own channel
    /// comes first: a menu or a gateway may grant no second one, may never
    /// answer for it, or may never end the command. The terminal then starts
    /// without an answer.
    pub async fn open_probed_shell(
        &self,
        probe: &str,
        choose: impl FnOnce(Option<String>) -> (crate::Pty, Option<String>),
    ) -> Result<crate::ShellChannel, SshError> {
        let asked = Instant::now();
        let end = asked + HANDSHAKE_TIMEOUT;
        let channel = self.terminal_channel(end).await?;
        let probing = Instant::now();
        let answer = self.answer(probe, probe_limit(probing - asked)).await;
        let (pty, command) = choose(answer);
        // The probe takes none of the time that a terminal has.
        let end = end + probing.elapsed();
        self.start_shell(end, channel, pty, command.as_deref())
            .await
    }

    /// The output of a command that succeeds within `limit`, counted from
    /// asking for its channel on.
    async fn answer(&self, command: &str, limit: Duration) -> Option<String> {
        let end = Instant::now() + limit;
        // Either closes its channel once nobody waits for it any more.
        let channel = timeout_at(end, self.open_exec()).await.ok()?.ok()?;
        let left = end.saturating_duration_since(Instant::now());
        match channel.run(command, left, false).await {
            Ok(crate::ExecOutcome::Closed {
                exit_status: Some(0),
                stdout,
                ..
            }) => stdout,
            _ => None,
        }
    }

    async fn terminal_channel(&self, end: Instant) -> Result<Channel<client::Msg>, SshError> {
        tokio::select! {
            biased;
            _ = self.route.target.cancelled() => Err(SshError::Cancelled),
            opened = timeout_at(end, self.target.handle.channel_open_session()) => Ok(opened??),
        }
    }

    async fn start_shell(
        &self,
        end: Instant,
        channel: Channel<client::Msg>,
        pty: crate::Pty,
        command: Option<&str>,
    ) -> Result<crate::ShellChannel, SshError> {
        let stop = self.route.target.clone();
        let start =
            crate::ShellChannel::start(self.executor.clone(), channel, stop.clone(), pty, command);
        tokio::select! {
            biased;
            _ = stop.cancelled() => Err(SshError::Cancelled),
            result = timeout_at(end, start) => result?,
        }
    }

    pub async fn open_direct_tcpip(
        &self,
        host: &str,
        port: u16,
    ) -> Result<crate::ByteStream, SshError> {
        self.open_direct_tcpip_holding(host, port, ()).await
    }

    /// Opens a forwarding channel. `hold` stays with the pending open, also
    /// after the caller stopped waiting, until the open completes or the
    /// route ends.
    pub async fn open_direct_tcpip_holding<T: Send + 'static>(
        &self,
        host: &str,
        port: u16,
        hold: T,
    ) -> Result<crate::ByteStream, SshError> {
        // Keep receiving an outstanding OPEN after the caller times out. A late
        // confirmation then drops its ByteStream and sends CLOSE on this shared route.
        let handle = self.target.handle.clone();
        let stop = self.route.target.clone();
        let host = host.to_owned();
        let executor = self.executor.clone();
        let open = self.executor.spawn(async move {
            let _hold = hold;
            tokio::select! {
                biased;
                _ = stop.cancelled() => Err(SshError::Cancelled),
                result = handle.channel_open_direct_tcpip(host, u32::from(port), "127.0.0.1", 0) => {
                    Ok(crate::ByteStream::new(executor,result?, stop))
                },
            }
        });
        timeout(CONNECT_TIMEOUT, open)
            .await?
            .map_err(|_| SshError::protocol("direct channel task failed"))?
    }

    pub async fn open_sftp(&self) -> Result<crate::SftpClient, SshError> {
        let open = async {
            let channel = self.target.handle.channel_open_session().await?;
            crate::SftpClient::start(
                channel,
                self.executor.clone(),
                self.route.target.clone(),
                self.route.jump.clone(),
            )
            .await
        };
        tokio::select! {
            biased;
            _ = self.route.target.cancelled() => Err(SshError::Cancelled),
            result = timeout(HANDSHAKE_TIMEOUT, open) => match result? {
                // The server ended the channel, as when it has no program to
                // serve it. A lost connection is known before its channels end.
                Err(SshError::Io { kind: IoKind::Reset }) if self.alive() => {
                    Err(SshError::NoSftp)
                }
                result => result,
            },
        }
    }

    pub fn close(&self) {
        self.route.target.cancel();
        self.route.jump.cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::hooks::{GatewayLease, Hook};

    #[test]
    fn a_probe_has_time_on_a_long_route_but_never_more_than_ten_seconds() {
        // Measured at 80, 240, 600 and 1000 ms: the first channel and the probe.
        for (trip, takes) in [(209, 282), (544, 763), (1253, 1834), (2068, 3042)] {
            assert!(probe_limit(Duration::from_millis(trip)) > Duration::from_millis(takes) * 5 / 4);
        }
        assert_eq!(probe_limit(Duration::ZERO), Duration::from_secs(3));
        assert_eq!(probe_limit(Duration::from_secs(5)), Duration::from_secs(10));
    }
    use crate::{DialTicket, runtime::block_on};
    use std::sync::mpsc;

    struct Never;

    impl AsyncHooks for Never {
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
            unreachable!("no handshake should take place")
        }
        fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
            unreachable!("no authentication should take place")
        }
        fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
            Box::pin(async { Ok(()) })
        }
    }

    fn attempt(host: &str, port: u16) -> SshConnect {
        let target = Target {
            host: host.into(),
            port,
            user: "nobody".into(),
        };
        SshConnect::with_provider(target, None, ConnectOptions::default(), Arc::new(Never))
    }

    fn connect_to(host: &str, port: u16) -> Result<SshSession, SshError> {
        block_on(attempt(host, port).connect(crate::runtime::executor()))
    }

    #[test]
    fn cancelled_before_dial_is_terminal() {
        let connect = attempt("127.0.0.1", 1);
        connect.cancel();
        assert_eq!(
            block_on(connect.connect(crate::runtime::executor())).err(),
            Some(SshError::Cancelled)
        );
        assert!(block_on(connect.connect(crate::runtime::executor())).is_err());
    }

    #[test]
    fn cancellation_interrupts_a_stalled_key_exchange_and_closes_the_socket() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let connect = Arc::new(attempt("127.0.0.1", listener.local_addr().unwrap().port()));
        let worker = connect.clone();
        let task =
            std::thread::spawn(move || block_on(worker.connect(crate::runtime::executor())).err());
        let (mut socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        socket.write_all(b"SSH-2.0-test\r\n").unwrap();
        let mut byte = [0];
        while byte[0] != b'\n' {
            socket.read_exact(&mut byte).unwrap();
        }
        // The binary packet begins only after the reader task has taken ownership.
        socket.read_exact(&mut byte).unwrap();
        // The peer sends no further packets and keeps the socket open until cancellation returns.
        let (done, cancelled) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            connect.cancel();
            let _ = done.send(connect);
        });
        let _connect = cancelled.recv_timeout(Duration::from_secs(5)).unwrap();
        socket.read_to_end(&mut Vec::new()).unwrap();
        assert_eq!(task.join().unwrap(), Some(SshError::Cancelled));
    }

    /// Runs inside a poll of the connect future, after its cancellation check:
    /// has the attempt cancelled from another thread, then fails the way a
    /// transport closed by that cancellation does.
    struct ResetAfterCancel(mpsc::Sender<mpsc::Sender<()>>);

    impl AsyncHooks for ResetAfterCancel {
        fn before_dial(&self, _: Hop) -> Hook<()> {
            let (done, cancelled) = mpsc::channel();
            self.0.send(done).unwrap();
            cancelled.recv_timeout(Duration::from_secs(5)).unwrap();
            Box::pin(async {
                Err(SshError::Io {
                    kind: IoKind::Reset,
                })
            })
        }
        fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
            unreachable!("the attempt fails before dialing")
        }
        fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
            unreachable!("the attempt fails before dialing")
        }
        fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
            unreachable!("no handshake should take place")
        }
        fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
            unreachable!("no authentication should take place")
        }
        fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
            unreachable!("no authentication should take place")
        }
    }

    #[test]
    fn a_failure_after_cancellation_is_reported_as_cancelled() {
        let (ask, asked) = mpsc::channel();
        let target = Target {
            host: "127.0.0.1".into(),
            port: 1,
            user: "nobody".into(),
        };
        let connect = Arc::new(SshConnect::with_provider(
            target,
            None,
            ConnectOptions::default(),
            Arc::new(ResetAfterCancel(ask)),
        ));
        let canceller = connect.clone();
        let helper = std::thread::spawn(move || {
            let done = asked.recv_timeout(Duration::from_secs(5)).unwrap();
            canceller.cancel();
            done.send(()).unwrap();
        });
        assert_eq!(
            block_on(connect.connect(crate::runtime::executor())).err(),
            Some(SshError::Cancelled)
        );
        helper.join().unwrap();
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
