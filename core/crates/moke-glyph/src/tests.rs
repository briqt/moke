// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;

fn check_bounds(g: &Glyph, cell: Cell) {
    let point = |x: f32, y: f32| {
        assert!(
            (0.0..=cell.w as f32).contains(&x) && (0.0..=cell.h as f32).contains(&y),
            "{x},{y} in {cell:?}"
        )
    };
    for p in &g.prims {
        match p {
            Prim::Rect {
                x0,
                y0,
                x1,
                y1,
                alpha,
            } => {
                point(*x0 as f32, *y0 as f32);
                point(*x1 as f32, *y1 as f32);
                assert!(x0 < x1 && y0 < y1 && *alpha != 0);
            }
            Prim::Fill(path) => {
                assert!(matches!(path[..], [Op::Move(..), .., Op::Close]));
                for op in path {
                    match *op {
                        Op::Move(x, y) | Op::Line(x, y) => point(x, y),
                        Op::Cubic(a, b, c, d, x, y) => {
                            point(a, b);
                            point(c, d);
                            point(x, y);
                        }
                        Op::Close => {}
                    }
                }
            }
        }
    }
}

fn ink(g: &Glyph, x: i32, y: i32) -> bool {
    g.prims
        .iter()
        .any(|p| matches!(*p,Prim::Rect{x0,y0,x1,y1,..} if x0<=x && x<x1 && y0<=y && y<y1))
}

#[test]
fn repertoire_and_edges() {
    let style = Style {
        notches: true,
        ..Style::default()
    };
    let codes: Vec<_> = (0..=0x10ffff).filter(|&cp| classify(cp)).collect();
    assert_eq!(codes.len(), 752);
    for cp in 0..=0x10ffff {
        let g = geometry(
            cp,
            Cell {
                w: 12,
                h: 24,
                light: 1,
            },
            style,
        );
        assert_eq!(!g.prims.is_empty(), classify(cp) && cp != 0x2800, "{cp:x}");
    }
    for w in 5..=40 {
        for h in 8..=80 {
            for light in [1, 2, 6] {
                let cell = Cell { w, h, light };
                for &cp in &codes {
                    let g = geometry(cp, cell, style);
                    check_bounds(&g, cell);
                    assert_eq!(g.prims.is_empty(), cp == 0x2800, "{cp:x} {cell:?}");
                    if (0x2800..=0x28ff).contains(&cp) {
                        assert_eq!(g.prims.len(), (cp as u8).count_ones() as usize);
                    }
                }
                for (a, b, c, d) in [
                    (0x250c, 0x2510, 0x2514, 0x2518),
                    (0x250f, 0x2513, 0x2517, 0x251b),
                    (0x2554, 0x2557, 0x255a, 0x255d),
                ] {
                    let [tl, tr, bl, br] = [a, b, c, d].map(|cp| geometry(cp, cell, style));
                    let (x, y) = (i32::from(w) - 1, i32::from(h) - 1);
                    for i in 0..=x {
                        assert_eq!(ink(&tl, i, y), ink(&bl, i, 0));
                        assert_eq!(ink(&tr, i, y), ink(&br, i, 0));
                    }
                    for i in 0..=y {
                        assert_eq!(ink(&tl, x, i), ink(&tr, 0, i));
                        assert_eq!(ink(&bl, x, i), ink(&br, 0, i));
                    }
                }
            }
        }
    }
}

#[test]
fn partition_masks_and_rounding() {
    let cell = Cell {
        w: 8,
        h: 24,
        light: 1,
    };
    let render = |cp| geometry(cp, cell, Style::default());
    // Remove patterns representable by other block characters from the binary sequence.
    for (base, rows, aliases) in [
        (0x1fb00, 3, &[0x258c, 0x2590][..]),
        (
            0x1cd00,
            4,
            &[
                0x2580, 0x2582, 0x2584, 0x2586, 0x258c, 0x2590, 0x1fb82, 0x1fb85,
            ][..],
        ),
    ] {
        let sample = |g: &Glyph| {
            (0..rows * 2).fold(0u32, |v, i| {
                v | (u32::from(ink(g, i % 2 * 4 + 2, (2 * (i / 2) + 1) * 12 / rows)) << i)
            })
        };
        let mut skip: Vec<_> = aliases.iter().map(|&cp| sample(&render(cp))).collect();
        if rows == 4 {
            skip.extend((0x2596..=0x259f).map(|cp| sample(&render(cp))));
            skip.extend([1, 2, 64, 128, 20, 40]);
        }
        let mut code = base;
        for mask in 1..(1u32 << (2 * rows)) - 1 {
            if !skip.contains(&mask) {
                assert_eq!(sample(&render(code)), mask, "{code:x}");
                code += 1;
            }
        }
        assert_eq!(code, if rows == 3 { 0x1fb3c } else { 0x1cde6 });
    }
    let odd = Cell {
        w: 7,
        h: 20,
        light: 1,
    };
    let half = geometry(0x258c, odd, Style::default());
    assert!(ink(&half, 3, 0) && !ink(&half, 4, 0));
    for (cp, lo, hi) in [(0x1fb00, 0, 7), (0x1fb03, 7, 13), (0x1fb0f, 13, 20)] {
        let g = geometry(cp, odd, Style::default());
        for y in 0..20 {
            assert_eq!(ink(&g, 1, y), (lo..hi).contains(&y));
        }
    }
    let tiny = geometry(
        0x2508,
        Cell {
            w: 5,
            h: 8,
            light: 8,
        },
        Style::default(),
    );
    assert!((0..5).all(|x| ink(&tiny, x, 3) && !ink(&tiny, x, 4)));
}

#[test]
fn comparison_styles_stay_inside_the_cell() {
    for shade in [Shade::Solid, Shade::Dither, Shade::Stipple] {
        let alt = Style {
            shade,
            width_based: true,
            circular_arcs: true,
            round_dots: true,
            notches: false,
        };
        for w in [5, 12, 39] {
            let cell = Cell { w, h: 21, light: 2 };
            for cp in [0x256d, 0x2570, 0x28ff, 0x2591, 0x2592, 0x2593] {
                check_bounds(&geometry(cp, cell, alt), cell);
            }
            assert!(geometry(0xe0d2, cell, alt).prims.is_empty());
        }
    }
}
