// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Mouse mode belongs to the session. Wheel bindings are server-wide, so
//! change only exact defaults or historical bindings and verify each write.

use super::{CORE, STALE, condition, frozen, quote, render, shell};
use crate::TmuxSessionRef;

const UNCERTAIN: &str = "moke_result UNKNOWN 'scroll setup not confirmed'; exit 0";
const FORWARD: &str = "#{||:#{pane_in_mode},#{mouse_any_flag}}";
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

fn root(key: &str, arrow: &str, fallback: &str) -> String {
    let action = |count| format!("if -F '#{{alternate_on}}' 'send -N{count} {arrow}' '{fallback}'");
    let binding = |command: &str| {
        format!(r#"bind-key -T root {key} if-shell -F "{FORWARD}" "send -M" "{command}""#)
    };
    let mut earlier = vec![binding(&action(1)), binding(&action(3))];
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
    let command = action(5);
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

pub fn scroll_setup(t: &TmuxSessionRef) -> Option<String> {
    let frozen = frozen(t)?;
    let id = quote(&t.id);
    let setup = render(
        include_str!("scripts/scroll.sh.in"),
        &[
            ("id", &id),
            ("guard", &quote(&condition(t))),
            ("stale", &quote(STALE)),
            (
                "missing",
                &quote(&format!(
                    "can't find session: {}\n\n__MOKE_TMUX_V1__|SCROLL_EXIT|1!",
                    t.id
                )),
            ),
            (
                "show_mouse",
                &quote(&format!("show-options -v -t {id} mouse")),
            ),
            ("set_mouse", &quote(&format!("set-option -t {id} mouse on"))),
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
