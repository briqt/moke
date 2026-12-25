// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{Effect, Signal, native::Native, status};
use base64ct::{Base64, Base64Unpadded, Encoding};

pub const MAX_CLIPBOARD: usize = 1 << 20;
const MAX_OTHER: usize = 8192;
// The pinned parser captures OSC 8 in 2048 bytes, including the NUL.
// An invalid UTF-8 byte cannot be confused with an accepted UTF-8 URI.
const UNAVAILABLE: &[u8] = b"\x1b]8;;\xff\x07";
const CLOSE: &[u8] = b"\x1b]8;;\x07";

fn clipboard(body: &str) -> Option<String> {
    let (selection, payload) = body.split_once(';')?;
    if !selection
        .bytes()
        .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit())
        || payload.is_empty()
    {
        return None;
    }
    let bytes = if payload.ends_with('=') {
        Base64::decode_vec(payload)
    } else {
        Base64Unpadded::decode_vec(payload)
    }
    .ok()?;
    String::from_utf8(bytes).ok().filter(|s| !s.is_empty())
}

// Sideband facts for a replicated screen. Neither a clear nor a rejected
// transfer is a host clipboard write.
#[derive(Default)]
pub(super) struct ClipboardReport {
    pub cleared: bool,
    pub missed: u64,
}

// The upstream start boundary has already consumed the introducer.
// Keep malformed frames in discard mode through their own terminator.
pub(super) struct Osc {
    bytes: Vec<u8>,
    escaped: bool,
    invalid: bool,
    oversized_clipboard: bool,
    visible: bool,
}

impl Osc {
    pub fn new(visible: bool) -> Self {
        Self {
            bytes: Vec::new(),
            escaped: false,
            invalid: false,
            oversized_clipboard: false,
            visible,
        }
    }

    pub fn discard() -> Self {
        Self {
            invalid: true,
            ..Self::new(false)
        }
    }

    pub fn restrict(&mut self, visible: bool) {
        self.visible &= visible;
    }

    pub fn consume(
        &mut self,
        input: &mut &[u8],
        visible: bool,
        native: &mut Native,
        events: &mut Vec<Signal>,
        report: &mut ClipboardReport,
    ) -> bool {
        self.visible &= visible;
        while let Some((&b, rest)) = input.split_first() {
            *input = rest;
            if matches!(b, 0x18 | 0x1a) {
                return true;
            }
            if self.escaped {
                if b == b'\\' {
                    self.finish(b"\x1b\\", native, events, report);
                    return true;
                }
                self.invalid = true;
            }
            self.escaped = b == 0x1b;
            if self.escaped {
                continue;
            }
            if b == 7 {
                self.finish(b"\x07", native, events, report);
                return true;
            }
            if !self.invalid && self.bytes.len() >= MAX_CLIPBOARD && self.bytes.starts_with(b"52;")
            {
                self.oversized_clipboard = true;
                self.invalid = true;
                self.bytes = Vec::new();
            }
            if b < 32 || b == 127 || self.bytes.len() >= MAX_CLIPBOARD {
                self.invalid = true;
            } else if !self.invalid {
                self.bytes.push(b);
            }
        }
        false
    }

    fn finish(
        &self,
        end: &[u8],
        native: &mut Native,
        events: &mut Vec<Signal>,
        report: &mut ClipboardReport,
    ) {
        if self.oversized_clipboard {
            report.missed += 1;
            return;
        }
        let sep = self
            .bytes
            .iter()
            .position(|&b| b == b';')
            .unwrap_or(self.bytes.len());
        let cmd = &self.bytes[..sep];
        if !cmd.iter().all(u8::is_ascii_digit) || cmd.is_empty() {
            return;
        }
        let id = std::str::from_utf8(cmd)
            .ok()
            .and_then(|s| s.parse::<u32>().ok());
        let frame = std::str::from_utf8(&self.bytes).ok().filter(|s| {
            !self.invalid
                && !s.chars().any(char::is_control)
                && (id == Some(52) || s.encode_utf16().count() <= MAX_OTHER)
        });
        if id == Some(8) {
            // Always end the old link first. A malformed or oversized start
            // may otherwise be ignored by the upstream parser.
            native.complete(CLOSE, events);
            let body = frame.and_then(|f| f.get(sep + 1..));
            match body.and_then(|s| s.split_once(';').map(|pair| (s, pair))) {
                Some((_, (_, ""))) => (),
                Some((s, _)) if s.len() < 2048 => {
                    native.complete(&[b"\x1b]8;".as_slice(), s.as_bytes(), end].concat(), events);
                }
                _ => native.complete(UNAVAILABLE, events),
            }
            return;
        }
        let Some(frame) = frame else {
            if id == Some(7) {
                events.push(Signal::Host(Effect::Directory(String::new())));
            }
            return;
        };
        if sep == frame.len() && !matches!(id, Some(0..=2 | 104 | 110..=112)) {
            return;
        }
        let body = frame.get(sep + 1..).unwrap_or_default();
        match id {
            Some(7) => events.push(Signal::Host(Effect::Directory(body.into()))),
            Some(9) => {
                let head = body.split(';').next().unwrap_or_default();
                if head.is_empty() || !head.bytes().all(|c| c.is_ascii_digit()) {
                    events.push(Signal::Host(Effect::Notification(None, body.into())));
                } else if let Some(progress) = body.strip_prefix("4;") {
                    events.push(Signal::Program(status::progress(progress)));
                }
            }
            // The states and needs of the first version, which need no list.
            Some(7501) if body == "?" => {
                events.push(Signal::Host(Effect::Reply(b"\x1b]7501;?\x1b\\".to_vec())));
            }
            Some(7501) => events.extend(status::report(body).map(Signal::Program)),
            Some(133) if body.split(';').next() == Some("A") => {
                events.push(Signal::Program(status::ProgramSignal::Prompt));
            }
            Some(777) => {
                if let Some(rest) = body.strip_prefix("notify;") {
                    let (title, body) = rest.split_once(';').unwrap_or((rest, ""));
                    events.push(Signal::Host(Effect::Notification(
                        Some(title.into()),
                        body.into(),
                    )));
                }
            }
            Some(52) => {
                if body == "c;" {
                    report.cleared = true;
                } else if self.visible
                    && let Some(text) = clipboard(body)
                {
                    report.cleared = false;
                    events.push(Signal::Host(Effect::Clipboard(text)));
                }
            }
            // Only terminal-local title, link and color operations are forwarded.
            Some(0..=2 | 4 | 10..=12 | 104 | 110..=112) => {
                let bytes = [b"\x1b]".as_slice(), &self.bytes, end].concat();
                native.complete(&bytes, events);
            }
            _ => {}
        }
    }
}
