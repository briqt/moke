// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{
    Point, Size, Terminal,
    engine::{EngineUpdate, Mutation},
};
use std::time::Duration;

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
    write(t, text);
    // Nothing else is printed for a while.
    t.at(t.height.now + super::PRINTS);
}
fn write(t: &mut Terminal, text: &str) {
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
            true => host.t.told(false),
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

/// A program on the primary screen of any other host. For each height it goes
/// to the top and draws what fits of all its rows, the end of the last line
/// included. The cursor stays in its input, with a status below.
struct Program {
    t: Terminal,
    rows: Vec<String>,
}

impl Program {
    fn new(t: Terminal, rows: impl Iterator<Item = String>) -> Self {
        let rows = rows.collect();
        let mut program = Self { t, rows };
        program.start();
        program
    }
    fn all(&self) -> Vec<String> {
        let input = ["> draft".to_owned(), "status".to_owned()];
        [&self.rows[..], &input].concat()
    }
    /// The first drawing follows what was there.
    fn start(&mut self) {
        let all = self.all().join("\r\n");
        feed(&mut self.t, &format!("\r{all}\r\n\x1b[2A\x1b[7C"));
    }
    fn draw(&mut self) {
        let height = usize::from(self.t.size.rows);
        let all = self.all();
        let shown = &all[all.len().saturating_sub(height - 1)..];
        let clear = vec!["\x1b[2K"; height].join("\x1b[1B");
        let frame = shown.join("\r\n");
        feed(
            &mut self.t,
            &format!("\x1b[H{clear}\x1b[H{frame}\r\n\x1b[2A\x1b[7C"),
        );
    }
    /// More output, without knowing of another height.
    fn print(&mut self, row: &str) {
        self.rows.push(row.into());
        feed(
            &mut self.t,
            &format!("\r\x1b[J{row}\r\n> draft\r\nstatus\r\n\x1b[2A\x1b[7C"),
        );
    }
    fn heights(&mut self, heights: &[u16]) {
        for rows in heights {
            resize(&mut self.t, size(20, *rows));
            assert!(self.t.defers(), "{rows} of {heights:?}");
        }
    }
    /// How often each row that has a number is there.
    fn counts(&self, from: usize, to: usize) -> Vec<usize> {
        let shown = text(&self.t);
        let count = |n| {
            shown
                .iter()
                .filter(|row| **row == format!("row {n}"))
                .count()
        };
        (from..to).map(count).collect()
    }
}

fn numbered(rows: std::ops::Range<usize>) -> impl Iterator<Item = String> {
    rows.map(|n| format!("row {n}"))
}

#[test]
fn a_program_that_draws_the_whole_screen_shows_each_row_once() {
    let mut p = Program::new(connected(size(20, HIGH), false), numbered(0..60));
    p.draw();
    for low in [LOW, 9, LOW] {
        for heights in [&[13, 10, low][..], &[low + 1, 11, HIGH][..]] {
            p.heights(heights);
            // Nothing is lost before it hears of the height, nor after.
            assert_eq!(p.counts(0, 60), [1; 60], "{heights:?}");
            p.draw();
            assert_eq!(p.counts(0, 60), [1; 60], "{heights:?} drawn");
        }
    }
    // The keyboard turns back after it has drawn a height on the way.
    p.heights(&[13]);
    p.draw();
    p.heights(&[LOW, HIGH]);
    p.draw();
    assert_eq!(p.counts(0, 60), [1; 60]);
    // It goes on while it has not heard of the last height yet.
    for (n, heights) in [[9, LOW], [10, HIGH], [LOW, 9], [12, HIGH]]
        .iter()
        .enumerate()
    {
        p.heights(heights);
        (0..3).for_each(|k| p.print(&format!("row {}", 60 + n * 3 + k)));
        p.draw();
        assert_eq!(p.counts(0, 63 + n * 3), vec![1; 63 + n * 3], "{heights:?}");
    }
}

#[test]
fn a_program_gets_no_rows_that_it_did_not_draw() {
    // The screen was low before it started, so it does not know the rows that
    // had left by then. Some of its own are there twice, at most.
    for own in [2, 30] {
        let mut t = connected(size(20, HIGH), false);
        numbered(100..140).for_each(|row| feed(&mut t, &format!("{row}\r\n")));
        resize(&mut t, size(20, LOW));
        let mut p = Program::new(t, numbered(0..own));
        p.draw();
        let others = p.counts(100, 140);
        assert!(others[..30].iter().all(|count| *count == 1));
        for rows in [HIGH, LOW, HIGH, LOW, HIGH] {
            resize(&mut p.t, size(20, rows));
            p.draw();
            assert_eq!(p.counts(100, 140), others, "{own} {rows}");
            let twice = p
                .counts(0, own)
                .iter()
                .any(|count| !(1..=2).contains(count));
            assert!(!twice, "{own} {rows}");
        }
    }
}

#[test]
fn a_part_that_a_program_draws_by_its_row_stays_there() {
    // One that draws the whole screen was there before.
    let mut p = Program::new(connected(size(20, HIGH), false), numbered(100..140));
    for rows in [LOW, HIGH] {
        p.heights(&[rows]);
        p.draw();
    }
    // This one scrolls the rows above its status.
    let mut t = p.t;
    feed(&mut t, "\r\x1b[J");
    numbered(0..40).for_each(|row| feed(&mut t, &format!("{row}\r\n")));
    let status = |t: &mut Terminal, height: u16| {
        feed(t, &format!("\x1b7\x1b[{height};1Hstatus\x1b8"));
    };
    feed(&mut t, "\x1b[A");
    status(&mut t, HIGH);
    resize(&mut t, size(20, LOW));
    status(&mut t, LOW);
    resize(&mut t, size(20, HIGH));
    assert!(!t.defers());
    // It has not heard yet.
    status(&mut t, LOW);
    let p = Program { t, rows: vec![] };
    assert_eq!(p.counts(0, 40), [1; 40]);
}

/// Whatever is on the screen, a height that comes back brings all of it back.
#[test]
fn heights_that_come_back_change_nothing() {
    let state = |t: &mut Terminal| {
        let frame = t.read_rows(t.version(), 0, 0).unwrap();
        (text(t), frame.cursor, frame.history, frame.pending_wrap)
    };
    let lines = |n: usize| -> String { numbered(0..n).map(|row| row + "\r\n").collect() };
    for (case, shown) in [
        ("shell", lines(40) + "$ "),
        ("few rows after a clear", lines(40) + "\x1b[H\x1b[2J$ "),
        ("few rows", lines(3) + "$ "),
        ("menu", lines(40) + "$ \r\none\r\ntwo\x1b[2A"),
        (
            "menu after a clear",
            lines(40) + "\x1b[H\x1b[2J$ \r\none\x1b[A",
        ),
        (
            "status in the last row",
            lines(40) + "\x1b[14;1Hstatus\x1b[13;3H",
        ),
        (
            "a blank row at the end",
            lines(40) + "> \r\nstatus\r\n\x1b[2A",
        ),
        ("two of them", lines(40) + "> \r\nstatus\r\n\r\n\x1b[3A"),
        ("cursor at the top", lines(40) + "$ \x1b[H"),
        ("full history", lines(4000) + "> \r\nstatus\r\n\x1b[2A"),
    ] {
        for heights in [&[LOW][..], &[13, 9, LOW, 8], &[LOW, 12, LOW], &[9]] {
            let mut t = connected(size(20, HIGH), false);
            feed(&mut t, &shown);
            let before = state(&mut t);
            for rows in heights.iter().chain(&[HIGH]) {
                resize(&mut t, size(20, *rows));
                let kept = |rows: &[String]| {
                    let end = rows.iter().rposition(|row| !row.is_empty()).unwrap() + 1;
                    rows[end.saturating_sub(1900)..end].to_vec()
                };
                assert_eq!(kept(&text(&t)), kept(&before.0), "{case} {rows}");
            }
            let after = state(&mut t);
            // Rows only come back to a shell, whose cursor is in the last one,
            // and to what draws the whole screen. Others go on further up.
            let row = |state: &(_, Point, usize, _)| state.2 as i32 + state.1.row;
            if case == "shell" {
                assert_eq!(after, before, "{case} {heights:?}");
            } else if !["full history", "cursor at the top"].contains(&case) {
                assert_eq!(row(&after), row(&before), "{case} {heights:?}");
            }
        }
    }
}

#[test]
fn a_program_may_clear_or_fill_history_before_its_rows_come_back() {
    let start = || {
        let mut p = Program::new(connected(size(20, HIGH), false), numbered(0..60));
        p.draw();
        p.heights(&[LOW]);
        p.draw();
        p
    };
    // Nothing is left to come back. The screen stays as it is.
    let mut p = start();
    feed(&mut p.t, "\x1b[3J");
    let before = text(&p.t);
    resize(&mut p.t, size(20, HIGH));
    let after = text(&p.t);
    assert_eq!(after[..before.len()], before);
    assert!(after[before.len()..].iter().all(String::is_empty));
    let cursor = p.t.read_rows(p.t.version(), 0, 0).unwrap().cursor;
    assert_eq!((cursor.row, cursor.col), (i32::from(LOW) - 3, 7));
    p.draw();
    assert_eq!(p.counts(49, 60), [1; 11]);
    // It may do so in an update of its own.
    let mut p = start();
    let rows: String = numbered(0..60).map(|row| row + "\r\n").collect();
    p.t.told(false);
    let drawn = format!("\x1b[H\x1b[2J\x1b[3J{rows}> draft\r\nstatus\r\n\x1b[2A");
    feed(&mut p.t, &format!("\x1b[?2026h{drawn}\x1b[?2026l"));
    let history = p.t.history().unwrap();
    resize(&mut p.t, size(20, HIGH));
    assert_eq!(history - p.t.history().unwrap(), usize::from(HIGH - LOW));
    // Others have taken their place, also once the oldest are dropped.
    for more in [5, 300, 4000_usize] {
        let mut p = start();
        (60..60 + more).for_each(|n| p.print(&format!("row {n}")));
        p.heights(&[10, HIGH]);
        p.draw();
        let first = (60 + more).saturating_sub(1900);
        assert!(
            p.counts(first, 60 + more).iter().all(|count| *count == 1),
            "{more}"
        );
    }
}

#[test]
fn rows_come_back_after_another_width_too() {
    // The phone is turned.
    let (mut t, whole) = printed();
    resize(&mut t, size(30, LOW));
    t.told(false);
    feed(&mut t, &whole(LOW));
    let history = t.history().unwrap();
    resize(&mut t, size(20, HIGH));
    assert_eq!(t.history().unwrap(), history - usize::from(HIGH - LOW));
    // Or its keyboard opens after that.
    let mut p = Program::new(connected(size(20, HIGH), false), numbered(0..60));
    p.draw();
    p.heights(&[LOW]);
    p.draw();
    p.t.told(false);
    resize(&mut p.t, size(30, LOW));
    // It may print all of its history again for each width.
    assert!(p.t.defers());
    p.draw();
    resize(&mut p.t, size(30, HIGH));
    p.draw();
    assert_eq!(p.counts(0, 60), [1; 60]);
}

/// Rows that a shell printed, 100 and up.
fn of_shell(t: &Terminal) -> Vec<String> {
    let mut rows = text(t);
    rows.retain(|row| row.starts_with("row 1") && row.len() == 7);
    rows
}

#[test]
fn a_program_gets_no_rows_of_a_shell() {
    // It has less than fits on the screen, below what a shell printed, and
    // clears all of the screen before it draws. All of that may come in one
    // packet, also with the end of another program and a clear.
    let shell: String = numbered(100..140).map(|row| row + "\r\n").collect();
    let rows: String = numbered(0..8).map(|row| format!("\r\n{row}")).collect();
    let begins = format!("{rows}\r\n> \r\nstatus\r\n\x1b[2A");
    let draw = |own: usize| {
        let own: String = numbered(0..own).map(|row| row + "\r\n").collect();
        format!("\x1b[H\x1b[J{own}> \r\nstatus\r\n\x1b[2A")
    };
    let ends = "\x1b[2B\r$ ";
    let clears = format!("{ends}\x1b[H\x1b[2J\x1b[3J");
    let resets = format!("{ends}\x1bc");
    let one = |before: &str| vec![format!("{before}{shell}row 100{begins}")];
    for (packets, before) in [
        (vec![shell.clone(), "row 100".into(), begins.clone()], false),
        (one(""), false),
        (one(&clears), true),
        (one(&resets), true),
    ] {
        for own in [1, 5, 9, 12] {
            let mut t = connected(size(20, HIGH), false);
            if before {
                t = printed().0;
                feed(&mut t, &draw(9));
            }
            packets.iter().for_each(|packet| feed(&mut t, packet));
            for _ in 0..3 {
                resize(&mut t, size(20, LOW));
                t.told(false);
                feed(&mut t, &draw(own));
                let kept = of_shell(&t);
                resize(&mut t, size(20, HIGH));
                t.told(false);
                feed(&mut t, &draw(own));
                assert_eq!(of_shell(&t), kept, "{own} of {packets:?}");
            }
        }
    }
}

/// A program with 60 rows of its own, and what it draws for a height.
fn printed() -> (Terminal, impl Fn(u16) -> String) {
    let mut t = connected(size(20, HIGH), false);
    let ui = "> \r\nstatus\r\n\x1b[2A";
    feed(&mut t, &format!("\r\n{ui}"));
    numbered(0..60).for_each(|row| feed(&mut t, &format!("\r\x1b[J{row}\r\n{ui}")));
    let whole = move |height: u16| {
        let rows = numbered(63 - usize::from(height)..60).map(|row| row + "\r\n");
        format!("\x1b[H\x1b[J{}{ui}", rows.collect::<String>())
    };
    (t, whole)
}

#[test]
fn a_late_drawing_covers_no_rows_that_came_back() {
    // The keyboard is gone again before what it draws for the lower screen is
    // here. Before that comes nothing, what it drew for the size before, or
    // the start of another screen.
    let other = "\x1b[?1049h\x1b[H\x1b[?1049l";
    for (soon, before) in [(false, ""), (true, "\x1b7\x1b[H\x1b8"), (false, other)] {
        let (mut t, whole) = printed();
        t.told(false);
        let history = t.history().unwrap();
        resize(&mut t, size(20, LOW));
        t.told(soon);
        feed(&mut t, before);
        resize(&mut t, size(20, HIGH));
        assert_eq!(t.history().unwrap(), history + 8, "after {before:?}");
        feed(&mut t, &whole(LOW));
        let rows = text(&t);
        for n in 0..60 {
            assert!(rows.contains(&format!("row {n}")), "{n} after {before:?}");
        }
    }
}

#[test]
fn a_drawing_counts_once_all_of_it_is_there() {
    let (_, whole) = printed();
    let low = whole(LOW);
    let synced = format!("\x1b[?2026h{low}\x1b[?2026l");
    // What it drew before is still there after the first bytes. The keyboard
    // may go in between, and turn back before the peer hears of that.
    for drawn in [&low, &synced] {
        for cut in 1..drawn.len() {
            let (mut t, _) = printed();
            t.told(false);
            feed(&mut t, &whole(HIGH));
            let history = t.history().unwrap();
            resize(&mut t, size(20, LOW));
            t.told(false);
            feed(&mut t, &drawn[..cut]);
            resize(&mut t, size(20, HIGH));
            // All but the end of the line, or where the cursor goes at last.
            if t.history().unwrap() == history {
                let rest = &drawn[cut..];
                assert!(
                    !rest.contains("row") && !rest.contains("status"),
                    "{rest:?}"
                );
            }
            feed(&mut t, &drawn[cut..]);
            let rows = text(&t);
            for n in 0..60 {
                assert!(rows.contains(&format!("row {n}")), "{n} after {cut}");
            }
        }
    }
    // So it is when nobody asked for a drawing, once it is at the top. This
    // one goes there again after it has cleared all rows.
    let synced = synced.replacen(
        "\x1b[H",
        &format!("\x1b[H{}\x1b[H", "\x1b[2K\x1b[1B".repeat(6)),
        1,
    );
    for cut in synced.find("\x1b[H").unwrap() + 3..synced.len() {
        let (mut t, _) = printed();
        resize(&mut t, size(20, LOW));
        t.told(false);
        feed(&mut t, &synced);
        feed(&mut t, &synced[..cut]);
        resize(&mut t, size(20, HIGH));
        feed(&mut t, &synced[cut..]);
        let rows = text(&t);
        for n in 0..60 {
            assert!(rows.contains(&format!("row {n}")), "{n} after {cut}");
        }
    }
    // One that ends after a later height was reported is not for that.
    let (mut t, _) = printed();
    resize(&mut t, size(20, LOW));
    t.told(false);
    write(&mut t, &low[..9]);
    t.told(false);
    feed(&mut t, &low[9..]);
    let history = t.history().unwrap();
    resize(&mut t, size(20, HIGH));
    assert_eq!(t.history().unwrap(), history);
    // Lines of the other screen do not count.
    let (mut t, _) = printed();
    resize(&mut t, size(20, LOW));
    t.told(false);
    let other = "\r\n".repeat(HIGH.into());
    feed(&mut t, "\x1b[H");
    feed(&mut t, &format!("\x1b[?1049h{other}\x1b[?1049l"));
    let history = t.history().unwrap();
    resize(&mut t, size(20, HIGH));
    assert_eq!(t.history().unwrap(), history);
    // An update may go to the top twice, and stands for one height even so.
    let (mut t, _) = printed();
    t.told(false);
    feed(&mut t, &whole(HIGH));
    let history = t.history().unwrap();
    resize(&mut t, size(20, LOW));
    t.told(false);
    t.told(true);
    feed(&mut t, &format!("\x1b[?2026h\x1b[H\x1b[J{low}"));
    feed(&mut t, &format!("{low}\x1b[?2026l"));
    resize(&mut t, size(20, HIGH));
    assert_eq!(t.history().unwrap(), history + 8);
}

#[test]
fn a_screen_that_is_blank_while_a_program_draws_is_no_shell() {
    // The keyboard goes while a drawing for the lower screen comes in parts.
    let shell: String = numbered(100..140).map(|row| row + "\r\n").collect();
    let blank = "\x1b[2K\x1b[1B".repeat(LOW.into());
    for own in 1..12 {
        let rows: String = numbered(0..own).map(|row| row + "\r\n").collect();
        let rows = format!("{rows}> \r\nhelp\r\n\x1b[2A");
        let drawn = format!("\x1b[H{blank}\x1b[H{rows}");
        // What it covers while nothing moves is not there later either.
        let mut t = connected(size(20, LOW), false);
        [&shell, &rows, &drawn]
            .iter()
            .for_each(|part| feed(&mut t, part));
        let kept = of_shell(&t);
        for first in 0..drawn.len() {
            let mut t = connected(size(20, LOW), false);
            let parts = [&shell, &rows, &drawn[..first]];
            parts.iter().for_each(|part| write(&mut t, part));
            let mut parts = drawn.as_bytes()[first..].chunks(drawn.len() / 8 + 1);
            for height in LOW + 1..=HIGH {
                resize(&mut t, size(20, height));
                if let Some(part) = parts.next() {
                    write(&mut t, std::str::from_utf8(part).unwrap());
                }
            }
            t.told(false);
            feed(&mut t, &format!("\x1b[H\x1b[J{rows}"));
            assert_eq!(of_shell(&t), kept, "{own} rows cut at {first}");
        }
        // Nor is it if the rest takes a while.
        for pause in [199, 250] {
            let mut t = connected(size(20, LOW), false);
            let (first, rest) = drawn.split_at(3 + blank.len());
            for part in [&shell, &rows, first] {
                write(&mut t, part);
            }
            t.at(t.height.now + Duration::from_millis(pause));
            resize(&mut t, size(20, HIGH));
            write(&mut t, rest);
            t.told(false);
            feed(&mut t, &format!("\x1b[H\x1b[J{rows}"));
            assert_eq!(of_shell(&t), kept, "{own} rows after {pause} ms");
        }
    }
}

#[test]
fn a_program_that_is_gone_leaves_nothing_to_the_next() {
    // It ends in the row where its cursor was before the screen got lower, and
    // sets no mode.
    let shell: Vec<_> = numbered(100..140).map(|row| row + "\r\n").collect();
    let next = "> \r\nstatus\r\n\x1b[2A";
    for (height, ends, shell) in [
        (12, "\x1b[2B\r$ ", &shell[..]),
        (12, "\x1b[H\x1b[J$ ", &shell),
        (13, "\x1b[B\r\x1b[J$ ", &[]),
    ] {
        let (mut t, _) = printed();
        resize(&mut t, size(20, height));
        write(&mut t, ends);
        shell.iter().for_each(|row| write(&mut t, row));
        t.at(t.height.now + super::PRINTS);
        feed(&mut t, &format!("\r\nmine\r\n{next}"));
        let rows = |t: &Terminal| {
            let mut rows = text(t);
            rows.retain(|row| row.starts_with("row"));
            rows
        };
        resize(&mut t, size(20, LOW));
        t.told(false);
        feed(&mut t, &format!("\x1b[H\x1b[Jmine\r\n{next}"));
        let kept = rows(&t);
        resize(&mut t, size(20, HIGH));
        t.told(false);
        feed(&mut t, &format!("\x1b[H\x1b[Jmine\r\n{next}"));
        assert_eq!(rows(&t), kept, "{ends:?}");
    }
    // Nothing of it holds the blank rows of a screen that a shell has cleared.
    let mut t = connected(size(20, HIGH), false);
    numbered(100..140).for_each(|row| feed(&mut t, &format!("{row}\r\n")));
    feed(&mut t, next);
    feed(&mut t, "\x1b[H\x1b[2J\x1b[3J$ ");
    resize(&mut t, size(20, LOW));
    assert_eq!((t.history().unwrap(), text(&t)[0].as_str()), (0, "$"));
}

#[test]
fn a_program_that_drew_for_the_last_size_gets_its_rows_back() {
    let (mut t, whole) = printed();
    let history = t.history().unwrap();
    // It drew once for two sizes. After a while that is over.
    t.told(false);
    t.told(true);
    feed(&mut t, &whole(HIGH));
    resize(&mut t, size(20, LOW));
    t.told(false);
    // Its cursor is at the end while it draws, and it says that it does.
    let drawn = whole(LOW);
    let (start, end) = drawn.split_at(drawn.find("status").unwrap());
    feed(&mut t, &format!("\x1b[?2026h{start}"));
    feed(&mut t, &format!("{end}\x1b[?2026l"));
    resize(&mut t, size(20, HIGH));
    assert_eq!(t.history().unwrap(), history);
}

#[test]
fn a_program_gets_no_rows_back_while_it_prints() {
    let (mut t, whole) = printed();
    resize(&mut t, size(20, LOW));
    t.told(false);
    feed(&mut t, &whole(LOW));
    let history = t.history().unwrap();
    // It has more by the time that it hears of the height.
    write(&mut t, "\r\x1b[Jrow 60\r\n> \r\nstatus\r\n\x1b[2A");
    resize(&mut t, size(20, HIGH));
    assert!(t.defers());
    assert_eq!(t.history().unwrap(), history + 1);
    resize(&mut t, size(20, LOW));
    let history = t.history().unwrap();
    t.at(t.height.now + super::PRINTS);
    resize(&mut t, size(20, HIGH));
    assert_eq!(t.history().unwrap(), history - usize::from(HIGH - LOW));
}

/// What runs at the other end of a link, and the height that it knows.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Runs {
    Shell,
    /// Draws the last rows of all it has from the top.
    Whole,
    /// As that, and says when it begins and ends to draw.
    Synced,
    /// Clears the history and prints all it has again, and says so too.
    Prints,
    /// Scrolls a part and knows the last row by its number.
    Status,
    Alternate,
}
struct Remote {
    runs: Runs,
    rows: u16,
    own: Vec<String>,
    printed: usize,
    /// What the shell sets before a prompt, and before it starts a program.
    modes: [&'static str; 2],
    /// What a program begins with.
    clears: String,
}
const BELOW: &str = "----\r\n> draft\r\n----\r\nstatus\r\n\x1b[3A";
impl Remote {
    fn line(&mut self) -> String {
        self.printed += 1;
        let line = format!("L{:04}", self.printed);
        self.own.push(line.clone());
        line
    }
    fn status(&self) -> String {
        let rows = self.rows;
        format!(
            "\x1b7\x1b[1;{}r\x1b8\x1b7\x1b[{rows};1Hstatus\x1b[K\x1b8",
            rows - 1
        )
    }
    fn print(&mut self) -> String {
        let line = self.line();
        match self.runs {
            Runs::Shell => format!("\r\x1b[K{line}\r\n$ "),
            Runs::Whole => format!("\x1b[1A\r\x1b[J{line}\r\n{BELOW}"),
            Runs::Synced | Runs::Prints => {
                format!("\x1b[?2026h\x1b[1A\r\x1b[J{line}\r\n{BELOW}\x1b[?2026l")
            }
            Runs::Status => format!("{line}\r\n{}", self.status()),
            Runs::Alternate => {
                self.own.pop();
                self.printed -= 1;
                "\x1b[Hred".into()
            }
        }
    }
    fn starts(&mut self, runs: Runs) -> String {
        self.runs = runs;
        self.own.clear();
        let begins = match runs {
            Runs::Shell => String::new(),
            Runs::Whole | Runs::Synced | Runs::Prints => format!("\r\n{BELOW}"),
            Runs::Status => format!("\r\n\r\n\x1b[1A{}", self.status()),
            Runs::Alternate => "\x1b[?1049h\x1b[H\x1b[2Jfull".into(),
        };
        self.modes[1].to_owned() + &self.clears + &begins
    }
    fn ends(&mut self) -> String {
        let rows = self.rows;
        let ends = match std::mem::replace(&mut self.runs, Runs::Shell) {
            Runs::Shell => String::new(),
            Runs::Whole | Runs::Synced | Runs::Prints => "\x1b[3B\r".into(),
            Runs::Status => format!("\x1b7\x1b[r\x1b[{rows};1H\x1b[K\x1b8"),
            Runs::Alternate => "\x1b[?1049l\r".into(),
        };
        ends + self.modes[0] + "$ "
    }
    fn hears(&mut self, rows: u16) -> String {
        self.rows = rows;
        let last = self.own.len().saturating_sub(usize::from(rows) - 5);
        let own = |from: usize| -> String {
            let rows = self.own[from..].iter().map(|row| format!("{row}\r\n"));
            rows.collect()
        };
        match self.runs {
            Runs::Shell => String::new(),
            Runs::Whole => {
                let blank = "\x1b[2K\x1b[1B".repeat(rows.into());
                format!("\x1b[H{blank}\x1b[H{}{BELOW}", own(last))
            }
            Runs::Synced => format!("\x1b[?2026h\x1b[H\x1b[J{}{BELOW}\x1b[?2026l", own(last)),
            Runs::Prints => {
                format!(
                    "\x1b[?2026h\x1b[H\x1b[2J\x1b[3J{}{BELOW}\x1b[?2026l",
                    own(0)
                )
            }
            Runs::Status => self.status(),
            Runs::Alternate => "\x1b[H\x1b[2Jfull".into(),
        }
    }
}

/// A session in steps of a refresh: heights as a keyboard makes them, reported
/// as the kernel does, over a link that takes its time and cuts anywhere. One
/// terminal never gets a row back, and the other should have all that it has.
/// Lines that only one of both lost, and those that they have more than once.
fn session(seed: u64, runs: &[Runs]) -> [(usize, usize); 2] {
    let mut state = seed.wrapping_mul(0x9e37_79b9_7f4a_7c15) | 1;
    let mut any = move |n: u64| {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        (state >> 20) % n
    };
    let mut t = connected(size(20, HIGH), false);
    let mut plain = connected(size(20, HIGH), false);
    let delay = [0, 3, 8][any(3) as usize];
    // Programs cover rows of a shell that are on the screen. These do not count
    // here if all of them push such rows out first.
    let mut remote = Remote {
        clears: match runs.contains(&Runs::Status) {
            true => String::new(),
            false => "\r\n".repeat(HIGH.into()) + "\x1b[1;1H",
        },
        runs: Runs::Shell,
        rows: HIGH,
        own: Vec::new(),
        printed: 0,
        modes: [["\x1b[?2004h", "\x1b[?2004l\r"], [""; 2]][any(2) as usize],
    };
    let (mut to, mut from) = (Vec::<(u64, u16)>::new(), Vec::new());
    let (mut held, mut ended) = (String::new(), 0);
    let (mut rows, mut goal, mut pace, mut cols) = (HIGH, HIGH, 1, 20);
    let mut pinches = 0;
    let (mut unsent, mut next, mut since, mut told) = (false, 0, None, 0);
    let mut prints = any(2) == 0;
    for now in 0..700 {
        let ends = now >= 600;
        t.at(Duration::from_millis(16 * now));
        // Some programs print all the time, and some once in a while.
        prints ^= any(300) == 0;
        // The keyboard, or a finger on a divider.
        if rows == goal && any(30) == 0 && !ends {
            goal = LOW + any(u64::from(HIGH - LOW) + 1) as u16;
            pace = 1 + any(6) as u16;
        } else if rows != goal && any(20) == 0 && !ends {
            goal = if any(2) == 0 { HIGH } else { LOW };
        } else if ends {
            goal = HIGH;
        }
        // Or the phone is turned, or two fingers change the size of the text.
        let turns = rows == goal && any(200) == 0 && !ends;
        if turns {
            (goal, cols) = if cols == 20 { (LOW, 40) } else { (HIGH, 20) };
            pace = HIGH;
        }
        if rows == goal && any(200) == 0 {
            pinches = 5 + any(20);
        }
        let pinch = pinches > 0 && any(3) == 0;
        if pinch {
            pinches -= 1;
            (goal, pace) = (HIGH, HIGH);
            rows = HIGH - 1 - any(5) as u16;
            cols = 20 - any(4) as u16;
            if pinches == 0 {
                (rows, cols) = (HIGH - 1, 20);
            }
        }
        if (rows != goal && pinches == 0) || turns || pinch {
            rows = if pinch {
                rows
            } else if rows < goal {
                goal.min(rows + pace)
            } else {
                goal.max(rows.saturating_sub(pace))
            };
            resize(&mut t, size(cols, rows));
            plain.height = super::Height::default();
            resize(&mut plain, size(cols, rows));
            unsent = true;
            if t.defers() {
                next = (now + 4).min(*since.get_or_insert(now) + 31);
            }
        }
        if unsent && now >= next {
            to.push((now + delay, rows));
            t.told(now < told + 62);
            told = now;
            (unsent, next, since) = (false, now + 6, None);
        }
        // The peer.
        let mut said = String::new();
        while to.first().is_some_and(|(at, _)| *at <= now) {
            said += &remote.hears(to.remove(0).1);
        }
        if !ends {
            match any(60) {
                0..8 if prints || any(40) == 0 => {
                    (0..=any(3)).for_each(|_| said += &remote.print())
                }
                8 if remote.runs != Runs::Shell => {
                    said += &remote.ends();
                    ended = now;
                }
                // Without a mode nothing but time tells it from the last one.
                8 if !remote.modes[0].is_empty() || now > ended + 16 => {
                    said += &remote.starts(runs[any(runs.len() as u64) as usize]);
                    (0..any(12)).for_each(|_| said += &remote.print());
                }
                9 if remote.runs == Runs::Shell && any(4) == 0 => {
                    said += ["\x1b[H\x1b[2J\x1b[3J$ ", "\x1bc$ "][any(2) as usize];
                }
                _ => {}
            }
        }
        if !said.is_empty() {
            from.push((now + delay, said));
        }
        // All that is due comes in one packet, or some of it, often cut within
        // a command.
        while from.first().is_some_and(|(at, _)| *at <= now) {
            held += &from.remove(0).1;
        }
        let ends: Vec<_> = held.match_indices('\x1b').map(|(at, _)| at).collect();
        let cut = match any(4) {
            _ if now > 650 => held.len(),
            0 if !ends.is_empty() => ends[any(ends.len() as u64) as usize] + any(8) as usize,
            1 => any(held.len() as u64 + 1) as usize,
            _ => held.len(),
        };
        let rest = held.split_off(cut.min(held.len()));
        let packet = std::mem::replace(&mut held, rest);
        if !packet.is_empty() {
            write(&mut t, &packet);
            write(&mut plain, &packet);
        }
    }
    let count = |t: &Terminal| {
        let mut count = vec![0; remote.printed + 1];
        for row in text(t) {
            if let Some(n) = row
                .strip_prefix('L')
                .and_then(|n| n.get(..4)?.parse::<usize>().ok())
            {
                count[n] += 1;
            }
        }
        count
    };
    let (count, plain) = (count(&t), count(&plain));
    let lost =
        |a: &[usize], b: &[usize]| a.iter().zip(b).filter(|(a, b)| **a == 0 && **b > 0).count();
    let twice = |c: &[usize]| c.iter().map(|n| n.saturating_sub(1)).sum();
    [
        (lost(&count, &plain), lost(&plain, &count)),
        (twice(&count), twice(&plain)),
    ]
}

/// A peer that knows only its part by its row covers lines on either terminal,
/// as it draws for a height that is gone, but not the same ones.
#[test]
fn rows_that_come_back_never_cost_a_line() {
    let runs = [
        Runs::Whole,
        Runs::Synced,
        Runs::Prints,
        Runs::Alternate,
        Runs::Status,
    ];
    for runs in [&runs[..4], &runs] {
        let mut sum = [(0, 0); 2];
        for seed in (1..=400).chain(KNOWN) {
            let of = session(seed, runs);
            if !runs.contains(&Runs::Status) {
                assert_eq!(of[0].0, 0, "seed {seed}");
            }
            sum = [0, 1].map(|n| (sum[n].0 + of[n].0, sum[n].1 + of[n].1));
        }
        assert!(sum[0].0 <= sum[0].1, "{sum:?}");
    }
}
/// Seeds that cost lines, each without one of the rules.
const KNOWN: [u64; 6] = [566, 615, 764, 779, 1150, 2026];
