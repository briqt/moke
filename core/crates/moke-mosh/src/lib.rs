// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Datagram and state synchronization rules for a mobile terminal.
//! Each session has one owner. The caller supplies monotonic time,
//! authenticated peer addressing, randomness and display storage.

#![forbid(unsafe_code)]

/// Monotonic milliseconds in two clock domains, sampled together.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct Time {
    /// Includes time spent suspended.
    pub elapsed: u64,
    /// Excludes time spent suspended.
    pub runnable: u64,
}

/// Character dimensions. Pixel sizes never cross the wire.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Grid {
    pub cols: u16,
    pub rows: u16,
}

impl Grid {
    /// Initial screen for a server started without a controlling terminal.
    pub const INITIAL: Self = Self { cols: 80, rows: 24 };
}

/// An ordered input event. A failed admission leaves ownership with the caller.
pub enum Input<'a> {
    Keys(&'a [u8]),
    Resize(Grid),
}

/// Visibility observed at the first received fragment. None is irrevocable.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct Visibility(pub Option<u64>);

/// A display candidate relative to an exact retained state.
pub struct Update<'a> {
    pub base: u64,
    /// On success release protocol references below this number.
    pub discard: u64,
    /// False for a late dependency that must not change the live display.
    pub publish: bool,
    pub number: u64,
    pub visibility: Visibility,
    pub changes: &'a [Change],
}

#[cfg_attr(test, derive(Debug, PartialEq))]
pub enum Change {
    Draw(Vec<u8>),
    Resize(Grid),
    Echo(u64),
}

/// Receipt from the protocol screen store, independent of view delivery.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Receipt {
    Stored,
    Full,
    Invalid,
}

mod codec;
mod input;
mod payload;
mod predict;
mod protocol;
mod transport;

pub use predict::{Glyph, Position, Predictor, Screen, Shadow, ShadowCell};
pub use protocol::{Decoded, Peer, Pending, Phase, SendResult, Status};

pub use codec::Instruction;
pub use transport::{Assembly, Reception, Transport};

/// Errors carry no peer-supplied bytes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    Key,
    Limit,
    Exhausted,
    Malformed,
    Version,
    Closed,
    Busy,
    /// The peer never showed a first screen in time.
    NoAnswer,
}

type Result<T> = std::result::Result<T, Error>;
