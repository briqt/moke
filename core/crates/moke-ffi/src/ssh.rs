// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

/// Version of the SSH core linked into this library.
#[uniffi::export]
pub fn ssh_core_version() -> String {
    moke_ssh::version().to_owned()
}

use moke_ssh as ssh;
use std::sync::Arc;
use std::time::Duration;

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
}

impl std::fmt::Display for SshError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for SshError {}

impl From<uniffi::UnexpectedUniFFICallbackError> for SshError {
    fn from(_: uniffi::UnexpectedUniFFICallbackError) -> Self {
        Self::Callback
    }
}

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
            E::HostKeyRejected => Self::HostKeyRejected,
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
        }
    }
}

#[derive(uniffi::Enum)]
pub enum SshHop {
    Jump,
    Target,
}

impl From<ssh::Hop> for SshHop {
    fn from(hop: ssh::Hop) -> Self {
        match hop {
            ssh::Hop::Jump => Self::Jump,
            ssh::Hop::Target => Self::Target,
        }
    }
}

#[derive(uniffi::Record)]
pub struct SshTarget {
    pub host: String,
    pub port: u16,
    pub user: String,
}

impl From<SshTarget> for ssh::Target {
    fn from(value: SshTarget) -> Self {
        Self {
            host: value.host,
            port: value.port,
            user: value.user,
        }
    }
}

#[derive(uniffi::Record)]
pub struct SshConnectSpec {
    pub target: SshTarget,
    pub jump: Option<SshTarget>,
    pub keepalive: bool,
    pub trust_wait: bool,
}

#[derive(uniffi::Record)]
pub struct SshDialTicket {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
}

impl From<&ssh::DialTicket> for SshDialTicket {
    fn from(t: &ssh::DialTicket) -> Self {
        Self {
            host: t.host.clone(),
            port: t.port,
            username: t.username.clone(),
            password: t.password.clone(),
        }
    }
}

#[derive(uniffi::Enum)]
pub enum SshCredential {
    Password {
        value: String,
    },
    Key {
        pem: String,
        passphrase: Option<String>,
    },
    None,
}

#[derive(uniffi::Record)]
pub struct SshHostKeyInfo {
    pub key_type: String,
    pub sha256: String,
    pub legacy_spki_sha256: Option<String>,
}

impl From<&ssh::HostKeyInfo> for SshHostKeyInfo {
    fn from(key: &ssh::HostKeyInfo) -> Self {
        Self {
            key_type: key.key_type.clone(),
            sha256: key.fingerprint(),
            legacy_spki_sha256: key.legacy_spki_sha256.clone(),
        }
    }
}

#[derive(uniffi::Enum)]
pub enum SshHostKeyVerdict {
    Trust,
    Reject,
    Changed,
}

#[uniffi::export(foreign)]
pub trait SshHooks: Send + Sync {
    fn before_dial(&self, hop: SshHop) -> Result<(), SshError>;
    fn open_dial(&self, hop: SshHop) -> Result<Option<SshDialTicket>, SshError>;
    fn dial_error(&self, ticket: SshDialTicket) -> Result<Option<String>, SshError>;
    fn cancel_dial(&self, ticket: SshDialTicket) -> Result<(), SshError>;
    fn verify_host_key(
        &self,
        hop: SshHop,
        key: SshHostKeyInfo,
    ) -> Result<SshHostKeyVerdict, SshError>;
    fn credentials(&self, hop: SshHop) -> Result<SshCredential, SshError>;
    fn auth_banner(&self, hop: SshHop, text: String) -> Result<(), SshError>;
}

struct Hooks(Arc<dyn SshHooks>);

// A callback failure is rethrown by the host, never converted to a direct dial or authentication fallback.
fn callback(_: SshError) -> ssh::SshError {
    ssh::SshError::Callback
}

impl ssh::SshHooks for Hooks {
    fn before_dial(&self, hop: ssh::Hop) -> Result<(), ssh::SshError> {
        self.0.before_dial(hop.into()).map_err(callback)
    }

    fn open_dial(&self, hop: ssh::Hop) -> Result<Option<ssh::DialTicket>, ssh::SshError> {
        Ok(self
            .0
            .open_dial(hop.into())
            .map_err(callback)?
            .map(|t| ssh::DialTicket {
                host: t.host,
                port: t.port,
                username: t.username,
                password: t.password,
            }))
    }

    fn dial_error(&self, t: &ssh::DialTicket) -> Result<Option<String>, ssh::SshError> {
        self.0.dial_error(t.into()).map_err(callback)
    }

    fn cancel_dial(&self, t: &ssh::DialTicket) -> Result<(), ssh::SshError> {
        self.0.cancel_dial(t.into()).map_err(callback)
    }

    fn verify_host_key(
        &self,
        hop: ssh::Hop,
        key: &ssh::HostKeyInfo,
    ) -> Result<ssh::HostKeyVerdict, ssh::SshError> {
        Ok(
            match self
                .0
                .verify_host_key(hop.into(), key.into())
                .map_err(callback)?
            {
                SshHostKeyVerdict::Trust => ssh::HostKeyVerdict::Trust,
                SshHostKeyVerdict::Reject => ssh::HostKeyVerdict::Reject,
                SshHostKeyVerdict::Changed => ssh::HostKeyVerdict::Changed,
            },
        )
    }

    fn credentials(&self, hop: ssh::Hop) -> Result<ssh::Credential, ssh::SshError> {
        Ok(match self.0.credentials(hop.into()).map_err(callback)? {
            SshCredential::Password { value } => ssh::Credential::Password(value),
            SshCredential::Key { pem, passphrase } => ssh::Credential::Key { pem, passphrase },
            SshCredential::None => ssh::Credential::None,
        })
    }

    fn auth_banner(&self, hop: ssh::Hop, text: &str) -> Result<(), ssh::SshError> {
        self.0
            .auth_banner(hop.into(), text.to_owned())
            .map_err(callback)
    }
}

#[derive(uniffi::Object)]
pub struct SshConnect(ssh::SshConnect);

#[uniffi::export]
impl SshConnect {
    #[uniffi::constructor]
    pub fn new(spec: SshConnectSpec, hooks: Arc<dyn SshHooks>) -> Arc<Self> {
        let options = ssh::ConnectOptions {
            keepalive: spec.keepalive,
            trust_wait: spec.trust_wait,
        };
        Arc::new(Self(ssh::SshConnect::new(
            spec.target.into(),
            spec.jump.map(Into::into),
            options,
            Arc::new(Hooks(hooks)),
        )))
    }

    pub fn cancel(&self) {
        self.0.cancel()
    }

    pub fn connect(&self) -> Result<Arc<SshConnection>, SshError> {
        let executor = &crate::legacy::kernel().ssh;
        Ok(Arc::new(SshConnection(crate::legacy::wait(
            executor,
            self.0.connect(executor.clone()),
        )?)))
    }
}

#[derive(uniffi::Object)]
pub struct SshConnection(ssh::SshSession);

#[uniffi::export]
impl SshConnection {
    pub fn disconnect(&self) {
        self.0.close()
    }
    pub fn alive(&self) -> bool {
        self.0.alive()
    }
    pub fn received_bytes(&self) -> u64 {
        self.0.received_bytes()
    }
    pub fn ping(&self) -> bool {
        crate::legacy::wait(self.0.executor(), self.0.ping())
    }
    /// Wait off the UI thread for either hop to end or for a local disconnect.
    pub fn wait_disconnected(&self) {
        crate::legacy::wait(self.0.executor(), self.0.wait_disconnected())
    }
    pub fn open_shell(
        &self,
        pty: crate::SshPty,
        command: Option<String>,
    ) -> Result<Arc<crate::SshShell>, SshError> {
        Ok(Arc::new(crate::SshShell(crate::legacy::wait(
            self.0.executor(),
            self.0.open_shell(pty.into(), command.as_deref()),
        )?)))
    }
    pub fn open_direct_tcpip(
        &self,
        host: String,
        port: u16,
    ) -> Result<Arc<crate::SshStream>, SshError> {
        Ok(Arc::new(crate::SshStream(crate::legacy::wait(
            self.0.executor(),
            self.0.open_direct_tcpip(&host, port),
        )?)))
    }
    pub fn open_sftp(&self) -> Result<Arc<crate::SftpClient>, SshError> {
        Ok(Arc::new(crate::SftpClient(crate::legacy::wait(
            self.0.executor(),
            self.0.open_sftp(),
        )?)))
    }
    pub fn open_exec(&self) -> Result<Arc<SshExecHandle>, SshError> {
        Ok(Arc::new(SshExecHandle(crate::legacy::wait(
            self.0.executor(),
            self.0.open_exec(),
        )?)))
    }
}

#[derive(uniffi::Object)]
pub struct SshExecHandle(ssh::ExecChannel);

#[derive(uniffi::Record)]
pub struct SshExecResult {
    pub still_open: bool,
    pub exit_status: Option<u32>,
    pub stdout: Option<String>,
    pub stderr: Option<String>,
}

#[uniffi::export]
impl SshExecHandle {
    pub fn cancel(&self) {
        self.0.close()
    }

    pub fn run(
        &self,
        command: String,
        timeout_seconds: u64,
        read_stderr: bool,
    ) -> Result<SshExecResult, SshError> {
        let limit = Duration::from_secs(timeout_seconds);
        Ok(
            match crate::legacy::wait(self.0.executor(), self.0.run(&command, limit, read_stderr))?
            {
                ssh::ExecOutcome::StillOpen => SshExecResult {
                    still_open: true,
                    exit_status: None,
                    stdout: None,
                    stderr: None,
                },
                ssh::ExecOutcome::Closed {
                    exit_status,
                    stdout,
                    stderr,
                } => SshExecResult {
                    still_open: false,
                    exit_status,
                    stdout,
                    stderr,
                },
            },
        )
    }
}
