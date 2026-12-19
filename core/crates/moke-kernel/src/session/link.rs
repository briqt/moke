// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The boundary between one ordered terminal owner and a replaceable link.
//! A link reads, writes and closes. Process, descriptor, key and protocol
//! state stay inside the link implementation.
use super::*;
use crate::rules::Login;
use moke_domain::tmux_machine::TmuxReady;

pub type Io<T> = Pin<Box<dyn Future<Output = T> + Send>>;

pub struct Chunk {
    /// Bytes for the session terminal.
    pub display: Vec<u8>,
}
pub enum Received {
    Output(Chunk),
    /// `exit` is the exit status of the remote command.
    Ended {
        exit: Option<u32>,
    },
}

/// The owner holds at most one pending read and one pending write, each
/// until it completes, so neither has to survive cancellation. `read` is not
/// called again after `Ended` or an error. After a failed write the owner
/// stops writing and keeps reading to the end. `close` never blocks and may be
/// called more than once; late cleanup belongs to the link.
pub trait Link: Send + Sync + 'static {
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>>;
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), SshError>>;
    fn close(&self);
}

/// What an established link offers the owner.
pub struct Live {
    pub link: Arc<dyn Link>,
    pub login: Login,
    /// Multiplexer facts reported once the terminal is ready. `None` reports none.
    pub tmux: Option<TmuxReady>,
    /// A secure shell connection that observation and forwarding may borrow.
    pub lend: Option<Arc<SshSession>>,
    /// Command name for the notice after a nonzero remote exit. `None` shows no notice.
    pub exit_notice: Option<String>,
}

pub struct Failure {
    /// Kept for the host's own translation and recovery advice.
    pub error: SshError,
    /// Key into the localized failure lines. Unknown keys use the generic line.
    pub key: String,
    /// A rejected identity ends in `Stage::Rejected` instead of `Failed`.
    pub rejected: bool,
}
impl From<SshError> for Failure {
    fn from(error: SshError) -> Self {
        let rejected = matches!(error, SshError::HostKeyRejected | SshError::HostKeyChanged);
        let key = match &error {
            SshError::Io { kind } => format!("{kind:?}"),
            SshError::AuthFailed => "Auth".into(),
            SshError::TailscaleAuth { kind, .. } => format!("{kind:?}"),
            SshError::Protocol { .. } => "Protocol".into(),
            _ => String::new(),
        };
        Self {
            error,
            key,
            rejected,
        }
    }
}

/// Inputs available while a link is being established. Stages follow the
/// platform requests; localized lines go through `Platform::notices`.
pub struct Opening {
    pub platform: Arc<Platform>,
    /// The latest terminal size while connecting.
    pub size: watch::Receiver<Size>,
}
/// Dropping the returned future abandons the attempt.
pub type Connector = Box<dyn FnOnce(Opening) -> Io<Result<Live, Failure>> + Send>;

/// How a session takes part in the application multiplexer.
pub enum Membership {
    /// Its secure shell data connection is registered with the multiplexer.
    Data(SshExecutor),
}

/// Closes an established link on every exit path, including cancellation
/// and unwinding, without waiting for its last reference to be released.
pub(super) struct Closer(pub(super) Arc<dyn Link>);
impl Drop for Closer {
    fn drop(&mut self) {
        self.0.close();
    }
}
