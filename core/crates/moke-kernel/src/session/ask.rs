// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What a server asks while signing in, answered in the terminal that
//! connects, as a command line client does it.
use super::*;
use crate::platform::Asked;
use zeroize::Zeroizing;

/// More than any password. Further characters are ignored.
const LINE: usize = 1024;

/// The question on show and the line typed so far.
pub(super) struct Asking {
    /// Counts up, so that input for an earlier one is told apart.
    number: u64,
    question: Asked,
    line: Zeroizing<String>,
}

/// Text of the server as plain lines: nothing in it moves the cursor,
/// changes colors or reorders what is around it.
fn plain(text: &str) -> String {
    let shown = |c: &char| {
        let reorders = matches!(c, '\u{61c}' | '\u{200e}'..='\u{200f}'
            | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}');
        *c == '\n' || !c.is_control() && !reorders
    };
    let text: String = text
        .replace('\t', " ")
        .chars()
        .filter(shown)
        .take(4096)
        .collect();
    text.replace('\n', "\r\n")
}

impl Display {
    /// The question that what is typed answers, or 0 without one.
    pub(super) fn question(&self) -> u64 {
        self.asking.as_ref().map_or(0, |asking| asking.number)
    }

    /// [Self::input] that was meant for `question`. If that is over by now it
    /// goes nowhere: a secret must neither show nor reach a program.
    pub fn typed(&mut self, question: u64, input: Input, source: Source) -> InputResult {
        if question != self.question() {
            return InputResult::Stale;
        }
        self.input(input, source)
    }

    /// Shows a question and takes what is typed as its answer.
    pub(super) fn ask(&mut self, question: Asked) -> moke_vt::Result<()> {
        let mut text = String::new();
        let lead = plain(&question.lead);
        for line in lead.lines().filter(|line| !line.trim().is_empty()) {
            text = text + line + "\r\n";
        }
        text = text + "(" + &plain(&question.from) + ") " + &plain(&question.prompt);
        self.questions += 1;
        self.asking = Some(Asking {
            number: self.questions,
            question,
            // Never grows, so that no copy of it is left behind.
            line: Zeroizing::new(String::with_capacity(LINE)),
        });
        self.stage = Stage::Asking;
        self.feed(text.into_bytes())
    }

    /// Edits the line as a terminal driver does until it is entered.
    pub(super) fn answer(&mut self, bytes: Vec<u8>) -> InputResult {
        let bytes = Zeroizing::new(bytes);
        // A key without a character of its own.
        if bytes.first() == Some(&0x1b) {
            return InputResult::Accepted;
        }
        let Ok(typed) = std::str::from_utf8(&bytes) else {
            return InputResult::Accepted;
        };
        let mut shown = String::new();
        for c in typed.chars() {
            let Some(asking) = &mut self.asking else {
                break;
            };
            match c {
                '\r' | '\n' | '\x03' => {
                    shown.push_str(if c == '\x03' { "^C\r\n" } else { "\r\n" });
                    let Asking { question, line, .. } = self.asking.take().unwrap();
                    self.stage = Stage::Authenticating;
                    let _ = question.answer.send((c != '\x03').then_some(line));
                }
                '\x08' | '\x7f' => {
                    if asking.line.pop().is_some() && asking.question.echo {
                        shown.push_str("\x08 \x08");
                    }
                }
                c if c.is_control() || asking.line.len() + c.len_utf8() > LINE => {}
                c => {
                    asking.line.push(c);
                    if asking.question.echo {
                        shown.push(c);
                    }
                }
            }
        }
        match self.feed(shown.into_bytes()) {
            Ok(()) => InputResult::Accepted,
            Err(_) => InputResult::Closed,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session::fake::{Fake, op, port, seed};
    use moke_ssh::{Hop, hooks::AsyncHooks, hooks::Question};
    use moke_vt::engine::VtInput;
    use tokio::time::timeout;

    type Heard = Result<Zeroizing<String>, SshError>;

    /// A terminal that is asked `questions` once it is on show, if it ever is,
    /// and connects then if there is a `link`.
    async fn asked_by(
        port: &Port,
        visible: bool,
        questions: Vec<(Hop, Question)>,
        link: Option<Arc<Fake>>,
    ) -> (Session, mpsc::UnboundedReceiver<Heard>) {
        let (heard, answers) = mpsc::unbounded_channel();
        let (ready, gate) = oneshot::channel();
        let connector: Connector = Box::new(move |opening| {
            Box::pin(async move {
                gate.await.unwrap();
                for (hop, question) in questions {
                    let answer = opening.platform.ask_user(hop, question).await;
                    let failed = answer.as_ref().err().cloned();
                    let _ = heard.send(answer);
                    if let Some(error) = failed {
                        return Err(error.into());
                    }
                }
                link.map(|link| link.live())
                    .ok_or_else(|| SshError::AuthFailed.into())
            })
        });
        let mut seed = seed();
        let host = |name: &str, port| {
            let mut host = seed.target.host.clone();
            host.endpoint.username = "u".into();
            host.endpoint.address = name.into();
            host.endpoint.port = port;
            host
        };
        let (target, jump) = (host("server", 22), host("server", 2222));
        seed.target.host = target;
        seed.target.jump = Some(jump);
        let opened = port.open_session(op(1), seed, Membership::Absent, connector);
        assert_eq!(opened.await.unwrap(), Admission::Accepted);
        let session = port.session(op(1)).await.unwrap().unwrap();
        let context = Context {
            visible,
            epoch: 1,
            ..Context::default()
        };
        let told = session.turn(move |d| d.context(context, 0));
        told.await.unwrap().unwrap();
        ready.send(()).unwrap();
        (session, answers)
    }
    fn question(lead: &str, prompt: &str, echo: bool) -> Question {
        Question {
            lead: lead.into(),
            prompt: prompt.into(),
            echo,
        }
    }
    /// Waits for `stage` and returns the number of the question then.
    async fn until(session: &Session, stage: Stage) -> u64 {
        let mut after = 0;
        let limit = Duration::from_secs(20);
        let reached = async {
            loop {
                let now = session.next(after).await.unwrap();
                if now.stage == stage {
                    return now.question;
                }
                after = now.through;
            }
        };
        timeout(limit, reached).await.expect("not reached")
    }
    async fn hears(answers: &mut mpsc::UnboundedReceiver<Heard>) -> Heard {
        let answer = timeout(Duration::from_secs(20), answers.recv()).await;
        answer.expect("no answer").unwrap()
    }
    async fn types(session: &Session, text: &str) -> InputResult {
        let bytes = Input::Bytes(text.into());
        session
            .turn(|d| d.input(bytes, Source::User))
            .await
            .unwrap()
    }
    async fn types_for(session: &Session, question: u64, text: &str) -> InputResult {
        let bytes = Input::Bytes(text.into());
        let typed = session.turn(move |d| d.typed(question, bytes, Source::User));
        typed.await.unwrap()
    }
    async fn screen(session: &Session) -> String {
        let text = session.turn(|d| d.terminal().transcript_text().unwrap());
        let text = text.await.unwrap();
        text.trim()
            .strip_prefix("connecting")
            .unwrap()
            .trim()
            .into()
    }

    #[tokio::test]
    async fn a_server_is_answered_in_the_terminal() {
        let port = port();
        let (session, mut answers) = asked_by(
            &port,
            true,
            vec![
                (Hop::Jump, question("\n", "Password: ", false)),
                (
                    Hop::Target,
                    question(
                        "Sign \x1b[2Jin\n\nSent to\u{202e} 00\t1",
                        "1. Push\r\nOption: ",
                        true,
                    ),
                ),
            ],
            None,
        )
        .await;
        until(&session, Stage::Asking).await;
        assert_eq!(screen(&session).await, "(u@server:2222) Password:");
        // Nothing typed shows, and what is not text is no part of it.
        for keys in ["sx", "\x7f", "\x1b[A", "\x01", "é\x08cret"] {
            assert_eq!(types(&session, keys).await, InputResult::Accepted);
        }
        assert_eq!(screen(&session).await, "(u@server:2222) Password:");
        // Pasted with its line end, as by a password manager.
        let paste = Input::Encode(VtInput::Paste { text: "!\n".into() }, 1);
        let pasted = session.turn(|d| d.input(paste, Source::User)).await;
        assert_eq!(pasted.unwrap(), InputResult::Accepted);
        assert_eq!(hears(&mut answers).await.unwrap().as_str(), "scret!");

        until(&session, Stage::Asking).await;
        let asked =
            "(u@server:2222) Password:\nSign [2Jin\nSent to 00 1\n(u@server) 1. Push\nOption:";
        assert_eq!(screen(&session).await, asked);
        types(&session, "23\x7f\r").await;
        assert_eq!(hears(&mut answers).await.unwrap().as_str(), "2");
        until(&session, Stage::Failed).await;
        let shown = screen(&session).await;
        assert!(shown.starts_with(&format!("{asked} 2")), "{shown}");
        assert_eq!(types(&session, "late").await, InputResult::Closed);
        session.stop();
    }

    #[tokio::test]
    async fn input_for_an_earlier_question_goes_nowhere() {
        let port = port();
        let link = Fake::new();
        let ask = vec![
            (Hop::Target, question("", "Password: ", false)),
            (Hop::Target, question("", "Code: ", true)),
        ];
        let (session, mut answers) = asked_by(&port, true, ask, Some(link.clone())).await;
        let first = until(&session, Stage::Asking).await;
        types_for(&session, first, "one\r").await;
        assert_eq!(hears(&mut answers).await.unwrap().as_str(), "one");
        let second = until(&session, Stage::Asking).await;
        // More of a hidden answer was on its way when a visible one began.
        for earlier in [first, 0] {
            let late = types_for(&session, earlier, "secret\r").await;
            assert_eq!(late, InputResult::Stale);
        }
        let shown = "(u@server) Password:\n(u@server) Code:";
        assert_eq!(screen(&session).await, shown);
        types_for(&session, second, "2\r").await;
        assert_eq!(hears(&mut answers).await.unwrap().as_str(), "2");
        // The same once a shell reads what is typed.
        assert_eq!(until(&session, Stage::Ready).await, 0);
        let late = types_for(&session, second, "secret\r").await;
        assert_eq!(late, InputResult::Stale);
        assert_eq!(types_for(&session, 0, "ls").await, InputResult::Accepted);
        // The size goes first.
        let written = timeout(Duration::from_secs(20), link.wait_writes(2)).await;
        let typed = Write::Data(b"ls".to_vec(), Source::User);
        assert_eq!(written.unwrap()[1..], [typed]);
        assert_eq!(screen(&session).await, format!("{shown} 2"));
        session.stop();
    }

    #[tokio::test]
    async fn input_waits_for_a_question_and_control_c_ends_it() {
        let port = port();
        let ask = vec![(Hop::Target, question("", "Code: ", true))];
        let (session, mut answers) = asked_by(&port, true, ask, None).await;
        until(&session, Stage::Asking).await;
        // Only what is typed answers it.
        let scroll = Input::Bytes(b"9".to_vec());
        let refused = session.turn(|d| d.input(scroll, Source::Scroll(0, 0)));
        assert_eq!(refused.await.unwrap(), InputResult::NotReady);
        types(&session, "12\x03\r").await;
        assert_eq!(hears(&mut answers).await.err(), Some(SshError::Cancelled));
        until(&session, Stage::Failed).await;
        assert!(
            screen(&session)
                .await
                .starts_with("(u@server) Code: 12^C\n")
        );
        session.stop();
    }

    #[tokio::test]
    async fn a_terminal_nobody_sees_is_not_asked() {
        let port = port();
        let ask = vec![(Hop::Target, question("", "Code: ", true))];
        let (session, mut answers) = asked_by(&port, false, ask, None).await;
        assert_eq!(hears(&mut answers).await.err(), Some(SshError::AuthInput));
        until(&session, Stage::Failed).await;
        assert!(!screen(&session).await.contains("Code"));
        session.stop();
    }
}
