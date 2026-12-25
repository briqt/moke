// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The Telnet link: one byte stream, dialed directly or opened through a
//! secure shell jump host. Negotiation, character set, line endings and
//! window size reports are encoded where the link reads and writes.
use super::*;
use moke_ssh::{
    ByteStream, ChannelRead, ConnectOptions, Credential, DialTicket, Hop, HostKeyInfo,
    HostKeyVerdict, SshConnect, dial,
    hooks::{AsyncHooks, GatewayLease, Hook, Question},
};
use moke_telnet::{Backspace, Charset, Inbound, NawsGate, Outbound};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use zeroize::Zeroizing;

const READ: usize = 32 * 1024;
/// A peer that never takes the greeting must not hold the session before Ready.
const GREETING: Duration = Duration::from_secs(15);

/// Character set and erase key of a Telnet session. The host replaces them
/// with [`Session::configure`], also while connecting; the link applies the
/// latest before it decodes or encodes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TelnetCoding {
    pub charset: Charset,
    pub backspace: Backspace,
}

/// How a Telnet terminal starts, besides its seed.
pub struct TelnetOptions {
    pub suppress_login: bool,
    /// Used until the host configures the session.
    pub coding: TelnetCoding,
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
    let Opening {
        platform, settings, ..
    } = opening;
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
            platform.ask(platform.authenticated()).await?;
            Transport::Jump { stream, route }
        }
    };
    let login = Login::new(login, options.suppress_login);
    Ok(start(transport, options.coding, settings, login, Some(platform.dial.clone())).await?)
}

/// Sends the greeting before the terminal is ready and hands over the link.
/// The connection owns its protocol state; only the host's latest coding is shared.
async fn start(
    transport: Transport,
    coding: TelnetCoding,
    settings: watch::Receiver<Option<Setting>>,
    login: Login,
    dial: Option<Arc<crate::platform::NetworkDial>>,
) -> Result<Live, SshError> {
    let mut inbound = Inbound::new(coding.charset, "xterm-256color");
    let greeting = inbound.build_initial_greeting();
    // On failure the stream and any jump host route close with the transport.
    tokio::time::timeout(GREETING, transport.send(&greeting)).await??;
    Ok(Live {
        link: Arc::new(Telnet {
            _dial: dial,
            transport,
            reader: tokio::sync::Mutex::new(Reader {
                inbound,
                settings: settings.clone(),
            }),
            writer: tokio::sync::Mutex::new(Writer {
                outbound: Outbound::new(coding.charset, coding.backspace),
                naws: NawsGate::default(),
                settings,
            }),
        }),
        origin: Origin::Remote,
        login,
        tmux: None,
        system: None,
        lend: None,
        dial: None,
        server: None,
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
    fn asks(&self) -> bool {
        self.0.asks()
    }
    fn ask_user(&self, _: Hop, question: Question) -> Hook<Zeroizing<String>> {
        self.0.ask_user(Hop::Jump, question)
    }
}

type BoxRead = Box<dyn AsyncRead + Send + Unpin>;
type BoxWrite = Box<dyn AsyncWrite + Send + Unpin>;

enum Transport {
    /// Closing wakes a pending read or write; the socket closes with the link.
    Stream {
        read: tokio::sync::Mutex<BoxRead>,
        write: tokio::sync::Mutex<BoxWrite>,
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

/// The coding the host chose, once per change seen by one side of the link.
fn chosen(settings: &mut watch::Receiver<Option<Setting>>) -> Option<TelnetCoding> {
    if !settings.has_changed().unwrap_or(false) {
        return None;
    }
    let setting = settings.borrow_and_update();
    setting.as_ref()?.downcast_ref::<TelnetCoding>().copied()
}

struct Reader {
    inbound: Inbound,
    settings: watch::Receiver<Option<Setting>>,
}
struct Writer {
    outbound: Outbound,
    naws: NawsGate,
    settings: watch::Receiver<Option<Setting>>,
}

/// Each side owns its protocol state behind an async lock that only its
/// single pending read or write takes.
struct Telnet {
    _dial: Option<Arc<crate::platform::NetworkDial>>,
    transport: Transport,
    reader: tokio::sync::Mutex<Reader>,
    writer: tokio::sync::Mutex<Writer>,
}
impl Link for Telnet {
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            let mut side = self.reader.lock().await;
            let mut quiet = 0;
            loop {
                let Some(bytes) = self.transport.receive().await? else {
                    // Telnet has no remote exit status.
                    return Ok(Received::Ended {
                        exit: None,
                    });
                };
                if let Some(coding) = chosen(&mut side.settings) {
                    side.inbound.set_charset(coding.charset);
                }
                let chunk = side.inbound.receive(&bytes);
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
                // A long run of negotiation without output still lets the
                // session serve its writes, commands and closing.
                quiet += bytes.len();
                if quiet >= READ {
                    quiet = 0;
                    tokio::task::yield_now().await;
                }
            }
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>> {
        Box::pin(async move {
            let mut side = self.writer.lock().await;
            if let Some(coding) = chosen(&mut side.settings) {
                side.outbound.set_charset(coding.charset);
                side.outbound.set_backspace(coding.backspace);
            }
            let bytes = match item {
                // Scroll input is protocol bytes for the remote program, not text.
                Write::Data(bytes, Source::Scroll(..)) => moke_telnet::escape_raw_iac(&bytes),
                Write::Data(bytes, _) => side.outbound.encode(&bytes),
                Write::Wire(bytes) => {
                    side.naws.reply(&bytes);
                    bytes
                }
                Write::Resize { size, forced } => side.naws.resize(size.cols, size.rows, forced),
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
        coding: TelnetCoding,
        capacity: usize,
        release: oneshot::Receiver<()>,
    ) -> (Connector, Peer) {
        let (client, server) = duplex(capacity);
        let (read, write) = split(server);
        let connector: Connector = Box::new(move |opening| {
            Box::pin(async move {
                let _ = release.await;
                let (read, write) = split(client);
                let transport = Transport::stream(read, write);
                Ok(start(transport, coding, opening.settings, Login::default(), None).await?)
            })
        });
        (connector, Peer { read, write })
    }
    fn coding(charset: Charset, backspace: Backspace) -> TelnetCoding {
        TelnetCoding { charset, backspace }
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
        Inbound::new(Charset::Utf8, "").build_initial_greeting()
    }
    fn gb18030(text: &str) -> Vec<u8> {
        Outbound::new(Charset::Gb18030, Backspace::Del).encode(text.as_bytes())
    }

    #[tokio::test(start_paused = true)]
    async fn naws_follows_negotiation_position_on_the_wire() {
        bounded(async {
            let port = port();
            let (ready_tx, release) = oneshot::channel();
            ready_tx.send(()).unwrap();
            let (connector, mut peer) = link(coding(Charset::Utf8, Backspace::Del), 64, release);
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
            let initial = coding(Charset::Utf8, Backspace::Del);
            let (connector, mut peer) = link(initial, 4096, release);
            let session = open(&port, op(1), connector).await;
            // Changes while connecting decode the very first bytes; the last one counts.
            session.configure(Arc::new(coding(Charset::Utf8, Backspace::Del)));
            session.configure(Arc::new(coding(Charset::Gb18030, Backspace::CtrlH)));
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
            session.configure(Arc::new(coding(Charset::Utf8, Backspace::CtrlH)));
            peer.send("切换\r\n".as_bytes()).await;
            shows(&session, "切换").await;
            drop(peer);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn a_greeting_the_peer_never_takes_fails_once_in_time() {
        bounded(async {
            let port = port();
            let (authenticated, release) = oneshot::channel();
            authenticated.send(()).unwrap();
            let (connector, mut peer) = link(coding(Charset::Utf8, Backspace::Del), 4, release);
            let session = open(&port, op(1), connector).await;
            let seen = until(&port, op(1), terminal(op(1))).await;
            settled_once(&seen, Outcome::Denied, Outcome::Denied);
            let state = session
                .turn(|d| (d.stage, d.display_code, d.failure()))
                .await
                .unwrap();
            let timeout = SshError::Io {
                kind: moke_ssh::IoKind::Timeout,
            };
            assert_eq!(state, (Stage::Failed, -1, Some(timeout)));
            // The peer reads what fit and then the end of the stream.
            let mut rest = Vec::new();
            peer.read.read_to_end(&mut rest).await.unwrap();
            assert_eq!(rest, greeting()[..4]);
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
            let (membership, connector) = TelnetOptions {
                suppress_login: false,
                coding: coding(Charset::Utf8, Backspace::Del),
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
        fn asks(&self) -> bool {
            true
        }
        fn ask_user(&self, hop: Hop, question: Question) -> Hook<Zeroizing<String>> {
            self.note(hop, question.prompt.into())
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
        let question = Question {
            lead: String::new(),
            prompt: "Code: ".into(),
            echo: true,
        };
        assert!(jump.asks());
        let answer = jump.ask_user(Hop::Target, question).await.unwrap();
        assert_eq!(answer.as_str(), "Code: ");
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
        assert_eq!(*hops.0.lock().unwrap(), [Hop::Jump; 6]);
    }
}
