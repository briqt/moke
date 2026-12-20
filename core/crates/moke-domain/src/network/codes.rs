// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Stable network error codes, the recovery each one offers, and whether
//! another dial may succeed. The network bridge reports failures as
//! `{"code": ..., "detail": ...}`; the detail is for diagnostics only.

use super::json_text;
use serde_json::Value;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum NetCode {
    InvalidArgument,
    NotInitialized,
    NotStarted,
    AlreadyStarted,
    Limit,
    Busy,
    NeedsLogin,
    NeedsMachineAuth,
    LoginExpired,
    NotReady,
    NotInTailnet,
    NameNotFound,
    ProxyUnreachable,
    ProxyAuth,
    ProxyRefused,
    ProxyTls,
    ProxyNoUdp,
    TargetRefused,
    TargetUnreachable,
    PeerCapMismatch,
    Timeout,
    Internal,
    /// The control server differs from the one the identity was made with.
    ControlChanged,
    /// The operation is no longer current.
    Cancelled,
    /// The stored network or route no longer matches what the operation was
    /// authorized with.
    RouteChanged,
}

/// What a failure asks the user to do.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Recovery {
    LoginNetwork,
    ViewNetwork,
    EditNetwork,
    EditHost,
    Retry,
}

use NetCode::*;
use Recovery::*;

const TABLE: [(NetCode, &str, Option<Recovery>); 25] = [
    (InvalidArgument, "INVALID_ARGUMENT", Some(EditNetwork)),
    (NotInitialized, "NOT_INITIALIZED", Some(Retry)),
    (NotStarted, "NOT_STARTED", Some(Retry)),
    (AlreadyStarted, "ALREADY_STARTED", Some(Retry)),
    (Limit, "LIMIT", Some(Retry)),
    (Busy, "BUSY", Some(Retry)),
    (NeedsLogin, "NEEDS_LOGIN", Some(LoginNetwork)),
    (NeedsMachineAuth, "NEEDS_MACHINE_AUTH", Some(ViewNetwork)),
    (LoginExpired, "LOGIN_EXPIRED", Some(LoginNetwork)),
    (NotReady, "NOT_READY", Some(Retry)),
    (NotInTailnet, "NOT_IN_TAILNET", Some(EditHost)),
    (NameNotFound, "NAME_NOT_FOUND", Some(EditHost)),
    (ProxyUnreachable, "PROXY_UNREACHABLE", Some(Retry)),
    (ProxyAuth, "PROXY_AUTH", Some(EditNetwork)),
    (ProxyRefused, "PROXY_REFUSED", Some(EditNetwork)),
    (ProxyTls, "PROXY_TLS", Some(EditNetwork)),
    (ProxyNoUdp, "PROXY_NO_UDP", Some(EditNetwork)),
    (TargetRefused, "TARGET_REFUSED", Some(Retry)),
    (TargetUnreachable, "TARGET_UNREACHABLE", Some(Retry)),
    (PeerCapMismatch, "PEER_CAP_MISMATCH", Some(Retry)),
    (Timeout, "TIMEOUT", Some(Retry)),
    (Internal, "INTERNAL", Some(Retry)),
    (ControlChanged, "CONTROL_CHANGED", Some(EditNetwork)),
    (Cancelled, "CANCELLED", None),
    (RouteChanged, "ROUTE_CHANGED", Some(EditHost)),
];

impl NetCode {
    /// An unknown code is an internal failure.
    pub fn parse(code: &str) -> Self {
        TABLE
            .iter()
            .find(|(_, name, _)| *name == code)
            .map_or(Internal, |(c, _, _)| *c)
    }

    fn row(self) -> &'static (NetCode, &'static str, Option<Recovery>) {
        TABLE.iter().find(|(c, _, _)| *c == self).unwrap()
    }

    pub fn as_str(self) -> &'static str {
        self.row().1
    }

    /// `None` for a cancellation, which needs no recovery.
    pub fn recovery(self) -> Option<Recovery> {
        self.row().2
    }

    /// Whether another dial may fix this failure. Failures that need the user
    /// to sign in, review the network or edit the host are not retried, nor
    /// is a cancelled dial.
    pub fn retryable(self) -> bool {
        self.recovery() == Some(Retry)
    }

    /// The code a person is told about: running out of network instances
    /// reads like a network that is still in use.
    pub fn shown(self) -> Self {
        match self {
            Limit => Busy,
            code => code,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NetError {
    pub code: NetCode,
    pub detail: String,
}

impl NetError {
    /// A bridge error message. Anything but a JSON object is an internal
    /// failure with the whole message as its detail; a missing or blank code
    /// is an internal failure too.
    pub fn parse(message: &str) -> Self {
        let Ok(Value::Object(error)) = serde_json::from_str(message) else {
            return Self {
                code: Internal,
                detail: message.to_owned(),
            };
        };
        let code = json_text(error.get("code"));
        Self {
            code: if crate::blank(&code) {
                Internal
            } else {
                NetCode::parse(&code)
            },
            detail: json_text(error.get("detail")),
        }
    }
}
