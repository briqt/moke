// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A scripted link and trunk rules in virtual time.
use super::*;
use crate::platform::Progress;
use std::sync::atomic::AtomicUsize;

/// Reads come from a script. Writes are recorded in order and can be held.
pub(super) struct Fake {
    script: mpsc::UnboundedSender<Result<Received, SshError>>,
    reads: tokio::sync::Mutex<mpsc::UnboundedReceiver<Result<Received, SshError>>>,
    writes: watch::Sender<Vec<Write>>,
    held: watch::Sender<bool>,
    taken: watch::Sender<usize>,
    fail: std::sync::Mutex<Option<WriteError>>,
    presentation: std::sync::OnceLock<crate::udp::Control>,
    taking: std::sync::OnceLock<Box<dyn Fn(usize) + Send + Sync>>,
    closes: AtomicUsize,
}
impl Fake {
    pub(super) fn new() -> Arc<Self> {
        let (script, reads) = mpsc::unbounded_channel();
        Arc::new(Self {
            script,
            reads: tokio::sync::Mutex::new(reads),
            writes: watch::Sender::new(Vec::new()),
            held: watch::Sender::new(false),
            taken: watch::Sender::new(0),
            fail: std::sync::Mutex::new(None),
            presentation: Default::default(),
            taking: Default::default(),
            closes: AtomicUsize::new(0),
        })
    }
    pub(super) fn push(&self, item: Result<Received, SshError>) {
        self.script.send(item).unwrap();
    }
    pub(super) fn output(&self, display: &[u8]) {
        self.chunk(display, b"", false);
    }
    pub(super) fn chunk(&self, display: &[u8], wire: &[u8], size_due: bool) {
        self.push(Ok(Received::Output(Chunk {
            display: display.to_vec(),
            wire: wire.to_vec(),
            size_due,
        })));
    }
    /// While held, a write is recorded and then waits for release.
    pub(super) fn hold(&self, held: bool) {
        self.held.send_replace(held);
    }
    /// The next write is recorded and then fails.
    pub(super) fn fail_next(&self, error: WriteError) {
        *self.fail.lock().unwrap() = Some(error);
    }
    pub(super) fn end(&self, exit: Option<u32>) {
        self.push(Ok(Received::Ended { exit }));
    }
    pub(super) fn writes(&self) -> Vec<Write> {
        self.writes.borrow().clone()
    }
    pub(super) async fn wait_writes(&self, count: usize) -> Vec<Write> {
        self.writes
            .subscribe()
            .wait_for(|w| w.len() >= count)
            .await
            .unwrap()
            .clone()
    }
    /// The owner handles a read before it can wait again, so once `count`
    /// reads were taken their effects on the queue are in place.
    pub(super) async fn consumed(&self, count: usize) {
        let mut taken = self.taken.subscribe();
        taken.wait_for(|n| *n >= count).await.unwrap();
    }
    pub(super) fn closes(&self) -> usize {
        self.closes.load(Ordering::Acquire)
    }
    pub(super) fn live(self: &Arc<Self>) -> Live {
        Live {
            link: self.clone(),
            origin: Origin::Remote,
            login: Login::default(),
            tmux: None,
            system: None,
            lend: None,
            dial: None,
            server: None,
            exit_notice: None,
            extension: None,
        }
    }
    pub(super) fn connector(self: &Arc<Self>) -> Connector {
        let live = self.live();
        connector(async move { Ok(live) })
    }
}
impl Link for Fake {
    fn presentation(&self) -> Option<crate::udp::Control> {
        self.presentation.get().cloned()
    }
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            let mut reads = self.reads.lock().await;
            match reads.recv().await {
                Some(item) => {
                    self.taken.send_modify(|n| *n += 1);
                    item
                }
                None => std::future::pending().await,
            }
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>> {
        Box::pin(async move {
            if let (Write::Data(bytes, _), Some(take)) = (&item, self.taking.get()) {
                take(bytes.len());
            }
            self.writes.send_modify(|w| w.push(item));
            if let Some(error) = self.fail.lock().unwrap().take() {
                return Err(error);
            }
            let mut held = self.held.subscribe();
            let _ = held.wait_for(|h| !*h).await;
            Ok(())
        })
    }
    fn close(&self) {
        self.closes.fetch_add(1, Ordering::AcqRel);
    }
}

pub(super) const SIZE: Size = Size {
    cols: 80,
    rows: 24,
    cell_width: 8,
    cell_height: 16,
};

pub(crate) fn seed() -> Seed {
    use moke_domain::{RouteAuth, RouteEndpoint};
    Seed {
        id: "scripted".into(),
        target: EffectiveTarget {
            host: RouteHost {
                id: "s".into(),
                telnet: false,
                use_mosh: false,
                auth: RouteAuth::Password,
                network_id: String::new(),
                jump_id: String::new(),
                endpoint: RouteEndpoint {
                    address: String::new(),
                    port: 22,
                    username: String::new(),
                },
            },
            jump: None,
            network: None,
        },
        epoch: 0,
        text: Text {
            connecting: "connecting".into(),
            failed: "generic failure".into(),
            errors: [("Auth".to_string(), "auth failure".to_string())].into(),
            disconnected: "lost".into(),
            normal: "finished".into(),
            interrupted: "interrupted".into(),
            command_exit: "{command} exited {code}".into(),
        },
        size: SIZE,
        cursor: 0,
        palette: None,
        forwards: Vec::new(),
    }
}

pub(crate) fn port() -> Port {
    Port::start(
        &tokio::runtime::Handle::current(),
        1,
        Arc::new(crate::port::SystemClock(tokio::time::Instant::now())),
    )
}
pub(super) fn op(serial: u64) -> OperationId {
    OperationId {
        instance: 1,
        serial,
    }
}
pub(crate) fn connector(
    run: impl Future<Output = Result<Live, Failure>> + Send + 'static,
) -> Connector {
    Box::new(move |_| Box::pin(run))
}
pub(crate) async fn open(port: &Port, op: OperationId, connector: Connector) -> Session {
    assert_eq!(
        port.open_session(op, seed(), Membership::Absent, connector)
            .await
            .unwrap(),
        Admission::Accepted
    );
    port.session(op).await.unwrap().unwrap()
}
/// Acknowledges control batches until `last` matches, returning this owner's notices.
pub(super) async fn until(
    port: &Port,
    op: OperationId,
    last: impl Fn(&Notice) -> bool,
) -> Vec<Notice> {
    let mut seen = Vec::new();
    loop {
        let batch = port.next_control().await.unwrap();
        assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
        let done = batch.items.iter().any(&last);
        seen.extend(batch.items.into_iter().filter(|n| {
            matches!(n, Notice::Result { op: o, .. } | Notice::Terminal { op: o, .. } if *o == op)
        }));
        if done {
            return seen;
        }
    }
}
pub(super) fn ready(op: OperationId) -> impl Fn(&Notice) -> bool {
    move |n| matches!(n, Notice::Result { op: o, .. } if *o == op)
}
pub(super) fn terminal(op: OperationId) -> impl Fn(&Notice) -> bool {
    move |n| matches!(n, Notice::Terminal { op: o, .. } if *o == op)
}
/// Exactly one result and one terminal notice, in that order.
pub(super) fn settled_once(seen: &[Notice], result: Outcome, end: Outcome) {
    assert!(
        matches!(seen, [Notice::Result { outcome: r, .. }, Notice::Terminal { outcome: t, .. }] if *r == result && *t == end),
        "{seen:?}"
    );
}
pub(super) async fn text(session: &Session) -> String {
    session
        .turn(|d| d.terminal().transcript_text().unwrap())
        .await
        .unwrap()
}
fn ordered(text: &str, parts: &[&str]) {
    let mut at = 0;
    for part in parts {
        let found = text[at..]
            .find(part)
            .unwrap_or_else(|| panic!("{part:?} missing after {at} in {text:?}"));
        at += found + part.len();
    }
}
pub(super) async fn finish(port: &Port, op: OperationId, session: &Session) {
    session.stop();
    assert!(port.dispose(op).await.unwrap());
}
/// Virtual time only advances while every task waits. A wedged test fails
/// at this bound instead of hanging.
pub(super) async fn bounded(test: impl Future<Output = ()>) {
    tokio::time::timeout(Duration::from_secs(3600), test)
        .await
        .unwrap();
}

#[tokio::test(start_paused = true)]
async fn link_events_reach_the_screen_in_order_and_settle_once() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let mut live = fake.live();
        live.exit_notice = Some("job".into());
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        let mut seen = until(&port, op(1), ready(op(1))).await;
        fake.output(b"hello");
        assert_eq!(
            session
                .turn(|d| d.input(Input::Bytes(b"x".to_vec()), Source::User))
                .await
                .unwrap(),
            InputResult::Accepted
        );
        assert_eq!(
            fake.wait_writes(2).await,
            [
                Write::Resize {
                    size: pty(SIZE),
                    forced: false
                },
                Write::Data(b"x".to_vec(), Source::User)
            ]
        );
        fake.end(Some(3));
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        let state = session
            .turn(|d| (d.stage, d.exit, d.display_code))
            .await
            .unwrap();
        assert_eq!(state, (Stage::Ended, Some(3), 0));
        ordered(
            &text(&session).await,
            &["connecting", "hello", "job exited 3", "finished"],
        );
        assert_eq!(fake.closes(), 1);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_drawn_link_ends_with_the_plain_line_and_never_a_failure_code() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let mut live = fake.live();
        live.origin = Origin::Rendered;
        // A drawn screen has no remote command to report.
        live.exit_notice = Some("job".into());
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        until(&port, op(1), ready(op(1))).await;
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        let state = session
            .turn(|d| (d.stage, d.exit, d.display_code, d.failure_key.clone()))
            .await
            .unwrap();
        assert_eq!(state, (Stage::Ended, None, 0, String::new()));
        let shown = text(&session).await;
        ordered(&shown, &["connecting", "finished"]);
        assert!(!shown.contains("job exited") && !shown.contains("interrupted"));
        finish(&port, op(1), &session).await;
        let session = open(
            &port,
            op(4),
            connector(async {
                Err(Failure {
                    error: SshError::Callback,
                    key: "MoshServerMissing".into(),
                    rejected: false,
                })
            }),
        )
        .await;
        until(&port, op(4), terminal(op(4))).await;
        assert_eq!(
            session.turn(|d| d.snapshot(0).failure_key).await.unwrap(),
            "MoshServerMissing"
        );
        finish(&port, op(4), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_companion_starts_only_when_admitted_with_its_session() {
    bounded(async {
        let port = port();
        let started = Arc::new(AtomicUsize::new(0));
        let companion = |serial| {
            let started = started.clone();
            Companion {
                op: op(serial),
                start: Box::new(move || {
                    started.fetch_add(1, Ordering::AcqRel);
                }),
            }
        };
        let open = |serial, guard| {
            let port = port.clone();
            let companion = companion(guard);
            async move {
                port.open_guarded(op(serial), seed(), Membership::Absent, Fake::new().connector(), companion)
                    .await
                    .unwrap()
            }
        };
        assert_eq!(open(1, 2).await, Admission::Accepted);
        assert_eq!(started.load(Ordering::Acquire), 1);
        assert_eq!(open(3, 2).await, Admission::Invalid);
        assert_eq!(open(2, 4).await, Admission::Duplicate);
        assert_eq!(started.load(Ordering::Acquire), 1);
        assert!(port.session(op(3)).await.unwrap().is_none());
        assert_eq!(
            port.operation(op(2)).await.unwrap().unwrap().phase,
            crate::executor::Phase::Open
        );
        let session = port.session(op(1)).await.unwrap().unwrap();
        until(&port, op(1), ready(op(1))).await;
        port.dispatch(|l, _| l.close(op(2), Outcome::Succeeded))
            .await
            .unwrap();
        until(&port, op(2), terminal(op(2))).await;
        assert!(port.dispose(op(2)).await.unwrap());
        session.stop();
        until(&port, op(1), terminal(op(1))).await;
        assert!(port.dispose(op(1)).await.unwrap());
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn connection_failures_choose_one_line_and_one_terminal_state() {
    bounded(async {
        let port = port();
        let failure = |key: &str, rejected| Failure {
            error: SshError::AuthFailed,
            key: key.into(),
            rejected,
        };
        let cases = [
            (failure("Auth", false), None, "auth failure", Stage::Failed),
            (failure("Auth", true), None, "auth failure", Stage::Rejected),
            (
                failure("Auth", false),
                Some("diagnostic"),
                "diagnostic",
                Stage::Failed,
            ),
            (failure("", false), None, "generic failure", Stage::Failed),
        ];
        for (serial, (failure, reason, line, stage)) in (1..).zip(cases) {
            let session = open(
                &port,
                op(serial),
                Box::new(move |opening| {
                    Box::pin(async move {
                        if let Some(reason) = reason {
                            let notices = &opening.platform.notices;
                            notices
                                .send(Progress::Failure(reason.into()))
                                .await
                                .unwrap();
                        }
                        Err(failure)
                    })
                }),
            )
            .await;
            let seen = until(&port, op(serial), terminal(op(serial))).await;
            settled_once(&seen, Outcome::Denied, Outcome::Denied);
            let state = session
                .turn(|d| (d.stage, d.display_code, d.failure()))
                .await
                .unwrap();
            assert_eq!(state, (stage, -1, Some(SshError::AuthFailed)));
            let shown = text(&session).await;
            ordered(&shown, &["connecting", line]);
            for other in ["auth failure", "diagnostic", "generic failure"] {
                assert_eq!(shown.contains(other), other == line, "{shown:?}");
            }
            finish(&port, op(serial), &session).await;
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_established_link_closes_once_when_cancelled_at_once_or_after_a_screen_fault() {
    bounded(async {
        let port = port();
        // Cancellation wins after the connector produced its link.
        let fake = Fake::new();
        let live = fake.live();
        let (handoff, received) = oneshot::channel::<Session>();
        let session = open(
            &port,
            op(1),
            connector(async move {
                received.await.unwrap().stop();
                Ok(live)
            }),
        )
        .await;
        assert!(handoff.send(session.clone()).is_ok());
        let seen = until(&port, op(1), terminal(op(1))).await;
        settled_once(&seen, Outcome::Cancelled, Outcome::Cancelled);
        assert_eq!(session.next(0).await.err(), Some(Gone::Stopped));
        assert_eq!(fake.closes(), 1);
        assert!(fake.writes().is_empty());
        assert!(port.dispose(op(1)).await.unwrap());

        // The screen rejects output after it became ready.
        let fake = Fake::new();
        let live = fake.live();
        let session = open(&port, op(2), connector(async move { Ok(live) })).await;
        let mut seen = until(&port, op(2), ready(op(2))).await;
        session
            .turn(|d| d.apply(Mutation::Eof))
            .await
            .unwrap()
            .unwrap();
        fake.output(b"late");
        seen.extend(until(&port, op(2), terminal(op(2))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::EngineFault);
        let state = session
            .turn(|d| (d.stage, d.access.is_none()))
            .await
            .unwrap();
        assert_eq!(state, (Stage::EngineFault, true));
        // Forwards were revoked with the access.
        assert_eq!(session.forward_start(1, web(), None), Admission::Accepted);
        let outcome = session.forward_outcome(1).await;
        assert!(matches!(outcome, Some(crate::forward::Conclusion::Failed { .. })));
        assert_eq!(fake.closes(), 1);

        // No screen could be made in the first place.
        let mut unusable = seed();
        unusable.size.cols = 0;
        let opened = port.open_session(op(3), unusable, Membership::Absent, connector(std::future::pending()));
        assert_eq!(opened.await.unwrap(), Admission::Accepted);
        let screenless = port.session(op(3)).await.unwrap().unwrap();
        let seen = until(&port, op(3), terminal(op(3))).await;
        settled_once(&seen, Outcome::EngineFault, Outcome::EngineFault);

        // A stop that follows a fault releases what is left and hides nothing.
        for (serial, session) in [(2, session), (3, screenless)] {
            port.cancel(op(serial)).await.unwrap();
            session.tx.closed().await;
            assert_eq!(session.next(0).await.err(), Some(Gone::Closed));
            assert!(port.dispose(op(serial)).await.unwrap());
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn admission_follows_how_a_session_joins_the_multiplexer() {
    use moke_domain::tmux_machine::{TmuxInput, TmuxReady, TmuxRegistration};
    bounded(async {
        let port = port();
        port.tmux_start().await.unwrap();
        let batches = || port.dispatch(|l, _| l.tmux.driver().batches());
        // Outside the multiplexer: admitted, and the hub never hears of it.
        let before = batches().await.unwrap();
        let fake = Fake::new();
        let live = fake.live();
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        let mut seen = until(&port, op(1), ready(op(1))).await;
        fake.end(None);
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        assert_eq!(batches().await.unwrap(), before);
        finish(&port, op(1), &session).await;

        let registered = |id: &str| {
            let mut seed = seed();
            seed.id = id.into();
            let registration = TmuxRegistration {
                scope: seed.scope(),
                host_id: "s".into(),
                network_id: None,
                intent: moke_domain::TmuxIntent::None,
                ready: None,
                ticket: 0,
                persistent: false,
                uses_mosh: false,
                ssh_fallback: false,
            };
            (
                seed,
                TmuxInput::Register {
                    connection: registration,
                },
            )
        };
        let (taken, register) = registered("taken");
        assert!(port.tmux_fact(register).await.unwrap().accepted);
        let scope = taken.scope();
        assert_eq!(
            port.open_session(op(2), taken, Membership::Absent, Fake::new().connector())
                .await
                .unwrap(),
            Admission::Invalid
        );
        // A registered data connection is attached. Only the kernel reports for it.
        let fake = Fake::new();
        let executor = SshExecutor::new(tokio::runtime::Handle::current());
        let (taken, _) = registered("taken");
        assert_eq!(
            port.open_session(op(3), taken, Membership::Data(executor), fake.connector())
                .await
                .unwrap(),
            Admission::Accepted
        );
        let session = port.session(op(3)).await.unwrap().unwrap();
        let mut seen = until(&port, op(3), ready(op(3))).await;
        let host_ready = TmuxInput::Ready {
            scope: scope.clone(),
            ready: TmuxReady {
                nonce: None,
                capability: None,
                require_owner: false,
            },
        };
        assert!(!port.tmux_fact(host_ready).await.unwrap().accepted);
        let host_eof = TmuxInput::Eof { scope };
        assert!(!port.tmux_fact(host_eof).await.unwrap().accepted);
        fake.end(None);
        seen.extend(until(&port, op(3), terminal(op(3))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        finish(&port, op(3), &session).await;
        // A registered connection the kernel does not serve still reports through its host.
        let (other, register) = registered("other");
        assert!(port.tmux_fact(register).await.unwrap().accepted);
        let host_eof = TmuxInput::Eof {
            scope: other.scope(),
        };
        assert!(port.tmux_fact(host_eof).await.unwrap().accepted);
    })
    .await;
}

// The writer would end the process, and the tests with it.
#[tokio::test(start_paused = true)]
async fn a_panic_over_tmux_costs_no_terminal() {
    use crate::tmux::TmuxDelivery;
    use moke_domain::{TmuxIntent, TmuxScope, tmux_machine::*};
    /// Everything there is for the host, acknowledged.
    async fn delivered(port: &Port) -> Vec<TmuxDelivery> {
        let mut all = Vec::new();
        while port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
            let batch = port.next_control().await.unwrap();
            for item in &batch.items {
                if let Notice::Tmux { sequence } = item {
                    all.push(port.tmux_delivery(*sequence).await.unwrap().unwrap());
                }
            }
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
        }
        all
    }
    async fn fail_next(port: &Port) {
        port.dispatch(|l, _| l.tmux.fail_after(0)).await.unwrap();
    }
    async fn terminal(port: &Port, serial: u64, name: &str) -> (Arc<Fake>, Session, TmuxScope) {
        let mut seed = seed();
        seed.id = name.into();
        let scope = seed.scope();
        let connection = TmuxRegistration {
            scope: scope.clone(),
            host_id: "s".into(),
            network_id: None,
            intent: TmuxIntent::Restore {
                name: "work".into(),
                socket_path: None,
            },
            ready: Some(TmuxReady {
                nonce: None,
                capability: None,
                require_owner: false,
            }),
            ticket: 0,
            persistent: false,
            uses_mosh: false,
            ssh_fallback: false,
        };
        let register = port.tmux_fact(TmuxInput::Register { connection }).await;
        assert!(register.unwrap().accepted);
        let fake = Fake::new();
        let member = Membership::Data(SshExecutor::new(port.handle.clone()));
        let admitted = port.open_session(op(serial), seed, member, fake.connector());
        assert_eq!(admitted.await.unwrap(), Admission::Accepted);
        let session = port.session(op(serial)).await.unwrap().unwrap();
        fake.wait_writes(1).await;
        (fake, session, scope)
    }
    /// What it sends arrives, and so does what it is sent.
    async fn talks(fake: &Fake, session: &Session) {
        let writes = fake.writes().len();
        let typed = session.turn(|d| d.input(Input::Bytes(b"x".to_vec()), Source::User));
        assert_eq!(typed.await.unwrap(), InputResult::Accepted);
        fake.wait_writes(writes + 1).await;
        fake.output(format!("answer {writes}.").as_bytes());
        while !text(session).await.contains(&format!("answer {writes}.")) {
            tokio::task::yield_now().await;
        }
    }
    let refresh = async |port: &Port, serial, scope: &TmuxScope| {
        let asked = port.tmux_submit(op(serial), scope.clone(), TmuxAction::Refresh);
        asked.await.unwrap()
    };
    bounded(async {
        let port = port();
        port.tmux_start().await.unwrap();
        let (fake, first, scope) = terminal(&port, 1, "a").await;
        let (other_fake, second, other) = terminal(&port, 2, "b").await;
        delivered(&port).await;
        // Its read does not start as long as the network is looked at again.
        first.begin_resume(1);
        assert_eq!(refresh(&port, 11, &scope).await, Admission::Accepted);
        let waiting = tokio::spawn({
            let port = port.clone();
            async move { port.tmux_result(op(11)).await.unwrap() }
        });

        // The next request meets the panic, and hears that nothing came of it.
        // So does the one that waited.
        fail_next(&port).await;
        assert_eq!(refresh(&port, 12, &other).await, Admission::Invalid);
        let shown = delivered(&port).await;
        assert!(waiting.await.unwrap().is_none());
        first.reconcile_resume(1, true);
        for scope in [&scope, &other] {
            let mut views = shown.iter().flat_map(|d| &d.views);
            let last = views.rfind(|v| v.scope == *scope).unwrap();
            assert_eq!(last.phase, TmuxPhase::Error);
            assert_eq!(last.problem, Some(TmuxProblem::ProbeUnavailable));
        }
        talks(&fake, &first).await;
        talks(&other_fake, &second).await;
        // Their panels stay like that. What comes in their place still knows
        // what to open.
        assert_eq!(refresh(&port, 13, &scope).await, Admission::Invalid);
        assert!(port.tmux_snapshot(scope.clone()).await.unwrap().is_none());
        let intent = port.tmux_intent(scope.clone()).await.unwrap();
        assert!(matches!(intent, Some(TmuxIntent::Restore { name, .. }) if name == "work"));

        // A connection made from now on is looked after as ever.
        let (_, _, third) = terminal(&port, 3, "c").await;
        delivered(&port).await;
        assert_eq!(refresh(&port, 14, &third).await, Admission::Accepted);

        // A panic over a registration, a ticket or a passing moment.
        fail_next(&port).await;
        let (fake, fourth, scope) = terminal(&port, 4, "d").await;
        talks(&fake, &fourth).await;
        fail_next(&port).await;
        let host_id = "s".into();
        let issued = port.tmux_fact(TmuxInput::Issue { host_id }).await.unwrap();
        assert!(issued.ticket.is_some());
        fail_next(&port).await;
        let looked = port.tmux_fact(TmuxInput::Tick { now_ns: u64::MAX }).await;
        assert!(!looked.unwrap().accepted);
        for (fake, session) in [(&fake, &fourth), (&other_fake, &second)] {
            talks(fake, session).await;
        }
        let closed = port.tmux_fact(TmuxInput::Close { scope }).await;
        assert!(closed.unwrap().accepted);
        for session in [first, second, fourth] {
            session.stop();
        }
        delivered(&port).await;
        assert!(port.tmux_finish().await.unwrap());
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn rendered_output_settles_into_history_and_logs_in_after_a_fixed_delay() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let mut live = fake.live();
        live.origin = Origin::Rendered;
        live.login = Login::fixed("login".into(), false, Duration::from_millis(1500));
        let (reported, ready_at) = oneshot::channel();
        let session = open(
            &port,
            op(1),
            connector(async move {
                reported.send(tokio::time::Instant::now()).unwrap();
                Ok(live)
            }),
        )
        .await;
        let ready_at = ready_at.await.unwrap();
        let mut seen = until(&port, op(1), ready(op(1))).await;
        fake.output(b"\x1b[?1049h");
        for row in 0..30 {
            fake.output(format!("drawn {row}\r\n").as_bytes());
        }
        fake.output(b"\x1b[?1049l");
        let writes = fake.wait_writes(2).await;
        // Output never moves a fixed login delay.
        assert_eq!(ready_at.elapsed(), Duration::from_millis(1500));
        assert_eq!(writes[1], Write::Data(b"login\r".to_vec(), Source::Login));
        fake.output(b"more");
        fake.end(None);
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        assert_eq!(fake.writes().len(), 2);
        ordered(&text(&session).await, &["drawn 0", "drawn 29", "more"]);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn negotiation_alone_does_not_start_the_login_timer() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let mut live = fake.live();
        live.login = Login::new("login".into(), false);
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        let mut seen = until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        for round in 0..6 {
            if round % 2 == 0 {
                fake.chunk(b"", b"\xff\xfb\x01", false);
            } else {
                fake.chunk(b"", b"", true);
            }
            fake.wait_writes(2 + round).await;
            tokio::time::advance(Duration::from_secs(1)).await;
        }
        assert!(!fake.writes().iter().any(|w| matches!(w, Write::Data(..))));
        let shown = tokio::time::Instant::now();
        fake.output(b"prompt");
        let writes = fake.wait_writes(8).await;
        assert_eq!(shown.elapsed(), Duration::from_millis(250));
        assert_eq!(writes[7], Write::Data(b"login\r".to_vec(), Source::Login));
        tokio::time::advance(Duration::from_secs(10)).await;
        fake.output(b"later");
        fake.end(None);
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        assert_eq!(fake.writes().len(), 8);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn link_replies_go_out_verbatim_and_an_unanswerable_peer_ends_the_session() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let live = fake.live();
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        let mut seen = until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        fake.chunk(b"", b"\xff\xfb\x18", false);
        fake.chunk(b"shown", b"\xff\xfd\x01", false);
        assert_eq!(
            fake.wait_writes(3).await[1..],
            [
                Write::Wire(b"\xff\xfb\x18".to_vec()),
                Write::Wire(b"\xff\xfd\x01".to_vec())
            ]
        );
        // One reply waits in the link, one fits the budget, the next does not.
        fake.hold(true);
        fake.chunk(b"", &[1; 40 << 10], false);
        fake.wait_writes(4).await;
        fake.chunk(b"", &[2; 40 << 10], false);
        fake.chunk(b"last words\r\n", &[3; 40 << 10], true);
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        let state = session
            .turn(|d| (d.stage, d.display_code, d.failure()))
            .await
            .unwrap();
        assert!(matches!(
            state,
            (Stage::Ended, 1, Some(SshError::Protocol { .. }))
        ));
        assert_eq!(fake.writes().len(), 4);
        ordered(
            &text(&session).await,
            &["shown", "last words", "lost", "interrupted"],
        );
        assert_eq!(fake.closes(), 1);
        finish(&port, op(1), &session).await;
    })
    .await;
}

/// Whoever asks may wait for each answer, so none is left out unsaid.
#[tokio::test(start_paused = true)]
async fn terminal_replies_all_go_out_or_the_session_ends() {
    const ASKED: usize = 3000;
    let ask = |times: usize| b"\x1b[c".repeat(times);
    let count = |fake: &Fake| -> usize {
        let writes = fake.writes();
        let replies = writes.iter().filter_map(|w| match w {
            Write::Data(bytes, Source::Reply) => Some(bytes),
            _ => None,
        });
        replies
            .map(|r| r.iter().filter(|b| **b == b'c').count())
            .sum()
    };
    bounded(async {
        // A peer that reads has all of them, however many it asked for.
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        for part in 1..=ASKED / 100 {
            fake.output(&ask(100));
            let mut writes = fake.writes.subscribe();
            writes
                .wait_for(|_| count(&fake) == part * 100)
                .await
                .unwrap();
        }
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        assert!(session.turn(|d| d.failure()).await.unwrap().is_none());
        finish(&port, op(1), &session).await;
        // Those of one read, or of many while the peer takes none.
        for (serial, reads) in [(2, 1), (3, 30)] {
            let fake = Fake::new();
            let session = open(&port, op(serial), fake.connector()).await;
            let mut seen = until(&port, op(serial), ready(op(serial))).await;
            fake.wait_writes(1).await;
            fake.hold(true);
            for read in 0..reads {
                let mut bytes = format!("read {read}\r\n").into_bytes();
                bytes.extend(ask(ASKED / reads));
                fake.output(&bytes);
            }
            seen.extend(until(&port, op(serial), terminal(op(serial))).await);
            settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
            let state = session
                .turn(|d| (d.stage, d.display_code, d.failure()))
                .await
                .unwrap();
            assert!(
                matches!(state, (Stage::Ended, 1, Some(SshError::Protocol { .. }))),
                "{state:?}"
            );
            ordered(&text(&session).await, &["read 0", "interrupted"]);
            assert_eq!(fake.closes(), 1);
            finish(&port, op(serial), &session).await;
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn only_a_fatal_write_failure_stops_writing_and_reading_continues() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let live = fake.live();
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        let mut seen = until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        let input =
            |byte: u8| session.turn(move |d| d.input(Input::Bytes(vec![byte]), Source::User));
        fake.fail_next(WriteError::Recoverable);
        assert_eq!(input(b'a').await.unwrap(), InputResult::Accepted);
        fake.wait_writes(2).await;
        assert_eq!(input(b'b').await.unwrap(), InputResult::Accepted);
        fake.wait_writes(3).await;
        fake.fail_next(WriteError::Fatal(SshError::Cancelled));
        assert_eq!(input(b'c').await.unwrap(), InputResult::Accepted);
        fake.wait_writes(4).await;
        assert_eq!(input(b'd').await.unwrap(), InputResult::Accepted);
        fake.output(b"still reading");
        fake.end(None);
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        let sent: Vec<_> = fake.writes()[1..]
            .iter()
            .map(|w| match w {
                Write::Data(bytes, _) => bytes[0],
                _ => panic!("{w:?}"),
            })
            .collect();
        assert_eq!(sent, b"abc");
        ordered(&text(&session).await, &["still reading", "finished"]);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn the_link_extension_is_available_only_while_ready() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let mut live = fake.live();
        let extension: Arc<dyn std::any::Any + Send + Sync> = Arc::new(7u8);
        live.extension = Some(extension.clone());
        let (go, gate) = oneshot::channel::<()>();
        let session = open(
            &port,
            op(1),
            connector(async move {
                gate.await.unwrap();
                Ok(live)
            }),
        )
        .await;
        assert!(session.extension().await.is_none());
        go.send(()).unwrap();
        let mut seen = until(&port, op(1), ready(op(1))).await;
        let shared = session.extension().await.unwrap();
        assert!(Arc::ptr_eq(&shared, &extension));
        assert_eq!(shared.downcast_ref::<u8>(), Some(&7));
        fake.end(None);
        seen.extend(until(&port, op(1), terminal(op(1))).await);
        settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
        assert!(session.extension().await.is_none());
        finish(&port, op(1), &session).await;
    })
    .await;
}

fn grid(cols: u16) -> Pty {
    pty(Size { cols, ..SIZE })
}
fn size(cols: u16, forced: bool) -> Write {
    Write::Resize {
        size: grid(cols),
        forced,
    }
}
fn typed(byte: u8) -> Write {
    Write::Data(vec![byte], Source::User)
}
async fn resize(session: &Session, cols: u16) {
    session
        .turn(move |d| {
            let size = Size { cols, ..d.size };
            d.control(Mutation::Resize { size, anchor: None })
        })
        .await
        .unwrap()
        .unwrap();
}
async fn press(session: &Session, byte: u8) {
    let sent = session
        .turn(move |d| d.input(Input::Bytes(vec![byte]), Source::User))
        .await
        .unwrap();
    assert_eq!(sent, InputResult::Accepted);
}
/// Opens a ready session whose first write, the ready size, is held.
async fn held(port: &Port, serial: u64) -> (Arc<Fake>, Session) {
    let fake = Fake::new();
    fake.hold(true);
    let session = open(port, op(serial), fake.connector()).await;
    until(port, op(serial), ready(op(serial))).await;
    assert_eq!(fake.wait_writes(1).await, [size(80, false)]);
    (fake, session)
}
/// Releases the held writer, ends the link and returns every write after the first.
async fn release(
    port: &Port,
    serial: u64,
    fake: &Fake,
    session: &Session,
    count: usize,
) -> Vec<Write> {
    // The scripted end arrives only after the expected writes went out.
    fake.hold(false);
    let writes = fake.wait_writes(count + 1).await;
    assert_eq!(session.turn(|d| d.queue.pending()).await.unwrap(), 0);
    fake.end(None);
    until(port, op(serial), terminal(op(serial))).await;
    assert_eq!(fake.writes().len(), count + 1);
    finish(port, op(serial), session).await;
    writes[1..].to_vec()
}

#[tokio::test(start_paused = true)]
async fn resize_burst_sends_the_first_change_then_the_latest_at_fixed_intervals() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        let start = tokio::time::Instant::now();
        resize(&session, 81).await;
        assert_eq!(fake.wait_writes(2).await[1], size(81, false));
        assert_eq!(start.elapsed(), Duration::ZERO);
        for cols in 82..=90 {
            tokio::time::advance(Duration::from_millis(10)).await;
            resize(&session, cols).await;
            assert_eq!(session.turn(|d| d.size.cols).await.unwrap(), cols);
        }
        assert_eq!(fake.writes().len(), 2);
        assert_eq!(fake.wait_writes(3).await[2], size(90, false));
        assert_eq!(start.elapsed(), Duration::from_millis(100));
        resize(&session, 91).await;
        resize(&session, 92).await;
        // No more screen changes or input to wake the writer.
        assert_eq!(fake.wait_writes(4).await[3], size(92, false));
        assert_eq!(start.elapsed(), Duration::from_millis(200));
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
    })
    .await;
}

/// A console host on Windows draws its screen again for every size it hears
/// of. A drawing for a higher screen than the current one would scroll, and
/// one for a new height covers what came back from history.
#[tokio::test(start_paused = true)]
async fn a_peer_that_draws_all_again_hears_where_the_keyboard_stops() {
    bounded(async {
        let port = port();
        // A program that has drawn below its cursor draws all of it again too.
        let program = "> \r\nstatus\x1b[A";
        for (serial, origin, shown, opened, closed, back) in [
            (
                1,
                Origin::Remote,
                "$ ",
                (&[20, 12][..], 100),
                (&[14, 24][..], 1100),
                12,
            ),
            (2, Origin::Console, "$ ", (&[12], 86), (&[14, 24], 1100), 0),
            (3, Origin::Remote, program, (&[12], 86), (&[24], 1086), 12),
        ] {
            let fake = Fake::new();
            let mut live = fake.live();
            live.origin = origin;
            live.login = Login::new("login".into(), false);
            let session = open(&port, op(serial), connector(async move { Ok(live) })).await;
            until(&port, op(serial), ready(op(serial))).await;
            // Rows that a program prints are its own.
            fake.output(shown.as_bytes());
            for row in 0..60 {
                fake.output(format!("\r\x1b[J{row}\r\n{shown}").as_bytes());
            }
            // Its output starts the login, as on any other host.
            let mut sent = fake.wait_writes(2).await.len();
            // It has long drawn for the size that it began with.
            tokio::time::sleep(ANSWERS).await;
            let start = tokio::time::Instant::now();
            let mut history = Vec::new();
            for (steps, (heights, done)) in [
                ([(20, 0), (16, 10), (12, 20)], opened),
                ([(14, 1000), (16, 1010), (24, 1020)], closed),
            ] {
                for (rows, ms) in steps {
                    tokio::time::sleep_until(start + Duration::from_millis(ms)).await;
                    let turn = session.turn(move |d| {
                        let size = Size { rows, ..d.size };
                        d.control(Mutation::Resize { size, anchor: None })?;
                        d.terminal().history()
                    });
                    history.push(turn.await.unwrap().unwrap());
                }
                let writes = fake.wait_writes(sent + heights.len()).await;
                assert_eq!(
                    start.elapsed(),
                    Duration::from_millis(done),
                    "case {serial}"
                );
                let heard = writes[sent..].iter().map(|w| match w {
                    Write::Resize { size, .. } => size.rows,
                    _ => panic!("{w:?}"),
                });
                assert!(
                    heard.eq(heights.iter().copied()),
                    "case {serial}: {writes:?}"
                );
                sent = writes.len();
                // It draws all of the screen.
                let own = *heights.last().unwrap() as usize - shown.lines().count();
                let rows: String = (60 - own..60).map(|row| format!("{row}\r\n")).collect();
                fake.output(format!("\x1b[H\x1b[J{rows}{shown}").as_bytes());
            }
            assert_eq!(history[2] - history[5], back, "case {serial}: {history:?}");
            fake.end(None);
            until(&port, op(serial), terminal(op(serial))).await;
            finish(&port, op(serial), &session).await;
        }
    })
    .await;
}

/// When a peer that shows this hears of which height. Each step is a time in
/// milliseconds and the rows of the grid from then on, 0 for an answer, or 1 for
/// a packet that shows nothing.
async fn heard(
    serial: u64,
    origin: Origin,
    shown: &str,
    steps: &[(u64, u16)],
) -> Vec<(u64, u32)> {
    let port = port();
    let fake = Fake::new();
    if origin == Origin::Rendered {
        assert!(fake.presentation.set(crate::udp::test_control()).is_ok());
    }
    let mut live = fake.live();
    live.origin = origin;
    let session = open(&port, op(serial), connector(async move { Ok(live) })).await;
    until(&port, op(serial), ready(op(serial))).await;
    fake.output(shown.as_bytes());
    fake.consumed(1).await;
    fake.wait_writes(1).await;
    let start = tokio::time::Instant::now();
    let mut writes = fake.writes.subscribe();
    let heard = tokio::spawn(async move {
        let mut heard = Vec::new();
        while start.elapsed() < Duration::from_secs(3) {
            let more = writes.wait_for(|w| w.len() > heard.len() + 1);
            let Ok(all) = tokio::time::timeout(Duration::from_secs(1), more).await else {
                break;
            };
            let Some(Write::Resize { size, .. }) = all.unwrap().get(heard.len() + 1).cloned()
            else {
                panic!("not a size");
            };
            heard.push((start.elapsed().as_millis() as u64, size.rows));
        }
        heard
    });
    for (ms, rows) in steps.iter().copied() {
        tokio::time::sleep_until(start + Duration::from_millis(ms)).await;
        if rows < 2 {
            let shown: &[u8] = if rows == 0 { b"\x1b7\x1b8" } else { b"" };
            fake.output(shown);
            continue;
        }
        let turn = session.turn(move |d| {
            let size = Size { rows, ..d.size };
            d.control(Mutation::Resize { size, anchor: None })
        });
        turn.await.unwrap().unwrap();
    }
    let heard = heard.await.unwrap();
    fake.end(None);
    until(&port, op(serial), terminal(op(serial))).await;
    finish(&port, op(serial), &session).await;
    heard
}

#[tokio::test(start_paused = true)]
async fn a_program_that_covers_the_screen_hears_of_the_next_height_as_it_answers() {
    bounded(async {
        let low = "\x1b[?1049h\x1b[2J\x1b[23;1Hinput";
        let high = "\x1b[?1049h\x1b[2J\x1b[3;1Hinput";
        // What it draws late for a higher screen would push the input out.
        let lower = [(0, 22), (16, 18), (32, 14), (48, 12)];
        assert_eq!(heard(1, Origin::Remote, low, &lower).await, [(114, 12)]);
        // An input at the top leaves at once, until all is drawn again.
        assert_eq!(heard(2, Origin::Remote, high, &lower).await, [(0, 22), (100, 12)]);
        // Rows below are blank until it has drawn them. It is asked again as
        // soon as it answers, and otherwise as often as any other.
        let higher = [
            (0, 12),
            (300, 14),
            (310, 1),
            (316, 16),
            (320, 0),
            (332, 20),
            (348, 24),
        ];
        let expected = [(66, 12), (300, 14), (320, 16), (420, 24)];
        assert_eq!(heard(3, Origin::Remote, low, &higher).await, expected);
        // A console host hears of both at the pace of any other peer.
        let expected = [(0, 22), (100, 12)];
        assert_eq!(heard(4, Origin::Console, low, &lower).await, expected);
        let expected = [(0, 12), (300, 14), (400, 24)];
        assert_eq!(heard(5, Origin::Console, low, &higher).await, expected);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_height_that_never_stays_is_reported_at_last() {
    bounded(async {
        let steps: Vec<_> = (0..18).map(|n| (n * 40, 23 - n as u16)).collect();
        let program = "> \r\nstatus\x1b[A";
        // The last step is at 680 ms.
        assert_eq!(heard(1, Origin::Remote, program, &steps).await, [(500, 11), (746, 6)]);
    })
    .await;
}

/// Whatever runs there. The keyboard may also be back before any was reported.
#[tokio::test(start_paused = true)]
async fn a_peer_that_draws_the_screen_hears_of_the_height_that_stays() {
    bounded(async {
        for (serial, shown) in [(1, "$ "), (2, "> \r\nstatus\x1b[A")] {
            let there = [(0, 22), (16, 18), (32, 12), (300, 14), (316, 20), (332, 24)];
            let expected = [(98, 12), (398, 24)];
            assert_eq!(heard(serial, Origin::Rendered, shown, &there).await, expected);
        }
        let back = [(0, 18), (16, 12), (32, 18), (48, 24)];
        assert_eq!(heard(3, Origin::Rendered, "$ ", &back).await, [(114, 24)]);
    })
    .await;
}

/// The keyboard may turn back before a console host heard of any lower height.
#[tokio::test(start_paused = true)]
async fn a_height_that_a_console_host_never_heard_of_takes_no_rows() {
    bounded(async {
        let port = port();
        for (serial, typed, kept) in [(1, "", 0), (2, "after", 12), (3, "before", 0)] {
            let fake = Fake::new();
            let mut live = fake.live();
            live.origin = Origin::Console;
            let session = open(&port, op(serial), connector(async move { Ok(live) })).await;
            until(&port, op(serial), ready(op(serial))).await;
            for row in 0..60 {
                fake.output(format!("{row}\r\n").as_bytes());
            }
            fake.consumed(60).await;
            let rows = |rows| {
                session.turn(move |d| {
                    let size = Size { rows, ..d.size };
                    d.control(Mutation::Resize { size, anchor: None })?;
                    d.terminal().history()
                })
            };
            let before = session
                .turn(|d| d.terminal().history())
                .await
                .unwrap()
                .unwrap();
            if typed == "before" {
                // What is typed waits for the link, and the size behind it.
                fake.hold(true);
                press(&session, b'x').await;
                fake.wait_writes(2).await;
                press(&session, b'y').await;
            }
            rows(18).await.unwrap().unwrap();
            assert_eq!(rows(12).await.unwrap(), Ok(before + 12));
            if typed == "after" {
                // The size has to go before what is typed.
                press(&session, b'x').await;
                fake.wait_writes(3).await;
            }
            tokio::time::advance(Duration::from_millis(50)).await;
            assert_eq!(rows(24).await.unwrap(), Ok(before + kept), "{typed}");
            fake.hold(false);
            let sent = fake.wait_writes(if typed.is_empty() { 2 } else { 4 }).await;
            assert_eq!(sent.last(), Some(&size(80, false)));
            fake.end(None);
            until(&port, op(serial), terminal(op(serial))).await;
            finish(&port, op(serial), &session).await;
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn resize_burst_keeps_input_and_negotiation_in_order_without_delaying_them() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        let start = tokio::time::Instant::now();
        resize(&session, 81).await;
        fake.wait_writes(2).await;
        resize(&session, 82).await;
        resize(&session, 83).await;
        press(&session, b'i').await;
        resize(&session, 84).await;
        fake.chunk(b"", b"R", true);
        assert_eq!(
            fake.wait_writes(7).await,
            [
                size(80, false),
                size(81, false),
                size(83, false),
                typed(b'i'),
                size(84, false),
                Write::Wire(b"R".to_vec()),
                size(84, true),
            ]
        );
        assert_eq!(start.elapsed(), Duration::ZERO);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn sizes_keep_their_place_among_writes_and_only_adjacent_ones_merge() {
    bounded(async {
        let port = port();
        // A size, an input and another size while a write waits.
        let (fake, session) = held(&port, 1).await;
        resize(&session, 100).await;
        press(&session, b'i').await;
        resize(&session, 120).await;
        assert_eq!(
            release(&port, 1, &fake, &session, 3).await,
            [size(100, false), typed(b'i'), size(120, false)]
        );
        // Adjacent sizes merge into the latest.
        let (fake, session) = held(&port, 2).await;
        resize(&session, 100).await;
        resize(&session, 120).await;
        assert_eq!(
            release(&port, 2, &fake, &session, 1).await,
            [size(120, false)]
        );
        // A reply goes out before the size the peer asked for, and a later
        // size merges into that request without losing it.
        let (fake, session) = held(&port, 3).await;
        fake.chunk(b"", b"R", true);
        fake.consumed(1).await;
        resize(&session, 120).await;
        assert_eq!(
            release(&port, 3, &fake, &session, 2).await,
            [Write::Wire(b"R".to_vec()), size(120, true)]
        );
        // An input between the requested size and a later one keeps both.
        let (fake, session) = held(&port, 4).await;
        fake.chunk(b"", b"R", true);
        fake.consumed(1).await;
        press(&session, b'i').await;
        resize(&session, 120).await;
        assert_eq!(
            release(&port, 4, &fake, &session, 4).await,
            [
                Write::Wire(b"R".to_vec()),
                size(80, true),
                typed(b'i'),
                size(120, false)
            ]
        );
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_requested_size_is_reported_even_when_unchanged_and_never_ahead_of_negotiation() {
    bounded(async {
        let port = port();
        // No reply and no change: the link still sees a forced report.
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        fake.chunk(b"", b"", true);
        assert_eq!(fake.wait_writes(2).await[1], size(80, true));
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
        // An older size queued before the peer enabled reporting stays ahead
        // of the enabling reply, where a link sends nothing for it.
        let (fake, session) = held(&port, 2).await;
        resize(&session, 100).await;
        fake.chunk(b"", b"WILL", true);
        fake.consumed(1).await;
        let writes = release(&port, 2, &fake, &session, 3).await;
        assert_eq!(
            writes,
            [
                size(100, false),
                Write::Wire(b"WILL".to_vec()),
                size(100, true)
            ]
        );
        assert_eq!(reports(&writes, b"WILL"), [grid(100)]);
    })
    .await;
}

/// What a negotiating link sends for each size, encoded at its place in the
/// write order: nothing before `enable`, then each forced or changed size.
fn reports(writes: &[Write], enable: &[u8]) -> Vec<Pty> {
    let mut enabled = false;
    let mut last = None;
    let mut sent = Vec::new();
    for write in writes {
        match write {
            Write::Wire(bytes) if bytes == enable => enabled = true,
            Write::Resize { size, forced } if enabled && (*forced || last != Some(*size)) => {
                last = Some(*size);
                sent.push(*size);
            }
            _ => {}
        }
    }
    sent
}

#[tokio::test(start_paused = true)]
async fn a_stale_attachment_between_sizes_is_skipped_without_merging_them() {
    bounded(async {
        let port = port();
        let (fake, session) = held(&port, 1).await;
        let visible = |epoch| Context {
            visible: true,
            epoch,
            ..Context::default()
        };
        session
            .turn(move |d| d.context(visible(1), 0))
            .await
            .unwrap()
            .unwrap();
        resize(&session, 100).await;
        let (receipt, result) = oneshot::channel();
        session
            .turn(move |d| {
                d.insert(
                    moke_vt::engine::VtInput::Paste {
                        text: "path".into(),
                    },
                    visible(1),
                    receipt,
                )
            })
            .await
            .unwrap();
        session
            .turn(move |d| d.context(visible(2), 0))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(result.await.unwrap(), InputResult::Stale);
        resize(&session, 120).await;
        let start = tokio::time::Instant::now();
        fake.hold(false);
        assert_eq!(fake.wait_writes(2).await[1], size(100, false));
        assert_eq!(start.elapsed(), Duration::ZERO);
        assert_eq!(fake.wait_writes(3).await[2], size(120, false));
        assert_eq!(start.elapsed(), Duration::from_millis(100));
        assert_eq!(session.turn(|d| d.queue.pending()).await.unwrap(), 0);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
        assert_eq!(
            fake.writes(),
            [size(80, false), size(100, false), size(120, false)]
        );
    })
    .await;
}

#[test]
fn a_data_or_control_session_needs_the_executor_of_its_own_kernel() {
    let own = crate::Kernel::new();
    let other = crate::Kernel::new();
    let id = |serial| OperationId {
        instance: own.port.instance(),
        serial,
    };
    let started = Arc::new(AtomicUsize::new(0));
    let admit = |membership, serial, guard: Option<u64>| {
        let open = match guard {
            None => own.handle().block_on(own.port.open_session(
                id(serial),
                seed(),
                membership,
                Fake::new().connector(),
            )),
            Some(guard) => {
                let started = started.clone();
                let companion = Companion {
                    op: id(guard),
                    start: Box::new(move || {
                        started.fetch_add(1, Ordering::AcqRel);
                    }),
                };
                own.handle().block_on(own.port.open_guarded(
                    id(serial),
                    seed(),
                    membership,
                    Fake::new().connector(),
                    companion,
                ))
            }
        };
        open.unwrap()
    };
    let free = |serial| {
        own.handle()
            .block_on(own.port.operation(id(serial)))
            .unwrap()
            .is_none()
    };
    assert_eq!(admit(Membership::Data(other.ssh.clone()), 1, None), Admission::Invalid);
    // A refused pair takes neither slot and starts no companion.
    let control = Membership::Control(other.ssh.clone());
    assert_eq!(admit(control, 1, Some(2)), Admission::Invalid);
    assert!(free(1) && free(2));
    assert_eq!(started.load(Ordering::Acquire), 0);
    assert_eq!(admit(Membership::Data(own.ssh.clone()), 1, None), Admission::Accepted);
    let control = Membership::Control(own.ssh.clone());
    assert_eq!(admit(control, 3, Some(4)), Admission::Accepted);
    assert_eq!(started.load(Ordering::Acquire), 1);
    own.handle().block_on(async {
        for serial in [1, 3] {
            own.port.session(id(serial)).await.unwrap().unwrap().stop();
        }
    });
}

/// A pooled provider that counts borrows and never lends a connection.
#[derive(Default)]
pub(super) struct Lending {
    pub(super) holds: AtomicUsize,
}
impl Lend for Lending {
    fn command(&self, _: String) -> Io<Result<String, Unreached>> {
        Box::pin(async { Err(Unreached::Failed) })
    }
    fn hold(&self) -> Io<Result<(Arc<SshSession>, Hold), Unreached>> {
        self.holds.fetch_add(1, Ordering::AcqRel);
        Box::pin(async { Err(Unreached::Failed) })
    }
}

#[tokio::test(start_paused = true)]
async fn forwarding_is_granted_while_ready_and_revoked_on_every_exit() {
    bounded(async {
        let port = port();
        let lend = Arc::new(Lending::default());
        let lent = |fake: &Arc<Fake>| {
            let mut live = fake.live();
            live.lend = Some(Lender::Pool(lend.clone()));
            connector(async move { Ok(live) })
        };
        // A natural end revokes forwarding and keeps the session admitted.
        let fake = Fake::new();
        let session = open(&port, op(1), lent(&fake)).await;
        until(&port, op(1), ready(op(1))).await;
        assert!(session.forwards.granted());
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        assert!(!session.forwards.granted() && !session.forwards.closed());
        finish(&port, op(1), &session).await;
        assert!(session.forwards.closed());
        // So does a screen fault.
        let fake = Fake::new();
        let session = open(&port, op(2), lent(&fake)).await;
        until(&port, op(2), ready(op(2))).await;
        assert!(session.forwards.granted());
        session
            .turn(|d| d.apply(Mutation::Eof))
            .await
            .unwrap()
            .unwrap();
        fake.output(b"late");
        until(&port, op(2), terminal(op(2))).await;
        assert!(!session.forwards.granted());
        finish(&port, op(2), &session).await;
        assert!(session.forwards.closed());
    })
    .await;
}

fn web() -> crate::forward::Target {
    crate::forward::Target {
        host: "localhost".into(),
        port: 80,
    }
}

#[tokio::test(start_paused = true)]
async fn a_forward_borrows_under_the_grant_and_never_after_the_end() {
    use crate::forward::{Conclusion, State};
    bounded(async {
        let port = port();
        let lend = Arc::new(Lending::default());
        let fake = Fake::new();
        let mut live = fake.live();
        live.lend = Some(Lender::Pool(lend.clone()));
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        until(&port, op(1), ready(op(1))).await;
        assert_eq!(session.forward_start(1, web(), None), Admission::Accepted);
        let outcome = session.forward_outcome(1).await;
        assert!(matches!(outcome, Some(Conclusion::Failed { .. })));
        assert_eq!(lend.holds.load(Ordering::Acquire), 1);
        let view = session.forwards(0).await;
        assert_eq!(view.entries[0].state, State::Failed);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        assert_eq!(session.forward_start(2, web(), None), Admission::Accepted);
        let outcome = session.forward_outcome(2).await;
        assert!(matches!(outcome, Some(Conclusion::Failed { .. })));
        assert_eq!(lend.holds.load(Ordering::Acquire), 1);
        finish(&port, op(1), &session).await;
        assert!(session.forwards(0).await.closed);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn automatic_forwards_are_in_place_for_a_ready_that_ends_at_once() {
    use crate::forward::State;
    bounded(async {
        let port = port();
        let lend = Arc::new(Lending::default());
        let fake = Fake::new();
        let mut live = fake.live();
        live.lend = Some(Lender::Pool(lend.clone()));
        // The link ends right after it became ready.
        fake.end(None);
        let mut seed = seed();
        seed.forwards = vec![80];
        let link = connector(async move { Ok(live) });
        let opened = port
            .open_session(op(1), seed, Membership::Absent, link)
            .await
            .unwrap();
        assert_eq!(opened, Admission::Accepted);
        let session = port.session(op(1)).await.unwrap().unwrap();
        until(&port, op(1), terminal(op(1))).await;
        session.forwards_idle().await;
        let view = session.forwards(0).await;
        let shown: Vec<_> = view
            .entries
            .iter()
            .map(|e| (e.target.clone(), e.state))
            .collect();
        assert_eq!(shown, [(web(), State::Failed)]);
        assert!(lend.holds.load(Ordering::Acquire) <= 1);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_pane_change_before_claim_prevents_the_attachment_write() {
    bounded(change_before_claim(false)).await;
}

#[tokio::test(start_paused = true)]
async fn a_stop_before_claim_prevents_the_attachment_write() {
    bounded(change_before_claim(true)).await;
}

async fn change_before_claim(stop: bool) {
    let port = port();
    let (fake, session) = held(&port, 1).await;
    let expected = Context {
        visible: true,
        epoch: 1,
        ..Context::default()
    };
    let (entered, paused) = oneshot::channel();
    let (release, resume) = oneshot::channel();
    session
        .turn(move |d| {
            d.context(expected, 0).unwrap();
            d.before_claim = Some((entered, resume));
        })
        .await
        .unwrap();
    let claim = AttachClaim::new();
    fake.hold(false);
    let (result, ()) = tokio::join!(
        session.attach_insert("file".into(), expected, claim.clone()),
        async {
            paused.await.unwrap();
            if stop {
                session.stop();
            } else {
                session.publish_pane(1);
            }
            release.send(()).unwrap();
        }
    );
    assert_eq!(result, InputResult::Stale);
    assert!(!claim.claimed());
    if !stop {
        fake.end(None);
    }
    until(&port, op(1), terminal(op(1))).await;
    assert_eq!(fake.writes(), [size(80, false)]);
    finish(&port, op(1), &session).await;
}

#[tokio::test(start_paused = true)]
async fn a_session_tells_its_server_once_it_is_ready() {
    bounded(async {
        let port = port();
        let keys = moke_ssh::HostKeys {
            target: "shown".into(),
            jump: None,
        };
        let live = Live {
            server: Some(keys.clone()),
            ..Fake::new().live()
        };
        let (connect, connected) = oneshot::channel();
        let link = connector(async move {
            connected.await.unwrap();
            Ok(live)
        });
        let session = open(&port, op(1), link).await;
        let (told, ()) = tokio::join!(session.server_once_ready(), async {
            tokio::task::yield_now().await;
            assert_eq!(session.server(), None);
            connect.send(()).unwrap();
        });
        assert_eq!(told, Some(keys.clone()));
        // It stays with that one, also after its end.
        session.stop();
        until(&port, op(1), terminal(op(1))).await;
        assert_eq!(session.server_once_ready().await, Some(keys));
        assert!(port.dispose(op(1)).await.unwrap());

        // One that fails or is stopped before never tells, nor does one that
        // is on no such server.
        for case in 2..=4 {
            let live = Fake::new().live();
            let link = connector(async move {
                match case {
                    2 => Err(SshError::AuthFailed.into()),
                    3 => std::future::pending().await,
                    _ => Ok(live),
                }
            });
            let session = open(&port, op(case), link).await;
            let (told, ()) = tokio::join!(session.server_once_ready(), async {
                tokio::task::yield_now().await;
                if case == 3 {
                    session.stop();
                }
            });
            assert_eq!(told, None, "{case}");
            session.stop();
            until(&port, op(case), terminal(op(case))).await;
            assert!(port.dispose(op(case)).await.unwrap());
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_attachment_insert_is_decided_once_at_the_ordered_entry() {
    bounded(async {
        use crate::files::{Registry, registry::Kind};
        let files = Registry::default();
        let batch = |id| {
            files.admit(op(id), Kind::Attachment { session: Some(op(id)) }, None).unwrap();
            files.insertion(op(id)).unwrap()
        };
        let port = port();
        let visible = |epoch| Context {
            visible: true,
            epoch,
            ..Context::default()
        };
        let show = |session: &Session, epoch| {
            let session = session.clone();
            async move {
                session
                    .turn(move |d| d.context(visible(epoch), 0))
                    .await
                    .unwrap()
                    .unwrap();
            }
        };
        let queued = |session: &Session| {
            let session = session.clone();
            async move { session.turn(|d| d.insert.is_some()).await.unwrap() }
        };
        let inserted = |text: &str| Write::Data(text.as_bytes().to_vec(), Source::Attachment(visible(1)));

        // A change that reached the entry first makes the insert stale.
        let (fake, session) = held(&port, 1).await;
        show(&session, 1).await;
        show(&session, 2).await;
        let claim = AttachClaim::new();
        assert_eq!(
            session.attach_insert("one".into(), visible(1), claim.clone()).await,
            InputResult::Stale
        );
        // A withdrawal before the dequeue skips the insert.
        show(&session, 3).await;
        let expected = Context {
            visible: true,
            epoch: 3,
            ..Context::default()
        };
        let claim = batch(1);
        let mut waiting = Box::pin(session.attach_insert("two".into(), expected, claim.clone()));
        assert!(std::future::Future::poll(
            waiting.as_mut(),
            &mut std::task::Context::from_waker(std::task::Waker::noop()),
        ).is_pending());
        assert!(queued(&session).await);
        files.cancel(op(1));
        assert!(!claim.pending());
        fake.hold(false);
        // Its receipt answers at the dequeue that skipped it.
        assert_eq!(waiting.await, InputResult::Stale);
        assert_eq!(release(&port, 1, &fake, &session, 0).await, []);
        assert!(!claim.claimed());

        // Once the dequeue claimed it, the insert is written even though its
        // waiter is gone, and a late withdrawal fails.
        let (fake, session) = held(&port, 2).await;
        show(&session, 1).await;
        let claim = batch(2);
        {
            let mut leaving = Box::pin(session.attach_insert("three".into(), visible(1), claim.clone()));
            let polled = std::future::Future::poll(
                leaving.as_mut(),
                &mut std::task::Context::from_waker(std::task::Waker::noop()),
            );
            assert!(polled.is_pending());
        }
        assert!(queued(&session).await);
        fake.hold(false);
        fake.wait_writes(2).await;
        files.cancel(op(2));
        assert!(claim.claimed());
        assert!(!claim.withdraw());
        // A decided claim never inserts again.
        assert_eq!(
            session.attach_insert("four".into(), visible(1), claim.clone()).await,
            InputResult::Stale
        );
        fake.hold(true);
        // Unchanged, it is written exactly once and without a return.
        assert_eq!(release(&port, 2, &fake, &session, 1).await, [inserted("three")]);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn draining_cancels_the_submit_return_and_rejects_the_queued_insert() {
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        session
            .turn(|d| {
                assert_eq!(
                    d.input(Input::Bytes(vec![30, b'.', 13]), Source::Submit),
                    InputResult::Accepted
                );
            })
            .await
            .unwrap();
        let writes = fake.wait_writes(2).await;
        assert_eq!(writes[1], Write::Data(vec![30, b'.'], Source::Submit));
        let (tx, rx) = oneshot::channel();
        session
            .turn(move |d| {
                let context = Context {
                    visible: true,
                    epoch: 1,
                    ..Default::default()
                };
                d.context(context, 1).unwrap();
                d.insert(
                    moke_vt::engine::VtInput::Paste {
                        text: "queued".into(),
                    },
                    context,
                    tx,
                );
                assert!(d.insert.is_some());
            })
            .await
            .unwrap();
        fake.push(Ok(Received::Draining));
        assert_eq!(rx.await.unwrap(), InputResult::Closed);
        session
            .turn(|d| {
                assert_eq!(d.stage, Stage::Draining);
                assert_eq!(
                    d.input(Input::Bytes(vec![1]), Source::User),
                    InputResult::Closed
                );
                assert!(d.access.is_none() && d.ready.is_none());
            })
            .await
            .unwrap();
        tokio::time::advance(Duration::from_millis(100)).await;
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        assert_eq!(fake.writes().len(), 2);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn both_terminal_outcomes_restore_local_modes_after_the_last_drawing() {
    use moke_vt::replica::{Layout, Operation, Surface};
    bounded(async {
        for clean in [true,false] {
            let port=port();
            let fake=Fake::new();
            let session=open(&port,op(1),fake.connector()).await;
            until(&port,op(1),ready(op(1))).await;
            let mut surface=Surface::new(Default::default(),80,24).unwrap();
            surface.commit(0,1,0,Some(1),[Operation::Draw(b"last line\x1b[?1000h\x1b[?1006h\x1b[?25l\x1b[?1004h\x1b[?2004h\x1b[?1h\x1b[8;7;31m")]).unwrap();
            let layout=Layout {cols:80,rows:24,epoch:1};
            let (control,offer,receipt)=crate::udp::offered(surface.prepare(layout,true).unwrap().unwrap(),layout,1);
            session.turn(move |d| {d.presentation=Some(control);}).await.unwrap();
            fake.push(Ok(Received::Draining));
            fake.push(Ok(Received::Paint(offer)));
            surface.confirm(receipt.await.unwrap()).unwrap();
            assert_eq!(session.turn(|d|d.snapshot(0).update.mouse_mode).await.unwrap(),1000);
            if clean { fake.push(Ok(Received::Ended{exit:None})); }
            else {fake.push(Err(SshError::Io{kind:moke_ssh::IoKind::Other}));}
            until(&port,op(1),terminal(op(1))).await;
            let snap=session.turn(|d|d.snapshot(0)).await.unwrap();
            assert!(snap.update.eof && !snap.update.focus_reporting);
            assert_eq!((snap.update.mouse_mode,snap.update.mouse_format),(0,0));
            assert_eq!(snap.routes[0],moke_vt::engine::VtScrollRoute::Local);
            let shown=text(&session).await;
            ordered(&shown,&["last line",if clean {"finished"} else {"interrupted"}]);
            assert_eq!(shown.matches("last line").count(),1);
            finish(&port,op(1),&session).await;
        }
    }).await;
}

#[tokio::test(start_paused = true)]
async fn an_unanswered_link_ends_as_a_failed_connection_with_a_line_of_its_own() {
    bounded(async {
        for unanswered in [true, false] {
            let port = port();
            let fake = Fake::new();
            let mut seed = seed();
            seed.text.errors.insert("Unanswered".into(), "no answer".into());
            assert_eq!(
                port.open_session(op(1), seed, Membership::Absent, fake.connector())
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            let session = port.session(op(1)).await.unwrap().unwrap();
            until(&port, op(1), ready(op(1))).await;
            fake.push(if unanswered {
                Ok(Received::Unanswered)
            } else {
                // A lost connection keeps its own line, whatever the reason.
                Err(SshError::Io {
                    kind: moke_ssh::IoKind::Timeout,
                })
            });
            until(&port, op(1), terminal(op(1))).await;
            let state = session
                .turn(|d| (d.stage, d.display_code, d.failure_key.clone()))
                .await
                .unwrap();
            let shown = text(&session).await;
            if unanswered {
                assert_eq!(state, (Stage::Ended, -1, "Unanswered".into()));
                // Like any failed connection: the reason alone, and no line
                // for a session that ended.
                assert_eq!(shown.matches("no answer").count(), 1, "{shown}");
                for other in ["lost", "interrupted", "ended", "finished", "generic failure"] {
                    assert!(!shown.contains(other), "{shown}");
                }
            } else {
                assert_eq!(state, (Stage::Ended, 1, String::new()));
                ordered(&shown, &["lost", "interrupted"]);
            }
            assert!(session.turn(|d| d.snapshot(0).update.eof).await.unwrap());
            finish(&port, op(1), &session).await;
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn contact_is_replayable_without_text_and_clears_at_drain() {
    use crate::udp::{MoshHealth, MoshSendFailure::NoNetwork, MoshStatus::*};
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let (control, health) = crate::udp::test_health();
        assert!(fake.presentation.set(control).is_ok());
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        let start = session.next(0).await.unwrap();
        assert_eq!(start.mosh.unwrap().status, Connecting);
        let original = text(&session).await;
        let mut after = start.through;
        for (status, age_seconds) in [(Waiting, 1), (NoContact, 8), (NoReply, 13), (Online, 0)] {
            let sample = MoshHealth {
                status,
                age_seconds,
                path: 2,
                resumes: 1,
                send_failure: (status == NoContact).then_some(NoNetwork),
            };
            health.send_replace(sample);
            let snap = session.next(after).await.unwrap();
            after = snap.through;
            assert_eq!(snap.mosh, Some(sample));
            assert_eq!(session.next(0).await.unwrap().mosh, Some(sample));
            assert_eq!(snap.title, start.title);
            assert_eq!(text(&session).await, original);
            assert!(snap.update.events.is_empty());
        }
        fake.push(Ok(Received::Draining));
        let draining = session.next(after).await.unwrap();
        assert_eq!(draining.stage, Stage::Draining);
        assert!(draining.mosh.is_none());
        health.send_modify(|v| v.status = NoReply);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        assert!(session.next(0).await.unwrap().mosh.is_none());
        finish(&port, op(1), &session).await;
    })
    .await;
}

async fn apply(session: &Session, size: Size) {
    let result = session.turn(move |d| {
        let result = d.control(Mutation::Resize { size, anchor: None });
        assert_eq!(d.size, size);
        result
    });
    assert_eq!(result.await.unwrap(), Ok(()));
}

#[tokio::test(start_paused = true)]
async fn a_drawn_screen_takes_every_size_whatever_the_room() {
    use moke_vt::replica::Surface;
    bounded(async {
        let port = port();
        let fake = Fake::new();
        assert!(fake.presentation.set(crate::udp::test_control()).is_ok());
        let mut live = fake.live();
        live.origin = Origin::Rendered;
        let session = open(&port, op(1), connector(async move { Ok(live) })).await;
        until(&port, op(1), ready(op(1))).await;
        let lines: Vec<_> = (0..10).map(|i| format!("{i:060}")).collect();
        let shown = lines.join("\r\n").into_bytes();
        session.turn(|d| d.feed(shown)).await.unwrap().unwrap();

        // Other screens use so much that no copy is kept. The larger grid
        // then takes more than one screen may, which only its rows show.
        let other = Surface::new(port.screen_budget.clone(), 80, 24).unwrap();
        let work: Vec<_> = (0..5).map(|_| other.reconstruct(0, []).unwrap()).collect();
        let used = port.screen_budget.used();
        let large = Size {
            cols: 511,
            rows: 256,
            ..SIZE
        };
        for (sent, size) in [(2, large), (3, SIZE)] {
            apply(&session, size).await;
            let writes = fake.wait_writes(sent).await;
            assert!(matches!(writes[sent - 1], Write::Resize { size: s, .. } if s == pty(size)));
            assert_eq!(port.screen_budget.used(), used);
        }
        drop(work);
        assert_eq!(session.turn(|d| d.stage).await.unwrap(), Stage::Ready);
        assert_eq!(session.end.get(), None);
        let lines: Vec<_> = lines.iter().map(String::as_str).collect();
        ordered(&text(&session).await, &lines);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_new_drawn_session_copies_only_when_it_is_in_front() {
    use moke_vt::{
        engine::EngineEffect as E,
        replica::{Layout, Operation, Surface},
    };
    // What a snapshot reports of copies, and whether the bell rang.
    fn effects(snapshot: &Snapshot) -> (Vec<&str>, bool) {
        let events = || snapshot.update.events.iter().map(|e| &e.effect);
        let copies = events().filter_map(|e| match e {
            E::Clipboard { text, .. } => Some(text.as_str()),
            _ => None,
        });
        (copies.collect(), events().any(|e| matches!(e, E::Bell)))
    }
    let layout = Layout {
        cols: 80,
        rows: 24,
        epoch: 1,
    };
    bounded(async {
        for opened_in_front in [true, false] {
            let port = port();
            let fake = Fake::new();
            let mut surface = Surface::new(Default::default(), 80, 24).unwrap();
            let x = [Operation::Draw(b"\x1b]52;c;eA==\x07\x07")];
            surface.commit(0, 1, 0, Some(1), x).unwrap();
            let paint = surface.prepare(layout, false).unwrap().unwrap();
            let (control, offer, receipt) = crate::udp::offered(paint, layout, 1);
            assert!(fake.presentation.set(control).is_ok());
            let mut live = fake.live();
            live.origin = Origin::Rendered;
            let (connected, wait) = oneshot::channel::<()>();
            let link = connector(async move {
                let _ = wait.await;
                Ok(live)
            });
            let session = open(&port, op(1), link).await;
            let front = |visible, epoch| {
                session.turn(move |d| {
                    let context = Context {
                        visible,
                        epoch,
                        ..d.context
                    };
                    d.context(context, 0)
                })
            };
            // The host says who is in front while the link is still coming up,
            // and has no reason to say it again when it is.
            front(opened_in_front, 1).await.unwrap().unwrap();
            connected.send(()).unwrap();
            until(&port, op(1), ready(op(1))).await;
            let seen = session.turn(|d| d.snapshot(0).through).await.unwrap();
            fake.push(Ok(Received::Paint(offer)));
            surface.confirm(receipt.await.unwrap()).unwrap();
            let first = session.next(seen).await.unwrap();
            let copied = if opened_in_front { vec!["x"] } else { vec![] };
            assert_eq!(effects(&first), (copied, true));

            // Coming to the front admits what is copied from then on.
            front(true, 2).await.unwrap().unwrap();
            let y = [Operation::Draw(b"\x1b]52;c;eQ==\x07")];
            surface.commit(1, 2, 1, Some(2), y).unwrap();
            let paint = surface.prepare(layout, false).unwrap().unwrap();
            let (control, offer, receipt) = crate::udp::offered(paint, layout, 2);
            session
                .turn(move |d| d.presentation = Some(control))
                .await
                .unwrap();
            fake.push(Ok(Received::Paint(offer)));
            surface.confirm(receipt.await.unwrap()).unwrap();
            let second = session.next(first.through).await.unwrap();
            assert_eq!(effects(&second), (vec!["y"], false));
            fake.end(None);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_end_without_a_last_drawing_returns_the_copy_kept_for_it() {
    bounded(async {
        for (broken, stopped) in [(false, false), (true, false), (true, true)] {
            let port = port();
            let fake = Fake::new();
            assert!(fake.presentation.set(crate::udp::test_control()).is_ok());
            let mut live = fake.live();
            live.origin = Origin::Rendered;
            let session = open(&port, op(1), connector(async move { Ok(live) })).await;
            let mut seen = until(&port, op(1), ready(op(1))).await;
            let rows = (1..=20).map(|i| format!("\r\nrow {i}")).collect::<String>();
            session
                .turn(move |d| d.feed(rows.into_bytes()))
                .await
                .unwrap()
                .unwrap();
            apply(&session, Size { rows: 14, ..SIZE }).await;
            assert!(port.screen_budget.used() > 0);
            if broken {
                // A command cut short leaves nothing to resize safely, and
                // no more output is there to report it.
                session
                    .turn(|d| d.feed(b"\x1b[".to_vec()))
                    .await
                    .unwrap()
                    .unwrap();
                let own = session.clone();
                let result = session.turn(move |d| {
                    let result = d.control(Mutation::Resize {
                        size: SIZE,
                        anchor: None,
                    });
                    if stopped {
                        // Whoever hears of the fault may stop the session at
                        // once, before the session itself has moved on.
                        own.stop();
                    }
                    result
                });
                assert_eq!(result.await.unwrap(), Err(moke_vt::Error::Native));
            } else {
                fake.push(Err(SshError::Io {
                    kind: moke_ssh::IoKind::Other,
                }));
            }
            seen.extend(until(&port, op(1), terminal(op(1))).await);
            let (stage, end) = if broken {
                (Stage::EngineFault, Outcome::EngineFault)
            } else {
                (Stage::Ended, Outcome::Succeeded)
            };
            settled_once(&seen, Outcome::Succeeded, end);
            if !stopped {
                assert_eq!(session.turn(|d| d.stage).await.unwrap(), stage);
            }
            assert_eq!(port.screen_budget.used(), 0);
            assert_eq!(fake.closes(), 1);
            if broken {
                session.stop();
                assert_eq!(session.next(0).await.err(), Some(Gone::Closed));
            } else {
                ordered(&text(&session).await, &["row 20", "interrupted"]);
            }
            finish(&port, op(1), &session).await;
        }
    })
    .await;
}

/// A drawn session with its ready size written, on a cleared screen. The link
/// takes what it is handed.
async fn drawn(port: &Port, serial: u64) -> (Arc<Fake>, Session) {
    let fake = Fake::new();
    let (control, taking) = crate::udp::test_taking();
    assert!(fake.presentation.set(control).is_ok());
    assert!(fake.taking.set(Box::new(taking)).is_ok());
    let mut live = fake.live();
    live.origin = Origin::Rendered;
    let session = open(port, op(serial), connector(async move { Ok(live) })).await;
    until(port, op(serial), ready(op(serial))).await;
    fake.wait_writes(1).await;
    let clear = session.turn(|d| d.feed(b"\x1b[H\x1b[J".to_vec()));
    clear.await.unwrap().unwrap();
    (fake, session)
}

async fn intend(session: &Session, input: moke_vt::engine::VtInput, source: Source) {
    let sent = session.turn(move |d| d.input(Input::Encode(input, 1), source));
    assert_eq!(sent.await.unwrap(), InputResult::Accepted);
}

/// Types one key and waits until it was written.
async fn type_key(fake: &Fake, session: &Session, key: char) {
    let input = moke_vt::engine::VtInput::Character {
        scalar: key.into(),
        physical: false,
        modifiers: 0,
    };
    let sent = fake.writes().len();
    intend(session, input, Source::User).await;
    fake.wait_writes(sent + 1).await;
}

/// The peer of a drawn session.
struct Peer(moke_vt::replica::Surface, moke_vt::replica::Layout);
impl Peer {
    /// For the size that a session has after `epoch - 1` changes.
    fn new(rows: u16, epoch: u64) -> Self {
        let layout = moke_vt::replica::Layout {
            cols: 80,
            rows,
            epoch,
        };
        let surface = moke_vt::replica::Surface::new(Default::default(), 80, rows);
        Self(surface.unwrap(), layout)
    }
    /// Draws one more screen, which covers `echoed` bytes of input over a
    /// link that sends every `interval_ms`. Says whether it was presented.
    async fn draw(
        &mut self,
        (fake, session): (&Fake, &Session),
        bytes: &[u8],
        target: Option<(Option<u64>, u64)>,
    ) -> bool {
        let layout = self.1;
        let base = self.0.latest();
        let operations = (!bytes.is_empty()).then_some(moke_vt::replica::Operation::Draw(bytes));
        self.0.commit(base, base + 1, base, None, operations).unwrap();
        let paint = self.0.prepare(layout, false).unwrap().unwrap();
        let (_control, mut offer, receipt) = crate::udp::offered(paint, layout, 0);
        offer.target = target.map(|(echoed, interval_ms)| crate::udp::Target {
            echoed,
            interval_ms,
        });
        fake.push(Ok(Received::Paint(offer)));
        let receipt = receipt.await;
        // The session settles the screen in the turn that presents it.
        session.turn(|_| ()).await.unwrap();
        let presented = receipt.is_some();
        if let Some(receipt) = receipt {
            self.0.confirm(receipt).unwrap();
        }
        presented
    }
}

/// A complete frame for a host that has none.
async fn frame(session: &Session) -> Vec<u8> {
    static BINDING: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(1);
    let binding = BINDING.fetch_add(1, Ordering::Relaxed);
    frame_for(session, binding).await
}
async fn frame_for(session: &Session, binding: i64) -> Vec<u8> {
    let frame = session.turn(move |d| {
        let session_id = d.snapshot(0).update.session_id;
        d.frame(moke_vt::engine::VtFrameRequest {
            session_id,
            binding,
            window_id: 1,
            first_row: 0,
            shift: None,
            extra_rows: 0,
            base_id: 0,
            pending_id: 0,
            part: 0,
        })
    });
    let frame = frame.await.unwrap().unwrap();
    (0..).map_while(|part| frame.part(part).ok()).flatten().collect()
}
/// Whether the first row is drawn as `$ ` and this, and nothing after it.
async fn shows(session: &Session, typed: &str) -> bool {
    drawn_text(session, &format!("$ {typed}  ")).await
}
/// Whether a row of the frame has this text, guesses included.
pub(super) async fn drawn_text(session: &Session, text: &str) -> bool {
    let text: Vec<u8> = text.encode_utf16().flat_map(u16::to_le_bytes).collect();
    frame(session).await.windows(text.len()).any(|part| part == text)
}

/// A session in which the echo of `a` was seen and `b` is under way.
async fn proven(port: &Port, serial: u64, interval_ms: u64) -> (Arc<Fake>, Session, Peer) {
    let (fake, session) = drawn(port, serial).await;
    let mut peer = Peer::new(24, 1);
    let link = (&*fake, &session);
    assert!(peer.draw(link, b"$ ", Some((Some(0), interval_ms))).await);
    type_key(&fake, &session, 'a').await;
    // Nothing says yet that the program echoes.
    assert!(shows(&session, "").await);
    assert!(peer.draw(link, b"a", Some((Some(1), interval_ms))).await);
    type_key(&fake, &session, 'b').await;
    (fake, session, peer)
}

#[tokio::test(start_paused = true)]
async fn only_keys_show_early_and_all_input_counts_once_as_it_leaves() {
    use moke_vt::engine::{VtExtraKey, VtInput, VtKeyStep};
    let extra = |key| VtInput::Extra { key, modifiers: 0 };
    let chars = |text: &str| VtExtraKey::Chars { text: text.into() };
    let macros = || VtExtraKey::Macro {
        bytes: b"xy".to_vec(),
    };
    let combo = |last| VtInput::Combo {
        steps: [chars("g"), last]
            .map(|key| VtKeyStep { key, modifiers: 0 })
            .into(),
        modifiers: 0,
    };
    let physical = |key: &str| VtInput::Physical {
        key: key.into(),
        modifiers: 0,
    };
    let mouse = VtInput::Mouse {
        button: 0,
        x: 1,
        y: 1,
        pressed: true,
    };
    let paste = VtInput::Paste { text: "xy".into() };
    let context = Context {
        visible: true,
        epoch: 1,
        ..Context::default()
    };
    enum Way {
        User(VtInput),
        Scroll(VtInput),
        Submit,
        Attach { withdrawn: bool },
    }
    use Way::*;
    bounded(async {
        // `ab` is shown before. Then what is shown after the input and after
        // one more key, what the peer makes of the input, and its bytes.
        for (serial, (way, after, next, answer, bytes)) in (1..).zip([
            (User(extra(chars("l"))), "abl", "ablc", "abl", 1),
            (User(combo(chars("t"))), "abgt", "abgtc", "abgt", 2),
            (User(physical("DEL")), "a", "ac", "a", 1),
            // What is shown stays. What follows has to prove itself again.
            (User(mouse), "ab", "ab", "ab", 9),
            (Scroll(physical("DPAD_UP")), "ab", "ab", "ab", 3),
            (User(paste), "ab", "ab", "abxy", 2),
            (User(extra(macros())), "ab", "ab", "abxy", 2),
            (User(combo(macros())), "ab", "ab", "abgxy", 3),
            // Not typed: all is dropped.
            (Submit, "a", "a", "abls", 3),
            (Attach { withdrawn: false }, "a", "a", "abfile", 4),
            // One that is withdrawn at the last moment never left.
            (Attach { withdrawn: true }, "ab", "abc", "ab", 0),
        ]) {
            let mut written = Vec::new();
            for predicted in [true, false] {
                let port = port();
                let (fake, session, mut peer) = proven(&port, serial, 90).await;
                if !predicted {
                    session.turn(|d| d.stop_predicting()).await.unwrap();
                }
                let expected = |text| if predicted { text } else { "a" };
                assert!(shows(&session, expected("ab")).await);
                let mode = session
                    .turn(move |d| {
                        d.context(context, 7).unwrap();
                        d.feed(b"\x1b[?1000h\x1b[?1006h".to_vec()).unwrap();
                        d.snapshot(0).update.input_generation
                    })
                    .await
                    .unwrap();
                match &way {
                    User(input) => intend(&session, input.clone(), Source::User).await,
                    Scroll(input) => {
                        intend(&session, input.clone(), Source::Scroll(7, mode)).await;
                    }
                    Submit => {
                        // It leaves in two writes, yet as one input.
                        let line = Input::Bytes(b"ls\r".to_vec());
                        let sent = session.turn(|d| d.input(line, Source::Submit));
                        assert_eq!(sent.await.unwrap(), InputResult::Accepted);
                    }
                    Attach { withdrawn } => {
                        let (entered, paused) = oneshot::channel();
                        let (release, resume) = oneshot::channel();
                        session
                            .turn(move |d| d.before_claim = Some((entered, resume)))
                            .await
                            .unwrap();
                        let claim = AttachClaim::new();
                        let (result, ()) = tokio::join!(
                            session.attach_insert("file".into(), context, claim.clone()),
                            async {
                                paused.await.unwrap();
                                assert!(!withdrawn || claim.withdraw());
                                release.send(()).unwrap();
                            }
                        );
                        assert_eq!(result == InputResult::Accepted, !withdrawn);
                    }
                }
                let pieces = match way {
                    Submit => 2,
                    Attach { withdrawn: true } => 0,
                    _ => 1,
                };
                let writes = fake.wait_writes(3 + pieces).await;
                let sizes = writes[3..].iter().map(|w| match w {
                    Write::Data(data, _) => data.len(),
                    _ => panic!("{w:?}"),
                });
                assert_eq!(sizes.sum::<usize>(), bytes);
                assert!(shows(&session, expected(after)).await, "{after} {bytes}");
                type_key(&fake, &session, 'c').await;
                assert!(shows(&session, expected(next)).await, "{next} {bytes}");
                // Only the screen that covers the last key settles it.
                let end = 3 + bytes as u64;
                let link = (&*fake, &session);
                for (echoed, waits, last) in [(end - 1, predicted, ""), (end, false, "c")] {
                    let screen = format!("\x1b[3G\x1b[K{answer}{last}");
                    assert!(peer.draw(link, screen.as_bytes(), Some((Some(echoed), 90))).await);
                    let due = session.turn(|d| d.prediction_due().is_some()).await.unwrap();
                    assert_eq!(due, waits, "{answer} {echoed}");
                }
                assert_eq!(session.turn(|d| d.predictor.is_some()).await.unwrap(), predicted);
                written.push(fake.writes());
                fake.end(None);
                until(&port, op(serial), terminal(op(serial))).await;
                finish(&port, op(serial), &session).await;
            }
            assert_eq!(written[0], written[1]);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn only_a_presented_screen_settles_guesses_and_another_pane_has_to_prove_itself() {
    bounded(async {
        let port = port();
        let (fake, session, mut peer) = proven(&port, 1, 90).await;
        let link = (&*fake, &session);
        assert!(shows(&session, "ab").await);
        // The text is there, but this paint does not say what it covers.
        assert!(peer.draw(link, b"b", None).await);
        let waits = || session.turn(|d| d.prediction_due().is_some());
        assert!(waits().await.unwrap());
        assert!(peer.draw(link, b"", Some((Some(2), 90))).await);
        assert!(!waits().await.unwrap());

        // Before the next key, and before the next screen.
        session.publish_pane(5);
        type_key(&fake, &session, 'c').await;
        assert!(shows(&session, "ab").await);
        assert!(peer.draw(link, b"c", Some((Some(3), 90))).await);
        type_key(&fake, &session, 'd').await;
        assert!(shows(&session, "abcd").await);
        session.publish_pane(6);
        assert!(peer.draw(link, b"d", Some((Some(4), 90))).await);
        // Away and back again.
        session.publish_pane(5);
        type_key(&fake, &session, 'e').await;
        assert!(shows(&session, "abcd").await);
        assert!(peer.draw(link, b"e", Some((Some(5), 90))).await);
        type_key(&fake, &session, 'f').await;
        assert!(shows(&session, "abcdef").await);

        // Another size drops what is shown. A screen for the size before is
        // not presented, so it does not settle what was typed since.
        resize(&session, 81).await;
        assert!(shows(&session, "abcde").await);
        type_key(&fake, &session, 'g').await;
        assert!(!peer.draw(link, b"fg", Some((Some(7), 90))).await);
        assert!(waits().await.unwrap());
        session.turn(|d| d.control(Mutation::Reset)).await.unwrap().unwrap();
        assert!(!waits().await.unwrap());
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_state_without_output_still_settles_guesses_but_wakes_no_host_for_nothing() {
    bounded(async {
        let port = port();
        let (fake, session, mut peer) = proven(&port, 1, 90).await;
        let link = (&*fake, &session);
        assert!(peer.draw(link, b"b", Some((Some(2), 90))).await);
        let told = || session.turn(|d| *d.changed.borrow());
        // The round trip changes meanwhile, and the next key goes by it.
        let mut before = told().await.unwrap();
        assert!(peer.draw(link, b"", Some((Some(2), 20))).await);
        assert_eq!(told().await.unwrap(), before);
        type_key(&fake, &session, 'c').await;
        assert!(shows(&session, "ab").await);
        assert!(peer.draw(link, b"c", Some((Some(3), 20))).await);
        before = told().await.unwrap();
        assert!(peer.draw(link, b"", Some((Some(3), 90))).await);
        assert_eq!(told().await.unwrap(), before);
        type_key(&fake, &session, 'd').await;
        assert!(shows(&session, "abcd").await);

        // It goes on showing while nothing decides about it. That is no news.
        before = told().await.unwrap();
        assert!(peer.draw(link, b"", Some((Some(3), 90))).await);
        assert_eq!(told().await.unwrap(), before);
        assert!(shows(&session, "abcd").await);
        // The program took the key without showing it.
        assert!(peer.draw(link, b"", Some((Some(4), 90))).await);
        assert!(shows(&session, "abc").await);
        assert!(told().await.unwrap() > before);

        // Nothing to draw either, but news.
        before = told().await.unwrap();
        let at = Some((Some(4), 90));
        assert!(peer.draw(link, b"\x1b]2;T\x07", at).await);
        let named = session.next(before).await.unwrap();
        assert_eq!((named.title.as_str(), named.gap), ("T", false));
        assert!(peer.draw(link, b"\x1b]52;c;eA==\x07", at).await);
        assert!(session.next(named.through).await.unwrap().gap);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_fast_link_shows_nothing_early_until_the_peer_is_late() {
    bounded(async {
        let port = port();
        let (fake, session, _peer) = proven(&port, 1, 20).await;
        let start = tokio::time::Instant::now();
        assert!(shows(&session, "a").await);
        tokio::time::sleep_until(start + Duration::from_millis(249)).await;
        assert!(shows(&session, "a").await);
        // No other event wakes the session.
        let seen = session.turn(|d| d.snapshot(0).through).await.unwrap();
        session.next(seen).await.unwrap();
        assert_eq!(start.elapsed(), Duration::from_millis(250));
        assert!(shows(&session, "ab").await);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn frames_on_a_fast_link_are_those_without_a_predictor() {
    bounded(async {
        let mut runs = Vec::new();
        for predicted in [true, false] {
            let port = port();
            let (fake, session) = drawn(&port, 1).await;
            if !predicted {
                session.turn(|d| d.stop_predicting()).await.unwrap();
            }
            let mut peer = Peer::new(24, 1);
            let (mut seen, mut end) = (Vec::new(), 0);
            // The host is not told more often either.
            let look = async |binding| {
                let told = session.turn(|d| *d.changed.borrow()).await.unwrap();
                (told, frame_for(&session, binding).await)
            };
            let keys = "ls -la\x7f\x7f\u{e9}\rexit";
            for (n, key) in (1..).zip(keys.chars()) {
                type_key(&fake, &session, key).await;
                seen.push(look(2 * n).await);
                let echo: &[u8] = match key {
                    '\x7f' => b"\x08 \x08",
                    '\r' => b"\r\n$ ",
                    _ => &key.to_string().into_bytes(),
                };
                end += key.len_utf8() as u64;
                let target = Some((Some(end), 20));
                assert!(peer.draw((&fake, &session), echo, target).await);
                seen.push(look(2 * n + 1).await);
            }
            assert_eq!(session.turn(|d| d.predictor.is_some()).await.unwrap(), predicted);
            runs.push(seen);
            fake.end(None);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        }
        assert!(runs[0] == runs[1]);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_session_that_cannot_predict_only_stops_predicting() {
    #[derive(Clone, Copy, Debug, PartialEq)]
    enum Cause {
        Count,
        Echo,
        Screen,
        Drain,
        End,
    }
    bounded(async {
        for cause in [Cause::Count, Cause::Echo, Cause::Screen, Cause::Drain, Cause::End] {
            let port = port();
            let (fake, session, mut peer) = proven(&port, 1, 90).await;
            let link = (&*fake, &session);
            assert!(shows(&session, "ab").await);
            match cause {
                // The link has taken a byte that the session never gave it.
                Cause::Count => (fake.taking.get().unwrap())(1),
                Cause::Echo => assert!(peer.draw(link, b"", Some((None, 90))).await),
                Cause::Screen => {
                    // Taller than what can be read at once. Output that nothing
                    // was typed for does not need it to be read.
                    apply(&session, Size { rows: 257, ..SIZE }).await;
                    peer = Peer::new(257, 2);
                    let link = (&*fake, &session);
                    assert!(peer.draw(link, b"$ a", Some((Some(2), 90))).await);
                    assert!(session.turn(|d| d.predictor.is_some()).await.unwrap());
                }
                Cause::Drain => {
                    fake.push(Ok(Received::Draining));
                    fake.consumed(3).await;
                    session.turn(|_| ()).await.unwrap();
                }
                Cause::End => {
                    fake.end(None);
                    until(&port, op(1), terminal(op(1))).await;
                }
            }
            if !matches!(cause, Cause::Drain | Cause::End) {
                // Input goes on. The next key finds out at the latest.
                for key in ['c', 'd'] {
                    type_key(&fake, &session, key).await;
                }
                let mut writes = fake.writes();
                writes.retain(|w| matches!(w, Write::Data(..)));
                let typed = [b"a", b"b", b"c", b"d"].map(|b| Write::Data(b.to_vec(), Source::Key));
                assert_eq!(writes, typed);
            }
            assert!(session.turn(|d| d.predictor.is_none()).await.unwrap(), "{cause:?}");
            assert!(shows(&session, "a").await, "{cause:?}");
            if cause != Cause::End {
                assert!(peer.draw(link, b"bcd", Some((Some(4), 90))).await);
                assert!(shows(&session, "abcd").await);
            }
            if cause != Cause::End {
                fake.end(None);
                until(&port, op(1), terminal(op(1))).await;
            }
            finish(&port, op(1), &session).await;
        }
    })
    .await;
}

/// What the program heard of the user by now. Nothing else was written but sizes.
async fn heard_of_focus(fake: &Fake) -> Vec<&'static str> {
    // Everything that is due is on its way.
    tokio::time::sleep(Duration::from_millis(1)).await;
    let name = |w: &Write| match w {
        Write::Data(bytes, Source::Focus) if bytes == b"\x1b[O" => Some("left"),
        Write::Data(bytes, Source::Focus) if bytes == b"\x1b[I" => Some("back"),
        Write::Resize { .. } => None,
        other => panic!("{other:?}"),
    };
    fake.writes().iter().filter_map(name).collect()
}
async fn look(session: &Session, visible: bool) {
    let seen = session.turn(move |d| {
        let epoch = d.context.epoch + 1;
        d.context(Context { visible, epoch, ..d.context }, 0)
    });
    seen.await.unwrap().unwrap();
}

#[tokio::test(start_paused = true)]
async fn only_a_program_that_asked_hears_that_the_user_left_and_came_back() {
    const ON: &[u8] = b"\x1b[?2004h\x1b[?1004h";
    const OFF: &[u8] = b"\x1b[?2004l\x1b[?1004l";
    enum Step {
        Look(bool),
        Feed(&'static [u8]),
    }
    use Step::*;
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        let mut reads = 0;
        let mut expected = Vec::new();
        for (step, wait, told) in [
            // A shell hears nothing.
            (Look(true), 5000, ""),
            (Look(false), 5000, ""),
            (Look(true), 5000, ""),
            // The program takes the user to be there.
            (Feed(ON), 5000, ""),
            (Look(false), 998, ""),
            (Look(true), 1, ""),
            (Look(false), 998, ""),
            (Look(true), 1, ""),
            (Look(false), 998, ""),
            (Feed(b"output"), 1, "left"),
            (Look(false), 500_000, ""),
            // It sets its modes again, with or without this one.
            (Feed(b"\x1b[?2004h"), 5000, ""),
            (Look(true), 5000, "back"),
            (Feed(b"\x1b[?2004h"), 5000, ""),
            (Look(false), 5000, "left"),
            (Feed(b"\x1b[?1004h"), 5000, ""),
            (Look(true), 0, "back"),
            (Look(true), 5000, ""),
            // Gone before it is said, and another one starts meanwhile.
            (Look(false), 500, ""),
            (Feed(OFF), 5000, ""),
            (Feed(b"$ "), 5000, ""),
            (Feed(ON), 0, "left"),
            (Feed(OFF), 0, ""),
            (Feed(ON), 0, "left"),
            // Nothing to take back after a reset.
            (Feed(b"\x1bc"), 0, ""),
            (Look(true), 5000, ""),
        ] {
            match step {
                Look(visible) => look(&session, visible).await,
                Feed(bytes) => {
                    reads += 1;
                    fake.output(bytes);
                    fake.consumed(reads).await;
                }
            }
            tokio::time::sleep(Duration::from_millis(wait)).await;
            expected.extend((!told.is_empty()).then_some(told));
            assert_eq!(heard_of_focus(&fake).await, expected);
        }
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        look(&session, false).await;
        tokio::time::sleep(Duration::from_secs(9)).await;
        assert_eq!(heard_of_focus(&fake).await, expected);
        finish(&port, op(1), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_report_of_focus_waits_for_all_else_and_ends_no_guess() {
    let focus = || Write::Data(b"\x1b[O".to_vec(), Source::Focus);
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        fake.wait_writes(1).await;
        tokio::time::sleep(Duration::from_secs(5)).await;
        let start = tokio::time::Instant::now();
        resize(&session, 81).await;
        fake.wait_writes(2).await;
        resize(&session, 82).await;
        fake.output(b"\x1b[?1004h");
        fake.consumed(1).await;
        tokio::time::sleep(Duration::from_millis(50)).await;
        resize(&session, 83).await;
        let writes = fake.wait_writes(4).await;
        assert_eq!(writes[1..], [size(81, false), size(83, false), focus()]);
        assert_eq!(start.elapsed(), Duration::from_millis(100));

        // The program ends while a size is on its way. Another asks then.
        fake.output(b"\x1b[?1004l");
        fake.hold(true);
        resize(&session, 84).await;
        fake.wait_writes(5).await;
        fake.output(b"\x1b[?1004h");
        fake.consumed(3).await;
        tokio::time::sleep(Duration::from_secs(5)).await;
        fake.output(b"\x1b[?1004l$ ");
        fake.consumed(4).await;
        fake.hold(false);
        tokio::time::sleep(Duration::from_secs(5)).await;
        assert_eq!(fake.writes()[4..], [size(84, false)]);
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        finish(&port, op(1), &session).await;

        let (fake, session, mut peer) = proven(&port, 2, 90).await;
        let online = session.turn(|d| {
            let status = crate::udp::MoshStatus::Online;
            d.hear(d.mosh.map(|health| crate::udp::MoshHealth { status, ..health }));
        });
        online.await.unwrap();
        tokio::time::sleep(Duration::from_secs(1)).await;
        type_key(&fake, &session, 'c').await;
        assert!(shows(&session, "abc").await);
        let asks = b"b\x1b[?1004h";
        assert!(peer.draw((&fake, &session), asks, Some((Some(2), 90))).await);
        let writes = fake.wait_writes(5).await;
        assert_eq!(writes[4], focus());
        assert!(shows(&session, "abc").await);
        // It counts as taken like all else, so guessing goes on.
        type_key(&fake, &session, 'd').await;
        assert!(shows(&session, "abcd").await);
        fake.end(None);
        until(&port, op(2), terminal(op(2))).await;
        finish(&port, op(2), &session).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_peer_out_of_touch_says_what_is_new_before_it_hears_of_focus() {
    use crate::udp::{
        MoshSendFailure::NoNetwork,
        MoshStatus::{NoContact, Online},
    };
    bounded(async {
        for ended in [false, true] {
            let port = port();
            let fake = Fake::new();
            let (control, health) = crate::udp::test_health();
            assert!(fake.presentation.set(control).is_ok());
            let session = open(&port, op(1), fake.connector()).await;
            until(&port, op(1), ready(op(1))).await;
            let status = |status| health.send_modify(|h| h.status = status);
            status(Online);
            tokio::time::sleep(Duration::from_secs(5)).await;
            fake.output(b"\x1b[?1004h");
            assert_eq!(heard_of_focus(&fake).await, ["left"]);
            status(NoContact);
            assert_eq!(heard_of_focus(&fake).await, ["left"]);
            look(&session, true).await;
            tokio::time::sleep(Duration::from_secs(500)).await;
            assert_eq!(heard_of_focus(&fake).await, ["left"]);
            status(Online);
            assert_eq!(heard_of_focus(&fake).await, ["left"]);
            if ended {
                fake.output(b"\x1b[?1004l$ ");
            }
            tokio::time::sleep(Duration::from_secs(5)).await;
            let heard = if ended { vec!["left"] } else { vec!["left", "back"] };
            assert_eq!(heard_of_focus(&fake).await, heard);
            fake.end(None);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        }
        // The device knows that it has no network long before the peer is out
        // of touch. Only what is still so in the end is told then.
        for returns in [true, false] {
            let port = port();
            let fake = Fake::new();
            let (control, health) = crate::udp::test_health();
            assert!(fake.presentation.set(control).is_ok());
            let session = open(&port, op(1), fake.connector()).await;
            until(&port, op(1), ready(op(1))).await;
            health.send_modify(|h| h.status = Online);
            look(&session, true).await;
            fake.output(b"\x1b[?1004h");
            tokio::time::sleep(Duration::from_secs(5)).await;
            health.send_modify(|h| h.send_failure = Some(NoNetwork));
            assert_eq!(heard_of_focus(&fake).await, [""; 0]);
            look(&session, false).await;
            tokio::time::sleep(Duration::from_secs(2)).await;
            look(&session, returns).await;
            assert_eq!(heard_of_focus(&fake).await, [""; 0]);
            health.send_modify(|h| h.status = NoContact);
            tokio::time::sleep(Duration::from_secs(500)).await;
            health.send_modify(|h| (h.status, h.send_failure) = (Online, None));
            assert_eq!(heard_of_focus(&fake).await, [""; 0]);
            tokio::time::sleep(Duration::from_secs(5)).await;
            let heard = if returns { vec![] } else { vec!["left"] };
            assert_eq!(heard_of_focus(&fake).await, heard);
            fake.end(None);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        }
    })
    .await;
}

/// Looks at the clock may lie apart, as on a device that has just woken up.
struct Leaps {
    start: tokio::time::Instant,
    /// The looks that come before a second is gone.
    before: AtomicUsize,
}
impl crate::clock::Clock for Leaps {
    fn sample(&self) -> crate::clock::Sample {
        let looks = |n: usize| (n < usize::MAX).then(|| n.saturating_sub(1));
        let before = self.before.try_update(Ordering::AcqRel, Ordering::Acquire, looks);
        let gone = if before == Ok(0) { 1 } else { 0 };
        let elapsed = self.start.elapsed() + Duration::from_secs(gone);
        crate::clock::Sample {
            elapsed,
            runnable: elapsed,
        }
    }
}

#[tokio::test(start_paused = true)]
async fn the_user_leaves_between_any_two_looks_at_the_clock() {
    bounded(async {
        for before in 0..40 {
            let clock = Arc::new(Leaps {
                start: tokio::time::Instant::now(),
                before: AtomicUsize::new(usize::MAX),
            });
            let port = Port::start(&tokio::runtime::Handle::current(), 1, clock.clone());
            let fake = Fake::new();
            let session = open(&port, op(1), fake.connector()).await;
            until(&port, op(1), ready(op(1))).await;
            look(&session, true).await;
            fake.output(b"\x1b[?1004h");
            tokio::time::sleep(Duration::from_secs(5)).await;
            look(&session, false).await;
            clock.before.store(before, Ordering::Release);
            fake.output(b"x");
            tokio::time::sleep(Duration::from_secs(2)).await;
            assert_eq!(heard_of_focus(&fake).await, ["left"], "{before}");
            fake.end(None);
            until(&port, op(1), terminal(op(1))).await;
            finish(&port, op(1), &session).await;
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn the_host_hears_of_a_program_once_its_state_stays() {
    use moke_vt::status::ProgramState::*;
    bounded(async {
        let port = port();
        let fake = Fake::new();
        let session = open(&port, op(1), fake.connector()).await;
        until(&port, op(1), ready(op(1))).await;
        let state = async || {
            let snapshot = session.turn(|d| d.snapshot(0)).await.unwrap();
            (snapshot.program.map(|p| p.state), snapshot.percent)
        };
        let told = async || {
            let start = tokio::time::Instant::now();
            let mut after = session.turn(|d| d.snapshot(0).through).await.unwrap();
            let before = state().await;
            while state().await == before {
                after = session.next(after).await.unwrap().through;
            }
            start.elapsed()
        };
        let second = Duration::from_secs(1);
        fake.output(b"\x1b[?1004h\x1b]7501;state=blocked:kind=permission\x07\x1b]9;4;1;40\x07");
        fake.consumed(1).await;
        assert_eq!(state().await, (None, Some(40)));
        assert_eq!(told().await, second);
        assert_eq!(state().await.0, Some(Blocked));

        // An answer of the terminal is no key, and neither is the wheel.
        fake.output(b"\x1b[6n");
        fake.wait_writes(3).await;
        let wheel = |d: &mut Display| {
            let source = Source::Scroll(d.token, d.snapshot(0).update.input_generation);
            d.input(Input::Bytes(b"\x1b[A".to_vec()), source)
        };
        assert_eq!(session.turn(wheel).await.unwrap(), InputResult::Accepted);
        assert_eq!(state().await.0, Some(Blocked));
        // Nothing comes back for the key, and the host hears of it all the same.
        let after = session.turn(|d| d.snapshot(0).through).await.unwrap();
        press(&session, b'y').await;
        let snapshot = session.next(after).await.unwrap();
        assert_eq!(snapshot.program.map(|p| p.state), Some(Idle));

        fake.output(b"\x1b]7501;state=done\x07");
        fake.consumed(3).await;
        assert_eq!(told().await, second);
        assert_eq!(state().await.0, Some(Done));
        look(&session, true).await;
        assert_eq!(state().await.0, Some(Idle));

        fake.push(Ok(Received::Draining));
        fake.consumed(4).await;
        assert_eq!(state().await, (None, None));
        fake.end(None);
        until(&port, op(1), terminal(op(1))).await;
        assert_eq!(state().await, (None, None));
        finish(&port, op(1), &session).await;
    })
    .await;
}
