// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::ForwardEndpoint;
use std::net::{Ipv4Addr, Ipv6Addr};

pub(crate) fn delimiter(c: char) -> bool {
    c.is_whitespace()
        || matches!(c, '<' | '>' | '"' | '\'' | '`' | '‘' | '’' | '“' | '”'
        | '\u{3000}'..='\u{303f}' | '\u{ff00}'..='\u{ffef}')
}

fn unsafe_char(c: char) -> bool {
    c.is_control()
        || matches!(c, '\\' | '\u{061c}' | '\u{200b}'..='\u{200f}'
        | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{2500}'..='\u{257f}'
        // An ellipsis marks text shortened for display.
        | '\u{2026}')
}

/// The inner option is populated only for authorities that support local forwarding.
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
        (addr.is_loopback().then_some("::1"), port)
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
            let addr: Ipv4Addr = host.parse().ok()?;
            match addr.octets() {
                [127, 0, 0, 1] => Some("127.0.0.1"),
                [0, 0, 0, 0] => Some("localhost"),
                _ => None,
            }
        } else {
            host.eq_ignore_ascii_case("localhost")
                .then_some("localhost")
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
    Some(local.map(|host| ForwardEndpoint {
        host: host.into(),
        port,
    }))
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
