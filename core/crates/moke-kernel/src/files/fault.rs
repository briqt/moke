// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What a file owner reports, and which failures a browse may retry once on
//! a new connection.
use moke_domain::network::codes::NetCode;
use moke_ssh::{IoKind, SshError};

/// Why the host refused to hand over a local file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LocalRefusal {
    Denied,
    Missing,
    Unreadable,
    Busy,
    Other,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum FileError {
    /// The connection could not be established. The host renders the
    /// failure it recorded for `dial`, the request number of that dial's
    /// preparation, when it has one, otherwise this error. `None` when the
    /// host never received that preparation.
    Connect {
        error: SshError,
        dial: Option<u64>,
    },
    Operation {
        error: SshError,
    },
    Local {
        kind: LocalRefusal,
    },
    /// A directory where a file was expected.
    Directory,
    /// The owner reached a quota or its retained results are full.
    Busy,
    /// The owner is closed or unknown.
    Gone,
    /// The connection leads to another server than the text came from.
    /// Nothing was sent to it.
    OtherServer,
    /// The connection a question was asked on ended, and its answer with
    /// it. Nothing was sent.
    OtherConnection,
    Cancelled,
    /// What was listed is no longer what it was, or that cannot be told.
    /// Nothing was changed.
    Stale,
    /// A directory changed while it was being deleted. Some of what it held
    /// may be gone.
    PartlyDeleted,
}

/// One failed dial: its error, whether the host reported its own failure
/// during that dial, and the request number of its preparation once the host
/// could receive it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Dialed {
    pub error: SshError,
    pub host: bool,
    pub dial: Option<u64>,
}

const NO_CONNECTION: u32 = 6;
const CONNECTION_LOST: u32 = 7;

/// Whether a failed browse may reconnect once. A rejected identity or
/// approval, a server without SFTP, a refused route, a network that needs the
/// user, a cancellation and a status a live server sent all need explicit
/// recovery instead.
/// `host_reported` says the host failed the dial with a reason of its own:
/// a refused route, a rejected identity or approval.
pub fn browse_retry(error: &SshError, host_reported: bool) -> bool {
    match error {
        SshError::Cancelled
        | SshError::HostKeyRejected
        | SshError::HostKeyChanged
        | SshError::OtherHostKey
        | SshError::AuthFailed
        | SshError::NoSftp
        | SshError::AuthInput
        | SshError::TailscaleAuth { .. } => false,
        SshError::Dial { code } => NetCode::parse(code).retryable(),
        SshError::Callback => !host_reported,
        SshError::Sftp { status } => matches!(*status, NO_CONNECTION | CONNECTION_LOST),
        SshError::Io { .. } | SshError::Protocol { .. } => true,
    }
}

/// Whether the network failed on the way to the server, as when it has just
/// changed. Stricter than [browse_retry]: what the server answered or refused
/// is not that, nor is a failure whose cause is not known.
pub fn network_lost(error: &SshError) -> bool {
    match error {
        SshError::Io { kind } => match kind {
            IoKind::Timeout | IoKind::Unreachable | IoKind::UnknownHost | IoKind::Reset => true,
            IoKind::Refused | IoKind::Other => false,
        },
        SshError::Dial { code } => matches!(
            NetCode::parse(code),
            NetCode::ProxyUnreachable | NetCode::TargetUnreachable | NetCode::Timeout
        ),
        SshError::Sftp { status } => matches!(*status, NO_CONNECTION | CONNECTION_LOST),
        SshError::Cancelled
        | SshError::HostKeyRejected
        | SshError::HostKeyChanged
        | SshError::OtherHostKey
        | SshError::AuthFailed
        | SshError::NoSftp
        | SshError::AuthInput
        | SshError::TailscaleAuth { .. }
        | SshError::Callback
        | SshError::Protocol { .. } => false,
    }
}

/// Whether a live server answered with a refusal. Without one nothing is known.
pub fn refused(error: &SshError) -> bool {
    matches!(error, SshError::Sftp { status } if !matches!(*status, NO_CONNECTION | CONNECTION_LOST))
}

impl FileError {
    /// See [browse_retry]. A local failure inside a pass restarts that pass.
    pub fn browse_retry(&self, host_reported: bool) -> bool {
        match self {
            Self::Connect { error, .. } => browse_retry(error, host_reported),
            Self::Operation { error } => browse_retry(error, false),
            Self::Local { .. } => true,
            Self::Directory
            | Self::Busy
            | Self::Gone
            | Self::OtherServer
            | Self::OtherConnection
            | Self::Cancelled
            | Self::Stale
            | Self::PartlyDeleted => false,
        }
    }
    pub fn operation(error: SshError) -> Self {
        match error {
            SshError::Cancelled => Self::Cancelled,
            error => Self::Operation { error },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use moke_ssh::TailscaleAuthKind;

    fn error(value: &serde_json::Value) -> SshError {
        let kind = value["kind"].as_str().unwrap();
        match kind {
            "Dial" => SshError::Dial {
                code: value["code"].as_str().unwrap().into(),
            },
            "Io" => SshError::Io {
                kind: match value["io"].as_str().unwrap() {
                    "Timeout" => IoKind::Timeout,
                    "Refused" => IoKind::Refused,
                    "Unreachable" => IoKind::Unreachable,
                    "UnknownHost" => IoKind::UnknownHost,
                    "Reset" => IoKind::Reset,
                    _ => IoKind::Other,
                },
            },
            "HostKeyRejected" => SshError::HostKeyRejected,
            "HostKeyChanged" => SshError::HostKeyChanged,
            "AuthFailed" => SshError::AuthFailed,
            "NoSftp" => SshError::NoSftp,
            "AuthInput" => SshError::AuthInput,
            "TailscaleAuth" => SshError::TailscaleAuth {
                kind: match value["approval"].as_str().unwrap() {
                    "Cancelled" => TailscaleAuthKind::Cancelled,
                    "TimedOut" => TailscaleAuthKind::TimedOut,
                    _ => TailscaleAuthKind::Rejected,
                },
                detail: String::new(),
            },
            "Sftp" => SshError::Sftp {
                status: value["status"].as_u64().unwrap() as u32,
            },
            "Cancelled" => SshError::Cancelled,
            "Callback" => SshError::Callback,
            "Protocol" => SshError::Protocol {
                reason: "x".into(),
            },
            other => panic!("unknown error {other}"),
        }
    }

    #[test]
    fn only_a_failure_on_the_way_is_a_lost_network() {
        let io = |kind| SshError::Io { kind };
        let dial = |code: &str| SshError::Dial { code: code.into() };
        for lost in [
            io(IoKind::Timeout),
            io(IoKind::Unreachable),
            io(IoKind::UnknownHost),
            io(IoKind::Reset),
            dial("TARGET_UNREACHABLE"),
            dial("PROXY_UNREACHABLE"),
            dial("TIMEOUT"),
            SshError::Sftp { status: 6 },
            SshError::Sftp { status: 7 },
        ] {
            assert!(network_lost(&lost), "{lost:?}");
        }
        for kept in [
            io(IoKind::Refused),
            io(IoKind::Other),
            dial("TARGET_REFUSED"),
            dial("PROXY_AUTH"),
            dial("NEEDS_LOGIN"),
            dial("ROUTE_CHANGED"),
            dial("INTERNAL"),
            dial("unknown"),
            SshError::Sftp { status: 2 },
            SshError::Sftp { status: 3 },
            SshError::Sftp { status: 4 },
            SshError::HostKeyRejected,
            SshError::HostKeyChanged,
            SshError::OtherHostKey,
            SshError::AuthFailed,
            SshError::AuthInput,
            SshError::TailscaleAuth {
                kind: TailscaleAuthKind::TimedOut,
                detail: String::new(),
            },
            SshError::Callback,
            SshError::Cancelled,
            SshError::NoSftp,
            SshError::Protocol {
                reason: "unexpected packet".into(),
            },
        ] {
            assert!(!network_lost(&kept), "{kept:?}");
        }
    }

    #[test]
    fn browse_retry_matches_the_shared_golden_table() {
        let table: serde_json::Value = serde_json::from_str(include_str!(
            "../../tests/fixtures/files_retry_golden.json"
        ))
        .unwrap();
        let rows = table["rows"].as_array().unwrap();
        assert!(rows.len() >= 30);
        for row in rows {
            // The host fails a dial with a reason of its own only for these
            // records; a network failure carries its code instead.
            let host = matches!(
                row["host"].as_str(),
                Some("route" | "identity" | "approval" | "network")
            );
            let failure = match row["stage"].as_str().unwrap() {
                "connect" => FileError::Connect {
                    error: error(&row["error"]),
                    dial: None,
                },
                "operation" => FileError::operation(error(&row["error"])),
                "directory" => FileError::Directory,
                "local" => FileError::Local {
                    kind: LocalRefusal::Other,
                },
                stage => panic!("unknown stage {stage}"),
            };
            assert_eq!(
                failure.browse_retry(host),
                row["retry"].as_bool().unwrap(),
                "{row}"
            );
        }
    }
}
