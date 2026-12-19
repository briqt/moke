// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The Telnet link: one byte stream, dialed directly or opened through a
//! secure shell jump host. Negotiation, character set, line endings and
//! window size reports are encoded where the link reads and writes.
use super::*;
use moke_ssh::{
    ByteStream, ChannelRead, ConnectOptions, Credential, DialTicket, Hop, HostKeyInfo,
    HostKeyVerdict, SshConnect, dial,
    hooks::{AsyncHooks, GatewayLease, Hook},
};
use moke_telnet::{Backspace, Charset, Engine, NawsGate};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

const READ: usize = 32 * 1024;

/// Character set and erase key of one Telnet session. A change applies to
/// the next read and write, also while the session is still connecting.
/// Each session needs its own.
pub struct TelnetControls(Engine);
impl TelnetControls {
    pub fn new(charset: Charset, backspace: Backspace) -> Arc<Self> {
        Arc::new(Self(Engine::new(charset, backspace, "xterm-256color")))
    }
    pub fn set_charset(&self, charset: Charset) {
        self.0.set_charset(charset);
    }
    pub fn set_backspace(&self, backspace: Backspace) {
        self.0.set_backspace(backspace);
    }
}

/// How a Telnet terminal starts, besides its seed.
pub struct TelnetOptions {
    pub suppress_login: bool,
    pub controls: Arc<TelnetControls>,
}
impl TelnetOptions {
    /// The multiplexer role and the link of a Telnet terminal. A jump host
    /// connects on `executor`.
    pub fn link(self, executor: SshExecutor) -> (Membership, Connector) {
        (
            Membership::Absent,
            Box::new(move |opening| Box::pin(connect(self, opening, executor))),
        )
    }
}

fn endpoint(host: &RouteHost) -> Result<(String, u16), SshError> {
    let e = &host.endpoint;
    if !host.telnet || e.address.is_empty() || !(1..=65535).contains(&e.port) {
        return Err(SshError::Callback);
    }
    Ok((e.address.clone(), e.port as u16))
}

/// A direct link asks for the route and, if selected, a gateway, but never
/// for trust or credentials. Through a jump host, only the jump host is
/// verified and authenticated, and the route is checked again before the
/// target is opened.
async fn connect(
    options: TelnetOptions,
    opening: Opening,
    executor: SshExecutor,
) -> Result<Live, Failure> {
    // A jump host connects on the runtime that owns this session.
    if executor.handle().id() != tokio::runtime::Handle::current().id() {
        return Err(SshError::Callback.into());
    }
    let platform = opening.platform;
    let target = platform.target.clone();
    let (host, port) = endpoint(&target.host)?;
    let HostAnswer::Commands {
        login, trust_wait, ..
    } = platform.ask(HostRequest::Prepare).await?
    else {
        return Err(SshError::Callback.into());
    };
    let transport = match &target.jump {
        None => Transport::tcp(dial::first_hop(&*platform, Hop::Target, &host, port, true).await?),
        Some(jump) => {
            let attempt = SshConnect::with_provider(
                address(jump)?,
                None,
                ConnectOptions {
                    keepalive: true,
                    trust_wait,
                },
                Arc::new(JumpOnly(platform.clone())),
            );
            let route = Arc::new(attempt.connect(executor).await?);
            platform.before_dial(Hop::Target).await?;
            let stream = route.open_direct_tcpip(&host, port).await?;
            platform.ask(HostRequest::Authenticated).await?;
            Transport::Jump { stream, route }
        }
    };
    Ok(start(
        transport,
        options.controls,
        Login::new(login, options.suppress_login),
    )
    .await?)
}

/// Sends the greeting before the terminal is ready and hands over the link.
async fn start(
    transport: Transport,
    controls: Arc<TelnetControls>,
    login: Login,
) -> Result<Live, SshError> {
    transport.send(&controls.0.build_initial_greeting()).await?;
    Ok(Live {
        link: Arc::new(Telnet {
            transport,
            controls,
            naws: std::sync::Mutex::new(NawsGate::default()),
        }),
        origin: Origin::Remote,
        login,
        tmux: None,
        lend: None,
        exit_notice: None,
        extension: None,
    })
}

/// Authenticates a jump host as the only secure shell hop of a Telnet route.
struct JumpOnly<H>(Arc<H>);
impl<H: AsyncHooks> AsyncHooks for JumpOnly<H> {
    fn before_dial(&self, _: Hop) -> Hook<()> {
        self.0.before_dial(Hop::Jump)
    }
    fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
        self.0.open_dial(Hop::Jump)
    }
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>> {
        self.0.dial_error(ticket)
    }
    fn verify_host_key(&self, _: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict> {
        self.0.verify_host_key(Hop::Jump, key)
    }
    fn credentials(&self, _: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        self.0.credentials(Hop::Jump, cancelled)
    }
    fn auth_banner(&self, _: Hop, text: String) -> Hook<()> {
        self.0.auth_banner(Hop::Jump, text)
    }
}

type Reader = Box<dyn AsyncRead + Send + Unpin>;
type Writer = Box<dyn AsyncWrite + Send + Unpin>;

enum Transport {
    /// Closing wakes a pending read or write; the socket closes with the link.
    Stream {
        read: tokio::sync::Mutex<Reader>,
        write: tokio::sync::Mutex<Writer>,
        stop: watch::Sender<bool>,
    },
    /// Keeps the jump host's forwarding budget for the target stream.
    Jump {
        stream: ByteStream,
        route: Arc<SshSession>,
    },
}
impl Transport {
    fn stream(
        read: impl AsyncRead + Send + Unpin + 'static,
        write: impl AsyncWrite + Send + Unpin + 'static,
    ) -> Self {
        Self::Stream {
            read: tokio::sync::Mutex::new(Box::new(read)),
            write: tokio::sync::Mutex::new(Box::new(write)),
            stop: watch::Sender::new(false),
        }
    }
    fn tcp(stream: tokio::net::TcpStream) -> Self {
        let (read, write) = stream.into_split();
        Self::stream(read, write)
    }
    /// `None` is the end of the stream.
    async fn receive(&self) -> Result<Option<Vec<u8>>, SshError> {
        match self {
            Self::Stream { read, stop, .. } => {
                let mut stopped = stop.subscribe();
                let mut read = read.lock().await;
                let mut buffer = vec![0; READ];
                tokio::select! {
                    _ = stopped.wait_for(|s| *s) => Err(SshError::Cancelled),
                    n = read.read(&mut buffer) => {
                        let n = n?;
                        buffer.truncate(n);
                        Ok((n != 0).then_some(buffer))
                    }
                }
            }
            Self::Jump { stream, .. } => Ok(match stream.read(READ as u32).await? {
                ChannelRead::Data(bytes) => Some(bytes),
                ChannelRead::Eof { .. } => None,
            }),
        }
    }
    async fn send(&self, bytes: &[u8]) -> Result<(), SshError> {
        match self {
            Self::Stream { write, stop, .. } => {
                let mut stopped = stop.subscribe();
                let mut write = write.lock().await;
                tokio::select! {
                    _ = stopped.wait_for(|s| *s) => Err(SshError::Cancelled),
                    sent = async { write.write_all(bytes).await?; write.flush().await } => Ok(sent?),
                }
            }
            Self::Jump { stream, .. } => stream.write(bytes).await,
        }
    }
    fn close(&self) {
        match self {
            Self::Stream { stop, .. } => {
                stop.send_replace(true);
            }
            Self::Jump { stream, route } => {
                stream.close();
                route.close();
            }
        }
    }
}

struct Telnet {
    transport: Transport,
    controls: Arc<TelnetControls>,
    /// Only the single pending write uses it, never across a wait.
    naws: std::sync::Mutex<NawsGate>,
}
impl Telnet {
    fn naws(&self) -> std::sync::MutexGuard<'_, NawsGate> {
        self.naws.lock().unwrap_or_else(|e| e.into_inner())
    }
}
impl Link for Telnet {
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            loop {
                let Some(bytes) = self.transport.receive().await? else {
                    // Telnet has no remote exit status.
                    return Ok(Received::Ended { exit: None });
                };
                let chunk = self.controls.0.receive(&bytes);
                // A partial command or character waits for the next read.
                if !chunk.terminal_utf8.is_empty()
                    || !chunk.wire_reply.is_empty()
                    || chunk.naws_requested
                {
                    return Ok(Received::Output(Chunk {
                        display: chunk.terminal_utf8,
                        wire: chunk.wire_reply,
                        size_due: chunk.naws_requested,
                    }));
                }
            }
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>> {
        Box::pin(async move {
            let bytes = match item {
                // Scroll input is protocol bytes for the remote program, not text.
                Write::Data(bytes, Source::Scroll(..)) => moke_telnet::escape_raw_iac(&bytes),
                Write::Data(bytes, _) => self.controls.0.encode_outbound(&bytes),
                Write::Wire(bytes) => {
                    self.naws().reply(&bytes);
                    bytes
                }
                Write::Resize { size, forced } => self.naws().resize(size.cols, size.rows, forced),
            };
            // Every write failure stops the writer.
            if !bytes.is_empty() {
                self.transport.send(&bytes).await?;
            }
            Ok(())
        })
    }
    fn close(&self) {
        self.transport.close();
    }
}

#[cfg(test)]
mod tests {
    use super::super::fake::*;
    use super::*;
    use moke_telnet::{DO, DONT, IAC, OPT_NAWS, WILL, WONT};
    use tokio::io::{DuplexStream, ReadHalf, WriteHalf, duplex, split};

    /// The test is the server at the other end of an in-memory stream.
    struct Peer {
        read: ReadHalf<DuplexStream>,
        write: WriteHalf<DuplexStream>,
    }
    impl Peer {
        async fn expect(&mut self, bytes: &[u8]) {
            let mut got = vec![0; bytes.len()];
            self.read.read_exact(&mut got).await.unwrap();
            assert_eq!(got, bytes);
        }
        async fn send(&mut self, bytes: &[u8]) {
            self.write.write_all(bytes).await.unwrap();
        }
    }
    /// A link on an in-memory stream with `capacity` bytes in flight. The
    /// connector waits for `release`, standing in for authentication.
    fn link(
        controls: Arc<TelnetControls>,
        capacity: usize,
        release: oneshot::Receiver<()>,
    ) -> (Connector, Peer) {
        let (client, server) = duplex(capacity);
        let (read, write) = split(server);
        let connector: Connector = Box::new(move |_| {
            Box::pin(async move {
                let _ = release.await;
                let (read, write) = split(client);
                Ok(start(Transport::stream(read, write), controls, Login::default()).await?)
            })
        });
        (connector, Peer { read, write })
    }
    async fn shows(session: &Session, part: &str) {
        let mut after = 0;
        while !text(session).await.contains(part) {
            after = session.next(after).await.unwrap().through;
        }
    }
    async fn resize(session: &Session, cols: u16, rows: u16) {
        let size = Size { cols, rows, ..SIZE };
        session
            .turn(move |d| d.control(Mutation::Resize { size, anchor: None }))
            .await
            .unwrap()
            .unwrap();
    }
    async fn send(session: &Session, bytes: &[u8], source: Source) {
        let bytes = bytes.to_vec();
        let sent = session
            .turn(move |d| d.input(Input::Bytes(bytes), source))
            .await
            .unwrap();
        assert_eq!(sent, InputResult::Accepted);
    }
    fn greeting() -> Vec<u8> {
        Engine::new(Charset::Utf8, Backspace::Del, "").build_initial_greeting()
    }
    fn gb18030(text: &str) -> Vec<u8> {
        Engine::new(Charset::Gb18030, Backspace::Del, "").encode_outbound(text.as_bytes())
    }

    #[tokio::test(start_paused = true)]
    async fn naws_follows_negotiation_position_on_the_wire() {
        bounded(async {
            let port = port();
            let (ready_tx, release) = oneshot::channel();
            ready_tx.send(()).unwrap();
            let controls = TelnetControls::new(Charset::Utf8, Backspace::Del);
            let (connector, mut peer) = link(controls, 64, release);
            let session = open(&port, op(1), connector).await;
            let mut seen = until(&port, op(1), ready(op(1))).await;
            peer.expect(&greeting()).await;
            // The first request follows the greeting's offer: no reply, but the size goes out.
            peer.send(&[IAC, DO, OPT_NAWS, b'a']).await;
            peer.expect(&moke_telnet::naws(80, 24)).await;
            resize(&session, 100, 30).await;
            peer.expect(&moke_telnet::naws(100, 30)).await;
            resize(&session, 100, 30).await;
            peer.send(&[IAC, DONT, OPT_NAWS]).await;
            peer.expect(&[IAC, WONT, OPT_NAWS]).await;
            resize(&session, 120, 40).await;
            // Hold the writer behind input the peer does not read yet.
            send(&session, &[b'a'; 200], Source::User).await;
            resize(&session, 90, 25).await;
            peer.send(&[IAC, DO, OPT_NAWS, b'b']).await;
            shows(&session, "ab").await;
            send(&session, b"I", Source::User).await;
            resize(&session, 91, 26).await;
            let mut expected = vec![b'a'; 200];
            expected.extend_from_slice(&[IAC, WILL, OPT_NAWS]);
            expected.extend(moke_telnet::naws(90, 25));
            expected.push(b'I');
            expected.extend(moke_telnet::naws(91, 26));
            peer.expect(&expected).await;
            drop(peer);
            seen.extend(until(&port, op(1), terminal(op(1))).await);
            settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
            let state = session
                .turn(|d| (d.stage, d.exit, d.display_code))
                .await
                .unwrap();
            assert_eq!(state, (Stage::Ended, None, 0));
            assert!(text(&session).await.trim_end().ends_with("finished"));
            finish(&port, op(1), &session).await;
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn charset_backspace_line_endings_and_raw_scroll() {
        bounded(async {
            let port = port();
            let (authenticated, release) = oneshot::channel();
            let controls = TelnetControls::new(Charset::Utf8, Backspace::CtrlH);
            let (connector, mut peer) = link(controls.clone(), 4096, release);
            let session = open(&port, op(1), connector).await;
            // A change while connecting decodes the very first bytes.
            controls.set_charset(Charset::Gb18030);
            authenticated.send(()).unwrap();
            until(&port, op(1), ready(op(1))).await;
            peer.expect(&greeting()).await;
            let banner = "核心交换机🚀\r\n";
            peer.send(&gb18030(banner)).await;
            shows(&session, "核心交换机🚀").await;
            send(&session, "汇聚\x7f\r".as_bytes(), Source::User).await;
            let mut expected = gb18030("汇聚");
            expected.extend_from_slice(b"\x08\r\n");
            peer.expect(&expected).await;
            send(&session, b"ab\r", Source::Submit).await;
            peer.expect(b"ab\r\n").await;
            let scroll = session
                .turn(|d| Source::Scroll(d.token, d.snapshot(0).update.input_generation))
                .await
                .unwrap();
            send(&session, b"\x1b[M`\xff\r", scroll).await;
            peer.expect(b"\x1b[M`\xff\xff\r").await;
            controls.set_charset(Charset::Utf8);
            peer.send("切换\r\n".as_bytes()).await;
            shows(&session, "切换").await;
            drop(peer);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn a_link_connects_only_on_the_runtime_of_its_session() {
        bounded(async {
            let port = port();
            let elsewhere = tokio::runtime::Builder::new_current_thread()
                .build()
                .unwrap();
            let mut seed = seed();
            seed.target.host.telnet = true;
            seed.target.host.endpoint.address = "127.0.0.1".into();
            let controls = TelnetControls::new(Charset::Utf8, Backspace::Del);
            let (membership, connector) = TelnetOptions {
                suppress_login: false,
                controls,
            }
            .link(SshExecutor::new(elsewhere.handle().clone()));
            assert_eq!(
                port.open_session(op(1), seed, membership, connector)
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            let session = port.session(op(1)).await.unwrap().unwrap();
            let mut seen = Vec::new();
            while !seen.iter().any(terminal(op(1))) {
                let batch = port.next_control().await.unwrap();
                assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
                seen.extend(batch.items);
            }
            // It fails before asking the host for anything.
            assert!(!seen.iter().any(|n| matches!(n, Notice::Request { .. })));
            settled_once(&seen, Outcome::Denied, Outcome::Denied);
            let failure = session.turn(|d| d.failure()).await.unwrap();
            assert_eq!(failure, Some(SshError::Callback));
            finish(&port, op(1), &session).await;
            elsewhere.shutdown_background();
        })
        .await;
    }

    /// Records which hop each hook was asked for.
    #[derive(Default)]
    struct Hops(std::sync::Mutex<Vec<Hop>>);
    impl Hops {
        fn note<T: Send + 'static>(&self, hop: Hop, value: T) -> Hook<T> {
            self.0.lock().unwrap().push(hop);
            Box::pin(async move { Ok(value) })
        }
    }
    impl AsyncHooks for Hops {
        fn before_dial(&self, hop: Hop) -> Hook<()> {
            self.note(hop, ())
        }
        fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
            self.note(hop, None)
        }
        fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
            Box::pin(async { Ok(Some("code".into())) })
        }
        fn verify_host_key(&self, hop: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
            self.note(hop, HostKeyVerdict::Trust)
        }
        fn credentials(&self, hop: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
            self.note(hop, Credential::None)
        }
        fn auth_banner(&self, hop: Hop, _: String) -> Hook<()> {
            self.note(hop, ())
        }
    }

    #[tokio::test]
    async fn jump_only_hooks_map_every_hop() {
        let hops = Arc::new(Hops::default());
        let jump = JumpOnly(hops.clone());
        let key = HostKeyInfo {
            key_type: "ssh-ed25519".into(),
            sha256: [0; 32],
            legacy_spki_sha256: None,
        };
        jump.before_dial(Hop::Target).await.unwrap();
        assert!(jump.open_dial(Hop::Target).await.unwrap().is_none());
        jump.verify_host_key(Hop::Target, key).await.unwrap();
        jump.credentials(Hop::Target, Box::new(|| false))
            .await
            .unwrap();
        jump.auth_banner(Hop::Target, String::new()).await.unwrap();
        let ticket = Arc::new(DialTicket {
            host: String::new(),
            port: 0,
            username: String::new(),
            password: String::new(),
        });
        assert_eq!(
            jump.dial_error(ticket).await.unwrap().as_deref(),
            Some("code")
        );
        assert_eq!(*hops.0.lock().unwrap(), [Hop::Jump; 5]);
    }
}
