// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{Prim, Shade, Tile};

// Half-way ties belong to both halves. Narrow strips retain at least one pixel.
fn band(size: i32, start: i32, end: i32, parts: i32) -> (i32, i32) {
    let round = |n: i32| (size * n + parts / 2) / parts;
    let a = size - round(parts - start);
    let b = round(end);
    if a < b {
        (a, b)
    } else {
        let p = ((start + end) * size / (2 * parts)).min(size - 1);
        (p, p + 1)
    }
}

// Numbered subcells are read across each row. The sequential ranges skip
// patterns already encoded elsewhere (including the empty and full cells).
fn mask(cp: u32) -> (u8, i32) {
    let (mut value, holes, rows): (u32, &[u32], i32) = match cp {
        0x2596..=0x259f => return ([4, 8, 1, 13, 9, 7, 11, 2, 6, 14][(cp - 0x2596) as usize], 2),
        0x1fb00..=0x1fb3b => (cp - 0x1fb00, &[0, 21, 42], 3),
        0x1cd00..=0x1cde5 => (
            cp - 0x1cd00,
            &[
                0, 1, 2, 3, 5, 10, 15, 20, 40, 63, 64, 80, 85, 90, 95, 128, 160, 165, 170, 175,
                192, 240, 245, 250, 252,
            ],
            4,
        ),
        _ => return (0, 0),
    };
    for &skip in holes {
        if value < skip {
            break;
        }
        value += 1;
    }
    (value as u8, rows)
}

impl Tile {
    pub(super) fn blocks(&mut self, cp: u32) {
        let n = cp as i32;
        let eighths = [2, 3, 5, 6, 7];
        match cp {
            0x2580 => self.strip(false, 0, 4),
            0x2581..=0x2588 => self.strip(false, 0x2588 - n, 8),
            0x2589..=0x258f => self.strip(true, 0, 0x2590 - n),
            0x2590 => self.strip(true, 4, 8),
            0x2591..=0x2593 => self.shade((cp - 0x2590) as u8),
            0x2594 => self.strip(false, 0, 1),
            0x2595 => self.strip(true, 7, 8),
            0x1fb70..=0x1fb7b => {
                let pos = (n - 0x1fb70) % 6 + 1;
                self.strip(cp < 0x1fb76, pos, pos + 1);
            }
            0x1fb7c..=0x1fb7f => {
                let x = if matches!(cp, 0x1fb7c | 0x1fb7d) {
                    0
                } else {
                    7
                };
                let y = if matches!(cp, 0x1fb7d | 0x1fb7e) {
                    0
                } else {
                    7
                };
                self.strip(true, x, x + 1);
                self.strip(false, y, y + 1);
            }
            0x1fb80 | 0x1fb81 => {
                for y in if cp == 0x1fb80 {
                    &[0, 7][..]
                } else {
                    &[0, 2, 4, 7][..]
                } {
                    self.strip(false, *y, y + 1);
                }
            }
            0x1fb82..=0x1fb86 => self.strip(false, 0, eighths[(cp - 0x1fb82) as usize]),
            0x1fb87..=0x1fb8b => self.strip(true, 8 - eighths[(cp - 0x1fb87) as usize], 8),
            _ => {
                let (bits, rows) = mask(cp);
                for y in 0..rows {
                    let (top, bottom) = band(self.h, y, y + 1, rows);
                    for x in 0..2 {
                        if bits & (1 << (2 * y + x)) != 0 {
                            let (left, right) = band(self.w, x, x + 1, 2);
                            self.rect(left, top, right, bottom);
                        }
                    }
                }
            }
        }
    }
    fn strip(&mut self, vertical: bool, a: i32, b: i32) {
        let (lo, hi) = band(if vertical { self.w } else { self.h }, a, b, 8);
        if vertical {
            self.rect(lo, 0, hi, self.h)
        } else {
            self.rect(0, lo, self.w, hi)
        }
    }
    fn shade(&mut self, level: u8) {
        match self.style.shade {
            Shade::Solid => self.glyph.prims.push(Prim::Rect {
                x0: 0,
                y0: 0,
                x1: self.w,
                y1: self.h,
                alpha: level * 64,
            }),
            Shade::Dither => {
                // Repeat one pixel-aligned tile across cell boundaries, even for odd widths.
                let (w, h) = (self.w.min(2), self.h.min(2));
                self.glyph.repeat = Some((w as u8, h as u8));
                for &(x, y) in &[(0, 0), (1, 1), (1, 0)][..usize::from(level)] {
                    if x < w && y < h {
                        self.rect(x, y, x + 1, y + 1);
                    }
                }
            }
            Shade::Stipple => {
                let edge =
                    |n: i32, size: i32, count: i32| (n.clamp(0, count) * size + count / 2) / count;
                for y in 0..=8 {
                    for x in 0..=4 {
                        let dots = (x & 1) + (y & 1);
                        let on = match level {
                            1 => dots == 0,
                            2 => dots != 1,
                            _ => dots != 0,
                        };
                        if on {
                            self.rect(
                                edge(x * 2 - 1, self.w, 8),
                                edge(y * 2 - 1, self.h, 16),
                                edge(x * 2 + 1, self.w, 8),
                                edge(y * 2 + 1, self.h, 16),
                            );
                        }
                    }
                }
            }
        }
    }
    pub(super) fn braille(&mut self, bits: u8) {
        let d = (self.w / 4).min(self.h / 8).max(1);
        for (i, bit) in [0, 3, 1, 4, 2, 5, 6, 7].into_iter().enumerate() {
            if bits & (1 << bit) == 0 {
                continue;
            }
            let i = i as i32;
            let x = (((2 * (i % 2) + 1) * self.w - 2 * d + 2) / 4).min(self.w - d);
            let y = (((2 * (i / 2) + 1) * self.h - 4 * d + 4) / 8).min(self.h - d);
            if self.style.round_dots {
                self.dot(x, y, d)
            } else {
                self.rect(x, y, x + d, y + d);
            }
        }
    }
}
