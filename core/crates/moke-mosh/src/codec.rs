// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The wire schema uses nested length-delimited extensions. Decode borrowed
//! fields first, without allocating a tree of untrusted repeated messages.

use crate::{Error, Result};
use prost::encoding::{self, WireType};

#[cfg_attr(test, derive(Debug, PartialEq))]
pub struct Instruction {
    pub old: u64,
    pub new: u64,
    pub ack: u64,
    pub discard: u64,
    pub diff: Vec<u8>,
}

pub(super) fn number(out: &mut Vec<u8>, tag: u32, value: u64) {
    encoding::uint64::encode(tag, &value, out);
}

pub(super) fn bytes(out: &mut Vec<u8>, tag: u32, value: &[u8]) {
    encoding::encode_key(tag, WireType::LengthDelimited, out);
    encoding::encode_varint(value.len() as u64, out);
    out.extend_from_slice(value);
}

pub(super) struct Fields<'a>(pub &'a [u8]);

impl<'a> Fields<'a> {
    pub fn next(&mut self) -> Result<Option<(u32, WireType)>> {
        if self.0.is_empty() {
            return Ok(None);
        }
        encoding::decode_key(&mut self.0)
            .map(Some)
            .map_err(|_| Error::Malformed)
    }

    pub fn skip(&mut self, tag: u32, kind: WireType) -> Result<()> {
        encoding::skip_field(kind, tag, &mut self.0, Default::default())
            .map_err(|_| Error::Malformed)
    }

    pub fn number(&mut self, kind: WireType) -> Result<u64> {
        if kind != WireType::Varint {
            return Err(Error::Malformed);
        }
        encoding::decode_varint(&mut self.0).map_err(|_| Error::Malformed)
    }

    pub fn bytes(&mut self, kind: WireType) -> Result<&'a [u8]> {
        if kind != WireType::LengthDelimited {
            return Err(Error::Malformed);
        }
        let len = encoding::decode_length_delimiter(&mut self.0).map_err(|_| Error::Malformed)?;
        self.0.split_off(..len).ok_or(Error::Malformed)
    }
}

impl Instruction {
    pub(super) fn encode(&self, padding: &[u8]) -> Result<Vec<u8>> {
        if padding.len() > 16 || self.diff.len() > super::transport::MAX_BYTES {
            return Err(Error::Limit);
        }
        let mut out = Vec::new();
        for (tag, n) in [
            (1, 2),
            (2, self.old),
            (3, self.new),
            (4, self.ack),
            (5, self.discard),
        ] {
            number(&mut out, tag, n);
        }
        bytes(&mut out, 6, &self.diff);
        bytes(&mut out, 7, padding);
        Ok(out)
    }

    pub(super) fn decode(data: &[u8]) -> Result<Self> {
        let mut fields = Fields(data);
        let mut values = [None; 5];
        let mut diff = None;
        while let Some((tag, kind)) = fields.next()? {
            match tag {
                1..=5 => values[tag as usize - 1] = Some(fields.number(kind)?),
                6 => diff = Some(fields.bytes(kind)?),
                7 => {
                    fields.bytes(kind)?;
                }
                _ => fields.skip(tag, kind)?,
            }
        }
        let [
            Some(version),
            Some(old),
            Some(new),
            Some(ack),
            Some(discard),
        ] = values
        else {
            return Err(Error::Malformed);
        };
        if version != 2 {
            return Err(Error::Version);
        }
        let diff = diff.unwrap_or_default();
        if discard > old || (new <= old && !(old == u64::MAX && new == old && diff.is_empty())) {
            return Err(Error::Malformed);
        }
        Ok(Self {
            old,
            new,
            ack,
            discard,
            diff: diff.to_vec(),
        })
    }
}
