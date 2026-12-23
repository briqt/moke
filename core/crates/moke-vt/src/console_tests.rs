// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{
    Size, Terminal,
    engine::{EngineUpdate, Mutation},
};

/// What a console host sent over SSH, one line for each packet, while the
/// keyboard of a phone opened and closed. Window titles are left out.
const RECORDED: &str = include_str!("../tests/fixtures/console.txt");

const fn size(cols: u16, rows: u16) -> Size {
    Size {
        cols,
        rows,
        cell_width: 8,
        cell_height: 16,
    }
}

fn apply(t: &mut Terminal, mutation: Mutation) -> EngineUpdate {
    t.apply_mutation("s".into(), mutation).unwrap()
}
fn feed(t: &mut Terminal, text: &str) {
    let feed = Mutation::Feed {
        bytes: text.into(),
        visible: false,
        visibility_epoch: 0,
    };
    apply(t, feed);
}
fn resize(t: &mut Terminal, size: Size) {
    apply(t, Mutation::Resize { size, anchor: None });
}

/// As a session opens it: the application says that it connects, and then
/// the host is known.
fn connected(size: Size, console: bool) -> Terminal {
    let mut t = Terminal::new(size, 2000).unwrap();
    feed(&mut t, "\r\nConnecting\r\n");
    if console {
        apply(&mut t, Mutation::Console);
    }
    t
}

/// History and screen without what is blank at the end of a row.
fn text(t: &Terminal) -> Vec<String> {
    let first = -(t.history().unwrap() as i32);
    let row = |y| {
        let row = t.text_row(t.screen.0, y).unwrap();
        let text = |c: &crate::Cell| {
            if c.text.is_empty() {
                " ".into()
            } else {
                c.text.clone()
            }
        };
        let line: String = row.cells.iter().map(text).collect();
        line.trim_end().to_owned()
    };
    (first..t.size.rows.into()).map(row).collect()
}

#[test]
fn a_recorded_console_host_keeps_every_row_that_it_printed() {
    let missing = |console| {
        let mut t = None;
        let mut missing = Vec::new();
        for line in RECORDED.lines() {
            let (step, value) = line.split_once(' ').unwrap();
            match step {
                "size" => {
                    let (cols, rows) = value.split_once(' ').unwrap();
                    let size = size(cols.parse().unwrap(), rows.parse().unwrap());
                    match &mut t {
                        Some(t) => resize(t, size),
                        None => t = Some(connected(size, console)),
                    }
                }
                "out" => {
                    let bytes = value.replace("\\e", "\x1b").replace("\\r", "\r");
                    feed(t.as_mut().unwrap(), &bytes.replace("\\n", "\n"));
                }
                _ => {
                    let rows = text(t.as_ref().unwrap());
                    let numbers: Vec<u32> = rows.iter().filter_map(|r| r.parse().ok()).collect();
                    assert!(numbers.is_sorted_by(|a, b| a < b), "{value}: {numbers:?}");
                    missing.push(200 - numbers.len());
                }
            }
        }
        missing
    };
    assert_eq!(missing(true), [0, 0, 0]);
    // On any other host rows come back into view, as they always did. These
    // drawings then cover them.
    assert_eq!(missing(false), [0, 30, 59]);
}

const HIGH: u16 = 14;
const LOW: u16 = 6;

/// A console host and the terminal before it.
struct Host {
    t: Terminal,
    /// All that was printed, and what is drawn below it.
    printed: Vec<String>,
    below: Vec<String>,
    /// The primary screen of the host, down to the cursor.
    rows: Vec<String>,
    /// A program hides the cursor and draws the whole screen itself.
    program: bool,
}

impl Host {
    fn new(lines: impl Iterator<Item = String>, program: bool) -> Self {
        let mut host = Self {
            t: connected(size(20, HIGH), true),
            printed: Vec::new(),
            below: vec![">".into()],
            rows: Vec::new(),
            program,
        };
        feed(&mut host.t, "\x1b[2J\x1b[H");
        if program {
            host.below = vec!["----".into(), "> draft".into()];
            feed(&mut host.t, "\x1b[?25l");
        }
        lines.for_each(|line| {
            feed(&mut host.t, &format!("{line}\r\n"));
            host.printed.push(line);
        });
        feed(&mut host.t, &host.below.join("\r\n"));
        host.rows = host.last(HIGH);
        host
    }
    /// What a screen of this height shows at the end of all output.
    fn last(&self, height: u16) -> Vec<String> {
        let all = [&self.printed[..], &self.below].concat();
        all[all.len().saturating_sub(height.into())..].to_vec()
    }
    fn draw(&mut self, rows: &[String], height: u16) {
        let mut drawn = rows.to_vec();
        drawn.resize(height.into(), String::new());
        let (y, x) = (rows.len(), rows.last().unwrap().len() + 1);
        let frame = format!("\x1b[H{}\x1b[K\x1b[{y};{x}H", drawn.join("\x1b[K\r\n"));
        let shown = ["\x1b[?25l", &frame, "\x1b[?25h"].concat();
        feed(&mut self.t, if self.program { &frame } else { &shown });
    }
    /// The terminal takes these heights one by one, and the host the last. A
    /// drawing for `late`, the height before, may still be on its way. Tells
    /// if the host had to wait from the first height on.
    fn change(&mut self, heights: &[u16], late: Option<u16>) -> bool {
        let step = |rows: &u16| {
            resize(&mut self.t, size(20, *rows));
            self.t.defers()
        };
        let waits: Vec<_> = heights.iter().map(step).collect();
        if let Some(height) = late {
            self.draw(&self.rows.clone(), height);
        }
        let height = *heights.last().unwrap();
        let gone = self.rows.len().saturating_sub(height.into());
        self.rows.drain(..gone);
        self.draw(&self.rows.clone(), height);
        if self.program {
            self.rows = self.last(height);
            self.draw(&self.rows.clone(), height);
        }
        waits[0]
    }
    /// The keyboard opens and closes.
    fn toggle(&mut self, low: u16, late: bool) {
        assert!(self.change(&[13, low + 2, low], late.then_some(HIGH)));
        if self.program {
            // Typing leaves the cursor in the draft, above the last row.
            feed(&mut self.t, &format!("\x1b[{};3H", low - 1));
        }
        assert!(!self.change(&[low + 1, 13, HIGH], None));
    }
    fn print(&mut self, line: &str) {
        let printed = format!("\r\x1b[K{line}\r\n{}", self.below[0]);
        feed(&mut self.t, &printed);
        self.printed.push(line.into());
        self.rows = self.last(self.rows.len() as u16);
    }
    fn full_screen(&mut self, during: impl FnOnce(&mut Terminal)) {
        feed(&mut self.t, "\x1b[?1049h\x1b[2J\x1b[Hfull");
        during(&mut self.t);
        feed(&mut self.t, "\x1b[?1049l");
        self.change(&[self.t.size.rows], None);
    }
    fn check(&self, case: &str) {
        let mut shown = text(&self.t);
        shown.truncate(shown.iter().rposition(|row| !row.is_empty()).unwrap() + 1);
        let all = [&self.printed[..], &self.below].concat();
        let start = shown.iter().position(|row| *row == all[0]).unwrap();
        assert_eq!(shown[start..], all, "{case}");
    }
    /// Everything is there in order, whatever else is.
    fn check_kept(&self) {
        let shown = text(&self.t);
        let mut rest = shown.iter();
        for line in self.printed.iter().chain(&self.below) {
            assert!(rest.any(|row| row == line), "{line:?} missing in {shown:?}");
        }
    }
}

fn lines() -> impl Iterator<Item = String> {
    // Some are blank, as in any output.
    (0..40).map(|n| {
        if n % 5 == 3 {
            String::new()
        } else {
            format!("line {n}")
        }
    })
}

#[test]
fn rows_come_back_only_to_be_drawn_again() {
    for program in [false, true] {
        let mut host = Host::new(lines(), program);
        for low in [LOW, LOW, 10, LOW, 10] {
            host.toggle(low, false);
            // What a program draws by itself may be there twice.
            match program {
                true => host.check_kept(),
                false => host.check(&format!("low {low}")),
            }
        }
    }
    // A late drawing scrolls. That looks like output, and output is kept.
    let mut host = Host::new(lines(), false);
    for low in [LOW, 10, LOW] {
        host.toggle(low, true);
        host.check_kept();
    }
    for count in [3, HIGH - LOW] {
        let mut host = Host::new((0..40).map(|_| "ok".into()), false);
        host.change(&[LOW], None);
        (0..count).for_each(|_| host.print("ok"));
        host.change(&[HIGH], None);
        host.check("alike");
    }
}

#[test]
fn no_more_rows_come_back_than_left() {
    let history = |t: &Terminal| t.history().unwrap();
    // Only blank rows leave the screen below a line of progress.
    let mut host = Host::new(lines(), false);
    feed(&mut host.t, "\x1b[H\x1b[J\x1b[?25lworking");
    let before = history(&host.t);
    for rows in [LOW, HIGH, LOW, HIGH] {
        resize(&mut host.t, size(20, rows));
        assert_eq!(history(&host.t), before);
        feed(&mut host.t, "\x1b[H\x1b[Kstill working\x1b[J");
    }
    // A program that hides the cursor need not draw what left the screen.
    let mut host = Host::new(lines(), false);
    feed(&mut host.t, "\x1b[?25l");
    for low in [LOW, 10, LOW] {
        host.toggle(low, false);
        feed(&mut host.t, "\x1b[?25l\r>");
        host.check_kept();
    }
    // They come back once, also when the screen becomes higher than it was.
    let mut host = Host::new(lines(), true);
    let before = history(&host.t);
    for rows in [LOW, 10, HIGH, HIGH + 4] {
        resize(&mut host.t, size(20, rows));
    }
    assert_eq!(history(&host.t), before);
    // The host dropped them before a program showed the alternate screen.
    let mut host = Host::new(lines(), true);
    host.change(&[LOW], None);
    let before = history(&host.t);
    feed(&mut host.t, "\x1b[?1049h");
    resize(&mut host.t, size(20, HIGH));
    feed(&mut host.t, "\x1b[?1049l");
    assert_eq!(history(&host.t), before);
    // It drops them as well once the program ends on a low screen.
    let mut host = Host::new(lines(), false);
    feed(&mut host.t, "\x1b[?1049h");
    resize(&mut host.t, size(20, LOW));
    feed(&mut host.t, "\x1b[?1049l");
    let before = history(&host.t);
    resize(&mut host.t, size(20, HIGH));
    assert_eq!(history(&host.t), before);
    // Lines wrap elsewhere at another width, so these are other rows.
    let mut host = Host::new(lines(), true);
    resize(&mut host.t, size(20, LOW));
    resize(&mut host.t, size(30, LOW));
    let before = history(&host.t);
    resize(&mut host.t, size(30, HIGH));
    assert_eq!(history(&host.t), before);
}

#[test]
fn the_cursor_keeps_its_place_and_what_it_was_about_to_do() {
    // The next character wraps, in the last row and in one above it.
    for line in ["ABCD", "AB\u{754c}"] {
        for row in [HIGH, HIGH - 2] {
            let mut t = connected(size(4, HIGH), true);
            (0..20).for_each(|n| feed(&mut t, &format!("{n}\r\n")));
            feed(
                &mut t,
                &format!("\x1b[{HIGH}Hlast\x1b[{row};1H\x1b[K{line}"),
            );
            let place = |t: &mut Terminal| {
                let frame = t.read_rows(t.version(), 0, 0).unwrap();
                assert!(frame.pending_wrap, "{line} {row}");
                (frame.cursor, frame.history)
            };
            let before = (place(&mut t), text(&t));
            resize(&mut t, size(4, LOW));
            resize(&mut t, size(4, HIGH));
            let mut after = (place(&mut t), text(&t));
            if row < HIGH {
                // The rows stay in history, with as many blank ones below.
                let blank = after.1.split_off(before.1.len());
                assert!(blank.iter().all(String::is_empty), "{blank:?}");
                assert_eq!(after.1, before.1);
            } else {
                assert_eq!(after, before);
            }
            feed(&mut t, "E");
            let rows = text(&t);
            let at = rows.iter().position(|r| r.replace(' ', "") == line);
            assert!(rows[at.unwrap() + 1].starts_with('E'), "{rows:?}");
        }
    }
    // A command cut in two is not disturbed.
    let mut host = Host::new(lines(), true);
    feed(&mut host.t, "\x1b[9;4H\x1b[3");
    resize(&mut host.t, size(20, LOW));
    resize(&mut host.t, size(20, HIGH));
    feed(&mut host.t, "1m");
    let rows = text(&host.t);
    assert!(!rows.iter().any(|row| row.contains("1m")), "{rows:?}");
}

/// Nobody draws again what a higher screen shows once the host has gone.
#[test]
fn an_ended_session_shows_history_on_a_higher_screen() {
    let mut host = Host::new(lines(), false);
    host.toggle(LOW, false);
    host.change(&[LOW], None);
    apply(&mut host.t, Mutation::Eof);
    let before = host.t.history().unwrap();
    resize(&mut host.t, size(20, HIGH));
    let rows = usize::from(HIGH - LOW);
    assert_eq!(host.t.history().unwrap(), before - rows);
    resize(&mut host.t, size(20, LOW));
    assert!(!host.t.defers());
}

#[test]
fn a_height_the_host_never_heard_of_leaves_no_trace() {
    let state = |t: &mut Terminal| {
        let frame = t.read_rows(t.version(), 0, 0).unwrap();
        (text(t), frame.cursor, frame.history)
    };
    // The cursor may be above the last row, or even leave with the others.
    for (low, cursor) in [
        ([10, LOW], ""),
        ([LOW, 9], ""),
        ([10, LOW], "\x1b[A"),
        ([10, LOW], "\x1b[3;2H"),
        ([LOW, 9], "\x1b[3;2H"),
    ] {
        let mut host = Host::new(lines(), false);
        feed(&mut host.t, cursor);
        let before = state(&mut host.t);
        for rows in [low[0], low[1], 11, HIGH] {
            resize(&mut host.t, size(20, rows));
            // Until it leaves, the cursor stays in its line on the way too.
            let (_, cursor, history) = state(&mut host.t);
            let left = history as i32 - before.2 as i32;
            if before.1.row >= left {
                assert_eq!(cursor.row, before.1.row - left, "{low:?} {rows}");
            }
        }
        assert_eq!(state(&mut host.t), before, "{low:?} {cursor:?}");
    }
    // The same holds once the oldest rows of a full history are dropped.
    let mut host = Host::new((0..5000).map(|n| format!("line {n}")), false);
    let kept = |t: &Terminal| {
        let rows = text(t);
        rows[rows.len() - 1900..].to_vec()
    };
    let before = kept(&host.t);
    for rows in [LOW, HIGH, 9, LOW, 10, HIGH] {
        resize(&mut host.t, size(20, rows));
    }
    assert_eq!(kept(&host.t), before);
    // Once it heard or drew, it no longer has those rows.
    for heard in [true, false] {
        let mut host = Host::new(lines(), false);
        resize(&mut host.t, size(20, LOW));
        match heard {
            true => host.t.heard(),
            false => feed(&mut host.t, "\x07"),
        }
        let before = host.t.history();
        resize(&mut host.t, size(20, HIGH));
        assert_eq!(host.t.history(), before);
    }
}

#[test]
fn a_full_screen_program_gives_back_what_its_host_kept() {
    // The primary screen is full, and then blank below the cursor.
    for before in 0..2 {
        let mut host = Host::new(lines(), false);
        (0..before).for_each(|_| host.toggle(LOW, false));
        host.full_screen(|t| {
            for rows in [10, LOW, 10, HIGH, LOW, HIGH] {
                feed(t, "\x1b[2;5H");
                let higher = rows > t.size.rows;
                resize(t, size(20, rows));
                let cursor = t.read_rows(t.version(), 0, 0).unwrap().cursor;
                assert!(!higher || (cursor.row, cursor.col) == (1, 4), "{cursor:?}");
            }
        });
        host.check(&format!("{before} before"));
        // Left while the screen is low, the host drops the same rows.
        host.full_screen(|t| resize(t, size(20, LOW)));
        host.change(&[HIGH], None);
        host.check(&format!("{before} before, left low"));
    }
}
