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
            closes: AtomicUsize::new(0),
        })
    }
    pub(super) fn push(&self, item: Result<Received, SshError>) {
        self.script.send(item).unwrap();
    }
    pub(super) fn output(&self, display: &[u8]) {
        self.push(Ok(Received::Output(Chunk {
            display: display.to_vec(),
        })));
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
    pub(super) fn closes(&self) -> usize {
        self.closes.load(Ordering::Acquire)
    }
    pub(super) fn live(self: &Arc<Self>) -> Live {
        Live {
            link: self.clone(),
            login: Login::default(),
            tmux: None,
            lend: None,
            exit_notice: None,
        }
    }
}
impl Link for Fake {
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            let mut reads = self.reads.lock().await;
            match reads.recv().await {
                Some(item) => item,
                None => std::future::pending().await,
            }
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), SshError>> {
        Box::pin(async move {
            self.writes.send_modify(|w| w.push(item));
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

pub(super) fn seed() -> Seed {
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
    }
}

pub(super) fn port() -> Port {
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
pub(super) fn connector(
    run: impl Future<Output = Result<Live, Failure>> + Send + 'static,
) -> Connector {
    Box::new(move |_| Box::pin(run))
}
pub(super) async fn open(port: &Port, op: OperationId, connector: Connector) -> Session {
    let executor = SshExecutor::new(tokio::runtime::Handle::current());
    assert_eq!(
        port.open_session(op, seed(), Membership::Data(executor), connector)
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
                Write::Resize(pty(SIZE)),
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
        assert!(session.forward("localhost".into(), 80).await.is_none());
        assert_eq!(fake.closes(), 1);
        finish(&port, op(2), &session).await;
    })
    .await;
}
