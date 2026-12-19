// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The mosh link: an SSH bootstrap, a resource guard, an on-demand control
//! connection and a replaceable local client.
// The link is wired in by a later step; until then only tests use it.
#![allow(dead_code)]
mod client;
mod guard;
#[cfg(unix)]
mod pty;
mod remote;
#[cfg(test)]
mod tests;
