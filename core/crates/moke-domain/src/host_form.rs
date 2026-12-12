// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Host editor draft rules: field syntax, the automatic forward-port list, and which
//! error each field shows. Local checks only; nothing here resolves names or connects.

use std::collections::HashSet;

use super::{blank, whitespace};

/// Zero code points of every BMP decimal-digit run the forward-port list accepts
/// (each run holds ten consecutive digits, matching the JVM decimal digit set).
const DIGIT_ZEROS: [u32; 37] = [
    0x0030, 0x0660, 0x06F0, 0x07C0, 0x0966, 0x09E6, 0x0A66, 0x0AE6, 0x0B66, 0x0BE6, 0x0C66, 0x0CE6,
    0x0D66, 0x0DE6, 0x0E50, 0x0ED0, 0x0F20, 0x1040, 0x1090, 0x17E0, 0x1810, 0x1946, 0x19D0, 0x1A80,
    0x1A90, 0x1B50, 0x1BB0, 0x1C40, 0x1C50, 0xA620, 0xA8D0, 0xA900, 0xA9D0, 0xA9F0, 0xAA50, 0xABF0,
    0xFF10,
];

fn decimal_digit(c: char) -> Option<u32> {
    let code = c as u32;
    DIGIT_ZEROS
        .iter()
        .find(|&&zero| (zero..=zero + 9).contains(&code))
        .map(|&zero| code - zero)
}

fn trim(s: &str) -> &str {
    s.trim_matches(whitespace)
}

/// An optional sign followed by decimal digits that fits in an `i32`.
fn int_or_none(s: &str) -> Option<i32> {
    let (negative, digits) = match s.strip_prefix(['+', '-']) {
        Some(rest) if !rest.is_empty() => (s.starts_with('-'), rest),
        Some(_) => return None,
        None => (false, s),
    };
    if digits.is_empty() {
        return None;
    }
    let mut value: i64 = 0;
    for c in digits.chars() {
        value = value * 10 + i64::from(decimal_digit(c)?);
        if value > 1 << 31 {
            return None;
        }
    }
    i32::try_from(if negative { -value } else { value }).ok()
}

/// A port typed into a form: ASCII digits only, within `minimum..=65535`.
pub fn form_port(text: &str, minimum: i32) -> Option<i32> {
    let value = trim(text);
    if value.is_empty() || !value.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    int_or_none(value).filter(|port| (minimum..=65535).contains(port))
}

pub fn form_host(text: &str) -> bool {
    let value = trim(text);
    !value.is_empty()
        && value.len() <= 253
        && !value
            .chars()
            .any(|c| whitespace(c) || matches!(c, '/' | '\\' | '@' | '\0'))
}

pub fn form_username(text: &str) -> bool {
    !(blank(text) || text.chars().any(char::is_control))
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ForwardPorts {
    /// Valid ports in first-seen order without duplicates.
    pub ports: Vec<i32>,
    /// Every rejected token, trimmed, in input order (duplicates kept).
    pub invalid: Vec<String>,
}

/// The ports forwarded after connecting: separated by commas (ASCII or full width) or blanks.
pub fn parse_forward_ports(text: &str) -> ForwardPorts {
    let mut parsed = ForwardPorts {
        ports: Vec::new(),
        invalid: Vec::new(),
    };
    let mut seen = HashSet::new();
    for token in text
        .split([',', '\u{FF0C}', ' ', '\t', '\n'])
        .map(trim)
        .filter(|t| !t.is_empty())
    {
        match int_or_none(token).filter(|p| (1..=65535).contains(p)) {
            Some(port) if seen.insert(port) => parsed.ports.push(port),
            Some(_) => {}
            None => parsed.invalid.push(token.to_owned()),
        }
    }
    parsed
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LoadState {
    Loading,
    Unreadable,
    Ready,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DraftAuth {
    Password,
    Key,
    TailscaleSsh,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DraftNetworkKind {
    Tailscale,
    Proxy,
}

/// The saved host chosen as jump host, as far as the draft needs it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DraftJump {
    pub telnet: bool,
    /// It has a jump host of its own.
    pub chained: bool,
    pub uses_key_store: bool,
    /// Its key reference is set and names a readable key.
    pub key_usable: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DraftNetwork {
    pub kind: DraftNetworkKind,
    pub carries_udp: bool,
}

/// Everything the error rules read. No passwords or key material.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HostDraft {
    pub telnet: bool,
    pub host: String,
    pub port: String,
    pub username: String,
    pub auth: DraftAuth,
    pub key_id: String,
    /// The user picked an authentication option in this edit.
    pub authentication_chosen: bool,
    pub saved_auth: DraftAuth,
    pub saved_key_id: String,
    /// The saved host still carries a non-blank inline private key.
    pub saved_inline_key: bool,
    pub use_mosh: bool,
    pub jump_host_id: String,
    pub network_id: String,
    pub forward_ports: String,
    pub hosts: LoadState,
    pub keys: LoadState,
    pub networks: LoadState,
    /// The key named by `key_id`, if present: whether it is readable.
    pub key_available: Option<bool>,
    pub jump: Option<DraftJump>,
    pub network: Option<DraftNetwork>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HostDraftError {
    HostInvalid,
    PortInvalid,
    UsernameInvalid,
    KeysLoading,
    KeysUnreadable,
    KeyMissing,
    KeyRequired,
    TailnetSshRoute,
    RouteLoading,
    HostsUnreadable,
    JumpMissing,
    JumpChain,
    JumpKeyMissing,
    NetworksLoading,
    NetworksUnreadable,
    NetworkMissing,
    MoshNeedsUdp,
    ForwardPortsInvalid,
}

/// Field slots of [HostDraftCheck::errors], in the order the editor reveals them.
pub const HOST_DRAFT_FIELDS: usize = 7;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HostDraftCheck {
    pub port: Option<i32>,
    /// Keep the saved inline key: the user has not moved off the legacy key.
    pub keep_legacy_inline: bool,
    /// The selected key is gone or unreadable.
    pub key_missing: bool,
    pub forward: ForwardPorts,
    /// Host, port, username, key, jump host, network, forward ports.
    pub errors: Vec<Option<HostDraftError>>,
}

pub fn check_host_draft(d: &HostDraft) -> HostDraftCheck {
    use HostDraftError::*;
    let ssh = !d.telnet;
    let port = form_port(&d.port, 1);
    let key_auth = d.auth == DraftAuth::Key;
    let has_jump = !d.jump_host_id.is_empty();
    let has_network = !d.network_id.is_empty();

    let keep_legacy_inline = ssh
        && ((!d.authentication_chosen && d.key_id == d.saved_key_id && d.auth == d.saved_auth)
            || (key_auth && d.key_id.is_empty()));
    let key_missing =
        ssh && d.keys == LoadState::Ready && !d.key_id.is_empty() && d.key_available != Some(true);
    let jump_missing =
        d.hosts == LoadState::Ready && has_jump && d.jump.as_ref().is_none_or(|j| j.telnet);
    let network_missing =
        d.networks == LoadState::Ready && has_network && d.network.is_none() && !has_jump;
    let mosh_no_udp = ssh
        && d.use_mosh
        && !has_jump
        && d.network
            .as_ref()
            .is_some_and(|n| n.kind == DraftNetworkKind::Proxy && !n.carries_udp);

    let key_error = if d.telnet {
        None
    } else if key_auth && d.keys == LoadState::Loading {
        Some(KeysLoading)
    } else if key_auth && d.keys == LoadState::Unreadable {
        Some(KeysUnreadable)
    } else if key_auth && key_missing {
        Some(KeyMissing)
    } else if key_auth && blank(&d.key_id) && !(keep_legacy_inline && d.saved_inline_key) {
        Some(KeyRequired)
    } else if d.auth == DraftAuth::TailscaleSsh
        && (has_jump
            || d.network.as_ref().map(|n| n.kind) != Some(DraftNetworkKind::Tailscale)
            || port != Some(22))
    {
        Some(TailnetSshRoute)
    } else {
        None
    };

    let jump_needs_key = d
        .jump
        .as_ref()
        .is_some_and(|j| !j.telnet && !j.chained && j.uses_key_store);
    let jump_key_missing = jump_needs_key
        && d.keys == LoadState::Ready
        && d.jump.as_ref().is_some_and(|j| !j.key_usable);
    let jump_error = if has_jump && d.hosts == LoadState::Loading {
        Some(RouteLoading)
    } else if has_jump && d.hosts == LoadState::Unreadable {
        Some(HostsUnreadable)
    } else if jump_missing {
        Some(JumpMissing)
    } else if d.jump.as_ref().is_some_and(|j| j.chained) {
        Some(JumpChain)
    } else if jump_needs_key && d.keys == LoadState::Loading {
        Some(KeysLoading)
    } else if jump_needs_key && d.keys == LoadState::Unreadable {
        Some(KeysUnreadable)
    } else if jump_key_missing {
        Some(JumpKeyMissing)
    } else {
        None
    };

    let network_error = if has_jump {
        None
    } else if has_network && d.networks == LoadState::Loading {
        Some(NetworksLoading)
    } else if has_network && d.networks == LoadState::Unreadable {
        Some(NetworksUnreadable)
    } else if network_missing {
        Some(NetworkMissing)
    } else if mosh_no_udp {
        Some(MoshNeedsUdp)
    } else {
        None
    };

    let mut forward = parse_forward_ports(&d.forward_ports);
    if d.telnet {
        forward.invalid.clear();
    }
    let errors = vec![
        (!form_host(&d.host)).then_some(HostInvalid),
        port.is_none().then_some(PortInvalid),
        (ssh && !form_username(&d.username)).then_some(UsernameInvalid),
        key_error,
        jump_error,
        network_error,
        (!forward.invalid.is_empty()).then_some(ForwardPortsInvalid),
    ];
    debug_assert_eq!(errors.len(), HOST_DRAFT_FIELDS);
    HostDraftCheck {
        port,
        keep_legacy_inline,
        key_missing,
        forward,
        errors,
    }
}
