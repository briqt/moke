// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Cell-local, color-independent terminal geometry. Coordinates are in physical pixels.
mod blocks;
mod curves;
mod lines;
#[cfg(test)]
mod tests;

#[derive(Clone, Copy, Debug)]
pub struct Cell {
    pub w: u16,
    pub h: u16,
    pub light: u16,
}

#[derive(Clone, Copy, Debug, Default)]
pub enum Shade {
    #[default]
    Solid,
    Dither,
    Stipple,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct Style {
    pub shade: Shade,
    pub width_based: bool,
    pub circular_arcs: bool,
    pub round_dots: bool,
    pub notches: bool,
}

#[derive(Debug, Default)]
pub struct Glyph {
    /// When present, the primitives describe one repeating tile in device pixels.
    pub repeat: Option<(u8, u8)>,
    pub prims: Vec<Prim>,
}

#[derive(Debug)]
pub enum Prim {
    Rect {
        x0: i32,
        y0: i32,
        x1: i32,
        y1: i32,
        alpha: u8,
    },
    Fill(Vec<Op>),
}

#[derive(Clone, Copy, Debug)]
pub enum Op {
    Move(f32, f32),
    Line(f32, f32),
    Cubic(f32, f32, f32, f32, f32, f32),
    Close,
}

/// Includes optional notches: frame classification must not depend on view preferences.
pub const RANGES: &[(u32, u32)] = &[
    (0x2500, 0x259f),
    (0x2800, 0x28ff),
    (0xe0b0, 0xe0bf),
    (0xe0d2, 0xe0d2),
    (0xe0d4, 0xe0d4),
    (0x1cd00, 0x1cde5),
    (0x1fb00, 0x1fb3b),
    (0x1fb70, 0x1fb8b),
];

/// Optional separators retain their text semantics until the view opts in.
pub fn optional(cp: u32) -> bool {
    matches!(cp, 0xe0d2 | 0xe0d4)
}

pub fn classify(cp: u32) -> bool {
    cp >= 0x2500 && RANGES.iter().any(|&(lo, hi)| cp >= lo && cp <= hi)
}

struct Tile {
    w: i32,
    h: i32,
    pen: i32,
    style: Style,
    glyph: Glyph,
}

impl Tile {
    fn rect(&mut self, x0: i32, y0: i32, x1: i32, y1: i32) {
        if x0 < x1 && y0 < y1 {
            self.glyph.prims.push(Prim::Rect {
                x0,
                y0,
                x1,
                y1,
                alpha: 255,
            });
        }
    }
    fn fill(&mut self, mut ops: Vec<Op>) {
        ops.push(Op::Close);
        self.glyph.prims.push(Prim::Fill(ops));
    }
}

/// Empty for the blank braille pattern, disabled optional forms and unclassified text.
pub fn geometry(cp: u32, cell: Cell, style: Style) -> Glyph {
    let (w, h) = (i32::from(cell.w), i32::from(cell.h));
    if w == 0 || h == 0 {
        return Glyph::default();
    }
    // Leave room for both rails, their gap, and outside margins.
    let pen = if style.width_based {
        (w + 4) / 8
    } else {
        i32::from(cell.light)
    };
    let mut t = Tile {
        w,
        h,
        pen: pen.clamp(1, (w.min(h) / 5).max(1)),
        style,
        glyph: Glyph::default(),
    };
    match cp {
        0x2500..=0x257f => t.lines(cp),
        0x2800..=0x28ff => t.braille(cp as u8),
        0xe0b0..=0xe0bf => t.separator(cp),
        _ if style.notches && optional(cp) => t.separator(cp),
        _ => t.blocks(cp),
    }
    t.glyph
}
