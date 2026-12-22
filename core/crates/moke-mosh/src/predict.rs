// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Guesses what a key will do to the screen, so that it can show before the
//! peer answers.
//!
//! Most programs either echo a key at the cursor or show nothing. Every key is
//! guessed to echo, but a guess stays hidden until one of the same run has come
//! true on the peer's screen. A run ends at each key after which the program
//! may treat input in another way, so the first keys of a line, or of a
//! password, are never taken for granted.
//!
//! A guess covers one cell. What is to the right of the cursor stays where it
//! is until the peer moves it. This is a heuristic: the protocol does not say
//! whether a program echoes.

use crate::Grid;
use std::collections::VecDeque;
use std::time::Duration;
use zeroize::Zeroizing;

/// Guesses waiting for an answer. More of them drop all.
const LIMIT: usize = 256;
/// Earlier contents remembered for a cell. One more stands for anything.
const EARLIER: usize = 4;
/// An answer that takes this long is late.
const LATE_AFTER: Duration = Duration::from_millis(250);
/// With no answer for this long the connection has stalled.
const STALL_AFTER: Duration = Duration::from_secs(5);
/// Pause between two prompt answers that count.
const CALM: Duration = Duration::from_millis(150);
/// Prompt answers it takes to forget a late one, and a stall.
const LATE: u8 = 10;
const STALL: u8 = 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Position {
    pub row: u16,
    pub col: u16,
}

/// What a cell of the peer's screen holds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Glyph {
    /// Nothing, or a space.
    Blank,
    /// One character in one column.
    Char(char),
    /// Half of a wide glyph, or more than one character.
    Other,
}

/// The screen as the peer sent it, without any guess.
pub trait Screen {
    type Style: Copy;
    fn grid(&self) -> Grid;
    fn cursor(&self) -> Position;
    /// The style of what the program prints next.
    fn pen(&self) -> Self::Style;
    /// Asked only for positions within the grid.
    fn cell(&self, at: Position) -> (Glyph, Self::Style);
}

/// One cell to draw in place of the peer's.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ShadowCell<S> {
    pub at: Position,
    /// Nothing shows a blank.
    pub text: Option<char>,
    pub style: S,
    /// Tell the user that the peer has not confirmed it.
    pub underline: bool,
}

/// Where the display differs from the peer's screen.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Shadow<S> {
    pub cursor: Option<Position>,
    /// By row, then column, each position once.
    pub cells: Vec<ShadowCell<S>>,
}

struct Guess<S> {
    at: Position,
    /// The guessed character, then what the cell may have shown before, filled
    /// up with spaces. A guessed space is never evidence, and never wrong. The
    /// length is fixed, so that nothing stays behind when a guess is moved.
    chars: Zeroizing<Vec<char>>,
    style: S,
    run: u64,
    /// A screen that covers this position decides.
    end: u64,
    made: Duration,
}

struct Cursor {
    at: Position,
    run: u64,
    end: u64,
}

#[derive(Clone, Copy, PartialEq)]
enum Key {
    Char(char),
    Left,
    Right,
    Other,
}

/// How far the keys are within a control sequence.
#[derive(Clone, Copy, PartialEq)]
enum Sequence {
    Outside,
    Escape,
    /// One more character ends it.
    Last,
    Bracket,
    Parameters,
    Text,
}

/// Positions count the bytes of all input since the session began, whoever
/// wrote it. Times are of one monotonic clock. Nothing here fails: what cannot
/// be guessed is not shown.
pub struct Predictor<S> {
    grid: Grid,
    /// In the order of the keys, so `run`, `end` and `made` never decrease.
    cells: VecDeque<Guess<S>>,
    /// The last position of each run, in the same order.
    cursors: Vec<Cursor>,
    /// The position of the last typed byte.
    last: u64,
    sequence: Sequence,
    run: u64,
    /// Guesses up to this run show.
    proven: u64,
    slow: bool,
    underline: bool,
    /// Above zero while the peer has lately been late to answer.
    late: u8,
    /// When the next prompt answer counts.
    calm: Duration,
}

impl<S> Default for Predictor<S> {
    fn default() -> Self {
        Self {
            grid: Grid { cols: 0, rows: 0 },
            cells: VecDeque::new(),
            cursors: Vec::new(),
            last: 0,
            sequence: Sequence::Outside,
            run: 1,
            proven: 0,
            slow: false,
            underline: false,
            late: 0,
            calm: Duration::ZERO,
        }
    }
}

impl<S: Copy> Predictor<S> {
    /// Typed bytes are leaving. The last of them has the position `end`.
    pub fn typed(
        &mut self,
        bytes: &[u8],
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        self.fit(screen.grid());
        self.last = end;
        let Ok(chars) = std::str::from_utf8(bytes) else {
            return self.part();
        };
        for char in chars.chars() {
            let Some(key) = self.decode(char) else {
                continue;
            };
            let from = self.cursors.last().map_or(screen.cursor(), |c| c.at);
            if !self.within(from) {
                self.part();
                continue;
            }
            let beside = |col| Position { col, ..from };
            let left = from.col.checked_sub(1).map(beside);
            let right = (from.col + 1 < self.grid.cols).then(|| beside(from.col + 1));
            match key {
                Key::Char('\r') => {
                    self.part();
                    self.descend(from, end, now, screen);
                }
                Key::Char('\x7f') | Key::Left | Key::Right => {
                    let to = if key == Key::Right { right } else { left };
                    if let Some(to) = to {
                        let over = from.min(to);
                        if self.guess(over).is_none() && screen.cell(over).0 == Glyph::Other {
                            self.part();
                            continue;
                        }
                        if key == Key::Char('\x7f') {
                            self.put(to, ' ', from, end, now, screen);
                        }
                        self.go(to, end);
                    } else if self.cursors.last().is_none_or(|c| c.run != self.run) {
                        // To stay is a guess as well.
                        self.go(from, end);
                    }
                }
                Key::Char(char) if narrow(char) => {
                    if let Some(right) = right {
                        self.put(from, char, from, end, now, screen);
                        self.go(right, end);
                    } else {
                        // Programs differ in when they wrap.
                        self.part();
                        self.put(from, char, from, end, now, screen);
                        self.part();
                        self.descend(from, end, now, screen);
                    }
                }
                _ => self.part(),
            }
        }
    }

    /// Something happened after which the program may treat keys in another
    /// way: the pointer, scrolling, a switch to another pane. The next keys
    /// have to prove themselves again.
    pub fn part(&mut self) {
        self.run += 1;
    }

    /// Drop every guess: input that is not from keys, a new size, a reset or
    /// the end of the session.
    pub fn clear(&mut self) {
        self.cells.clear();
        self.cursors.clear();
        self.part();
    }

    /// The display now has a screen of the peer that covers the input up to
    /// `echoed`. It may already show the effect of any number of later bytes.
    pub fn shown(
        &mut self,
        echoed: u64,
        interval_ms: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        self.fit(screen.grid());
        let split = self.cells.partition_point(|guess| guess.end <= echoed);
        let mut decided: Vec<_> = self.cells.drain(..split).collect();
        // Of several that come true in a row, the nearest gives the style.
        decided.sort_unstable_by_key(|guess| guess.at);
        let mut failed = u64::MAX;
        for guess in decided {
            let char = guess.chars[0];
            if char == ' ' || guess.run >= failed {
                continue;
            }
            let (glyph, style) = screen.cell(guess.at);
            if glyph != Glyph::Char(char) {
                // What is not decided yet is of this run or later ones.
                self.clear();
                if guess.run <= self.proven {
                    break;
                }
                failed = guess.run;
                // Where to go on until the keys under way are covered. With
                // none of them it goes below.
                self.go(screen.cursor(), self.last);
            } else if guess.chars[1 + EARLIER] == ' ' && !guess.chars[1..].contains(&char) {
                self.proven = self.proven.max(guess.run);
                for later in &mut self.cells {
                    if later.at.row == guess.at.row && later.at.col > guess.at.col {
                        later.style = style;
                    }
                }
                let prompt = now.saturating_sub(guess.made) < LATE_AFTER;
                if self.late > 0 && prompt && now >= self.calm {
                    self.late -= 1;
                    self.calm = now.saturating_add(CALM);
                }
            }
        }
        // A cell that matched by chance is found out here.
        if let Some(last) = self.cursors.last()
            && last.end <= echoed
            && last.at != screen.cursor()
        {
            self.clear();
        }
        self.cursors.retain(|cursor| cursor.end > echoed);

        // A guess on display does not go away because the connection got fast.
        self.slow = interval_ms > 30 || self.slow && (interval_ms > 20 || self.waits());
        self.underline = interval_ms > 80 || self.underline && interval_ms > 50;
        self.expire(now);
    }

    /// Whether anything is left for a screen to decide. If not, `shown` and
    /// `shadow` ask for no cell of it.
    pub fn waits(&self) -> bool {
        !(self.cells.is_empty() && self.cursors.is_empty())
    }

    /// The time from `due` has come. The next one is later.
    pub fn expire(&mut self, now: Duration) {
        let Some(oldest) = self.cells.front() else {
            return;
        };
        let age = now.saturating_sub(oldest.made);
        if age >= STALL_AFTER {
            self.late = STALL;
        } else if age >= LATE_AFTER {
            self.late = self.late.max(LATE);
        }
    }

    /// When the shadow may change although nothing else happens.
    pub fn due(&self) -> Option<Duration> {
        let wait = match self.late {
            ..LATE => LATE_AFTER,
            LATE..STALL => STALL_AFTER,
            _ => return None,
        };
        self.cells.front()?.made.checked_add(wait)
    }

    /// What to draw over `screen`, the one last given to `typed` or `shown`.
    pub fn shadow(&self, screen: &impl Screen<Style = S>) -> Shadow<S> {
        let mut shadow = Shadow {
            cursor: None,
            cells: Vec::new(),
        };
        if !(self.slow || self.late > 0) || self.grid != screen.grid() {
            return shadow;
        }
        for guess in self.cells.iter().filter(|g| g.run <= self.proven) {
            let text = Some(guess.chars[0]).filter(|char| *char != ' ');
            if screen.cell(guess.at).0 != text.map_or(Glyph::Blank, Glyph::Char) {
                shadow.cells.push(ShadowCell {
                    at: guess.at,
                    text,
                    style: guess.style,
                    underline: self.underline || self.late > LATE,
                });
            }
        }
        shadow.cells.sort_unstable_by_key(|cell| cell.at);
        shadow.cursor = self
            .cursors
            .iter()
            .rfind(|cursor| cursor.run <= self.proven)
            .map(|cursor| cursor.at)
            .filter(|at| *at != screen.cursor());
        shadow
    }

    fn fit(&mut self, grid: Grid) {
        if self.grid != grid {
            self.clear();
            self.grid = grid;
        }
    }

    fn within(&self, at: Position) -> bool {
        at.row < self.grid.rows && at.col < self.grid.cols
    }

    fn guess(&self, at: Position) -> Option<usize> {
        self.cells.iter().position(|guess| guess.at == at)
    }

    /// Follows sequences from one write to the next. None within one.
    fn decode(&mut self, char: char) -> Option<Key> {
        use Sequence::*;
        let (next, key) = match (self.sequence, char) {
            // One that is broken off was not an arrow.
            (now, '\x1b') => (Escape, (now != Outside).then_some(Key::Other)),
            (_, '\x18' | '\x1a') | (Text, '\x07') => (Outside, Some(Key::Other)),
            (Outside, _) => (Outside, Some(Key::Char(char))),
            (Text, _) => (Text, None),
            // Control characters act at once and do not end it.
            (now, '\r') => (now, Some(Key::Char('\r'))),
            (now, _) if char.is_ascii_control() => (now, Some(Key::Other)),
            (Escape, 'O' | '[') => (Bracket, None),
            (Escape, 'P' | 'X' | ']' | '^' | '_') => (Text, None),
            (Escape | Last, ' '..='/') => (Last, None),
            (Bracket, 'C') => (Outside, Some(Key::Right)),
            (Bracket, 'D') => (Outside, Some(Key::Left)),
            (Escape | Last, _) | (_, '@'..='~') => (Outside, Some(Key::Other)),
            (Bracket | Parameters, _) => (Parameters, None),
        };
        self.sequence = next;
        key
    }

    /// The only place that says what a key does to the cells of a row. `from`
    /// is the cell under the cursor.
    fn put(
        &mut self,
        at: Position,
        char: char,
        from: Position,
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        let look = |at| match self.guess(at) {
            Some(index) => self.cells[index].style,
            None => screen.cell(at).1,
        };
        let style = match at.col.checked_sub(1) {
            // An erased cell looks like the one after it.
            _ if at != from => look(from),
            Some(col) => look(Position { col, ..at }),
            None => screen.pen(),
        };
        let under = self.guess(from).map_or(' ', |i| self.cells[i].chars[0]);
        let mut chars = match self.guess(at).and_then(|index| self.cells.remove(index)) {
            Some(guess) => guess.chars,
            None => Zeroizing::new(vec![' '; 2 + EARLIER]),
        };
        let present = |at| match self.within(at).then(|| screen.cell(at).0) {
            Some(Glyph::Char(char)) => char,
            _ => ' ',
        };
        // The peer may erase at the cursor it shows, which is elsewhere while
        // arrows are under way.
        let shown = if at == from { at } else { screen.cursor() };
        for before in [chars[0], under, present(at), present(from), present(shown)] {
            let mut places = chars[1..].iter_mut();
            if let Some(place) = places.find(|place| **place == ' ' || **place == before) {
                *place = before;
            }
        }
        chars[0] = char;
        self.cells.push_back(Guess {
            at,
            chars,
            style,
            run: self.run,
            end,
            made: now,
        });
    }

    /// To the start of the next row. The last one stays in place: scrolling is
    /// not guessed, but nothing guessed there before holds any more.
    fn descend(
        &mut self,
        from: Position,
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        let row = (from.row + 1).min(self.grid.rows - 1);
        if row == from.row {
            let cells = self.cells.iter().map(|guess| guess.at);
            for at in cells.filter(|at| at.row == row).collect::<Vec<_>>() {
                self.put(at, ' ', at, end, now, screen);
            }
        }
        self.go(Position { row, col: 0 }, end);
    }

    fn go(&mut self, at: Position, end: u64) {
        let run = self.run;
        self.cursors.pop_if(|cursor| cursor.run == run);
        self.cursors.push(Cursor { at, run, end });
        if self.cells.len().max(self.cursors.len()) > LIMIT {
            self.clear();
        }
    }
}

/// Whether every terminal gives the character one column. Others, though they
/// may be narrow, are not guessed.
fn narrow(char: char) -> bool {
    matches!(char,
        ' '..='~'
        // Latin, without the soft hyphen, and phonetic letters.
        | '\u{a1}'..='\u{ac}' | '\u{ae}'..='\u{2ff}' | '\u{1e00}'..='\u{1eff}'
        // Greek and Cyrillic, without the combining marks.
        | '\u{370}'..='\u{482}' | '\u{48a}'..='\u{52f}'
        // Punctuation and currency, without separators and joiners.
        | '\u{2010}'..='\u{2027}' | '\u{2030}'..='\u{205e}' | '\u{20a0}'..='\u{20bf}')
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Any answer that a caller could give, true or not.
    struct Noise {
        grid: Grid,
        cursor: Position,
        seed: u64,
    }

    impl Screen for Noise {
        type Style = u64;
        fn grid(&self) -> Grid {
            self.grid
        }
        fn cursor(&self) -> Position {
            self.cursor
        }
        fn pen(&self) -> u64 {
            self.seed
        }
        fn cell(&self, at: Position) -> (Glyph, u64) {
            assert!(at.row < self.grid.rows && at.col < self.grid.cols);
            let mixed = self.seed ^ u64::from(at.row) << 3 ^ u64::from(at.col);
            // Now and then a program that shows nothing, or every key.
            let glyph = match (self.seed % 3, mixed % 5) {
                (0, _) | (1, 0) => Glyph::Blank,
                (1, 1) => Glyph::Other,
                _ => Glyph::Char('a'),
            };
            (glyph, mixed)
        }
    }

    #[test]
    fn any_input_and_any_screen_keep_the_guesses_few_and_within_the_grid() {
        const KEYS: [&[u8]; 12] = [
            b"a", b"a", b"aaaa", b"a ", b"\x7f", b"\x1b[C", b"\x1bOD", b"", b"\r", b"\x1b[",
            b"\xc3", b"\t",
        ];
        let mut state = 7_u64;
        let mut chance = |limit: u64| {
            state = state.wrapping_mul(0x5851_f42d_4c95_7f2d).wrapping_add(1);
            (state >> 33) % limit
        };
        let mut p = Predictor::default();
        let (mut typed, mut now) = (0_u64, Duration::ZERO);
        let (mut most, mut drawn) = (0, 0);
        let mut screen = Noise {
            grid: Grid::INITIAL,
            cursor: Position { row: 0, col: 0 },
            seed: 0,
        };
        for _ in 0..60_000 {
            now += Duration::from_millis(chance(400));
            match chance(1_000) {
                0 => {
                    screen.grid = Grid {
                        cols: [0, 1, 2, 80, u16::MAX][chance(5) as usize],
                        rows: [0, 1, 24, u16::MAX][chance(4) as usize],
                    };
                }
                1..3 => {
                    typed += 270;
                    p.typed(&vec![b'a'; chance(270) as usize], typed, now, &screen);
                }
                3 => p.clear(),
                4..20 => p.part(),
                20..40 => {
                    screen.cursor = Position {
                        row: chance(30) as u16,
                        col: chance(90) as u16,
                    };
                }
                40..70 => {
                    // Mostly a few keys behind and as guessed, at times nonsense.
                    let echoed = match chance(9) {
                        0 => chance(u64::MAX),
                        _ => typed.saturating_sub(chance(30)),
                    };
                    screen.seed = chance(1 << 20);
                    if chance(4) > 0
                        && let Some(last) = p.cursors.last()
                    {
                        screen.cursor = last.at;
                    }
                    p.shown(echoed, chance(260), now, &screen);
                }
                70..100 => {
                    p.expire(now);
                    assert!(p.due().is_none_or(|due| due > now));
                }
                _ => {
                    // Seldom one that ends a run.
                    let kinds = if chance(9) == 0 { 12 } else { 8 };
                    let key = KEYS[chance(kinds) as usize];
                    typed += key.len() as u64;
                    p.typed(key, typed, now, &screen);
                }
            }
            assert!(p.cells.len() <= LIMIT && p.cursors.len() <= LIMIT);
            most = most.max(p.cells.len());
            let cells = p.shadow(&screen).cells;
            assert!(cells.is_sorted_by(|a, b| a.at < b.at));
            drawn += cells.len();
        }
        assert!(most == LIMIT && drawn > 1_000, "{most} {drawn}");
        assert!(p.cells.capacity() <= 4 * LIMIT && p.cursors.capacity() <= 4 * LIMIT);
    }
}
