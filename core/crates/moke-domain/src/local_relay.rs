// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The loopback hop from the datagram client to the network bridge's relay.
//!
//! Each datagram toward the server travels as one version byte, the original
//! datagram unchanged, and an HMAC-SHA256 tag over a fixed label, the sending
//! and listening loopback ports (big-endian) and the datagram. The key is
//! random for each relay lease and unrelated to the session key: it proves
//! the sender to the relay and can decrypt nothing. The relay strips the
//! wrapping, so the server receives the original datagram; replies are not
//! wrapped.

use sha2::{Digest, Sha256};

pub const VERSION: u8 = 1;
pub const KEY_LEN: usize = 32;
pub const TAG_LEN: usize = 32;
/// Bytes the wrapping adds to a datagram on the loopback hop only.
pub const OVERHEAD: usize = 1 + TAG_LEN;

const LABEL: &[u8] = b"moke-relay-v1";
const BLOCK: usize = 64;

/// RFC 2104 over SHA-256, for keys no longer than one block.
fn hmac(key: &[u8], parts: &[&[u8]]) -> [u8; TAG_LEN] {
    assert!(key.len() <= BLOCK);
    let mut pad = [0u8; BLOCK];
    pad[..key.len()].copy_from_slice(key);
    pad.iter_mut().for_each(|b| *b ^= 0x36);
    let mut inner = Sha256::new();
    inner.update(pad);
    for part in parts {
        inner.update(part);
    }
    let inner = inner.finalize();
    // 0x36 ^ 0x5c: turn the inner pad into the outer pad in place.
    pad.iter_mut().for_each(|b| *b ^= 0x6a);
    let mut outer = Sha256::new();
    outer.update(pad);
    outer.update(inner);
    // Best effort: the hash state keeps no promise of being wiped.
    pad.fill(0);
    std::hint::black_box(&pad);
    outer.finalize().into()
}

fn tag(key: &[u8; KEY_LEN], source: u16, relay: u16, datagram: &[u8]) -> [u8; TAG_LEN] {
    hmac(
        key,
        &[LABEL, &source.to_be_bytes(), &relay.to_be_bytes(), datagram],
    )
}

/// Wraps `datagram`, sent from loopback port `source` to the relay listening
/// on loopback port `relay`.
pub fn seal(key: &[u8; KEY_LEN], source: u16, relay: u16, datagram: &[u8]) -> Vec<u8> {
    let mut frame = Vec::with_capacity(datagram.len() + OVERHEAD);
    frame.push(VERSION);
    frame.extend_from_slice(datagram);
    frame.extend_from_slice(&tag(key, source, relay, datagram));
    frame
}

/// The relay's rule: the original datagram if `frame` was received from
/// `source` at `relay` and authenticates under `key`. The tag comparison
/// takes the same time wherever it differs.
pub fn open<'a>(key: &[u8; KEY_LEN], source: u16, relay: u16, frame: &'a [u8]) -> Option<&'a [u8]> {
    if frame.len() < OVERHEAD || frame[0] != VERSION {
        return None;
    }
    let (datagram, received) = frame[1..].split_at(frame.len() - OVERHEAD);
    let expected = tag(key, source, relay, datagram);
    let difference = expected
        .iter()
        .zip(received)
        .fold(0u8, |acc, (a, b)| acc | (a ^ b));
    (std::hint::black_box(difference) == 0).then_some(datagram)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn hmac_matches_published_test_cases() {
        // RFC 4231 test cases 1, 2 and 3.
        let cases: [(&[u8], &[u8], &str); 3] = [
            (
                &[0x0b; 20],
                b"Hi There",
                "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            ),
            (
                b"Jefe",
                b"what do ya want for nothing?",
                "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            ),
            (
                &[0xaa; 20],
                &[0xdd; 50],
                "773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe",
            ),
        ];
        for (key, data, expected) in cases {
            let (head, tail) = data.split_at(data.len() / 2);
            assert_eq!(hmac(key, &[head, tail]).to_vec(), hex(expected));
        }
    }

    // The same file is checked by the relay's own tests: frames this side
    // produces must be the ones the relay accepts, and the rest refused.
    #[test]
    fn frames_match_the_shared_relay_vectors() {
        let text = include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../../netbridge/internal/relay/testdata/local_relay_v1.json"
        ));
        let vectors: serde_json::Value = serde_json::from_str(text).unwrap();
        assert_eq!(vectors["label"], "moke-relay-v1");
        let key: [u8; KEY_LEN] = hex(vectors["key"].as_str().unwrap()).try_into().unwrap();
        let cases = vectors["cases"].as_array().unwrap();
        let mut accepted = 0;
        for case in cases {
            let name = case["name"].as_str().unwrap();
            let port = |field: &str| case[field].as_u64().unwrap() as u16;
            let frame = hex(case["frame"].as_str().unwrap());
            let opened = open(&key, port("source"), port("relay"), &frame);
            if case["accept"].as_bool().unwrap() {
                let datagram = hex(case["datagram"].as_str().unwrap());
                assert_eq!(opened, Some(&datagram[..]), "{name}");
                assert_eq!(
                    seal(&key, port("source"), port("relay"), &datagram),
                    frame,
                    "{name}"
                );
                accepted += 1;
            } else {
                assert_eq!(opened, None, "{name}");
            }
        }
        assert!(accepted >= 2 && cases.len() > accepted);
    }

    #[test]
    fn the_frame_binds_ports_key_version_and_every_byte() {
        let key = [7; KEY_LEN];
        let datagram = b"original datagram";
        let frame = seal(&key, 40000, 32000, datagram);
        assert_eq!(frame.len(), datagram.len() + OVERHEAD);
        assert_eq!(&frame[1..1 + datagram.len()], datagram);
        assert_eq!(open(&key, 40000, 32000, &frame), Some(&datagram[..]));
        assert_eq!(open(&key, 40001, 32000, &frame), None);
        assert_eq!(open(&key, 40000, 32001, &frame), None);
        assert_eq!(open(&[8; KEY_LEN], 40000, 32000, &frame), None);
        for i in 0..frame.len() {
            let mut changed = frame.clone();
            changed[i] ^= 1;
            assert_eq!(open(&key, 40000, 32000, &changed), None, "byte {i}");
        }
        assert_eq!(open(&key, 40000, 32000, &frame[..OVERHEAD - 1]), None);
        let empty = seal(&key, 40000, 32000, b"");
        assert_eq!(open(&key, 40000, 32000, &empty), Some(&b""[..]));
    }
}
