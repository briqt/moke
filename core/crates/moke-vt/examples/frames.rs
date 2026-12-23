// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Writes the frames of scripted terminals, so renderers can be compared
//! across revisions. Usage: `frames <script> <output directory>`.
//!
//! Script lines:
//! - `palette <259 ARGB integers>` for terminals opened afterwards
//! - `frame <columns> <rows>` opens a terminal with 8×16 cells
//! - `data <hex>` remote output
//! - `resize <columns> <rows> <column> <row>` keeps that cell anchored when it is shown
//! - `reset`
//! - `find <hex>` clears any earlier search, searches to the end and focuses the first match
//! - `view <first row> <fraction of a row in 1/65536>`: any fraction adds the
//!   row that comes into sight below
//! - `select <first row> <last row> <first column> <last column>`
//! - `tap <row> <first column> <last column>...` highlights the spans as a tap
//! - `draw` writes the current frame to `<n>.vtf1`, counting from 0
//!
//! A frame file holds the frame's parts in order, each as a little-endian
//! `u32` length followed by its bytes.

use moke_vt::engine::{Find, Mutation, Overlay, VtFrameRequest, VtFrameStamp};
use moke_vt::{Palette, Point, Size, Span, Terminal};
use std::{env, fs, path::Path};

const SESSION: &str = "frames";

struct Open {
    term: Terminal,
    size: Size,
    history: i32,
    alternate: bool,
    anchored: [bool; 2],
    top: i32,
    extra: u32,
    query: i64,
}

impl Open {
    fn new(size: Size, palette: &Palette) -> Self {
        let term = Terminal::new(size, 2000usize.max(size.rows.into())).unwrap();
        let mut open = Self {
            term,
            size,
            history: 0,
            alternate: false,
            anchored: [false; 2],
            top: 0,
            extra: 0,
            query: 0,
        };
        open.apply(Mutation::Palette(Box::new(*palette)));
        open.apply(Mutation::CursorStyle(0));
        open
    }

    fn apply(&mut self, mutation: Mutation) {
        let update = self.term.apply_mutation(SESSION.into(), mutation).unwrap();
        self.history = update.history;
        self.alternate = update.alternate;
    }

    /// Confirms a complete frame of the current view.
    fn confirm(&mut self) -> (VtFrameStamp, Vec<Vec<u8>>) {
        let request = VtFrameRequest {
            session_id: SESSION.into(),
            binding: 1,
            window_id: 1,
            first_row: self.top,
            shift: None,
            extra_rows: self.extra,
            base_id: 0,
            pending_id: 0,
            part: 0,
        };
        let frame = self.term.freeze_frame(request, usize::MAX).unwrap();
        let mut parts = vec![];
        while let Ok(part) = frame.part(parts.len() as u32) {
            parts.push(part);
        }
        let stamp = frame.stamp().clone();
        self.term.confirm_frame(&stamp).unwrap();
        (stamp, parts)
    }

    fn find(&mut self, action: Find) -> moke_vt::engine::FindResult {
        let (stamp, _) = self.confirm();
        self.term.find_text(&stamp, self.query, action).unwrap()
    }

    fn overlay(&mut self, overlay: Overlay) {
        let (stamp, _) = self.confirm();
        self.term.update_overlay(&stamp, overlay).unwrap();
    }

    fn resize(&mut self, cols: u16, rows: u16, col: i32, row: i32) {
        let screen = usize::from(self.alternate);
        let shown = (-self.history..i32::from(self.size.rows)).contains(&row)
            && (0..i32::from(self.size.cols)).contains(&col);
        let anchor = shown.then_some(Point {
            row,
            col: col as u16,
        });
        // An anchor off the screen is cleared, as a view would.
        let _ = self.term.set_resize_anchor(anchor);
        self.anchored[screen] = shown;
        self.size = Size {
            cols,
            rows,
            ..self.size
        };
        self.apply(Mutation::Resize {
            size: self.size,
            anchor: None,
        });
        self.top = self.top.clamp(-self.history, 0);
        if self.top == 0 {
            self.extra = 0;
        }
        let screen = usize::from(self.alternate);
        if std::mem::take(&mut self.anchored[screen]) {
            let _ = self.term.take_resize_anchor();
        }
    }
}

fn hex(text: &str) -> Vec<u8> {
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
        .collect()
}

fn write(dir: &Path, index: usize, parts: &[Vec<u8>]) {
    let mut out = vec![];
    for part in parts {
        out.extend_from_slice(&(part.len() as u32).to_le_bytes());
        out.extend_from_slice(part);
    }
    fs::write(dir.join(format!("{index}.vtf1")), out).unwrap();
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let script = fs::read_to_string(&args[1]).unwrap();
    let dir = Path::new(&args[2]);
    let mut palette: Palette = [[0; 3]; 259];
    let mut open: Option<Open> = None;
    let mut drawn = 0;
    for line in script.lines() {
        let p: Vec<&str> = line.split(' ').collect();
        let n = |i: usize| p[i].parse::<i32>().unwrap();
        if p[0] == "palette" {
            for (i, color) in palette.iter_mut().enumerate() {
                let [_, r, g, b] = p[i + 1].parse::<i32>().unwrap().to_be_bytes();
                *color = [r, g, b];
            }
            continue;
        }
        if p[0] == "frame" {
            let size = Size {
                cols: n(1) as u16,
                rows: n(2) as u16,
                cell_width: 8,
                cell_height: 16,
            };
            open = Some(Open::new(size, &palette));
            continue;
        }
        let o = open.as_mut().unwrap();
        match p[0] {
            "data" => o.apply(Mutation::Feed {
                bytes: hex(p[1]),
                visible: false,
                visibility_epoch: 0,
            }),
            "resize" => o.resize(n(1) as u16, n(2) as u16, n(3), n(4)),
            "reset" => o.apply(Mutation::Reset),
            "find" => {
                // An unchanged query would keep its focus; each find starts afresh.
                o.query += 1;
                o.find(Find::Clear);
                let query = String::from_utf8(hex(p.get(1).copied().unwrap_or(""))).unwrap();
                let mut found = o.find(Find::Start(query));
                while !found.complete {
                    found = o.find(Find::Continue);
                }
                if found.count > 1 {
                    assert_eq!(o.find(Find::Step(true)).focused, Some(0));
                }
            }
            "view" => {
                o.top = n(1).clamp(-o.history, 0);
                o.extra = u32::from(o.top != 0 && n(2) != 0);
            }
            "select" => o.overlay(Overlay::Select(
                Point {
                    row: n(1),
                    col: n(3) as u16,
                },
                Point {
                    row: n(2),
                    col: n(4) as u16,
                },
            )),
            "tap" => {
                let spans = (1..p.len())
                    .step_by(3)
                    .map(|i| Span {
                        row: n(i),
                        start: n(i + 1) as u16,
                        end: n(i + 2) as u16 + 1,
                    })
                    .collect();
                o.overlay(Overlay::Entity { spans, tap: true });
            }
            "draw" => {
                let (_, parts) = o.confirm();
                write(dir, drawn, &parts);
                drawn += 1;
            }
            other => panic!("unknown step {other}"),
        }
    }
    println!("Frames: {drawn}");
}
