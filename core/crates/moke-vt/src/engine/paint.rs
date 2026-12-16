// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{Cursor, symbols::SYMBOLS};
use crate::Style;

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

pub(super) fn primitive(cp: u32) -> [u8; 3] {
    let i = cp as u8;
    match cp {
        0x256d..=0x2570 => [2, [3, 2, 0, 1][(cp - 0x256d) as usize], 0],
        0x2571..=0x2573 => [3, i - 0x70, 0],
        0x2500..=0x257f => [
            1,
            ARMS[i as usize],
            match i {
                4..=7 => 3,
                8..=11 => 4,
                0x4c..=0x4f => 2,
                _ => 0,
            },
        ],
        0x2580 => [4, 0, 4],
        0x2581..=0x2588 => [4, 2, i - 0x80],
        0x2589..=0x258f => [4, 3, 0x90 - i],
        0x2590 => [4, 1, 4],
        0x2591..=0x2593 => [6, i - 0x90, 0],
        0x2594 => [4, 0, 1],
        0x2595 => [4, 1, 1],
        0x2596..=0x259f => [5, [4, 8, 1, 13, 9, 7, 11, 2, 6, 14][(i - 0x96) as usize], 0],
        0xe0b0..=0xe0b7 => [7, (i & 4) | ((i & 2) >> 1) | ((i & 1) << 1), 0],
        _ => [0; 3],
    }
}

pub(super) fn symbol(cp: u32) -> bool {
    if cp < 128 || matches!(cp,0x2500..=0x259f|0xe0b0..=0xe0b7) {
        return false;
    }
    let index = SYMBOLS.partition_point(|&(_, end)| end < cp);
    SYMBOLS.get(index).is_some_and(|&(start, _)| start <= cp)
}

const BOLD: u16 = 1;
const ITALIC: u16 = 2;
const DIM: u16 = 4;
const BLINK: u16 = 8;
const INVERSE: u16 = 16;
const HIDDEN: u16 = 32;
const STRIKE: u16 = 64;
const LINE: u16 = 0x700;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(super) struct Paint {
    pub colors: [u32; 4],
    pub flags: u8,
    pub underline: u8,
    pub line_color: [u32; 2],
    pub link: i32,
}

pub(super) struct Brush<'a> {
    pub palette: &'a [u32; 259],
    pub reverse: bool,
    pub cursor: Option<Cursor>,
}

impl Brush<'_> {
    fn color(&self, index: i32, default: u32, bright: bool) -> u32 {
        match index {
            -1 => default,
            0..=7 if bright => self.palette[index as usize + 8],
            0..=255 => self.palette[index as usize],
            _ => 0xff000000 | index as u32,
        }
    }

    pub fn resolve(
        &self,
        style: Style,
        selected: bool,
        focus: bool,
        block: bool,
        link: i32,
    ) -> Paint {
        let f = style.flags;
        let bold = f & (BOLD | BLINK) != 0;
        let fg = self.color(style.fg, self.palette[256], bold);
        let bg = self.color(style.bg, self.palette[257], false);
        let phase = |cursor: bool| {
            let invert = (self.reverse || cursor || selected) ^ (f & INVERSE != 0);
            let (ink, paper) = if invert { (bg, fg) } else { (fg, bg) };
            let ink = if focus {
                if cursor || selected { ink } else { 0xff141516 }
            } else if f & DIM != 0 {
                let dim = |c: u32| ((ink >> c) & 255) * 2 / 3;
                0xff000000 | (dim(16) << 16) | (dim(8) << 8) | dim(0)
            } else {
                ink
            };
            (ink, paper)
        };
        let (ink, paper) = phase(false);
        let (on, on_paper) = if block { phase(true) } else { (ink, paper) };
        Paint {
            colors: [ink, paper, on, on_paper],
            flags: u8::from(bold)
                | (f & ITALIC) as u8
                | ((f & STRIKE) >> 4) as u8
                | ((f & HIDDEN) >> 2) as u8
                | ((f & BLINK) << 1) as u8,
            underline: ((f & LINE) >> 8) as u8,
            line_color: [ink, on].map(|c| self.color(style.underline, c, false)),
            link,
        }
    }
}

// Compare source styles before relaxing equality for undecorated blanks.
// Suppress ink conflicts for both columns, separately for each cursor phase.
#[derive(Clone, Copy)]
pub(super) struct Borrow {
    pub style: Style,
    pub background: u32,
    pub covered: bool,
    pub cursor: bool,
}
impl Borrow {
    pub fn mask(self, next: Self) -> u8 {
        if self.covered || next.covered {
            return 0;
        }
        if self.style != next.style
            && (((self.style.flags | next.style.flags) & (LINE | STRIKE)) != 0
                || self.background != next.background)
        {
            return 0;
        }
        if self.cursor || next.cursor { 1 } else { 3 }
    }
}
