// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::ForwardEndpoint;
use std::net::{Ipv4Addr, Ipv6Addr};

pub(crate) fn delimiter(c: char) -> bool {
    c.is_whitespace()
        || matches!(c, '<' | '>' | '"' | '\'' | '`' | '‘' | '’' | '“' | '”'
        | '\u{3000}'..='\u{303f}' | '\u{ff00}'..='\u{ffef}')
}

pub(crate) fn variation_selector(c: char) -> bool {
    matches!(
        c,
        '\u{180b}'..='\u{180d}' | '\u{180f}' | '\u{fe00}'..='\u{fe0f}' | '\u{e0100}'..='\u{e01ef}'
    )
}

pub(crate) fn bidi_control(c: char) -> bool {
    matches!(
        c,
        '\u{061c}' | '\u{200e}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'
    )
}

pub(crate) fn invisible_control(c: char) -> bool {
    bidi_control(c)
        || matches!(
            c,
            '\u{00ad}'
                | '\u{034f}'
                | '\u{0600}'..='\u{0605}'
                | '\u{06dd}'
                | '\u{070f}'
                | '\u{0890}'..='\u{0891}'
                | '\u{08e2}'
                | '\u{115f}'..='\u{1160}'
                | '\u{17b4}'..='\u{17b5}'
                | '\u{180e}'
                | '\u{200b}'..='\u{200d}'
                | '\u{2028}'..='\u{2029}'
                | '\u{2060}'..='\u{206f}'
                | '\u{3164}'
                | '\u{feff}'
                | '\u{ffa0}'
                | '\u{fff0}'..='\u{fffb}'
                | '\u{110bd}'
                | '\u{110cd}'
                | '\u{13430}'..='\u{1343f}'
                | '\u{16fe4}'
                | '\u{1bca0}'..='\u{1bca3}'
                | '\u{1d173}'..='\u{1d17a}'
                | '\u{e0000}'..='\u{e00ff}'
                | '\u{e01f0}'..='\u{e0fff}'
        )
}

fn unsafe_char(c: char) -> bool {
    c.is_control()
        || invisible_control(c)
        || matches!(
            c,
            '\\' | '\u{2500}'
                ..='\u{257f}'
                // An ellipsis marks text shortened for display.
                | '\u{2026}'
        )
}

/// The inner option is populated for every loopback authority: such an address can only be reached through
/// local forwarding, never opened as it is.
pub(crate) fn parse(url: &str) -> Option<Option<ForwardEndpoint>> {
    let (scheme, rest) = url.split_once("://")?;
    let default_port = if scheme.eq_ignore_ascii_case("https") {
        443
    } else if scheme.eq_ignore_ascii_case("http") {
        80
    } else {
        return None;
    };
    if rest.chars().any(|c| unsafe_char(c) || delimiter(c)) || rest.ends_with(":~$") {
        return None;
    }
    let bytes = rest.as_bytes();
    for (i, byte) in bytes.iter().enumerate() {
        if *byte == b'%' && !bytes.get(i + 1..i + 3)?.iter().all(u8::is_ascii_hexdigit) {
            return None;
        }
    }
    let authority = rest.split(['/', '?', '#']).next()?;
    let (local, port) = if let Some(ip) = authority.strip_prefix('[') {
        let (addr, tail) = ip.split_once(']')?;
        let addr: Ipv6Addr = addr.parse().ok()?;
        let port = if tail.is_empty() {
            None
        } else {
            Some(tail.strip_prefix(':')?)
        };
        let local = if addr.is_loopback() {
            Some("::1".to_string())
        } else if addr.is_unspecified() {
            Some("localhost".to_string())
        } else {
            // An IPv4-mapped loopback address reaches this device's own loopback as well.
            addr.to_ipv4_mapped().and_then(ipv4_local)
        };
        (local, port)
    } else {
        let (raw, port) = authority
            .split_once(':')
            .map_or((authority, None), |(h, p)| (h, Some(p)));
        let host = raw.strip_suffix('.').unwrap_or(raw);
        if host.is_empty() || host.len() > 253 {
            return None;
        }
        for label in host.split('.') {
            if label.is_empty()
                || label.len() > 63
                || label.starts_with('-')
                || label.ends_with('-')
                || !label
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'-')
            {
                return None;
            }
        }
        let last = host.rsplit('.').next()?;
        // Browsers also parse legacy short, octal and hexadecimal IPv4 spellings.
        let numeric = last.bytes().all(|b| b.is_ascii_digit())
            || last
                .strip_prefix("0x")
                .or_else(|| last.strip_prefix("0X"))
                .is_some_and(|s| s.bytes().all(|b| b.is_ascii_hexdigit()));
        let local = if numeric {
            // Short, octal and hexadecimal spellings are refused here.
            ipv4_local(host.parse().ok()?)
        } else {
            // Browsers resolve every name under `localhost` to the device itself.
            let lower = host.to_ascii_lowercase();
            (lower == "localhost" || lower.ends_with(".localhost")).then(|| "localhost".to_string())
        };
        (local, port)
    };
    let port = match port {
        Some(s) if !s.is_empty() && s.bytes().all(|c| c.is_ascii_digit()) => {
            s.parse::<u16>().ok().filter(|p| *p != 0)?
        }
        Some(_) => return None,
        None => default_port,
    };
    Some(local.map(|host| ForwardEndpoint { host, port }))
}

/// The remote target for an IPv4 address the phone's browser would resolve to the phone itself: the whole
/// loopback block, and the unspecified address.
fn ipv4_local(addr: Ipv4Addr) -> Option<String> {
    if addr.is_loopback() {
        Some(addr.to_string())
    } else if addr.is_unspecified() {
        Some("localhost".into())
    } else {
        None
    }
}

pub fn forward_endpoint(url: &str) -> Option<ForwardEndpoint> {
    parse(url).flatten()
}

pub(crate) fn trim_end(token: &str) -> &str {
    let mut round = 0i32;
    let mut square = 0i32;
    for b in token.bytes() {
        match b {
            b'(' => round += 1,
            b')' => round -= 1,
            b'[' => square += 1,
            b']' => square -= 1,
            _ => {}
        }
    }
    token.trim_end_matches(|c| match c {
        ')' if round < 0 => {
            round += 1;
            true
        }
        ']' if square < 0 => {
            square += 1;
            true
        }
        '.' | ',' | ';' | ':' | '!' | '?' => true,
        _ => false,
    })
}

/// Whether the address shows where its host and port end: a path, query or fragment follows them.
pub(crate) fn authority_ends(url: &str) -> bool {
    url.split_once("://")
        .is_some_and(|(_, rest)| rest.contains(['/', '?', '#']))
}

/// Whether the address ends right after its host (with no port, path, query or fragment), so a
/// trailing `:` glued onto it may be the start of a cut port.
pub(crate) fn host_only(url: &str) -> bool {
    let Some((_, rest)) = url.split_once("://") else {
        return false;
    };
    if rest.contains(['/', '?', '#']) {
        return false;
    }
    match rest.strip_prefix('[') {
        Some(v6) => v6.split_once(']').is_some_and(|(_, tail)| tail.is_empty()),
        None => !rest.contains(':'),
    }
}

/// Dots that a browser reads as label separators inside a host name.
pub(crate) fn host_dot(c: char) -> bool {
    matches!(c, '\u{3002}' | '\u{ff0e}' | '\u{ff61}')
}

/// `http` or `https` in any letter case.
pub(crate) fn web_scheme(scheme: &str) -> bool {
    scheme.eq_ignore_ascii_case("http") || scheme.eq_ignore_ascii_case("https")
}
