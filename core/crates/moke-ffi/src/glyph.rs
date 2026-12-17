// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_glyph::{Cell, Op, Prim, Shade, Style, geometry};

#[derive(uniffi::Record)]
pub struct GlyphRequest {
    pub codepoint: i32,
    pub width: i32,
    pub height: i32,
    pub light: i32,
    // Bits 0..1: shade, 2: width-based, 3: circular arcs, 4: round dots, 5: notches.
    pub options: i32,
}

/// Query once when setting up the frame reader, never once per cluster.
#[uniffi::export]
pub fn glyph_ranges() -> Vec<i32> {
    moke_glyph::RANGES
        .iter()
        .flat_map(|&(a, b)| [a as i32, b as i32])
        .collect()
}

/// Ordered little-endian command streams. Each glyph ends in 0. Rectangles
/// carry one alpha byte and four i32 edges. Closed contours use f32 pairs.
/// An optional leading 6 supplies the repeat tile's width and height in pixels.
#[uniffi::export]
pub fn glyph_batch(requests: Vec<GlyphRequest>) -> Vec<u8> {
    let mut out = Vec::new();
    for req in requests {
        let style = Style {
            shade: match req.options & 3 {
                1 => Shade::Dither,
                2 => Shade::Stipple,
                _ => Shade::Solid,
            },
            width_based: req.options & 4 != 0,
            circular_arcs: req.options & 8 != 0,
            round_dots: req.options & 16 != 0,
            notches: req.options & 32 != 0,
        };
        let cell = Cell {
            w: req.width.clamp(0, 4096) as u16,
            h: req.height.clamp(0, 4096) as u16,
            light: req.light.clamp(1, 4096) as u16,
        };
        let glyph = geometry(req.codepoint as u32, cell, style);
        if let Some((w, h)) = glyph.repeat {
            out.extend([6, w, h]);
        }
        for prim in glyph.prims {
            match prim {
                Prim::Rect {
                    x0,
                    y0,
                    x1,
                    y1,
                    alpha,
                } => {
                    out.extend([1, alpha]);
                    for n in [x0, y0, x1, y1] {
                        out.extend(n.to_le_bytes());
                    }
                }
                Prim::Fill(path) => {
                    for op in path {
                        match op {
                            Op::Move(x, y) | Op::Line(x, y) => {
                                out.push(if matches!(op, Op::Move(..)) { 2 } else { 3 });
                                out.extend(x.to_le_bytes());
                                out.extend(y.to_le_bytes());
                            }
                            Op::Cubic(a, b, c, d, x, y) => {
                                out.push(4);
                                for v in [a, b, c, d, x, y] {
                                    out.extend(v.to_le_bytes());
                                }
                            }
                            Op::Close => out.push(5),
                        }
                    }
                }
            }
        }
        out.push(0);
    }
    out
}

#[test]
fn empty_glyph_keeps_batch_alignment() {
    let request = |codepoint| GlyphRequest {
        codepoint,
        width: 8,
        height: 16,
        light: 1,
        options: 0,
    };
    let bytes = glyph_batch(vec![request(0x2800), request(0x2592), request(0x2588)]);
    assert_eq!(&bytes[..3], &[0, 1, 128]);
    assert_eq!(&bytes[19..22], &[0, 1, 255]);
    assert_eq!(bytes.len(), 39);
}

#[test]
fn dither_payload_is_independent_of_cell_area() {
    for level in 1..=3 {
        let pattern = |size| {
            glyph_batch(vec![GlyphRequest {
                codepoint: 0x2590 + level,
                width: size,
                height: size * 2,
                light: 1,
                options: 1,
            }])
        };
        let bytes = pattern(5);
        assert_eq!(bytes, pattern(120));
        assert_eq!(&bytes[..3], &[6, 2, 2]);
        assert_eq!(bytes.len(), 4 + 18 * level as usize);
    }
}
