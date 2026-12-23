// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One authenticated datagram stream per fresh server key. Source address
//! selection belongs to the caller. No path change resets a packet counter.

use crate::{Error, Instruction, Result, Time, Visibility};
use aes::Aes128;
use base64ct::{Base64Unpadded, Encoding};
use flate2::{Compress, Compression, Decompress, FlushCompress, FlushDecompress, Status};
use ocb3::{KeyInit, Ocb3, aead::Aead};
use std::{
    collections::{BTreeMap, VecDeque},
    sync::{
        Arc, Mutex,
        atomic::{AtomicUsize, Ordering},
    },
};
use zeroize::Zeroizing;

const SERVER: u64 = 1 << 63;
const HEADER: usize = 8 + 16 + 4 + 10;
// Local per-group limit for both compressed and expanded data. A peer
// with a larger buffer may exceed this budget even with valid input.
pub(super) const MAX_BYTES: usize = 2 << 20;
const MAX_PARTS: usize = MAX_BYTES.div_ceil(500 - HEADER);
const WINDOW: usize = 8192;
const NONE: u16 = u16::MAX;
// What may be expanded without a worker: one datagram of this many bytes in
// all, as long as no more than this comes out of it.
const GLANCE: usize = 128;
const GLANCED: usize = 4096;

#[cfg_attr(test, derive(Debug, PartialEq))]
pub struct Reception {
    pub instruction: Instruction,
    pub visibility: Visibility,
    /// A late fragment is useful for assembly, but not for path liveness.
    pub fresh: bool,
}

/// A complete compressed group. Expansion may be moved to a bounded worker.
pub struct Assembly {
    group: Group,
    fresh: bool,
    _charge: Compressed,
}

// The receiver is the only producer. Workers and cancelled waiters
// release their bytes only after the compressed storage is gone.
struct Compressed {
    queued: Arc<AtomicUsize>,
    bytes: usize,
}

impl Drop for Compressed {
    fn drop(&mut self) {
        self.queued.fetch_sub(self.bytes, Ordering::Relaxed);
    }
}

impl Assembly {
    pub fn decode(self) -> Result<Reception> {
        Ok(Reception {
            visibility: self.group.visibility,
            fresh: self.fresh,
            instruction: self.group.finish()?,
        })
    }

    pub(crate) fn peek(&self) -> Option<Result<Reception>> {
        let plain = self.group.peek()?;
        Some(Instruction::decode(&plain).map(|instruction| Reception {
            visibility: self.group.visibility,
            fresh: self.fresh,
            instruction,
        }))
    }
}

pub struct Transport {
    cipher: Ocb3<Aes128>,
    next: u64,
    blocks: u64,
    pub(crate) group: u64,
    mtu: usize,
    replay: Window,
    groups: VecDeque<Group>,
    queued: Arc<AtomicUsize>,
    timing: Timing,
}

struct Window {
    high: Option<u64>,
    seen: [u64; WINDOW / 64],
}

impl Default for Window {
    fn default() -> Self {
        Self {
            high: None,
            seen: [0; WINDOW / 64],
        }
    }
}

impl Window {
    fn record(&mut self, seq: u64) -> Option<bool> {
        let fresh = self.high.is_none_or(|high| seq > high);
        if let Some(high) = self.high {
            if high.saturating_sub(seq) >= WINDOW as u64 {
                return None;
            }
            if fresh {
                // Clear exactly the vacated slots, including partial words.
                if seq - high >= WINDOW as u64 {
                    self.seen.fill(0);
                } else {
                    for slot in high + 1..=seq {
                        self.seen[slot as usize / 64 % (WINDOW / 64)] &= !(1u64 << (slot % 64));
                    }
                }
            }
        }
        let bit = 1u64 << (seq % 64);
        let slot = &mut self.seen[seq as usize / 64 % (WINDOW / 64)];
        if *slot & bit != 0 {
            return None;
        }
        *slot |= bit;
        if fresh {
            self.high = Some(seq);
        }
        Some(fresh)
    }
}

struct Timing {
    srtt: f64,
    spread: f64,
    measured: bool,
    echo: Option<(u16, u64)>,
    started: u64,
}

impl Timing {
    fn new(started: u64) -> Self {
        Self {
            srtt: 1000.,
            spread: 500.,
            measured: false,
            echo: None,
            started,
        }
    }

    fn observe(&mut self, now: u64, stamp: u16, echoed: u16) {
        if stamp != NONE {
            self.echo = Some((stamp, now));
        }
        let sample = timestamp(now).wrapping_sub(echoed);
        if echoed == NONE || sample >= 5000 || u64::from(sample) > now.saturating_sub(self.started)
        {
            return;
        }
        let ms = f64::from(sample);
        if self.measured {
            self.spread += ((self.srtt - ms).abs() - self.spread) / 4.;
            self.srtt += (ms - self.srtt) / 8.;
        } else {
            self.measured = true;
            self.srtt = ms;
            self.spread = ms / 2.;
        }
    }

    fn take_echo(&mut self, now: u64) -> u16 {
        self.echo
            .take()
            .and_then(|(stamp, at)| {
                let age = now.checked_sub(at)?;
                (age < 1000).then(|| stamp.wrapping_add(age as u16))
            })
            .unwrap_or(NONE)
    }
}

fn timestamp(now: u64) -> u16 {
    match now as u16 {
        NONE => 0,
        value => value,
    }
}

struct Group {
    id: u64,
    expires: u64,
    visibility: Visibility,
    total: Option<usize>,
    parts: BTreeMap<usize, Vec<u8>>,
    size: usize,
}

impl Group {
    fn insert(&mut self, index: usize, last: bool, bytes: &[u8], pool: usize) -> Result<bool> {
        if index >= MAX_PARTS || bytes.is_empty() {
            return Err(Error::Limit);
        }
        if self
            .total
            .is_some_and(|n| index >= n || (index + 1 == n) != last)
            || last && self.parts.last_key_value().is_some_and(|(&i, _)| i > index)
        {
            return Err(Error::Malformed);
        }
        if let Some(old) = self.parts.get(&index) {
            return if old == bytes && last == (self.total == Some(index + 1)) {
                Ok(false)
            } else {
                Err(Error::Malformed)
            };
        }
        if self.size + bytes.len() > MAX_BYTES || bytes.len() > pool {
            return Err(Error::Limit);
        }
        if last {
            self.total = Some(index + 1);
        }
        self.size += bytes.len();
        self.parts.insert(index, bytes.to_vec());
        Ok(self.total == Some(self.parts.len()))
    }

    /// The content of one small datagram that holds little. `None` leaves
    /// everything else, errors too, to `finish`.
    fn peek(&self) -> Option<Vec<u8>> {
        let packed = self.parts.get(&0)?;
        if self.total != Some(1) || HEADER + packed.len() > GLANCE {
            return None;
        }
        // The first call being the last one, all goes straight to `plain`,
        // and expanding stops where that is full.
        let mut stream = Decompress::new(true);
        let mut plain = vec![0; GLANCED];
        let status = stream.decompress(packed, &mut plain, FlushDecompress::Finish);
        if status.ok()? != Status::StreamEnd || stream.total_in() as usize != packed.len() {
            return None;
        }
        plain.truncate(stream.total_out() as usize);
        Some(plain)
    }

    fn finish(self) -> Result<Instruction> {
        let mut packed = Vec::with_capacity(self.size);
        for part in self.parts.into_values() {
            packed.extend(part);
        }
        let mut stream = Decompress::new(true);
        let mut plain = Vec::new();
        let mut buf = [0; 16384];
        loop {
            let start = stream.total_in();
            let offset = stream.total_out();
            let status = stream
                .decompress(&packed[start as usize..], &mut buf, FlushDecompress::None)
                .map_err(|_| Error::Malformed)?;
            let count = (stream.total_out() - offset) as usize;
            if plain.len() + count > MAX_BYTES {
                return Err(Error::Limit);
            }
            plain.extend_from_slice(&buf[..count]);
            if status == Status::StreamEnd {
                if stream.total_in() as usize != packed.len() {
                    return Err(Error::Malformed);
                }
                return Instruction::decode(&plain);
            }
            if start == stream.total_in() && count == 0 {
                return Err(Error::Malformed);
            }
        }
    }
}

fn nonce(wire: u64) -> [u8; 12] {
    let mut bytes = [0; 12];
    bytes[4..].copy_from_slice(&wire.to_be_bytes());
    bytes
}

/// A compressor is some 300 KB. Making one for every datagram costs more than
/// what it then does, so one is kept, empty, for all sessions together.
static SPARE: Mutex<Option<Compress>> = Mutex::new(None);

fn pack(plain: &[u8]) -> Result<Zeroizing<Vec<u8>>> {
    let spare = SPARE.lock().unwrap().take();
    let mut tool = spare.unwrap_or_else(|| Compress::new(Compression::fast(), true));
    let mut packed = Zeroizing::new(Vec::new());
    loop {
        packed.reserve(plain.len() / 2 + 64);
        let rest = &plain[tool.total_in() as usize..];
        let status = tool
            .compress_vec(rest, &mut packed, FlushCompress::Finish)
            .map_err(|_| Error::Malformed)?;
        if status == Status::StreamEnd {
            break;
        }
    }
    // This also clears what was typed from it.
    tool.reset();
    *SPARE.lock().unwrap() = Some(tool);
    Ok(packed)
}

impl Transport {
    /// Consume a canonical unpadded session key from a new bootstrap.
    pub fn new(key: Zeroizing<Vec<u8>>, now: Time) -> Result<Self> {
        let mut raw = Zeroizing::new([0u8; 16]);
        if key.len() != 22
            || Base64Unpadded::decode(&key, &mut raw[..])
                .map_err(|_| Error::Key)?
                .len()
                != 16
        {
            return Err(Error::Key);
        }
        let mut canonical = Zeroizing::new([0; 22]);
        Base64Unpadded::encode(&raw[..], &mut canonical[..]).map_err(|_| Error::Key)?;
        if canonical[..] != key[..] {
            return Err(Error::Key);
        }
        Ok(Self {
            cipher: Ocb3::new_from_slice(&raw[..]).map_err(|_| Error::Key)?,
            next: 0,
            blocks: 0,
            group: 0,
            mtu: 1200,
            replay: Window::default(),
            groups: VecDeque::new(),
            queued: Arc::default(),
            timing: Timing::new(now.runnable),
        })
    }

    pub fn interval_ms(&self) -> u64 {
        (self.timing.srtt / 2.).ceil().clamp(20., 250.) as u64
    }
    pub fn rto_ms(&self) -> u64 {
        (self.timing.srtt + 4. * self.timing.spread)
            .ceil()
            .clamp(50., 1000.) as u64
    }

    pub fn path_changed(&mut self, now: Time) {
        self.timing = Timing::new(now.runnable);
        self.expire(now);
    }

    /// The caller must re-encode the whole instruction, including sent fragments.
    pub fn reduce_mtu(&mut self) {
        self.mtu = 500;
    }

    pub fn expire(&mut self, now: Time) {
        self.groups.retain(|g| now.elapsed < g.expires);
    }

    pub fn seal(&mut self, now: Time, frame: &Instruction, chaff: &[u8]) -> Result<Vec<Vec<u8>>> {
        let plain = Zeroizing::new(frame.encode(chaff)?);
        if plain.len() > MAX_BYTES {
            return Err(Error::Limit);
        }
        let packed = pack(&plain)?;
        if packed.len() > MAX_BYTES {
            return Err(Error::Limit);
        }
        self.group = self.group.checked_add(1).ok_or(Error::Exhausted)?;
        let mut packets = Vec::new();
        let chunks = packed.chunks(self.mtu - HEADER);
        let count = chunks.len();
        for (i, body) in chunks.enumerate() {
            let seq = self.next;
            let blocks = self.blocks + (14 + body.len()).div_ceil(16) as u64;
            if seq >= SERVER || blocks >= 1 << 47 {
                return Err(Error::Exhausted);
            }
            self.next += 1;
            self.blocks = blocks;
            let mut data = Zeroizing::new(Vec::with_capacity(14 + body.len()));
            data.extend(timestamp(now.runnable).to_be_bytes());
            data.extend(self.timing.take_echo(now.runnable).to_be_bytes());
            data.extend(self.group.to_be_bytes());
            let index = i as u16 | if i + 1 == count { 0x8000 } else { 0 };
            data.extend(index.to_be_bytes());
            data.extend(body);
            let mut packet = seq.to_be_bytes().to_vec();
            packet.extend(
                self.cipher
                    .encrypt(&nonce(seq).into(), data.as_slice())
                    .map_err(|_| Error::Key)?,
            );
            packets.push(packet);
        }
        Ok(packets)
    }

    /// Invalid authentication, duplicates and incomplete groups yield no instruction.
    pub fn receive(
        &mut self,
        now: Time,
        current_path: bool,
        visibility: Visibility,
        packet: &[u8],
    ) -> Result<Option<Reception>> {
        self.collect(now, current_path, visibility, packet)?
            .map(Assembly::decode)
            .transpose()
    }

    pub(super) fn collect(
        &mut self,
        now: Time,
        current_path: bool,
        visibility: Visibility,
        packet: &[u8],
    ) -> Result<Option<Assembly>> {
        if !(HEADER + 1..=2048).contains(&packet.len()) {
            return Ok(None);
        }
        let wire = u64::from_be_bytes(packet[..8].try_into().unwrap());
        if wire & SERVER == 0 {
            return Ok(None);
        }
        let Ok(plain) = self.cipher.decrypt(&nonce(wire).into(), &packet[8..]) else {
            return Ok(None);
        };
        let Some(newest) = self.replay.record(wire & !SERVER) else {
            return Ok(None);
        };
        let fresh = newest && current_path;
        let id = u64::from_be_bytes(plain[4..12].try_into().unwrap());
        let part = u16::from_be_bytes([plain[12], plain[13]]);
        self.expire(now);
        let pool = 2 * MAX_BYTES
            - self.queued.load(Ordering::Relaxed)
            - self.groups.iter().map(|g| g.size).sum::<usize>();
        let mut g = if let Some(i) = self.groups.iter().position(|g| g.id == id) {
            self.groups.remove(i).unwrap()
        } else {
            Group {
                id,
                expires: now.elapsed.saturating_add(3000),
                visibility,
                total: None,
                parts: BTreeMap::new(),
                size: 0,
            }
        };
        if g.visibility != visibility {
            g.visibility = Visibility(None);
        }
        let complete = match g.insert(
            usize::from(part & 0x7fff),
            part & 0x8000 != 0,
            &plain[14..],
            pool,
        ) {
            Ok(complete) => complete,
            Err(Error::Malformed) => return Ok(None),
            Err(e) => return Err(e),
        };
        if fresh {
            self.timing.observe(
                now.runnable,
                u16::from_be_bytes([plain[0], plain[1]]),
                u16::from_be_bytes([plain[2], plain[3]]),
            );
        }
        if complete {
            self.queued.fetch_add(g.size, Ordering::Relaxed);
            return Ok(Some(Assembly {
                _charge: Compressed {
                    queued: self.queued.clone(),
                    bytes: g.size,
                },
                group: g,
                fresh,
            }));
        }
        if self.groups.len() == 4 {
            let oldest = self
                .groups
                .iter()
                .enumerate()
                .min_by_key(|(_, g)| g.expires)
                .unwrap()
                .0;
            self.groups.remove(oldest);
        }
        self.groups.push_back(g);
        Ok(None)
    }
}

#[cfg(test)]
impl Transport {
    // Read a locally produced group for wire-level assertions.
    pub(super) fn inspect(&self, packets: &[Vec<u8>]) -> Instruction {
        let mut packed = Vec::new();
        for (i, packet) in packets.iter().enumerate() {
            let seq = u64::from_be_bytes(packet[..8].try_into().unwrap());
            let plain = self
                .cipher
                .decrypt(&nonce(seq).into(), &packet[8..])
                .unwrap();
            let last = u16::from(i + 1 == packets.len()) << 15;
            assert_eq!(plain[12..14], (last | i as u16).to_be_bytes());
            packed.extend_from_slice(&plain[14..]);
        }
        let mut data = Vec::new();
        std::io::Read::read_to_end(&mut flate2::read::ZlibDecoder::new(&packed[..]), &mut data)
            .unwrap();
        Instruction::decode(&data).unwrap()
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use flate2::write::ZlibEncoder;
    use std::io::Write;

    fn transport() -> Transport {
        Transport::new(Zeroizing::new(vec![b'A'; 22]), Time::default()).unwrap()
    }

    #[test]
    fn wire_parameters_and_clock_wrap() {
        // RFC 7253, Appendix A, empty plaintext.
        let cipher = Ocb3::<Aes128>::new_from_slice(&(0..16).collect::<Vec<_>>()).unwrap();
        let nonce = [
            0xbb, 0xaa, 0x99, 0x88, 0x77, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11, 0,
        ];
        assert_eq!(
            cipher.encrypt(&nonce.into(), &[][..]).unwrap(),
            [
                0x78, 0x54, 0x07, 0xbf, 0xff, 0xc8, 0xad, 0x9e, 0xdc, 0xc5, 0x52, 0x0a, 0xc9, 0x11,
                0x1e, 0xe6
            ]
        );
        let mut t = transport();
        assert_eq!(timestamp(65535), 0);
        t.timing.observe(65550, 65530, 65510);
        assert_eq!((t.rto_ms(), t.interval_ms()), (120, 20));
        assert_eq!(t.timing.take_echo(65560), 4);
        assert_eq!(t.timing.take_echo(65561), NONE);
        t.timing.observe(65560, 5, 100);
        assert_eq!(t.timing.take_echo(66560), NONE);
        assert_eq!(t.rto_ms(), 120);
        let mut key = vec![b'A'; 22];
        key[21] = b'B';
        assert!(matches!(
            Transport::new(Zeroizing::new(key), Time::default()),
            Err(Error::Key)
        ));
    }

    #[test]
    fn late_packets_are_accepted_only_once_across_the_window_edge() {
        let mut w = Window::default();
        assert_eq!(w.record(1), Some(true));
        assert_eq!(w.record(8192), Some(true));
        assert_eq!(w.record(1), None);
        assert_eq!(w.record(0), None);
        assert_eq!(w.record(2), Some(false));
        assert_eq!(w.record(2), None);
        assert_eq!(w.record(90000), Some(true));
        assert_eq!(w.record(89999), Some(false));
    }

    #[test]
    fn a_glance_reads_what_is_small_and_holds_little_and_leaves_the_rest_whole() {
        let mut t = transport();
        let v = Visibility(None);
        let frame = |diff: Vec<u8>| Instruction {
            old: 1,
            new: 2,
            ack: 3,
            discard: 1,
            diff,
        };
        let mut group = |diff: &[u8]| {
            let parts = t.seal(Time::default(), &frame(diff.to_vec()), &[]);
            let parts = parts.unwrap();
            let mut done = None;
            for part in &parts {
                let part = from_server(&t, part);
                done = t.collect(Time::default(), true, v, &part).unwrap();
            }
            (parts[0].len(), done.unwrap())
        };
        let draw = |text: &[u8]| {
            let mut diff = text.to_vec();
            for tag in [4, 2, 1] {
                let inner = std::mem::take(&mut diff);
                crate::codec::bytes(&mut diff, tag, &inner);
            }
            diff
        };
        let mut x = 1u32;
        let noise: Vec<u8> = (0..3000)
            .map(|_| {
                x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (x >> 24) as u8
            })
            .collect();
        // Each reads the same in both ways, down to what it changes or what
        // is wrong with it.
        let mut sizes = Vec::new();
        let mut check = |diff: &[u8], holds_little: bool| {
            let (size, one) = group(diff);
            let whole = group(diff).1.expand();
            let at_once = match one.glance() {
                Ok(read) => {
                    assert_eq!(read, whole);
                    true
                }
                Err(one) => {
                    assert_eq!(one.expand(), whole);
                    false
                }
            };
            assert_eq!(at_once, holds_little && size <= GLANCE, "{size} bytes");
            sizes.push(size);
            whole.is_ok()
        };
        assert!(check(b"", true) && check(&draw(b"a line of text"), true));
        // An echo report with a field that nobody knows, and nonsense.
        assert!(check(&[10, 6, 58, 4, 64, 4, 72, 1], true));
        assert!(!check(b"nonsense", true));
        // One byte more than may come out of it, and far more, both small.
        let around = frame(draw(&[b'x'; 4000])).encode(&[]).unwrap().len() - 4000;
        assert!(check(&draw(&vec![b'x'; GLANCED - around]), true));
        for more in [GLANCED - around + 1, 5000] {
            assert!(check(&draw(&vec![b'x'; more]), false));
        }
        for size in 1..150 {
            assert!(check(&draw(&noise[..size]), true));
        }
        assert!(check(&draw(&noise), true));
        assert!(sizes.contains(&GLANCE) && sizes.contains(&(GLANCE + 1)));
        assert!(sizes[4..7].iter().all(|size| *size <= GLANCE), "{sizes:?}");
        // Content that ends early, goes on or is damaged is refused in full.
        for spoil in [
            |b: &mut Vec<u8>| assert!(b.pop().is_some()),
            |b: &mut Vec<u8>| b.push(0),
            |b: &mut Vec<u8>| b[0] ^= 1,
        ] {
            let mut one = group(&draw(b"text")).1;
            spoil(one.group.parts.get_mut(&0).unwrap());
            let Err(one) = one.glance() else {
                panic!("spoilt content was read")
            };
            assert!(matches!(one.expand(), Err(Error::Malformed)));
        }
    }

    #[test]
    fn a_kept_compressor_packs_like_a_new_one() {
        let mut x = 1u32;
        let noise: Vec<u8> = (0..200_000)
            .map(|_| {
                x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (x >> 24) as u8
            })
            .collect();
        let text = b"What was typed before does not matter. ".repeat(3000);
        for size in [0, 1, 40, 700, 5000, 33_000, 70_000, 117_000, 200_000] {
            for source in [&noise, &text] {
                let plain = &source[..size.min(source.len())];
                let mut new = ZlibEncoder::new(Vec::new(), Compression::fast());
                new.write_all(plain).unwrap();
                assert_eq!(*pack(plain).unwrap(), new.finish().unwrap(), "{size}");
            }
        }
    }

    pub(crate) fn from_server(t: &Transport, packet: &[u8]) -> Vec<u8> {
        let counter = u64::from_be_bytes(packet[..8].try_into().unwrap());
        let plain = t
            .cipher
            .decrypt(&nonce(counter).into(), &packet[8..])
            .unwrap();
        let id = counter | SERVER;
        let mut out = id.to_be_bytes().to_vec();
        out.extend(
            t.cipher
                .encrypt(&nonce(id).into(), plain.as_slice())
                .unwrap(),
        );
        out
    }

    #[test]
    fn authenticated_fragments_survive_reorder_but_not_replay_or_corruption() {
        let mut t = transport();
        let mut x = 1u32;
        let frame = Instruction {
            old: 0,
            new: 2,
            ack: 1,
            discard: 0,
            diff: (0..9000)
                .map(|_| {
                    x = x.wrapping_mul(1664525).wrapping_add(1013904223);
                    (x >> 24) as u8
                })
                .collect(),
        };
        let now = Time::default();
        let v = Visibility(Some(7));
        let outgoing = t.seal(now, &frame, &[4; 16]).unwrap();
        assert!(outgoing.len() > 2 && outgoing.iter().all(|p| p.len() <= 1200));
        assert!(t.receive(now, true, v, &outgoing[0]).unwrap().is_none());
        let packets: Vec<_> = outgoing.iter().map(|p| from_server(&t, p)).collect();
        let mut bad = packets[0].clone();
        bad[9] ^= 1;
        assert!(t.receive(now, true, v, &bad).unwrap().is_none());
        assert_eq!(t.replay.high, None);
        for packet in packets[1..].iter().rev() {
            assert!(t.receive(now, true, v, packet).unwrap().is_none());
        }
        assert!(t.receive(now, true, v, &packets[1]).unwrap().is_none());
        // Finish a different group while the first is still missing slot zero.
        let other = Instruction {
            old: 0,
            new: 3,
            ack: 1,
            discard: 0,
            diff: vec![],
        };
        let other_packets = t.seal(now, &other, &[]).unwrap();
        let interleaved = from_server(&t, &other_packets[0]);
        assert_eq!(
            t.receive(now, true, v, &interleaved)
                .unwrap()
                .unwrap()
                .instruction
                .new,
            3
        );
        let result = t
            .receive(now, true, Visibility(Some(9)), &packets[0])
            .unwrap()
            .unwrap();
        assert_eq!(result.instruction.diff, frame.diff);
        assert!(!result.fresh && result.visibility.0.is_none());
        t.reduce_mtu();
        t.path_changed(now);
        assert!(t.receive(now, true, v, &packets[0]).unwrap().is_none());
        let retry = t.seal(now, &frame, &[]).unwrap();
        assert!(retry.iter().all(|p| p.len() <= 500));
        assert_eq!(
            u64::from_be_bytes(retry[0][..8].try_into().unwrap()),
            packets.len() as u64 + 1
        );
        t.next = SERVER;
        assert!(matches!(t.seal(now, &frame, &[]), Err(Error::Exhausted)));
    }

    #[test]
    fn conflicting_fragment_cannot_change_echo_or_rto() {
        let mut t = transport();
        for seq in 0..2 {
            let mut pkt = (seq | SERVER).to_be_bytes().to_vec();
            let data = vec![
                0,
                30 + seq as u8,
                0,
                10,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                7,
                0,
                0,
                seq as u8,
            ];
            pkt.extend(
                t.cipher
                    .encrypt(&nonce(seq | SERVER).into(), data.as_slice())
                    .unwrap(),
            );
            let now = Time {
                elapsed: 20 + 200 * seq,
                runnable: 20 + 200 * seq,
            };
            assert!(
                t.receive(now, true, Visibility(None), &pkt)
                    .unwrap()
                    .is_none()
            );
            assert_eq!(t.replay.high, Some(seq));
            assert_eq!((t.rto_ms(), t.timing.echo), (50, Some((30, 20))));
        }
        assert!(t.groups.is_empty());
    }

    #[test]
    fn queued_assemblies_share_the_fragment_budget_until_consumed_or_cancelled() {
        let mut t = transport();
        let mut seq = SERVER;
        let mut fragment = |id: u64, index: u16, size: usize| {
            let mut data = vec![0; 4];
            data.extend(id.to_be_bytes());
            data.extend(index.to_be_bytes());
            data.resize(14 + size, 1);
            let mut packet = seq.to_be_bytes().to_vec();
            packet.extend(
                t.cipher
                    .encrypt(&nonce(seq).into(), data.as_slice())
                    .unwrap(),
            );
            seq += 1;
            t.collect(Time::default(), true, Visibility(None), &packet)
        };
        for i in 0..2047 {
            assert!(fragment(1, i, 1024).unwrap().is_none());
        }
        let waiting = fragment(1, 2047 | 0x8000, 1024).unwrap().unwrap();
        assert!(fragment(2, 0, 1024).unwrap().is_none());
        for i in 0..2047 {
            assert!(fragment(3, i, 1024).unwrap().is_none());
        }
        assert!(matches!(fragment(4, 0, 1), Err(Error::Limit)));
        drop(waiting);
        for i in 0..2047 {
            assert!(fragment(4, i, 1024).unwrap().is_none());
        }
        let decoding = fragment(4, 2047 | 0x8000, 1024).unwrap().unwrap();
        assert!(matches!(fragment(5, 0, 1), Err(Error::Limit)));
        assert!(decoding.decode().is_err());
        assert!(fragment(5, 0, 1024).unwrap().is_none());
    }

    #[test]
    fn groups_reject_gaps_conflicts_and_unbounded_output() {
        let new = || Group {
            id: 1,
            expires: 3000,
            visibility: Visibility(None),
            total: None,
            parts: BTreeMap::new(),
            size: 0,
        };
        let mut g = new();
        assert_eq!(g.insert(2, true, b"c", 3), Ok(false));
        assert_eq!(g.insert(0, false, b"a", 2), Ok(false));
        assert_eq!(g.insert(0, false, b"d", 1), Err(Error::Malformed));
        assert_eq!(g.insert(1, true, b"b", 1), Err(Error::Malformed));
        assert_eq!(g.insert(1, false, b"b", 1), Ok(true));
        let mut g = new();
        for i in 0..4539 {
            assert_eq!(g.insert(i, false, &[1; 462], MAX_BYTES), Ok(false));
        }
        assert_eq!(g.insert(4540, true, &[1], MAX_BYTES), Err(Error::Limit));
        assert_eq!(
            g.insert(4539, true, &[1; 135], MAX_BYTES),
            Err(Error::Limit)
        );
        assert_eq!(g.insert(4539, true, &[1; 134], MAX_BYTES), Ok(true));
        let mut z = ZlibEncoder::new(Vec::new(), Compression::fast());
        z.write_all(&vec![0; MAX_BYTES + 1]).unwrap();
        let mut bomb = new();
        bomb.insert(0, true, &z.finish().unwrap(), MAX_BYTES)
            .unwrap();
        assert!(matches!(bomb.finish(), Err(Error::Limit)));
    }
}
