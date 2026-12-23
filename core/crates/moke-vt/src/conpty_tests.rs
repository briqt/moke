// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Replays what a Windows host sent over SSH while the keyboard of a phone
//! opened and closed. Window titles are left out of the recording.

use crate::{Size, Terminal};

const RECORDED: &str = include_str!("../tests/fixtures/conpty.txt");

fn size(cols: u16, rows: u16) -> Size {
    Size {
        cols,
        rows,
        cell_width: 8,
        cell_height: 16,
    }
}

/// History and screen, without the blank end of rows.
fn text(t: &mut Terminal) -> Vec<String> {
    let first = -(t.history().unwrap() as i32);
    let rows = i32::from(t.size.rows);
    (first..rows)
        .map(|y| {
            let frame = t.read_rows(t.version(), y, 1).unwrap();
            let cells = frame.rows[0].cells.iter().map(|c| c.text.as_str());
            cells.collect::<String>().trim_end().to_owned()
        })
        .collect()
}

/// The printed numbers in order, at each mark of a recording.
fn replay(recording: &str) -> Vec<(&str, Vec<u32>)> {
    let mut t = None;
    let mut seen = Vec::new();
    for line in recording.lines() {
        let (step, value) = line.split_once(' ').unwrap();
        if step == "size" {
            let (cols, rows) = value.split_once(' ').unwrap();
            let size = size(cols.parse().unwrap(), rows.parse().unwrap());
            match &mut t {
                None => t = Some(Terminal::new(size, 2000).unwrap()),
                Some(t) => drop(t.resize(size, None).unwrap()),
            }
            continue;
        }
        let t = t.as_mut().unwrap();
        if step == "mark" {
            let rows = text(t);
            let numbers = rows.iter().filter_map(|row| row.parse().ok());
            seen.push((value, numbers.filter(|n| *n > 1000).collect()));
            continue;
        }
        let bytes = value.replace("\\e", "\x1b").replace("\\r", "\r");
        t.feed(bytes.replace("\\n", "\n").as_bytes()).unwrap();
    }
    seen
}

fn missing(rows: &[u32]) -> usize {
    (1001..=1200).filter(|n| !rows.contains(n)).count()
}

#[test]
fn a_windows_host_keeps_history_when_the_screen_changes_height() {
    let seen = replay(RECORDED);
    for (mark, rows) in &seen {
        eprintln!("{mark}: {} rows, {} missing", rows.len(), missing(rows));
    }
    for (mark, rows) in &seen[..3] {
        assert!(rows.iter().copied().eq(1001..=1200), "{mark}: {rows:?}");
    }
    assert_eq!(missing(&seen[3].1), 0);
    // One row was on its way for the old height.
    assert!(missing(&seen[4].1) <= 1);

    // Without the opening request this is any other host: rows come back
    // into view, and the same drawing then replaces them.
    let other = replay(&RECORDED.replacen("\\e[?9001h", "", 1).leak()[..]);
    assert_eq!(missing(&other[1].1), 30);
}

/// What the screen's first row shows after the keyboard opens and closes.
fn top_after_toggle(opening: &str) -> String {
    let mut t = Terminal::new(size(20, 8), 100).unwrap();
    t.feed(opening.as_bytes()).unwrap();
    for n in 1..=20 {
        t.feed(format!("\r\n{n}").as_bytes()).unwrap();
    }
    t.resize(size(20, 4), None).unwrap();
    t.resize(size(20, 8), None).unwrap();
    let top = t.history().unwrap();
    text(&mut t)[top].clone()
}

#[test]
fn only_the_opening_request_of_a_session_tells_a_windows_host() {
    // Recorded, and as a later version of the same console sends it.
    assert_eq!(top_after_toggle("\x1b[?9001h\x1b[?1004h"), "17");
    let later = "\x1b[1t\x1b[c\x1b[2J\x1b[H\x1b[?1004h\x1b[?9001h";
    assert_eq!(top_after_toggle(later), "17");
    // Programs may ask for the same input at any other time.
    assert_eq!(top_after_toggle(""), "13");
    assert_eq!(top_after_toggle("$ \x1b[?9001h"), "13");
    let program = "\x1b[?1049h\x1b[?9001h\x1b[?9001l\x1b[?1049l";
    assert_eq!(top_after_toggle(program), "13");
}
