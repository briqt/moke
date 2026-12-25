// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Classification of the remote tmux observer capability probe.

/// Probe outputs longer than this many UTF-16 code units are rejected rather than truncated.
pub const TMUX_PROBE_OUTPUT_LIMIT: usize = 262_144;

const RECORD_PREFIX: &str = "__MOKE_TMUX_V1__|";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TmuxCapability {
    Supported,
    Unsupported,
    Failure,
}

/// The systems the scripts know their way around.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TmuxSystem {
    Linux,
    Darwin,
}

pub fn tmux_capability(output: &str) -> TmuxCapability {
    tmux_probed(output).0
}

/// What the probe found, and on which system if it said so.
///
/// Exactly one complete capability record must be present. Truncated, conflicting or
/// control-character output is a failure, never "unsupported".
pub fn tmux_probed(output: &str) -> (TmuxCapability, Option<TmuxSystem>) {
    use TmuxCapability::*;
    if output.encode_utf16().count() > TMUX_PROBE_OUTPUT_LIMIT {
        return (Failure, None);
    }
    let normalized = output.replace("\r\n", "\n");
    if normalized.chars().any(|c| c.is_control() && c != '\n') {
        return (Failure, None);
    }
    let lines: Vec<&str> = normalized.split('\n').collect();
    // The final element is not a complete line.
    let (last, complete) = lines
        .split_last()
        .expect("split yields at least one element");
    let mut records = complete
        .iter()
        .filter(|line| line.starts_with(RECORD_PREFIX));
    let (Some(record), None) = (records.next(), records.next()) else {
        return (Failure, None);
    };
    if last.starts_with(RECORD_PREFIX) {
        return (Failure, None);
    }
    match *record {
        "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED" => (Supported, None),
        "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED|Linux" => (Supported, Some(TmuxSystem::Linux)),
        "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED|Darwin" => (Supported, Some(TmuxSystem::Darwin)),
        "__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED" => (Unsupported, None),
        _ => (Failure, None),
    }
}
