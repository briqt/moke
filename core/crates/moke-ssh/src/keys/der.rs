// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Minimal DER reader and writer for the handful of private key structures we accept.

pub(crate) const SEQUENCE: u8 = 0x30;
pub(crate) const INTEGER: u8 = 0x02;
pub(crate) const OCTET_STRING: u8 = 0x04;
pub(crate) const OID: u8 = 0x06;

pub(crate) mod oid {
    pub(crate) const RSA: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01];
    pub(crate) const DSA: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x38, 0x04, 0x01];
    pub(crate) const EC: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01];
    pub(crate) const P256: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07];
    pub(crate) const P384: &[u8] = &[0x2b, 0x81, 0x04, 0x00, 0x22];
    pub(crate) const P521: &[u8] = &[0x2b, 0x81, 0x04, 0x00, 0x23];
    pub(crate) const ED25519: &[u8] = &[0x2b, 0x65, 0x70];
    const PKCS5: [u8; 8] = [0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x05];
    const PKCS12_PBE: [u8; 9] = [0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x0c, 0x01];

    /// Last arc of `1.2.840.113549.1.5.n` (PKCS #5 schemes), if `oid` is one.
    pub(crate) fn pkcs5_arc(oid: &[u8]) -> Option<u8> {
        (oid.len() == 9 && oid[..8] == PKCS5).then(|| oid[8])
    }

    /// Last arc of `1.2.840.113549.1.12.1.n` (PKCS #12 password-based encryption), if `oid` is one.
    pub(crate) fn pkcs12_arc(oid: &[u8]) -> Option<u8> {
        (oid.len() == 10 && oid[..9] == PKCS12_PBE).then(|| oid[9])
    }
}

/// One DER element: tag, content and the whole encoding.
pub(crate) type Element<'a> = (u8, &'a [u8], &'a [u8]);

#[derive(Clone, Copy)]
pub(crate) struct Der<'a> {
    buf: &'a [u8],
}

impl<'a> Der<'a> {
    pub(crate) fn new(buf: &'a [u8]) -> Self {
        Self { buf }
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.buf.is_empty()
    }

    /// Reads one element; returns its tag, its content and the whole encoding.
    pub(crate) fn any(&mut self) -> Option<Element<'a>> {
        let tag = *self.buf.first()?;
        let first = *self.buf.get(1)?;
        let (len, header) = if first < 0x80 {
            (usize::from(first), 2)
        } else {
            let n = usize::from(first & 0x7f);
            if n == 0 || n > 4 {
                return None;
            }
            let bytes = self.buf.get(2..2 + n)?;
            let len = bytes
                .iter()
                .fold(0usize, |acc, b| (acc << 8) | usize::from(*b));
            (len, 2 + n)
        };
        let end = header.checked_add(len)?;
        let whole = self.buf.get(..end)?;
        self.buf = &self.buf[end..];
        Some((tag, &whole[header..], whole))
    }

    pub(crate) fn expect(&mut self, tag: u8) -> Option<&'a [u8]> {
        match self.any()? {
            (t, content, _) if t == tag => Some(content),
            _ => None,
        }
    }

    pub(crate) fn sequence(&mut self) -> Option<Der<'a>> {
        self.expect(SEQUENCE).map(Der::new)
    }

    /// A non-negative INTEGER as big-endian magnitude without leading zeros.
    pub(crate) fn uint(&mut self) -> Option<&'a [u8]> {
        let content = self.expect(INTEGER)?;
        if content.is_empty() || content[0] & 0x80 != 0 {
            return None;
        }
        let start = content
            .iter()
            .position(|b| *b != 0)
            .unwrap_or(content.len());
        Some(&content[start..])
    }

    pub(crate) fn small_uint(&mut self) -> Option<u64> {
        let magnitude = self.uint()?;
        if magnitude.len() > 8 {
            return None;
        }
        Some(
            magnitude
                .iter()
                .fold(0u64, |acc, b| (acc << 8) | u64::from(*b)),
        )
    }

    pub(crate) fn octets(&mut self) -> Option<&'a [u8]> {
        self.expect(OCTET_STRING)
    }

    pub(crate) fn oid(&mut self) -> Option<&'a [u8]> {
        self.expect(OID)
    }

    /// An `AlgorithmIdentifier`: the OID and the raw encoding of its parameters, if any.
    pub(crate) fn algorithm(&mut self) -> Option<(&'a [u8], Option<Element<'a>>)> {
        let mut seq = self.sequence()?;
        let oid = seq.oid()?;
        let params = if seq.is_empty() {
            None
        } else {
            Some(seq.any()?)
        };
        seq.is_empty().then_some((oid, params))
    }
}

fn push_len(out: &mut Vec<u8>, len: usize) {
    if len < 0x80 {
        out.push(len as u8);
    } else {
        let bytes = len.to_be_bytes();
        let skip = bytes
            .iter()
            .position(|b| *b != 0)
            .unwrap_or(bytes.len() - 1);
        out.push(0x80 | (bytes.len() - skip) as u8);
        out.extend_from_slice(&bytes[skip..]);
    }
}

/// Encodes a SEQUENCE of non-negative INTEGERs given as big-endian magnitudes.
pub(crate) fn encode_uint_sequence(values: &[&[u8]]) -> Vec<u8> {
    let mut body = Vec::new();
    for value in values {
        let start = value.iter().position(|b| *b != 0).unwrap_or(value.len());
        let magnitude = &value[start..];
        let pad = magnitude.first().is_none_or(|b| *b & 0x80 != 0);
        body.push(INTEGER);
        push_len(&mut body, magnitude.len() + usize::from(pad));
        if pad {
            body.push(0);
        }
        body.extend_from_slice(magnitude);
    }
    let mut out = vec![SEQUENCE];
    push_len(&mut out, body.len());
    out.extend_from_slice(&body);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips_integer_sequences() {
        let big = [0xffu8; 200];
        let der = encode_uint_sequence(&[&[0], &[0x00, 0x7f], &big]);
        let mut seq = Der::new(&der).sequence().unwrap();
        assert_eq!(seq.small_uint(), Some(0));
        assert_eq!(seq.uint(), Some(&[0x7f][..]));
        assert_eq!(seq.uint(), Some(&big[..]));
        assert!(seq.is_empty());
    }

    #[test]
    fn rejects_truncated_and_indefinite_lengths() {
        assert!(Der::new(&[0x30, 0x05, 0x02]).any().is_none());
        assert!(Der::new(&[0x30, 0x80, 0x00, 0x00]).any().is_none());
        assert!(Der::new(&[0x02, 0x01, 0x80]).uint().is_none());
    }
}
