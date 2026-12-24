// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Error model shared by every SSH operation.
//!
//! Each variant maps onto one failure the app already distinguishes (network dial, socket
//! errors, host key trust, authentication, SFTP status, cancellation, failing callbacks), so a
//! host can translate it without inspecting messages. Upstream error types are folded into
//! these variants here and never escape the crate.

use std::fmt;
use std::io;

/// Socket-level failure class.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IoKind {
    Timeout,
    Refused,
    Unreachable,
    UnknownHost,
    Reset,
    Other,
}

/// Why an approval-based (`none` method) authentication ended without success.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TailscaleAuthKind {
    Cancelled,
    TimedOut,
    Rejected,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SshError {
    /// The host's network layer refused to open a route; `code` is its stable error code.
    Dial { code: String },
    /// Socket failure while connecting or during the session.
    Io { kind: IoKind },
    /// The host key was not trusted.
    HostKeyRejected,
    /// The host key differs from the one recorded for this host.
    HostKeyChanged,
    /// The host key is not one this route is for. The host was not asked.
    OtherHostKey,
    /// The server refused every offered credential.
    AuthFailed,
    /// Approval-based authentication failed. `detail` never contains server-provided text.
    TailscaleAuth {
        kind: TailscaleAuthKind,
        detail: String,
    },
    /// The SFTP server answered with a non-OK status code.
    Sftp { status: u32 },
    /// The server lets this user in but serves no files that this client could
    /// read: it refuses SFTP, something else answers in its place, or it speaks
    /// another version. Another connection changes nothing.
    NoSftp,
    /// The operation was cancelled by the caller.
    Cancelled,
    /// A host callback failed; the host keeps its own exception and rethrows it.
    Callback,
    /// Any other protocol or implementation failure.
    Protocol { reason: String },
    /// The server asks for something only the user knows, such as a code, or
    /// waits for an approval elsewhere, and this connection has no terminal.
    AuthInput,
}

impl fmt::Display for SshError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Dial { code } => write!(f, "network dial failed: {code}"),
            Self::Io { kind } => write!(f, "connection error: {kind:?}"),
            Self::HostKeyRejected => f.write_str("host key rejected"),
            Self::OtherHostKey => f.write_str("another host key than expected"),
            Self::HostKeyChanged => f.write_str("host key changed"),
            Self::AuthFailed => f.write_str("authentication failed"),
            Self::TailscaleAuth { kind, .. } => write!(f, "approval authentication: {kind:?}"),
            Self::Sftp { status } => write!(f, "SFTP status {status}"),
            Self::NoSftp => f.write_str("no usable SFTP on this server"),
            Self::Cancelled => f.write_str("cancelled"),
            Self::Callback => f.write_str("host callback failed"),
            Self::Protocol { reason } => write!(f, "SSH protocol error: {reason}"),
            Self::AuthInput => f.write_str("the server asks for input to sign in"),
        }
    }
}

impl std::error::Error for SshError {}

impl SshError {
    pub(crate) fn protocol(reason: impl Into<String>) -> Self {
        Self::Protocol {
            reason: reason.into(),
        }
    }
}

impl IoKind {
    pub fn of(error: &io::Error) -> Self {
        use io::ErrorKind as K;
        match error.kind() {
            K::TimedOut => Self::Timeout,
            K::ConnectionRefused => Self::Refused,
            K::HostUnreachable | K::NetworkUnreachable | K::AddrNotAvailable => Self::Unreachable,
            K::ConnectionReset | K::ConnectionAborted | K::BrokenPipe | K::UnexpectedEof => {
                Self::Reset
            }
            _ => Self::Other,
        }
    }
}

impl From<io::Error> for SshError {
    fn from(error: io::Error) -> Self {
        Self::Io {
            kind: IoKind::of(&error),
        }
    }
}

impl From<tokio::time::error::Elapsed> for SshError {
    fn from(_: tokio::time::error::Elapsed) -> Self {
        Self::Io {
            kind: IoKind::Timeout,
        }
    }
}

impl From<russh::Error> for SshError {
    fn from(error: russh::Error) -> Self {
        use russh::Error as E;
        match error {
            E::IO(e) => e.into(),
            E::Keys(russh::keys::Error::IO(e)) => e.into(),
            E::ConnectionTimeout | E::KeepaliveTimeout | E::InactivityTimeout | E::Elapsed(_) => {
                Self::Io {
                    kind: IoKind::Timeout,
                }
            }
            E::HUP | E::Disconnect | E::SendError | E::RecvError => Self::Io {
                kind: IoKind::Reset,
            },
            E::UnknownKey => Self::HostKeyRejected,
            E::KeyChanged { .. } => Self::HostKeyChanged,
            E::NotAuthenticated | E::NoAuthMethod => Self::AuthFailed,
            other => Self::protocol(other.to_string()),
        }
    }
}

impl From<russh_sftp::client::error::Error> for SshError {
    fn from(error: russh_sftp::client::error::Error) -> Self {
        use russh_sftp::client::error::Error as E;
        match error {
            E::Status(status) => Self::Sftp {
                status: status.status_code as u32,
            },
            E::Timeout => Self::Io {
                kind: IoKind::Timeout,
            },
            // The SFTP reader reports transport EOF by dropping the pending
            // reply senders. File EOF is a separate, successful STATUS reply.
            E::UnexpectedBehavior(ref message) | E::IO(ref message)
                if matches!(
                    message.as_str(),
                    "sender dropped"
                        | "session closed"
                        | "Unexpected EOF on stream"
                        | "EOF"
                        | "unexpected end of file"
                        | "failed to fill whole buffer"
                ) || message.starts_with("SendError: ")
                    || message.starts_with("RecvError: ") =>
            {
                Self::Io {
                    kind: IoKind::Reset,
                }
            }
            E::IO(_) => Self::Io {
                kind: IoKind::Other,
            },
            other => Self::protocol(other.to_string()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn io_errors_map_to_kinds() {
        let cases = [
            (io::ErrorKind::TimedOut, IoKind::Timeout),
            (io::ErrorKind::ConnectionRefused, IoKind::Refused),
            (io::ErrorKind::HostUnreachable, IoKind::Unreachable),
            (io::ErrorKind::NetworkUnreachable, IoKind::Unreachable),
            (io::ErrorKind::ConnectionReset, IoKind::Reset),
            (io::ErrorKind::UnexpectedEof, IoKind::Reset),
            (io::ErrorKind::PermissionDenied, IoKind::Other),
        ];
        for (kind, want) in cases {
            assert_eq!(
                SshError::from(io::Error::from(kind)),
                SshError::Io { kind: want },
                "{kind:?}"
            );
        }
    }

    #[test]
    fn russh_errors_fold_into_the_model() {
        let refused = russh::Error::IO(io::Error::from(io::ErrorKind::ConnectionRefused));
        assert_eq!(
            SshError::from(refused),
            SshError::Io {
                kind: IoKind::Refused
            }
        );
        assert_eq!(
            SshError::from(russh::Error::UnknownKey),
            SshError::HostKeyRejected
        );
        assert_eq!(
            SshError::from(russh::Error::KeyChanged { line: 3 }),
            SshError::HostKeyChanged
        );
        assert_eq!(
            SshError::from(russh::Error::NoAuthMethod),
            SshError::AuthFailed
        );
        assert_eq!(
            SshError::from(russh::Error::KeepaliveTimeout),
            SshError::Io {
                kind: IoKind::Timeout
            }
        );
        assert_eq!(
            SshError::from(russh::Error::HUP),
            SshError::Io {
                kind: IoKind::Reset
            }
        );
        assert!(matches!(
            SshError::from(russh::Error::Kex),
            SshError::Protocol { .. }
        ));
    }

    #[test]
    fn sftp_disconnect_is_retryable_but_malformed_packets_are_not() {
        use russh_sftp::client::error::Error as E;
        for failure in [
            E::UnexpectedBehavior("sender dropped".into()),
            E::UnexpectedBehavior("session closed".into()),
            E::from(io::Error::from(io::ErrorKind::UnexpectedEof)),
            E::UnexpectedBehavior("Unexpected EOF on stream".into()),
            E::from(tokio::sync::mpsc::error::SendError(())),
        ] {
            assert_eq!(
                SshError::from(failure),
                SshError::Io {
                    kind: IoKind::Reset
                }
            );
        }
        for failure in [
            E::UnexpectedPacket,
            E::UnexpectedBehavior("Duplicate version".into()),
        ] {
            assert!(matches!(SshError::from(failure), SshError::Protocol { .. }));
        }
    }

    #[test]
    fn sftp_status_keeps_the_wire_code() {
        use russh_sftp::protocol::{Status, StatusCode};
        let status = Status {
            id: 7,
            status_code: StatusCode::NoSuchFile,
            error_message: "missing".into(),
            language_tag: "en".into(),
        };
        assert_eq!(
            SshError::from(russh_sftp::client::error::Error::Status(status)),
            SshError::Sftp { status: 2 }
        );
        assert_eq!(
            SshError::from(russh_sftp::client::error::Error::Timeout),
            SshError::Io {
                kind: IoKind::Timeout
            }
        );
    }
}
