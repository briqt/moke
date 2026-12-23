// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What shows before the peer answers: each rule on a small screen, then a
//! line editor behind a slow and lossy connection, looked at frame by frame.

use moke_mosh::{Glyph, Grid, Position, Predictor, Screen, Shadow, ShadowCell};
use std::collections::VecDeque;
use std::time::Duration;

/// Stands for half of a wide glyph.
const WIDE: char = '\u{fffd}';
const LEFT: &str = "\x1b[D";
const RIGHT: &str = "\x1b[C";

#[derive(Clone)]
struct Page {
    grid: Grid,
    text: Vec<char>,
    style: Vec<u8>,
    cursor: Position,
    pen: u8,
}

fn ms(count: u64) -> Duration {
    Duration::from_millis(count)
}

fn at(row: u16, col: u16) -> Position {
    Position { row, col }
}

impl Page {
    fn new(cols: u16, rows: u16) -> Self {
        let size = usize::from(cols) * usize::from(rows);
        Self {
            grid: Grid { cols, rows },
            text: vec![' '; size],
            style: vec![0; size],
            cursor: at(0, 0),
            pen: 0,
        }
    }

    fn index(&self, at: Position) -> usize {
        usize::from(at.row) * usize::from(self.grid.cols) + usize::from(at.col)
    }

    fn set(&mut self, at: Position, text: char, style: u8) {
        let index = self.index(at);
        self.text[index] = text;
        self.style[index] = style;
    }

    /// Prints on the row of the cursor, in the style of the pen.
    fn print(&mut self, text: &str) {
        for char in text.chars() {
            self.set(self.cursor, char, self.pen);
            self.cursor.col += 1;
            if self.cursor.col == self.grid.cols {
                self.cursor = at(self.cursor.row + 1, 0);
            }
        }
    }

    fn with(&self, shadow: &Shadow<u8>) -> Self {
        let mut page = self.clone();
        for cell in &shadow.cells {
            page.set(cell.at, cell.text.unwrap_or(' '), cell.style);
        }
        page.cursor = shadow.cursor.unwrap_or(page.cursor);
        page
    }

    /// How often each character is there, and first how many there are. Blanks
    /// do not count.
    fn tally(&self) -> [u16; 128] {
        let mut tally = [0; 128];
        for char in self.text.iter().filter(|char| **char != ' ') {
            tally[0] += 1;
            tally[*char as usize % 128] += 1;
        }
        tally
    }

    fn line(&self, row: u16) -> String {
        let start = self.index(at(row, 0));
        let mut line = self.text[start..start + usize::from(self.grid.cols)].to_vec();
        if self.cursor.row == row {
            line.insert(usize::from(self.cursor.col), '|');
        }
        line.iter().collect::<String>().trim_end().to_owned()
    }
}

impl Screen for Page {
    type Style = u8;
    fn grid(&self) -> Grid {
        self.grid
    }
    fn cursor(&self) -> Position {
        self.cursor
    }
    fn pen(&self) -> u8 {
        self.pen
    }
    fn cell(&self, at: Position) -> (Glyph, u8) {
        let index = self.index(at);
        let glyph = match self.text[index] {
            ' ' => Glyph::Blank,
            WIDE => Glyph::Other,
            char => Glyph::Char(char),
        };
        (glyph, self.style[index])
    }
}

/// A user in front of a screen that changes only when the test says so.
struct Desk {
    predictor: Predictor<u8>,
    page: Page,
    typed: u64,
    now: u64,
    interval: u64,
}

impl Desk {
    /// At a prompt, over a slow connection, with nothing typed yet.
    fn new(cols: u16, rows: u16) -> Self {
        let mut page = Page::new(cols, rows);
        page.print("$ ");
        let mut desk = Self {
            predictor: Predictor::default(),
            page,
            typed: 0,
            now: 1_000,
            interval: 60,
        };
        desk.shown(0);
        desk
    }

    /// The same after one letter came true, so that the next ones show.
    fn trusted(cols: u16, rows: u16) -> Self {
        let mut desk = Self::new(cols, rows);
        desk.echo("a");
        desk
    }

    fn keys(&mut self, bytes: impl AsRef<[u8]>) {
        self.typed += bytes.as_ref().len() as u64;
        self.predictor
            .typed(bytes.as_ref(), self.typed, ms(self.now), &self.page);
    }

    fn paste(&mut self, text: &str) {
        self.typed += text.len() as u64;
        self.predictor
            .pasted(text.as_bytes(), self.typed, ms(self.now), &self.page);
    }

    /// One write for each character.
    fn each(&mut self, text: &str) {
        for char in text.chars() {
            self.keys(char.to_string());
        }
    }

    fn shown(&mut self, echoed: u64) {
        self.predictor
            .shown(echoed, self.interval, ms(self.now), &self.page);
    }

    /// Types what the program then prints at the cursor.
    fn echo(&mut self, text: &str) {
        self.keys(text);
        self.page.print(text);
        self.shown(self.typed);
    }

    fn shadow(&self) -> Shadow<u8> {
        self.predictor.shadow(&self.page)
    }

    /// The row as the user sees it, with a bar before the cursor.
    fn line(&self, row: u16) -> String {
        self.page.with(&self.shadow()).line(row)
    }

    /// Whether a letter typed now shows at once.
    fn trusts(&mut self) -> bool {
        let before = self.shadow().cells.len();
        self.keys("z");
        self.shadow().cells.len() > before
    }
}

#[test]
fn a_letter_shows_at_the_cursor_and_moves_nothing_else() {
    let mut d = Desk::trusted(20, 3);
    for (col, char) in (12..).zip("| old".chars()) {
        d.page.set(at(0, col), char, 0);
    }
    d.page.set(at(0, 2), 'a', 7);
    d.keys("ü");
    d.keys("ĩ é");
    assert_eq!(d.line(0), "$ aüĩ é|     | old");
    assert!(d.shadow().cells.iter().all(|cell| cell.style == 7));
    // The first column has nothing to its left.
    let mut d = Desk::trusted(20, 3);
    d.page.cursor = at(1, 0);
    d.page.pen = 5;
    d.shown(d.typed);
    d.keys("x");
    assert_eq!(
        (d.shadow().cells[0].at, d.shadow().cells[0].style),
        (at(1, 0), 5)
    );
}

#[test]
fn a_letter_in_the_last_column_and_those_after_it_prove_themselves() {
    let mut d = Desk::trusted(5, 3);
    d.each("bcd");
    assert_eq!(d.line(0), "$ ab|", "neither c nor d is of the proven run");
    d.page.set(at(0, 3), 'b', 0);
    d.page.set(at(0, 4), 'c', 0);
    d.page.cursor = at(0, 4);
    d.shown(3);
    assert_eq!(d.line(0), "$ ab|c", "c came true, d is of another run");
    d.page.cursor = at(1, 0);
    d.page.print("d");
    d.shown(4);
    d.keys("e");
    assert_eq!(d.line(1), "de|");
}

#[test]
fn an_erased_letter_leaves_a_blank_up_to_the_first_column() {
    let mut d = Desk::trusted(20, 3);
    d.keys("bc\x7f\x7f\x7f");
    assert_eq!(d.line(0), "$ |");
    d.keys("\x7f\x7f\x7f\x7fx");
    assert_eq!(d.line(0), "x|");
    // Within a line the gap closes at once. The blank was not wrong.
    let mut d = Desk::trusted(20, 3);
    d.echo("bc");
    d.keys(LEFT);
    d.keys("\x7f");
    assert_eq!(d.line(0), "$ a|c");
    d.page.set(at(0, 3), 'c', 0);
    d.page.set(at(0, 4), ' ', 0);
    d.page.cursor = at(0, 3);
    d.shown(d.typed);
    assert_eq!(d.line(0), "$ a|c");
    assert!(d.trusts());
}

#[test]
fn plain_arrows_move_the_cursor_within_the_row() {
    let mut d = Desk::trusted(8, 3);
    d.keys("bc");
    d.keys("\x1b[D\x1bOD");
    assert_eq!(d.line(0), "$ a|bc");
    d.keys("\x1bOCx");
    assert_eq!(d.line(0), "$ abx|c", "still the same run");
    d.keys(LEFT.repeat(9));
    assert_eq!(d.line(0), "|$ abxc");
    d.keys(RIGHT.repeat(30));
    assert_eq!(d.line(0), "$ abxc |");
}

#[test]
fn a_new_line_starts_below_and_proves_itself() {
    let mut d = Desk::trusted(20, 3);
    d.each("b\rxy");
    assert_eq!((d.line(0), d.line(1)), ("$ ab|".into(), String::new()));
    d.page.print("b");
    d.page.cursor = at(1, 0);
    d.page.print("x");
    d.shown(4);
    assert_eq!(d.line(1), "xy|");
    // On the last row it starts there, and nothing scrolls.
    let mut d = Desk::trusted(20, 1);
    d.each("\rxy");
    assert_eq!(d.line(0), "$ a|");
    d.page = Page::new(20, 1);
    d.page.print("x");
    d.shown(3);
    assert_eq!(d.line(0), "xy|");
}

#[test]
fn the_cursor_goes_with_the_peer_to_another_row() {
    // Below for output, above once the screen is cleared.
    for row in [2, 0] {
        let mut d = Desk::new(20, 4);
        d.page.cursor = at(1, 0);
        d.echo("a");
        d.each("bc\r");
        assert_eq!(d.line(1), "abc|", "it waits there for the return");
        d.page.print("bc");
        assert_eq!(d.shadow().cursor, None, "it is there already");
        // The screen has it all. The report comes later.
        d.page.cursor = at(row, 4);
        d.shown(d.typed - 2);
        assert!(d.predictor.waits());
        assert_eq!((d.line(1), d.shadow().cursor), ("abc".into(), None));
    }
}

#[test]
fn any_other_key_starts_a_new_run() {
    let others: [&[u8]; 14] = [
        b"\t",
        b"\x01",
        b"\n",
        b"\x08",
        b"\x1b",
        b"\x1b[A",
        b"\x1bOB",
        b"\x1b[1;5C",
        b"\x1bb",
        "中".as_bytes(),
        "\u{301}".as_bytes(),
        "\u{ad}".as_bytes(),
        "\u{1f600}".as_bytes(),
        b"\xff",
    ];
    for key in others {
        let mut d = Desk::trusted(20, 3);
        d.keys("b");
        d.keys(key);
        assert_eq!(d.line(0), "$ ab|", "{key:?}");
        assert!(!d.trusts(), "{key:?}");
    }
    // One key over a glyph of two columns.
    for key in ["\x7f", LEFT, RIGHT] {
        let mut d = Desk::trusted(20, 3);
        d.page.set(at(0, 2), WIDE, 0);
        d.page.set(at(0, 3), WIDE, 0);
        d.shown(1);
        d.keys(key);
        assert_eq!(d.shadow().cursor, None, "{key:?}");
        assert!(!d.trusts(), "{key:?}");
    }
}

#[test]
fn a_part_hides_the_next_keys_and_a_clear_all() {
    let mut d = Desk::trusted(20, 3);
    d.keys("b");
    d.predictor.part();
    d.keys("c");
    assert_eq!(d.line(0), "$ ab|");
    d.predictor.clear();
    assert_eq!(d.line(0), "$ a|");
    // It starts from the cursor of the peer again.
    d.keys("d");
    d.page.print("d");
    d.shown(d.typed);
    d.keys("e");
    assert_eq!(d.line(0), "$ ade|");
}

/// The bytes that say where a paste begins and ends, for a program that asks.
fn marked(text: &str) -> String {
    format!("\x1b[200~{text}\x1b[201~")
}

#[test]
fn what_is_typed_after_a_short_paste_goes_on_from_its_end() {
    let long = "x".repeat(101);
    for (text, bytes, short) in [
        ("pq r", "pq r".into(), true),
        ("pq r", marked("pq r"), true),
        (&long[1..], long[1..].into(), true),
        (&long, long.clone(), false),
        (&long[13..], marked(&long[13..]), true),
        (&long[12..], marked(&long[12..]), false),
        // On to the next row.
        (&long[60..], long[60..].into(), true),
    ] {
        let mut d = Desk::trusted(if text.len() == 41 { 24 } else { 200 }, 4);
        // The first key is under way when the paste comes, and stays.
        d.keys("b");
        d.paste(&bytes);
        let before = if short { "$ ab|" } else { "$ a|" };
        assert_eq!(d.line(0), before, "{bytes:?}");
        // The next one leaves before the paste shows, as each one does here. It
        // is also in the paste.
        let next = &text[..1];
        d.keys(next);
        let pasted = d.typed - 1;
        assert_eq!(d.line(0), before, "{bytes:?}");
        d.page.print("b");
        d.page.print(text);
        d.shown(pasted);
        d.keys("d");
        assert_eq!(d.shadow().cells, [], "it says nothing of keys");
        // One letter that comes true is enough.
        d.page.print(next);
        d.shown(pasted + 1);
        let row = d.page.cursor.row;
        let early = d.line(row).ends_with(&format!("{next}d|"));
        assert_eq!(early, short, "{bytes:?}");
    }
}

#[test]
fn no_sequence_goes_on_from_keys_into_a_paste_or_out_of_it() {
    let long = "x".repeat(101);
    for (key, paste, shows, letter) in [
        // One that ends within a sequence, before a letter that would go on
        // with it.
        ("", "\x1b\r", "", "P"),
        ("", "a\x1b]", "a", "b"),
        // The key was there before, and stands alone.
        ("\x1b", "Path", "Path", "a"),
        ("\x1b", &long, &long, "P"),
    ] {
        let mut d = Desk::trusted(200, 3);
        if !key.is_empty() {
            d.keys(key);
        }
        d.paste(paste);
        d.page.print(shows);
        d.shown(d.typed);
        d.echo(letter);
        d.keys("c");
        let after = format!("{shows}{letter}c|");
        assert!(d.line(0).ends_with(&after), "{key:?} {paste:?}");
    }
}

#[test]
fn what_was_pasted_never_shows_early_nor_vouches_for_keys() {
    let quiet = |d: &Desk, why: &str| assert_eq!(d.shadow().cells, [], "{why}");
    for asks in [true, false] {
        let wrap = |text| {
            if asks {
                marked(text)
            } else {
                String::from(text)
            }
        };
        // At a prompt that hides what is typed, after a return and without one.
        for returns in [true, false] {
            let mut d = Desk::trusted(40, 4);
            if returns {
                d.keys("\r");
                d.page.cursor = at(1, 0);
            }
            d.page.print("Password: ");
            d.shown(d.typed);
            d.paste(&wrap("hunter2"));
            for key in ["x", "y", "\x7f", "z", "hunter2"] {
                quiet(&d, key);
                let told = d.typed;
                d.keys(key);
                quiet(&d, key);
                d.shown(told);
            }
            d.shown(d.typed);
            quiet(&d, "all is covered");
        }
        // In two parts, of which one is there.
        let mut d = Desk::trusted(40, 4);
        d.paste(&wrap("pq"));
        let first = d.typed;
        d.paste(&wrap("rs"));
        d.keys("c");
        for (more, told) in [
            ("p", first - 1),
            ("q", first),
            ("r", first),
            ("s", d.typed - 1),
        ] {
            d.page.print(more);
            d.shown(told);
            quiet(&d, more);
        }
        // Echo is off from the second line on.
        let mut d = Desk::trusted(40, 4);
        d.paste(&wrap("su\rhunter2"));
        d.keys("x");
        d.page.print("su");
        d.page.cursor = at(1, 0);
        d.page.print("Password: ");
        for told in [1, d.typed - 1, d.typed] {
            d.shown(told);
            d.keys("y");
            quiet(&d, "the line before it was echoed");
        }
        // It is not known where characters of two columns end. Once nothing is
        // under way it does not matter.
        let mut d = Desk::trusted(40, 4);
        d.paste(&wrap("\u{4e2d}\u{6587}"));
        d.keys("c");
        d.page.print(&WIDE.to_string().repeat(4));
        d.shown(d.typed - 1);
        quiet(&d, "wide");
        d.page.print("c");
        d.shown(d.typed);
        d.echo("d");
        d.keys("e");
        assert!(d.line(0).ends_with("cde|"));
    }
}

#[test]
fn a_guess_waits_for_the_report_whatever_the_screen_shows() {
    let mut d = Desk::trusted(20, 3);
    d.each("bc");
    // Far ahead of the report, or far behind it.
    d.page.print("bcdefgh");
    d.shown(1);
    assert_eq!(d.line(0), "$ abc|defgh");
    for col in 3..10 {
        d.page.set(at(0, col), ' ', 0);
    }
    d.page.cursor = at(0, 3);
    d.now += 3_600_000;
    d.predictor.expire(ms(d.now));
    d.shown(1);
    assert_eq!(d.line(0), "$ abc|");
    d.page.print("b");
    d.shown(2);
    assert_eq!(d.line(0), "$ abc|");
    d.page.print("c");
    d.shown(3);
    assert_eq!((d.line(0), d.shadow().cells.len()), ("$ abc|".into(), 0));
    assert!(d.trusts());
}

#[test]
fn only_a_letter_that_was_not_there_is_evidence() {
    // Shown in full: the text before, the keys, the text after, the trust.
    for (before, keys, after, trust) in [
        ("$ |", "x", "$ x|", true),
        ("$ |", " ", "$  |", false),
        ("$ x|", "\x7f", "$ |", false),
        ("$ |x", "x", "$ x|", false),
        ("$ |", "x\x7fx", "$ x|", false),
        ("$ |", "xy", "$ xq|", false),
        ("$ |", "x", "$ *|", false),
        ("$ |", "x", "$ |", false),
        // The letter came true by chance, the cursor tells.
        ("$ |", "x", "$ xyz: |", false),
    ] {
        let mut d = Desk::new(20, 3);
        let page = |line: &str| {
            let mut page = Page::new(20, 3);
            page.print(&line.replace('|', ""));
            page.cursor = at(0, line.find('|').unwrap() as u16);
            page
        };
        d.page = page(before);
        d.keys(keys);
        assert_eq!(d.line(0), before, "nothing is proven");
        d.page = page(after);
        d.shown(d.typed);
        assert_eq!(d.line(0), after, "{keys:?}");
        assert_eq!(d.trusts(), trust, "{before:?} {keys:?} {after:?}");
    }
}

/// One key takes the cursor to the end of other text, which the rules cannot
/// know, and `text` is typed on. Each screen comes when so many keys were typed,
/// and has and covers so many. Returns whether a letter showed early.
fn after_a_jump(cols: u16, text: &str, screens: &[[usize; 3]]) -> bool {
    let mut page = Page::new(cols, 4);
    page.print("beta two");
    let mut screen = vec![page.clone()];
    screen[0].cursor.col = 2;
    screen.push(page.clone());
    for char in text.chars() {
        page.print(&char.to_string());
        screen.push(page.clone());
    }
    let keys: Vec<_> = std::iter::once('\x05').chain(text.chars()).collect();
    let mut d = Desk::new(cols, 4);
    d.page = screen[0].clone();
    let (mut typed, mut early) = (0, false);
    for &[until, has, covers] in screens {
        while typed < until {
            d.keys(keys[typed].to_string());
            typed += 1;
        }
        d.page = screen[has].clone();
        d.shown(covers as u64);
        let display = d.page.with(&d.shadow());
        let right = screen[has..=typed].iter().any(|s| s.text == display.text);
        assert!(
            right,
            "{cols} {text:?} {has} {covers}: {:?}",
            display.line(0)
        );
        early |= !d.shadow().cells.is_empty();
    }
    early
}

#[test]
fn a_letter_where_an_earlier_one_belongs_is_no_evidence() {
    // As it came over a line of 300 ms. The cursor was taken to be two columns
    // before its place, as two keys were under way, and there an `e` was due.
    let screens = [
        [3, 0, 0],
        [5, 1, 0],
        [7, 4, 3],
        [8, 6, 5],
        [10, 7, 6],
        [11, 8, 7],
        [12, 10, 9],
        [12, 11, 10],
        [12, 12, 11],
    ];
    after_a_jump(40, " at the end", &screens);
    // So many keys are always under way. The row ends anywhere.
    for text in [
        "allowed",
        "the end",
        "see the tree",
        "a little bottle",
        "a banana split",
        "aaaaaaaa",
    ] {
        for (cols, away) in (9..30).flat_map(|cols| (0..5).map(move |away| (cols, away))) {
            let keys = text.len() + 1;
            let screens = (2..=keys).map(|has| [(has + away).min(keys), has, has]);
            after_a_jump(cols, text, &screens.collect::<Vec<_>>());
        }
    }
    // Text whose end is not guessed may have any letter there, however much is
    // typed meanwhile.
    for more in ["", &"z\x7f".repeat(256)] {
        let long = "x".repeat(101);
        let mut d = Desk::new(200, 3);
        d.paste(&long);
        d.each(more);
        d.each("xd");
        d.page.print(&long);
        d.page.print("x");
        d.shown(d.typed - 1);
        assert_eq!(d.shadow().cells, []);
    }
    // The same for a short one, once its end was lost to a wrong guess.
    let mut d = Desk::new(20, 3);
    d.page.print("old");
    d.page.cursor = at(0, 2);
    d.shown(0);
    d.keys("\x05");
    d.keys("b");
    d.paste("x");
    d.page.cursor = at(0, 5);
    d.page.print("b");
    d.shown(2);
    d.each("xy");
    d.page.print("xx");
    d.shown(4);
    assert_eq!(d.shadow().cells, []);
}

#[test]
fn a_prompt_that_begins_with_the_first_letter_shows_none_of_a_password() {
    // It is typed before the prompt comes, and nothing echoes.
    for prompt in ["Password: ", "PIN? ", "P>"] {
        for known in 0..4 {
            let mut d = Desk::trusted(40, 3);
            d.keys("\r");
            d.each("PQWXYZ");
            d.page.cursor = at(1, 0);
            d.page.print(prompt);
            for more in known..=6 {
                d.shown(2 + more);
                assert_eq!(d.shadow().cells, [], "{prompt:?} {known} {more}");
            }
        }
    }
}

#[test]
fn three_equal_letters_after_a_jump_may_put_the_next_in_their_place() {
    // This is how it is, not how it should be. With one key under way, all is
    // as guessed one column before, the cursor too. The next screen corrects
    // it. A test beside the rules checks that nothing shows sooner than, or
    // besides, what a letter that came true would show by itself.
    let mut d = Desk::new(20, 3);
    d.page.print("ab");
    d.page.cursor = at(0, 2);
    d.shown(0);
    d.keys("\x05");
    d.keys("/");
    d.page.cursor = at(0, 4);
    for (key, echo, line) in [
        ("w", "/", "$ ab/|"),
        ("w", "w", "$ ab/w|"),
        ("w", "w", "$ ab/ww|"),
        (".", "w", "$ ab/ww.|"),
        ("", ".", "$ ab/www.|"),
    ] {
        d.keys(key);
        d.page.print(echo);
        d.shown(d.typed - key.len() as u64);
        assert_eq!(d.line(0), line);
    }
}

#[test]
fn a_letter_shows_the_next_only_if_the_cursor_is_right_after_it() {
    // Neither a letter nor the cursor, nor the text that they push along.
    for rest in ["", "yz"] {
        for (cursor, shows) in [
            (at(0, 3), true),
            (at(0, 2), false),
            (at(0, 5), false),
            (at(1, 3), false),
        ] {
            let mut d = Desk::new(20, 3);
            d.page.print(rest);
            d.page.cursor = at(0, 2);
            d.shown(0);
            d.each("ab");
            d.page.print("a");
            d.page.print(rest);
            d.page.cursor = cursor;
            d.shown(1);
            let shadow = d.shadow();
            assert_eq!(shadow.cells.len(), usize::from(shows) * (1 + rest.len()));
            assert_eq!(shadow.cursor, shows.then_some(at(0, 4)), "{cursor:?}");
        }
    }
    // Nor if an earlier key did something else, though further to the right.
    for (under, shows) in [(' ', 1), ('z', 0)] {
        let mut d = Desk::new(20, 3);
        d.page.print("abc");
        d.shown(0);
        d.each(" ");
        d.keys(LEFT.repeat(3));
        d.each("q");
        let known = d.typed;
        d.each("r");
        d.page.set(at(0, 5), under, 0);
        d.page.set(at(0, 3), 'q', 0);
        d.page.cursor = at(0, 4);
        d.shown(known);
        assert_eq!(d.shadow().cells.len(), shows, "{under:?}");
    }
}

#[test]
fn what_is_no_evidence_changes_nothing_but_what_shows() {
    // The run is as good as proven for all else: where to go on after a wrong
    // guess, or the letter after a prompt that begins with one would show.
    let steps = [
        ("a", "", 0),
        ("\x05", "", 0),
        ("a", "", 0),
        ("b", "", 0),
        // The second letter came true, but the cursor is not right after it.
        (LEFT, "$ aa |", 4),
        ("", "$ aa|", 4),
        ("P", "$ aa P|", 7),
        ("S", "$ aa P|", 8),
    ];
    assert_eq!(play(&mut Desk::new(20, 3), 0, &steps), "$ aa P|");
    // And prompt answers count, so a fast connection forgets a late one.
    let mut d = Desk::new(80, 3);
    d.interval = 20;
    d.keys("b");
    d.now += 250;
    d.predictor.expire(ms(d.now));
    d.page.print("b");
    d.shown(1);
    let first = d.now;
    for tick in 0..=29 * 60 {
        d.now = first + tick;
        if tick >= 100 && tick % 60 == 40 && (tick - 100) / 60 < 28 {
            d.page.print("a");
            // Beside the letter, so that nothing shows yet.
            d.page.cursor.col += 1;
            d.shown(2 + (tick - 100) / 60);
            d.page.cursor.col -= 1;
        }
        if tick % 60 == 0 && tick / 60 < 28 {
            d.keys("a");
        }
    }
    assert_eq!(d.line(0).len(), 32);
    d.echo("b");
    d.keys("x");
    assert_eq!(d.shadow().cells, []);
}

#[test]
fn a_key_that_is_held_shows_once_the_first_letter_came_true() {
    let mut d = Desk::new(40, 3);
    d.each("aaaa");
    d.page.print("a");
    d.shown(1);
    d.each("aa");
    assert_eq!(d.line(0), "$ aaaaaa|");
    // On the next row as well, and after a paste.
    let mut d = Desk::trusted(5, 3);
    d.each("aaaa");
    d.page.print("aaa");
    d.shown(4);
    assert_eq!(d.line(1), "aa|");
    let mut d = Desk::new(40, 3);
    d.keys("a");
    d.paste("b");
    d.each("aa");
    d.page.print("aba");
    d.shown(3);
    assert_eq!(d.line(0), "$ abaa|");
}

#[test]
fn many_letters_in_one_cell_are_no_evidence() {
    let mut d = Desk::new(20, 3);
    d.keys("a\x7fb\x7fc\x7fd\x7fe");
    d.page.print("e");
    d.shown(d.typed);
    assert!(d.trusts(), "four are remembered");
    let mut d = Desk::new(20, 3);
    d.keys("a\x7fb\x7fc\x7fd\x7fe\x7ff");
    d.page.print("f");
    d.shown(d.typed);
    assert!(!d.trusts(), "f may have been among those forgotten");
}

#[test]
fn a_wrong_guess_of_a_proven_run_takes_back_all_and_the_trust() {
    let mut d = Desk::trusted(20, 3);
    d.each("bc");
    assert_eq!(d.line(0), "$ abc|");
    d.shown(2);
    assert_eq!((d.line(0), d.shadow().cursor), ("$ a|".into(), None));
    assert!(!d.trusts());
    // The cursor alone went elsewhere.
    let mut d = Desk::trusted(20, 3);
    d.keys("b");
    d.page.print("b");
    d.page.cursor = at(2, 0);
    d.shown(2);
    assert!(!d.trusts());
}

#[test]
fn the_rest_of_the_row_takes_the_style_of_a_letter_that_came_true() {
    let styles = |d: &Desk| {
        let cells = d.shadow().cells.into_iter();
        cells
            .map(|cell| (cell.text, cell.style))
            .collect::<Vec<_>>()
    };
    let mut d = Desk::new(20, 3);
    d.each("xy");
    d.keys(LEFT.repeat(4));
    d.keys("z");
    d.page.pen = 9;
    d.page.print("x");
    d.shown(1);
    // To its left, and on another row, nothing changes. The program did not
    // write the dollar again, so the row is not as the keys leave it.
    d.page.set(at(0, 1), '_', 0);
    assert_eq!(styles(&d), [(Some('z'), 0), (Some('y'), 9)]);
    let mut d = Desk::new(20, 3);
    d.each("x\r");
    d.keys(RIGHT.repeat(3));
    d.each("pq");
    let below = d.typed;
    d.keys(LEFT.repeat(2));
    d.keys("r");
    d.page.pen = 9;
    d.page.print("x");
    d.shown(1);
    d.page.set(at(1, 3), 'p', 0);
    d.page.set(at(1, 4), 'q', 0);
    d.page.cursor = at(1, 5);
    d.shown(below);
    assert_eq!(styles(&d), [(Some('r'), 0)]);
}

#[test]
fn a_fast_connection_shows_nothing_and_a_switch_waits_for_the_last_answer() {
    let mut d = Desk::new(20, 3);
    let shows = |d: &mut Desk, interval: u64| {
        d.interval = interval;
        // Answer what is pending, so that only the connection decides.
        d.shown(d.typed);
        d.keys("b");
        let shows = !d.shadow().cells.is_empty();
        d.page.print("b");
        shows
    };
    d.interval = 20;
    d.echo("a");
    for (interval, expected) in [
        (20, false),
        (30, false),
        (31, true),
        (21, true),
        (20, false),
    ] {
        assert_eq!(shows(&mut d, interval), expected, "{interval}");
    }
    // With a guess on display it stays.
    let mut d = Desk::trusted(20, 3);
    d.keys("b");
    d.interval = 20;
    d.shown(1);
    assert_eq!(d.line(0), "$ ab|");

    // An arrow leaves only a cursor to wait for.
    let mut d = Desk::trusted(20, 3);
    d.keys(LEFT);
    d.interval = 20;
    for (echoed, expected) in [(d.typed - 1, "$ |a"), (d.typed, "$ a|")] {
        assert!(d.predictor.waits());
        d.shown(echoed);
        assert_eq!(d.line(0), expected);
    }
    assert!(!d.predictor.waits());
}

#[test]
fn a_late_answer_shows_guesses_until_ten_prompt_ones() {
    let mut d = Desk::new(80, 3);
    d.interval = 20;
    d.echo("a");
    assert_eq!(d.predictor.due(), None);
    d.keys("b");
    let wake = d.now + 250;
    assert_eq!(d.predictor.due(), Some(ms(wake)));
    d.predictor.expire(ms(wake - 1));
    assert_eq!(d.line(0), "$ a|");
    d.predictor.expire(ms(wake));
    assert_eq!(d.line(0), "$ ab|");
    assert_eq!(d.predictor.due(), Some(ms(d.now + 5_000)));
    // A late answer does not count.
    d.now = wake;
    d.page.print("b");
    d.shown(2);
    d.now += 1_000;
    let mut prompt = 0;
    while d.trusts() {
        d.page.print("z");
        d.now += 1;
        d.shown(d.typed);
        // This one comes too soon after the other.
        d.echo("y");
        d.now += 149;
        prompt += 1;
    }
    assert_eq!(prompt, 10);
}

#[test]
fn what_is_due_after_an_expiry_is_later() {
    // The session sleeps until then. With a time that has passed it would spin.
    let mut d = Desk::new(20, 3);
    d.keys("b");
    d.now += 100;
    d.keys("c");
    let start = d.now;
    let mut waits = Vec::new();
    while let Some(due) = d.predictor.due() {
        assert!(due > ms(d.now), "{due:?} at {}", d.now);
        d.now = due.as_millis() as u64;
        d.predictor.expire(due);
        waits.push(d.now - start);
    }
    assert_eq!(waits, [150, 4_900]);
    // No time is left for one more.
    let mut d = Desk::new(20, 3);
    let last = Duration::MAX - ms(1);
    d.predictor.typed(b"b", 1, last, &d.page);
    assert_eq!(d.predictor.due(), None);
    // The time may also come late.
    for late in [0, 1, 4_750, 100_000] {
        let mut d = Desk::new(20, 3);
        d.keys("b");
        let now = d.predictor.due().unwrap() + ms(late);
        d.predictor.expire(now);
        assert!(d.predictor.due().is_none_or(|due| due > now), "{late}");
    }
}

#[test]
fn guesses_are_underlined_on_a_very_slow_or_stalled_connection() {
    let underlined = |d: &Desk| {
        let cells = d.shadow().cells;
        assert!(!cells.is_empty());
        cells.iter().all(|cell| cell.underline)
    };
    let mut d = Desk::trusted(20, 3);
    d.keys("b");
    for (interval, expected) in [
        (80, false),
        (81, true),
        (51, true),
        (50, false),
        (80, false),
    ] {
        d.interval = interval;
        d.shown(1);
        assert_eq!(underlined(&d), expected, "{interval}");
    }
    d.predictor.expire(ms(d.now + 4_999));
    assert!(!underlined(&d), "late is not stalled");
    d.predictor.expire(ms(d.now + 5_000));
    assert!(underlined(&d));
    assert_eq!(d.predictor.due(), None);
    // A blank where the peer has one needs no line.
    d.keys(" ");
    assert!(d.shadow().cells.iter().all(|cell| cell.text == Some('b')));
}

#[test]
fn another_size_or_too_many_guesses_drop_all() {
    let mut d = Desk::trusted(80, 3);
    d.keys("bcdefgh");
    let small = Page::new(4, 1);
    assert_eq!(d.predictor.shadow(&small).cells, []);
    // The cursor may still be where the larger screen had it.
    d.page = small;
    d.page.cursor = at(2, 9);
    d.shown(1);
    assert_eq!(d.predictor.due(), None);
    d.keys("x\x7f\r");
    d.page.cursor = at(0, 0);
    d.shown(d.typed);
    d.keys("x");
    assert_eq!(d.shadow().cells, []);

    for (count, shown) in [(256, 256), (257, 0)] {
        let mut d = Desk::trusted(1_000, 1);
        d.keys("b".repeat(count));
        assert_eq!(d.shadow().cells.len(), shown);
    }
}

#[test]
fn a_new_line_on_the_last_row_takes_back_what_was_typed_there() {
    let mut d = Desk::trusted(20, 1);
    d.each("b\r");
    // It scrolled, and the report has yet to reach the letter.
    d.page = Page::new(20, 1);
    d.page.print("$ ");
    d.shown(1);
    assert_eq!(d.shadow().cells, []);
    // The same where a letter wraps in the last corner.
    let mut d = Desk::trusted(5, 1);
    d.each("bcd");
    assert_eq!(d.shadow().cells, []);
    d.page = Page::new(5, 1);
    d.page.print("d");
    d.shown(1);
    assert_eq!(d.shadow().cells, []);
    d.shown(4);
    d.keys("e");
    assert_eq!(d.line(0), "de|", "the new row goes on");

    // A silent program prints the first key as its answer to the return.
    let mut d = Desk::new(20, 1);
    d.page = Page::new(20, 1);
    d.shown(0);
    d.each("ox\r");
    d.page.print("ok");
    for echoed in 1..=3 {
        d.shown(echoed);
        assert_eq!(d.shadow().cells, [], "{echoed}");
    }
    assert!(!d.trusts());

    // Old text is no evidence for the same letter in the new line, whether it
    // was typed or pasted.
    for pasted in [false, true] {
        let mut d = Desk::new(20, 1);
        if pasted {
            d.paste("b");
        } else {
            d.keys("b");
        }
        d.keys("\r");
        d.keys(RIGHT.repeat(2));
        d.keys("b");
        d.page.print("b");
        d.shown(d.typed);
        assert!(!d.trusts(), "{pasted}");
    }
}

#[test]
fn a_sequence_in_several_writes_is_one_key() {
    // Its letters come true by chance in a prompt of which the first is there.
    let mut d = Desk::new(20, 3);
    d.each("\r\x1b[x");
    d.page.cursor = at(1, 0);
    d.page.print("[");
    d.shown(3);
    assert_eq!(d.shadow().cells, []);
    // A return within one does not end it.
    let mut d = Desk::new(20, 3);
    d.each("\x1b[\rCx");
    d.page.cursor = at(1, 0);
    d.page.print("C");
    d.shown(4);
    assert_eq!(d.shadow().cells, []);

    // The same with a parameter after another introducer.
    let mut d = Desk::new(20, 3);
    d.each("\r\x1bO1Py");
    d.page.cursor = at(1, 0);
    d.page.print("P");
    d.shown(5);
    assert_eq!(d.shadow().cells, []);
    // Here the bracket ends it, and what follows is no arrow.
    let mut d = Desk::trusted(20, 3);
    d.each("\x1b([Cx");
    assert_eq!(d.shadow().cells, []);
    // The bell ends a text, so the return after it is one.
    let mut d = Desk::trusted(20, 1);
    d.each("b\x1b]\x07\r");
    d.page = Page::new(20, 1);
    d.page.print("$ ");
    d.shown(1);
    assert_eq!(d.shadow().cells, []);

    // What ends it, and what does not. The letter after it is typed text.
    for (parts, same) in [
        (&["\x1b", "[", "C"][..], true),
        (&["\x1b[", "D"], true),
        (&["\x1bO", "C"], true),
        (&["\x1b[1;", "5C"], false),
        (&["\x1b", "[", "\r", "C"], false),
        (&["\x1b", "b"], false),
        (&["\x1b[", "\x1b[C"], false),
        (&["\x1b[3", "\x18"], false),
        (&["\x1bO1;", "5C"], false),
        (&["\x1b(", "B"], false),
        (&["\x1b]", "0;abc", "\x07"], false),
        (&["\x1b]", "0;abc", "\x1b", "\\"], false),
    ] {
        let mut whole = Desk::trusted(20, 3);
        whole.keys(parts.concat());
        let mut split = Desk::trusted(20, 3);
        for part in parts {
            split.keys(part);
            assert_eq!(split.shadow().cells, [], "{parts:?}");
        }
        assert_eq!(split.shadow(), whole.shadow(), "{parts:?}");
        assert_eq!(split.trusts(), same, "{parts:?}");
        // The letter after it proves itself as any other.
        whole.page.cursor = at(2, 0);
        whole.shown(whole.typed);
        whole.echo("q");
        assert!(whole.trusts(), "{parts:?}");
    }
}

#[test]
fn a_cursor_at_the_edge_is_a_guess_too() {
    for (key, edge, goes) in [
        ("\x7f", at(1, 0), at(0, 19)),
        (LEFT, at(1, 0), at(0, 19)),
        (RIGHT, at(0, 19), at(1, 0)),
    ] {
        for (cursor, trust) in [(edge, true), (goes, false)] {
            let mut d = Desk::trusted(20, 3);
            d.page.cursor = edge;
            d.shown(1);
            d.keys(key);
            d.page.cursor = cursor;
            d.shown(d.typed);
            d.page.cursor = at(2, 5);
            assert_eq!(d.trusts(), trust, "{key:?} {cursor:?}");
        }
    }
}

#[test]
fn an_unproven_failure_keeps_its_cursor_until_the_keys_under_way_are_covered() {
    // Whether the run was proven, whether a key follows the wrong one, whether
    // it is covered before the next, and whether that starts at the peer's.
    for (proven, follows, covered, fresh) in [
        (false, false, false, true),
        (false, true, false, false),
        (false, true, true, true),
        (true, true, false, true),
    ] {
        let mut d = Desk::new(20, 3);
        d.page.cursor = at(1, 0);
        if proven {
            d.echo("a");
            d.page.cursor = at(1, 0);
            d.shown(d.typed);
        }
        // The letter in between that comes true does not save the run.
        d.keys("xyz");
        let wrong = d.typed;
        if follows {
            d.keys("\t");
        }
        d.page.set(at(1, 0), ' ', 0);
        d.page.set(at(1, 1), 'y', 0);
        d.shown(wrong);
        // The program moves the cursor before the next key.
        d.page.cursor = at(1, 5);
        d.shown(if covered { d.typed } else { wrong });
        d.echo("b");
        assert_eq!(d.trusts(), fresh, "{proven} {follows} {covered}");
    }
    // A silent program, then a prompt that begins with the next key.
    let mut d = Desk::new(20, 3);
    d.page.cursor = at(1, 0);
    d.keys("x");
    d.shown(1);
    d.page.cursor = at(1, 2);
    d.shown(1);
    d.each("Py");
    d.page.cursor = at(1, 0);
    d.page.print("Password: ");
    d.shown(2);
    assert_eq!(d.shadow().cells, []);
}

#[test]
fn an_erased_cell_may_take_the_letter_under_the_cursor() {
    let mut d = Desk::new(20, 3);
    d.page.set(at(0, 2), 'a', 1);
    d.page.set(at(0, 3), 'x', 5);
    d.page.cursor = at(0, 3);
    d.shown(0);
    d.each("\x7fx");
    d.page.set(at(0, 2), 'x', 5);
    d.shown(d.typed);
    assert!(!d.trusts(), "the peer only moved the letter");
    // An arrow is under way: neither the letter it goes to nor the one at the
    // cursor on display is new.
    for letter in ["b", "x"] {
        let mut d = Desk::new(20, 3);
        d.page = Page::new(20, 3);
        d.page.print("abx");
        d.page.cursor = at(0, 2);
        d.shown(0);
        d.keys(LEFT);
        d.keys("\x7f");
        d.keys(letter);
        d.page.cursor = at(0, 0);
        d.page.print(letter);
        d.shown(d.typed);
        assert!(!d.trusts(), "{letter}");
    }
    // The letter that was there counts, although a screen without it came by.
    let mut d = Desk::new(20, 3);
    d.page.print("x");
    d.keys("\x7f");
    d.page.set(at(0, 2), ' ', 0);
    d.page.cursor = at(0, 2);
    d.shown(0);
    d.echo("x");
    assert!(!d.trusts());
    // It has the style of the cell under the cursor.
    let mut d = Desk::trusted(20, 3);
    d.page.set(at(0, 3), 'x', 5);
    d.keys("\x7f");
    let cells = d.shadow().cells;
    assert_eq!(
        (cells[0].at, cells[0].text, cells[0].style),
        (at(0, 2), None, 5)
    );
}

#[test]
fn a_prompt_answer_with_nothing_late_does_not_delay_the_count() {
    let mut d = Desk::new(80, 3);
    d.interval = 20;
    let start = d.now;
    for (after, key) in [(0, "a"), (40, "b")] {
        d.now = start + after;
        d.keys(key);
    }
    d.now = start + 240;
    d.page.print("a");
    d.shown(1);
    d.now = start + 270;
    d.keys("c");
    d.now = start + 290;
    d.predictor.expire(ms(d.now));
    d.now = start + 380;
    d.page.print("bc");
    d.shown(3);
    let mut prompt = 1;
    while d.trusts() {
        d.page.print("z");
        d.now += 200;
        d.shown(d.typed);
        prompt += 1;
    }
    assert_eq!(prompt, 10);
}

#[test]
fn the_nearest_letter_to_the_left_gives_the_style() {
    let mut d = Desk::new(20, 3);
    d.keys("ab");
    d.keys(LEFT.repeat(2));
    d.keys("c");
    let known = d.typed;
    d.keys(RIGHT);
    d.keys("d");
    d.page.set(at(0, 2), 'c', 4);
    d.page.set(at(0, 3), 'b', 6);
    d.page.cursor = at(0, 3);
    d.shown(known);
    let cells = d.shadow().cells;
    assert_eq!((cells[0].text, cells[0].style), (Some('d'), 6));
}

/// In a run that has come true, on the first row with the cursor at the bar.
fn editing(line: &str, cols: u16) -> Desk {
    let mut d = Desk::trusted(cols, 3);
    d.page = Page::new(cols, 3);
    let cursor = line.chars().position(|char| char == '|').unwrap();
    for (col, char) in (0..).zip(line.replacen('|', "", 1).chars()) {
        d.page.set(at(0, col), char, 0);
    }
    d.page.cursor = at(0, cursor as u16);
    d.shown(d.typed);
    d
}

#[test]
fn text_after_the_cursor_moves_along_on_display() {
    for (before, keys, after) in [
        ("$ fo|o bar", "x", "$ fox|o bar"),
        ("$ |foo bar", "x y", "$ x y|foo bar"),
        ("|foo", "x", "x|foo"),
        ("$ o|oo", "o", "$ oo|oo"),
        // Erased, and typed again.
        ("$ fo|o bar", "\x7f", "$ f|o bar"),
        ("$ fo|o bar", "x\x7f", "$ fo|o bar"),
        ("$ fo|o bar", "x\x7f\x7f\x7fyz", "$ yz|o bar"),
        // Arrows move no text.
        ("$ foo bar|", "\x1b[D\x1b[D\x1b[Dx", "$ foo x|bar"),
        ("$ foo| bar", "x\x1b[D\x1b[Dy\x1b[C\x7f", "$ foy|x bar"),
        // A gap gives the room, then what is behind it moves.
        ("$ f|oo   bar", "xy", "$ fxy|oo bar"),
        ("$ f|oo  bar", "\x7f", "$ |oo   bar"),
        // A border and the end of the row stay.
        ("$ f|oo │ bar", "xy", "$ fxy|o│ bar"),
        ("$ f|oo │ bar", "\x7f", "$ |oo  │ bar"),
        ("$ foo| │ bar", "x", "$ foox|│ bar"),
        ("$ foo|│ bar", "x", "$ foox| bar"),
        ("$ foo|│ bar", "\x7f", "$ fo| │ bar"),
        // The last bar in a row is one, any other may be a pipe.
        ("$ f|oo |", "xy", "$ fxy|o|"),
        ("$ foo|  |", "xy", "$ fooxy||"),
        ("$ f|oo | bar", "x", "$ fx|oo | bar"),
        ("$ f|oo bar 0123456789", "x", "$ fx|oo bar 012345678"),
        // Nothing is under the cursor, or not text of one column.
        ("$ foo|   bar", "xy", "$ fooxy| bar"),
        ("$ f|o\u{fffd}\u{fffd}", "x", "$ fx|\u{fffd}\u{fffd}"),
        // What a gap kept in place may have moved after all. A key at it or
        // after it leaves the row unknown.
        ("$ |  a", "x\x1b[C\x1b[C\x1b[C\x7f\x1b[Da", "$ x a|"),
        ("$ f|oo   bar", "xyz", "$ fxyz|  bar"),
        ("$ |  a", "x\x1b[C\x1b[C\x7f\x1b[D\x1b[Dy", "$ y|"),
        // A blank goes only if it is sure to be there. An arrow may have gone
        // nowhere, but what was typed after it is known.
        ("$ a |b", "\x7f", "$ a|b"),
        ("$ ab c|", "\x1b[D\x7f\x7f", "$ a|  c"),
        ("$ a b|c", "\x1b[D\x7f", "$ a| bc"),
        ("$ ab|c", "\x1b[Dx \x7f\x7f", "$ a|bc"),
        ("$ a b|c", "\x1b[Dx\x7f\x7f", "$ a|  c"),
        // An editor that closes brackets and quotes goes over them.
        ("$ '|' x", "'y", "$ ''y|x"),
        ("$ \"\"()\"|\"", "\"", "$ \"\"()\"\"|"),
        ("$ (|])", ")", "$ ()|])"),
        ("$ a|\"b", "x", "$ ax|\"b"),
        // It erases both of a pair, but no other.
        ("$ (|])", "\x7fab", "$ ab|])"),
        // Then the row stays unknown until nothing is under way.
        (
            "$ a  b|\u{fffd}\u{fffd}",
            "x\x1b[D\x1b[D\x1b[D\x1b[D\x1b[Dy",
            "$ y|  bx\u{fffd}",
        ),
    ] {
        let mut d = editing(before, 20);
        for key in keys.split_inclusive(|char| char != '\x1b' && char != '[') {
            d.keys(key);
        }
        assert_eq!(d.line(0), after, "{before:?} {keys:?}");
        // The peer decides on the cell of each key alone.
        assert!(d.predictor.waits());
        d.shown(d.typed);
        assert_eq!(d.shadow().cells, [], "{before:?} {keys:?}");
    }
    for pair in ["()", "[]", "{}", "<>", "\"\"", "''", "``"] {
        let (opening, closing) = pair.split_at(1);
        for (keys, after) in [(closing, format!("{pair}|")), ("\x7fab", "ab|".into())] {
            let mut d = editing(&format!("{opening}|{closing}"), 20);
            d.each(keys);
            assert_eq!(d.line(0), after, "{keys:?}");
        }
    }
    // Only what was typed is underlined.
    let mut d = editing("$ fo|o bar", 20);
    d.interval = 90;
    d.shown(d.typed);
    d.keys("x");
    let lines = d.shadow().cells.into_iter().map(|cell| cell.underline);
    assert_eq!(
        lines.collect::<Vec<_>>(),
        [true, false, false, false, false, false]
    );
    // A suggestion looks different and is typed over.
    let mut d = editing("$ fo|o bar", 20);
    for col in 4..10 {
        let char = d.page.text[usize::from(col)];
        d.page.set(at(0, col), char, 8);
    }
    d.keys("x");
    assert_eq!(d.line(0), "$ fox| bar");
    // Too wide a row for all to show, or with too many keys.
    for (cols, keys, after) in [
        (255, "x", "$ fox|o bar"),
        (255, "xy", "$ foxy|bar"),
        (256, "x", "$ fox| bar"),
    ] {
        let mut d = editing("$ fo|o bar", cols);
        d.each(keys);
        assert_eq!(d.line(0), after, "{cols} {keys}");
    }
}

#[test]
fn text_moves_only_while_the_row_is_as_the_keys_leave_it() {
    // The peer may be anywhere on the way.
    let mut d = editing("$ fo|o bar", 20);
    d.each("xyz");
    for (line, cursor) in [("$ foxo bar", 5), ("$ foxyzo bar", 7), ("$ foxyo bar", 6)] {
        d.page = Page::new(20, 3);
        d.page.print(line);
        d.page.cursor = at(0, cursor);
        d.shown(1);
        assert_eq!(d.line(0), "$ foxyz|o bar", "{line:?}");
    }
    d.shown(3);
    d.keys("!");
    assert_eq!(d.line(0), "$ foxyz!|o bar", "the last known row goes on");
    // This one types over.
    let mut d = editing("$ fo|o bar", 20);
    d.keys("x");
    assert_eq!(d.line(0), "$ fox|o bar");
    d.keys("y");
    d.page.set(at(0, 4), 'x', 0);
    d.page.cursor = at(0, 5);
    d.shown(1);
    assert_eq!(d.line(0), "$ foxy|bar");
    d.keys("z");
    assert_eq!(d.line(0), "$ foxyz|ar");
    // Nothing moves for a run that has yet to come true, or on another row.
    let mut d = editing("$ fo|o bar", 20);
    d.predictor.part();
    d.keys("x");
    assert_eq!((d.shadow().cells, d.shadow().cursor), (Vec::new(), None));
    let mut d = editing("$ fo|o bar", 20);
    d.each("x\ry");
    assert_eq!(
        (d.line(0), d.line(1)),
        ("$ fox|o bar".into(), String::new())
    );
}

/// Plays keys and screens. A screen is what changed on the row, with the cursor,
/// and how many of the keys it covers. Returns the row on display at the end.
fn play(d: &mut Desk, row: u16, steps: &[(&str, &str, u64)]) -> String {
    for (key, line, told) in steps {
        if !key.is_empty() {
            d.keys(key);
        }
        if let Some(cursor) = line.find('|') {
            d.page.text.truncate(usize::from(row) * 20);
            let text = line.replacen('|', "", 1);
            d.page.text.extend(format!("{text:20}").chars());
            d.page.text.resize(60, ' ');
            d.page.cursor = at(row, cursor as u16);
            d.shown(*told);
        }
    }
    d.line(row)
}

#[test]
fn a_row_moves_only_if_it_was_at_rest() {
    // A letter failed, so the guesses for those after it went with it. They
    // are still under way, and the row is about to change. With letters that
    // repeat it would look right for a moment.
    let mut d = Desk::new(20, 3);
    d.page.cursor = at(1, 0);
    let steps = [
        ("b", "", 0),
        ("a", "", 0),
        ("\x7f", "$ b|", 1),
        ("", "$ ba|", 1),
        ("a", "$ b|", 3),
        ("a", "", 0),
        ("a", "", 0),
        ("a", "$ baaa|", 5),
    ];
    assert_eq!(play(&mut d, 1, &steps), "$ baaaa|");

    // One key went nowhere, or so it was guessed.
    let mut d = Desk::new(20, 3);
    d.page.cursor = at(1, 0);
    let steps = [
        ("z", "", 0),
        ("a", "|aaab", 1),
        ("a", "", 0),
        (LEFT, "a|aaab", 2),
        ("\x7f", "aa|aaab", 3),
        (RIGHT, "", 0),
        ("a", "a|aaaab", 6),
        (RIGHT, "", 0),
        ("b", "aaa|aab", 10),
        ("b", "", 0),
        ("b", "", 0),
        ("a", "aaab|aab", 15),
        ("", "aaabbba|aab", 15),
    ];
    assert_eq!(play(&mut d, 1, &steps), "aaabbba|aab");

    // The editor had closed the bracket, and the key goes over that.
    let mut d = editing("$ (|)", 20);
    d.keys(")");
    d.page.cursor = at(0, 4);
    d.shown(1);
    assert_eq!(d.line(0), "$ ()|");

    // The cursor has left, so the row has all its keys. What was after them
    // went along to the next one.
    let mut d = editing("$ no|q", 20);
    d.each("q\r");
    d.page.set(at(1, 0), 'q', 0);
    d.page.cursor = at(1, 0);
    d.shown(1);
    assert_eq!((d.shadow().cells, d.line(0)), (Vec::new(), "$ noq".into()));
}

#[test]
fn a_row_that_a_return_made_is_known_once_it_follows_a_letter() {
    // Typed on before the return shows. The screens have it with so many of
    // the letters, and report so many. One program makes room for them, one
    // types over.
    for (screens, over, lines) in [
        ([(0, 0), (1, 1)], false, ["|bar baz", "xy|bar baz"]),
        ([(0, 0), (1, 1)], true, ["|bar baz", "xy|r baz"]),
        ([(1, 0), (2, 1)], false, ["x|bar baz", "xy|bar baz"]),
        ([(1, 0), (2, 1)], true, ["x|ar baz", "xy|r baz"]),
        // With the first letter there and reported, only the next one tells.
        ([(1, 1), (2, 1)], false, ["xy|ar baz", "xy|bar baz"]),
        ([(1, 1), (2, 1)], true, ["xy|r baz", "xy|r baz"]),
        // The same row again tells nothing.
        ([(1, 1), (1, 1)], true, ["xy|r baz", "xy|r baz"]),
    ] {
        let mut d = editing("$ foo| bar baz", 20);
        for (col, char) in (0..).zip("other text".chars()) {
            d.page.set(at(1, col), char, 0);
        }
        d.each("\rxy");
        for ((shown, told), line) in screens.into_iter().zip(lines) {
            d.page = Page::new(20, 3);
            d.page.print("$ foo");
            d.page.cursor = at(1, 0);
            d.page.print(&"xy"[..shown]);
            d.page.print(&"bar baz"[if over { shown } else { 0 }..]);
            d.page.cursor = at(1, shown as u16);
            d.shown(d.typed - 2 + told);
            assert_eq!(d.line(1), line, "{screens:?} {over}");
        }
        d.keys("z");
        let line = if over { "xyz| baz" } else { "xyz|bar baz" };
        assert_eq!(d.line(1), line, "{screens:?} {over}");
    }
    // An arrow or an erased letter under way: which letters the peer's row has
    // is not known, and none shows twice.
    let after = |key: &str, screens: [&str; 3]| {
        let mut d = editing("|foo", 20);
        d.keys("\r");
        let end = 4 + key.len() as u64;
        let steps = [
            ("x", "", 0),
            ("y", "", 0),
            (key, screens[0], 3),
            ("y", screens[1], end),
            ("y", screens[2], end + 1),
        ];
        play(&mut d, 1, &steps)
    };
    let screens = ["x|yfoo", "xy|yfoo", "xyy|yfoo"];
    assert_eq!(after(LEFT, screens), "xyy|yfoo");
    let screens = ["x|foo", "xy|foo", "xyy|foo"];
    assert_eq!(after("\x7f", screens), "xyy|foo");
    // Nor is it once they are covered: the first one went nowhere.
    let steps = [
        ("\r", "", 0),
        ("x", "", 0),
        (RIGHT, "", 0),
        (LEFT, "", 0),
        ("x", "x|x", 8),
        ("x", "xx|x", 9),
    ];
    assert_eq!(play(&mut Desk::new(20, 3), 1, &steps), "xxx|");
    // On the last row, the one before the return is not taken for the new one,
    // though it is the same but for the letter that is typed into it.
    let steps = [
        ("", "a|b", 0),
        ("\ra", "", 0),
        ("x", "", 0),
        ("b", "", 0),
        ("c", "a|b", 0),
        ("", "axb|", 3),
    ];
    assert_eq!(play(&mut Desk::new(20, 3), 2, &steps), "axbc|");
    // Only after a return is it known where the letters start. After this key
    // they do so one column before the guesses.
    let steps = [
        ("c", "$ c|", 1),
        ("\x01", "", 0),
        ("b", "", 0),
        ("b", "", 0),
        ("a", "$ b|c", 2),
        ("", "$ bb|c", 3),
    ];
    assert_eq!(play(&mut Desk::new(20, 3), 0, &steps), "$ bbba|");
}

#[test]
fn no_cell_is_asked_for_when_nothing_is_under_way() {
    let mut d = editing("$ fo|o bar", 20);
    d.keys("x");
    d.page.set(at(0, 4), 'x', 0);
    d.page.cursor = at(0, 5);
    d.shown(d.typed);
    assert!(!d.predictor.waits());
    // Any cell would be out of bounds.
    d.page.text.clear();
    d.page.style.clear();
    d.shown(d.typed);
    assert_eq!(d.shadow().cells, []);
}

/// The same page, but no text looks like the one before it, so none moves.
struct Apart<'a>(&'a Page);

impl Screen for Apart<'_> {
    type Style = u8;
    fn grid(&self) -> Grid {
        self.0.grid
    }
    fn cursor(&self) -> Position {
        self.0.cursor
    }
    fn pen(&self) -> u8 {
        u8::MAX
    }
    fn cell(&self, at: Position) -> (Glyph, u8) {
        (self.0.cell(at).0, at.col as u8)
    }
}

/// Reproducible choices.
struct Chance(u64);

impl Chance {
    fn below(&mut self, limit: u64) -> u64 {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut mixed = self.0;
        mixed = (mixed ^ (mixed >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        mixed = (mixed ^ (mixed >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        (mixed ^ (mixed >> 31)) % limit
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Program {
    Echo,
    /// Never shows a key.
    Silent,
    /// Asks for a password after each command.
    Password,
    /// Works on each key for a while.
    Slow,
    /// Closes a bracket or a quote that is opened, goes over it when it is
    /// typed, and erases both of an empty pair.
    Pair,
    /// Has lines of text, and splits one at a return.
    Split,
}

/// What a user writes. Letters come back while the one before is under way.
/// None is in the prompt.
const WORDS: &str = "the green tree needs less water. see all of the little bottles at the end of the \
                     street, tell banana sellers to look here. she sells sea shells; docker --detach ";

/// A line editor that makes room for what is typed.
struct Editor {
    page: Page,
    program: Program,
    /// Where the line begins.
    start: Position,
    end: Position,
    secret: bool,
    /// How many letters the user has. None stands for words.
    letters: u8,
    pastes: bool,
}

impl Editor {
    const HOME: &str = "\x01";

    fn new(program: Program, letters: u8, pastes: bool) -> Self {
        let mut page = Page::new(24, 16);
        if program == Program::Split {
            for row in 0..16 {
                page.cursor = at(row, 0);
                page.print(&format!("{row} 0123 4567"));
                page.cursor = at(row, 0);
            }
            page.cursor = at(0, 0);
        } else {
            page.print("$ ");
        }
        Self {
            start: page.cursor,
            end: match program {
                Program::Split => at(0, 11),
                _ => page.cursor,
            },
            page,
            program,
            secret: false,
            letters,
            pastes,
        }
    }

    fn press(&mut self, key: &str) {
        if key.starts_with('#') && key.len() > 1 {
            let shows = key.trim_end_matches("\x1bP").chars();
            return shows.for_each(|char| self.press(&char.to_string()));
        }
        if key == "\r" && self.program == Program::Split {
            let (row, col) = (self.page.cursor.row, self.page.cursor.col);
            let next = self.page.index(at(row + 1, 0));
            // The rows below move down, and the rest of this one after it.
            let text = &mut self.page.text;
            text[next..].rotate_right(24);
            text[next..next + 24].fill(' ');
            let split = usize::from(24 - col);
            text[next - split..next + 24].rotate_right(split);
            self.start = at(row + 1, 0);
            self.end = at(row + 1, self.end.col - col);
            self.page.cursor = self.start;
            return;
        }
        if key == "\r" {
            let row = self.page.cursor.row.max(self.end.row) + 1;
            self.page.cursor = at(row, 0);
            self.secret = self.program == Program::Password && !self.secret;
            // No key is in the prompt. A letter pressed before a prompt that
            // begins with it may show: that is known.
            self.page.print(if self.secret { "?: " } else { "$ " });
            self.start = self.page.cursor;
            self.end = self.start;
            return;
        }
        if self.secret || self.program == Program::Silent {
            return;
        }
        match key {
            Self::HOME => self.page.cursor = self.start,
            // At either end of the line they do nothing.
            LEFT | "\x7f" if self.page.cursor == self.start => {}
            RIGHT if self.page.cursor == self.end => {}
            LEFT => self.page.cursor.col -= 1,
            RIGHT => self.page.cursor.col += 1,
            ")" | "\"" if key.starts_with(self.page.text[self.page.index(self.page.cursor)]) => {
                self.page.cursor.col += 1;
            }
            "(" | "\"" => {
                self.press("a");
                self.press("a");
                self.page.cursor.col -= 2;
                self.page.print(key);
                let closing = if key == "(" { ')' } else { '"' };
                self.page.set(self.page.cursor, closing, 0);
            }
            "\x7f" => {
                self.page.cursor.col -= 1;
                let at = self.page.index(self.page.cursor);
                let around = (self.page.text[at], self.page.text[at + 1]);
                let pair = matches!(around, ('(', ')') | ('"', '"'));
                for _ in 0..=usize::from(pair && self.program == Program::Pair) {
                    let end = self.page.index(self.end);
                    self.page.text[at..end].rotate_left(1);
                    self.end.col -= 1;
                    self.page.set(self.end, ' ', 0);
                }
            }
            text => {
                let (at, end) = (self.page.index(self.page.cursor), self.page.index(self.end));
                self.page.text[at..=end].rotate_right(1);
                self.page.print(text);
                self.end.col += 1;
                self.end = self.end.max(self.page.cursor);
                if at == end {
                    self.end = self.page.cursor;
                }
            }
        }
    }

    /// The next key: one whose effect the rules can know, or one that they
    /// treat as unknown.
    fn choose(&self, chance: &mut Chance, letter: &mut u8) -> String {
        let hidden = self.secret || self.program == Program::Silent;
        let cursor = self.page.cursor;
        let last = self.page.grid.rows - 4;
        // Text that wraps is only typed and erased at its end.
        let single = self.end.row == self.start.row;
        let few = (1..26).contains(&self.letters);
        let pairs = self.program == Program::Pair && self.end.col < 20;
        let inside = cursor < self.end || self.program == Program::Split;
        let full = self.end.row > self.start.row + 1 || inside && self.end.col > 21;
        match chance.below(100) {
            0..10 if !hidden && (few || cursor > self.start) && cursor.col > 0 => "\x7f".into(),
            10..18 if !hidden && single && (few || cursor > self.start) => LEFT.into(),
            18..24 if !hidden && single && (few || cursor < self.end) => RIGHT.into(),
            24..26 if !hidden && single => Self::HOME.into(),
            26..32 if cursor.row < last => "\r".into(),
            _ if full && !hidden && cursor < self.end => RIGHT.into(),
            _ if full && !hidden && cursor.col > 0 => "\x7f".into(),
            32..40 if few && !hidden && !full => " ".into(),
            40..50 if pairs => "(".into(),
            50..60 if pairs => ")".into(),
            60..72 if pairs => "\"".into(),
            // Text that is pasted, of characters that no key has. It may end
            // within a sequence.
            95.. if self.pastes && !full && self.end.col < 14 => {
                let text = &"#% &#%"[..2 + chance.below(5) as usize];
                format!("{text}{}", ["", "\x1bP"][chance.below(2) as usize])
            }
            _ if self.letters == 0 => {
                *letter = (*letter + 1) % WORDS.len() as u8;
                let key = &WORDS[usize::from(*letter)..][..1];
                if hidden {
                    key.to_uppercase()
                } else {
                    key.into()
                }
            }
            _ => {
                // With all of them none comes back soon to match by chance.
                let few = few && chance.below(2) == 0;
                *letter = (*letter + 1 + u8::from(few)) % self.letters;
                let first = if hidden { b'A' } else { b'a' };
                char::from(first + *letter).into()
            }
        }
    }
}

/// Shown when a run fails.
struct Trace(String, Vec<String>);

impl Drop for Trace {
    fn drop(&mut self) {
        if std::thread::panicking() {
            eprintln!("{}\n{}", self.0, self.1.join("\n"));
        }
    }
}

struct Press {
    at: u64,
    key: String,
    /// Its run, and whether the rules start a new one on its account.
    run: u64,
    ends: bool,
    /// Its position in the input.
    end: u64,
    /// When the peer has it, and when the program has dealt with it.
    taken: u64,
    done: u64,
}

impl Press {
    fn pasted(&self) -> bool {
        self.key.starts_with('#')
    }

    fn letter(&self) -> bool {
        let first = self.key.as_bytes()[0];
        first.is_ascii_graphic() && !first.is_ascii_uppercase() && !self.pasted()
    }
}

/// Runs one session. Returns how many keys had to show at once, since one of
/// their run did, how many of them did not, how many frames were looked at as
/// a whole, in how many the keys were over the text, and how many keys after a
/// paste and a pause had to show since the one before them came true. Then, of
/// the frames with no text after the cursor, those that no key leads to, and of
/// all letters, those that showed at once.
fn session(program: Program, letters: u8, pastes: bool, seed: u64) -> [usize; 8] {
    const KEYS: usize = 120;
    let mut chance = Chance(seed);
    let delay = [5, 25, 60, 150, 400][chance.below(5) as usize];
    let loss = [0, 5, 25][chance.below(3) as usize];
    let interval = delay.clamp(20, 250);
    // Brackets that close and arrows that go nowhere put the guessed cursor in
    // another column, and few letters may come true there by chance.
    let astray = (1..26).contains(&letters) || program == Program::Pair;
    let mut trace = Trace(
        format!(
            "{program:?} with {letters} letters, pastes {pastes}, seed {seed}: \
             {delay} ms each way, {loss}% lost"
        ),
        Vec::new(),
    );

    // What the user presses, and the screen after each key.
    let mut editor = Editor::new(program, letters, pastes);
    let mut ideal = vec![editor.page.clone()];
    let mut keys = Vec::new();
    let (mut now, mut letter, mut run, mut end) = (0, 0, 0, 0);
    let (mut taken, mut done, mut pauses) = (0, 0, 0);
    for _ in 0..KEYS {
        now += match chance.below(20) {
            _ if pauses > 0 => 3_000,
            0 => 1_500,
            1..6 => chance.below(10),
            _ => 40 + chance.below(200),
        };
        let key = editor.choose(&mut chance, &mut letter);
        let wraps = editor.page.cursor.col == 23 && key.as_bytes()[0].is_ascii_alphabetic();
        let pasted = key.starts_with('#');
        pauses = if pasted {
            2 * chance.below(2)
        } else {
            u64::saturating_sub(pauses, 1)
        };
        let ends = wraps || pasted || key == "\r" || key == Editor::HOME;
        run += u64::from(ends);
        let mut arrival = now + delay;
        while chance.below(100) < loss {
            arrival += interval + delay;
        }
        taken = arrival.max(taken);
        let work = if program == Program::Slow {
            chance.below(200)
        } else {
            0
        };
        done = (taken + work).max(done);
        end += key.len() as u64;
        editor.press(&key);
        keys.push(Press {
            at: now,
            key,
            run,
            ends,
            end,
            taken,
            done,
        });
        run += u64::from(wraps || pasted);
        ideal.push(editor.page.clone());
    }

    let tallies: Vec<_> = ideal.iter().map(Page::tally).collect();
    let mut predictor = Predictor::<u8>::default();
    let mut plain = Predictor::<u8>::default();
    let mut flight = VecDeque::new();
    let (mut typed, mut sent) = (0, None);
    // How many keys the peer's screen on display shows, and reports.
    let (mut seen, mut told) = (0, 0);
    // The last run with a letter that came true, and what the counts are.
    let mut proven = None;
    // Whether a key of the present run has shown before its answer.
    let mut trusted = false;
    let mut counts = [0; 8];
    // The last key was typed with nothing under way, at the end of the line.
    let mut alone = false;
    predictor.shown(0, interval, ms(0), &ideal[0]);
    plain.shown(0, interval, ms(0), &Apart(&ideal[0]));
    for now in 0..done + 5_000 {
        let mut frame = false;
        let mut pressed = false;
        let mut again = false;
        if now % interval == 0 {
            let shows = keys.partition_point(|key| key.done <= now);
            let report = keys.partition_point(|key| key.taken + 50 <= now);
            if sent != Some((shows, report)) && chance.below(100) >= loss {
                sent = Some((shows, report));
                flight.push_back((now + delay, shows, report));
            }
        }
        while let Some((_, shows, report)) = flight.pop_front_if(|screen| screen.0 <= now) {
            (seen, told) = (shows, report);
            let covered = told.checked_sub(1).map_or(0, |last: usize| keys[last].end);
            predictor.shown(covered, interval, ms(now), &ideal[seen]);
            plain.shown(covered, interval, ms(now), &Apart(&ideal[seen]));
            proven = keys[..told]
                .iter()
                .rfind(|key| key.letter())
                .map(|key| key.run)
                .max(proven);
            trace.1.push(format!("{now}: shows {seen}, reports {told}"));
            frame = true;
        }
        while let Some(press) = keys.get(typed).filter(|press| press.at == now) {
            let (key, end, page) = (press.key.as_bytes(), press.end, &ideal[seen]);
            if press.pasted() {
                predictor.pasted(key, end, ms(now), page);
                plain.pasted(key, end, ms(now), &Apart(page));
            } else {
                predictor.typed(key, end, ms(now), page);
                plain.typed(key, end, ms(now), &Apart(page));
            }
            // One that came true at rest is enough for the next to show.
            let (rests, before) = (told == typed, &ideal[typed]);
            let plain = press.key.as_bytes()[0].is_ascii_lowercase();
            let letter = plain && !press.ends && before.text != ideal[typed + 1].text;
            again = rests && letter && alone;
            alone = rests && letter && before.line(before.cursor.row).ends_with('|');
            typed += 1;
            trusted &= !press.ends;
            trace.1.push(format!("{now}: key {typed} {:?}", press.key));
            (frame, pressed) = (true, true);
        }
        if predictor.due().is_some_and(|due| due <= ms(now)) {
            predictor.expire(ms(now));
            plain.expire(ms(now));
            frame = true;
        }
        if !frame {
            continue;
        }

        let shadow = predictor.shadow(&ideal[seen]);
        let display = ideal[seen].with(&shadow);
        let known =
            |count: usize| count > 0 && proven.is_some_and(|run| keys[count - 1].run <= run);
        // All that shows is a key under way, of a run that has come true, or
        // text of the same row. With the cursor astray, it wraps at another key.
        let pending = |cell: &ShadowCell<u8>| {
            let Some(char) = cell.text else { return true };
            let key =
                |index: usize| (astray || known(index + 1)) && keys[index].key == char.to_string();
            (told..typed).any(key) || ideal[seen].line(cell.at.row).contains(char)
        };
        assert!(shadow.cells.iter().all(pending), "{now}: {shadow:?}");
        // It is the peer's screen, or what that will be after a later key. Not
        // always: a letter may come true by chance where another was erased,
        // and where the row was not known the keys are over its text.
        if !keys[told..typed].iter().any(|key| key.ends) {
            let matches =
                |count: usize| ideal[count].text == display.text && (count == seen || known(count));
            let leads = |count: usize| known(count) && Some(ideal[count].cursor) == shadow.cursor;
            let right = (seen..=typed).any(matches)
                && (shadow.cursor.is_none() || (told..=typed).any(leads));
            counts[2] += 1;
            counts[3] += usize::from(!right);
            let last = |page: &Page| page.line(page.cursor.row).ends_with('|');
            let led = ideal[seen..=typed]
                .iter()
                .any(|page| page.text == display.text);
            counts[5] += usize::from(!led && ideal[seen..=typed].iter().all(last));
        }
        // Moving text never makes more characters than the keys can, nor more
        // of one, unless the guesses alone do. With the cursor astray it is not
        // the right one that goes, but still no more, unless the peer goes over
        // a bracket there. A slow program is left out: it has yet to do what the
        // peer covers, and nothing tells.
        let chars = if astray { 0..1 } else { 0..128 };
        let extra = |page: &Page| {
            let most = |char: usize| tallies[seen..=typed].iter().map(move |tally| tally[char]);
            let tally = page.tally();
            (chars.clone()).any(|char| Some(tally[char]) > most(char).max())
        };
        let covering = || ideal[seen].with(&plain.shadow(&Apart(&ideal[seen])));
        let over = display.cursor != ideal[typed].cursor
            && keys[told..typed]
                .iter()
                .any(|key| [")", "\""].contains(&&*key.key));
        let more = program != Program::Slow && !over && extra(&display) && !extra(&covering());
        assert!(!more, "{now}: {shadow:?}");
        let secret =
            |cell: &ShadowCell<u8>| cell.text.is_some_and(|char| char.is_ascii_uppercase());
        assert!(!shadow.cells.iter().any(secret), "{now}: {shadow:?}");
        // Nothing that was pasted is there before the peer has it.
        let (here, there) = (display.tally(), ideal[seen].tally());
        let early = |char: char| here[char as usize] > there[char as usize];
        assert!(!"#%&".contains(early), "{now}: {shadow:?}");
        if program == Program::Silent {
            assert_eq!((shadow.cursor, shadow.cells.len()), (None, 0), "{now}");
        }
        if pressed && trusted && interval > 30 {
            counts[0] += 1;
            counts[1] += usize::from(display.text != ideal[typed].text);
        }
        if pressed && interval > 30 && keys[typed - 1].letter() {
            counts[6] += 1;
            counts[7] += usize::from(display.text == ideal[typed].text && !shadow.cells.is_empty());
        }
        if again && interval > 30 && program != Program::Slow {
            counts[4] += usize::from(keys[..typed].iter().any(Press::pasted));
            let row = ideal[typed].cursor.row;
            assert_eq!(display.line(row), ideal[typed].line(row), "{now}");
        }
        trusted |= !shadow.cells.is_empty() && !keys[told..typed].iter().any(|key| key.ends);
    }
    let shadow = predictor.shadow(&ideal[seen]);
    assert_eq!((seen, told), (KEYS, KEYS));
    assert_eq!((shadow.cursor, shadow.cells.len()), (None, 0));
    counts
}

#[test]
fn a_session_shows_the_screen_or_what_a_proven_run_makes_of_it() {
    for program in [
        Program::Echo,
        Program::Silent,
        Program::Password,
        Program::Slow,
        Program::Pair,
        Program::Split,
    ] {
        // All letters in turn, then words.
        for (letters, pastes) in [(26, false), (26, true), (0, false), (0, true)] {
            let mut counts = [0; 8];
            for seed in 0..64 {
                for (sum, count) in counts
                    .iter_mut()
                    .zip(session(program, letters, pastes, seed))
                {
                    *sum += count;
                }
                if letters > 0 {
                    session(program, 2, pastes, seed);
                }
            }
            println!("{program:?} {letters} {pastes}: {counts:?}");
            let [expected, late, frames, over, again, wrong, typed, early] = counts;
            assert_eq!(expected == 0, program == Program::Silent);
            if matches!(program, Program::Echo | Program::Password) {
                assert!(wrong == 0 && early * 4 > typed);
                assert!(again > if letters > 0 { 10 } else { 5 } || !pastes);
            }
            // Arrows and erased letters soon after a return leave a row unknown,
            // and so does a paste. Keys within it are over its text until a pause.
            let (late, over) = match (program, letters, pastes) {
                (Program::Slow | Program::Pair, ..) => continue,
                (Program::Split, ..) => (late * 7, over * 25),
                (_, 0, _) => (late * 8, over * 50),
                (_, _, true) => (late * 15, over * 50),
                (_, _, false) => (late * 25, over * 50),
            };
            assert!(late <= expected && over <= frames);
        }
    }
}

/// When each key is there. One end sends what it has at most once per
/// `interval`, and one of its packets comes later.
fn arrive(times: &[u64], interval: u64, delay: u64, late: Option<usize>) -> Vec<u64> {
    let (mut there, mut last, mut packet) = (Vec::new(), 0, 0);
    while let Some(first) = times.get(there.len()) {
        last = (first + 8).max(last + interval);
        let more = if late == Some(packet) {
            2 * delay + 100
        } else {
            0
        };
        let at = there.last().copied().unwrap_or(0).max(last + delay + more);
        there.resize(times.partition_point(|time| *time <= last), at);
        packet += 1;
    }
    there
}

/// Words are typed at a steady pace, at rest or after a key that took the
/// cursor to the end of the line. Returns whether some showed in the wrong
/// place, how many letters there were, and how many of them showed at once.
fn steady(keys: &str, gap: u64, delay: u64, late: Option<usize>) -> [usize; 3] {
    let interval = delay.clamp(20, 250);
    let mut page = Page::new(80, 3);
    page.print("some text that was here");
    let mut ideal = vec![page.clone()];
    let jumps = keys.starts_with('\x05');
    if jumps {
        ideal[0].cursor.col = 5;
        ideal.push(page.clone());
    }
    for char in keys.trim_start_matches('\x05').chars() {
        page.print(&char.to_string());
        ideal.push(page.clone());
    }
    let times: Vec<_> = (0..).step_by(gap as usize).take(keys.len()).collect();
    let there = arrive(&times, interval, delay, late);
    let mut predictor = Predictor::<u8>::default();
    predictor.shown(0, interval, ms(0), &ideal[0]);
    let (mut flight, mut sent, mut last) = (VecDeque::new(), (0, 0), 0);
    let (mut typed, mut seen) = (0, 0);
    let mut counts = [0, keys.len() - usize::from(jumps), 0];
    for now in 0..there[keys.len() - 1] + 1_500 {
        let shows = there.partition_point(|time| *time <= now);
        let report = there.partition_point(|time| time + 50 <= now);
        if sent != (shows, report) && now >= last + interval {
            (sent, last) = ((shows, report), now);
            flight.push_back((now + delay, shows, report));
        }
        while let Some((_, shows, report)) = flight.pop_front_if(|screen| screen.0 <= now) {
            seen = shows;
            predictor.shown(report as u64, interval, ms(now), &ideal[seen]);
        }
        let key = times.get(typed) == Some(&now);
        if key {
            let bytes = &keys.as_bytes()[typed..][..1];
            typed += 1;
            predictor.typed(bytes, typed as u64, ms(now), &ideal[seen]);
        }
        let shadow = predictor.shadow(&ideal[seen]);
        let display = ideal[seen].with(&shadow);
        let right = |page: &Page| page.text == display.text;
        counts[0] |= usize::from(!ideal[seen..=typed].iter().any(right));
        counts[2] += usize::from(key && !shadow.cells.is_empty() && right(&ideal[typed]));
    }
    counts
}

#[test]
fn words_after_a_jump_show_in_their_place_or_not_at_all() {
    // After the jump each guess is as many columns before its place as keys are
    // under way, so the time of every key matters.
    for jump in ["", "\x05"] {
        let (mut runs, mut counts) = (0, [0; 3]);
        for words in WORDS.as_bytes().chunks(25) {
            let keys = format!("{jump}{}", str::from_utf8(words).unwrap());
            for (delay, gap) in [50, 150]
                .iter()
                .flat_map(|d| (50..150).step_by(9).map(move |g| (*d, g)))
            {
                for late in [None, Some(0), Some(1)] {
                    runs += 1;
                    let run = steady(&keys, gap, delay, late);
                    counts
                        .iter_mut()
                        .zip(run)
                        .for_each(|(sum, count)| *sum += count);
                }
            }
        }
        println!("{jump:?}, {runs} runs: {counts:?}");
        let [wrong, letters, early] = counts;
        assert_eq!(wrong, 0, "{runs}");
        // At rest nothing may take longer than it has to.
        assert!(
            !jump.is_empty() || early * 100 > letters * 60,
            "{early} {letters}"
        );
    }
}
