// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Evaluate the legacy renderer's rules directly on Replay.java's state and
//! TextStyle dump. Do not use the production style or geometry helpers here.
use super::{reference::*, tests::terminal, *};
use std::{collections::HashSet, env, fs, path::PathBuf};

fn hex(s: &str) -> Vec<u8> {
    assert!(s.len().is_multiple_of(2));
    s.as_bytes()
        .as_chunks::<2>()
        .0
        .iter()
        .map(|b| u8::from_str_radix(std::str::from_utf8(b).unwrap(), 16).unwrap())
        .collect()
}

struct JavaCell {
    text: String,
    width: u8,
    fg: i32,
    bg: i32,
    effect: i32,
}
impl JavaCell {
    fn parse(src: &str) -> Self {
        let p: Vec<_> = src.split(':').collect();
        Self {
            text: String::from_utf8(hex(p[0])).unwrap(),
            width: p[1].parse().unwrap(),
            fg: p[2].parse().unwrap(),
            bg: p[3].parse().unwrap(),
            effect: p[4].parse().unwrap(),
        }
    }
    fn pair(&self, palette: &[u32], reverse: bool) -> [u32; 2] {
        let lookup = |i: i32, fallback: usize| {
            if i < 0 {
                palette[fallback]
            } else if i >= 256 {
                0xff000000 | (i as u32 & 0xffffff)
            } else {
                palette[i as usize]
            }
        };
        let index = if (0..8).contains(&self.fg) && self.effect & 9 != 0 {
            self.fg + 8
        } else {
            self.fg
        };
        let mut colors = [lookup(index, 256), lookup(self.bg, 257)];
        if reverse != (self.effect & 16 != 0) {
            colors.swap(0, 1);
        }
        if self.effect & 256 != 0 {
            colors[0] = u32::from_be_bytes(
                colors[0]
                    .to_be_bytes()
                    .map(|c| (u16::from(c) * 2 / 3) as u8),
            ) | 0xff000000;
        }
        colors
    }
    fn decor(&self) -> (u8, bool) {
        let f = self.effect;
        let flags = [f & 9 != 0, f & 2 != 0, f & 64 != 0, f & 32 != 0, f & 8 != 0];
        (
            flags
                .into_iter()
                .rev()
                .fold(0, |v, on| v * 2 + u8::from(on)),
            f & 4 != 0,
        )
    }
    fn can_borrow(
        &self,
        next: Option<&Self>,
        symbols: &HashSet<u32>,
        palette: &[u32],
        reverse: bool,
    ) -> bool {
        let Some(other) = next else { return false };
        let cp = self.text.chars().next().unwrap() as u32;
        if self.width != 1
            || cp < 128
            || graphic(self)
            || self.text.chars().count() != 1
            || (0x1f1e6..=0x1f1ff).contains(&cp)
            || !symbols.contains(&cp)
            || other.text != " "
        {
            return false;
        }
        (self.fg, self.bg, self.effect) == (other.fg, other.bg, other.effect)
            || (self.effect | other.effect) & 68 == 0
                && self.pair(palette, reverse)[1] == other.pair(palette, reverse)[1]
    }
}

// The frozen dump supplies the text. Validate the current wire repertoire
// independently of the production classifier.
fn graphic(c: &JavaCell) -> bool {
    c.text.chars().count() == 1
        && matches!(c.text.chars().next().unwrap() as u32,
        0x2500..=0x259f|0x2800..=0x28ff|0xe0b0..=0xe0bf|0x1cd00..=0x1cde5|0x1fb00..=0x1fb3b|0x1fb70..=0x1fb8b)
}

fn compare_row(image: &Image, y: i32, input: &str, symbols: &HashSet<u32>) {
    let mut fields = input.split_whitespace();
    assert_eq!(fields.next(), Some("R"));
    assert_eq!(fields.next().unwrap().parse::<i32>().unwrap(), y);
    let row = &image.rows[(y - image.stamp.first_row) as usize];
    assert_eq!(row.wrapped, fields.next().unwrap() == "true");
    let java: Vec<_> = fields.map(JavaCell::parse).collect();
    assert_eq!(java.len(), row.cells.len());
    let palette = &image.meta.palette;
    let reverse = image.meta.flags & 4 != 0;
    let (cy, cx, shape) = image.meta.cursor;
    let cursor = cy == y && image.meta.flags & 1 != 0;
    for (x, cell) in row.cells.iter().enumerate() {
        let lead = if java[x].width == 0 { x - 1 } else { x };
        let glyph = &java[lead];
        let width = java[x].width;
        assert_eq!(cell.width, if width == 3 { 1 } else { width });
        assert_eq!(width == 3, row.padded && x + 1 == java.len());
        if width != 3 {
            assert!(cell.text.as_ref() == glyph.text, "text mismatch at {y}/{x}");
        }
        let under_cursor =
            cursor && (cx == lead as i32 || (glyph.width == 2 && cx == lead as i32 + 1));
        let [fg, bg] = glyph.pair(palette, reverse);
        let [on, paper] = glyph.pair(palette, reverse || (under_cursor && shape == 0));
        assert_eq!(cell.colors, [fg, bg, on, paper], "color at {y}/{x}");
        assert_eq!(
            (cell.flags, cell.line != 0),
            glyph.decor(),
            "style at {y}/{x}"
        );
        assert_eq!(
            cell.graphic,
            if graphic(glyph) { [8, 0, 0] } else { [0; 3] },
            "graphic at {y}/{x}"
        );
        let cp = glyph.text.chars().next().unwrap() as u32;
        assert_eq!(
            cell.symbol,
            glyph.width == 1
                && cp >= 128
                && glyph.text.chars().count() == 1
                && !graphic(glyph)
                && symbols.contains(&cp),
            "symbol at {y}/{x}"
        );
        let can = glyph.can_borrow(java.get(lead + 1), symbols, palette, reverse);
        let blocked = cursor && (cx == lead as i32 || cx == lead as i32 + 1);
        assert_eq!(
            cell.borrow,
            if !can {
                0
            } else if blocked {
                1
            } else {
                3
            },
            "borrow at {y}/{x}"
        );
    }
}

#[test]
#[ignore = "requires external replay, JDK character categories"]
fn java_semantics() {
    let dir = PathBuf::from(env::var_os("MOKE_VT_REPLAY").unwrap());
    let symbols: HashSet<u32> = fs::read_to_string(env::var_os("GOLDEN_SYMBOLS").unwrap())
        .unwrap()
        .lines()
        .map(|s| s.parse().unwrap())
        .collect();
    let palette = fs::read(dir.join("palette")).unwrap();
    let mut initial = [[0; 3]; 259];
    for (color, b) in initial.iter_mut().zip(palette.as_chunks::<3>().0) {
        color.copy_from_slice(b)
    }
    let dump = fs::read_to_string(dir.join("java.dump")).unwrap();
    let mut total = 0;
    let mut points = 0;
    // Use complete traces with comparable cell semantics. The erase and
    // grapheme-mode traces deliberately have different grid expectations.
    for name in [
        "dynamic",
        "editor",
        "history",
        "input",
        "multiplexer",
        "osc",
        "reflow",
        "search",
        "shell",
    ] {
        let trace = fs::read_to_string(dir.join("traces").join(format!("{name}.trace"))).unwrap();
        let mut steps = trace.lines();
        let start: Vec<_> = steps.next().unwrap().split_whitespace().collect();
        let mut t = terminal(start[1].parse().unwrap(), start[2].parse().unwrap());
        t.set_palette(initial).unwrap();
        let section = dump
            .split_once(&format!("T {name}.trace\n"))
            .unwrap()
            .1
            .split("\nT ")
            .next()
            .unwrap();
        let mut java = section.lines();
        for step in steps {
            let p: Vec<_> = step.split_whitespace().collect();
            match p[0] {
                "data" => {
                    t.feed_with_visibility(&hex(p[1]), true).unwrap();
                }
                "resize" => {
                    t.resize(
                        crate::Size {
                            cols: p[1].parse().unwrap(),
                            rows: p[2].parse().unwrap(),
                            cell_width: 8,
                            cell_height: 16,
                        },
                        Some(crate::Point {
                            col: p[3].parse().unwrap(),
                            row: p[4].parse().unwrap(),
                        }),
                    )
                    .unwrap();
                }
                "reset" => {
                    t.reset().unwrap();
                }
                "show" => {
                    let state: Vec<_> = java
                        .find(|s| s.starts_with("S "))
                        .unwrap()
                        .split_whitespace()
                        .collect();
                    let rows = state[2].parse::<i32>().unwrap();
                    let mut y = -state[3].parse::<i32>().unwrap();
                    while y < rows {
                        let image = receive(
                            &mut t,
                            VtFrameRequest {
                                first_row: y.min(0),
                                ..request(0)
                            },
                            None,
                            |_| {},
                        )
                        .unwrap();
                        assert_eq!(image.stamp.columns, state[1].parse::<i32>().unwrap());
                        assert_eq!(image.stamp.terminal_rows, rows);
                        assert_eq!(image.meta.history, state[3].parse::<i32>().unwrap());
                        assert_eq!(image.stamp.alternate, state[4] == "true");
                        assert_eq!(
                            image.meta.cursor,
                            (
                                state[6].parse().unwrap(),
                                state[5].parse().unwrap(),
                                state[8].parse().unwrap()
                            )
                        );
                        assert_eq!(image.meta.flags & 1 != 0, state[7] == "true");
                        assert_eq!(image.meta.flags & 4 != 0, state[15] == "true");
                        let rgb = hex(state[16]);
                        for (color, b) in image.meta.palette.iter().zip(rgb.as_chunks::<3>().0) {
                            assert_eq!(&color.to_be_bytes()[1..], b);
                        }
                        let stop = image.stamp.first_row + rows;
                        while y < stop {
                            compare_row(&image, y, java.next().unwrap(), &symbols);
                            total += image.stamp.columns;
                            y += 1;
                        }
                    }
                    points += 1;
                }
                "input" | "link" | "copy" | "find" | "history" => (),
                _ => panic!("unsupported replay command"),
            }
        }
        assert!(java.all(|l| !l.starts_with("S ")));
        println!("{name}: cumulative {points} points / {total} cells");
    }
    assert_eq!((points, total), (21, 48251));
}
