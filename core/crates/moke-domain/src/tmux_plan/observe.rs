// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{CORE, core, lean, negotiate, quote, render, server_row, shell, socket};
use crate::tmux_wire::{boot, nonce, request};
use crate::{TmuxSystem, TmuxWireServer, tmux_strong_server};

pub fn capability() -> String {
    shell(
        &format!(
            "{CORE}\n{}",
            include_str!("scripts/capability.sh").trim_end()
        ),
        &[],
    )
}

pub fn launch(token: &str, command: Option<&str>) -> Option<String> {
    if !nonce(token) {
        return None;
    }
    let darwin = include_str!("scripts/darwin_observer.sh");
    let linux = include_str!("scripts/observer.sh");
    let mode = if command.is_some() {
        "command"
    } else {
        "shell"
    };
    Some(shell(
        &format!(
            "{CORE}\nif [ \"$moke_platform\" = Darwin ]; then\n{darwin}fi\nmoke_restore_locale\n{linux}"
        ),
        &[token, mode, command.unwrap_or_default()],
    ))
}

fn owner(
    token: Option<&str>,
    required: bool,
    observation: bool,
    system: Option<TmuxSystem>,
) -> Option<String> {
    let failure = if observation {
        r#"case "$moke_witness" in PENDING) moke_finish PENDING;; *) moke_finish UNKNOWN;; esac"#
    } else {
        r#"case "$moke_witness" in PENDING) moke_result STALE;; *) moke_result UNKNOWN;; esac; exit 0"#
    };
    let Some(token) = token else {
        return Some(if required {
            format!("moke_witness=PENDING; {failure}\n")
        } else {
            String::new()
        });
    };
    if !nonce(token) {
        return None;
    }
    // It ends its own shell, which has the functions of the core already.
    let mut result = "moke_owner() {\ncase \"$moke_platform\" in\n".to_owned();
    for (of, name, script) in [
        (
            TmuxSystem::Darwin,
            "Darwin",
            include_str!("scripts/darwin_probe.sh"),
        ),
        (TmuxSystem::Linux, "Linux", include_str!("scripts/probe.sh")),
    ] {
        if system.is_none_or(|s| s == of) {
            result += &format!("{name})\n{script}\n;;\n");
        }
    }
    result += "*) printf 'UNKNOWN\\n';;\nesac\n}\n";
    let otherwise = if required { failure } else { "moke_witness=''" };
    result += &format!(
        "moke_witness=$(moke_owner {token}); case \"$moke_witness\" in WITNESS\\|*) :;; *) {otherwise};; esac\n"
    );
    if observation {
        result.push_str(&format!("if [ -n \"$moke_witness\" ]; then printf '__MOKE_TMUX_V1__|OWNER|%s|%s\\n' {} \"${{moke_witness#WITNESS|}}\"; fi\n",quote(token)));
    }
    Some(result)
}

/// Recheck the peer on the independent operation connection.
pub fn guard_peer(
    token: Option<&str>,
    required: bool,
    peer: Option<&str>,
    command: &str,
) -> Option<String> {
    let Some(peer) = peer.filter(|p| boot(p)) else {
        return Some(shell(&format!("{CORE}\nmoke_result UNKNOWN"), &[]));
    };
    let proof = owner(token, required, false, None)?;
    Some(shell(
        &format!(
            r#"{CORE}
moke_boot || {{ moke_result UNKNOWN; exit 0; }}
[ "$moke_boot_id" = '{peer}' ] || {{ moke_result STALE; exit 0; }}
{proof}
moke_restore_locale
{command}"#
        ),
        &[],
    ))
}

// A vanished socket alone is insufficient evidence that the old server died.
fn previous(s: &TmuxWireServer, system: Option<TmuxSystem>) -> String {
    let linux = render(
        include_str!("scripts/prior.sh.in"),
        &[
            ("row", &server_row(s)),
            ("ticks", &s.started_ticks.to_string()),
            ("boot", &s.boot_id),
            ("pid", &s.pid.to_string()),
        ],
    );
    if system == Some(TmuxSystem::Linux) {
        return linux + "\n";
    }
    let darwin = if s.started_ticks >= 0 {
        "moke_prior_gone() { return 2; }".to_owned()
    } else {
        format!(
            r#"moke_prior_gone() {{
    moke_darwin_proc {}
    case "$?" in
        0) [ "$moke_boot_id" = '{boot}' ] || return 2
           [ "$moke_start_ticks" = '{}' ] && return 1
           return 0;;
        2) moke_boot && [ "$moke_boot_id" = '{boot}' ] || return 2; return 0;;
        *) return 2;;
    esac
}}"#,
            s.pid,
            s.started_ticks,
            boot = s.boot_id
        )
    };
    format!("{linux}\nif [ \"$moke_platform\" = Darwin ]; then\n{darwin}\nfi\n")
}

/// Rows of all clients, with their panes and without. Tabs separate the
/// fields: none has one, as an unsafe pane field withdraws the pane, but never
/// the verified client.
fn client_formats() -> [String; 2] {
    let [pid, created, session, tty] = [
        "#{client_pid}",
        "#{client_created}",
        "#{session_id}",
        "#{client_tty}",
    ];
    let client = row(&["CLIENT", pid, created, session, tty]);
    let pane = row(&[
        "CLIENT_PANE",
        pid,
        created,
        session,
        "#{session_created}",
        tty,
        "#{pane_id}",
        "#{pane_title}",
        "#{pane_current_path}",
        "#{?pane_in_mode,1,0}",
        "#{pane_current_command}",
        "#{window_panes}",
    ]);
    [format!("#{{?{},{pane},{client}}}", safe_pane()), client]
}

fn row(fields: &[&str]) -> String {
    format!("__MOKE_TMUX_V1__\t{}", fields.join("\t"))
}

/// Whether what a program can set there has no control character, such as the end of a line.
fn safe_pane() -> String {
    let all = "#{pane_title}#{pane_current_path}#{pane_current_command}";
    format!("#{{==:#{{m:*[[:cntrl:]]*,{all}}},0}}")
}

/// Rows of all sessions with what their current pane is about. The title is
/// left out unless a program gave it: until then it is the name of the host.
fn doing_format() -> String {
    let title = "#{?#{==:#{pane_title},#{host}},,#{=128:pane_title}}";
    let pane = [title, "#{pane_current_path}", "#{pane_current_command}"].join("\t");
    let pane = format!("#{{?{},{pane},\t\t}}", safe_pane());
    row(&["SESSION_PANE", "#{session_id}", "#{session_created}", &pane])
}

pub fn observe(
    request_id: &str,
    token: Option<&str>,
    required: bool,
    path: Option<&str>,
    prior: Option<&TmuxWireServer>,
    system: Option<TmuxSystem>,
) -> Option<String> {
    if !request(request_id) {
        return None;
    }
    let (prior_guard, outcome) = if let Some(s) = prior {
        if !tmux_strong_server(s) || path.is_some_and(|p| p != s.socket_path) {
            return None;
        }
        (
            previous(s, system),
            r#"case "$?" in 0) [ "$moke_server_row" = "$moke_prior_row" ] || { moke_prior_gone || moke_finish UNKNOWN; };; 2) moke_prior_gone || moke_finish UNKNOWN; moke_finish NO_SERVER;; 3) moke_finish UNKNOWN;; 4) moke_finish OUTDATED;; *) moke_finish ERROR;; esac"#,
        )
    } else {
        (
            String::new(),
            r#"case "$?" in 0) :;; 2) moke_finish NO_SERVER;; 3) moke_finish UNKNOWN;; 4) moke_finish OUTDATED;; *) moke_finish ERROR;; esac"#,
        )
    };
    let selected = socket(path.or_else(|| prior.map(|s| s.socket_path.as_str())))?;
    let [panes, clients] = client_formats();
    let body = render(
        include_str!("scripts/observe.sh.in"),
        &[
            ("request", request_id),
            ("owner", &owner(token, required, true, system)?),
            ("prior", &prior_guard),
            ("socket", &selected),
            ("outcome", outcome),
            ("panes", &quote(&panes)),
            ("clients", &quote(&clients)),
            ("doing", &quote(&doing_format())),
            ("tab", "\t"),
        ],
    );
    let core = core(system);
    let term = negotiate(None, true);
    Some(shell(
        &lean(&format!("{core}\n{body}\n{term}\nmoke_finish READY")),
        &[],
    ))
}

pub fn shell_cwd(token: &str) -> Option<String> {
    if !nonce(token) {
        return None;
    }
    let probe = shell(include_str!("scripts/probe.sh"), &[token]);
    let unavailable = r#"printf '__MOKE_TMUX_V1__|SHELL_CWD_BEGIN\n__MOKE_TMUX_V1__|UNAVAILABLE\n__MOKE_TMUX_V1__|SHELL_CWD_END|0\n'; exit 0"#;
    let body = render(
        include_str!("scripts/shell_cwd.sh.in"),
        &[
            ("probe", &probe),
            ("unavailable", unavailable),
            ("nonce", &quote(token)),
        ],
    );
    Some(shell(&body, &[]))
}
