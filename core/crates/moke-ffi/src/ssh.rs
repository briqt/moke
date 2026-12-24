// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_ssh as ssh;
#[derive(uniffi::Enum, Debug)]
pub enum SshIoKind {
    Timeout,
    Refused,
    Unreachable,
    UnknownHost,
    Reset,
    Other,
}

#[derive(uniffi::Enum, Debug)]
pub enum SshApprovalKind {
    Cancelled,
    TimedOut,
    Rejected,
}

#[derive(uniffi::Error, Debug)]
pub enum SshError {
    Dial {
        code: String,
    },
    Io {
        kind: SshIoKind,
    },
    HostKeyRejected,
    HostKeyChanged,
    AuthFailed,
    TailscaleAuth {
        kind: SshApprovalKind,
        detail: String,
    },
    Sftp {
        status: u32,
    },
    Cancelled,
    Callback,
    Protocol {
        reason: String,
    },
    NoSftp,
    AuthInput,
}

impl std::fmt::Display for SshError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for SshError {}

impl From<ssh::SshError> for SshError {
    fn from(error: ssh::SshError) -> Self {
        use ssh::{IoKind as I, SshError as E, TailscaleAuthKind as A};
        match error {
            E::Dial { code } => Self::Dial { code },
            E::Io { kind } => Self::Io {
                kind: match kind {
                    I::Timeout => SshIoKind::Timeout,
                    I::Refused => SshIoKind::Refused,
                    I::Unreachable => SshIoKind::Unreachable,
                    I::UnknownHost => SshIoKind::UnknownHost,
                    I::Reset => SshIoKind::Reset,
                    I::Other => SshIoKind::Other,
                },
            },
            // A file page reports it as another server before it gets here.
            E::HostKeyRejected | E::OtherHostKey => Self::HostKeyRejected,
            E::HostKeyChanged => Self::HostKeyChanged,
            E::AuthFailed => Self::AuthFailed,
            E::TailscaleAuth { kind, detail } => Self::TailscaleAuth {
                kind: match kind {
                    A::Cancelled => SshApprovalKind::Cancelled,
                    A::TimedOut => SshApprovalKind::TimedOut,
                    A::Rejected => SshApprovalKind::Rejected,
                },
                detail,
            },
            E::Cancelled => Self::Cancelled,
            E::Callback => Self::Callback,
            E::Protocol { reason } => Self::Protocol { reason },
            E::Sftp { status } => Self::Sftp { status },
            E::NoSftp => Self::NoSftp,
            E::AuthInput => Self::AuthInput,
        }
    }
}

#[derive(uniffi::Record)]
pub struct SshHostKeyInfo {
    pub key_type: String,
    pub sha256: String,
    pub legacy_spki_sha256: Option<String>,
}

#[derive(uniffi::Enum)]
pub enum SshHostKeyVerdict {
    Trust,
    Reject,
    Changed,
}
