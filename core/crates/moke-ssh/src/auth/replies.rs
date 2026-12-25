// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What is sent to servers that ask in every order, next to what was sent
//! before there was a limit to it and a user to ask.

use super::*;
use crate::hooks::{Expecting, GatewayLease, Hook};
use crate::runtime::{block_on, executor};
use crate::{ConnectOptions, DialTicket, HostKeyInfo, HostKeyVerdict, HostKeys};
use crate::{SshConnect, Target};
use russh::keys::{HashAlg, PublicKeyOrCertificate};
use russh::{SshId, client, server};
use ssh_key::private::Ed25519Keypair;
use std::borrow::Cow;
use std::sync::Mutex;
use std::sync::atomic::{AtomicUsize, Ordering};

const SAVED: &str = "saved secret";
/// Prompts the saved password answers.
const LOGIN: [&str; 5] = [
    "Password: ",
    "password:",
    "u@host's password: ",
    "Enter login password for u:\t",
    "Welcome\nPassword:",
];
/// Prompts for the user, who only presses Enter here.
const OTHER: [&str; 7] = [
    "Verification code: ",
    "PIN:",
    "",
    "Press Enter to continue",
    "PASSWORD: ",
    "Password:  ",
    "Password",
];

/// The time for signing in. A server or a user that takes long moves it on, and
/// nobody waits for that.
pub(super) mod clock {
    use super::{Arc, Duration, Mutex, SshError};
    use tokio::time;

    tokio::task_local!(pub static AHEAD: Arc<Mutex<Duration>>);
    fn ahead() -> Duration {
        let ahead = AHEAD.try_with(|ahead| *ahead.lock().unwrap());
        ahead.unwrap_or_default()
    }

    pub struct Instant(time::Instant, Duration);
    impl Instant {
        pub fn now() -> Self {
            Self(time::Instant::now(), ahead())
        }
        pub fn elapsed(&self) -> Duration {
            self.0.elapsed() + (ahead() - self.1)
        }
    }
    pub async fn timeout<T>(limit: Duration, work: impl Future<Output = T>) -> Result<T, SshError> {
        let start = Instant::now();
        let done = time::timeout(limit, work).await?;
        if start.elapsed() < limit {
            return Ok(done);
        }
        let kind = super::IoKind::Timeout;
        Err(SshError::Io { kind })
    }
}

/// The sign-in without either, kept as it was.
mod before {
    use super::{AuthResult, Challenge, Handle, Handler, MethodKind, SshError};

    pub async fn authenticate_password<H: Handler>(
        handle: &mut Handle<H>,
        user: &str,
        password: String,
    ) -> Result<(), SshError> {
        match handle
            .authenticate_password(user, password.as_str())
            .await?
        {
            AuthResult::Success => return Ok(()),
            AuthResult::Failure {
                remaining_methods, ..
            } if remaining_methods.contains(&MethodKind::KeyboardInteractive) => {}
            AuthResult::Failure { .. } => return Err(SshError::AuthFailed),
        }
        let mut request = handle
            .authenticate_keyboard_interactive_start(user, None)
            .await?;
        loop {
            match request {
                Challenge::Success => return Ok(()),
                Challenge::Failure { .. } => return Err(SshError::AuthFailed),
                Challenge::InfoRequest { prompts, .. } => {
                    let answers = prompts
                        .into_iter()
                        .map(|p| {
                            if password_prompt(&p.prompt, p.echo) {
                                password.clone()
                            } else {
                                String::new()
                            }
                        })
                        .collect();
                    request = handle
                        .authenticate_keyboard_interactive_respond(answers)
                        .await?;
                }
            }
        }
    }

    fn password_prompt(prompt: &str, echo: bool) -> bool {
        if echo {
            return false;
        }
        let prompt = prompt
            .strip_suffix([' ', '\t', '\n', '\r', '\x0b', '\x0c'])
            .unwrap_or(prompt);
        let Some(stem) = prompt.strip_suffix(':') else {
            return false;
        };
        stem.ends_with("Password")
            || stem.ends_with("password")
            || stem.contains("Password for ")
            || stem.contains("password for ")
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Verdict {
    Accept,
    Refuse {
        password: bool,
        interactive: bool,
        partial: bool,
    },
    /// Refused without a method to go on with, which ends the connection.
    End,
    /// The connection is lost instead.
    Lost,
}
const REFUSED: Verdict = Verdict::Refuse {
    password: true,
    interactive: true,
    partial: false,
};
/// The `password` method is not among those the server takes.
const NOT_TAKEN: Verdict = Verdict::Refuse {
    password: false,
    interactive: true,
    partial: false,
};
/// The server took it and wants more.
const ACCEPTED_FIRST: Verdict = Verdict::Refuse {
    password: false,
    interactive: true,
    partial: true,
};

/// The server took the answers and wants the password as well.
const PASSWORD_NEXT: Verdict = Verdict::Refuse {
    password: true,
    interactive: false,
    partial: true,
};

impl Verdict {
    fn auth(self) -> server::Auth {
        let (password, interactive, partial) = match self {
            Self::Accept => return server::Auth::Accept,
            Self::End | Self::Lost => {
                return server::Auth::Reject {
                    proceed_with_methods: Some(MethodSet::empty()),
                    partial_success: false,
                };
            }
            Self::Refuse {
                password,
                interactive,
                partial,
            } => (password, interactive, partial),
        };
        let mut methods = vec![MethodKind::PublicKey];
        methods.extend(password.then_some(MethodKind::Password));
        methods.extend(interactive.then_some(MethodKind::KeyboardInteractive));
        server::Auth::Reject {
            proceed_with_methods: Some(MethodSet::from(methods.as_slice())),
            partial_success: partial,
        }
    }
}

#[derive(Clone, Copy, Debug)]
struct Prompt {
    text: &'static str,
    echo: bool,
    want: &'static str,
}
const fn hidden(text: &'static str, want: &'static str) -> Prompt {
    Prompt {
        text,
        echo: false,
        want,
    }
}

/// One server, and what makes it let the user in.
#[derive(Clone, Debug)]
struct Script {
    /// How it names its software.
    name: &'static str,
    /// The answer to a question for the methods.
    none: Verdict,
    key: Verdict,
    password: Verdict,
    rounds: Vec<Vec<Prompt>>,
    /// What it says besides, for the first of the rounds.
    told: &'static [&'static str],
    /// How often a round is asked once more after a wrong answer.
    again: usize,
    end: Verdict,
    /// How long it takes over the step that lets the user in.
    slow: Duration,
}

#[derive(Clone, Debug, PartialEq)]
enum Sent {
    None(String),
    Key(String),
    Password(String, String),
    Start(String, String),
    Answers(Vec<Vec<u8>>),
}

struct Server {
    script: Script,
    sent: Arc<Mutex<Vec<Sent>>>,
    round: usize,
    wrong: usize,
    ahead: Arc<Mutex<Duration>>,
}
impl Server {
    fn note(&self, sent: Sent) {
        self.sent.lock().unwrap().push(sent);
    }
    fn ask(&self) -> server::Auth {
        let Some(round) = self.script.rounds.get(self.round) else {
            return self.script.end.auth();
        };
        let prompts = round.iter().map(|p| (Cow::Borrowed(p.text), p.echo));
        server::Auth::Partial {
            name: "Sign in".into(),
            instructions: self.script.told.get(self.round).map_or("Two steps", |t| t).into(),
            prompts: Cow::Owned(prompts.collect()),
        }
    }
}
impl server::Handler for Server {
    type Error = russh::Error;
    async fn auth_none(&mut self, user: &str) -> Result<server::Auth, Self::Error> {
        self.note(Sent::None(user.into()));
        Ok(self.script.none.auth())
    }
    async fn auth_publickey(
        &mut self,
        user: &str,
        _: server::VerifiedPublicKey<'_>,
    ) -> Result<server::Auth, Self::Error> {
        self.note(Sent::Key(user.into()));
        Ok(self.script.key.auth())
    }
    async fn auth_password(
        &mut self,
        user: &str,
        password: &str,
    ) -> Result<server::Auth, Self::Error> {
        self.note(Sent::Password(user.into(), password.into()));
        let verdict = if self.round > 0 && self.script.end == PASSWORD_NEXT {
            Verdict::Accept
        } else {
            self.script.password
        };
        if verdict == Verdict::Accept {
            *self.ahead.lock().unwrap() += self.script.slow;
        }
        Ok(verdict.auth())
    }
    async fn auth_keyboard_interactive<'a>(
        &'a mut self,
        user: &str,
        submethods: &str,
        response: Option<server::Response<'a>>,
    ) -> Result<server::Auth, Self::Error> {
        let Some(response) = response else {
            self.note(Sent::Start(user.into(), submethods.into()));
            (self.round, self.wrong) = (0, 0);
            return Ok(self.ask());
        };
        let answers: Vec<_> = response.map(|answer| answer.to_vec()).collect();
        self.note(Sent::Answers(answers.clone()));
        if self.round + 1 == self.script.rounds.len() && self.script.end != PASSWORD_NEXT {
            *self.ahead.lock().unwrap() += self.script.slow;
        }
        let want = self.script.rounds[self.round].iter().map(|p| p.want);
        if want
            .map(str::as_bytes)
            .eq(answers.iter().map(Vec::as_slice))
        {
            self.round += 1;
            if self.script.end == Verdict::Lost {
                return Err(russh::Error::Disconnect);
            }
            return Ok(self.ask());
        }
        self.wrong += 1;
        Ok(if self.wrong > self.script.again {
            REFUSED.auth()
        } else {
            self.ask()
        })
    }
}

struct Trust;
impl client::Handler for Trust {
    type Error = russh::Error;
    async fn check_server_key(&mut self, _: &PublicKeyOrCertificate) -> Result<bool, Self::Error> {
        Ok(true)
    }
}

/// Enters `answers` one after another, and presses Enter from then on.
/// Without any there is nobody to ask.
#[derive(Default)]
pub(super) struct User {
    answers: Option<&'static [&'static str]>,
    /// Signs in with a key, not with the password.
    key: bool,
    /// The connection has a terminal.
    terminal: bool,
    /// How long each answer takes.
    slow: Duration,
    next: AtomicUsize,
    asked: Mutex<Vec<(String, String, bool)>>,
}
pub(super) fn user(answers: Option<&'static [&'static str]>) -> User {
    User {
        answers,
        ..User::default()
    }
}
impl AsyncHooks for User {
    fn before_dial(&self, _: Hop) -> Hook<()> {
        unreachable!()
    }
    fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
        unreachable!()
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        unreachable!()
    }
    fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
        Box::pin(async { Ok(HostKeyVerdict::Trust) })
    }
    fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        let pem = include_str!("../../tests/fixtures/keys/corpus/ossh-ed25519-plain");
        let credential = if self.key {
            Credential::Key {
                pem: pem.into(),
                passphrase: None,
            }
        } else {
            Credential::Password(SAVED.into())
        };
        Box::pin(async { Ok(credential) })
    }
    fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
        unreachable!()
    }
    fn asks(&self) -> bool {
        self.terminal
    }
    fn ask_user(&self, hop: Hop, question: Question) -> Hook<Zeroizing<String>> {
        assert_eq!(hop, Hop::Target);
        let Some(answers) = self.answers else {
            return Box::pin(async { Err(SshError::AuthInput) });
        };
        let Question { lead, prompt, echo } = question;
        self.asked.lock().unwrap().push((lead, prompt, echo));
        let next = self.next.fetch_add(1, Ordering::Relaxed);
        let answer = answers.get(next).copied().unwrap_or_default().to_owned();
        clock::AHEAD.with(|ahead| *ahead.lock().unwrap() += self.slow);
        Box::pin(async { Ok(Zeroizing::new(answer)) })
    }
}

type Outcome = (Result<(), SshError>, Vec<Sent>);

/// Signs in with the password as before without a `user`, and else as now.
async fn play(script: Script, user: Option<&Arc<User>>) -> Outcome {
    let (a, b) = tokio::io::duplex(64 * 1024);
    let key = PrivateKey::from(Ed25519Keypair::from_seed(&[1; 32]));
    // As for a terminal that belongs to one server.
    let keys = HostKeys {
        target: key.public_key().fingerprint(HashAlg::Sha256).to_string(),
        jump: None,
    };
    let config = server::Config {
        server_id: SshId::Standard(script.name.into()),
        keys: vec![key],
        auth_rejection_time: Duration::ZERO,
        max_auth_attempts: 0,
        ..Default::default()
    };
    let sent = Arc::new(Mutex::new(Vec::new()));
    let ahead = Arc::new(Mutex::default());
    let peer = Server {
        script,
        sent: sent.clone(),
        round: 0,
        wrong: 0,
        ahead: ahead.clone(),
    };
    let server = async {
        let server = server::run_stream(Arc::new(config), b, peer).await;
        let _ = server.unwrap().await;
    };
    let sign_in = async {
        let Some(user) = user else {
            let config = Arc::new(client::Config::default());
            let mut client = client::connect_stream(config, a, Trust).await.unwrap();
            return before::authenticate_password(&mut client, "u", SAVED.into()).await;
        };
        let target = Target {
            host: String::new(),
            port: 22,
            user: "u".into(),
        };
        let hooks = Expecting::over(Some(keys), user.clone());
        let connect =
            SshConnect::with_provider(target.clone(), None, ConnectOptions::default(), hooks);
        let stop = Stop::new();
        let mut auth = Authentication::new(executor(), stop.clone(), Stop::new());
        let login = connect.login(a, &target, Hop::Target, &stop, &mut auth);
        login.await.map(drop)
    };
    let both = async { tokio::join!(clock::AHEAD.scope(ahead, sign_in), server) };
    let ample = Duration::from_secs(20);
    let (result, ()) = timeout(ample, both).await.expect("sign-in did not end");
    let sent = std::mem::take(&mut *sent.lock().unwrap());
    (result, sent)
}

/// How many rounds the saved password answered, and how many got any answer.
fn answered(sent: &[Sent]) -> (usize, usize) {
    let rounds = sent.iter().filter_map(|sent| match sent {
        Sent::Answers(answers) if !answers.is_empty() => Some(answers),
        _ => None,
    });
    let saved = |answers: &&Vec<Vec<u8>>| answers.iter().any(|a| a == SAVED.as_bytes());
    (rounds.clone().filter(saved).count(), rounds.count())
}

/// SplitMix64. The same servers are played every time.
struct Random(u64);
impl Random {
    fn below(&mut self, n: usize) -> usize {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        ((z ^ (z >> 31)) % n as u64) as usize
    }
    fn of<T: Copy>(&mut self, all: &[T]) -> T {
        all[self.below(all.len())]
    }
    fn prompt(&mut self) -> Prompt {
        let mut prompt = match self.below(3) {
            0 => hidden(self.of(&OTHER), ""),
            _ => hidden(self.of(&LOGIN), SAVED),
        };
        if self.below(12) == 0 {
            (prompt.echo, prompt.want) = (true, "");
        }
        if self.below(12) == 0 {
            prompt.want = "something else";
        }
        prompt
    }
    fn script(&mut self) -> Script {
        let password = match self.below(10) {
            0 => Verdict::Accept,
            1 => Verdict::Refuse {
                password: true,
                interactive: false,
                partial: false,
            },
            2 | 3 => REFUSED,
            4 => Verdict::Refuse {
                password: true,
                interactive: true,
                partial: true,
            },
            5 | 6 => ACCEPTED_FIRST,
            _ => NOT_TAKEN,
        };
        let rounds = (0..self.below(6)).map(|_| match self.below(10) {
            0..3 => Vec::new(),
            3 => vec![self.prompt(), self.prompt()],
            _ => vec![self.prompt()],
        });
        Script {
            name: OPENSSH,
            none: REFUSED,
            key: REFUSED,
            password,
            rounds: rounds.collect(),
            told: &[],
            again: self.of(&[0, 0, 1, 3, 40]),
            end: self.of(&[Verdict::Accept, Verdict::Accept, Verdict::Accept, REFUSED]),
            slow: Duration::ZERO,
        }
    }
}

#[test]
fn a_server_that_asks_within_the_limits_gets_what_it_always_got() {
    block_on(async {
        let mut random = Random(20);
        let (mut admitted, mut refused, mut cut) = (0, 0, 0);
        for number in 0..400 {
            let script = random.script();
            let enter = Arc::new(user(Some(&[])));
            let ((old, was), (new, sent)) = tokio::join!(
                play(script.clone(), None),
                play(script.clone(), Some(&enter)),
            );
            let case = format!("{number}: {script:?}\nwas {old:?} {was:?}\nnow {new:?} {sent:?}");
            let (password_rounds, question_rounds) = answered(&was);
            if password_rounds <= PASSWORD_ROUNDS && question_rounds <= QUESTION_ROUNDS {
                assert_eq!((&old, &was), (&new, &sent), "{case}");
                match old {
                    Ok(()) => admitted += usize::from(was.len() > 1),
                    Err(_) => refused += 1,
                }
                continue;
            }
            // The same up to the limit, and then nothing.
            assert_eq!(new, Err(SshError::AuthFailed), "{case}");
            assert!(was.starts_with(&sent) && sent.len() < was.len(), "{case}");
            let (now_password, now_questions) = answered(&sent);
            assert!(
                now_password <= PASSWORD_ROUNDS && now_questions <= QUESTION_ROUNDS,
                "{case}"
            );
            let (next_password, next_questions) = answered(&was[..=sent.len()]);
            assert!(
                next_password > PASSWORD_ROUNDS || next_questions > QUESTION_ROUNDS,
                "{case}"
            );
            cut += 1;
        }
        // The servers above are worth comparing.
        assert!(
            admitted >= 60 && refused >= 60 && cut >= 20,
            "{admitted} {refused} {cut}"
        );
    });
}

const OPENSSH: &str = "SSH-2.0-OpenSSH_9.2p1";
const ASK: Prompt = hidden("Password: ", SAVED);

fn script(rounds: Vec<Vec<Prompt>>) -> Script {
    Script {
        name: OPENSSH,
        none: REFUSED,
        key: ACCEPTED_FIRST,
        password: NOT_TAKEN,
        rounds,
        told: &[],
        again: 0,
        end: Verdict::Accept,
        slow: Duration::ZERO,
    }
}

fn check(rounds: Vec<Vec<Prompt>>, again: usize) -> (Result<(), SshError>, usize, usize) {
    let script = Script {
        again,
        ..script(rounds)
    };
    let enter = Arc::new(user(Some(&[])));
    let (result, sent) = block_on(play(script, Some(&enter)));
    let (password_rounds, question_rounds) = answered(&sent);
    (result, password_rounds, question_rounds)
}

#[test]
fn a_server_that_never_stops_asking_gets_a_few_answers() {
    let ends = |prompt| check(vec![vec![prompt]], usize::MAX);
    let failed = Err(SshError::AuthFailed);
    assert_eq!(ends(hidden("Password: ", "right")), (failed.clone(), 2, 2));
    assert_eq!(ends(hidden("Code: ", "right")), (failed, 0, 32));
}

#[test]
fn servers_that_let_the_user_in_are_not_cut_short() {
    // The same password twice in one conversation, or twice in one round.
    assert_eq!(check(vec![vec![ASK], vec![ASK]], 0), (Ok(()), 2, 2));
    assert_eq!(check(vec![vec![ASK, ASK]], 0), (Ok(()), 1, 1));
    // Many rounds without a question, as while waiting for an approval.
    let mut rounds = vec![Vec::new(); 500];
    rounds.push(vec![ASK]);
    assert_eq!(check(rounds, 0), (Ok(()), 1, 1));
}

const CODE: Prompt = hidden("Code: ", "246810");

fn sent_answers(answers: &[&str]) -> Sent {
    Sent::Answers(answers.iter().map(|a| a.as_bytes().to_vec()).collect())
}
fn asked(user: &User) -> Vec<(String, String, bool)> {
    std::mem::take(&mut user.asked.lock().unwrap())
}

#[test]
fn the_user_answers_what_is_not_saved() {
    let lead = || "Sign in\nTwo steps".to_owned();
    let password = Sent::Password("u".into(), SAVED.into());
    let start = Sent::Start("u".into(), String::new());
    let shown = Prompt {
        text: "Token: ",
        echo: true,
        want: "7",
    };
    // One question at a time, and what the server says goes before the first.
    let rounds = vec![vec![ASK], vec![shown, ASK, CODE]];
    let person = Arc::new(user(Some(&["7", "246810"])));
    let (result, sent) = block_on(play(script(rounds.clone()), Some(&person)));
    assert_eq!(result, Ok(()));
    let answers = [
        sent_answers(&[SAVED]),
        sent_answers(&["7", SAVED, "246810"]),
    ];
    assert_eq!(sent[..2], [password.clone(), start.clone()]);
    assert_eq!(sent[2..], answers);
    assert_eq!(
        asked(&person),
        [
            (lead(), "Token: ".into(), true),
            (String::new(), "Code: ".into(), false)
        ]
    );
    // Wrong, it ends as with a wrong password.
    let wrong = Arc::new(user(Some(&["8"])));
    let (result, _) = block_on(play(script(rounds.clone()), Some(&wrong)));
    assert_eq!(result, Err(SshError::AuthFailed));
    // Nobody is there, and nothing is made up.
    let nobody = Arc::new(user(None));
    let (result, sent) = block_on(play(script(rounds), Some(&nobody)));
    assert_eq!(result, Err(SshError::AuthInput));
    assert_eq!(sent, [password, start, sent_answers(&[SAVED])]);
}

/// It had been sent for each of these before.
#[test]
fn another_secret_than_the_password_is_asked_for() {
    const OTHERS: [&str; 5] = [
        "One-time password: ",
        "Enter one-time password for u:",
        "Current password:",
        "New password: ",
        "Retype new password: ",
    ];
    // The password first, as with every host that wants two steps.
    let mut rounds = vec![vec![ASK]];
    rounds.extend(OTHERS.map(|text| vec![hidden(text, "typed")]));
    let person = Arc::new(user(Some(&["typed"; OTHERS.len()])));
    let (result, sent) = block_on(play(script(rounds.clone()), Some(&person)));
    assert_eq!(result, Ok(()));
    assert_eq!(answered(&sent), (1, 1 + OTHERS.len()));
    let texts: Vec<_> = asked(&person).into_iter().map(|(_, text, _)| text).collect();
    assert_eq!(texts, OTHERS);
    // A connection without a user stops there instead.
    let nobody = Arc::new(user(None));
    let (result, sent) = block_on(play(script(rounds), Some(&nobody)));
    assert_eq!(result, Err(SshError::AuthInput));
    assert_eq!(answered(&sent), (1, 1));
}

/// The question alone looks like the one for the password. What the server says
/// with it tells them apart.
#[test]
fn a_code_asked_for_as_a_password_is_for_the_user() {
    const TOLD: [&[&str]; 2] = [
        &["Only for those who work here.", "Enter the one-time password."],
        &["The code of conduct applies.", "Enter your authenticator code."],
    ];
    for told in TOLD {
        for text in ["Password: ", "Enter the password for u:"] {
            let script = Script {
                told,
                ..script(vec![vec![ASK], vec![hidden(text, "246810")]])
            };
            let person = Arc::new(user(Some(&["246810"])));
            let (result, sent) = block_on(play(script.clone(), Some(&person)));
            assert_eq!(result, Ok(()), "{told:?} {text:?}");
            assert_eq!(answered(&sent), (1, 2));
            let lead = format!("Sign in\n{}", told[1]);
            assert_eq!(asked(&person), [(lead, text.into(), false)]);
            // A connection without a user stops there instead.
            let nobody = Arc::new(user(None));
            let (result, sent) = block_on(play(script, Some(&nobody)));
            assert_eq!(result, Err(SshError::AuthInput));
            assert_eq!(answered(&sent), (1, 1));
        }
    }
}

/// Signs in from a terminal whose user enters `answers`. Returns what the
/// user was asked, too.
fn from_terminal(
    script: Script,
    answers: &'static [&'static str],
) -> (Result<(), SshError>, Vec<Sent>, Vec<String>) {
    let person = Arc::new(User {
        terminal: true,
        ..user(Some(answers))
    });
    let (result, sent) = block_on(play(script, Some(&person)));
    let prompts = asked(&person).into_iter().map(|(_, prompt, _)| prompt);
    (result, sent, prompts.collect())
}

#[test]
fn from_a_terminal_the_server_says_first_what_it_takes() {
    let none = || Sent::None("u".into());
    let start = || Sent::Start("u".into(), String::new());
    let password = || Sent::Password("u".into(), SAVED.into());
    let saved = || sent_answers(&[SAVED]);
    // Both methods are listed, and a code follows the password.
    let code = Script {
        password: REFUSED,
        ..script(vec![vec![ASK], vec![CODE]])
    };
    let sent = vec![none(), start(), saved(), sent_answers(&["246810"])];
    assert_eq!(
        from_terminal(code.clone(), &["246810"]),
        (Ok(()), sent, vec!["Code: ".into()])
    );
    // After a wrong one the password is not tried by itself.
    let sent = vec![none(), start(), saved(), sent_answers(&["1"])];
    assert_eq!(
        from_terminal(code, &["1"]),
        (Err(SshError::AuthFailed), sent, vec!["Code: ".into()])
    );
    // Both, and the password is all it takes.
    let both = Script {
        password: Verdict::Accept,
        ..script(vec![vec![ASK]])
    };
    let sent = vec![none(), start(), saved()];
    assert_eq!(from_terminal(both, &[]), (Ok(()), sent, vec![]));
    // Only the method for passwords.
    let only = Script {
        none: Verdict::Refuse {
            password: true,
            interactive: false,
            partial: false,
        },
        password: Verdict::Accept,
        ..script(Vec::new())
    };
    let sent = vec![none(), password()];
    assert_eq!(from_terminal(only, &[]), (Ok(()), sent, vec![]));
    // A conversation that is listed but leads nowhere.
    let useless = Script {
        password: Verdict::Accept,
        end: REFUSED,
        ..script(Vec::new())
    };
    let sent = vec![none(), start(), password()];
    assert_eq!(from_terminal(useless, &[]), (Ok(()), sent, vec![]));
    // Nothing is needed, and nothing is given away.
    let open = Script {
        none: Verdict::Accept,
        ..script(Vec::new())
    };
    assert_eq!(from_terminal(open, &[]), (Ok(()), vec![none()], vec![]));
}

#[test]
fn only_openssh_has_to_say_first_what_it_takes() {
    // This one would end the connection.
    let other = Script {
        name: "SSH-2.0-other",
        none: Verdict::End,
        password: Verdict::Accept,
        ..script(Vec::new())
    };
    let password = || Sent::Password("u".into(), SAVED.into());
    let sent = vec![password()];
    assert_eq!(from_terminal(other.clone(), &[]), (Ok(()), sent, vec![]));
    // It gets what it always got, and the user is asked for the rest.
    let code = Script {
        password: REFUSED,
        rounds: vec![vec![ASK], vec![CODE]],
        ..other
    };
    let start = Sent::Start("u".into(), String::new());
    let answers = [sent_answers(&[SAVED]), sent_answers(&["246810"])];
    let sent = [vec![password(), start], answers.to_vec()].concat();
    assert_eq!(
        from_terminal(code, &["246810"]),
        (Ok(()), sent, vec!["Code: ".into()])
    );
}

#[test]
fn a_key_may_be_the_first_step() {
    let with_key = |answers| {
        Arc::new(User {
            key: true,
            ..user(answers)
        })
    };
    let key = || Sent::Key("u".into());
    let start = || Sent::Start("u".into(), String::new());
    let person = with_key(Some(&["246810", SAVED]));
    // There is no saved password to answer with.
    let both = script(vec![vec![CODE], vec![ASK]]);
    let (result, sent) = block_on(play(both, Some(&person)));
    assert_eq!(result, Ok(()));
    let answers = [sent_answers(&["246810"]), sent_answers(&[SAVED])];
    assert_eq!(sent, [vec![key(), start()], answers.to_vec()].concat());

    // The password of the account, with the method for it.
    let only = Script {
        key: Verdict::Refuse {
            password: true,
            interactive: false,
            partial: true,
        },
        password: Verdict::Accept,
        slow: Duration::from_secs(45),
        ..script(Vec::new())
    };
    let person = with_key(Some(&["typed"]));
    let (result, sent) = block_on(play(only.clone(), Some(&person)));
    assert_eq!(result, Ok(()));
    assert_eq!(sent, [key(), Sent::Password("u".into(), "typed".into())]);
    assert_eq!(
        asked(&person),
        [(String::new(), "Password: ".into(), false)]
    );
    let nobody = with_key(None);
    let (result, sent) = block_on(play(only, Some(&nobody)));
    assert_eq!((result, sent), (Err(SshError::AuthInput), vec![key()]));

    // A key that is not accepted is not followed by anything.
    for refused in [REFUSED, NOT_TAKEN] {
        let script = Script {
            key: refused,
            ..script(vec![vec![CODE]])
        };
        let person = with_key(Some(&["246810"]));
        let (result, sent) = block_on(play(script, Some(&person)));
        assert_eq!((result, sent), (Err(SshError::AuthFailed), vec![key()]));
    }
}

#[test]
fn the_password_may_be_the_step_after_a_conversation() {
    let both = Script {
        end: PASSWORD_NEXT,
        ..script(vec![vec![CODE]])
    };
    let none = Sent::None("u".into());
    let start = || Sent::Start("u".into(), String::new());
    let code = || sent_answers(&["246810"]);
    let password = |text: &str| Sent::Password("u".into(), text.into());
    let sent = vec![none, start(), code(), password(SAVED)];
    assert_eq!(
        from_terminal(both.clone(), &["246810"]),
        (Ok(()), sent, vec!["Code: ".into()])
    );
    // It is not saved with a key.
    let person = Arc::new(User {
        key: true,
        ..user(Some(&["246810", "typed"]))
    });
    let (result, sent) = block_on(play(both, Some(&person)));
    assert_eq!(result, Ok(()));
    let key = Sent::Key("u".into());
    assert_eq!(sent, [key, start(), code(), password("typed")]);
}

#[test]
fn answers_are_passed_on_without_a_copy() {
    let answers = ["one", "two"].map(|a| Zeroizing::new(a.to_owned()));
    let at: Vec<_> = answers.iter().map(|a| a.as_ptr()).collect();
    let passed = hand_over(answers.into());
    assert_eq!(passed, ["one", "two"]);
    assert_eq!(passed.iter().map(|a| a.as_ptr()).collect::<Vec<_>>(), at);
}

#[test]
fn an_answered_server_has_time_for_an_approval_elsewhere() {
    let seconds = Duration::from_secs;
    let sign_in = |round: &[Prompt], terminal, user_takes, server_takes| {
        let script = Script {
            slow: seconds(server_takes),
            ..script(vec![round.to_vec()])
        };
        let person = Arc::new(User {
            terminal,
            slow: seconds(user_takes),
            ..user(terminal.then_some(&["246810"]))
        });
        block_on(play(script, Some(&person))).0
    };
    let kind = IoKind::Timeout;
    let late = Err(SshError::Io { kind });
    // The saved password is an answer, too.
    assert_eq!(sign_in(&[ASK], true, 0, 45), Ok(()));
    assert_eq!(sign_in(&[ASK], true, 0, 121), late);
    // The user may take longer than that.
    assert_eq!(sign_in(&[CODE], true, 200, 45), Ok(()));
    // Without an answer it is only a slow network, which may be tried again.
    assert_eq!(sign_in(&[], true, 0, 45), late);
    assert_eq!(sign_in(&[], false, 0, 45), late);
    // With one, but without a terminal, each attempt would ask for another
    // approval.
    assert_eq!(sign_in(&[ASK], false, 0, 29), Ok(()));
    assert_eq!(sign_in(&[ASK], false, 0, 45), Err(SshError::AuthInput));
    // The same if the password comes after the answers.
    let password_next = |server_takes| {
        let script = Script {
            slow: seconds(server_takes),
            end: PASSWORD_NEXT,
            ..script(vec![vec![ASK]])
        };
        block_on(play(script, Some(&Arc::new(user(None)))))
    };
    let password = || Sent::Password("u".into(), SAVED.into());
    let start = Sent::Start("u".into(), String::new());
    let sent = vec![password(), start, sent_answers(&[SAVED]), password()];
    assert_eq!(password_next(29), (Ok(()), sent.clone()));
    assert_eq!(password_next(45), (Err(SshError::AuthInput), sent));
    // A lost connection is still only that.
    let lost = Script {
        end: Verdict::Lost,
        ..script(vec![vec![ASK]])
    };
    let kind = IoKind::Reset;
    let (result, _) = block_on(play(lost, Some(&Arc::new(user(None)))));
    assert_eq!(result, Err(SshError::Io { kind }));
}
