// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain as domain;

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum TmuxProbeCapability {
    Supported,
    Unsupported,
    Failure,
}

/// One call per complete probe output.
#[uniffi::export]
pub fn tmux_probe_capability(output: String) -> TmuxProbeCapability {
    match domain::tmux_capability(&output) {
        domain::TmuxCapability::Supported => TmuxProbeCapability::Supported,
        domain::TmuxCapability::Unsupported => TmuxProbeCapability::Unsupported,
        domain::TmuxCapability::Failure => TmuxProbeCapability::Failure,
    }
}
