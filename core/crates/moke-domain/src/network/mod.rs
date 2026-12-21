// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Network rules without I/O: control server addresses, error codes,
//! device listings, generated device names, the per-network state machine,
//! responsibility records and retirement.

pub mod codes;
pub mod devices;
pub mod due;
pub mod login;
pub mod machine;
pub mod names;
pub mod retire;
pub mod url;
pub mod view;

use serde_json::Value;

/// A JSON member read as text: absent or null is empty, a string is itself,
/// anything else is its JSON form.
fn json_text(value: Option<&Value>) -> String {
    match value {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(s)) => s.clone(),
        Some(other) => other.to_string(),
    }
}
