// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Lets the predictor read the terminal and the terminal show its guesses.
use moke_mosh::{Glyph, Grid, Position};
use moke_vt::{
    Frame, Point, Style, Terminal, Width,
    engine::{Shadow, ShadowCell},
};

pub(super) type Predictor = moke_mosh::Predictor<Style>;

/// The terminal's own screen, without any guess.
pub(super) struct Screen {
    frame: Frame,
    pen: Style,
}
impl Screen {
    /// The first `rows`, or none for a predictor that asks for no cell.
    pub fn read(terminal: &mut Terminal, rows: u16) -> moke_vt::Result<Self> {
        let version = terminal.version();
        Ok(Self {
            frame: terminal.read_rows(version, 0, rows.into())?,
            pen: terminal.pen()?,
        })
    }
}
impl moke_mosh::Screen for Screen {
    type Style = Style;
    fn grid(&self) -> Grid {
        Grid {
            cols: self.frame.size.cols,
            rows: self.frame.size.rows,
        }
    }
    fn cursor(&self) -> Position {
        Position {
            // A row outside the screen stays outside.
            row: self.frame.cursor.row.try_into().unwrap_or(u16::MAX),
            col: self.frame.cursor.col,
        }
    }
    fn pen(&self) -> Style {
        self.pen
    }
    fn cell(&self, at: Position) -> (Glyph, Style) {
        let cell = &self.frame.rows[usize::from(at.row)].cells[usize::from(at.col)];
        let mut text = cell.text.chars();
        let glyph = match (cell.width, text.next(), text.next()) {
            (Width::Single, None | Some(' '), None) => Glyph::Blank,
            (Width::Single, Some(char), None) => Glyph::Char(char),
            _ => Glyph::Other,
        };
        (glyph, cell.style)
    }
}

/// What the terminal has to show over `screen`, if anything.
pub(super) fn shadow(predictor: &Predictor, screen: &Screen) -> Option<Shadow> {
    let guessed = predictor.shadow(screen);
    let cells = guessed.cells.iter().map(|cell| {
        let mut style = cell.style;
        if cell.underline {
            // One plain line, whatever the text beside it has.
            style.flags = style.flags & !(7 << 8) | 1 << 8;
        }
        ShadowCell {
            row: cell.at.row,
            col: cell.at.col,
            text: cell.text,
            style,
        }
    });
    let shadow = Shadow {
        cursor: guessed.cursor.map(|at| Point {
            row: at.row.into(),
            col: at.col,
        }),
        cells: cells.collect(),
    };
    (shadow != Shadow::default()).then_some(shadow)
}

#[cfg(test)]
mod tests {
    use super::*;
    use moke_mosh::Screen as _;
    use std::time::Duration;

    #[test]
    fn a_guess_looks_like_the_text_beside_it_with_one_plain_line() {
        let size = moke_vt::Size {
            cols: 8,
            rows: 2,
            cell_width: 8,
            cell_height: 16,
        };
        let mut terminal = Terminal::new(size, 10).unwrap();
        // A curly line under red text, a wide and a composed glyph, a space.
        let text = "\x1b[1;4:3;31ma\u{6c49}e\u{301} \x1b[0;32m";
        terminal.feed(text.as_bytes()).unwrap();
        let screen = Screen::read(&mut terminal, 2).unwrap();
        let at = |col| Position { row: 0, col };
        let glyphs: Vec<_> = (0..6).map(|col| screen.cell(at(col)).0).collect();
        let (a, other, blank) = (Glyph::Char('a'), Glyph::Other, Glyph::Blank);
        assert_eq!(glyphs, [a, other, other, other, blank, blank]);
        assert_eq!((screen.cursor(), screen.pen().fg), (at(5), 2));
        assert_eq!(screen.grid(), Grid { cols: 8, rows: 2 });

        let mut predictor = Predictor::default();
        let now = Duration::ZERO;
        terminal.feed(b"\x1b[H").unwrap();
        let mut line = Vec::new();
        for (typed, end, interval) in [("a", 1, 40), ("b", 2, 90)] {
            predictor.typed(typed.as_bytes(), end, now, &Screen::read(&mut terminal, 2).unwrap());
            line.push(shadow(&predictor, &Screen::read(&mut terminal, 2).unwrap()));
            let echo = format!("\x1b[1;4:3;31m{typed}");
            terminal.feed(echo.as_bytes()).unwrap();
            predictor.shown(end, interval, now, &Screen::read(&mut terminal, 2).unwrap());
        }
        // What was there before is no evidence, so only the second one counts.
        assert_eq!(line, [None, None]);
        let red = screen.cell(at(0)).1;
        assert_eq!((red.fg, red.flags >> 8 & 7), (1, 3));
        for (underlined, interval) in [(true, 90), (false, 40)] {
            predictor.shown(2, interval, now, &Screen::read(&mut terminal, 2).unwrap());
            if underlined {
                predictor.typed(b"c", 3, now, &Screen::read(&mut terminal, 2).unwrap());
            }
            let shown = shadow(&predictor, &Screen::read(&mut terminal, 2).unwrap()).unwrap();
            let flags = if underlined { red.flags & !(7 << 8) | 1 << 8 } else { red.flags };
            let cell = ShadowCell {
                row: 0,
                col: 2,
                text: Some('c'),
                style: Style { flags, ..red },
            };
            assert_eq!(shown.cells, [cell]);
            assert_eq!(shown.cursor, Some(Point { row: 0, col: 3 }));
        }
    }
}
