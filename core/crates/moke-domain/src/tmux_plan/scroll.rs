// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Mouse mode belongs to the session. Wheel bindings are server-wide, so
//! change only exact defaults or historical bindings and verify each write.
//! They tell the clients apart: in a full-screen program without mouse
//! support, a step of the wheel is one line for the client of a terminal
//! here, whose finger sends one per row, and stays five for any other.

use super::{CORE, STALE, condition, frozen, quote, render, shell};
use crate::{TmuxSessionRef, TmuxWireClientId};

const UNCERTAIN: &str = "moke_result UNKNOWN 'scroll setup not confirmed'; exit 0";
const FORWARD: &str = "#{||:#{pane_in_mode},#{mouse_any_flag}}";
/// Whether the client that sent the key is one of those `register` named.
const OURS: &str = "#{m:* #{client_pid}.#{client_created} *,#{@moke_clients}}";
const KEYS: [(&str, &str, &str); 2] = [
    ("WheelUpPane", "Up", "copy-mode -e; send -M"),
    ("WheelDownPane", "Down", "send -M"),
];

// Ask a private, config-free server for the exact bytes this version writes.
fn probe(table: &str, key: &str, bind: &[&str], into: &str) -> String {
    let mut args = format!("moke_probe {} {}", quote(table), quote(key));
    for word in bind {
        args.push(' ');
        args.push_str(&quote(word));
    }
    format!(
        "{args} || {{ moke_scroll_confirm_mouse; moke_result OK SCROLL_DEFAULTS_UNAVAILABLE; exit 0; }}\n{into}=$moke_probe_out\n"
    )
}

fn correct(table: &str, key: &str, originals: &str, write: &str, expected: &str) -> String {
    let read = format!("'list-keys -T {table} {key}' {key} {table}");
    // Keep the wire indentation of the multiline historical key patterns.
    let template = include_str!("scripts/wheel.sh.in");
    let indented;
    let source = if originals.contains('\n') {
        indented = template
            .lines()
            .map(|line| format!("            {line}"))
            .collect::<Vec<_>>()
            .join("\n");
        indented.as_str()
    } else {
        template
    };
    render(
        source,
        &[
            ("read", &read),
            ("originals", originals),
            ("write", write),
            ("expected", expected),
            ("uncertain", UNCERTAIN),
        ],
    )
}

/// Names the client in an option of its server, in one command, so that no
/// other registration is lost. A client that comes back is a new one, so only
/// the latest names are kept.
fn register(client: &TmuxWireClientId) -> Option<String> {
    if client.pid <= 1 || client.created <= 0 {
        return None;
    }
    let name = format!("{}.{}", client.pid, client.created);
    let all = "#{@moke_clients}";
    Some(format!(
        "set-option -sF @moke_clients '#{{?#{{m:* {name} *,{all}}},{all},#{{=-1000:@moke_clients}} {name} }}'"
    ))
}

fn root(key: &str, arrow: &str, fallback: &str) -> String {
    let action = |count| format!("if -F '#{{alternate_on}}' 'send -N{count} {arrow}' '{fallback}'");
    let binding = |command: &str| {
        format!(r#"bind-key -T root {key} if-shell -F "{FORWARD}" "send -M" "{command}""#)
    };
    let mut earlier = [1, 3, 5].map(|n| binding(&action(n))).to_vec();
    earlier.push(if arrow == "Up" {
        binding(fallback)
    } else {
        format!("bind-key -T root {key} send-keys -M")
    });
    let patterns = earlier
        .iter()
        .map(|line| quote(&format!("{line}\n")))
        .collect::<Vec<_>>()
        .join("|");
    let command = format!(
        "if -F '#{{alternate_on}}' {{ if -F '{OURS}' {{ send -N1 {arrow} }} {{ send -N5 {arrow} }} }} {{ {fallback} }}"
    );
    let args = [
        "bind-key", "-T", "root", key, "if-shell", "-F", FORWARD, "send -M", &command,
    ];
    probe("root", key, &[], "moke_root_default")
        + &probe("root", key, &args, "moke_root_expected")
        + &correct(
            "root",
            key,
            &format!("{patterns}|\"$moke_root_default\""),
            &quote(&binding(&command)),
            "moke_root_expected",
        )
}

fn copy_mode(table: &str, key: &str, arrow: &str) -> String {
    let legacy = format!(
        "select-pane ; send -X -N 1 scroll-{}",
        arrow.to_ascii_lowercase()
    );
    let args = ["bind-key", "-T", table, key, &legacy];
    probe(table, key, &[], "moke_copy_default")
        + &probe(table, key, &args, "moke_copy_legacy")
        + "if [ -n \"$moke_copy_default\" ] && [ -n \"$moke_copy_legacy\" ]; then\nmoke_copy_restore=${moke_copy_default%'\n'}\n"
        + &correct(
            table,
            key,
            "\"$moke_copy_legacy\"",
            "\"$moke_copy_restore\"",
            "moke_copy_default",
        )
        + "\nfi"
}

/// Defines `moke_probe`, which asks a private, config-free server and
/// leaves nothing of it behind.
fn probe_defaults() -> String {
    render(
        include_str!("scripts/probe_defaults.sh.in"),
        &[("nl", "'\n'")],
    )
}

pub fn scroll_setup(t: &TmuxSessionRef, client: &TmuxWireClientId) -> Option<String> {
    let frozen = frozen(t)?;
    let register = quote(&register(client)?);
    let id = quote(&t.id);
    // Before 2.9 the message has no colon.
    let missing = [":", ""].map(|colon| {
        quote(&format!(
            "can't find session{colon} {}\n\n__MOKE_TMUX_V1__|SCROLL_EXIT|1!",
            t.id
        ))
    });
    let setup = render(
        include_str!("scripts/scroll.sh.in"),
        &[
            ("probe", &probe_defaults()),
            ("id", &id),
            ("guard", &quote(&condition(t))),
            ("stale", &quote(STALE)),
            ("missing", &missing.join("|")),
            (
                "show_mouse",
                &quote(&format!("show-options -v -t {id} mouse")),
            ),
            ("set_mouse", &quote(&format!("set-option -t {id} mouse on"))),
            ("register", &register),
            ("uncertain", UNCERTAIN),
            ("nl", "'\n'"),
        ],
    );
    let mut body = format!("{CORE}\n{frozen}{setup}\n");
    for (key, arrow, fallback) in KEYS {
        body.push_str(&root(key, arrow, fallback));
        body.push('\n');
    }
    for table in ["copy-mode", "copy-mode-vi"] {
        for (key, arrow, _) in KEYS {
            body.push_str(&copy_mode(table, key, arrow));
            body.push('\n');
        }
    }
    body.push_str("moke_scroll_confirm_mouse\nmoke_result OK");
    Some(shell(&body, &[]))
}

#[cfg(all(test, unix))]
mod tests {
    use super::{probe_defaults, register, scroll_setup};
    use crate::tmux_plan::observe;
    use crate::{TmuxSessionRef, TmuxWireCode, tmux_parse_observation, tmux_parse_operation};
    use std::path::{Path, PathBuf};
    use std::process::Command;

    /// Stands in for tmux the way its sockets behave: `-S` names the socket,
    /// `-L` puts it in tmux's own directory, and a server that ends leaves its
    /// socket behind. Every call is logged.
    const STUB: &str = r#"tmux() {
    printf '%s\n' "$*" >> "$MOKE_LOG"
    moke_stub_socket=; moke_stub_start=1
    while [ "$#" -gt 0 ]; do
        case "$1" in
            -N) moke_stub_start=;;
            -S) moke_stub_socket=$2; shift;;
            -L) mkdir -p "${TMUX_TMPDIR:-/tmp}/tmux-stub"; moke_stub_socket=${TMUX_TMPDIR:-/tmp}/tmux-stub/$2; shift;;
            -f) shift;;
            start-server) break;;
        esac
        shift
    done
    [ -n "$moke_stub_start" ] || return 1
    : > "$moke_stub_socket"
    printf 'bind-key  -T root WheelUpPane send-keys -M\n'
}"#;

    /// A directory this test created itself, removed with it. Its path is
    /// short, for the length limit of a socket path.
    struct Scratch(PathBuf);
    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
    fn scratch(name: &str) -> Scratch {
        use std::sync::atomic::{AtomicU32, Ordering};
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let stamp = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .subsec_nanos();
        let id = std::process::id();
        fresh((0..16).map(|_| {
            let n = NEXT.fetch_add(1, Ordering::Relaxed);
            PathBuf::from(format!("/tmp/moke-{name}-{id}-{stamp:x}-{n}"))
        }))
    }
    /// The first candidate this test could create. A name already taken is
    /// skipped, never adopted.
    fn fresh(candidates: impl Iterator<Item = PathBuf>) -> Scratch {
        use std::os::unix::fs::DirBuilderExt;
        for dir in candidates {
            match std::fs::DirBuilder::new().mode(0o700).create(&dir) {
                Ok(()) => {
                    let scratch = Scratch(dir);
                    std::fs::create_dir(scratch.0.join("tmp")).unwrap();
                    return scratch;
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(e) => panic!("{}: {e}", dir.display()),
            }
        }
        panic!("no fresh scratch directory");
    }
    fn probe(prelude: &str, dir: &Path) -> (bool, String) {
        let script = format!(
            "moke_no_start=-N\n{prelude}\n{}\nmoke_probe root WheelUpPane || exit 3\nprintf '%s' \"$moke_probe_out\"",
            probe_defaults()
        );
        let out = Command::new("/bin/sh")
            .arg("-c")
            .arg(script)
            .env_remove("TMUX")
            .env_remove("TMPDIR")
            .env("TMUX_TMPDIR", dir.join("tmp"))
            .env("HOME", dir)
            .env("MOKE_LOG", dir.join("log"))
            .output()
            .unwrap();
        (out.status.success(), String::from_utf8(out.stdout).unwrap())
    }
    fn left(dir: &Path) -> Vec<PathBuf> {
        std::fs::read_dir(dir.join("tmp"))
            .unwrap()
            .map(|e| e.unwrap().path())
            .collect()
    }

    fn has_tmux() -> bool {
        let version = Command::new("tmux").arg("-V").output();
        version.is_ok_and(|o| o.status.success())
    }
    /// Two servers of the test's own: the one under test, and one whose panes
    /// are the terminals of the clients of the first.
    struct Servers(PathBuf);
    impl Servers {
        fn command(&self, program: &str) -> Command {
            let mut command = Command::new(program);
            command
                .env_remove("TMUX")
                .env_remove("TMUX_PANE")
                .env("TMUX_TMPDIR", self.0.join("tmp"))
                .env("HOME", &self.0)
                .env("LC_ALL", "C")
                .env("TERM", "xterm-256color");
            command
        }
        fn socket(&self, server: &str) -> String {
            self.0.join(server).display().to_string()
        }
        fn tmux(&self, server: &str, args: &[&str]) -> String {
            let mut command = self.command("tmux");
            command.args(["-u", "-f", "/dev/null", "-S", &self.socket(server)]);
            let out = command.args(args).output().unwrap();
            assert!(out.status.success(), "{args:?}: {out:?}");
            String::from_utf8(out.stdout).unwrap()
        }
        fn run(&self, script: String) -> String {
            let out = self.command("/bin/sh").args(["-c", &script]).output();
            String::from_utf8(out.unwrap().stdout).unwrap()
        }
        fn attach(&self) -> String {
            let attach = format!("exec env -u TMUX tmux -S {} attach", self.socket("inner"));
            let format = "#{pane_id} #{pane_tty}";
            let pane = self.tmux("outer", &["new-window", "-P", "-F", format, &attach]);
            let (pane, tty) = pane.trim_end().split_once(' ').unwrap();
            self.until(|s| {
                let clients = s.tmux("inner", &["list-clients", "-F", "#{client_tty}"]);
                clients.lines().any(|l| l == tty)
            });
            pane.into()
        }
        /// How many arrow keys the program gets for one step of the wheel in `pane`.
        fn step(&self, pane: &str) -> usize {
            let keys = self.0.join("keys");
            let read = || std::fs::read(&keys).unwrap();
            let before = read().len();
            // The letter is typed after the wheel, so it tells that the arrows are through.
            for keys in ["\x1b[<65;5;5M", "x"] {
                self.tmux("outer", &["send-keys", "-t", pane, "-l", keys]);
            }
            self.until(|_| read()[before..].contains(&b'x'));
            read()[before..].iter().filter(|b| **b == b'B').count()
        }
        /// Waits for what another process does, for as long as many short commands take.
        fn until(&self, done: impl Fn(&Self) -> bool) {
            let paced = |_| {
                self.tmux("inner", &["display-message", "-p", ""]);
                done(self)
            };
            assert!((0..2000).any(paced));
        }
    }
    impl Drop for Servers {
        fn drop(&mut self) {
            for server in ["outer", "inner"] {
                let mut command = self.command("tmux");
                let args = ["-N", "-S", &self.socket(server), "kill-server"];
                let _ = command.args(args).output();
            }
        }
    }

    #[test]
    fn a_step_of_the_wheel_is_one_line_only_for_a_client_set_up_here() {
        if !has_tmux() {
            return;
        }
        let dir = scratch("wheel");
        let servers = Servers(dir.0.canonicalize().unwrap());
        let keys = servers.0.join("keys");
        std::fs::write(&keys, "").unwrap();
        let program = format!(
            "stty raw -echo; printf '\\033[?1049h'; exec cat >> {}",
            keys.display()
        );
        servers.tmux("inner", &["new-session", "-d", "-s", "work", &program]);
        servers.until(|s| {
            let full = ["display-message", "-p", "-t", "work", "#{alternate_on}"];
            s.tmux("inner", &full) == "1\n"
        });
        servers.tmux("outer", &["new-session", "-d", "sleep 600"]);
        let [ours, next, other] = [(); 3].map(|()| servers.attach());
        let tty = |pane: &str| {
            let args = ["display-message", "-p", "-t", pane, "#{pane_tty}"];
            servers.tmux("outer", &args).trim_end().to_string()
        };
        let read = observe("r1", None, false, Some(&servers.socket("inner")), None, None);
        let read = servers.run(read.unwrap());
        let seen = tmux_parse_observation(&read, "r1").expect(&read);
        let client = |pane: &str| {
            let tty = tty(pane);
            let mut all = seen.clients.iter().map(|c| &c.identity);
            all.find(|c| c.tty == tty).unwrap()
        };
        // An earlier version left five lines for everybody.
        for (key, arrow, fallback) in super::KEYS {
            let earlier = format!("if -F '#{{alternate_on}}' 'send -N5 {arrow}' '{fallback}'");
            let bind = ["bind-key", "-T", "root", key, "if-shell", "-F"];
            let bind = [&bind[..], &[super::FORWARD, "send -M", &earlier]].concat();
            servers.tmux("inner", &bind);
        }
        let session = &seen.sessions[0];
        let target = TmuxSessionRef {
            server: seen.server.clone().unwrap(),
            id: session.id.clone(),
            created: session.created,
            name: session.name.clone(),
        };
        let done = servers.run(scroll_setup(&target, client(&ours)).unwrap());
        let result = tmux_parse_operation(&done).expect(&done);
        assert_eq!(result.code, TmuxWireCode::Ok, "{done}");
        let steps = || [&ours, &next, &other].map(|pane| servers.step(pane));
        assert_eq!(steps(), [1, 5, 5]);
        // The next of our terminals leaves the first as it is, and being set
        // up twice names it once.
        let name = register(client(&next)).unwrap();
        for _ in 0..2 {
            servers.tmux("inner", &["if-shell", "-F", "1", &name]);
        }
        assert_eq!(steps(), [1, 1, 5]);
        let named = servers.tmux("inner", &["show-options", "-sv", "@moke_clients"]);
        assert_eq!(named.split_whitespace().count(), 2, "{named}");
    }

    #[test]
    fn a_scratch_directory_is_always_new() {
        let taken = scratch("taken");
        std::fs::write(taken.0.join("keep"), "").unwrap();
        let next = taken.0.with_extension("next");
        let mine = fresh([taken.0.clone(), next.clone()].into_iter());
        assert_eq!(mine.0, next);
        drop(mine);
        assert!(!next.exists());
        assert!(taken.0.join("keep").exists());
    }

    #[test]
    fn a_defaults_probe_leaves_no_socket_behind() {
        let dir = scratch("probe");
        let (ok, out) = probe(STUB, &dir.0);
        assert!(ok, "{out}");
        assert_eq!(out, "bind-key -T root WheelUpPane send-keys -M\n");
        assert_eq!(left(&dir.0), Vec::<PathBuf>::new());
        // Only a config-free server on its own socket in its own directory.
        let log = std::fs::read_to_string(dir.0.join("log")).unwrap();
        let private = format!("-S {}/moke-probe.", dir.0.join("tmp").display());
        assert_eq!(log.lines().count(), 2, "{log}");
        for line in log.lines() {
            assert!(line.contains(&private) && !line.contains("-L"), "{line}");
        }
        assert!(
            log.lines()
                .next()
                .unwrap()
                .starts_with("-u -f /dev/null -S ")
        );
        // The real tmux, when the test machine has one.
        if has_tmux() {
            let dir = scratch("tmux");
            let (ok, out) = probe("", &dir.0);
            assert!(ok, "{out}");
            assert!(out.starts_with("bind-key -T root WheelUpPane "), "{out}");
            assert_eq!(left(&dir.0), Vec::<PathBuf>::new());
        }
    }
}
