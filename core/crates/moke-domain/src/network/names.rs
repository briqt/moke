// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The name a tailnet node registers with when the user leaves its device
//! name blank. Only this generated fallback is sanitized; a name the user
//! typed is never rewritten.

/// The longest device name the network bridge accepts, in UTF-8 bytes.
pub const DEVICE_NAME_BYTES: usize = 63;

/// `moke-terminal-<model>` in lowercase, with every run of other characters folded
/// into one dash, no dash at either end, and cut to [DEVICE_NAME_BYTES] on a
/// character boundary. Characters outside the Basic Multilingual Plane are
/// not kept, as before.
pub fn default_device_name(model: &str) -> String {
    let mut name = String::new();
    for c in format!("moke-terminal-{model}").to_lowercase().chars() {
        if c.is_alphanumeric() && c <= '\u{ffff}' {
            name.push(c);
        } else if !name.ends_with('-') {
            name.push('-');
        }
    }
    let name = name.trim_matches('-');
    let mut end = 0;
    for (i, c) in name.char_indices() {
        if i + c.len_utf8() > DEVICE_NAME_BYTES {
            break;
        }
        end = i + c.len_utf8();
    }
    name[..end].trim_end_matches('-').to_owned()
}
