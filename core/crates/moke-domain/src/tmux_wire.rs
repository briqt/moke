// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Parsing of the framed replies of the remote tmux helper scripts. Every frame is
//! all-or-nothing: any malformed, duplicated or contradictory record rejects it.
//! Lengths are UTF-16 code units, matching the limits the scripts were written against.

use std::collections::{HashMap, HashSet};
use std::hash::Hash;

const PREFIX: &str = "__MOKE_TMUX_V1__|";
const FRAME_LIMIT: usize = 2_000_000;
/// Upper bound for pane titles and paths, in UTF-16 code units.
pub const TMUX_TEXT_LIMIT: usize = 4096;
const MAX_SAFE_NEGATIVE: i64 = -9_007_199_254_740_991;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireServer {
    pub pid: i64,
    pub started: i64,
    pub socket_path: String,
    pub boot_id: String,
    pub started_ticks: i64,
    pub socket_device: i64,
    pub socket_inode: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireSession {
    pub id: String,
    pub name: String,
    pub windows: i32,
    pub clients: i32,
    pub created: i64,
    /// What goes on in its current pane, for the eye only: the title that a
    /// program gave it, or else that program, or the directory of a shell.
    pub doing: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireClientId {
    pub pid: i64,
    pub created: i64,
    pub tty: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWirePane {
    pub id: String,
    pub title: String,
    pub path: Option<String>,
    /// The program in the foreground of the pane, when known.
    pub command: Option<String>,
    /// The pane shows a mode (such as scrollback) instead of its program's screen.
    pub in_mode: bool,
    /// Panes in the client's current window.
    pub window_panes: u32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireClient {
    pub identity: TmuxWireClientId,
    pub session_id: String,
    pub session_created: Option<i64>,
    pub pane: Option<TmuxWirePane>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireOwner {
    pub nonce: String,
    pub pid: i64,
    pub uid: i64,
    pub started_ticks: i64,
    pub tty: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TmuxWireKind {
    Ready,
    NoServer,
    NotInstalled,
    /// Older than 2.6.
    Outdated,
    Pending,
    Unknown,
    Error,
    Unsupported,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireObservation {
    pub kind: TmuxWireKind,
    pub owner: Option<TmuxWireOwner>,
    pub server: Option<TmuxWireServer>,
    pub sessions: Vec<TmuxWireSession>,
    pub clients: Vec<TmuxWireClient>,
    pub term: Option<String>,
    pub error: Option<String>,
    pub peer_boot_id: Option<String>,
    pub default_socket_path: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TmuxWireCode {
    Ok,
    Stale,
    Exists,
    Failed,
    Unknown,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxWireOperation {
    pub code: TmuxWireCode,
    /// DETAIL records joined by newlines.
    pub output: String,
    /// Present together with `server`, only for a successful create.
    pub created: Option<TmuxWireSession>,
    pub server: Option<TmuxWireServer>,
}

fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

fn digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

fn uint(s: &str) -> Option<i64> {
    if digits(s) { s.parse().ok() } else { None }
}

fn positive(s: &str) -> Option<i64> {
    uint(s).filter(|v| *v > 0)
}

fn above_one(s: &str) -> Option<i64> {
    positive(s).filter(|v| *v > 1)
}

/// Linux birth ticks are positive; Darwin birth times are negative microseconds.
fn birth(s: &str) -> Option<i64> {
    positive(s).or_else(|| {
        let rest = s.strip_prefix('-')?;
        if !rest.starts_with(|c: char| ('1'..='9').contains(&c)) || !digits(rest) {
            return None;
        }
        s.parse::<i64>()
            .ok()
            .filter(|v| (MAX_SAFE_NEGATIVE..=-1).contains(v))
    })
}

fn charset(s: &str, min: usize, max: usize, allowed: impl Fn(u8) -> bool) -> bool {
    (min..=max).contains(&s.len()) && s.bytes().all(allowed)
}

pub(crate) fn nonce(s: &str) -> bool {
    charset(s, 32, 32, |b| matches!(b, b'a'..=b'f' | b'0'..=b'9'))
}

pub(crate) fn request(s: &str) -> bool {
    charset(s, 1, 96, |b| {
        b.is_ascii_alphanumeric() || b == b'_' || b == b'-'
    })
}

pub(crate) fn boot(s: &str) -> bool {
    let parts: Vec<&str> = s.split('-').collect();
    parts.len() == 5
        && parts
            .iter()
            .zip([8, 4, 4, 4, 12])
            .all(|(p, n)| charset(p, n, n, |b| matches!(b, b'a'..=b'f' | b'0'..=b'9')))
}

pub(crate) fn session_id(s: &str) -> bool {
    s.strip_prefix('$').is_some_and(digits)
}

pub(crate) fn tty(s: &str) -> bool {
    s.strip_prefix("/dev/pts/")
        .or_else(|| s.strip_prefix("/dev/ttys"))
        .is_some_and(digits)
}

pub(crate) fn pane_id(s: &str) -> bool {
    s.strip_prefix('%')
        .is_some_and(|d| digits(d) && d.len() <= 10)
}

pub(crate) fn term(s: &str) -> bool {
    charset(s, 1, 32, |b| {
        b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-')
    })
}

pub(crate) fn text(s: &str) -> bool {
    !s.is_empty() && !s.chars().any(char::is_control)
}

pub(crate) fn name(s: &str) -> bool {
    text(s) && !s.contains([':', '.'])
}

/// Display text from the remote: bounded and free of controls and line separators.
pub fn tmux_safe_text(s: &str, limit: usize) -> bool {
    utf16_len(s) <= limit
        && !s
            .chars()
            .any(|c| c.is_control() || c == '\u{2028}' || c == '\u{2029}')
}

/// Linux TTYs pair with positive birth ticks, Darwin TTYs with negative birth times.
pub fn tmux_birth_matches_tty(birth: i64, tty_path: &str) -> bool {
    tty(tty_path)
        && if birth > 0 {
            tty_path.starts_with("/dev/pts/")
        } else if (MAX_SAFE_NEGATIVE..=-1).contains(&birth) {
            tty_path.starts_with("/dev/ttys")
        } else {
            false
        }
}

fn frame(output: &str, begin: &str, end: &str) -> Option<Vec<String>> {
    if utf16_len(output) > FRAME_LIMIT {
        return None;
    }
    let normalized = output.replace("\r\n", "\n");
    if normalized.chars().any(|c| c.is_control() && c != '\n') {
        return None;
    }
    let lines: Vec<&str> = normalized.split('\n').collect();
    let protocol: Vec<usize> = (0..lines.len())
        .filter(|&i| lines[i].starts_with(PREFIX))
        .collect();
    let (&first, &last) = (protocol.first()?, protocol.last()?);
    if lines[first] != format!("{PREFIX}{begin}") || lines[last] != format!("{PREFIX}{end}") {
        return None;
    }
    if last <= first
        || last == lines.len() - 1
        || lines[first + 1..last]
            .iter()
            .any(|l| !l.starts_with(PREFIX))
    {
        return None;
    }
    Some(
        lines[first + 1..last]
            .iter()
            .map(|l| l[PREFIX.len()..].to_owned())
            .collect(),
    )
}

fn decode_pane_field(value: &str) -> Option<String> {
    let mut decoded = String::with_capacity(value.len());
    let mut chars = value.chars();
    while let Some(c) = chars.next() {
        if c != '%' {
            decoded.push(c);
            continue;
        }
        match (chars.next(), chars.next()) {
            (Some('2'), Some('5')) => decoded.push('%'),
            (Some('7'), Some('C')) => decoded.push('|'),
            _ => return None,
        }
    }
    Some(decoded)
}

fn split_record(row: &str) -> (&str, &str) {
    row.split_once('|').unwrap_or((row, ""))
}

fn server(row: &str) -> Option<TmuxWireServer> {
    let p: Vec<&str> = row.splitn(7, '|').collect();
    if p.len() != 7 || !boot(p[5]) || !text(p[6]) || !p[6].starts_with('/') {
        return None;
    }
    Some(TmuxWireServer {
        pid: above_one(p[0])?,
        started: positive(p[1])?,
        socket_path: p[6].to_owned(),
        boot_id: p[5].to_owned(),
        started_ticks: birth(p[2])?,
        socket_device: uint(p[3])?,
        socket_inode: positive(p[4])?,
    })
}

fn session(row: &str) -> Option<TmuxWireSession> {
    let p: Vec<&str> = row.splitn(5, '|').collect();
    if p.len() != 5 || !session_id(p[0]) || !name(p[4]) {
        return None;
    }
    Some(TmuxWireSession {
        id: p[0].to_owned(),
        name: p[4].to_owned(),
        windows: positive(p[2]).and_then(|v| i32::try_from(v).ok())?,
        clients: uint(p[3]).and_then(|v| i32::try_from(v).ok())?,
        created: positive(p[1])?,
        doing: None,
    })
}

const DOING_LIMIT: usize = 200;
const SHELLS: [&str; 18] = [
    "sh", "ash", "bash", "dash", "ksh", "mksh", "oksh", "pdksh", "yash", "zsh", "fish", "csh",
    "tcsh", "nu", "elvish", "xonsh", "pwsh", "login",
];

/// The session of a row and what goes on in it. The list does not depend on
/// it, so that a field that makes no sense is only left out.
fn doing(row: &str) -> Option<(&str, i64, String)> {
    let p: Vec<&str> = row.split('|').collect();
    let [id, created, title, path, command] = p[..] else {
        return None;
    };
    let field = |value| {
        decode_pane_field(value)
            .map(|text| text.trim().to_owned())
            .filter(|text| !text.is_empty() && tmux_safe_text(text, TMUX_TEXT_LIMIT))
    };
    let program = || {
        let command = field(command)?;
        let name = command.rsplit('/').next()?.trim_start_matches('-');
        (!name.is_empty() && !SHELLS.contains(&name)).then(|| name.to_owned())
    };
    let text = field(title)
        .or_else(program)
        .or_else(|| field(path).filter(|path| path.starts_with('/')))?;
    Some((
        id,
        positive(created)?,
        text.chars().take(DOING_LIMIT).collect(),
    ))
}

fn kind(value: &str) -> Option<TmuxWireKind> {
    use TmuxWireKind::*;
    Some(match value {
        "READY" => Ready,
        "NO_SERVER" => NoServer,
        "NOT_INSTALLED" => NotInstalled,
        "OUTDATED" => Outdated,
        "PENDING" => Pending,
        "UNKNOWN" => Unknown,
        "ERROR" => Error,
        "UNSUPPORTED" => Unsupported,
        _ => return None,
    })
}

fn code(value: &str) -> Option<TmuxWireCode> {
    use TmuxWireCode::*;
    Some(match value {
        "OK" => Ok,
        "STALE" => Stale,
        "EXISTS" => Exists,
        "FAILED" => Failed,
        "UNKNOWN" => Unknown,
        _ => return None,
    })
}

fn distinct<T: Eq + Hash>(values: &[T]) -> bool {
    let mut seen = HashSet::with_capacity(values.len());
    values.iter().all(|v| seen.insert(v))
}

/// The observer's frame for `request_id`. `None` means the frame proves nothing.
pub fn tmux_parse_observation(output: &str, request_id: &str) -> Option<TmuxWireObservation> {
    if !request(request_id) {
        return None;
    }
    let rows = frame(
        output,
        &format!("BEGIN|{request_id}"),
        &format!("END|{request_id}|0"),
    )?;
    let mut kind_seen: Option<TmuxWireKind> = None;
    let mut owner: Option<TmuxWireOwner> = None;
    let mut server_seen: Option<TmuxWireServer> = None;
    let mut peer: Option<String> = None;
    let mut default_socket: Option<String> = None;
    let mut term_seen: Option<String> = None;
    let mut error: Option<String> = None;
    let mut sessions = Vec::new();
    let mut clients = Vec::new();
    let mut doings = HashMap::new();
    for row in &rows {
        // KIND is the final record, including non-READY results.
        if kind_seen.is_some() {
            return None;
        }
        let (key, value) = split_record(row);
        match key {
            "PEER" => {
                if peer.is_some() || !boot(value) {
                    return None;
                }
                peer = Some(value.to_owned());
            }
            "OWNER" => {
                if owner.is_some() {
                    return None;
                }
                let p: Vec<&str> = value.splitn(5, '|').collect();
                if p.len() != 5 || !nonce(p[0]) || !tty(p[4]) {
                    return None;
                }
                let started = birth(p[3])?;
                if !tmux_birth_matches_tty(started, p[4]) {
                    return None;
                }
                owner = Some(TmuxWireOwner {
                    nonce: p[0].to_owned(),
                    pid: above_one(p[1])?,
                    uid: uint(p[2])?,
                    started_ticks: started,
                    tty: p[4].to_owned(),
                });
            }
            "DEFAULT_SOCKET" => {
                if default_socket.is_some() || !text(value) || !value.starts_with('/') {
                    return None;
                }
                default_socket = Some(value.to_owned());
            }
            "SERVER" => {
                if server_seen.is_some() {
                    return None;
                }
                server_seen = Some(server(value)?);
            }
            "SESSION" => sessions.push(session(value)?),
            "SESSION_PANE" => {
                if let Some((id, created, text)) = doing(value) {
                    doings.insert((id.to_owned(), created), text);
                }
            }
            "CLIENT" => {
                let p: Vec<&str> = value.splitn(4, '|').collect();
                if p.len() != 4 || !session_id(p[2]) || !tty(p[3]) {
                    return None;
                }
                clients.push(TmuxWireClient {
                    identity: TmuxWireClientId {
                        pid: above_one(p[0])?,
                        created: positive(p[1])?,
                        tty: p[3].to_owned(),
                    },
                    session_id: p[2].to_owned(),
                    session_created: None,
                    pane: None,
                });
            }
            "CLIENT_PANE" => {
                let p: Vec<&str> = value.split('|').collect();
                if p.len() != 11 || !session_id(p[2]) || !tty(p[4]) || !pane_id(p[5]) {
                    return None;
                }
                let in_mode = match p[8] {
                    "0" => false,
                    "1" => true,
                    _ => return None,
                };
                let identity = TmuxWireClientId {
                    pid: above_one(p[0])?,
                    created: positive(p[1])?,
                    tty: p[4].to_owned(),
                };
                let session_created = positive(p[3])?;
                let window_panes = u32::try_from(positive(p[10])?).ok()?;
                let title = decode_pane_field(p[6])?;
                let path = decode_pane_field(p[7])?;
                let command = decode_pane_field(p[9])?;
                // Unsafe optional content withdraws this pane sample only; the client's
                // witnessed identity and the row's wire syntax remain strict.
                let pane = (tmux_safe_text(&title, TMUX_TEXT_LIMIT)
                    && tmux_safe_text(&path, TMUX_TEXT_LIMIT)
                    && tmux_safe_text(&command, TMUX_TEXT_LIMIT)
                    && (path.is_empty() || path.starts_with('/')))
                .then(|| TmuxWirePane {
                    id: p[5].to_owned(),
                    title,
                    path: (!path.is_empty()).then_some(path),
                    command: (!command.is_empty()).then_some(command),
                    in_mode,
                    window_panes,
                });
                clients.push(TmuxWireClient {
                    identity,
                    session_id: p[2].to_owned(),
                    session_created: Some(session_created),
                    pane,
                });
            }
            "TERM" => {
                if term_seen.is_some() || !term(value) {
                    return None;
                }
                term_seen = Some(value.to_owned());
            }
            "ERROR" => {
                if error.is_some() || !text(value) {
                    return None;
                }
                error = Some(value.to_owned());
            }
            "KIND" => kind_seen = Some(kind(value)?),
            _ => return None,
        }
    }
    let kind_seen = kind_seen?;
    let ready = kind_seen == TmuxWireKind::Ready;
    if ready {
        let s = server_seen.as_ref()?;
        if peer.as_deref() != Some(s.boot_id.as_str()) || sessions.is_empty() {
            return None;
        }
        if clients
            .iter()
            .any(|c| !tmux_birth_matches_tty(s.started_ticks, &c.identity.tty))
            || owner
                .as_ref()
                .is_some_and(|o| (o.started_ticks < 0) != (s.started_ticks < 0))
        {
            return None;
        }
    } else if server_seen.is_some()
        || !sessions.is_empty()
        || !clients.is_empty()
        || term_seen.is_some()
    {
        return None;
    }
    if kind_seen == TmuxWireKind::NoServer && (default_socket.is_none() || peer.is_none()) {
        return None;
    }
    if ready
        && default_socket.as_ref().is_some_and(|d| {
            Some(d.as_str()) != server_seen.as_ref().map(|s| s.socket_path.as_str())
        })
    {
        return None;
    }
    if (owner.is_some() && peer.is_none())
        || (kind_seen == TmuxWireKind::Pending && owner.is_some())
    {
        return None;
    }
    let ids: Vec<&str> = sessions.iter().map(|s| s.id.as_str()).collect();
    let names: Vec<&str> = sessions.iter().map(|s| s.name.as_str()).collect();
    if !distinct(&ids) || !distinct(&names) {
        return None;
    }
    let pids: Vec<i64> = clients.iter().map(|c| c.identity.pid).collect();
    let ttys: Vec<&str> = clients.iter().map(|c| c.identity.tty.as_str()).collect();
    if !distinct(&pids) || !distinct(&ttys) {
        return None;
    }
    // Session ids are distinct here, so each maps to exactly one creation time.
    let created: HashMap<&str, i64> = sessions
        .iter()
        .map(|s| (s.id.as_str(), s.created))
        .collect();
    if clients.iter().any(|c| {
        !created
            .get(c.session_id.as_str())
            .is_some_and(|&session| c.session_created.is_none_or(|client| session == client))
    }) {
        return None;
    }
    // The list may have changed between the two reads, so that some fit none.
    for session in &mut sessions {
        session.doing = doings.remove(&(session.id.clone(), session.created));
    }
    Some(TmuxWireObservation {
        kind: kind_seen,
        owner,
        server: server_seen,
        sessions,
        clients,
        term: term_seen,
        error,
        peer_boot_id: peer,
        default_socket_path: default_socket,
    })
}

/// The reply of a create, rename, detach or kill mutation.
pub fn tmux_parse_operation(output: &str) -> Option<TmuxWireOperation> {
    let rows = frame(output, "OP_BEGIN", "OP_END|0")?;
    let mut code_seen = None;
    let mut server_seen = None;
    let mut created = None;
    let mut details: Vec<String> = Vec::new();
    for row in &rows {
        let (key, value) = split_record(row);
        match key {
            "RESULT" => {
                if code_seen.is_some() {
                    return None;
                }
                code_seen = Some(code(value)?);
            }
            "SERVER" => {
                if server_seen.is_some() {
                    return None;
                }
                server_seen = Some(server(value)?);
            }
            "CREATED" => {
                if created.is_some() {
                    return None;
                }
                created = Some(session(value)?);
            }
            "DETAIL" => {
                if !text(value) {
                    return None;
                }
                details.push(value.to_owned());
            }
            _ => return None,
        }
    }
    let code_seen = code_seen?;
    if server_seen.is_some() != created.is_some()
        || (created.is_some() && code_seen != TmuxWireCode::Ok)
    {
        return None;
    }
    Some(TmuxWireOperation {
        code: code_seen,
        output: details.join("\n"),
        created,
        server: server_seen,
    })
}

/// The witnessed non-tmux shell's directory, only when the owner proof matches.
pub fn tmux_parse_shell_cwd(
    output: &str,
    expected_nonce: &str,
    expected_owner: Option<&TmuxWireOwner>,
) -> Option<String> {
    if !nonce(expected_nonce) {
        return None;
    }
    let rows = frame(output, "SHELL_CWD_BEGIN", "SHELL_CWD_END|0")?;
    let mut owner: Option<TmuxWireOwner> = None;
    let mut path: Option<String> = None;
    for row in &rows {
        if row == "UNAVAILABLE" {
            return None;
        } else if let Some(value) = row.strip_prefix("OWNER|") {
            if owner.is_some() {
                return None;
            }
            let p: Vec<&str> = value.splitn(5, '|').collect();
            if p.len() != 5 || !nonce(p[0]) || !tty(p[4]) {
                return None;
            }
            let started = positive(p[3])?;
            if !tmux_birth_matches_tty(started, p[4]) {
                return None;
            }
            owner = Some(TmuxWireOwner {
                nonce: p[0].to_owned(),
                pid: above_one(p[1])?,
                uid: uint(p[2])?,
                started_ticks: started,
                tty: p[4].to_owned(),
            });
        } else {
            let value = row.strip_prefix("PATH|")?;
            if path.is_some() || !tmux_safe_text(value, TMUX_TEXT_LIMIT) || !value.starts_with('/')
            {
                return None;
            }
            path = Some(value.to_owned());
        }
    }
    let owner = owner?;
    if owner.nonce != expected_nonce || expected_owner.is_some_and(|e| *e != owner) {
        return None;
    }
    path
}
