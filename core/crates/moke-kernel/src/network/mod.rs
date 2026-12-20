// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The network runtime: one executor per network owns its state machine,
//! instances and retirement; a coordinator holds the responsibility and
//! holder tables, call quotas, ticks and recovery rounds. Calls into the
//! network bridge go through [bridge::NetBridge].

pub mod bridge;
pub mod fake;
pub mod scope;

#[cfg(test)]
mod tests;
