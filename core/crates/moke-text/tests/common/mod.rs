// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![allow(dead_code)]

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
    let mut layout = Vec::new();
    let mut col = 0;
    for c in line.chars() {
        let w = width(c);
        layout.extend([w, c.len_utf16() as u8]);
        col += i32::from(w);
    }
    let padding = usize::try_from(columns - col).unwrap();
    layout.extend([1, 1].repeat(padding));
    TextRow {
        row: index as i32,
        start_col: 0,
        wraps_next: wraps,
        text: format!("{line}{}", " ".repeat(padding)),
        layout,
    }
}

/// The screen as the terminal engine would report it: the soft-wrapped logical line around the
/// touch plus every row as grid context. `wraps` lists rows that carry a wrap marker.
pub fn screen(lines: &[&str], wraps: &[usize], columns: i32, touch: (i32, i32)) -> TextSnapshot {
    let grid: Vec<TextRow> = lines
        .iter()
        .enumerate()
        .map(|(i, l)| row(i, l, columns, wraps.contains(&i)))
        .collect();
    let t = touch.0 as usize;
    let mut first = t;
    while first > 0 && grid[first - 1].wraps_next {
        first -= 1;
    }
    let mut last = t;
    while last + 1 < grid.len() && grid[last].wraps_next {
        last += 1;
    }
    let left = if first == 0 {
        TextEdge::Start
    } else if grid[first - 1].text.ends_with(' ') {
        TextEdge::Separated
    } else {
        TextEdge::Margin
    };
    let right = if grid[last].wraps_next {
        TextEdge::Cut
    } else {
        TextEdge::Margin
    };
    TextSnapshot {
        stamp: stamp(),
        columns,
        touch_row: touch.0,
        touch_col: touch.1,
        left,
        right,
        rows: grid[first..=last].to_vec(),
        explicit_links: None,
        grid: Some(grid),
        pane_lines: None,
        directories: Vec::new(),
    }
}

/// Splits `text` into rows of `columns` characters (ASCII only).
pub fn chunks(text: &str, columns: usize) -> Vec<String> {
    text.as_bytes()
        .chunks(columns)
        .map(|c| String::from_utf8(c.to_vec()).unwrap())
        .collect()
}
