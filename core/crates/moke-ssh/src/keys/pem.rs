// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! RFC 1421 style PEM blocks with optional `Name: value` headers, read one after another.
//!
//! Text before a block is skipped; a block's `-----END <label>-----` line must start at the
//! beginning of a line; body lines are trimmed and joined before base64 decoding.

use zeroize::Zeroizing;

use super::decode_base64;
use super::text::trim_ascii_controls;

pub(crate) struct PemBlock {
    pub(crate) label: String,
    pub(crate) headers: Vec<(String, String)>,
    pub(crate) body: Zeroizing<Vec<u8>>,
}

impl PemBlock {
    pub(crate) fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k == name)
            .map(|(_, v)| v.as_str())
    }
}

/// A block was opened but could not be read to its end.
#[derive(Debug)]
pub(crate) struct Malformed;

pub(crate) struct PemReader<'a> {
    lines: std::str::Split<'a, char>,
}

impl<'a> PemReader<'a> {
    pub(crate) fn new(text: &'a str) -> Self {
        Self {
            lines: text.split('\n'),
        }
    }

    /// The next block, `Ok(None)` when no further well-formed `BEGIN` line exists.
    pub(crate) fn next_block(&mut self) -> Result<Option<PemBlock>, Malformed> {
        let Some(begin) = self.lines.by_ref().find(|l| l.starts_with("-----BEGIN ")) else {
            return Ok(None);
        };
        let rest = trim_ascii_controls(&begin["-----BEGIN ".len()..]);
        let label = match rest.find('-') {
            Some(i) if i > 0 && rest.ends_with("-----") && rest.len() - i == 5 => &rest[..i],
            _ => return Ok(None),
        };
        let end = format!("-----END {label}-----");
        let mut headers = Vec::new();
        let mut body = Vec::new();
        loop {
            let Some(line) = self.lines.next() else {
                return Err(Malformed);
            };
            if let Some(i) = line.find(':') {
                headers.push((
                    line[..i].to_owned(),
                    trim_ascii_controls(&line[i + 1..]).to_owned(),
                ));
                continue;
            }
            if line.starts_with(&end) {
                break;
            }
            body.push(trim_ascii_controls(line));
        }
        let body = decode_base64(&Zeroizing::new(body.concat())).ok_or(Malformed)?;
        Ok(Some(PemBlock {
            label: label.to_owned(),
            headers,
            body,
        }))
    }

    /// The first block of the text.
    pub(crate) fn first(text: &'a str) -> Result<Option<PemBlock>, Malformed> {
        Self::new(text).next_block()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_blocks_with_headers_and_skips_leading_text() {
        let text = "junk\n-----BEGIN A B-----\nProc-Type: 4,ENCRYPTED\n\n QUJD \n-----END A B-----\n-----BEGIN C-----\nRA==\n-----END C-----";
        let mut reader = PemReader::new(text);
        let a = reader.next_block().unwrap().unwrap();
        assert_eq!(a.label, "A B");
        assert_eq!(a.header("Proc-Type"), Some("4,ENCRYPTED"));
        assert_eq!(a.body.as_slice(), b"ABC");
        let c = reader.next_block().unwrap().unwrap();
        assert_eq!(c.body.as_slice(), b"D");
        assert!(reader.next_block().unwrap().is_none());
    }

    #[test]
    fn indented_end_line_is_malformed() {
        let text = "-----BEGIN X-----\nQUJD\n   -----END X-----";
        assert!(PemReader::first(text).is_err());
    }
}
