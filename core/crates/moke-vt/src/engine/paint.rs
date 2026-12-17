// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{Cursor, symbols::SYMBOLS};
use crate::Style;

pub(super) const GLYPH: u8 = 8;
pub(super) const FLAG_START: u8 = 8;

pub(super) fn primitive(cp: u32) -> [u8; 3] {
    if moke_glyph::classify(cp) && !moke_glyph::optional(cp) {
        [GLYPH, 0, 0]
    } else {
        [0; 3]
    }
}

pub(super) fn symbol(cp: u32) -> bool {
    if cp < 128 {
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
