// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::Effect;

pub(super) enum Source {
    Report,
    Primary,
    Request,
}

const DECSCL: &[u8] = b"$q\"p\x1b\\";

// Several unrelated DECRQSS queries have the same negative reply. Match
// the one supported request from a real DCS boundary, including its ST.
#[derive(Default)]
pub(super) struct Dcs(Option<&'static [u8]>);

impl Dcs {
    pub fn advance(&mut self, bytes: &[u8], start: bool) -> Option<Effect> {
        let remaining = self.0.take();
        if start {
            self.0 = Some(DECSCL);
        }
        let remaining = remaining?;
        if bytes.starts_with(remaining) {
            return filter(Source::Request, DECSCL);
        }
        if !start {
            self.0 = remaining.strip_prefix(bytes);
        }
        None
    }
}

// Only complete reports with known shapes may result in a PTY write.
// The parser emits a single report per callback except for grouped colors.
pub(super) fn filter(source: Source, bytes: &[u8]) -> Option<Effect> {
    use Source::*;
    let approved: &[u8] = match (source, bytes) {
        (Primary, b"\x1b[?62;22c") => b"\x1b[?64;1;2;6;9;15;18;21;22c",
        (Report, b"\x1b[>1;0;0c") => b"\x1b[>41;320;0c",
        (Request, DECSCL) => b"\x1bP1$r64;1\"p\x1b\\",
        (Report, b"\x1b[0n") => bytes,
        // Exact XTGETTCAP pairs for Co, colors and RGB.
        (
            Report,
            b"\x1bP1+r436F=323536\x1b\\"
            | b"\x1bP1+r636F6C6F7273=323536\x1b\\"
            | b"\x1bP1+r524742=38\x1b\\",
        ) => bytes,
        (Report, [0x1b, b'[', b'?', params @ .., b'$', b'y']) => return private_mode(params),
        (Report, [0x1b, b'[', b'?', params @ .., b';', b'1', b'R']) if pair(params) => bytes,
        (Report, [0x1b, b'[', params @ .., b'R']) if pair(params) => bytes,
        (
            Report,
            [
                0x1b,
                b'[',
                b'4' | b'6' | b'8' | b'9',
                b';',
                params @ ..,
                b't',
            ],
        ) if pair(params) => bytes,
        (Report, [0x1b, b']', ..]) if colors(bytes) => bytes,
        _ => return None,
    };
    Some(Effect::Reply(approved.to_vec()))
}

fn number(s: &[u8]) -> bool {
    !s.is_empty() && s.iter().all(u8::is_ascii_digit)
}

fn pair(params: &[u8]) -> bool {
    let Some(i) = params.iter().position(|&b| b == b';') else {
        return false;
    };
    number(&params[..i]) && number(&params[i + 1..])
}

fn private_mode(params: &[u8]) -> Option<Effect> {
    let [id @ .., b';', state @ b'0'..=b'4'] = params else {
        return None;
    };
    if !number(id) {
        return None;
    }
    let mode = std::str::from_utf8(id).ok()?.parse::<u16>().ok()?;
    // Report the independent states of supported modes. Everything else,
    // including 2027, remains unadvertised even if enabled by the peer.
    let value = match mode {
        1 | 5 | 6 | 7 | 25 | 47 | 66 | 69 | 1000 | 1002 | 1003 | 1004 | 1006 | 1007 | 1047
        | 1049 | 2004 => state - b'0',
        _ => 0,
    };
    Some(Effect::Reply(
        format!("\x1b[?{mode};{value}$y").into_bytes(),
    ))
}

fn colors(mut bytes: &[u8]) -> bool {
    while !bytes.is_empty() {
        let Some([b'0'..=b'2', rest @ ..]) = bytes.strip_prefix(b"\x1b]1") else {
            return false;
        };
        let Some(rest) = rest.strip_prefix(b";rgb:") else {
            return false;
        };
        let Some((rgb, tail)) = rest.split_at_checked(14) else {
            return false;
        };
        if !rgb.iter().enumerate().all(|(i, b)| {
            if i == 4 || i == 9 {
                *b == b'/'
            } else {
                b.is_ascii_hexdigit()
            }
        }) {
            return false;
        }
        bytes = match tail {
            [7, more @ ..] | [0x1b, b'\\', more @ ..] => more,
            _ => return false,
        };
    }
    true
}

#[test]
fn unexpected_or_compound_reports_fail_closed() {
    for bytes in [
        b"\x1b[?62;22c".as_slice(), // no confirmed CSI query
        b"\x1b[4;1;2;3t",
        b"\x1b[1;2R\x1b[0n",
        b"\x1b[?7;1;2$y",
        b"\x1bP1+r524742=39\x1b\\",
        b"\x1b]10;rgb:ffff/ffff/ffff\x07\x1b]4;1;?\x07",
        b"\x1b]10;rgb:ffff/ffff/ffff",
        b"other",
    ] {
        assert!(filter(Source::Report, bytes).is_none());
    }
}
