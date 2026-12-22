// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Prefix positions count one unit per input byte and one per resize.
//! Every advertised number permanently denotes one prefix. Only an exact
//! acknowledgment releases its units, including when a retry changes bases.

use crate::{Error, Grid, Input, Instruction, Result, payload};
use std::collections::VecDeque;
use zeroize::Zeroizing;

const BATCH: usize = 16 * 1024;
const WINDOW: usize = 64;
const MARKS: usize = 256;

enum Segment {
    Data(Zeroizing<Vec<u8>>, usize),
    Size(Grid),
}

#[derive(Default, Clone, Copy)]
struct Prefix {
    number: u64,
    end: u64,
    /// Key bytes among its units.
    keys: u64,
    /// When it was sent last.
    at: u64,
}

/// Prepared state is not an acknowledgment target until all packets have
/// been handed to the network. A retry retains only the prefix, not bytes.
#[derive(Clone, Copy)]
pub(super) struct Reservation {
    prefix: Prefix,
    pub probe: bool,
    blocked_at: Option<u64>,
}

impl Reservation {
    pub fn covers(self, other: Self) -> bool {
        self.prefix.end >= other.prefix.end
    }

    pub fn number(self) -> u64 {
        self.prefix.number
    }
}

#[derive(Default)]
pub(super) struct Journal {
    events: VecDeque<Segment>,
    bytes: usize,
    segments: usize,
    head: Prefix,
    tip: Prefix,
    serial: u64,
    frozen: u64,
    end: u64,
    sent: VecDeque<Prefix>,
    probe: Option<Prefix>,
    // Newer input cannot fit until the anchor advances.
    constrained: bool,
    /// The sent prefixes that brought new key bytes, as number and count.
    /// Input is acknowledged long before the peer reports on its echo.
    marks: VecDeque<(u64, u64)>,
    /// The last echo report and the key bytes it covers.
    echoed: (u64, u64),
}

impl Journal {
    pub fn append(&mut self, event: Input<'_>) -> Result<()> {
        match event {
            Input::Keys(data) => {
                if data.is_empty() {
                    return Ok(());
                }
                if data.len() > 1 << 20 {
                    return Err(Error::Limit);
                }
                if data.len() > (1 << 20) - self.bytes || self.segments >= 4096 {
                    return Err(Error::Busy);
                }
                self.end = self
                    .end
                    .checked_add(data.len() as u64)
                    .ok_or(Error::Exhausted)?;
                self.bytes += data.len();
                self.segments += 1;
                self.events
                    .push_back(Segment::Data(Zeroizing::new(data.to_vec()), 0));
            }
            Input::Resize(grid) => {
                let grid = grid.check()?;
                if let Some(Segment::Size(last)) = self.events.back_mut() {
                    if *last == grid {
                        return Ok(());
                    }
                    if self.end > self.frozen {
                        *last = grid;
                        return Ok(());
                    }
                    // An outstanding size cannot be rewritten or followed
                    // by another size without an intervening data segment.
                    return Err(Error::Busy);
                }
                if self.events.len() - self.segments > self.segments {
                    return Err(Error::Busy);
                }
                self.end = self.end.checked_add(1).ok_or(Error::Exhausted)?;
                self.events.push_back(Segment::Size(grid));
            }
        }
        Ok(())
    }

    pub fn pending(&self) -> bool {
        self.head.end < self.tip.end
    }
    pub fn changed(&self) -> bool {
        !self.constrained && self.tip.end < self.end && self.sent.len() < WINDOW
    }

    pub fn acknowledge(&mut self, n: u64) -> bool {
        if n <= self.head.number {
            return false;
        }
        let Some(&p) = self
            .sent
            .iter()
            .chain(self.probe.iter())
            .find(|p| p.number == n)
        else {
            return false;
        };
        let mut remaining = (p.end - self.head.end) as usize;
        while remaining > 0 {
            match self.events.front_mut().expect("retained prefix") {
                Segment::Size(_) => remaining -= 1,
                Segment::Data(data, offset) => {
                    let used = (data.len() - *offset).min(remaining);
                    *offset += used;
                    remaining -= used;
                    self.bytes -= used;
                    if *offset < data.len() {
                        break;
                    }
                    self.segments -= 1;
                }
            }
            self.events.pop_front();
        }
        self.head = p;
        self.sent.retain(|p| p.number > n);
        self.probe = self.probe.filter(|p| p.number > n);
        self.constrained = false;
        true
    }

    /// The key bytes covered by the peer's echo report `number`. None when no
    /// correct peer sends it: it goes back behind the report before, or
    /// names a state that was never sent. `open` until the session closes;
    /// the frames that end it are numbered above every input.
    ///
    /// The peer reports the state that brought it input, or a later one that
    /// brought none. A mark that is gone only makes the answer smaller.
    pub fn echoed(&mut self, number: u64, open: bool) -> Option<u64> {
        if number < self.echoed.0 || open && number > self.tip.number {
            return None;
        }
        self.echoed.0 = number;
        while let Some((_, keys)) = self.marks.pop_front_if(|mark| mark.0 <= number) {
            self.echoed.1 = keys;
        }
        Some(self.echoed.1)
    }

    // Reserve the worst-case wire overhead per segment. Re-encoding after
    // releasing a prefix can only increase the remaining usable space.
    fn suffix(&self, limit: u64) -> (Vec<u8>, u64, u64) {
        let mut diff = Vec::new();
        let mut end = self.head.end;
        let mut keys = self.head.keys;
        for item in &self.events {
            if end == limit || diff.len() + 16 >= BATCH {
                break;
            }
            match item {
                Segment::Size(grid) => {
                    payload::resize(&mut diff, *grid);
                    end += 1;
                }
                Segment::Data(data, off) => {
                    let size = (data.len() - off)
                        .min(BATCH - diff.len() - 16)
                        .min((limit - end) as usize);
                    payload::keys(&mut diff, &data[*off..*off + size]);
                    end += size as u64;
                    keys += size as u64;
                    if *off + size < data.len() {
                        break;
                    }
                }
            }
        }
        (diff, end, keys)
    }

    pub fn has_sent(&self) -> bool {
        self.tip.number != 0
    }

    pub fn covered(&self, r: Reservation) -> bool {
        r.prefix.end <= self.head.end && r.prefix.number <= self.head.number
    }

    /// A path probe may pass a failed batch but must use the last sent
    /// position. If it does, re-number that batch when it is retried.
    pub fn prepare(
        &mut self,
        ack: u64,
        allow_input: bool,
        probe: bool,
        retry: Option<Reservation>,
    ) -> Result<(Instruction, Reservation)> {
        let probe = probe && self.has_sent();
        let retry = retry.filter(|_| !probe);
        let extend = allow_input && !probe && retry.is_none() && self.changed();
        let limit = retry.map_or(if extend { self.end } else { self.tip.end }, |r| {
            r.prefix.end
        });
        let (diff, end, keys) = self.suffix(limit);
        if end < self.tip.end || retry.is_some() && end != limit {
            return Err(Error::Malformed);
        }
        let number = if let Some(r) = retry
            && r.prefix.number >= self.tip.number
        {
            r.prefix.number
        } else if probe || end > self.tip.end || (diff.is_empty() && self.sent.len() < WINDOW) {
            self.serial = self
                .serial
                .checked_add(1)
                .filter(|n| *n != u64::MAX)
                .ok_or(Error::Exhausted)?;
            self.serial
        } else {
            self.tip.number
        };
        self.frozen = self.frozen.max(end);
        let reservation = Reservation {
            prefix: Prefix {
                number,
                end,
                keys,
                at: 0,
            },
            probe: probe || retry.is_some_and(|r| r.probe),
            blocked_at: if extend {
                (end < self.end).then_some(self.head.number)
            } else {
                retry.and_then(|r| r.blocked_at)
            },
        };
        Ok((
            Instruction {
                old: self.head.number,
                new: number,
                ack,
                discard: self.head.number,
                diff,
            },
            reservation,
        ))
    }

    /// When the oldest state without an acknowledgment was sent.
    pub fn waiting_since(&self) -> Option<u64> {
        self.sent.front().map(|p| p.at)
    }

    /// Returns whether this send advanced the actual input position.
    pub fn sent(&mut self, mut r: Reservation, at: u64) -> bool {
        r.prefix.at = at;
        if r.prefix.number <= self.tip.number {
            if let Some(last) = self.sent.back_mut().filter(|p| p.number == r.prefix.number) {
                last.at = at;
            }
            return false;
        }
        let advanced = r.prefix.end > self.tip.end;
        if r.prefix.keys > self.tip.keys {
            if self.marks.len() == MARKS {
                self.marks.pop_front();
            }
            self.marks.push_back((r.prefix.number, r.prefix.keys));
        }
        self.tip = r.prefix;
        if r.probe {
            self.probe = Some(self.tip);
        } else {
            self.sent.push_back(self.tip);
        }
        if advanced {
            self.constrained = r.blocked_at == Some(self.head.number);
        }
        advanced
    }

    #[cfg(test)]
    fn frame(&mut self, ack: u64, allow_input: bool, probe: bool) -> Result<Instruction> {
        let (frame, r) = self.prepare(ack, allow_input, probe, None)?;
        self.sent(r, 0);
        Ok(frame)
    }

    /// Closing must never introduce an additional keystroke. Reference the
    /// last transmitted prefix even if its acknowledgment is still in flight.
    pub fn closing(&self, ack: u64, request: bool) -> Result<Instruction> {
        let new = if request {
            u64::MAX
        } else {
            self.serial
                .checked_add(1)
                .filter(|n| *n != u64::MAX)
                .ok_or(Error::Exhausted)?
        };
        Ok(Instruction {
            old: self.tip.number,
            new,
            ack,
            discard: self.head.number,
            diff: Vec::new(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cumulative_deltas_keep_sizes_in_place_and_preserve_control_bytes() {
        let mut j = Journal::default();
        j.append(Input::Resize(Grid::INITIAL)).unwrap();
        let first = j.frame(0, true, false).unwrap();
        assert_eq!(first.diff, [10, 6, 26, 4, 40, 80, 48, 24]);
        j.append(Input::Keys(&[30, 46, 0])).unwrap();
        j.append(Input::Resize(Grid { cols: 92, rows: 30 }))
            .unwrap();
        j.append(Input::Resize(Grid { cols: 99, rows: 40 }))
            .unwrap();
        j.append(Input::Keys(b"b")).unwrap();
        let second = j.frame(0, true, false).unwrap();
        assert!(second.diff.starts_with(&first.diff));
        assert!(j.acknowledge(first.new));
        let retry = j.frame(1, true, false).unwrap();
        assert_eq!((retry.old, retry.new, retry.discard), (1, 2, 1));
        assert_eq!(
            retry.diff,
            [
                10, 7, 18, 5, 34, 3, 30, 46, 0, 10, 6, 26, 4, 40, 99, 48, 40, 10, 5, 18, 3, 34, 1,
                98
            ]
        );
        assert_eq!(second.diff[first.diff.len()..], retry.diff);
        assert!(j.acknowledge(2));
        assert!(!j.acknowledge(1));
        assert!(j.events.is_empty());
    }

    #[test]
    fn large_paste_and_unacknowledged_window_remain_bounded() {
        let mut j = Journal::default();
        j.append(Input::Keys(&vec![1; 1 << 20])).unwrap();
        assert_eq!(j.append(Input::Keys(b"x")), Err(Error::Busy));
        while j.bytes > 0 {
            let frame = j.frame(0, true, false).unwrap();
            assert!(!frame.diff.is_empty() && frame.diff.len() <= BATCH);
            assert!(j.acknowledge(frame.new));
        }
        for _ in 0..WINDOW {
            j.frame(0, true, false).unwrap();
        }
        j.append(Input::Keys(b"held")).unwrap();
        assert!(!j.changed());
        let probe = j.frame(0, true, true).unwrap();
        assert!(probe.diff.is_empty());
        assert!(j.acknowledge(probe.new));
        assert!(j.changed());
    }

    #[test]
    fn size_only_log_backpressures_distinct_unconfirmed_resizes() {
        let mut j = Journal::default();
        j.append(Input::Resize(Grid::INITIAL)).unwrap();
        let first = j.frame(0, true, false).unwrap();
        for rows in [30, 40] {
            assert_eq!(
                j.append(Input::Resize(Grid { cols: 80, rows })),
                Err(Error::Busy)
            );
        }
        assert!(j.acknowledge(first.new));
        j.append(Input::Resize(Grid { cols: 80, rows: 40 }))
            .unwrap();
    }

    /// Hands `n` key bytes to the peer in one new state and returns its number.
    fn key(j: &mut Journal, n: usize) -> u64 {
        j.append(Input::Keys(&vec![b'k'; n])).unwrap();
        j.frame(0, true, false).unwrap().new
    }

    #[test]
    fn echo_reports_convert_to_the_key_bytes_they_cover() {
        let mut j = Journal::default();
        j.append(Input::Resize(Grid::INITIAL)).unwrap();
        assert_eq!(j.echoed(0, true), Some(0));
        let size = j.frame(0, true, false).unwrap().new;
        assert_eq!(j.echoed(size, true), Some(0));
        let first = key(&mut j, 3);
        // Sent again as it is, by a probe and with a size: nothing typed.
        assert_eq!(j.frame(0, false, false).unwrap().new, first);
        let probe = j.frame(0, true, true).unwrap().new;
        j.append(Input::Resize(Grid { cols: 99, rows: 40 }))
            .unwrap();
        let resized = j.frame(0, true, false).unwrap().new;
        // Never sent: a failed batch gives its number to nobody.
        j.append(Input::Keys(b"de")).unwrap();
        let (_, failed) = j.prepare(0, true, false, None).unwrap();
        let passed = j.frame(0, true, true).unwrap().new;
        let (retry, batch) = j.prepare(0, true, false, Some(failed)).unwrap();
        assert!(first < probe && probe < resized && failed.number() < passed && passed < retry.new);
        j.sent(batch, 0);
        // Acknowledged input leaves the journal, not the count.
        assert!(j.acknowledge(resized));
        // The number the failed batch would have had says less, never more.
        for (number, keys) in [
            (first, 3),
            (probe, 3),
            (resized, 3),
            (failed.number(), 3),
            (passed, 3),
            (retry.new, 5),
        ] {
            assert_eq!(j.echoed(number, true), Some(keys), "{number}");
            assert_eq!(j.echoed(number, true), Some(keys), "{number} again");
        }
        // One write can take several states.
        j.append(Input::Keys(&vec![b'x'; BATCH])).unwrap();
        let part = j.frame(0, true, false).unwrap();
        assert!(j.acknowledge(part.new));
        let rest = j.frame(0, true, false).unwrap().new;
        let covered = j.echoed(part.new, true).unwrap();
        assert!(5 < covered && covered < 5 + BATCH as u64);
        assert_eq!(j.echoed(rest, true), Some(5 + BATCH as u64));
    }

    #[test]
    fn an_impossible_echo_report_is_refused_and_forgotten() {
        let mut j = Journal::default();
        let numbers: Vec<_> = (0..3).map(|_| key(&mut j, 1)).collect();
        assert_eq!(j.echoed(numbers[1], true), Some(2));
        for number in [0, numbers[0], numbers[2] + 1, u64::MAX] {
            assert_eq!(j.echoed(number, true), None, "{number}");
        }
        assert_eq!(j.echoed(numbers[1], true), Some(2));
        assert_eq!(j.echoed(numbers[2], true), Some(3));
        // The frames that end a session have numbers above every input.
        assert_eq!(j.echoed(u64::MAX, false), Some(3));
        assert_eq!(j.echoed(numbers[2], false), None);
    }

    #[test]
    fn forgotten_states_only_make_an_echo_report_smaller() {
        let mut j = Journal::default();
        let numbers: Vec<_> = (0..MARKS + 40)
            .map(|_| {
                let number = key(&mut j, 1);
                assert!(j.acknowledge(number));
                // What brings no key takes no room.
                j.frame(0, true, true).unwrap();
                number
            })
            .collect();
        assert_eq!(j.marks.len(), MARKS);
        let mut last = 0;
        for (typed, number) in (1..).zip(numbers) {
            let covered = j.echoed(number, true).unwrap();
            assert!(last <= covered && covered <= typed);
            assert_eq!(covered == typed, typed > 40);
            last = covered;
        }
    }
}
