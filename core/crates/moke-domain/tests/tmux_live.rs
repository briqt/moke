// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Every command against a real tmux, as one terminal after the other uses
//! them. The servers are the test's own, in a directory of its own.
//!
//! MOKE_TMUX_SHELL names another place to test: a program with its arguments
//! that runs one more argument as a shell command there, with the tmux to
//! test in the path. Otherwise the tmux of this machine is used, if it has one.

#![cfg(unix)]

use moke_domain::{tmux_plan::*, *};
use std::process::{Command, Stdio};

const TOKENS: [&str; 3] = [
    "0123456789abcdef0123456789abcdef",
    "fedcba9876543210fedcba9876543210",
    "00112233445566778899aabbccddeeff",
];

fn quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\\''"))
}

fn sh(command: &str) -> String {
    let shell = std::env::var("MOKE_TMUX_SHELL").unwrap_or("/bin/sh -c".into());
    let mut words = shell.split(' ');
    let mut run = Command::new(words.next().unwrap());
    run.args(words).arg(command).stdin(Stdio::null());
    let out = run.output().unwrap();
    assert!(out.status.success(), "{out:?}\n{command}");
    String::from_utf8(out.stdout).unwrap()
}

/// `inner` holds the sessions under test. The panes of `outer` are the terminals.
struct Place {
    dir: String,
    socket: String,
    system: Option<TmuxSystem>,
    reads: std::cell::Cell<u32>,
}

impl Place {
    fn new() -> Option<Self> {
        let made = sh("command -v tmux >/dev/null 2>&1 || exit 0
            cd -P \"$(mktemp -d /tmp/moke-live-XXXXXX)\" && mkdir 'a|b%7C é' && printf '%s %s' \"$PWD\" \"$(id -u)\"");
        let (dir, uid) = made.split_once(' ')?;
        let mut place = Self {
            dir: dir.into(),
            socket: format!("{dir}/tmux-{uid}/default"),
            system: None,
            reads: Default::default(),
        };
        let (found, system) = tmux_probed(&place.run(&capability()));
        assert_eq!(found, TmuxCapability::Supported);
        place.system = Some(system.unwrap());
        Some(place)
    }
    fn environment(&self) -> String {
        let dir = &self.dir;
        format!(
            "unset TMUX TMUX_PANE; export TMUX_TMPDIR={dir} TMPDIR={dir} HOME={dir} SHELL=/bin/sh TERM=xterm-256color; cd {dir}/a*"
        )
    }
    fn run(&self, command: &str) -> String {
        sh(&format!("{}\n{command}", self.environment()))
    }
    fn tmux(&self, args: &str) -> String {
        self.run(&format!("tmux -u -S {} {args}", self.socket))
    }
    fn outer(&self, args: &str) -> String {
        self.run(&format!(
            "tmux -u -f /dev/null -S {}/outer {args}",
            self.dir
        ))
    }
    fn read(&self, token: Option<&str>, prior: Option<&TmuxWireServer>) -> TmuxWireObservation {
        // The scripts of this system alone, and now and then those of all.
        let number = self.reads.replace(self.reads.get() + 1);
        let system = self.system.filter(|_| number % 4 != 3);
        self.read_on(system, token, prior, number)
    }
    fn read_on(
        &self,
        system: Option<TmuxSystem>,
        token: Option<&str>,
        prior: Option<&TmuxWireServer>,
        number: u32,
    ) -> TmuxWireObservation {
        let id = format!("r{number}");
        let path = Some(self.socket.as_str());
        let read = observe(&id, token, token.is_some(), path, prior, system).unwrap();
        let out = self.run(&read);
        // No more than this is taken from a connection.
        assert!(out.len() <= 262_144, "{} bytes", out.len());
        tmux_parse_observation(&out, &id).expect(&out)
    }
    fn operate(&self, command: Option<String>) -> TmuxWireOperation {
        let out = self.run(&command.unwrap());
        tmux_parse_operation(&out).expect(&out)
    }
    /// Gives a terminal the command, as a login on it would.
    fn terminal(&self, token: &str, command: Option<String>) {
        let file = format!("{}/{token}", self.dir);
        let launch = launch(token, command.as_deref()).unwrap();
        self.run(&format!("cat > {file} <<'MOKE_LIVE'\n{launch}\nMOKE_LIVE"));
        self.outer(&format!(
            "new-session -d -x 90 -y 30 -s terminal-{} {}",
            TOKENS.iter().position(|t| *t == token).unwrap(),
            quote(&format!("{}; . {file}", self.environment()))
        ));
    }
    /// Waits for what a terminal does, for as long as many reads take.
    fn attached(&self, token: &str) -> (TmuxWireObservation, TmuxBinding) {
        let scope = TmuxScope {
            target_stamp: "t".into(),
            connection_id: "c".into(),
            network_epoch: 0,
        };
        let mut seen = None;
        for _ in 0..100 {
            let o = self.read(Some(token), None);
            if tmux_verified(&o, Some(token), true, Some(&self.socket))
                && let Some(binding) = tmux_binding(&scope, &o)
            {
                return (o, binding);
            }
            seen = Some(o);
        }
        panic!("not attached: {seen:?}");
    }
    fn server(&self) -> bool {
        self.run(&format!(
            "[ ! -e {0} ] || tmux -S {0} list-sessions >/dev/null 2>&1 || exit 0; [ ! -e {0} ] || echo yes",
            self.socket
        )) == "yes\n"
    }
}

impl Drop for Place {
    fn drop(&mut self) {
        for socket in [&self.socket, &format!("{}/outer", self.dir)] {
            self.run(&format!(
                "[ ! -e {socket} ] || tmux -S {socket} kill-server 2>/dev/null || :"
            ));
        }
        // The terminals clean up what they left, too.
        self.run(&format!("cd / && rm -rf {}", self.dir));
    }
}

fn doing(seen: &TmuxWireObservation, id: &str) -> Option<String> {
    seen.sessions.iter().find(|s| s.id == id)?.doing.clone()
}

#[test]
fn every_command_does_its_work_and_no_other_starts_a_server() {
    let Some(place) = Place::new() else {
        return;
    };
    let version = place.run("tmux -V");
    let version = version.trim_end();
    let old = ["0.", "1.", "2.0", "2.1", "2.2", "2.3", "2.4", "2.5"];
    if old
        .iter()
        .any(|v| version.starts_with(&format!("tmux {v}")))
    {
        assert_eq!(place.read(None, None).kind, TmuxWireKind::Outdated);
        place.run("mkdir -m 700 \"$TMUX_TMPDIR/tmux-$(id -u)\"");
        place.tmux("new-session -d");
        assert_eq!(place.read(None, None).kind, TmuxWireKind::Outdated);
        return;
    }

    // Nothing is there, and looking changes nothing.
    let none = place.read(None, None);
    assert_eq!(none.kind, TmuxWireKind::NoServer);
    assert!(tmux_verified(&none, None, false, Some(&place.socket)));
    assert!(!place.server());

    let peer = none.peer_boot_id.unwrap();
    let name = "工作 'a' #{x} #1 | 50%";
    let made = place.operate(create(name, Some(&place.socket)));
    assert_eq!(made.code, TmuxWireCode::Ok);
    let row = made.created.unwrap();
    assert_eq!(row.name, name);
    let target = TmuxSessionRef {
        server: made.server.unwrap(),
        id: row.id,
        created: row.created,
        name: row.name,
    };
    assert_eq!(
        place.operate(create(name, Some(&place.socket))).code,
        TmuxWireCode::Exists
    );
    let other = place.operate(create("other", Some(&place.socket)));
    assert_eq!(other.server.as_ref(), Some(&target.server));
    let seen = place.read(None, Some(&target.server));
    assert_eq!((seen.kind, seen.sessions.len()), (TmuxWireKind::Ready, 2));
    assert_eq!(seen.server.as_ref(), Some(&target.server));

    // One terminal attaches, and is known by its own token only.
    place.terminal(TOKENS[0], open(&target, false, None, true));
    let (seen, binding) = place.attached(TOKENS[0]);
    assert_eq!(binding.session, target);
    let client = seen.clients.iter().find(|c| c.identity == binding.client);
    assert!(client.unwrap().pane.is_some());
    // Its pane is told as tmux has it, whatever the fields look like.
    let id = place.tmux(&format!(
        "display-message -p -t '{}' '#{{pane_id}}'",
        target.id
    ));
    for title in ["%5", "a|b %7C é"] {
        place.tmux(&format!(
            "select-pane -t '{}' -T {}",
            target.id,
            quote(title)
        ));
        let (seen, binding) = place.attached(TOKENS[0]);
        let client = seen.clients.iter().find(|c| c.identity == binding.client);
        let pane = client.unwrap().pane.as_ref().unwrap();
        assert_eq!((pane.id.as_str(), pane.title.as_str()), (id.trim(), title));
        assert_eq!(pane.path, Some(format!("{}/a|b%7C é", place.dir)));
        assert!(pane.command.is_some() && !pane.in_mode && pane.window_panes == 1);
        assert_eq!(doing(&seen, &target.id).as_deref(), Some(title));
    }
    // A session that no program gave a title tells where its shell is.
    let told = doing(&place.read(None, None), &other.created.as_ref().unwrap().id);
    assert!(
        told.as_ref().is_some_and(|t| t.starts_with('/')),
        "{told:?}"
    );
    // A field that nobody can show withdraws the pane alone.
    place.run("mkdir \"$(printf 'a\\nb')\"");
    let inside = format!("cd {}/a*/a*b", place.dir);
    place.tmux(&format!(
        "send-keys -t '{}' {} Enter",
        target.id,
        quote(&inside)
    ));
    let withdrawn = (0..100).any(|_| {
        let (o, _) = place.attached(TOKENS[0]);
        o.clients.iter().all(|c| c.pane.is_none()) && doing(&o, &target.id).is_none()
    });
    assert!(withdrawn);
    place.tmux(&format!("send-keys -t '{}' 'cd ..' Enter", target.id));
    // Neither does a title that grows on its way here cost more than its pane.
    let long = r"printf '\033]2;'; head -c 100000 /dev/zero | tr '\0' %; printf '\007'";
    let id = &target.id;
    place.tmux(&format!("send-keys -t '{id}' {} Enter", quote(long)));
    let length = || {
        let title = format!("display-message -p -t '{id}' '#{{pane_title}}' | wc -c");
        place.tmux(&title).trim().parse::<usize>().unwrap()
    };
    assert!((0..100).any(|_| length() > 100_000));
    let (o, _) = place.attached(TOKENS[0]);
    assert!(o.clients.iter().all(|c| c.pane.is_none()));
    assert_eq!(doing(&o, id), Some("%".repeat(128)));
    place.tmux(&format!("select-pane -t '{id}' -T short"));

    // The scripts of another system find nothing here.
    let wrong = match place.system.unwrap() {
        TmuxSystem::Linux => TmuxSystem::Darwin,
        TmuxSystem::Darwin => TmuxSystem::Linux,
    };
    let nothing = place.read_on(Some(wrong), Some(TOKENS[0]), Some(&target.server), 0);
    assert_eq!(nothing.kind, TmuxWireKind::Unknown);

    // Changes reach the session that was looked at, and no other.
    let guarded =
        |command: Option<String>| guard_peer(Some(TOKENS[0]), true, Some(&peer), &command.unwrap());
    let stale = |change: fn(&mut TmuxSessionRef)| {
        let mut t = target.clone();
        change(&mut t);
        t
    };
    let changes: [fn(&mut TmuxSessionRef); 6] = [
        |t| t.created += 1,
        |t| t.id = "$99".into(),
        |t| t.server.pid += 1,
        |t| t.server.started += 1,
        |t| t.server.started_ticks += t.server.started_ticks.signum(),
        |t| t.server.socket_inode += 1,
    ];
    for change in changes {
        let t = stale(change);
        for command in [
            rename(&t, "wrong"),
            detach(&t),
            kill(&t, false),
            kill(&t, true),
            scroll_setup(&t, &binding.client),
        ] {
            let code = place.operate(guarded(command)).code;
            assert_eq!(code, TmuxWireCode::Stale, "{t:?}");
        }
    }
    let elsewhere = guard_peer(
        Some(TOKENS[1]),
        true,
        Some(&peer),
        &kill(&target, false).unwrap(),
    );
    assert_eq!(place.operate(elsewhere).code, TmuxWireCode::Stale);
    assert_eq!(place.attached(TOKENS[0]).1.session, target);

    let setup = place.operate(guarded(scroll_setup(&target, &binding.client)));
    assert_eq!(setup.code, TmuxWireCode::Ok, "{setup:?}");
    let mouse = format!("show-options -v -t '{}' mouse", target.id);
    assert_eq!(place.tmux(&mouse), "on\n");
    // Before 3.1 no single binding can be read, so tmux keeps its own.
    let bound = !["2.", "3.0"]
        .iter()
        .any(|v| version.starts_with(&format!("tmux {v}")));
    assert_eq!(setup.output.is_empty(), bound, "{setup:?}");
    // A step of the wheel is one line for a full-screen program that knows no
    // mouse, or shows the history, as it always does at a prompt.
    let wheel = |button: u8| {
        let steps = quote(&format!("\x1b[<{button};5;5M"));
        place.outer(&format!("send-keys -t '=terminal-0:' -l {steps}"));
    };
    let shows = |format: &str, expected: &str| {
        let show = format!("display-message -p -t '{}' '{format}'", target.id);
        (0..100).any(|_| place.tmux(&show) == expected)
    };
    wheel(64);
    assert!(shows("#{pane_in_mode}", "1\n"));
    place.tmux(&format!("send-keys -t '{}' -X cancel", target.id));
    let program = r"stty raw -echo; printf '\033[?1049h'; cat > ../keys";
    place.tmux(&format!(
        "send-keys -t '{}' {} Enter",
        target.id,
        quote(program)
    ));
    assert!(shows("#{alternate_on}", "1\n"));
    wheel(64);
    if bound {
        let key = |_| place.run("tr '\\033' E < ../keys") == "E[A";
        assert!((0..100).any(key));
    } else {
        assert!(shows("#{pane_in_mode}", "1\n"));
    }

    let name = "新 #{y} ## $1";
    let renamed = place.operate(guarded(rename(&target, name)));
    assert_eq!(renamed.code, TmuxWireCode::Ok);
    let (seen, _) = place.attached(TOKENS[0]);
    let names: Vec<_> = seen.sessions.iter().map(|s| s.name.as_str()).collect();
    assert_eq!(names.len(), 2);
    assert!(
        names.contains(&name) && names.contains(&"other"),
        "{names:?}"
    );

    // Another terminal takes over by name, then is told to leave.
    place.terminal(TOKENS[1], open(&target, true, None, false));
    let (seen, taken) = place.attached(TOKENS[1]);
    assert_eq!(
        (taken.session.id.as_str(), seen.clients.len()),
        (target.id.as_str(), 1)
    );
    assert_ne!(taken.client, binding.client);
    assert_eq!(place.operate(detach(&target)).code, TmuxWireCode::Ok);
    assert!((0..100).any(|_| place.read(None, None).clients.is_empty()));
    place.terminal(TOKENS[2], restore(name, None, Some(&place.socket), true));
    assert_eq!(place.attached(TOKENS[2]).1.session.id, target.id);

    // An atomic alone-only kill refuses when a second client is attached, leaving the session and
    // its running process intact, and succeeds once only one client remains.
    let pane_pid = place
        .tmux(&format!(
            "display-message -p -t '{}' '#{{pane_pid}}'",
            target.id
        ))
        .trim()
        .to_string();
    assert_eq!(
        place.run(&format!("kill -0 {pane_pid} 2>/dev/null && echo alive")),
        "alive\n"
    );
    place.outer("kill-session -t '=terminal-0' 2>/dev/null || :");
    place.terminal(TOKENS[0], open(&target, false, None, false));
    let (_, second) = place.attached(TOKENS[0]);
    assert_eq!(second.session.id, target.id);
    assert!((0..100).any(|_| {
        place
            .read(None, Some(&target.server))
            .sessions
            .iter()
            .any(|s| s.id == target.id && s.clients == 2)
    }));
    assert_eq!(place.operate(kill(&target, true)).code, TmuxWireCode::Stale);
    let kept = place.read(None, Some(&target.server));
    assert!(
        kept.sessions
            .iter()
            .any(|s| s.id == target.id && s.clients == 2)
    );
    assert_eq!(
        place.run(&format!("kill -0 {pane_pid} 2>/dev/null && echo alive")),
        "alive\n"
    );
    place.tmux(&format!("detach-client -t '{}'", second.client.tty));
    assert!((0..100).any(|_| {
        place
            .read(None, Some(&target.server))
            .sessions
            .iter()
            .any(|s| s.id == target.id && s.clients == 1)
    }));
    assert_eq!(place.operate(kill(&target, true)).code, TmuxWireCode::Ok);
    let left = place.read(None, Some(&target.server));
    assert_eq!((left.kind, left.sessions.len()), (TmuxWireKind::Ready, 1));
    let last = TmuxSessionRef {
        server: target.server.clone(),
        id: left.sessions[0].id.clone(),
        created: left.sessions[0].created,
        name: "other".into(),
    };
    assert_eq!(place.operate(kill(&last, false)).code, TmuxWireCode::Ok);
    let gone =
        (0..100).any(|_| place.read(None, Some(&target.server)).kind == TmuxWireKind::NoServer);
    assert!(gone);

    // Nothing but a new session starts a server.
    for command in [
        rename(&last, "x"),
        detach(&last),
        kill(&last, false),
        kill(&last, true),
        scroll_setup(&last, &binding.client),
        open(&last, true, None, true),
        restore("other", None, None, true),
        restore("other", None, Some(&place.socket), false),
    ] {
        place.run(&format!("SHELL=/usr/bin/true; {}", command.unwrap()));
        assert!(!place.server());
    }
    assert_eq!(place.run("ls -A \"$TMPDIR\" | grep -c moke- || :"), "0\n");
}
