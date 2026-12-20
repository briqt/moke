// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![allow(dead_code)]

use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

use moke_text::*;

pub const ALL: SelectionCaps = SelectionCaps {
    can_open: true,
    can_forward: true,
    can_sftp: true,
};

pub fn stamp() -> SelectionStamp {
    SelectionStamp {
        session_id: "test".into(),
        binding: 1,
        alternate: false,
        screen_epoch: 0,
        generation: 1,
        shift: 0,
        version: 1,
    }
}

fn width(c: char) -> u8 {
    if c.is_ascii()
        || ('\u{2500}'..='\u{257f}').contains(&c)
        || matches!(c, '…' | '•' | '·' | '◦' | '▪' | '▸')
    {
        1
    } else {
        2
    }
}

/// A complete physical row padded with blanks to `columns`.
pub fn row(index: usize, line: &str, columns: i32, wraps: bool) -> TextRow {
    let mut layout = Vec::with_capacity(usize::try_from(columns).unwrap_or(0) * 2);
    let mut col = 0;
    for c in line.chars() {
        let w = width(c);
        layout.extend([w, c.len_utf16() as u8]);
        col += i32::from(w);
    }
    let padding = usize::try_from(columns - col).unwrap();
    layout.resize(layout.len() + padding * 2, 1);
    let mut text = String::with_capacity(line.len() + padding);
    text.push_str(line);
    text.extend(std::iter::repeat_n(' ', padding));
    TextRow {
        row: index as i32,
        start_col: 0,
        wraps_next: wraps,
        text,
        layout,
    }
}

/// Reusable screen snapshot for querying many touch positions on one layout without rebuilding
/// the grid on every cell.
pub struct Screen {
    snapshot: TextSnapshot,
    logical_range: Option<(usize, usize)>,
}

impl Screen {
    pub fn new(lines: &[&str], wraps: &[usize], columns: i32) -> Self {
        let grid: Vec<TextRow> = lines
            .iter()
            .enumerate()
            .map(|(i, l)| row(i, l, columns, wraps.contains(&i)))
            .collect();
        let snapshot = TextSnapshot {
            stamp: stamp(),
            columns,
            touch_row: 0,
            touch_col: 0,
            left: TextEdge::Start,
            right: TextEdge::Margin,
            rows: Vec::new(),
            explicit_links: None,
            grid: Some(grid),
            pane_lines: None,
            directories: Vec::new(),
        };
        Self {
            snapshot,
            logical_range: None,
        }
    }

    pub fn at(&mut self, touch: (i32, i32)) -> &TextSnapshot {
        let grid = self.snapshot.grid.as_ref().unwrap();
        let t = touch.0 as usize;
        let mut first = t;
        while first > 0 && grid[first - 1].wraps_next {
            first -= 1;
        }
        let mut last = t;
        while last + 1 < grid.len() && grid[last].wraps_next {
            last += 1;
        }
        if self.logical_range != Some((first, last)) {
            self.snapshot.left = if first == 0 {
                TextEdge::Start
            } else if grid[first - 1].text.ends_with(' ') {
                TextEdge::Separated
            } else {
                TextEdge::Margin
            };
            self.snapshot.right = if grid[last].wraps_next {
                TextEdge::Cut
            } else {
                TextEdge::Margin
            };
            self.snapshot.rows.clear();
            self.snapshot.rows.extend_from_slice(&grid[first..=last]);
            self.logical_range = Some((first, last));
        }
        self.snapshot.touch_row = touch.0;
        self.snapshot.touch_col = touch.1;
        &self.snapshot
    }
}

/// The screen as the terminal engine would report it: the soft-wrapped logical line around the
/// touch plus every row as grid context. `wraps` lists rows that carry a wrap marker.
pub fn screen(lines: &[&str], wraps: &[usize], columns: i32, touch: (i32, i32)) -> TextSnapshot {
    let mut s = Screen::new(lines, wraps, columns);
    s.at(touch);
    s.snapshot
}

/// Evaluates `work` over every element in `items` across bounded worker threads and folds
/// per-worker accumulators into one result. Stops claiming further items once any worker panics
/// and propagates that panic after all workers exit.
pub fn par_fold<T, A, Init, Work, Merge>(
    items: &[T],
    init: Init,
    work: Work,
    mut merge: Merge,
) -> A
where
    T: Sync,
    A: Send,
    Init: Fn() -> A + Sync,
    Work: Fn(&mut A, &T) + Sync,
    Merge: FnMut(&mut A, A),
{
    if items.is_empty() {
        return init();
    }
    let workers = std::thread::available_parallelism()
        .map(NonZeroUsize::get)
        .unwrap_or(1)
        .min(items.len())
        .max(1);
    if workers == 1 {
        let mut acc = init();
        for item in items {
            work(&mut acc, item);
        }
        return acc;
    }
    struct PanicSignal<'a>(&'a AtomicBool);
    impl Drop for PanicSignal<'_> {
        fn drop(&mut self) {
            if std::thread::panicking() {
                self.0.store(true, Ordering::Relaxed);
            }
        }
    }
    let next = AtomicUsize::new(0);
    let failed = AtomicBool::new(false);
    std::thread::scope(|scope| {
        let handles: Vec<_> = (0..workers)
            .map(|_| {
                scope.spawn(|| {
                    let _signal = PanicSignal(&failed);
                    let mut acc = init();
                    loop {
                        if failed.load(Ordering::Relaxed) {
                            break;
                        }
                        let idx = next.fetch_add(1, Ordering::Relaxed);
                        let Some(item) = items.get(idx) else {
                            break;
                        };
                        work(&mut acc, item);
                    }
                    acc
                })
            })
            .collect();
        let mut total = init();
        let mut first_panic = None;
        for handle in handles {
            match handle.join() {
                Ok(part) => merge(&mut total, part),
                Err(payload) => {
                    failed.store(true, Ordering::Relaxed);
                    if first_panic.is_none() {
                        first_panic = Some(payload);
                    }
                }
            }
        }
        if let Some(payload) = first_panic {
            std::panic::resume_unwind(payload);
        }
        total
    })
}

/// Splits `text` into rows of `columns` characters (ASCII only).
pub fn chunks(text: &str, columns: usize) -> Vec<String> {
    text.as_bytes()
        .chunks(columns)
        .map(|c| String::from_utf8(c.to_vec()).unwrap())
        .collect()
}
