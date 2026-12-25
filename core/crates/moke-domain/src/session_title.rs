// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Session title and close-target policy. Titles combine independent user overrides with
//! automatic values (a confirmed tmux session name, a verified pane title or a terminal
//! title); the close confirmation is frozen from witnessed tmux identity, never from a title.

use crate::{
    TmuxBinding, TmuxScope, TmuxSelection, TmuxSnapshot, TmuxWireSession, blank,
    tmux_binding_confirmed, tmux_safe_text, tmux_server_witnessed, whitespace,
};
use std::collections::{HashMap, HashSet};

/// Limit for one title, in UTF-16 code units.
pub const SESSION_TITLE_LIMIT: usize = 4096;

const SEPARATOR: &str = " · ";

/// The fields of a session's tmux presence that title and close decisions read.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SessionTmuxPresence {
    Pending,
    Shell,
    Attached {
        binding: TmuxBinding,
    },
    Unknown,
    Ended {
        last_binding: Option<TmuxBinding>,
        remote_ended: bool,
    },
}

/// The parts of a session's tmux state that title and close decisions read.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionTmuxState {
    pub snapshot: Option<TmuxSnapshot>,
    pub presence: SessionTmuxPresence,
    pub last_binding: Option<TmuxBinding>,
    pub sessions: Vec<TmuxWireSession>,
    pub restore_missing: bool,
    pub target_changed: bool,
    /// What the server answered last is that it has no tmux and that none runs there.
    pub not_installed: bool,
    /// Whether the control channel is ready to mutate remote tmux state right now.
    pub can_manage: bool,
}

impl SessionTmuxState {
    fn current_binding(&self) -> Option<&TmuxBinding> {
        match &self.presence {
            SessionTmuxPresence::Attached { binding } => Some(binding),
            _ => None,
        }
    }

    fn ended(&self) -> Option<(Option<&TmuxBinding>, bool)> {
        match &self.presence {
            SessionTmuxPresence::Ended {
                last_binding,
                remote_ended,
            } => Some((last_binding.as_ref(), *remote_ended)),
            _ => None,
        }
    }

    fn remote_ended(&self) -> bool {
        self.ended().is_some_and(|(_, remote)| remote)
    }

    /// Nothing is known of a tmux in this terminal, and there may be one.
    fn may_have_tmux(&self) -> bool {
        !self.not_installed
            && matches!(
                self.presence,
                SessionTmuxPresence::Pending | SessionTmuxPresence::Unknown
            )
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionTitleOverrides {
    pub prefix: Option<String>,
    pub title: Option<String>,
}

/// One live session as the title list sees it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionTitleEntry {
    pub target_stamp: String,
    pub custom_prefix: Option<String>,
    pub custom_title: Option<String>,
    pub automatic_prefix: String,
    pub automatic_title: String,
    pub copy_mark: Option<String>,
}

/// The decision part of a frozen close confirmation.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionCloseDecision {
    pub selection: Option<TmuxSelection>,
    pub other_clients: i32,
    pub unknown: bool,
}

/// User preference for closing a session attached to a remote tmux session.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum RemoteCloseAction {
    #[default]
    Ask,
    Disconnect,
    End,
}

/// What closing a session should do right now, given the witnessed tmux state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SessionCloseAction {
    /// Close the local session immediately without showing a dialog.
    Close,
    /// Show the close dialog and wait for the user to choose.
    Ask,
    /// Open the close dialog in working state and end the verified remote session immediately.
    EndRemote,
}

fn trim(s: &str) -> &str {
    s.trim_matches(whitespace)
}

/// Terminal-safe single-line text: no controls or line/paragraph separators, within `limit`
/// UTF-16 units.
pub fn session_safe_text(value: &str, limit: usize) -> bool {
    tmux_safe_text(value, limit)
}

/// A user override is trimmed; a blank one restores the automatic value.
pub fn session_user_value(value: Option<&str>) -> Option<String> {
    value.map(trim).filter(|v| !blank(v)).map(str::to_owned)
}

/// Overrides follow a copy only to the same configured target and network incarnation.
pub fn session_same_target(
    source: Option<&TmuxScope>,
    target: &TmuxScope,
    source_target_changed: bool,
) -> bool {
    !source_target_changed
        && source.is_some_and(|s| {
            s.target_stamp == target.target_stamp && s.network_epoch == target.network_epoch
        })
}

pub fn session_inherit_titles(
    source: Option<&SessionTitleOverrides>,
    same_target: bool,
) -> SessionTitleOverrides {
    match source {
        Some(source) if same_target => SessionTitleOverrides {
            prefix: session_user_value(source.prefix.as_deref()),
            title: session_user_value(source.title.as_deref()),
        },
        _ => SessionTitleOverrides {
            prefix: None,
            title: None,
        },
    }
}

// `^(?:\[mosh][\s.·]*)+` with Unicode-aware case folding: the long s folds to `s`, and `\s`
// is the ASCII set.
fn strip_mosh_prefix(raw: &str) -> &str {
    fn tag(s: &str) -> Option<&str> {
        let mut chars = s.char_indices();
        let mut next = |ok: fn(char) -> bool| chars.next().filter(|&(_, c)| ok(c));
        next(|c| c == '[')?;
        next(|c| matches!(c, 'm' | 'M'))?;
        next(|c| matches!(c, 'o' | 'O'))?;
        next(|c| matches!(c, 's' | 'S' | '\u{17f}'))?;
        next(|c| matches!(c, 'h' | 'H'))?;
        let (end, _) = next(|c| c == ']')?;
        Some(&s[end + 1..])
    }
    let mut rest = raw;
    while let Some(after) = tag(rest) {
        rest = after.trim_start_matches(|c| {
            matches!(c, ' ' | '\t' | '\n' | '\u{b}' | '\u{c}' | '\r' | '.' | '·')
        });
    }
    rest
}

/// A terminal title, without the mosh client's own prefixes; empty when it is not safe text.
pub fn session_osc_title(use_mosh: bool, raw: &str) -> String {
    let title = trim(if use_mosh {
        strip_mosh_prefix(raw)
    } else {
        raw
    });
    if session_safe_text(title, SESSION_TITLE_LIMIT) {
        title.to_owned()
    } else {
        String::new()
    }
}

fn confirmed_binding<'a>(
    scope: &TmuxScope,
    state: &'a SessionTmuxState,
) -> Option<&'a TmuxBinding> {
    let binding = state.current_binding()?;
    let snapshot = state.snapshot.as_ref()?;
    (binding.scope == *scope
        && snapshot.scope == *scope
        && snapshot.verified
        && tmux_binding_confirmed(&snapshot.observation, binding))
    .then_some(binding)
}

/// The tmux session name shown before the title: only a binding the current frame still
/// confirms, or the last binding of an ended session on a witnessed server.
pub fn session_automatic_prefix(
    scope: &TmuxScope,
    state: &SessionTmuxState,
    alive: bool,
) -> String {
    if state.target_changed {
        return String::new();
    }
    if let Some((Some(ended), _)) = state.ended()
        && ended.scope == *scope
        && tmux_server_witnessed(&ended.session.server)
    {
        return ended.session.name.clone();
    }
    if !alive {
        return String::new();
    }
    confirmed_binding(scope, state)
        .map(|b| b.session.name.clone())
        .unwrap_or_default()
}

/// The title shown when no pane or terminal title is available.
pub fn session_title_fallback(host_label: &str, directory: Option<(&str, &str)>) -> String {
    match directory {
        Some((label, path)) => format!("{label} {path}"),
        None => host_label.to_owned(),
    }
}

/// A verified pane title wins over the terminal title; `None` means the fallback is shown.
pub fn session_automatic_title(
    use_mosh: bool,
    pane_title: Option<&str>,
    osc: &str,
) -> Option<String> {
    match pane_title {
        Some(pane) => {
            (!blank(pane) && session_safe_text(pane, SESSION_TITLE_LIMIT)).then(|| pane.to_owned())
        }
        None => Some(session_osc_title(use_mosh, osc)).filter(|t| !t.is_empty()),
    }
}

/// A user title is never decorated; a colliding automatic title carries the copy mark.
pub fn session_main_title(
    automatic: &str,
    custom: Option<&str>,
    mark: Option<&str>,
    has_collision: bool,
) -> String {
    if let Some(custom) = session_user_value(custom) {
        return custom;
    }
    match mark {
        Some(mark) if has_collision && !blank(mark) => format!("{automatic} {mark}"),
        _ => automatic.to_owned(),
    }
}

pub fn session_display_title(
    prefix: Option<&str>,
    title: Option<&str>,
    automatic_prefix: &str,
    automatic_title: &str,
    mark: Option<&str>,
    has_collision: bool,
) -> String {
    let actual = session_user_value(prefix).unwrap_or_else(|| automatic_prefix.to_owned());
    let main = session_main_title(automatic_title, title, mark, has_collision);
    if actual.is_empty() {
        main
    } else {
        format!("{actual}{SEPARATOR}{main}")
    }
}

/// Display titles for every live session. Sessions of one target whose main titles are equal
/// collide; only their automatic titles take the copy mark.
pub fn session_display_titles(entries: &[SessionTitleEntry]) -> Vec<String> {
    let mut counts: HashMap<(&str, String), usize> = HashMap::new();
    for e in entries {
        let main = session_user_value(e.custom_title.as_deref())
            .unwrap_or_else(|| e.automatic_title.clone());
        *counts.entry((e.target_stamp.as_str(), main)).or_default() += 1;
    }
    entries
        .iter()
        .map(|e| {
            let key = (e.target_stamp.as_str(), e.automatic_title.clone());
            session_display_title(
                e.custom_prefix.as_deref(),
                e.custom_title.as_deref(),
                &e.automatic_prefix,
                &e.automatic_title,
                e.copy_mark.as_deref(),
                counts.get(&key).copied().unwrap_or(0) > 1,
            )
        })
        .collect()
}

/// The smallest unused `(n)` mark, n ≥ 2, among the given marks of one host.
pub fn session_next_copy_mark<'a>(marks: impl IntoIterator<Item = Option<&'a str>>) -> String {
    let used: HashSet<i32> = marks
        .into_iter()
        .flatten()
        .filter_map(|mark| {
            let inner = if mark.len() >= 2 && mark.starts_with('(') && mark.ends_with(')') {
                &mark[1..mark.len() - 1]
            } else {
                mark
            };
            inner.parse::<i32>().ok()
        })
        .collect();
    let mut number = 2;
    while used.contains(&number) {
        number += 1;
    }
    format!("({number})")
}

/// The editor preview: trimmed values, automatic ones where a field is blank, no empty part.
pub fn session_title_preview(
    prefix: &str,
    title: &str,
    automatic_prefix: &str,
    automatic_title: &str,
) -> String {
    fn pick<'a>(user: &'a str, automatic: &'a str) -> &'a str {
        let user = trim(user);
        if user.is_empty() {
            trim(automatic)
        } else {
            user
        }
    }
    [pick(prefix, automatic_prefix), pick(title, automatic_title)]
        .into_iter()
        .filter(|part| !part.is_empty())
        .collect::<Vec<_>>()
        .join(SEPARATOR)
}

/// A row is current only for the witnessed binding in the same scope and server.
pub fn tmux_is_current_row(state: &SessionTmuxState, row: &TmuxWireSession) -> bool {
    let (Some(binding), Some(snapshot)) = (state.current_binding(), state.snapshot.as_ref()) else {
        return false;
    };
    snapshot.scope == binding.scope
        && snapshot.observation.server.as_ref() == Some(&binding.session.server)
        && binding.session.id == row.id
        && binding.session.created == row.created
}

/// The current binding as a selection, only when the verified snapshot lists exactly it.
pub fn tmux_current_selection(state: &SessionTmuxState) -> Option<TmuxSelection> {
    let snapshot = state.snapshot.as_ref()?;
    let server = snapshot.observation.server.as_ref()?;
    if !snapshot.verified || !tmux_server_witnessed(server) {
        return None;
    }
    let binding = state.current_binding()?;
    let mut rows = state
        .sessions
        .iter()
        .filter(|r| tmux_is_current_row(state, r));
    let row = rows.next()?;
    if rows.next().is_some() {
        return None;
    }
    // The snapshot itself must list the row's object.
    if !snapshot
        .observation
        .sessions
        .iter()
        .any(|s| s.id == row.id && s.created == row.created)
    {
        return None;
    }
    let session = crate::TmuxSessionRef {
        server: server.clone(),
        id: row.id.clone(),
        created: row.created,
        name: row.name.clone(),
    };
    let expected_client =
        crate::tmux_same_object(&binding.session, &session).then(|| binding.client.clone());
    let selection = TmuxSelection {
        scope: snapshot.scope.clone(),
        generation: snapshot.generation,
        session,
        expected_client,
    };
    (selection.scope == binding.scope
        && selection.session == binding.session
        && selection.expected_client.as_ref() == Some(&binding.client))
    .then_some(selection)
}

fn has_close_context(state: &SessionTmuxState) -> bool {
    state.current_binding().is_some()
        || state.last_binding.is_some()
        || state
            .ended()
            .is_some_and(|(last, remote)| last.is_some() || remote)
        || state.restore_missing
        || state.target_changed
}

/// Frozen when a close is requested; later refreshes never retarget its destructive action.
pub fn session_close_target(
    state: &SessionTmuxState,
    observe_current: bool,
) -> SessionCloseDecision {
    let selection = tmux_current_selection(state);
    let other_clients = selection.as_ref().map_or(0, |selected| {
        let clients = state
            .sessions
            .iter()
            .find(|s| s.id == selected.session.id && s.created == selected.session.created)
            .map_or(0, |s| s.clients);
        clients.wrapping_sub(1).max(0)
    });
    let unknown = selection.is_none()
        && !state.restore_missing
        && !state.remote_ended()
        && (has_close_context(state) || (observe_current && state.may_have_tmux()));
    SessionCloseDecision {
        selection,
        other_clients,
        unknown,
    }
}

/// Decides what closing a session does right now:
/// - Plain sessions follow `confirm_close` when alive, and close directly when ended.
/// - Remote tmux sessions follow `remote_close`, except:
///   - When remote state cannot be confirmed while alive, always ask.
///   - When `End` is chosen while other clients are attached, or the control channel cannot manage
///     the target (or the host target changed), ask instead of ending blindly.
///   - When already disconnected (`!alive`), `Disconnect` closes directly while `Ask` and `End` ask.
pub fn session_close_action(
    state: &SessionTmuxState,
    confirm_close: bool,
    remote_close: RemoteCloseAction,
    observe_current: bool,
    alive: bool,
) -> SessionCloseAction {
    if !alive {
        return if has_close_context(state) {
            match remote_close {
                RemoteCloseAction::Disconnect => SessionCloseAction::Close,
                RemoteCloseAction::Ask | RemoteCloseAction::End => SessionCloseAction::Ask,
            }
        } else {
            SessionCloseAction::Close
        };
    }
    if !has_close_context(state) && !(observe_current && state.may_have_tmux()) {
        return if confirm_close {
            SessionCloseAction::Ask
        } else {
            SessionCloseAction::Close
        };
    }
    let decision = session_close_target(state, observe_current);
    if decision.unknown {
        return SessionCloseAction::Ask;
    }
    match remote_close {
        RemoteCloseAction::Ask => SessionCloseAction::Ask,
        RemoteCloseAction::Disconnect => SessionCloseAction::Close,
        RemoteCloseAction::End => {
            if decision.selection.is_some()
                && decision.other_clients == 0
                && state.can_manage
                && !state.target_changed
            {
                SessionCloseAction::EndRemote
            } else {
                SessionCloseAction::Ask
            }
        }
    }
}

/// A plain terminal's close dialog does not show a stale tmux message.
pub fn session_close_hides_message(
    state: &SessionTmuxState,
    has_selection: bool,
    unknown: bool,
    observe_current: bool,
) -> bool {
    (!observe_current || state.not_installed)
        && !has_close_context(state)
        && !has_selection
        && !unknown
}

pub fn session_should_poll_tmux(
    observe_current: bool,
    panel_open: bool,
    close_unknown: bool,
) -> bool {
    observe_current || panel_open || close_unknown
}
