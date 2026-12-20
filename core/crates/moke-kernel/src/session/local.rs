// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Links that never leave the device: a fixed sample drawn as link output,
//! and a terminal refused before it could connect. Neither dials, borrows a
//! connection nor asks the platform, and neither joins the multiplexer.
//!
//! The seed's target has no reader here: admission outside the multiplexer
//! only checks the seed's id, and these links make no platform requests.
use super::*;
use tokio::sync::Notify;

/// The largest sample a preview link accepts.
pub const PREVIEW_LIMIT: usize = 64 << 10;

pub enum Local {
    /// Draws the sample once ready and again after every size marker.
    /// Built through [`Local::preview`], which bounds the sample.
    #[non_exhaustive]
    Preview(Vec<u8>),
    /// Fails at once with the generic failure line.
    Refused,
}
impl Local {
    /// `None` when the sample exceeds [`PREVIEW_LIMIT`].
    pub fn preview(sample: Vec<u8>) -> Option<Self> {
        (sample.len() <= PREVIEW_LIMIT).then_some(Self::Preview(sample))
    }
    /// Always admitted outside the multiplexer.
    pub fn link(self) -> (Membership, Connector) {
        let connector: Connector = match self {
            Self::Preview(sample) => Box::new(move |_| {
                Box::pin(async move {
                    let link = Arc::new(Sample {
                        bytes: sample,
                        due: Notify::new(),
                    });
                    Ok(Live {
                        link,
                        origin: Origin::Rendered,
                        login: Login::default(),
                        tmux: None,
                        lend: None,
                        dial: None,
                        exit_notice: None,
                        extension: None,
                    })
                })
            }),
            // The host keeps its own reason; the line comes from the generic text.
            Self::Refused => Box::new(|_| {
                Box::pin(async {
                    Err(Failure {
                        error: SshError::Callback,
                        key: String::new(),
                        rejected: false,
                    })
                })
            }),
        };
        (Membership::Absent, connector)
    }
}

/// Like a remote shell that redraws after a window change: each size marker
/// is written after the terminal took that size, so the replay always lands
/// in the new geometry. Markers written before a read merge into one replay.
struct Sample {
    bytes: Vec<u8>,
    due: Notify,
}
impl Link for Sample {
    // A marker redraws the sample locally. There is no peer to notify.
    fn resize_interval(&self) -> Duration {
        Duration::ZERO
    }
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            self.due.notified().await;
            Ok(Received::Output(Chunk {
                display: self.bytes.clone(),
                ..Chunk::default()
            }))
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>> {
        // Input and replies have no reader.
        if matches!(item, Write::Resize { .. }) {
            self.due.notify_one();
        }
        Box::pin(async { Ok(()) })
    }
    fn close(&self) {}
}

#[cfg(test)]
mod tests {
    use super::super::fake::{bounded, op, port, ready, terminal, until};
    use super::*;
    use moke_ssh::Pty;
    use moke_vt::{Point, Width};
    use std::task::Poll;

    const E: &str = "\x1b";

    fn sample() -> Vec<u8> {
        let mut s = format!("{E}[3J{E}[2J{E}[H");
        s.push_str(&format!(
            "{E}[1;32muser@moke{E}[0m:{E}[1;34m~/app{E}[0m$ ls\r\n"
        ));
        s.push_str("src  README.md\r\n");
        s.push_str("if x >= 0  你好\r\n ");
        for i in 0..8 {
            s.push_str(&format!("{E}[48;5;{i}m  "));
        }
        s.push_str(&format!("{E}[0m\r\n "));
        for i in 8..16 {
            s.push_str(&format!("{E}[48;5;{i}m  "));
        }
        s.push_str(&format!("{E}[0m"));
        s.into_bytes()
    }
    const LINES: [&str; 3] = ["user@moke:~/app$ ls", "src  README.md", "if x >= 0  你好"];

    fn seed(failed: &str) -> Seed {
        let mut seed = super::super::fake::seed();
        seed.text = Text {
            connecting: String::new(),
            failed: failed.into(),
            errors: Default::default(),
            disconnected: String::new(),
            normal: "finished".into(),
            interrupted: String::new(),
            command_exit: String::new(),
            ended_code: String::new(),
            ended_signal: String::new(),
        };
        seed
    }

    async fn open(port: &Port, serial: u64, local: Local) -> Session {
        let (membership, connector) = local.link();
        assert_eq!(
            port.open_session(op(serial), seed("[x]"), membership, connector)
                .await
                .unwrap(),
            Admission::Accepted
        );
        port.session(op(serial)).await.unwrap().unwrap()
    }

    /// The visible rows' text, trailing blanks trimmed.
    async fn rows(session: &Session) -> Vec<String> {
        session
            .turn(|d| {
                let size = d.size;
                let version = d.terminal.version();
                let frame = d
                    .terminal
                    .read_rows(version, 0, usize::from(size.rows))
                    .unwrap();
                frame
                    .rows
                    .iter()
                    .map(|row| {
                        let line: String = row
                            .cells
                            .iter()
                            .filter(|c| matches!(c.width, Width::Single | Width::Double))
                            .map(|c| {
                                if c.text.is_empty() {
                                    " "
                                } else {
                                    c.text.as_str()
                                }
                            })
                            .collect();
                        line.trim_end().to_string()
                    })
                    .collect()
            })
            .await
            .unwrap()
    }

    /// The sample fills the first rows: its text, the two bands of palette
    /// backgrounds 0-7 and 8-15 in pairs after one plain cell, and the cursor
    /// after the second band.
    async fn sample_shown(session: &Session) -> bool {
        let text = rows(session).await;
        if text[..3] != LINES || text[3..].iter().any(|l| !l.is_empty()) {
            return false;
        }
        session
            .turn(|d| {
                let version = d.terminal.version();
                let frame = d.terminal.read_rows(version, 3, 2).unwrap();
                let band = |row: usize, first: i32| {
                    let backgrounds: Vec<i32> = frame.rows[row]
                        .cells
                        .iter()
                        .filter(|c| (1..17).contains(&c.col))
                        .map(|c| c.style.bg)
                        .collect();
                    let expected: Vec<i32> = (first..first + 8).flat_map(|i| [i, i]).collect();
                    backgrounds == expected
                        && frame.rows[row]
                            .cells
                            .iter()
                            .all(|c| (1..17).contains(&c.col) || c.style.bg == -1)
                };
                band(0, 0) && band(1, 8) && frame.cursor == Point { row: 4, col: 17 }
            })
            .await
            .unwrap()
    }

    /// Waits for the session to change until the sample is shown.
    async fn until_shown(session: &Session, mut after: u64) -> u64 {
        loop {
            after = session.next(after).await.unwrap().through;
            if sample_shown(session).await {
                return after;
            }
        }
    }

    fn no_requests(seen: &[Notice]) {
        assert!(
            !seen.iter().any(|n| matches!(n, Notice::Request { .. })),
            "{seen:?}"
        );
    }

    /// Acknowledges control batches until `last` matches, returning every notice.
    async fn all_until(port: &Port, last: impl Fn(&Notice) -> bool) -> Vec<Notice> {
        let mut seen = Vec::new();
        loop {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
            let done = batch.items.iter().any(&last);
            seen.extend(batch.items);
            if done {
                return seen;
            }
        }
    }

    async fn resize(session: &Session, cols: u16) {
        let mut size = session.turn(|d| d.size).await.unwrap();
        size.cols = cols;
        session
            .turn(move |d| d.control(Mutation::Resize { size, anchor: None }))
            .await
            .unwrap()
            .unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn a_preview_draws_its_sample_again_in_every_new_size() {
        bounded(async {
            let port = port();
            let session = open(&port, 1, Local::preview(sample()).unwrap()).await;
            let mut seen = all_until(&port, ready(op(1))).await;
            let after = until_shown(&session, 0).await;
            // Only a replay can bring the sample back after the screen is cleared.
            session
                .turn(|d| d.feed(format!("{E}[3J{E}[2J").into_bytes()))
                .await
                .unwrap()
                .unwrap();
            assert!(!sample_shown(&session).await);
            resize(&session, 40).await;
            until_shown(&session, after).await;
            assert_eq!(session.turn(|d| d.size.cols).await.unwrap(), 40);
            session.stop();
            seen.extend(all_until(&port, terminal(op(1))).await);
            no_requests(&seen);
            assert!(port.dispose(op(1)).await.unwrap());
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn a_preview_accepts_and_drops_input_and_replies() {
        bounded(async {
            let port = port();
            let session = open(&port, 1, Local::preview(sample()).unwrap()).await;
            until(&port, op(1), ready(op(1))).await;
            let after = until_shown(&session, 0).await;
            session
                .turn(|d| d.feed(format!("{E}[3J{E}[2J").into_bytes()))
                .await
                .unwrap()
                .unwrap();
            let results = session
                .turn(|d| {
                    let typed = d.input(Input::Bytes(b"typed\r".to_vec()), Source::User);
                    // A device status report asks for a terminal reply.
                    d.feed(format!("{E}[6n").into_bytes()).unwrap();
                    (typed, d.queue.wire(d.stage, b"wire".to_vec()))
                })
                .await
                .unwrap();
            assert_eq!(results, (InputResult::Accepted, InputResult::Accepted));
            // The marker follows the input, so its replay proves the link took it.
            let cols = session.turn(|d| d.size.cols).await.unwrap();
            resize(&session, cols).await;
            until_shown(&session, after).await;
            let state = session
                .turn(|d| (d.stage, d.queue.pending()))
                .await
                .unwrap();
            assert_eq!(state, (Stage::Ready, 0));
            session.stop();
            until(&port, op(1), terminal(op(1))).await;
            assert!(port.dispose(op(1)).await.unwrap());

            // On the link itself, input, replies and wire replies leave one
            // pending read waiting; only a size marker draws the sample.
            let link = Arc::new(Sample {
                bytes: b"sample".to_vec(),
                due: Notify::new(),
            });
            let mut cx = std::task::Context::from_waker(std::task::Waker::noop());
            let mut read = Arc::clone(&link).read();
            assert!(read.as_mut().poll(&mut cx).is_pending());
            let size = Pty {
                cols: 80,
                rows: 24,
                px: 0,
                py: 0,
            };
            for item in [
                Write::Data(b"typed\r".to_vec(), Source::User),
                Write::Data(format!("{E}[1;1R").into_bytes(), Source::Reply),
                Write::Wire(b"wire".to_vec()),
            ] {
                let mut write = Arc::clone(&link).write(item);
                assert!(matches!(write.as_mut().poll(&mut cx), Poll::Ready(Ok(()))));
                assert!(read.as_mut().poll(&mut cx).is_pending());
            }
            let mut write = Arc::clone(&link).write(Write::Resize {
                size,
                forced: false,
            });
            assert!(matches!(write.as_mut().poll(&mut cx), Poll::Ready(Ok(()))));
            match read.as_mut().poll(&mut cx) {
                Poll::Ready(Ok(Received::Output(chunk))) => assert_eq!(chunk.display, b"sample"),
                _ => panic!("the size marker drew nothing"),
            }
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn a_refused_terminal_shows_only_its_failure_line() {
        bounded(async {
            let port = port();
            let session = open(&port, 1, Local::Refused).await;
            let seen = all_until(&port, terminal(op(1))).await;
            no_requests(&seen);
            assert!(
                seen.iter().any(|n| matches!(n,
                    Notice::Terminal { op: o, outcome: Outcome::Denied } if *o == op(1))),
                "{seen:?}"
            );
            let state = session
                .turn(|d| {
                    let s = d.snapshot(0);
                    (s.stage, s.display_code, s.failure_key, s.update.eof)
                })
                .await
                .unwrap();
            assert_eq!(state, (Stage::Failed, -1, String::new(), true));
            let text = rows(&session).await;
            let shown: Vec<(usize, &str)> = text
                .iter()
                .enumerate()
                .filter(|(_, l)| !l.is_empty())
                .map(|(i, l)| (i, l.as_str()))
                .collect();
            assert_eq!(shown, [(1, "[x]")]);
            assert!(port.dispose(op(1)).await.unwrap());
            assert!(port.session(op(1)).await.unwrap().is_none());
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn a_preview_is_bounded_and_admitted_only_outside_the_multiplexer() {
        use moke_domain::tmux_machine::{TmuxInput, TmuxRegistration};
        assert!(Local::preview(vec![b'x'; PREVIEW_LIMIT + 1]).is_none());
        assert!(Local::preview(vec![b'x'; PREVIEW_LIMIT]).is_some());
        bounded(async {
            let port = port();
            port.tmux_start().await.unwrap();
            let taken = seed("");
            let registration = TmuxRegistration {
                scope: taken.scope(),
                host_id: "s".into(),
                network_id: None,
                intent: moke_domain::TmuxIntent::None,
                ready: None,
                ticket: 0,
                persistent: false,
                uses_mosh: false,
                ssh_fallback: false,
            };
            assert!(
                port.tmux_fact(TmuxInput::Register {
                    connection: registration
                })
                .await
                .unwrap()
                .accepted
            );
            for local in [Local::preview(sample()).unwrap(), Local::Refused] {
                let (membership, connector) = local.link();
                assert_eq!(
                    port.open_session(op(1), seed(""), membership, connector)
                        .await
                        .unwrap(),
                    Admission::Invalid
                );
            }
            assert!(port.session(op(1)).await.unwrap().is_none());
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn stopping_a_preview_keeps_its_result_once_ready_and_cancels_it_before() {
        bounded(async {
            let port = port();
            // Ready first: the result stands.
            let session = open(&port, 1, Local::preview(sample()).unwrap()).await;
            let mut seen = until(&port, op(1), ready(op(1))).await;
            until_shown(&session, 0).await;
            session.stop();
            seen.extend(until(&port, op(1), terminal(op(1))).await);
            super::super::fake::settled_once(&seen, Outcome::Succeeded, Outcome::Succeeded);
            assert!(port.dispose(op(1)).await.unwrap());
            assert!(port.session(op(1)).await.unwrap().is_none());

            // Stopped while its link is still being produced.
            let (release, gate) = oneshot::channel::<()>();
            let (membership, connector) = Local::preview(sample()).unwrap().link();
            let held: Connector = Box::new(move |opening| {
                Box::pin(async move {
                    gate.await.unwrap();
                    connector(opening).await
                })
            });
            assert_eq!(
                port.open_session(op(2), seed(""), membership, held)
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            let session = port.session(op(2)).await.unwrap().unwrap();
            session.stop();
            let _ = release.send(());
            let seen = until(&port, op(2), terminal(op(2))).await;
            super::super::fake::settled_once(&seen, Outcome::Cancelled, Outcome::Cancelled);
            assert!(port.dispose(op(2)).await.unwrap());
            assert!(port.session(op(2)).await.unwrap().is_none());
        })
        .await;
    }
}
