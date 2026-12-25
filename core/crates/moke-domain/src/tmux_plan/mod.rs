// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Pure tmux command plans. The destination selects the witness backend.
//! Only explicit creation may start a user server.

mod observe;
mod scroll;

use crate::tmux_wire::{name, session_id, term, text};
use crate::{TmuxSessionRef, TmuxSystem, TmuxWireServer, tmux_strong_server};
pub use observe::{capability, guard_peer, launch, observe, shell_cwd};
pub use scroll::scroll_setup;

const CORE: &str = concat!(
    include_str!("scripts/common.sh"),
    include_str!("scripts/linux.sh"),
    "moke_platform=$(uname -s 2>/dev/null) || moke_platform=\n",
    "case \"$moke_platform\" in\n    Linux) :;;\n    Darwin)\n",
    include_str!("scripts/darwin.sh"),
    ";;\n*) moke_boot() { return 1; };;\nesac\n",
);

/// The core with nothing for other systems than the one that the connection
/// was found on. Anywhere else it proves nothing.
fn core(system: Option<TmuxSystem>) -> String {
    let (name, own) = match system {
        None => return CORE.into(),
        Some(TmuxSystem::Linux) => ("Linux", include_str!("scripts/linux.sh")),
        Some(TmuxSystem::Darwin) => ("Darwin", include_str!("scripts/darwin.sh")),
    };
    let common = include_str!("scripts/common.sh");
    format!(
        r#"{common}{own}moke_platform=$(uname -s 2>/dev/null) || moke_platform=
[ "$moke_platform" = {name} ] || {{ moke_platform=changed; moke_boot() {{ return 1; }}; }}
"#
    )
}

/// Without what only a reader of the source needs: comments, indentation and
/// blank lines. No script given to it has a quote that goes on over any.
fn lean(script: &str) -> String {
    let lines = script.lines().map(str::trim_start);
    let needed = lines.filter(|l| !(l.is_empty() || l.starts_with('#') || l.starts_with("//")));
    needed.flat_map(|line| [line, "\n"]).collect()
}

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

/// Sets `variable` to the command that `with` makes of a name. Only 2.6 takes
/// the name as it is, and before 3.0 tmux knows no backslash outside of quotes.
fn naming(variable: &str, value: &str, with: impl Fn(&str) -> String) -> Option<String> {
    let command = |name: &str| quote(&with(&format!("'{}'", name.replace('\'', r#"'"'"'"#))));
    let mut set = format!("{variable}={}", command(&literal(value)?));
    if value.contains('#') {
        let plain = command(value);
        set += &format!("\ncase \"$moke_version\" in 'tmux 2.6'*) {variable}={plain};; esac");
    }
    Some(set)
}

pub fn create(value: &str, path: Option<&str>) -> Option<String> {
    let row = "__MOKE_TMUX_V1__|CREATED|#{session_id}|#{session_created}|#{session_windows}|#{session_attached}|#{session_name}";
    let create = naming("moke_create", value, |name| {
        format!("new-session -d -P -F {} -s {name}", quote(row))
    })?;
    let body = render(
        include_str!("scripts/create.sh.in"),
        &[
            ("socket", &socket(path)?),
            ("create", &create),
            ("stale", &quote(STALE)),
        ],
    );
    Some(shell(
        &format!("{CORE}\n{body}"),
        &[value, &literal(value)?],
    ))
}

/// `action` sets `moke_action` to the tmux command.
fn mutate(t: &TmuxSessionRef, action: &str, only_if_alone: bool) -> Option<String> {
    let frozen = frozen(t)?;
    let id = quote(&t.id);
    let cond = if only_if_alone {
        format!("#{{&&:{},#{{==:#{{session_attached}},1}}}}", condition(t))
    } else {
        condition(t)
    };
    let guard = quote(&cond);
    let stale = quote(STALE);
    let missing = quote(&format!("can't find session: {}", t.id));
    Some(shell(
        &format!(
            r#"{CORE}
{frozen}unset TMUX TMUX_PANE
moke_verify
case "$?" in 0) :;; 2) moke_result STALE; exit 0;; *) moke_result UNKNOWN; exit 0;; esac
{action}
moke_out=$(tmux $moke_no_start -u -S "$moke_socket" if-shell -F -t {id} {guard} "$moke_action" {stale} 2>&1)
moke_rc=$?
if [ "$moke_out" = '__MOKE_TMUX_V1__|STALE' ] || [ "$moke_out" = {missing} ]; then moke_result STALE
elif [ "$moke_rc" -eq 0 ]; then moke_result OK
else moke_result FAILED; fi"#
        ),
        &[],
    ))
}

pub fn rename(t: &TmuxSessionRef, value: &str) -> Option<String> {
    let id = quote(&t.id);
    let action = naming("moke_action", value, |name| {
        format!("rename-session -t {id} -- {name}")
    })?;
    mutate(t, &action, false)
}
pub fn detach(t: &TmuxSessionRef) -> Option<String> {
    let command = format!("detach-client -s {}", quote(&t.id));
    mutate(t, &format!("moke_action={}", quote(&command)), false)
}
pub fn kill(t: &TmuxSessionRef, only_if_alone: bool) -> Option<String> {
    let command = format!("kill-session -t {}", quote(&t.id));
    mutate(
        t,
        &format!("moke_action={}", quote(&command)),
        only_if_alone,
    )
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
moke_user_locale tmux $moke_no_start -u -S "$moke_socket" if-shell -F -t {id} {guard} {attach} {reject} || moke_rc=$?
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
