// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

// Two bits per arm, left, right, up, down. Weights are none, light, heavy, double.
// Indexed by Unicode Box Drawings, matching CellGlyph.
const ARMS: [u8; 128] = [
    0x05, 0x0a, 0x50, 0xa0, 0x05, 0x0a, 0x50, 0xa0, 0x05, 0x0a, 0x50, 0xa0, 0x44, 0x48, 0x84, 0x88,
    0x41, 0x42, 0x81, 0x82, 0x14, 0x18, 0x24, 0x28, 0x11, 0x12, 0x21, 0x22, 0x54, 0x58, 0x64, 0x94,
    0xa4, 0x68, 0x98, 0xa8, 0x51, 0x52, 0x61, 0x91, 0xa1, 0x62, 0x92, 0xa2, 0x45, 0x46, 0x49, 0x4a,
    0x85, 0x86, 0x89, 0x8a, 0x15, 0x16, 0x19, 0x1a, 0x25, 0x26, 0x29, 0x2a, 0x55, 0x56, 0x59, 0x5a,
    0x65, 0x95, 0xa5, 0x66, 0x69, 0x96, 0x99, 0x6a, 0x9a, 0xa6, 0xa9, 0xaa, 0x05, 0x0a, 0x50, 0xa0,
    0x0f, 0xf0, 0x4c, 0xc4, 0xcc, 0x43, 0xc1, 0xc3, 0x1c, 0x34, 0x3c, 0x13, 0x31, 0x33, 0x5c, 0xf4,
    0xfc, 0x53, 0xf1, 0xf3, 0x4f, 0xc5, 0xcf, 0x1f, 0x35, 0x3f, 0x5f, 0xf5, 0xff, 0x44, 0x41, 0x11,
    0x14, 0x00, 0x00, 0x00, 0x01, 0x10, 0x04, 0x40, 0x02, 0x20, 0x08, 0x80, 0x09, 0x90, 0x06, 0x60,
];

use super::Tile;

// Bias an indivisible spare pixel to the trailing margin on both axes.
fn center(size: i32, width: i32) -> (i32, i32) {
    let start = (size - width) / 2;
    (start, start + width)
}

impl Tile {
    pub(super) fn lines(&mut self, cp: u32) {
        let arms = ARMS[(cp - 0x2500) as usize];
        let mut weights = [arms & 3, (arms >> 2) & 3, (arms >> 4) & 3, arms >> 6];
        if self.w.min(self.h) < 3 {
            for v in &mut weights {
                *v = u8::from(*v != 0);
            }
        }
        match cp {
            0x2571..=0x2573 => {
                if cp != 0x2572 {
                    self.diagonal(true);
                }
                if cp != 0x2571 {
                    self.diagonal(false);
                }
                return;
            }
            0x256d..=0x2570 if self.w.min(self.h) >= 5 => {
                self.arc(weights[1] != 0, weights[3] != 0);
                return;
            }
            _ => {}
        }
        let count = match cp {
            0x2504..=0x2507 => 3,
            0x2508..=0x250b => 4,
            0x254c..=0x254f => 2,
            _ => 0,
        };
        if count > 0 {
            let vertical = weights[0] == 0;
            let (len, span) = if vertical {
                (self.h, self.w)
            } else {
                (self.w, self.h)
            };
            let gap = ((len + count * 2) / (count * 4)).max(1);
            if len >= count * (gap + 1) {
                let (lo, hi) = center(
                    span,
                    self.pen * i32::from(weights[if vertical { 2 } else { 0 }]),
                );
                for i in 0..count {
                    let boundary = |n: i32| (len * n + count / 2) / count;
                    self.bar(
                        vertical,
                        boundary(i) + gap / 2,
                        boundary(i + 1) - (gap + 1) / 2,
                        lo,
                        hi,
                    );
                }
                return;
            }
        }
        for i in 0..4 {
            if weights[i] != 0 {
                self.arm(i, weights)
            }
        }
    }

    fn bar(&mut self, vertical: bool, a: i32, b: i32, lo: i32, hi: i32) {
        if vertical {
            self.rect(lo, a, hi, b)
        } else {
            self.rect(a, lo, b, hi)
        }
    }

    fn arm(&mut self, i: usize, weights: [u8; 4]) {
        let vertical = i >= 2;
        let (len, span) = if vertical {
            (self.h, self.w)
        } else {
            (self.w, self.h)
        };
        let p = self.pen;
        let back = i.is_multiple_of(2);
        let side = if vertical { 0 } else { 2 };
        let branch = [weights[side], weights[side + 1]];
        let cross = branch[0].max(branch[1]);
        let opposite = weights[i ^ 1];
        let width = weights[i];
        let (lo, hi) = center(span, p * i32::from(width));
        let (before, after) = center(len, p * i32::from(cross));
        let far = if back { after } else { before };
        let near = if back { before + p } else { after - p };
        let mut draw = |a, b, end| {
            let (start, stop) = if back { (0, end) } else { (end, len) };
            self.bar(vertical, start, stop, a, b);
        };
        if width == 3 {
            // Inner rails turn at the near side. Outer rails either continue
            // through a junction or reach the far side of a corner.
            for (lane, (a, b)) in [(lo, lo + p), (hi - p, hi)].into_iter().enumerate() {
                let end = if branch[lane] == 3 {
                    near
                } else if opposite == 3 {
                    len / 2
                } else {
                    far
                };
                draw(a, b, end);
            }
        } else {
            draw(
                lo,
                hi,
                if opposite == 0 && branch == [3, 3] {
                    near
                } else {
                    far
                },
            );
        }
    }
}
