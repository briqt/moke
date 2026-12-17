// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{
    Op::{Cubic, Line, Move},
    Tile,
};

const CIRCLE: f32 = 0.552_284_8;

impl Tile {
    pub(super) fn dot(&mut self, x: i32, y: i32, size: i32) {
        let r = size as f32 / 2.;
        let (x, y) = (x as f32 + r, y as f32 + r);
        let k = CIRCLE * r;
        self.fill(vec![
            Move(x + r, y),
            Cubic(x + r, y + k, x + k, y + r, x, y + r),
            Cubic(x - k, y + r, x - r, y + k, x - r, y),
            Cubic(x - r, y - k, x - k, y - r, x, y - r),
            Cubic(x + k, y - r, x + r, y - k, x + r, y),
        ]);
    }

    pub(super) fn diagonal(&mut self, rising: bool) {
        let (w, h) = (self.w as f32, self.h as f32);
        // Intersect a constant-width strip with the four cell edges.
        let area = w.hypot(h) * self.pen as f32 / 2.;
        let dx = (area / h).min(w);
        let dy = (area / w).min(h);
        let y = |v| if rising { h - v } else { v };
        self.fill(vec![
            Move(0., y(0.)),
            Line(dx, y(0.)),
            Line(w, y(h - dy)),
            Line(w, y(h)),
            Line(w - dx, y(h)),
            Line(0., y(dy)),
        ]);
    }

    pub(super) fn arc(&mut self, right: bool, down: bool) {
        // Local axes point towards the two open ends, with the same integer
        // centre strip used by straight lines.
        let p = self.pen;
        let (x0, y0) = ((self.w - p) / 2, (self.h - p) / 2);
        let (x1, y1) = (x0 + p, y0 + p);
        let (a, b) = (
            if right { self.w - x0 } else { x1 },
            if down { self.h - y0 } else { y1 },
        );
        let r = a.min(b) as f32;
        let p = p as f32;
        let k = if self.style.circular_arcs {
            CIRCLE
        } else {
            0.75
        };
        let x = |v: f32| if right { x0 as f32 + v } else { x1 as f32 - v };
        let y = |v: f32| if down { y0 as f32 + v } else { y1 as f32 - v };
        let outer = (1. - k) * r;
        let inner = r - k * (r - p);
        self.fill(vec![
            Move(x(0.), y(b as f32)),
            Line(x(0.), y(r)),
            Cubic(x(0.), y(outer), x(outer), y(0.), x(r), y(0.)),
            Line(x(a as f32), y(0.)),
            Line(x(a as f32), y(p)),
            Line(x(r), y(p)),
            Cubic(x(inner), y(p), x(p), y(inner), x(p), y(r)),
            Line(x(p), y(b as f32)),
        ]);
    }

    pub(super) fn separator(&mut self, cp: u32) {
        let (w, h, p) = (self.w as f32, self.h as f32, self.pen as f32);
        let half = h / 2.;
        let notch = cp >= 0xe0d2;
        let flip = if notch { cp == 0xe0d4 } else { cp & 2 != 0 };
        let x = |v| if flip { w - v } else { v };
        if notch {
            self.fill(vec![
                Move(x(0.), 0.),
                Line(x(w), 0.),
                Line(x(w / 2.), half),
                Line(x(w), h),
                Line(x(0.), h),
            ]);
        } else if cp < 0xe0b4 {
            let d = (p * w.hypot(half) / half).min(w);
            let mut ops = vec![Move(x(0.), 0.), Line(x(w), half), Line(x(0.), h)];
            if cp & 1 == 1 {
                ops.extend([
                    Line(x(0.), h - d * half / w),
                    Line(x(w - d), half),
                    Line(x(0.), d * half / w),
                ]);
            }
            self.fill(ops);
        } else if cp < 0xe0b8 {
            let r = w.min(half);
            let edge = w - r;
            let k = r * CIRCLE;
            let mut ops = vec![
                Move(x(0.), 0.),
                Line(x(edge), 0.),
                Cubic(x(edge + k), 0., x(w), r - k, x(w), r),
                Line(x(w), h - r),
                Cubic(x(w), h - r + k, x(edge + k), h, x(edge), h),
                Line(x(0.), h),
            ];
            if cp & 1 == 1 && r > p {
                let k = (r - p) * CIRCLE;
                ops.extend([
                    Line(x(0.), h - p),
                    Line(x(edge), h - p),
                    Cubic(x(edge + k), h - p, x(w - p), h - r + k, x(w - p), h - r),
                    Line(x(w - p), r),
                    Cubic(x(w - p), r - k, x(edge + k), p, x(edge), p),
                    Line(x(0.), p),
                ]);
            }
            self.fill(ops);
        } else if cp & 1 == 1 {
            self.diagonal(matches!(cp, 0xe0bb | 0xe0bd));
        } else {
            let base = if cp & 4 == 0 { h } else { 0. };
            self.fill(vec![Move(x(0.), 0.), Line(x(w), base), Line(x(0.), h)]);
        }
    }
}
