// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Pure tmux command plans. The destination selects the witness backend.
//! Only explicit creation may start a user server.

mod observe;
mod scroll;

use crate::tmux_wire::{name, session_id, term, text, tty};
use crate::{TmuxSessionRef, TmuxWireClientId, TmuxWireServer, tmux_strong_server};
pub use observe::{capability, guard_peer, launch, observe, shell_cwd};
pub use scroll::scroll_setup;

const CORE: &str = concat!(
    include_str!("scripts/linux.sh"),
    "moke_platform=$(uname -s 2>/dev/null) || moke_platform=\n",
    "case \"$moke_platform\" in\n    Linux) :;;\n    Darwin)\n",
    include_str!("scripts/darwin.sh"),
    ";;\n*) moke_boot() { return 1; };;\nesac\n",
);
const STALE: &str = "display-message -p '__MOKE_TMUX_V1__|STALE'";

// Expand only the static template, never substituted text. The shell and tmux
// both use braces extensively, so keep their syntax literal in the scripts.
fn render(source: &str, fields: &[(&str, &str)]) -> String {
    let mut parts = source.trim_end_matches('\n').split("@@");
    let mut out = String::with_capacity(source.len());
    out.push_str(parts.next().unwrap());
    while let Some(key) = parts.next() {
        let (_, value) = fields
            .iter()
            .find(|(k, _)| *k == key)
            .expect("unknown template field");
        out.push_str(value);
        out.push_str(parts.next().expect("unterminated template field"));
    }
    out
}

fn quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\\''"))
}

fn shell(body: &str, args: &[&str]) -> String {
    let mut out = format!("sh -c {} moke-tmux", quote(body));
    for arg in args {
        out.push(' ');
        out.push_str(&quote(arg));
    }
    out
}

fn socket(path: Option<&str>) -> Option<String> {
    match path {
        None => Some("moke_default".into()),
        Some(p) if p.starts_with('/') && text(p) => {
            Some(format!("moke_socket={}; moke_select_socket", quote(p)))
        }
        _ => None,
    }
}

fn server_row(s: &TmuxWireServer) -> String {
    quote(&format!(
        "{}|{}|{}|{}|{}|{}|{}",
        s.pid,
        s.started,
        s.started_ticks,
        s.socket_device,
        s.socket_inode,
        s.boot_id,
        s.socket_path
    ))
}

// Freeze process and socket identity outside tmux, then check the session
// birth inside the same tmux command queue as the requested operation.
fn frozen(t: &TmuxSessionRef) -> Option<String> {
    let s = &t.server;
    if !tmux_strong_server(s) || !session_id(&t.id) || t.created <= 0 {
        return None;
    }
    Some(format!(
        "moke_socket={}\nmoke_expected_pid={}; moke_expected_ticks={}; moke_expected_boot={}\nmoke_expected_dev={}; moke_expected_ino={}\nmoke_expected_row={}\n",
        quote(&s.socket_path),
        s.pid,
        s.started_ticks,
        quote(&s.boot_id),
        s.socket_device,
        s.socket_inode,
        server_row(s)
    ))
}

fn condition(t: &TmuxSessionRef) -> String {
    render(
        "#{&&:#{==:#{pid},@@pid@@},#{&&:#{==:#{start_time},@@start@@},#{&&:#{==:#{session_id},@@id@@},#{==:#{session_created},@@birth@@}}}}",
        &[
            ("pid", &t.server.pid.to_string()),
            ("start", &t.server.started.to_string()),
            ("id", &t.id),
            ("birth", &t.created.to_string()),
        ],
    )
}

fn negotiate(preferred: Option<&str>, report: bool) -> String {
    let mut candidates = Vec::new();
    if let Some(value) = preferred.filter(|s| term(s)) {
        candidates.push(value);
    }
    for value in ["xterm-256color", "screen-256color", "xterm", "vt100"] {
        if !candidates.contains(&value) {
            candidates.push(value);
        }
    }
    let finish = if report {
        r#"[ -z "$moke_term" ] || printf '__MOKE_TMUX_V1__|TERM|%s\n' "$moke_term""#
    } else {
        r#"if [ -n "$moke_term" ]; then TERM=$moke_term; export TERM; fi"#
    };
    format!(
        r#"moke_term=''; for t in {}; do if command -v tput >/dev/null 2>&1; then TERM="$t" tput clear >/dev/null 2>&1 && {{ moke_term=$t; break; }}; elif infocmp "$t" >/dev/null 2>&1; then moke_term=$t; break; fi; done; {finish}"#,
        candidates.join(" ")
    )
}

// Both new-session and rename-session expand tmux formats, even without -F.
fn literal(value: &str) -> Option<String> {
    name(value).then(|| value.replace('#', "##"))
}

pub fn create(value: &str, path: Option<&str>) -> Option<String> {
    let escaped = literal(value)?;
    let row = "__MOKE_TMUX_V1__|CREATED|#{session_id}|#{session_created}|#{session_windows}|#{session_attached}|#{session_name}";
    let command = format!("new-session -d -P -F {} -s {}", quote(row), quote(&escaped));
    let body = render(
        include_str!("scripts/create.sh.in"),
        &[
            ("socket", &socket(path)?),
            ("create", &quote(&command)),
            ("stale", &quote(STALE)),
        ],
    );
    Some(shell(&format!("{CORE}\n{body}"), &[value, &escaped]))
}

fn mutate(t: &TmuxSessionRef, command: &str) -> Option<String> {
    let frozen = frozen(t)?;
    let id = quote(&t.id);
    let guard = quote(&condition(t));
    let action = quote(command);
    let stale = quote(STALE);
    let missing = quote(&format!("can't find session: {}", t.id));
    Some(shell(
        &format!(
            r#"{CORE}
{frozen}unset TMUX TMUX_PANE
moke_verify
case "$?" in 0) :;; 2) moke_result STALE; exit 0;; *) moke_result UNKNOWN; exit 0;; esac
moke_out=$(tmux -N -u -S "$moke_socket" if-shell -F -t {id} {guard} {action} {stale} 2>&1)
moke_rc=$?
if [ "$moke_out" = '__MOKE_TMUX_V1__|STALE' ] || [ "$moke_out" = {missing} ]; then moke_result STALE
elif [ "$moke_rc" -eq 0 ]; then moke_result OK
else moke_result FAILED; fi"#
        ),
        &[],
    ))
}

pub fn rename(t: &TmuxSessionRef, value: &str) -> Option<String> {
    mutate(
        t,
        &format!(
            "rename-session -t {} -- {}",
            quote(&t.id),
            quote(&literal(value)?)
        ),
    )
}
pub fn detach(t: &TmuxSessionRef) -> Option<String> {
    mutate(t, &format!("detach-client -s {}", quote(&t.id)))
}
pub fn kill(t: &TmuxSessionRef) -> Option<String> {
    mutate(t, &format!("kill-session -t {}", quote(&t.id)))
}

// A rejected guard must exit nonzero so the original terminal gets the fallback shell.
const REJECT: &str = "run-shell 'exit 1'";
const FALLBACK: &str = include_str!("scripts/fallback.sh");

fn clipboard(enabled: bool) -> &'static str {
    if enabled {
        include_str!("scripts/clipboard.sh")
    } else {
        ""
    }
}

pub fn open(
    t: &TmuxSessionRef,
    take_over: bool,
    preferred: Option<&str>,
    override_ms: bool,
) -> Option<String> {
    let frozen = frozen(t)?;
    let id = quote(&t.id);
    let guard = quote(&condition(t));
    let flag = if take_over { " -d" } else { "" };
    let attach = quote(&format!("attach-session{flag} -t {id}"));
    let reject = quote(REJECT);
    let term = negotiate(preferred, false);
    let ms = clipboard(override_ms);
    Some(shell(
        &format!(
            r#"{CORE}
{FALLBACK}{frozen}unset TMUX TMUX_PANE
moke_verify || moke_attach_failure
{term}
{ms}unset TMUX TMUX_PANE
moke_rc=0
moke_user_locale tmux -N -u -S "$moke_socket" if-shell -F -t {id} {guard} {attach} {reject} || moke_rc=$?
if [ "$moke_rc" -eq 0 ]; then exit 0; fi
moke_attach_failure"#
        ),
        &[],
    ))
}

/// Resolve the raw name once. A missing target never authorizes creation.
pub fn restore(
    value: &str,
    preferred: Option<&str>,
    path: Option<&str>,
    override_ms: bool,
) -> Option<String> {
    if !name(value) {
        return None;
    }
    let body = render(
        include_str!("scripts/restore.sh.in"),
        &[
            ("socket", &socket(path)?),
            ("term", &negotiate(preferred, false)),
            ("clipboard", clipboard(override_ms)),
            ("reject", &quote(REJECT)),
        ],
    );
    Some(shell(&format!("{CORE}\n{FALLBACK}{body}"), &[value]))
}

pub fn pane_cwd(t: &TmuxSessionRef, client: &TmuxWireClientId) -> Option<String> {
    if client.pid <= 1 || client.created <= 0 || !tty(&client.tty) {
        return None;
    }
    let frozen = frozen(t)?;
    let id = quote(&t.id);
    let guard = condition(t);
    let matches = render(
        "#{&&:@@guard@@,#{&&:#{==:#{client_pid},@@pid@@},#{&&:#{==:#{client_created},@@birth@@},#{==:#{client_tty},@@tty@@}}}}",
        &[
            ("guard", &guard),
            ("pid", &client.pid.to_string()),
            ("birth", &client.created.to_string()),
            ("tty", &client.tty),
        ],
    );
    let path = "#{?#{m/r:[[:cntrl:]],#{pane_current_path}},__MOKE_TMUX_V1__|INVALID,#{?#{m/r:^/,#{pane_current_path}},__MOKE_TMUX_V1__|PATH|#{pane_current_path},__MOKE_TMUX_V1__|INVALID}}";
    let read = quote(&format!(
        "list-clients -F {}",
        quote(&format!("#{{?{matches},{path},__MOKE_TMUX_V1__|SKIP}}"))
    ));
    let guard = quote(&guard);
    let reject = quote("display-message -p '__MOKE_TMUX_V1__|UNAVAILABLE'");
    let unavailable = r#"printf '__MOKE_TMUX_V1__|CWD_BEGIN\n__MOKE_TMUX_V1__|UNAVAILABLE\n__MOKE_TMUX_V1__|CWD_END|0\n'; exit 0"#;
    Some(shell(
        &format!(
            r#"{CORE}
{frozen}unset TMUX TMUX_PANE
moke_verify || {{ {unavailable}; }}
moke_out=$(tmux -N -u -S "$moke_socket" if-shell -F -t {id} {guard} {read} {reject} 2>/dev/null)
moke_rc=$?
[ "$moke_rc" -eq 0 ] && moke_verify || {{ {unavailable}; }}
printf '__MOKE_TMUX_V1__|CWD_BEGIN\n%s\n__MOKE_TMUX_V1__|CWD_END|0\n' "$moke_out""#
        ),
        &[],
    ))
}
