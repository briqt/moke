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

enum Segment {
    Data(Zeroizing<Vec<u8>>, usize),
    Size(Grid),
}

#[derive(Default, Clone, Copy)]
struct Prefix {
    number: u64,
    end: u64,
}

#[derive(Default)]
pub(super) struct Journal {
    events: VecDeque<Segment>,
    bytes: usize,
    segments: usize,
    head: Prefix,
    tip: Prefix,
    end: u64,
    sent: VecDeque<Prefix>,
    probe: Option<Prefix>,
    // Newer input cannot fit until the anchor advances.
    constrained: bool,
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
                    if self.end > self.tip.end {
                        *last = grid;
                        return Ok(());
                    }
                }
                if self.events.len() - self.segments >= 4097 {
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

    // Reserve the worst-case wire overhead per segment. Re-encoding after
    // releasing a prefix can only increase the remaining usable space.
    fn suffix(&self, limit: u64) -> (Vec<u8>, u64) {
        let mut diff = Vec::new();
        let mut end = self.head.end;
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
                    if *off + size < data.len() {
                        break;
                    }
                }
            }
        }
        (diff, end)
    }

    pub fn frame(&mut self, ack: u64, allow_input: bool, probe: bool) -> Result<Instruction> {
        let extend = allow_input && self.changed();
        let (diff, end) = self.suffix(if extend { self.end } else { self.tip.end });
        if end < self.tip.end {
            return Err(Error::Malformed);
        }
        if extend {
            self.constrained = end < self.end;
        }
        if probe || end > self.tip.end || (diff.is_empty() && self.sent.len() < WINDOW) {
            let number = self
                .tip
                .number
                .checked_add(1)
                .filter(|n| *n != u64::MAX)
                .ok_or(Error::Exhausted)?;
            self.tip = Prefix { number, end };
            if probe {
                self.probe = Some(self.tip);
            } else {
                self.sent.push_back(self.tip);
            }
        }
        Ok(Instruction {
            old: self.head.number,
            new: self.tip.number,
            ack,
            discard: self.head.number,
            diff,
        })
    }

    /// Closing must never introduce an additional keystroke. Reference the
    /// last transmitted prefix even if its acknowledgment is still in flight.
    pub fn closing(&self, ack: u64, request: bool) -> Result<Instruction> {
        let new = if request {
            u64::MAX
        } else {
            self.tip
                .number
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
}
