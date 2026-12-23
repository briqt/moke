// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Responsibility records. Every bridge call, ticket and relay has one
//! record whose stage only moves forward: registered, held, returning,
//! settled. Consumption, revocation, a waiter leaving, a late receipt and a
//! refused delivery are all events submitted to that record; the first one
//! that applies takes effect and the rest change nothing. Call slots belong
//! to calls, not to records: a held resource occupies no slot.

use super::codes::NetCode;
use std::time::Duration;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// A one-time dial ticket; returned with `CancelDial`.
    Ticket,
    /// A datagram relay; returned with `CloseRelay`.
    Relay,
    /// A call without a resource. When its waiter has left, the result of a
    /// lifecycle call (start, stop, logout) still goes to the network state
    /// machine and the result of a read is dropped.
    Call { lifecycle: bool },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stage {
    Registered,
    /// Opened but not delivered: the caller is reviewing its route. The
    /// count includes the review in progress.
    Review(u8),
    /// Delivered and not yet consumed or returned.
    Held,
    Returning,
    Settled,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Record {
    pub kind: Kind,
    pub stage: Stage,
    pub revoked: bool,
    /// Someone still waits for the opening call's result.
    pub waiter: bool,
    /// The admitted request whose settlement drives this record. `None`
    /// before the request was admitted and while a return waits to be resent.
    pub call: Option<u64>,
    /// Return calls that ended without a success receipt.
    pub failures: u32,
}

/// What the network's admission check says when an opened resource reaches
/// its delivery point.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Verdict {
    Deliver,
    /// Only the route lineage moved: the caller reviews the route first.
    Review,
    Forbid(NetCode),
}

/// How a request ended, as the ledger reports it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Settlement {
    /// Refused admission, closed before delivery, or answered "not executed".
    NotExecuted,
    /// The deadline passed; the receipt is still to come.
    Overdue,
    /// A generic failure: no result and no further receipt.
    Failed,
    Error(NetCode),
    /// Success. For an opening call this carries the delivery verdict; for
    /// other calls the verdict is not used.
    Done(Verdict),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Event {
    /// The request was admitted with this request number.
    Sent(u64),
    /// A settlement for request `serial`; `None` for a refused admission.
    Settle {
        serial: Option<u64>,
        how: Settlement,
    },
    /// The caller finished the review it was sent on in round `round`; the
    /// verdict is made again with the new grant at the delivery point. A
    /// result for any other round changes nothing.
    Reviewed {
        round: u8,
        verdict: Verdict,
    },
    Revoke {
        waiter_left: bool,
    },
    /// The dial completed through the ticket; Go now counts it.
    Consume,
}

/// At most one per transition.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Action {
    Deliver,
    Tell(NetCode),
    /// Review the route; the result names this round.
    Review(u8),
    /// Send the return call; tell the waiter the code, if it still waits.
    Return(Option<NetCode>),
    /// Send the return call again, for the same user name or relay, after
    /// this delay.
    ReturnLater(Duration),
    /// The waiter stops waiting; the record keeps its responsibility.
    Overdue,
    /// Give the call's result to its waiter.
    Answer,
    /// Give a lifecycle call's result to the network state machine.
    Machine,
    Discard,
}

/// Reviews of one opened resource, the first included.
pub const REVIEWS: u8 = 3;

impl Record {
    /// A record for a call that is about to be sent, with its waiter.
    pub fn open(kind: Kind) -> Self {
        Self {
            kind,
            stage: Stage::Registered,
            revoked: false,
            waiter: true,
            call: None,
            failures: 0,
        }
    }

    /// Registered, under review, held and returning records are still the
    /// network's responsibility.
    pub fn outstanding(&self) -> bool {
        self.stage != Stage::Settled
    }
}

/// 0.5 s after the first failed return, doubling, at most 5 s.
pub fn return_delay(failures: u32) -> Duration {
    let millis = 500u64.saturating_mul(1 << failures.saturating_sub(1).min(4));
    Duration::from_millis(millis.min(5000))
}

pub fn step(mut r: Record, event: Event) -> (Record, Option<Action>) {
    use Stage::*;
    if r.stage == Settled {
        return (r, None);
    }
    let action = match event {
        Event::Sent(serial) => {
            if r.call.is_none() && matches!(r.stage, Registered | Returning) {
                r.call = Some(serial);
            }
            None
        }
        // A settlement for any other request, such as a superseded return
        // that answers late, frees only its own slot.
        Event::Settle { serial, how } => {
            if serial != r.call || !matches!(r.stage, Registered | Returning) {
                return (r, None);
            }
            match (r.kind, r.stage) {
                (Kind::Call { lifecycle }, _) => settle_call(&mut r, how, lifecycle),
                (_, Registered) => settle_open(&mut r, how),
                _ => settle_return(&mut r, how),
            }
        }
        Event::Reviewed { round, verdict } => match r.stage {
            Review(done) if done == round => match verdict {
                Verdict::Deliver => {
                    r.stage = Held;
                    Some(Action::Deliver)
                }
                Verdict::Review if done < REVIEWS => {
                    r.stage = Review(done + 1);
                    Some(Action::Review(done + 1))
                }
                Verdict::Review => give_back(&mut r, Some(NetCode::Busy)),
                Verdict::Forbid(code) => give_back(&mut r, Some(code)),
            },
            _ => None,
        },
        Event::Revoke { waiter_left } => {
            let waited = r.waiter;
            if waiter_left {
                r.waiter = false;
            }
            match r.stage {
                // The opening result is still unknown: closing a relay now
                // would not stop a later open from succeeding.
                Registered => {
                    r.revoked = true;
                    None
                }
                Review(_) => {
                    let tell = (waited && !waiter_left).then_some(NetCode::Cancelled);
                    give_back(&mut r, tell)
                }
                Held => give_back(&mut r, None),
                _ => None,
            }
        }
        Event::Consume => {
            if r.stage == Held && r.kind == Kind::Ticket {
                r.stage = Settled;
            }
            None
        }
    };
    (r, action)
}

fn give_back(r: &mut Record, tell: Option<NetCode>) -> Option<Action> {
    r.revoked = true;
    r.stage = Stage::Returning;
    Some(Action::Return(tell))
}

fn settle_open(r: &mut Record, how: Settlement) -> Option<Action> {
    let tell = |r: &Record, code| r.waiter.then_some(Action::Tell(code));
    if how == Settlement::Overdue {
        return std::mem::replace(&mut r.waiter, false).then_some(Action::Overdue);
    }
    r.call = None;
    match how {
        Settlement::NotExecuted => {
            r.stage = Stage::Settled;
            tell(r, NetCode::Busy)
        }
        Settlement::Failed => {
            r.stage = Stage::Settled;
            tell(r, NetCode::Internal)
        }
        Settlement::Error(code) => {
            r.stage = Stage::Settled;
            tell(r, code)
        }
        Settlement::Done(verdict) => match verdict {
            Verdict::Forbid(code) => {
                let tell = r.waiter.then_some(code);
                give_back(r, tell)
            }
            _ if r.revoked || !r.waiter => {
                let tell = r.waiter.then_some(NetCode::Cancelled);
                give_back(r, tell)
            }
            Verdict::Deliver => {
                r.stage = Stage::Held;
                Some(Action::Deliver)
            }
            Verdict::Review => {
                r.stage = Stage::Review(1);
                Some(Action::Review(1))
            }
        },
        Settlement::Overdue => unreachable!(),
    }
}

// Only a success receipt proves that Go finished the return. Every other
// ending is retried for the same user name or relay, which is idempotent.
fn settle_return(r: &mut Record, how: Settlement) -> Option<Action> {
    r.call = None;
    if let Settlement::Done(_) = how {
        r.stage = Stage::Settled;
        return None;
    }
    r.failures += 1;
    Some(Action::ReturnLater(return_delay(r.failures)))
}

fn settle_call(r: &mut Record, how: Settlement, lifecycle: bool) -> Option<Action> {
    if how == Settlement::Overdue {
        return std::mem::replace(&mut r.waiter, false).then_some(Action::Overdue);
    }
    r.call = None;
    r.stage = Stage::Settled;
    Some(if r.waiter {
        Action::Answer
    } else if lifecycle {
        Action::Machine
    } else {
        Action::Discard
    })
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Channel {
    Normal,
    /// `CancelDial` and `CloseRelay`, which never wait behind normal calls.
    Release,
    File,
    /// `RefreshLocalRelay`, which waits for a proxy that may not answer for
    /// long. Nothing else waits behind it.
    Refresh,
}

impl Channel {
    pub const fn limit(self) -> u8 {
        match self {
            Self::Normal => 8,
            Self::Release => 4,
            Self::File => 2,
            // One for each relay that the bridge can hold.
            Self::Refresh => 64,
        }
    }
}

/// Calls in flight per channel. A call takes a slot when it is sent and
/// gives it back at its final settlement; an overdue call keeps its slot
/// until its receipt arrives.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Quota {
    used: [u8; 4],
}

impl Quota {
    pub fn take(&mut self, channel: Channel) -> bool {
        let used = &mut self.used[channel as usize];
        let free = *used < channel.limit();
        if free {
            *used += 1;
        }
        free
    }

    pub fn give(&mut self, channel: Channel) {
        let used = &mut self.used[channel as usize];
        *used = used.saturating_sub(1);
    }

    pub fn used(&self, channel: Channel) -> u8 {
        self.used[channel as usize]
    }
}

impl Settlement {
    /// Whether this ends the call and frees its slot.
    pub fn final_for_call(&self) -> bool {
        *self != Self::Overdue
    }
}
