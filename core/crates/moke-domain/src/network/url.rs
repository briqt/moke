// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Control server addresses. Stored identities and tmux target stamps were
//! built from the RFC 2396 grammar of the platform URI parser, with its
//! deviations: IPv6 literals with a scope, an empty authority before a path,
//! visible non-ASCII characters, and a registry authority without a host when
//! the authority is not a valid server. This parser accepts and splits exactly
//! the same inputs, so an address it cannot parse never becomes a host.

use crate::whitespace;
use std::fmt::Write;

/// The longest control server address a form accepts, in UTF-8 bytes.
pub const CONTROL_URL_BYTES: usize = 4096;

/// The raw components of a parsed URI. `port` is -1 when absent; `path` is
/// `None` only for an opaque URI such as `scheme:rest`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Uri {
    pub scheme: Option<String>,
    pub user_info: Option<String>,
    pub host: Option<String>,
    pub port: i32,
    pub authority: Option<String>,
    pub path: Option<String>,
    pub query: Option<String>,
    pub fragment: Option<String>,
}

/// Parses `input` as it is, without trimming. `None` for a syntax error.
pub fn parse(input: &str) -> Option<Uri> {
    let mut parser = Parser {
        s: input,
        b: input.as_bytes(),
        uri: Uri {
            port: -1,
            ..Uri::default()
        },
    };
    parser.parse().ok()?;
    Some(parser.uri)
}

/// The form an identity is compared by: scheme and host in lowercase except
/// an IPv6 scope, no default port, no lone root path; path and query keep
/// their escapes. Anything without a scheme and a host stays as typed, trimmed.
pub fn normalize(raw: &str) -> String {
    let trimmed = raw.trim_matches(whitespace);
    let Some(uri) = parse(trimmed) else {
        return trimmed.to_owned();
    };
    let (Some(scheme), Some(host), Some(path)) = (&uri.scheme, &uri.host, &uri.path) else {
        return trimmed.to_owned();
    };
    let scheme = scheme.to_ascii_lowercase();
    let mut out = format!("{scheme}://{}", crate::identity::address(host));
    if !matches!(
        (scheme.as_str(), uri.port),
        (_, -1) | ("https", 443) | ("http", 80)
    ) {
        write!(out, ":{}", uri.port).unwrap();
    }
    if path != "/" {
        out.push_str(path);
    }
    if let Some(query) = &uri.query {
        out.push('?');
        out.push_str(query);
    }
    out
}

/// Whether a form accepts this control server address: an `https` server
/// with a host, without user information, query or fragment, and a port that
/// is absent or between 1 and 65535 and not left empty after the colon.
pub fn valid(text: &str) -> bool {
    let value = text.trim_matches(whitespace);
    if value.len() > CONTROL_URL_BYTES {
        return false;
    }
    let Some(uri) = parse(value) else {
        return false;
    };
    uri.scheme.as_deref() == Some("https")
        && uri.host.as_deref().is_some_and(|host| !host.is_empty())
        && uri.user_info.is_none()
        && uri.query.is_none()
        && uri.fragment.is_none()
        && (uri.port == -1 || (1..=65535).contains(&uri.port))
        && !uri.authority.as_deref().unwrap_or("").ends_with(':')
}

// ASCII classes from RFC 2396. Bit 0 never matches a character (NUL is never
// allowed); in a class it means escapes and visible non-ASCII are allowed too.
const fn class(chars: &str) -> u128 {
    let b = chars.as_bytes();
    let mut mask = 0;
    let mut i = 0;
    while i < b.len() {
        mask |= 1 << b[i];
        i += 1;
    }
    mask
}

const ESCAPED: u128 = 1;
const DIGIT: u128 = class("0123456789");
const ALPHA: u128 = class("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ");
const ALPHANUM: u128 = DIGIT | ALPHA;
const HEX: u128 = DIGIT | class("abcdefABCDEF");
const UNRESERVED: u128 = ALPHANUM | class("-_.!~*'()");
const URIC: u128 = class(";/?:@&=+$,[]") | UNRESERVED | ESCAPED;
const PATH: u128 = UNRESERVED | ESCAPED | class(":@&=+$,;/");
const DASH: u128 = class("-");
const USER_INFO: u128 = UNRESERVED | ESCAPED | class(";:&=+$,");
const REG_NAME: u128 = UNRESERVED | ESCAPED | class("$,;:@&=+");
const SERVER: u128 = USER_INFO | ALPHANUM | DASH | class(".:@[]");
const SERVER_PERCENT: u128 = SERVER | class("%");
const SCHEME: u128 = ALPHA | DIGIT | class("+-.");
const SCOPE_ID: u128 = ALPHANUM | class("_.");

fn matches(c: char, class: u128) -> bool {
    c != '\0' && (c as u32) < 128 && class & (1 << c as u32) != 0
}

// Unicode space separators (Zs, Zl, Zp) and ISO controls are never allowed unescaped.
fn space_or_control(c: char) -> bool {
    matches!(
        c,
        '\0'..='\u{1f}'
            | '\u{7f}'..='\u{9f}'
            | ' '
            | '\u{a0}'
            | '\u{1680}'
            | '\u{2000}'..='\u{200a}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{202f}'
            | '\u{205f}'
            | '\u{3000}'
    )
}

type Parsed<T> = Result<T, ()>;

// Positions are byte offsets. Every delimiter is ASCII, so a range never
// splits a character.
struct Parser<'a> {
    s: &'a str,
    b: &'a [u8],
    uri: Uri,
}

impl Parser<'_> {
    fn char_at(&self, p: usize) -> char {
        self.s[p..].chars().next().unwrap()
    }

    fn at(&self, p: usize, n: usize, c: u8) -> bool {
        p < n && self.b[p] == c
    }

    fn at_pair(&self, p: usize, n: usize, c: u8) -> bool {
        self.at(p, n, c) && self.at(p + 1, n, c)
    }

    fn skip(&self, p: usize, n: usize, c: u8) -> usize {
        if self.at(p, n, c) { p + 1 } else { p }
    }

    // The first position in [start, n) holding one of `stop`, or n.
    fn until(&self, start: usize, n: usize, stop: &[u8]) -> usize {
        (start..n).find(|&p| stop.contains(&self.b[p])).unwrap_or(n)
    }

    fn sub(&self, start: usize, end: usize) -> Option<String> {
        Some(self.s[start..end].to_owned())
    }

    fn escape(&self, p: usize, n: usize, c: char) -> Parsed<usize> {
        if c == '%' {
            let hex = |i: usize| i < n && matches(self.b[i] as char, HEX);
            return if hex(p + 1) && hex(p + 2) {
                Ok(p + 3)
            } else {
                Err(())
            };
        }
        Ok(if c as u32 > 128 && !space_or_control(c) {
            p + c.len_utf8()
        } else {
            p
        })
    }

    fn scan(&self, start: usize, n: usize, class: u128) -> Parsed<usize> {
        let mut p = start;
        while p < n {
            let c = self.char_at(p);
            if matches(c, class) {
                p += 1;
                continue;
            }
            if class & ESCAPED != 0 {
                let q = self.escape(p, n, c)?;
                if q > p {
                    p = q;
                    continue;
                }
            }
            break;
        }
        Ok(p)
    }

    fn check(&self, start: usize, end: usize, class: u128) -> Parsed<()> {
        if start < end && self.scan(start, end, class)? < end {
            return Err(());
        }
        Ok(())
    }

    // [scheme:]scheme-specific-part[#fragment]
    fn parse(&mut self) -> Parsed<()> {
        let n = self.b.len();
        let colon = self.until(0, n, b"/?#:");
        let mut p = if self.at(colon, n, b':') {
            if colon == 0 {
                return Err(());
            }
            self.check(0, 1, ALPHA)?;
            self.check(1, colon, SCHEME)?;
            self.uri.scheme = self.sub(0, colon);
            let p = colon + 1;
            if self.at(p, n, b'/') {
                self.hierarchical(p, n)?
            } else {
                let q = self.until(p, n, b"#");
                if q <= p {
                    return Err(());
                }
                self.check(p, q, URIC)?;
                q
            }
        } else {
            self.hierarchical(0, n)?
        };
        if self.at(p, n, b'#') {
            self.check(p + 1, n, URIC)?;
            self.uri.fragment = self.sub(p + 1, n);
            p = n;
        }
        if p < n { Err(()) } else { Ok(()) }
    }

    // [//authority]path[?query]; an empty authority is allowed before a path,
    // a query or a fragment.
    fn hierarchical(&mut self, start: usize, n: usize) -> Parsed<usize> {
        let mut p = start;
        if self.at_pair(p, n, b'/') {
            p += 2;
            let q = self.until(p, n, b"/?#");
            if q > p {
                p = self.authority(p, q)?;
            } else if q >= n {
                return Err(());
            }
        }
        let q = self.until(p, n, b"?#");
        self.check(p, q, PATH)?;
        self.uri.path = self.sub(p, q);
        p = q;
        if self.at(p, n, b'?') {
            p += 1;
            let q = self.until(p, n, b"#");
            self.check(p, q, URIC)?;
            self.uri.query = self.sub(p, q);
            p = q;
        }
        Ok(p)
    }

    // A server authority when the whole of it parses as one, otherwise a
    // registry name without a host.
    fn authority(&mut self, p: usize, n: usize) -> Parsed<usize> {
        // The platform parser admits '%' unless the authority starts with ']'.
        let server_class = if self.until(p, n, b"]") > p {
            SERVER_PERCENT
        } else {
            SERVER
        };
        let server_chars = self.scan(p, n, server_class)? == n;
        let reg_chars = self.scan(p, n, REG_NAME)? == n;
        if server_chars && self.server(p, n, reg_chars) == Ok(n) {
            self.uri.authority = self.sub(p, n);
            return Ok(n);
        }
        self.uri.user_info = None;
        self.uri.host = None;
        self.uri.port = -1;
        if !reg_chars {
            return Err(());
        }
        self.uri.authority = self.sub(p, n);
        Ok(n)
    }

    // [userinfo@]host[:port]. With `lenient`, a host followed by anything
    // other than a port returns where it stopped instead of failing.
    fn server(&mut self, start: usize, n: usize, lenient: bool) -> Parsed<usize> {
        let mut p = start;
        let at_sign = self.until(p, n, b"@");
        if at_sign < n {
            self.check(p, at_sign, USER_INFO)?;
            self.uri.user_info = self.sub(p, at_sign);
            p = at_sign + 1;
        }
        if self.at(p, n, b'[') {
            p += 1;
            let q = self.until(p, n, b"]");
            if q <= p || q >= n {
                return Err(());
            }
            let scope = self.until(p, q, b"%");
            if scope > p && scope < q {
                ipv6(&self.s[p..scope])?;
                if scope + 1 == q {
                    return Err(());
                }
                self.check(scope + 1, q, SCOPE_ID)?;
            } else {
                ipv6(&self.s[p..q])?;
            }
            self.uri.host = self.sub(p - 1, q + 1);
            p = q + 1;
        } else {
            p = match self.ipv4_host(p, n) {
                Some(q) => q,
                None => self.hostname(p, n, lenient)?,
            };
        }
        if self.at(p, n, b':') {
            p += 1;
            if p < n {
                self.check(p, n, DIGIT)?;
                self.uri.port = self.s[p..n].parse().map_err(|_| ())?;
                p = n;
            }
        } else if p < n && lenient {
            return Ok(p);
        }
        if p < n { Err(()) } else { Ok(p) }
    }

    // An IPv4 address that is the whole host or is followed by a port.
    fn ipv4_host(&mut self, start: usize, n: usize) -> Option<usize> {
        let p = ipv4(&self.s[start..n], false).ok()?? + start;
        if p < n && self.b[p] != b':' {
            return None;
        }
        self.uri.host = self.sub(start, p);
        Some(p)
    }

    // Dot-separated labels of letters, digits and inner dashes; the last
    // label of a dotted name starts with a letter.
    fn hostname(&mut self, start: usize, n: usize, lenient: bool) -> Parsed<usize> {
        let mut p = start;
        let mut last = None;
        loop {
            let q = self.scan(p, n, ALPHANUM)?;
            if q <= p {
                break;
            }
            last = Some(p);
            p = q;
            let q = self.scan(p, n, ALPHANUM | DASH)?;
            if q > p {
                if self.b[q - 1] == b'-' {
                    return Err(());
                }
                p = q;
            }
            let q = self.skip(p, n, b'.');
            if q <= p {
                break;
            }
            p = q;
            if p >= n {
                break;
            }
        }
        if p < n && !self.at(p, n, b':') {
            return if lenient { Ok(p) } else { Err(()) };
        }
        let last = last.ok_or(())?;
        if last > start && !matches(self.b[last] as char, ALPHA) {
            return Err(());
        }
        self.uri.host = self.sub(start, p);
        Ok(p)
    }
}

// Decimal digits and dots at the start of `s` read as four bytes. With
// `whole`, they must be all of `s` and anything else fails; otherwise
// `Ok(None)` means `s` does not start with an address.
fn ipv4(s: &str, whole: bool) -> Parsed<Option<usize>> {
    let b = s.as_bytes();
    let run = b
        .iter()
        .position(|c| !c.is_ascii_digit() && *c != b'.')
        .unwrap_or(b.len());
    if run == 0 || (whole && run != b.len()) {
        return Ok(None);
    }
    let fail = if whole { Err(()) } else { Ok(None) };
    let mut p = 0;
    for part in 0..4 {
        if part > 0 {
            if p >= run || b[p] != b'.' {
                return fail;
            }
            p += 1;
        }
        let Some(len) = ipv4_byte(&b[p..run]) else {
            return fail;
        };
        p += len;
    }
    if p < run { fail } else { Ok(Some(p)) }
}

// The length of the leading digits of `b` when they fit in a byte, leading
// zeros allowed.
fn ipv4_byte(b: &[u8]) -> Option<usize> {
    let len = b.iter().take_while(|c| c.is_ascii_digit()).count();
    let zeros = b[..len].iter().take_while(|c| **c == b'0').count();
    let digits = &b[zeros..len];
    let fits = match digits.len() {
        0..=2 => true,
        3 => digits <= b"255".as_slice(),
        _ => false,
    };
    (len > 0 && fits).then_some(len)
}

// hexseq [":" IPv4] | hexseq ["::" [hexpost]] | "::" [hexpost], where
// hexpost = hexseq | hexseq ":" IPv4 | IPv4; 16 bytes in all, fewer when "::"
// compresses zeros.
fn ipv6(s: &str) -> Parsed<()> {
    let b = s.as_bytes();
    let n = b.len();
    let mut bytes = 0;
    let mut compressed = false;
    let p = match hex_seq(b, 0, &mut bytes)? {
        Some(q) if b[q..].starts_with(b"::") => {
            compressed = true;
            hex_post(s, q + 2, &mut bytes)?
        }
        Some(q) if q < n && b[q] == b':' => {
            bytes += 4;
            q + 1 + ipv4(&s[q + 1..], true)?.ok_or(())?
        }
        Some(q) => q,
        None if b.starts_with(b"::") => {
            compressed = true;
            hex_post(s, 2, &mut bytes)?
        }
        None => 0,
    };
    let complete = if compressed { bytes < 16 } else { bytes == 16 };
    if p == n && complete { Ok(()) } else { Err(()) }
}

fn hex_post(s: &str, start: usize, bytes: &mut usize) -> Parsed<usize> {
    let b = s.as_bytes();
    if start == b.len() {
        return Ok(start);
    }
    let p = match hex_seq(b, start, bytes)? {
        Some(q) if q < b.len() && b[q] == b':' => q + 1,
        Some(q) => return Ok(q),
        None => start,
    };
    *bytes += 4;
    Ok(p + ipv4(&s[p..], true)?.ok_or(())?)
}

// Groups of one to four hex digits separated by single colons. `None` when
// there is none or the first group starts an IPv4 address; a group that
// starts an IPv4 address ends the sequence before its colon.
fn hex_seq(b: &[u8], start: usize, bytes: &mut usize) -> Parsed<Option<usize>> {
    let group = |p: usize| p + b[p..].iter().take_while(|c| c.is_ascii_hexdigit()).count();
    let dot = |q: usize| b.get(q) == Some(&b'.');
    let q = group(start);
    if q == start || dot(q) {
        return Ok(None);
    }
    if q > start + 4 {
        return Err(());
    }
    *bytes += 2;
    let mut p = q;
    while p < b.len() && b[p] == b':' && b.get(p + 1) != Some(&b':') {
        let q = group(p + 1);
        if q == p + 1 {
            return Err(());
        }
        if dot(q) {
            break;
        }
        if q > p + 5 {
            return Err(());
        }
        *bytes += 2;
        p = q;
    }
    Ok(Some(p))
}
