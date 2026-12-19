// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! How one forwarded connection copies and ends, without I/O.

/// How the local socket ends.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Local {
    /// An orderly close after every remote byte was copied.
    Fin,
    /// A reset, so that a truncated response never looks complete.
    Rst,
}

/// How the remote channel ends.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Remote {
    /// Hand the drained channel back for an orderly close.
    Finish,
    Close,
}

/// Only a fully copied remote end allows a clean local close. Only a
/// connection whose two directions both completed hands its channel back.
pub(crate) fn release(evicted: bool, remote_eof: bool, completed: bool) -> (Local, Remote) {
    let local = if evicted || !remote_eof {
        Local::Rst
    } else {
        Local::Fin
    };
    let remote = if completed {
        Remote::Finish
    } else {
        Remote::Close
    };
    (local, remote)
}

/// One step of the local-to-remote direction.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Upload {
    /// A local read: `None` when it failed, `Some(0)` at end of input.
    Read(Option<usize>),
    /// A remote write or, after end of input, the remote half close.
    Sent {
        ok: bool,
        eof: bool,
        peer_closed_cleanly: bool,
    },
    /// The remote side closed the channel while the client sent nothing.
    Closed { cleanly: bool },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Step {
    Write,
    ShutdownWrite,
    Continue,
    Done,
    /// The peer closed after a complete response; stop uploading quietly.
    EarlyResponse,
    Fail,
}

/// A local read failure always aborts. Only a failed remote write can mean
/// that a complete early response still needs to reach the client.
pub(crate) fn upload(event: Upload) -> Step {
    match event {
        Upload::Read(None) => Step::Fail,
        Upload::Read(Some(0)) => Step::ShutdownWrite,
        Upload::Read(Some(_)) => Step::Write,
        Upload::Sent { ok: true, eof, .. } => {
            if eof {
                Step::Done
            } else {
                Step::Continue
            }
        }
        Upload::Sent {
            ok: false,
            peer_closed_cleanly: true,
            ..
        } => Step::EarlyResponse,
        Upload::Sent { ok: false, .. } => Step::Fail,
        // A full close after a complete response ends uploading like a
        // refused write would; end of input alone never comes here.
        Upload::Closed { cleanly: true } => Step::EarlyResponse,
        Upload::Closed { cleanly: false } => Step::Fail,
    }
}

/// After an early response, unread request bytes would turn the close into a
/// reset. Drain them for a bounded time once the response end was sent.
pub(crate) fn drain(early_response: bool, output_shut: bool) -> bool {
    early_response && output_shut
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_end_state_chooses_one_local_and_one_remote_close() {
        let table = [
            ((false, false, false), (Local::Rst, Remote::Close)),
            ((false, false, true), (Local::Rst, Remote::Finish)),
            ((false, true, false), (Local::Fin, Remote::Close)),
            ((false, true, true), (Local::Fin, Remote::Finish)),
            ((true, false, false), (Local::Rst, Remote::Close)),
            ((true, false, true), (Local::Rst, Remote::Finish)),
            ((true, true, false), (Local::Rst, Remote::Close)),
            ((true, true, true), (Local::Rst, Remote::Finish)),
        ];
        for ((evicted, eof, completed), expected) in table {
            assert_eq!(
                release(evicted, eof, completed),
                expected,
                "{evicted} {eof} {completed}"
            );
        }
    }

    #[test]
    fn upload_steps() {
        assert_eq!(upload(Upload::Read(None)), Step::Fail);
        assert_eq!(upload(Upload::Read(Some(0))), Step::ShutdownWrite);
        assert_eq!(upload(Upload::Read(Some(5))), Step::Write);
        let sent = |ok, eof, peer_closed_cleanly| {
            upload(Upload::Sent {
                ok,
                eof,
                peer_closed_cleanly,
            })
        };
        assert_eq!(sent(true, false, false), Step::Continue);
        assert_eq!(sent(true, true, false), Step::Done);
        for eof in [false, true] {
            assert_eq!(sent(false, eof, true), Step::EarlyResponse);
            assert_eq!(sent(false, eof, false), Step::Fail);
        }
        assert_eq!(
            upload(Upload::Closed { cleanly: true }),
            Step::EarlyResponse
        );
        assert_eq!(upload(Upload::Closed { cleanly: false }), Step::Fail);
        assert!(drain(true, true));
        assert!(!drain(true, false) && !drain(false, true) && !drain(false, false));
    }
}
