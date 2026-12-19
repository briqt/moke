// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Rules for remote file entries and the recovery of a failed file connection.

/// Whether another dial may fix a network failure with this stable code.
/// Codes that need the user to sign in, review the network or edit the host
/// are not retried, nor is a cancelled dial.
pub fn dial_retryable(code: &str) -> bool {
    !matches!(
        code,
        "NEEDS_LOGIN"
            | "LOGIN_EXPIRED"
            | "NEEDS_MACHINE_AUTH"
            | "PROXY_AUTH"
            | "PROXY_TLS"
            | "PROXY_NO_UDP"
            | "PROXY_REFUSED"
            | "INVALID_ARGUMENT"
            | "CONTROL_CHANGED"
            | "NOT_IN_TAILNET"
            | "NAME_NOT_FOUND"
            | "CANCELLED"
    )
}
