// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The boundary between one ordered terminal owner and a replaceable link.
//! A link reads, writes and closes. Process, descriptor, key and protocol
//! state stay inside the link implementation.
use super::*;
use crate::rules::Login;
use moke_domain::{TmuxSystem, tmux_machine::TmuxReady};
use moke_ssh::HostKeys;
use std::any::Any;

pub type Io<T> = Pin<Box<dyn Future<Output = T> + Send>>;

/// Whether the link's output is what the remote side sent or what a local
/// client drew. One value per link.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Origin {
    Remote,
    /// Sent by a console host on Windows, which draws its screen again after
    /// every change of size.
    Console,
    Rendered,
}

/// At least one field is not empty.
#[derive(Default)]
pub struct Chunk {
    /// Bytes for the session terminal.
    pub display: Vec<u8>,
    /// Link protocol replies in wire form. The owner queues them without interpreting them.
    pub wire: Vec<u8>,
    /// The peer asked for the current size, after `wire`.
    pub size_due: bool,
}
pub enum Received {
    /// Ordered presentation, independent of link replies and view frames.
    Paint(crate::udp::Offer),
    /// No further writes. The reader still owns the tail of the screen.
    Draining,
    Output(Chunk),
    /// The link came up, but its peer never showed anything in time.
    Unanswered,
    /// `exit` is the exit status of the remote command, if the link knows it.
    Ended {
        exit: Option<u32>,
    },
}

/// A failed write. After a fatal one the owner stops writing and keeps
/// reading to the end; a recoverable one leaves the writer running.
#[derive(Debug)]
pub enum WriteError {
    Recoverable,
    Fatal(SshError),
}
impl From<SshError> for WriteError {
    fn from(error: SshError) -> Self {
        Self::Fatal(error)
    }
}

/// The owner holds at most one pending read and one pending write, each
/// until it completes, so neither has to survive cancellation. `read` is not
/// called again after `Ended` or an error. A link encodes each write by its
/// protocol state at that point in the write order. `close` never blocks and
/// may be called more than once; late cleanup belongs to the link.
pub trait Link: Send + Sync + 'static {
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>>;
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>>;
    /// Spacing within a run of ordinary window changes, unless a program that
    /// covers the screen answers one of them earlier.
    fn resize_interval(&self) -> Duration {
        Duration::from_millis(100)
    }
    fn presentation(&self) -> Option<crate::udp::Control> {
        None
    }
    fn close(&self);
}

/// Keeps a borrowed connection from being retired while held.
pub type Hold = Box<dyn Any + Send + Sync>;

/// Why a provider has nothing to give.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Unreached {
    /// What answers now showed another host key than the server the session
    /// is on. Nothing was sent to it, not even a login.
    OtherServer,
    /// The command did not end by itself in time, so its channel was closed
    /// from this side.
    Unfinished,
    /// The server asks for input to sign in, which only the terminal can take.
    Asks,
    Failed,
}
impl From<SshError> for Unreached {
    fn from(error: SshError) -> Self {
        match error {
            SshError::OtherHostKey => Self::OtherServer,
            SshError::AuthInput => Self::Asks,
            _ => Self::Failed,
        }
    }
}

/// A provider of secure shell connections that connects on demand, always to
/// the server the session is on.
pub trait Lend: Send + Sync + 'static {
    /// Runs one command on a connection the provider owns.
    fn command(&self, script: String) -> Io<Result<String, Unreached>>;
    /// A connection to forward through, kept until the token drops.
    fn hold(&self) -> Io<Result<(Arc<SshSession>, Hold), Unreached>>;
    /// Like `hold`, for a caller already running on the provider's runtime:
    /// the borrow then runs within the caller's own task.
    fn hold_here(&self) -> Io<Result<(Arc<SshSession>, Hold), Unreached>> {
        self.hold()
    }
    /// Channel opens shared by this provider's commands and forwards.
    /// `None` gives forwards the session's own budget.
    fn openings(&self) -> Option<Arc<tokio::sync::Semaphore>> {
        None
    }
}

/// What multiplexer observation and forwarding may borrow.
pub enum Lender {
    /// The link's own connection.
    Route(Arc<SshSession>),
    Pool(Arc<dyn Lend>),
}

/// What an established link offers the owner.
pub struct Live {
    pub link: Arc<dyn Link>,
    pub origin: Origin,
    pub login: Login,
    /// Multiplexer facts reported once the terminal is ready. `None` reports none.
    pub tmux: Option<TmuxReady>,
    /// The system the server was found to run, if anything had to know.
    pub system: Option<TmuxSystem>,
    /// Secure shell access that observation and forwarding may borrow.
    pub lend: Option<Lender>,
    /// The address actually dialed for the target when it differs from its
    /// name, so that later connections reach the same address.
    pub dial: Option<String>,
    /// The server the link is on, by the key each hop of its secure shell
    /// connection showed. `None` for a link without one to the target.
    pub server: Option<HostKeys>,
    /// Command name for the notice after a nonzero remote exit. `None` shows no notice.
    pub exit_notice: Option<String>,
    /// The link's private control. The owner only keeps it while ready.
    pub extension: Option<Arc<dyn Any + Send + Sync>>,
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
        let rejected = matches!(
            error,
            SshError::HostKeyRejected | SshError::HostKeyChanged | SshError::OtherHostKey
        );
        let key = match &error {
            SshError::Io { kind } => format!("{kind:?}"),
            SshError::AuthFailed => "Auth".into(),
            SshError::TailscaleAuth { kind, .. } => format!("{kind:?}"),
            SshError::Protocol { .. } => "Protocol".into(),
            SshError::OtherHostKey => "OtherServer".into(),
            _ => String::new(),
        };
        Self {
            error,
            key,
            rejected,
        }
    }
}

/// A link setting the host may replace at any time, such as a character set.
pub type Setting = Arc<dyn Any + Send + Sync>;

/// Inputs available while a link is being established. Stages follow the
/// platform requests; localized lines go through `Platform::notices`.
pub struct Opening {
    pub platform: Arc<Platform>,
    /// The latest terminal size while connecting.
    pub size: watch::Receiver<Size>,
    /// The setting the host chose last, from admission until the session
    /// ends. The link applies it where it reads and writes.
    pub settings: watch::Receiver<Option<Setting>>,
    /// Becomes true once the session is stopped. A link that must decide
    /// whether to start remote work reads it under its lock, which orders
    /// that decision against the stop.
    pub stop: watch::Receiver<bool>,
}
/// Dropping the returned future abandons the attempt.
pub type Connector = Box<dyn FnOnce(Opening) -> Io<Result<Live, Failure>> + Send>;

/// How a session takes part in the application multiplexer.
pub enum Membership {
    /// Outside the multiplexer. Refused while its connection is registered.
    Absent,
    /// Its secure shell data connection is registered with the multiplexer.
    Data(SshExecutor),
    /// Its secure shell control connection, beside a data path of its own,
    /// is registered with the multiplexer.
    Control(SshExecutor),
}

/// Closes an established link on every exit path, including cancellation
/// and unwinding, without waiting for its last reference to be released.
pub(super) struct Closer(pub(super) Arc<dyn Link>);
impl Drop for Closer {
    fn drop(&mut self) {
        self.0.close();
    }
}
