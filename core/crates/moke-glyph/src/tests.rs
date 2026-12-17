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
    let codes: Vec<_> = (0..=0x10ffff).filter(|&cp| classify(cp)).collect();
    assert_eq!(codes.len(), 750);
    for cp in 0..=0x10ffff {
        let g = geometry(
            cp,
            Cell {
                w: 12,
                h: 24,
                light: 1,
            },
        );
        assert_eq!(!g.prims.is_empty(), classify(cp) && cp != 0x2800, "{cp:x}");
    }
    for w in 5..=40 {
        for h in 8..=80 {
            for light in [1, 2, 6] {
                let cell = Cell { w, h, light };
                for &cp in &codes {
                    let g = geometry(cp, cell);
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
                    let [tl, tr, bl, br] = [a, b, c, d].map(|cp| geometry(cp, cell));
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
    let render = |cp| geometry(cp, cell);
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
    let half = geometry(0x258c, odd);
    assert!(ink(&half, 3, 0) && !ink(&half, 4, 0));
    for (cp, lo, hi) in [(0x1fb00, 0, 7), (0x1fb03, 7, 13), (0x1fb0f, 13, 20)] {
        let g = geometry(cp, odd);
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
    );
    assert!((0..5).all(|x| ink(&tiny, x, 3) && !ink(&tiny, x, 4)));
}

#[test]
fn shades_use_uniform_coverage_and_private_symbols_stay_text() {
    let cell = Cell {
        w: 13,
        h: 23,
        light: 2,
    };
    for level in 1..=3 {
        let g = geometry(0x2590 + level, cell);
        assert!(
            matches!(g.prims[..], [Prim::Rect{x0:0,y0:0,x1:13,y1:23,alpha}] if alpha==level as u8 * 64)
        );
    }
    for cp in [0xe0d2, 0xe0d4] {
        assert!(!classify(cp));
        assert!(geometry(cp, cell).prims.is_empty());
    }
}

const BOX_CELL: Cell = Cell {
    w: 32,
    h: 32,
    light: 4,
};

fn box_mask(cp: u32) -> Glyph {
    let glyph = geometry(cp, BOX_CELL);
    assert!(
        glyph
            .prims
            .iter()
            .all(|p| matches!(p, Prim::Rect { alpha: 255, .. })),
        "{cp:x}"
    );
    glyph
}

#[test]
fn straight_edges_and_dash_counts_match_character_names() {
    // Frozen Unicode names are independent of both the host runtime and the arm table.
    let mut names = include_str!("../tests/fixtures/box-names.tsv").lines();
    for cp in (0x2500..=0x257f).filter(|cp| !(0x256d..=0x2573).contains(cp)) {
        let (code, name) = names.next().unwrap().split_once('\t').unwrap();
        assert_eq!(u32::from_str_radix(code, 16).unwrap(), cp);
        let name = name.strip_prefix("BOX DRAWINGS ").unwrap();
        let glyph = box_mask(cp);
        if name.contains("DASH") {
            let count = match name.split_whitespace().nth(1).unwrap() {
                "TRIPLE" => 3,
                "QUADRUPLE" => 4,
                "DOUBLE" => 2,
                _ => panic!("{name}"),
            };
            let on = |i| {
                if name.contains("HORIZONTAL") {
                    ink(&glyph, i, 16)
                } else {
                    ink(&glyph, 16, i)
                }
            };
            let runs = (0..32).filter(|&i| on(i) && (i == 0 || !on(i - 1))).count();
            assert_eq!(runs, count, "{name}");
            continue;
        }

        let weight = |word: &str| match word {
            "SINGLE" | "LIGHT" => Some(1),
            "HEAVY" => Some(2),
            "DOUBLE" => Some(3),
            _ => None,
        };
        let inherited = name.split_whitespace().next().and_then(weight);
        for (side, axis, edge) in [
            ("LEFT", "HORIZONTAL", 0),
            ("RIGHT", "HORIZONTAL", 31),
            ("UP", "VERTICAL", 0),
            ("DOWN", "VERTICAL", 31),
        ] {
            let stroke = name
                .split(" AND ")
                .find(|s| s.contains(side) || s.contains(axis))
                .map(|s| {
                    s.split_whitespace()
                        .find_map(weight)
                        .or(inherited)
                        .expect(name)
                });
            for i in 0..32 {
                let actual = if axis == "HORIZONTAL" {
                    ink(&glyph, edge, i)
                } else {
                    ink(&glyph, i, edge)
                };
                let expected = match stroke {
                    None => false,
                    Some(1) => (14..18).contains(&i),
                    Some(2) => (12..20).contains(&i),
                    Some(3) => (10..14).contains(&i) || (18..22).contains(&i),
                    _ => unreachable!(),
                };
                assert_eq!(actual, expected, "{name} {side} {i}");
            }
        }
    }
    assert!(names.next().is_none());
}

#[test]
fn junctions_preserve_nested_rails_and_single_branches() {
    for (ch, expected) in [
        ('╔', "...../.####/.#.../.#.##/.#.#."),
        ('╒', "...../..###/..#../..###/..#.."),
        ('╓', "...../...../.####/.#.#./.#.#."),
        ('╠', ".#.#./.#.##/.#.../.#.##/.#.#."),
        ('╪', "..#../#####/..#../#####/..#.."),
        ('╫', ".#.#./.#.#./#####/.#.#./.#.#."),
        ('╬', ".#.#./##.##/...../##.##/.#.#."),
    ] {
        let glyph = box_mask(ch as u32);
        for (y, row) in expected.split('/').enumerate() {
            for (x, mark) in row.chars().enumerate() {
                assert_eq!(
                    ink(&glyph, 8 + 4 * x as i32, 8 + 4 * y as i32),
                    mark == '#',
                    "{ch} ({x},{y})"
                );
            }
        }
    }
}
