// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! SSH wire reader used to vet untrusted key headers before any expensive work.

/// Longest length-prefixed field accepted while pre-checking key headers.
const MAX_FIELD: u32 = 32768;

pub(crate) struct Reader<'a> {
    buf: &'a [u8],
}

impl<'a> Reader<'a> {
    pub(crate) fn new(buf: &'a [u8]) -> Self {
        Self { buf }
    }

    pub(crate) fn remaining(&self) -> usize {
        self.buf.len()
    }

    pub(crate) fn raw(&mut self, n: usize) -> Option<&'a [u8]> {
        let out = self.buf.get(..n)?;
        self.buf = &self.buf[n..];
        Some(out)
    }

    pub(crate) fn u32(&mut self) -> Option<u32> {
        let b = self.raw(4)?;
        Some(u32::from_be_bytes([b[0], b[1], b[2], b[3]]))
    }

    /// A `string` field of at most 32 KiB.
    pub(crate) fn bytes(&mut self) -> Option<&'a [u8]> {
        let len = self.u32()?;
        if len > MAX_FIELD {
            return None;
        }
        self.raw(len as usize)
    }
}
