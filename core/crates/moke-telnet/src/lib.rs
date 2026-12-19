// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Platform-independent Telnet NVT state machine (RFC 854 / 856 / 857 / 858 / 1073 / 1091 / 1143)
//! paired with streaming bidirectional UTF-8 / GB18030 transcoding and switch-friendly CR LF /
//! Backspace normalization.

use encoding_rs::{CoderResult, Decoder, Encoder, EncoderResult, GB18030, UTF_8};
use std::sync::Mutex;

pub const IAC: u8 = 255;
pub const DONT: u8 = 254;
pub const DO: u8 = 253;
pub const WONT: u8 = 252;
pub const WILL: u8 = 251;
pub const SB: u8 = 250;
pub const SE: u8 = 240;

pub const OPT_BINARY: u8 = 0;
pub const OPT_ECHO: u8 = 1;
pub const OPT_SGA: u8 = 3;
pub const OPT_TTYPE: u8 = 24;
pub const OPT_NAWS: u8 = 31;

const TTYPE_IS: u8 = 0;
const TTYPE_SEND: u8 = 1;
const MAX_SB_BYTES: usize = 512;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Charset {
    Utf8,
    Gb18030,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Backspace {
    Del,
    CtrlH,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InboundChunk {
    pub terminal_utf8: Vec<u8>,
    pub wire_reply: Vec<u8>,
    pub naws_requested: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ParseState {
    Data,
    Iac,
    Will,
    Wont,
    Do,
    Dont,
    Sb,
    SbIac,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum OptState {
    No,
    WantYes,
    Yes,
}

struct State {
    parse_state: ParseState,
    local_opt: [OptState; 256],
    remote_opt: [OptState; 256],
    sb_buf: [u8; MAX_SB_BYTES],
    sb_len: usize,
    sb_overflowed: bool,

    columns: u16,
    rows: u16,

    charset: Charset,
    backspace: Backspace,

    inbound_gb_decoder: Decoder,
    outbound_utf8_decoder: Decoder,
    outbound_gb_encoder: Encoder,
    last_outbound_was_bare_cr: bool,
}

pub struct Engine {
    terminal_type: Vec<u8>,
    state: Mutex<State>,
}

impl Engine {
    pub fn new(
        initial_charset: Charset,
        initial_backspace: Backspace,
        initial_columns: i32,
        initial_rows: i32,
        terminal_type: &str,
    ) -> Self {
        let ascii_ttype: Vec<u8> = terminal_type
            .bytes()
            .map(|b| if b.is_ascii() { b } else { b'?' })
            .collect();

        Self {
            terminal_type: ascii_ttype,
            state: Mutex::new(State {
                parse_state: ParseState::Data,
                local_opt: [OptState::No; 256],
                remote_opt: [OptState::No; 256],
                sb_buf: [0u8; MAX_SB_BYTES],
                sb_len: 0,
                sb_overflowed: false,
                columns: clamp_dim(initial_columns),
                rows: clamp_dim(initial_rows),
                charset: initial_charset,
                backspace: initial_backspace,
                inbound_gb_decoder: GB18030.new_decoder_without_bom_handling(),
                outbound_utf8_decoder: UTF_8.new_decoder_without_bom_handling(),
                outbound_gb_encoder: GB18030.new_encoder(),
                last_outbound_was_bare_cr: false,
            }),
        }
    }

    /// Generates the proactive client greeting (`WILL TTYPE`, `WILL NAWS`, `DO SGA`, `WILL SGA`,
    /// `DO ECHO`) and records `WantYes` states per RFC 1143 so subsequent server `DO`/`WILL`
    /// acknowledgements do not re-echo and cause negotiation loops.
    pub fn build_initial_greeting(&self) -> Vec<u8> {
        let mut st = self.lock_state();
        st.local_opt[OPT_TTYPE as usize] = OptState::WantYes;
        st.local_opt[OPT_NAWS as usize] = OptState::WantYes;
        st.local_opt[OPT_SGA as usize] = OptState::WantYes;
        st.remote_opt[OPT_SGA as usize] = OptState::WantYes;
        st.remote_opt[OPT_ECHO as usize] = OptState::WantYes;
        vec![
            IAC, WILL, OPT_TTYPE, //
            IAC, WILL, OPT_NAWS, //
            IAC, DO, OPT_SGA, //
            IAC, WILL, OPT_SGA, //
            IAC, DO, OPT_ECHO,
        ]
    }

    pub fn set_charset(&self, next: Charset) {
        let mut st = self.lock_state();
        if st.charset == next {
            return;
        }
        st.charset = next;
        st.inbound_gb_decoder = GB18030.new_decoder_without_bom_handling();
        st.outbound_utf8_decoder = UTF_8.new_decoder_without_bom_handling();
        st.outbound_gb_encoder = GB18030.new_encoder();
        st.last_outbound_was_bare_cr = false;
    }

    pub fn set_backspace(&self, next: Backspace) {
        let mut st = self.lock_state();
        st.backspace = next;
    }

    pub fn encode_current_naws_if_enabled(&self) -> Vec<u8> {
        let st = self.lock_state();
        if st.local_opt[OPT_NAWS as usize] == OptState::Yes {
            st.encode_naws()
        } else {
            Vec::new()
        }
    }

    pub fn update_window_size(&self, new_columns: i32, new_rows: i32) -> Vec<u8> {
        let mut st = self.lock_state();
        let clamped_cols = clamp_dim(new_columns);
        let clamped_rows = clamp_dim(new_rows);
        let changed = clamped_cols != st.columns || clamped_rows != st.rows;
        st.columns = clamped_cols;
        st.rows = clamped_rows;
        if !changed || st.local_opt[OPT_NAWS as usize] != OptState::Yes {
            return Vec::new();
        }
        st.encode_naws()
    }

    pub fn process_inbound(&self, wire: &[u8], defer_naws_to_send_queue: bool) -> InboundChunk {
        self.inbound(wire, defer_naws_to_send_queue, false)
    }

    /// Processes inbound bytes for a link that encodes window sizes itself
    /// (see [`NawsGate`]). `naws_requested` holds only if the option is still
    /// enabled at the end of the bytes, so a size requested and then refused
    /// in one read is not reported.
    pub fn receive(&self, wire: &[u8]) -> InboundChunk {
        self.inbound(wire, true, true)
    }

    fn inbound(
        &self,
        wire: &[u8],
        defer_naws_to_send_queue: bool,
        enabled_only: bool,
    ) -> InboundChunk {
        let mut st = self.lock_state();
        let mut clean_data = Vec::with_capacity(wire.len());
        let mut replies = Vec::new();
        let mut naws_requested = false;

        for &b in wire {
            match st.parse_state {
                ParseState::Data => {
                    if b == IAC {
                        st.parse_state = ParseState::Iac;
                    } else {
                        clean_data.push(b);
                    }
                }
                ParseState::Iac => {
                    st.parse_state = match b {
                        IAC => {
                            clean_data.push(IAC);
                            ParseState::Data
                        }
                        WILL => ParseState::Will,
                        WONT => ParseState::Wont,
                        DO => ParseState::Do,
                        DONT => ParseState::Dont,
                        SB => {
                            st.sb_len = 0;
                            st.sb_overflowed = false;
                            ParseState::Sb
                        }
                        _ => ParseState::Data,
                    };
                }
                ParseState::Do => {
                    if st.handle_do(b, &mut replies, defer_naws_to_send_queue) {
                        naws_requested = true;
                    }
                    st.parse_state = ParseState::Data;
                }
                ParseState::Dont => {
                    st.handle_dont(b, &mut replies);
                    st.parse_state = ParseState::Data;
                }
                ParseState::Will => {
                    st.handle_will(b, &mut replies);
                    st.parse_state = ParseState::Data;
                }
                ParseState::Wont => {
                    st.handle_wont(b, &mut replies);
                    st.parse_state = ParseState::Data;
                }
                ParseState::Sb => {
                    if b == IAC {
                        st.parse_state = ParseState::SbIac;
                    } else {
                        st.append_sb_byte(b);
                    }
                }
                ParseState::SbIac => {
                    st.parse_state = match b {
                        IAC => {
                            st.append_sb_byte(IAC);
                            ParseState::Sb
                        }
                        SE => {
                            if !st.sb_overflowed {
                                st.handle_subnegotiation(&self.terminal_type, &mut replies);
                            }
                            ParseState::Data
                        }
                        WILL => ParseState::Will,
                        WONT => ParseState::Wont,
                        DO => ParseState::Do,
                        DONT => ParseState::Dont,
                        SB => {
                            st.sb_len = 0;
                            st.sb_overflowed = false;
                            ParseState::Sb
                        }
                        _ => ParseState::Data,
                    };
                }
            }
        }

        if enabled_only && st.local_opt[OPT_NAWS as usize] != OptState::Yes {
            naws_requested = false;
        }
        let terminal_utf8 = st.decode_clean_inbound(clean_data);
        InboundChunk {
            terminal_utf8,
            wire_reply: replies,
            naws_requested,
        }
    }

    pub fn encode_outbound(&self, utf8_bytes: &[u8]) -> Vec<u8> {
        if utf8_bytes.is_empty() {
            return Vec::new();
        }
        let mut st = self.lock_state();
        let normalized = st.normalize_input_controls(utf8_bytes);
        let encoded = match st.charset {
            Charset::Utf8 => normalized,
            Charset::Gb18030 => st.transcode_utf8_to_gb18030(&normalized),
        };
        escape_raw_iac(&encoded)
    }

    fn lock_state(&self) -> std::sync::MutexGuard<'_, State> {
        // State mutations are simple arithmetic and bounded copies; recover gracefully even if poisoned.
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
}

/// The NAWS subnegotiation (RFC 1073) for one window size, with 255 doubled.
pub fn naws(columns: u16, rows: u16) -> Vec<u8> {
    let mut out = Vec::with_capacity(14);
    out.extend_from_slice(&[IAC, SB, OPT_NAWS]);
    for b in columns.to_be_bytes().into_iter().chain(rows.to_be_bytes()) {
        write_escaped_byte(&mut out, b);
    }
    out.extend_from_slice(&[IAC, SE]);
    out
}

/// Encodes window sizes at their place in the write order. Reports start
/// where the peer asked for the size and stop where this side declined the
/// option, so a size never goes out before `WILL NAWS` or after `WONT NAWS`.
#[derive(Debug, Default)]
pub struct NawsGate {
    on: bool,
    sent: Option<(u16, u16)>,
}

impl NawsGate {
    /// Notes a protocol reply from [`Engine::receive`] at its place in the
    /// write order. `IAC WONT NAWS` stops reports; subnegotiation content is
    /// skipped.
    pub fn reply(&mut self, wire: &[u8]) {
        let mut i = 0;
        while i + 1 < wire.len() {
            if wire[i] != IAC {
                i += 1;
                continue;
            }
            match wire[i + 1] {
                SB => {
                    i += 2;
                    while i + 1 < wire.len() && !(wire[i] == IAC && wire[i + 1] == SE) {
                        i += if wire[i] == IAC { 2 } else { 1 };
                    }
                    i += 2;
                }
                WILL | WONT | DO | DONT => {
                    if wire[i + 1] == WONT && wire.get(i + 2) == Some(&OPT_NAWS) {
                        self.on = false;
                        self.sent = None;
                    }
                    i += 3;
                }
                _ => i += 2,
            }
        }
    }

    /// Encodes one size marker. A size the peer asked for (`due`) starts
    /// reports and goes out even if unchanged; otherwise only a changed size
    /// goes out while reports are on.
    pub fn resize(&mut self, columns: u32, rows: u32, due: bool) -> Vec<u8> {
        let size = (columns.clamp(1, 65535) as u16, rows.clamp(1, 65535) as u16);
        if due {
            self.on = true;
        } else if !self.on || self.sent == Some(size) {
            return Vec::new();
        }
        self.sent = Some(size);
        naws(size.0, size.1)
    }
}

/// Stateless RFC 854 `0xFF -> 0xFF 0xFF` escaping for raw protocol/scroll payloads.
pub fn escape_raw_iac(data: &[u8]) -> Vec<u8> {
    if data.is_empty() {
        return Vec::new();
    }
    if !data.contains(&IAC) {
        return data.to_vec();
    }
    let mut out = Vec::with_capacity(data.len() + 8);
    for &b in data {
        out.push(b);
        if b == IAC {
            out.push(IAC);
        }
    }
    out
}

fn clamp_dim(v: i32) -> u16 {
    v.clamp(1, 65535) as u16
}

impl State {
    fn normalize_input_controls(&mut self, src: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(src.len() + 8);
        let ctrl_h = self.backspace == Backspace::CtrlH;
        let mut i = 0;
        if self.last_outbound_was_bare_cr && i < src.len() {
            let first = src[i];
            self.last_outbound_was_bare_cr = false;
            if first == 0x0A || first == 0x00 {
                i += 1;
            }
        }
        while i < src.len() {
            let b = src[i];
            if ctrl_h && b == 0x7F {
                out.push(0x08);
            } else if b == 0x0D {
                out.push(0x0D);
                if i + 1 < src.len() {
                    let next = src[i + 1];
                    if next != 0x0A && next != 0x00 {
                        out.push(0x0A);
                    }
                } else {
                    out.push(0x0A);
                    self.last_outbound_was_bare_cr = true;
                }
            } else {
                out.push(b);
            }
            i += 1;
        }
        out
    }

    fn decode_clean_inbound(&mut self, raw_clean: Vec<u8>) -> Vec<u8> {
        if raw_clean.is_empty() {
            return Vec::new();
        }
        if self.charset == Charset::Utf8 {
            return raw_clean;
        }
        let max_len = self
            .inbound_gb_decoder
            .max_utf8_buffer_length(raw_clean.len())
            .unwrap_or(raw_clean.len().saturating_mul(4).saturating_add(16));
        let mut out = String::with_capacity(max_len);
        let mut src = raw_clean.as_slice();
        loop {
            let (res, read, _had_errors) = self
                .inbound_gb_decoder
                .decode_to_string(src, &mut out, false);
            src = &src[read..];
            match res {
                CoderResult::InputEmpty => break,
                CoderResult::OutputFull => {
                    out.reserve(src.len().saturating_mul(3).max(32));
                }
            }
        }
        out.into_bytes()
    }

    fn transcode_utf8_to_gb18030(&mut self, utf8: &[u8]) -> Vec<u8> {
        if utf8.is_empty() {
            return Vec::new();
        }
        let max_utf8 = self
            .outbound_utf8_decoder
            .max_utf8_buffer_length(utf8.len())
            .unwrap_or(utf8.len().saturating_add(16));
        let mut decoded = String::with_capacity(max_utf8);
        let mut src = utf8;
        loop {
            let (res, read, _had_errors) =
                self.outbound_utf8_decoder
                    .decode_to_string(src, &mut decoded, false);
            src = &src[read..];
            match res {
                CoderResult::InputEmpty => break,
                CoderResult::OutputFull => {
                    decoded.reserve(src.len().max(32));
                }
            }
        }
        if decoded.is_empty() {
            return Vec::new();
        }

        let mut out = Vec::with_capacity(decoded.len().saturating_add(8));
        let mut text = decoded.as_str();
        let mut scratch = [0u8; 1024];
        loop {
            let (res, read, written) = self
                .outbound_gb_encoder
                .encode_from_utf8_without_replacement(text, &mut scratch, false);
            out.extend_from_slice(&scratch[..written]);
            text = &text[read..];
            match res {
                EncoderResult::InputEmpty => break,
                EncoderResult::OutputFull => continue,
                EncoderResult::Unmappable(_) => {
                    // Replace unmappable scalar with literal '?' (matching terminal / JVM REPLACE
                    // rather than WHATWG HTML numeric entities).
                    out.push(b'?');
                }
            }
        }
        out
    }

    fn handle_do(&mut self, opt: u8, replies: &mut Vec<u8>, defer_naws: bool) -> bool {
        let supported = matches!(opt, OPT_SGA | OPT_TTYPE | OPT_NAWS | OPT_BINARY);
        let idx = opt as usize;
        if !supported {
            self.local_opt[idx] = OptState::No;
            write_cmd(replies, WONT, opt);
            return false;
        }
        match self.local_opt[idx] {
            OptState::No => {
                self.local_opt[idx] = OptState::Yes;
                write_cmd(replies, WILL, opt);
                if opt == OPT_NAWS {
                    if defer_naws {
                        true
                    } else {
                        replies.extend_from_slice(&self.encode_naws());
                        false
                    }
                } else {
                    false
                }
            }
            OptState::WantYes => {
                self.local_opt[idx] = OptState::Yes;
                if opt == OPT_NAWS {
                    if defer_naws {
                        true
                    } else {
                        replies.extend_from_slice(&self.encode_naws());
                        false
                    }
                } else {
                    false
                }
            }
            OptState::Yes => false,
        }
    }

    fn handle_dont(&mut self, opt: u8, replies: &mut Vec<u8>) {
        let idx = opt as usize;
        match self.local_opt[idx] {
            OptState::No => {}
            OptState::WantYes => self.local_opt[idx] = OptState::No,
            OptState::Yes => {
                self.local_opt[idx] = OptState::No;
                write_cmd(replies, WONT, opt);
            }
        }
    }

    fn handle_will(&mut self, opt: u8, replies: &mut Vec<u8>) {
        let supported = matches!(opt, OPT_ECHO | OPT_SGA | OPT_BINARY);
        let idx = opt as usize;
        if !supported {
            self.remote_opt[idx] = OptState::No;
            write_cmd(replies, DONT, opt);
            return;
        }
        match self.remote_opt[idx] {
            OptState::No => {
                self.remote_opt[idx] = OptState::Yes;
                write_cmd(replies, DO, opt);
            }
            OptState::WantYes => self.remote_opt[idx] = OptState::Yes,
            OptState::Yes => {}
        }
    }

    fn handle_wont(&mut self, opt: u8, replies: &mut Vec<u8>) {
        let idx = opt as usize;
        match self.remote_opt[idx] {
            OptState::No => {}
            OptState::WantYes => self.remote_opt[idx] = OptState::No,
            OptState::Yes => {
                self.remote_opt[idx] = OptState::No;
                write_cmd(replies, DONT, opt);
            }
        }
    }

    fn append_sb_byte(&mut self, b: u8) {
        if self.sb_len < self.sb_buf.len() {
            self.sb_buf[self.sb_len] = b;
            self.sb_len += 1;
        } else {
            self.sb_overflowed = true;
        }
    }

    fn handle_subnegotiation(&self, terminal_type: &[u8], replies: &mut Vec<u8>) {
        if self.sb_len >= 2 && self.sb_buf[0] == OPT_TTYPE && self.sb_buf[1] == TTYPE_SEND {
            replies.extend_from_slice(&[IAC, SB, OPT_TTYPE, TTYPE_IS]);
            for &b in terminal_type {
                replies.push(b);
                if b == IAC {
                    replies.push(IAC);
                }
            }
            replies.extend_from_slice(&[IAC, SE]);
        }
    }

    fn encode_naws(&self) -> Vec<u8> {
        naws(self.columns, self.rows)
    }
}

fn write_escaped_byte(out: &mut Vec<u8>, b: u8) {
    out.push(b);
    if b == IAC {
        out.push(IAC);
    }
}

fn write_cmd(out: &mut Vec<u8>, cmd: u8, opt: u8) {
    out.extend_from_slice(&[IAC, cmd, opt]);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn proactive_greeting_and_rfc1143_never_loop() {
        let engine = Engine::new(Charset::Utf8, Backspace::Del, 120, 40, "xterm-256color");
        let greeting = engine.build_initial_greeting();
        assert_eq!(greeting.len(), 15);

        let server_handshake = [
            IAC, DO, OPT_TTYPE, //
            IAC, DO, OPT_NAWS, //
            IAC, WILL, OPT_SGA, //
            IAC, WILL, OPT_ECHO, //
            IAC, DO, OPT_ECHO, //
            IAC, WILL, 99,
        ];
        let c1 = engine.process_inbound(&server_handshake, false);
        assert!(c1.terminal_utf8.is_empty());
        assert_eq!(
            c1.wire_reply,
            vec![
                IAC, SB, OPT_NAWS, 0x00, 120, 0x00, 40, IAC, SE, //
                IAC, WONT, OPT_ECHO, //
                IAC, DONT, 99,
            ]
        );

        let duplicate = [IAC, DO, OPT_TTYPE, IAC, WILL, OPT_ECHO];
        let c2 = engine.process_inbound(&duplicate, false);
        assert!(c2.wire_reply.is_empty());
    }

    #[test]
    fn ttype_subnegotiation_and_naws_255_escaping() {
        let engine = Engine::new(Charset::Utf8, Backspace::Del, 80, 24, "xterm-256color");
        engine.build_initial_greeting();
        engine.process_inbound(&[IAC, DO, OPT_TTYPE, IAC, DO, OPT_NAWS], false);

        assert!(
            engine
                .process_inbound(&[IAC, SB, OPT_TTYPE], false)
                .wire_reply
                .is_empty()
        );
        let reply = engine.process_inbound(&[1, IAC, SE], false).wire_reply;
        let mut expected = vec![IAC, SB, OPT_TTYPE, 0];
        expected.extend_from_slice(b"xterm-256color");
        expected.extend_from_slice(&[IAC, SE]);
        assert_eq!(reply, expected);

        let naws_255 = engine.update_window_size(255, 50);
        assert_eq!(
            naws_255,
            vec![IAC, SB, OPT_NAWS, 0x00, 0xFF, 0xFF, 0x00, 50, IAC, SE]
        );
    }

    #[test]
    fn gb18030_streaming_2byte_and_4byte_splits_preserve_text() {
        let engine = Engine::new(Charset::Gb18030, Backspace::Del, 80, 24, "xterm-256color");
        // Includes both 2-byte GBK Chinese and 4-byte GB18030 non-BMP emoji!
        let banner = "<SW-Core> 核心交换机端口状态：正常 🚀 (Uplink 10GE)\r\n";
        let (encoded_cow, _, had_errors) = GB18030.encode(banner);
        assert!(!had_errors);

        let mut decoded = Vec::new();
        for (idx, &b) in encoded_cow.iter().enumerate() {
            let chunk = engine.process_inbound(&[b], false);
            decoded.extend_from_slice(&chunk.terminal_utf8);
            if idx == 11 {
                let nop = engine.process_inbound(&[0xFF, 0xF1], false);
                decoded.extend_from_slice(&nop.terminal_utf8);
            }
        }
        assert_eq!(String::from_utf8(decoded).unwrap(), banner);
    }

    #[test]
    fn outbound_split_utf8_crlf_and_gb18030_roundtrip() {
        let engine = Engine::new(Charset::Gb18030, Backspace::CtrlH, 80, 24, "xterm-256color");
        let input = "description 汇聚上联\u{007f}\rdisplay cur\r\n".as_bytes();
        // Feed 1 byte at a time across multi-byte UTF-8 and \r\n boundaries!
        let mut wire = Vec::new();
        for &b in input {
            wire.extend_from_slice(&engine.encode_outbound(&[b]));
        }
        let (expected, _, _) = GB18030.encode("description 汇聚上联\u{0008}\r\ndisplay cur\r\n");
        assert_eq!(wire, expected.as_ref());

        // U+E5E5 (historical WHATWG PUA unmappable edge case, if unmappable) must emit '?' not HTML &#...;
        let pua_wire = engine.encode_outbound("\u{E5E5}".as_bytes());
        assert!(!pua_wire.starts_with(b"&#"));
    }

    #[test]
    fn subnegotiation_overflow_is_discarded_safely() {
        let engine = Engine::new(Charset::Utf8, Backspace::Del, 80, 24, "xterm-256color");
        engine.build_initial_greeting();
        engine.process_inbound(&[IAC, DO, OPT_TTYPE], false);

        let mut huge_sb = vec![IAC, SB, OPT_TTYPE, TTYPE_SEND];
        huge_sb.extend(std::iter::repeat_n(b'A', MAX_SB_BYTES + 32));
        huge_sb.extend_from_slice(&[IAC, SE]);
        huge_sb.extend_from_slice(b"after");

        let chunk = engine.process_inbound(&huge_sb, false);
        assert!(chunk.wire_reply.is_empty());
        assert_eq!(chunk.terminal_utf8, b"after");
    }

    #[test]
    fn naws_gate_follows_queue_position() {
        let mut gate = NawsGate::default();
        let will = [IAC, WILL, OPT_NAWS];
        assert!(gate.resize(80, 24, false).is_empty());
        gate.reply(&will);
        assert_eq!(gate.resize(100, 30, true), naws(100, 30));
        assert!(gate.resize(100, 30, false).is_empty());
        assert_eq!(gate.resize(120, 40, false), naws(120, 40));
        // Subnegotiation content that looks like a refusal is not one.
        let mut reply = vec![
            IAC, SB, OPT_TTYPE, TTYPE_IS, IAC, IAC, WONT, OPT_NAWS, IAC, SE,
        ];
        gate.reply(&reply);
        assert_eq!(gate.resize(121, 40, false), naws(121, 40));
        reply.extend_from_slice(&[IAC, WONT, OPT_NAWS]);
        gate.reply(&reply);
        assert!(gate.resize(90, 25, false).is_empty());
        gate.reply(&will);
        assert_eq!(gate.resize(90, 25, true), naws(90, 25));
        assert_eq!(
            gate.resize(255, 50, false),
            [IAC, SB, OPT_NAWS, 0, IAC, IAC, 0, 50, IAC, SE]
        );
        assert_eq!(gate.resize(0, 70_000, false), naws(1, 65535));
    }

    #[test]
    fn naws_request_survives_only_if_still_enabled() {
        let engine = Engine::new(Charset::Utf8, Backspace::Del, 80, 24, "xterm-256color");
        let chunk = engine.receive(&[IAC, DO, OPT_NAWS, IAC, DONT, OPT_NAWS]);
        assert_eq!(chunk.wire_reply, [IAC, WILL, OPT_NAWS, IAC, WONT, OPT_NAWS]);
        assert!(!chunk.naws_requested);
        let chunk = engine.receive(&[IAC, DO, OPT_NAWS]);
        assert_eq!(chunk.wire_reply, [IAC, WILL, OPT_NAWS]);
        assert!(chunk.naws_requested);
        let chunk = engine.receive(&[IAC, DONT, OPT_NAWS, IAC, DO, OPT_NAWS]);
        assert_eq!(chunk.wire_reply, [IAC, WONT, OPT_NAWS, IAC, WILL, OPT_NAWS]);
        assert!(chunk.naws_requested);
        // The greeting already offered the option: the first request needs no reply.
        let engine = Engine::new(Charset::Utf8, Backspace::Del, 80, 24, "xterm-256color");
        engine.build_initial_greeting();
        let chunk = engine.receive(&[IAC, DO, OPT_NAWS]);
        assert!(chunk.wire_reply.is_empty() && chunk.naws_requested);
    }
}
