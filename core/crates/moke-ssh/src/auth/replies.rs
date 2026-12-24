// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What is sent to servers that ask in every order, next to what was sent
//! before there was a limit to it.

use super::*;
use crate::runtime::block_on;
use russh::{MethodSet, client, keys::PublicKeyOrCertificate, server};
use ssh_key::private::Ed25519Keypair;
use std::borrow::Cow;
use std::sync::Mutex;

const SAVED: &str = "saved secret";
/// Prompts the saved password answers.
const LOGIN: [&str; 7] = [
    "Password: ",
    "password:",
    "u@host's password: ",
    "Enter login password for u:\t",
    "Welcome\nPassword:",
    "New password: ",
    "Enter one-time password for u:",
];
/// Prompts that get an empty answer.
const OTHER: [&str; 7] = [
    "Verification code: ",
    "PIN:",
    "",
    "Press Enter to continue",
    "PASSWORD: ",
    "Password:  ",
    "Password",
];

/// The sign-in without a limit, kept as it was.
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
const ACCEPTED_FIRST: Verdict = Verdict::Refuse {
    password: false,
    interactive: true,
    partial: true,
};

impl Verdict {
    fn auth(self) -> server::Auth {
        let Self::Refuse {
            password,
            interactive,
            partial,
        } = self
        else {
            return server::Auth::Accept;
        };
        // Never empty: the connection would end.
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
    password: Verdict,
    rounds: Vec<Vec<Prompt>>,
    /// How often a round is asked once more after a wrong answer.
    again: usize,
    end: Verdict,
}

#[derive(Clone, Debug, PartialEq)]
enum Sent {
    Password(String, String),
    Start(String, String),
    Answers(Vec<Vec<u8>>),
}

struct Server {
    script: Script,
    sent: Arc<Mutex<Vec<Sent>>>,
    round: usize,
    wrong: usize,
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
            name: "".into(),
            instructions: "".into(),
            prompts: Cow::Owned(prompts.collect()),
        }
    }
}
impl server::Handler for Server {
    type Error = russh::Error;
    async fn auth_password(
        &mut self,
        user: &str,
        password: &str,
    ) -> Result<server::Auth, Self::Error> {
        self.note(Sent::Password(user.into(), password.into()));
        Ok(self.script.password.auth())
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
        let want = self.script.rounds[self.round].iter().map(|p| p.want);
        if want
            .map(str::as_bytes)
            .eq(answers.iter().map(Vec::as_slice))
        {
            self.round += 1;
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

type Outcome = (Result<(), SshError>, Vec<Sent>);

async fn play(script: Script, held_back: bool) -> Outcome {
    let (a, b) = tokio::io::duplex(64 * 1024);
    let config = server::Config {
        keys: vec![Ed25519Keypair::from_seed(&[1; 32]).into()],
        auth_rejection_time: Duration::ZERO,
        max_auth_attempts: 0,
        ..Default::default()
    };
    let sent = Arc::new(Mutex::new(Vec::new()));
    let peer = Server {
        script,
        sent: sent.clone(),
        round: 0,
        wrong: 0,
    };
    let (client, server) = tokio::join!(
        client::connect_stream(Arc::new(client::Config::default()), a, Trust),
        server::run_stream(Arc::new(config), b, peer),
    );
    let (mut client, server) = (client.unwrap(), server.unwrap());
    let attempt = async {
        if held_back {
            authenticate_password(&mut client, "u", SAVED.into()).await
        } else {
            before::authenticate_password(&mut client, "u", SAVED.into()).await
        }
    };
    let limit = Duration::from_secs(20);
    let result = timeout(limit, attempt).await.expect("sign-in did not end");
    drop(client);
    let _ = timeout(limit, server).await.expect("server did not end");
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
            password,
            rounds: rounds.collect(),
            again: self.of(&[0, 0, 1, 3, 40]),
            end: self.of(&[Verdict::Accept, Verdict::Accept, Verdict::Accept, REFUSED]),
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
            let ((old, was), (new, sent)) =
                tokio::join!(play(script.clone(), false), play(script.clone(), true));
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
            assert_ne!(
                answered(&was[..=sent.len()]),
                (now_password, now_questions),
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

const ASK: Prompt = hidden("Password: ", SAVED);

fn check(rounds: Vec<Vec<Prompt>>, again: usize) -> (Result<(), SshError>, usize, usize) {
    let script = Script {
        password: NOT_TAKEN,
        rounds,
        again,
        end: Verdict::Accept,
    };
    let (result, sent) = block_on(play(script, true));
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
