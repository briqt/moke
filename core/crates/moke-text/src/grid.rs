// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Continues a touched address over complete physical rows that carry no wrap marker.
//!
//! A row boundary is crossed in four ways, strongest first: pane lines reported by the
//! program that drew the pane (when the caller supplies them), a wrap marker on a full-width row,
//! full-width inference (`p == 0, i == 0`), or content-margin inference (`p > 0 || i > 0`) within
//! a TUI's right padding or block indentation. Inference never swallows a row that starts a new
//! address, prompt, rule, list item, or standalone file/diagnostic path.

use crate::recognize::{
    Glyph, Line, authority_of, is_closing_wrapper, push_prose_brackets, schemes, sentence_mark,
    unbalanced_close,
};
use crate::{GridSpan, PaneLines, TextEdge, TextRow};
use std::ops::Range;

const MAX_ROWS: usize = 255;
const MAX_TEXT: usize = 1 << 18;
/// Rows a single address may cover, above and below the touch together.
const MAX_CHAIN: usize = 160;
/// Maximum rows traced upward when checking content-margin inference.
const MAX_MARGIN_TRACE: usize = 16;

fn vertical(c: char) -> bool {
    "│┃║├┤┼┠┨╂╟╢╫┝┥┿".contains(c)
}

fn horizontal(c: char) -> bool {
    matches!(c, '-' | '=' | '─' | '━' | '═')
}

pub(crate) fn url_char(c: char) -> bool {
    c.is_alphanumeric() || "/:@!$&'()*+,;=-._~%?#[]".contains(c)
}

/// Whether a trimmed pane row segment `seg` is a standalone bare, bracketed, or labeled web link
/// (such as `https://...`, `<https://...>`, `官网：https://...`, `URL: https://...`, or
/// `url=https://...`), whose right end reflects that address rather than a prose wrap column.
fn is_standalone_link_line(seg: &str) -> bool {
    let opener = seg.trim_start_matches([
        '(', '[', '<', '{', '"', '\'', '`', '\u{ff08}', '\u{3010}', '\u{300c}', '\u{300a}',
        '\u{201c}', '\u{2018}',
    ]);
    if starts_web_address(opener) {
        return true;
    }
    let Some(&first) = schemes(seg, 0..seg.len()).first() else {
        return false;
    };
    if seg[first..].chars().any(char::is_whitespace) {
        return false;
    }
    let before = seg[..first].trim_end_matches([
        ' ', '\t', '(', '[', '<', '{', '"', '\'', '`', '\u{ff08}', '\u{3010}', '\u{300c}',
        '\u{300a}', '\u{201c}', '\u{2018}',
    ]);
    if before.is_empty() {
        return true;
    }
    if let Some(name) = before.strip_suffix([':', '='])
        && !name.is_empty()
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
    {
        return true;
    }
    !before.contains("://")
        && !before.contains(['@', '/', '=', '|', '\\'])
        && (before.ends_with([
            '\u{ff1a}', '\u{ff0c}', '\u{3002}', '\u{3001}', '\u{ff1b}', '\u{ff01}', '\u{ff1f}', ':',
        ]) || before.chars().next_back().is_some_and(|c| !c.is_ascii()))
}

fn starts_web_address(run: &str) -> bool {
    ["http://", "https://"].iter().any(|scheme| {
        run.get(..scheme.len())
            .is_some_and(|s| s.eq_ignore_ascii_case(scheme))
    })
}

/// A shell prompt at the pane edge: up to three prompt characters, or a `user@host` prompt such
/// as `user@host:~/src$` or `[user@host src]#`, followed by nothing or a command after a blank.
fn is_prompt(segment: &str) -> bool {
    let ends_prompt = |s: &str| s.chars().next().is_none_or(char::is_whitespace);
    let sigils: String = segment
        .chars()
        .take_while(|c| "$#%>❯›»λ".contains(*c))
        .collect();
    let count = sigils.chars().count();
    if (1..=3).contains(&count) && ends_prompt(&segment[sigils.len()..]) {
        return true;
    }
    // `user@host` prompts: the sigil ends the first or second word and an `@` comes before it.
    let mut seen = 0;
    for (i, c) in segment.char_indices() {
        if c.is_whitespace() {
            seen += 1;
            if seen > 2 || segment[..i].trim().is_empty() {
                return false;
            }
            continue;
        }
        if "$#%".contains(c) && ends_prompt(&segment[i + 1..]) {
            let head = &segment[..i];
            return head.contains('@')
                && !head.contains("://")
                && !head.starts_with(char::is_whitespace);
        }
    }
    false
}

fn horizontal_rule(segment: &str) -> bool {
    let line = segment.trim();
    line.chars().count() >= 2 && line.chars().all(horizontal)
}

fn is_bullet_char(c: char) -> bool {
    matches!(c, '•' | '·' | '◦' | '▪' | '▸')
}

fn is_list_item(content: &str) -> bool {
    let mut chars = content.chars();
    let Some(first) = chars.next() else {
        return false;
    };
    if is_bullet_char(first) {
        return true;
    }
    if matches!(first, '-' | '*' | '+') {
        return chars.next().is_some_and(char::is_whitespace);
    }
    let digits = content.bytes().take_while(u8::is_ascii_digit).count();
    if (1..=3).contains(&digits) {
        let rest = &content[digits..];
        if rest.starts_with('\u{3001}') {
            return true;
        }
        if let Some(after) = rest.strip_prefix(['.', ')']) {
            return after.chars().next().is_some_and(char::is_whitespace);
        }
    }
    false
}

fn is_path_line_diagnostic(run: &str) -> bool {
    let clean = crate::url::trim_end(run);
    if let Some((head, rest)) = clean.split_once(':') {
        !head.is_empty()
            && !clean.starts_with(['?', '&', '#'])
            && !head.contains(['?', '&', '='])
            && rest.bytes().next().is_some_and(|b| b.is_ascii_digit())
    } else {
        false
    }
}

/// Number of hex digits needed to complete a trailing `%` or `%[0-9A-Fa-f]` escape at the end of `s`.
fn incomplete_trailing_pct_needed(s: &str) -> usize {
    if s.ends_with('%') {
        2
    } else if s.len() >= 2
        && s.as_bytes()[s.len() - 2] == b'%'
        && s.as_bytes()[s.len() - 1].is_ascii_hexdigit()
    {
        1
    } else {
        0
    }
}

/// Whether `clean` satisfies `path.rs`'s standalone `AbsolutePath` or `RelativePath` syntax so the
/// lower row's own path entity should remain reachable rather than being glued onto an upper URL.
fn is_standalone_file_path(clean: &str, right_pad: i32, left_indent: i32) -> bool {
    if clean.is_empty()
        || clean.contains(['?', '&', '=', '#', '%', ':'])
        || clean.contains("//")
        || clean.ends_with('.')
    {
        return false;
    }
    let valid_chars = clean.char_indices().all(|(idx, c)| {
        c.is_ascii_alphanumeric()
            || matches!(c, '.' | '_' | '+' | '-' | '/' | '\'')
            || (c == '~' && idx == 0 && clean.starts_with("~/"))
    });
    if !valid_chars {
        return false;
    }
    let name = clean.strip_suffix('/').unwrap_or(clean);
    if name.is_empty() || matches!(name, "." | ".." | "~") {
        return false;
    }
    if let Some(rest) = name.strip_prefix('/') {
        if right_pad > 0 {
            return true;
        }
        // Across an unpadded full-width seam (`p == 0`), only treat `/...` as an independent file
        // path when it carries multi-segment or file/dotfile structure.
        return rest.contains('/') || rest.starts_with('.') || rest.contains('.');
    }
    if ["~/", "./", "../"].iter().any(|p| name.starts_with(p)) {
        return true;
    }
    if !name.contains('/') {
        return false;
    }
    if name.split('/').all(|part| {
        part.strip_prefix(['v', 'V'])
            .unwrap_or(part)
            .chars()
            .all(|c| c.is_numeric() || matches!(c, '.' | '-'))
    }) {
        return false;
    }
    if let Some((first, second)) = name.split_once('/')
        && !second.contains('/')
        && (!name.contains(|c: char| c.is_ascii_alphabetic())
            || (first.chars().count() == 1 && second.chars().count() == 1))
    {
        return false;
    }
    if left_indent == 0 {
        return true;
    }
    // Indented continuations (e.g. wrapped bullet body `    th/to/file`) only yield to a relative
    // path when the basename itself looks like a concrete file or dotfile.
    let (_, base) = name.rsplit_once('/').unwrap_or(("", name));
    base.starts_with('.')
        || base.rsplit_once('.').is_some_and(|(stem, ext)| {
            !stem.is_empty()
                && (1..=8).contains(&ext.len())
                && ext.bytes().next().is_some_and(|b| b.is_ascii_alphabetic())
        })
}

/// Common standalone shell commands and status words that should not be glued onto an upper line
/// without strong intra-word seam or repeated-margin evidence.
fn is_standalone_command_or_status(word: &str) -> bool {
    matches!(
        word,
        "done"
            | "ok"
            | "yes"
            | "no"
            | "true"
            | "false"
            | "null"
            | "none"
            | "error"
            | "warn"
            | "warning"
            | "info"
            | "note"
            | "todo"
            | "pass"
            | "passed"
            | "fail"
            | "failed"
            | "total"
            | "exit"
            | "quit"
            | "help"
            | "ls"
            | "cd"
            | "cp"
            | "mv"
            | "rm"
            | "cat"
            | "pwd"
            | "echo"
            | "grep"
            | "find"
            | "curl"
            | "wget"
            | "ssh"
            | "scp"
            | "sftp"
            | "mosh"
            | "tmux"
            | "git"
            | "make"
            | "cargo"
            | "npm"
            | "pnpm"
            | "yarn"
            | "node"
            | "python"
            | "python3"
            | "bash"
            | "zsh"
            | "sh"
            | "sudo"
            | "whoami"
            | "id"
            | "ps"
            | "top"
            | "kill"
            | "tail"
            | "head"
            | "less"
            | "more"
            | "vim"
            | "nvim"
            | "nano"
    )
}

/// Whether the last path/query/fragment segment of `raw_url` shows an intra-word break (such as
/// `getting-sta` or `client_id` with at least 2 alphanumeric chars after an internal delimiter).
fn has_intra_word_break(last_seg: &str) -> bool {
    if let Some(pos) = last_seg.rfind(['-', '_', '=', '&', '%', '~', '.']) {
        let after = &last_seg[pos + 1..];
        after.len() >= 2 && after.bytes().all(|b| b.is_ascii_alphanumeric())
    } else {
        false
    }
}

fn brackets_closed(text: &str) -> bool {
    let mut round = 0i32;
    let mut square = 0i32;
    for b in text.bytes() {
        match b {
            b'(' => round += 1,
            b')' => round -= 1,
            b'[' => square += 1,
            b']' => square -= 1,
            _ => {}
        }
    }
    round <= 0 && square <= 0
}

/// The address characters that end the upper row at `end_col` (within `start_col..end_col`),
/// along with the column where that contiguous run starts.
fn upper_tail_at(row: &Row, range: Range<i32>) -> (String, i32) {
    let mut chars = Vec::new();
    let mut col = range.end - 1;
    let mut start = range.end;
    while col >= range.start {
        let Some(cell) = row.cell(col) else { break };
        if cell.start < range.start {
            break;
        }
        match row.text[cell.bytes.clone()].chars().next() {
            Some(c) if c.is_ascii() && url_char(c) => {
                chars.push(c);
                start = cell.start;
            }
            _ => break,
        }
        col = cell.start - 1;
    }
    (chars.iter().rev().collect(), start)
}

/// The address characters that end the upper row at the pane edge.
fn upper_tail(row: &Row, pane: &Range<i32>) -> String {
    upper_tail_at(row, pane.clone()).0
}

/// `http` / `https` split by the row boundary: the upper row ends with the start of the scheme and
/// the next row starts with its rest.
fn splits_scheme(tail: &str, rest: &str) -> bool {
    let letters = tail.len()
        - tail
            .trim_end_matches(|c: char| c.is_ascii_alphabetic())
            .len();
    let scheme = format!("{}{rest}", &tail[tail.len() - letters..]);
    ["http", "https"].iter().any(|s| {
        scheme.len() >= s.len()
            && scheme[scheme.len() - s.len()..].eq_ignore_ascii_case(s)
            && (scheme.len() == s.len()
                || !scheme[..scheme.len() - s.len()]
                    .ends_with(|c: char| c.is_ascii_alphanumeric() || "+-.".contains(c)))
    }) && rest.chars().all(|c| c.is_ascii_alphabetic())
}

struct Cell {
    start: i32,
    end: i32,
    bytes: Range<usize>,
}

struct Row<'a> {
    row: i32,
    wraps: bool,
    text: &'a str,
    cells: Vec<Cell>,
    /// Cell index covering each column.
    at: Vec<usize>,
}

impl Row<'_> {
    fn cell(&self, col: i32) -> Option<&Cell> {
        self.at
            .get(usize::try_from(col).ok()?)
            .map(|i| &self.cells[*i])
    }

    fn char_at(&self, col: i32) -> Option<char> {
        let cell = self.cell(col)?;
        self.text[cell.bytes.clone()].chars().next()
    }

    fn blank(&self, col: i32) -> bool {
        self.char_at(col).is_none_or(char::is_whitespace)
    }

    /// Plain 1-column space padding cell (or wrap pad), never full-width whitespace or tabs.
    fn pad_blank(&self, col: i32) -> bool {
        self.cell(col).is_some_and(|cell| {
            cell.end - cell.start == 1
                && (cell.bytes.is_empty() || &self.text[cell.bytes.clone()] == " ")
        })
    }

    /// Whether any cell inside `range` holds an unconfirmed ASCII `|` or box-drawing character.
    fn has_unconfirmed_border(&self, range: &Range<i32>) -> bool {
        let mut col = range.start;
        while col < range.end {
            let Some(cell) = self.cell(col) else {
                return true;
            };
            if self.text[cell.bytes.clone()]
                .chars()
                .any(|c| c == '|' || matches!(c, '\u{2500}'..='\u{257f}'))
            {
                return true;
            }
            col = cell.end;
        }
        false
    }

    /// Text of `range` columns; None when a glyph straddles either boundary.
    fn segment(&self, range: &Range<i32>) -> Option<String> {
        if range.is_empty() {
            return Some(String::new());
        }
        let first = self.cell(range.start)?;
        let last = self.cell(range.end - 1)?;
        if first.start != range.start || last.end != range.end {
            return None;
        }
        let mut text = String::new();
        let mut col = range.start;
        while col < range.end {
            let cell = self.cell(col)?;
            text.push_str(&self.text[cell.bytes.clone()]);
            col = cell.end;
        }
        Some(text)
    }

    /// The run of address characters from `range.start`, and the column where it ends.
    fn leading_run(&self, range: &Range<i32>) -> (String, i32) {
        let mut run = String::new();
        let mut col = range.start;
        while col < range.end {
            let Some(cell) = self.cell(col) else { break };
            let text = &self.text[cell.bytes.clone()];
            if text.is_empty() || !text.chars().next().is_some_and(url_char) {
                break;
            }
            run.push_str(text);
            col = cell.end;
        }
        (run, col)
    }

    /// Contiguous visible ASCII `url_char` run starting at `range.start`.
    fn ascii_url_run(&self, range: Range<i32>) -> (String, i32) {
        let mut run = String::new();
        let mut col = range.start;
        while col < range.end {
            let Some(cell) = self.cell(col) else { break };
            if cell.start != col || cell.end > range.end {
                break;
            }
            let text = &self.text[cell.bytes.clone()];
            let mut chars = text.chars();
            match (chars.next(), chars.next()) {
                (Some(c), None) if c.is_ascii() && url_char(c) => {
                    run.push(c);
                    col = cell.end;
                }
                _ => break,
            }
        }
        (run, col)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Join {
    Wrap,
    Pane,
    /// Full-width pane join (`p == 0 && i == 0`).
    Inferred,
    /// Content-margin padded or indented join (`p > 0 || i > 0`, or validated continuation thereof).
    Margin,
}

impl Join {
    pub(crate) fn is_inferred(self) -> bool {
        matches!(self, Self::Inferred | Self::Margin)
    }
}

#[derive(Clone, Copy)]
struct Joined {
    kind: Join,
    upper_end: i32,
    lower_start: i32,
}

struct Hint {
    pane: Range<i32>,
    first: usize,
    joins: Vec<bool>,
}

pub(crate) struct Grid<'a> {
    columns: i32,
    rows: Vec<Row<'a>>,
    dividers: Vec<Vec<i32>>,
    hint: Option<Hint>,
}

/// A logical line assembled from one pane of consecutive rows.
pub(crate) struct Chain {
    pub line: Line,
    pub left: TextEdge,
    pub right: TextEdge,
    /// Kind of each crossed boundary, keyed by the upper row.
    pub joins: Vec<(i32, Join)>,
    /// Upper row, participating upper end column, and join kind for each crossed boundary.
    pub steps: Vec<(i32, i32, Join)>,
    /// Upper `(row, upper_end)` boundaries where margin continuation stopped at an ambiguous path,
    /// requiring user confirmation on single-row fallback.
    pub suspect_seams: Vec<(i32, i32)>,
    /// Every full-width `Join::Inferred` seam in this chain has already been verified by `join_margin`.
    pub margin_verified_tail: bool,
    pub pane_end: i32,
    /// A pane border follows the right end of every row.
    pub bordered: bool,
    /// The last row is filled to the pane edge and carries no wrap marker. Whatever follows on the next
    /// row, the program may have cut its text at the edge, so an address running into it may be cut.
    pub maybe_cut: bool,
}

/// Why a row boundary is not crossed: edge evidence for an address ending on the upper row and
/// for one starting on the lower row. Not joining the next row never proves that the upper row
/// is complete.
struct Stop {
    upper: TextEdge,
    lower: TextEdge,
}

impl Stop {
    fn new(upper: TextEdge, lower: TextEdge) -> Self {
        Self { upper, lower }
    }
}

impl<'a> Grid<'a> {
    pub fn read(rows: &'a [TextRow], columns: i32, hint: Option<&PaneLines>) -> Option<Self> {
        if rows.is_empty() || rows.len() > MAX_ROWS || columns <= 0 {
            return None;
        }
        let mut parsed = Vec::with_capacity(rows.len());
        let mut total = 0usize;
        for (i, source) in rows.iter().enumerate() {
            total = total.checked_add(source.text.len())?;
            if total > MAX_TEXT
                || source.start_col != 0
                || source.layout.is_empty()
                || !source.layout.len().is_multiple_of(2)
                || (i > 0 && rows[i - 1].row.checked_add(1)? != source.row)
            {
                return None;
            }
            let mut chars = source.text.char_indices().peekable();
            let mut cells = Vec::with_capacity(source.layout.len() / 2);
            let mut at = Vec::with_capacity(usize::try_from(columns).ok()?);
            let mut col = 0i32;
            for pair in source.layout.as_chunks::<2>().0 {
                let width = i32::from(pair[0]);
                let end = col.checked_add(width)?;
                let length = usize::from(pair[1]);
                if !(1..=2).contains(&width)
                    || end > columns
                    || (length == 0 && !(source.wraps_next && width == 1 && end == columns))
                {
                    return None;
                }
                let start_byte = chars.peek().map_or(source.text.len(), |(i, _)| *i);
                let mut remaining = length;
                while remaining > 0 {
                    remaining = remaining.checked_sub(chars.next()?.1.len_utf16())?;
                }
                let end_byte = chars.peek().map_or(source.text.len(), |(i, _)| *i);
                for _ in col..end {
                    at.push(cells.len());
                }
                cells.push(Cell {
                    start: col,
                    end,
                    bytes: start_byte..end_byte,
                });
                col = end;
            }
            if chars.next().is_some() || col != columns {
                return None;
            }
            parsed.push(Row {
                row: source.row,
                wraps: source.wraps_next,
                text: &source.text,
                cells,
                at,
            });
        }
        let dividers = (0..parsed.len())
            .map(|i| dividers(&parsed, i, columns))
            .collect();
        let mut grid = Self {
            columns,
            rows: parsed,
            dividers,
            hint: None,
        };
        grid.hint = hint.and_then(|h| grid.verify(h));
        Some(grid)
    }

    fn index(&self, row: i32) -> Option<usize> {
        let offset = row.checked_sub(self.rows.first()?.row)?;
        usize::try_from(offset)
            .ok()
            .filter(|i| *i < self.rows.len())
    }

    /// Whether any row shows a vertical pane border or a horizontal rule that may be one.
    pub fn has_panes(&self) -> bool {
        !self.dividers.iter().all(Vec::is_empty)
            || self.rows.iter().any(|row| {
                let mut run = 0;
                row.cells.iter().any(|cell| {
                    let c = row.text[cell.bytes.clone()].chars().next();
                    run = if c.is_some_and(|c| matches!(c, '─' | '━' | '═')) {
                        run + 1
                    } else {
                        0
                    };
                    run >= 4
                })
            })
    }

    pub fn splits(&self, row: i32) -> bool {
        self.index(row)
            .is_some_and(|i| !self.dividers[i].is_empty())
    }

    fn pane(&self, i: usize, col: i32) -> Option<Range<i32>> {
        let dividers = &self.dividers[i];
        if dividers.contains(&col) {
            return None;
        }
        let left = dividers
            .iter()
            .rev()
            .find(|d| **d < col)
            .map_or(0, |d| d + 1);
        let right = dividers
            .iter()
            .find(|d| **d > col)
            .copied()
            .unwrap_or(self.columns);
        Some(left..right)
    }

    fn pane_clean(&self, idx: usize, pane: &Range<i32>) -> bool {
        if self.pane(idx, pane.start).as_ref() != Some(pane) {
            return false;
        }
        let row = &self.rows[idx];
        row.cell(pane.start).is_some_and(|c| c.start == pane.start)
            && row.cell(pane.end - 1).is_some_and(|c| c.end == pane.end)
    }

    fn first_non_blank(&self, idx: usize, pane: &Range<i32>) -> Option<i32> {
        let row = &self.rows[idx];
        let mut col = pane.start;
        while col < pane.end && row.pad_blank(col) {
            col += 1;
        }
        (col < pane.end).then_some(col)
    }

    fn last_non_blank_end(&self, idx: usize, pane: &Range<i32>) -> i32 {
        let row = &self.rows[idx];
        let mut col = pane.end;
        while col > pane.start && row.pad_blank(col - 1) {
            col -= 1;
        }
        col
    }

    /// If row `idx` starts with a bullet or numbered list marker within `pane`, returns the column
    /// where the item's body begins.
    fn list_body_col(&self, idx: usize, pane: &Range<i32>) -> Option<i32> {
        let start = self.first_non_blank(idx, pane)?;
        let end = self.last_non_blank_end(idx, pane);
        if start >= end {
            return None;
        }
        let row = &self.rows[idx];
        let first_cell = row.cell(start)?;
        let first_char = row.text[first_cell.bytes.clone()].chars().next()?;
        if is_bullet_char(first_char) || matches!(first_char, '-' | '*' | '+') {
            let mut col = first_cell.end;
            if col >= end || !row.pad_blank(col) {
                return None;
            }
            while col < end && row.pad_blank(col) {
                col += 1;
            }
            return (col < end).then_some(col);
        }
        let mut col = start;
        let mut digits = 0;
        while col < end && digits < 3 {
            let cell = row.cell(col)?;
            let text = &row.text[cell.bytes.clone()];
            if text.len() == 1 && text.as_bytes()[0].is_ascii_digit() {
                digits += 1;
                col = cell.end;
            } else {
                break;
            }
        }
        if digits == 0 || col >= end {
            return None;
        }
        let punct = row.cell(col)?;
        let punct_char = row.text[punct.bytes.clone()].chars().next()?;
        col = punct.end;
        if matches!(punct_char, '.' | ')') {
            if col >= end || !row.pad_blank(col) {
                return None;
            }
            while col < end && row.pad_blank(col) {
                col += 1;
            }
            (col < end).then_some(col)
        } else if punct_char == '\u{3001}' {
            while col < end && row.pad_blank(col) {
                col += 1;
            }
            (col < end).then_some(col)
        } else {
            None
        }
    }

    /// Non-recursive layout check testing whether neighbor row `idx` is genuine aligned block
    /// content (not a blank row, rule, prompt, unrelated standalone link, or new list item) and
    /// ends within `[upper_end - 1, upper_end + 1]`.
    fn neighbor_matches_right_margin(
        &self,
        anchor_a: usize,
        pane: &Range<i32>,
        upper_end: i32,
        lower_start: i32,
        idx: usize,
        allow_link_line: bool,
    ) -> Option<bool> {
        if !self.pane_clean(idx, pane) || self.rows[idx].has_unconfirmed_border(pane) {
            return None;
        }
        let upper_first = self.first_non_blank(anchor_a, pane);
        let upper_body = self.list_body_col(anchor_a, pane);
        let s = self.first_non_blank(idx, pane)?;
        let e = self.last_non_blank_end(idx, pane);
        if e <= s {
            return None;
        }
        let seg = self.rows[idx].segment(&(s..e))?;
        if horizontal_rule(&seg)
            || is_prompt(&seg)
            || !seg.chars().any(char::is_alphanumeric)
            || (!allow_link_line && is_standalone_link_line(&seg))
            || ((idx > anchor_a || upper_body.is_none()) && is_list_item(&seg))
        {
            return None;
        }
        let body = self.list_body_col(idx, pane);
        let aligned = Some(s) == upper_first
            || Some(s) == upper_body
            || s == lower_start
            || (body.is_some()
                && (body == upper_first || body == upper_body || body == Some(lower_start)));
        Some(aligned && (upper_end - 1..=upper_end + 1).contains(&e))
    }

    /// Whether at least one neighboring real-content row in the same pane (`a-1`, `a-2`, or `b+1`,
    /// without crossing a blank row, rule, prompt, or unconfirmed border, and sharing the block's
    /// left alignment) also ends within `[upper_end - 1, upper_end + 1]`.
    fn has_repeated_right_margin(
        &self,
        a: usize,
        pane: &Range<i32>,
        upper_end: i32,
        lower_start: i32,
    ) -> bool {
        let (_, origin_row) = self.traced_url_with_origin(a, pane, upper_end);
        let near = |idx: usize| -> Option<bool> {
            let belongs_to_current_url = origin_row.is_some_and(|orig| (orig..a).contains(&idx));
            self.neighbor_matches_right_margin(
                a,
                pane,
                upper_end,
                lower_start,
                idx,
                belongs_to_current_url,
            )
        };
        if let Some(prev) = a.checked_sub(1) {
            match near(prev) {
                Some(true) => return true,
                Some(false) => {
                    if let Some(prev2) = a.checked_sub(2)
                        && near(prev2) == Some(true)
                    {
                        return true;
                    }
                }
                None => {}
            }
        }
        let next = a + 2;
        next < self.rows.len() && near(next) == Some(true)
    }

    /// Whether indent column `s` matches the upper block's content column.
    fn matches_block_indent(&self, a: usize, pane: &Range<i32>, s: i32) -> bool {
        if self.first_non_blank(a, pane) == Some(s) || self.list_body_col(a, pane) == Some(s) {
            return true;
        }
        let mut count = 0usize;
        if let Some(prev) = a.checked_sub(1)
            && self.pane_clean(prev, pane)
            && !self.rows[prev].has_unconfirmed_border(pane)
            && self.first_non_blank(prev, pane).is_some()
        {
            if self.first_non_blank(prev, pane) == Some(s)
                || self.list_body_col(prev, pane) == Some(s)
            {
                count += 1;
            }
            if let Some(prev2) = a.checked_sub(2)
                && self.pane_clean(prev2, pane)
                && !self.rows[prev2].has_unconfirmed_border(pane)
                && (self.first_non_blank(prev2, pane) == Some(s)
                    || self.list_body_col(prev2, pane) == Some(s))
            {
                count += 1;
            }
        }
        let after_lower = a + 2;
        if count > 0
            && after_lower < self.rows.len()
            && self.pane_clean(after_lower, pane)
            && !self.rows[after_lower].has_unconfirmed_border(pane)
            && self.first_non_blank(after_lower, pane) == Some(s)
        {
            count += 1;
        }
        count >= 2
    }

    /// Traces the contiguous ASCII `url_char` text ending at `upper_end` on row `a` across any
    /// already-joined upper rows in `pane`, together with the row index where the active URL begins.
    fn traced_url_before(&self, a: usize, pane: &Range<i32>, upper_end: i32) -> String {
        self.traced_url_with_origin(a, pane, upper_end).0
    }

    /// Checks without recursion whether wide right padding `p_prev > 4.min(width / 10)` on `prev`
    /// is backed by an aligned neighboring row (`prev - 1`, `prev - 2`, or `cur + 1`) ending near
    /// `prev_end`, sharing the exact list-item and left-alignment rules of `has_repeated_right_margin`.
    fn has_upward_margin_neighbor(
        &self,
        prev: usize,
        cur: usize,
        pane: &Range<i32>,
        prev_end: i32,
        lower_start: i32,
        prev_has_scheme: bool,
    ) -> bool {
        let ok = |idx: usize, allow_own_start: bool| -> Option<bool> {
            self.neighbor_matches_right_margin(
                prev,
                pane,
                prev_end,
                lower_start,
                idx,
                allow_own_start,
            )
        };
        if let Some(p1) = prev.checked_sub(1) {
            match ok(p1, !prev_has_scheme) {
                Some(true) => return true,
                Some(false) => {
                    if let Some(p2) = prev.checked_sub(2)
                        && ok(p2, false) == Some(true)
                    {
                        return true;
                    }
                }
                None => {}
            }
        }
        let next = cur + 1;
        next < self.rows.len() && ok(next, false) == Some(true)
    }

    fn traced_url_with_origin(
        &self,
        a: usize,
        pane: &Range<i32>,
        upper_end: i32,
    ) -> (String, Option<usize>) {
        let width = pane.end - pane.start;
        let max_pad = 12.min(width / 4);
        let max_indent = 8.min(width / 5);
        let (first_tail, mut cur_start) = upper_tail_at(&self.rows[a], pane.start..upper_end);
        let mut parts: Vec<(usize, String)> = vec![(a, first_tail)];
        let mut cur = a;
        while cur > 0 && parts.len() < MAX_MARGIN_TRACE {
            let prev = cur - 1;
            let hint_join = self.hint.as_ref().and_then(|h| {
                (h.pane == *pane && prev >= h.first && cur - h.first < h.joins.len())
                    .then(|| h.joins[prev - h.first])
            });
            if hint_join == Some(false) {
                break;
            }
            let soft_wrapped = *pane == (0..self.columns) && self.rows[prev].wraps;
            let explicit_join = hint_join == Some(true) || soft_wrapped;
            if !self.pane_clean(prev, pane)
                || (!explicit_join && self.rows[prev].has_unconfirmed_border(pane))
            {
                break;
            }
            // Even when `prev` and `cur` belong to one soft-wrapped or pane-reported logical line,
            // the URL token on `cur` continues from `prev` only if it starts right at `pane.start`
            // and `prev` has no trailing blank separating the two words at `pane.end`.
            let prev_non_blank_end = self.last_non_blank_end(prev, pane);
            if explicit_join && (cur_start != pane.start || prev_non_blank_end != pane.end) {
                break;
            }
            let prev_end = if explicit_join {
                pane.end
            } else {
                prev_non_blank_end
            };
            if prev_end <= pane.start || (!explicit_join && pane.end - prev_end > max_pad) {
                break;
            }
            let (tail, start_col) = upper_tail_at(&self.rows[prev], pane.start..prev_end);
            if tail.is_empty() {
                break;
            }
            if !explicit_join {
                let cur_tail = parts.last().unwrap().1.as_str();
                let cur_opener = cur_tail.trim_start_matches([
                    '(', '[', '<', '{', '"', '\'', '`', '\u{ff08}', '\u{3010}', '\u{300c}',
                    '\u{300a}', '\u{201c}', '\u{2018}',
                ]);
                let i_cur = cur_start - pane.start;
                let indent_ok = i_cur == 0
                    || ((1..=max_indent).contains(&i_cur)
                        && self.matches_block_indent(prev, pane, cur_start));
                if Some(cur_start) != self.first_non_blank(cur, pane)
                    || !indent_ok
                    || starts_web_address(cur_opener)
                {
                    break;
                }
                // Without a soft-wrap marker or verified pane lines, a row whose leading URL run
                // already contains `://` (including tight labeled links such as `url=https://...`
                // or `URL:https://...`) starts its own link unless it completes a split `http(s)`
                // scheme across a full-width seam.
                if let Some(i) = cur_tail.find("://")
                    && !(prev_end == pane.end
                        && cur_start == pane.start
                        && splits_scheme(&tail, &cur_tail[..i]))
                {
                    break;
                }
                let p_prev = pane.end - prev_end;
                if p_prev > 0 || i_cur > 0 {
                    if tail.ends_with("..")
                        || tail.ends_with('~')
                        || cur_tail.contains("//")
                        || is_path_line_diagnostic(cur_tail)
                    {
                        break;
                    }
                    let cur_clean = crate::url::trim_end(cur_tail);
                    if incomplete_trailing_pct_needed(&tail) == 0
                        && !tail.ends_with('=')
                        && (cur_tail.starts_with("./")
                            || cur_tail.starts_with("../")
                            || cur_tail.starts_with("~/")
                            || is_standalone_file_path(cur_clean, p_prev, i_cur))
                    {
                        break;
                    }
                    let narrow_prev = (1..=4.min(width / 10)).contains(&p_prev);
                    if p_prev > 0 && !narrow_prev {
                        let prev_has_scheme = !schemes(&tail, 0..tail.len()).is_empty();
                        if prev_end < pane.start + (width * 3 / 4)
                            || !self.has_upward_margin_neighbor(
                                prev,
                                cur,
                                pane,
                                prev_end,
                                cur_start,
                                prev_has_scheme,
                            )
                        {
                            break;
                        }
                    }
                }
            }
            parts.push((prev, tail));
            cur_start = start_col;
            cur = prev;
        }
        parts.reverse();
        let mut traced = String::new();
        let mut ranges: Vec<(usize, Range<usize>)> = Vec::with_capacity(parts.len());
        for (row_idx, part) in parts {
            let start = traced.len();
            traced.push_str(&part);
            ranges.push((row_idx, start..traced.len()));
        }
        let starts = schemes(&traced, 0..traced.len());
        let origin = starts.first().copied().map(|first| {
            let mut current = first;
            for &next in &starts[1..] {
                if unbalanced_close(&traced[current..next]).is_some() {
                    current = next;
                }
            }
            ranges
                .iter()
                .find(|(_, r)| r.contains(&current))
                .map_or(a, |(idx, _)| *idx)
        });
        (traced, origin)
    }

    /// Checks whether row `a` (ending at `upper_end`) continues onto row `a + 1` (starting at
    /// `lower_start`) via content-margin inference.
    fn join_margin(
        &self,
        a: usize,
        pane: &Range<i32>,
        upper_end: i32,
        lower_start: i32,
    ) -> Option<Joined> {
        let b = a + 1;
        let width = pane.end - pane.start;
        if width < 24 || upper_end <= pane.start || lower_start >= pane.end {
            return None;
        }
        if !self.pane_clean(a, pane) || !self.pane_clean(b, pane) {
            return None;
        }
        let (upper, lower) = (&self.rows[a], &self.rows[b]);
        // Never infer across rows holding unconfirmed `|` or box-drawing characters inside `pane`.
        if upper.has_unconfirmed_border(pane) || lower.has_unconfirmed_border(pane) {
            return None;
        }
        let p = pane.end - upper_end;
        let i = lower_start - pane.start;
        let narrow_pad = (1..=4.min(width / 10)).contains(&p);
        let repeated_pad = (1..=12.min(width / 4)).contains(&p)
            && upper_end >= pane.start + (width * 3 / 4)
            && self.has_repeated_right_margin(a, pane, upper_end, lower_start);
        if !(p == 0 || narrow_pad || repeated_pad) {
            return None;
        }
        if i > 0
            && !((1..=8.min(width / 5)).contains(&i)
                && self.matches_block_indent(a, pane, lower_start))
        {
            return None;
        }
        if !upper
            .char_at(upper_end - 1)
            .is_some_and(|c| c.is_ascii() && url_char(c))
        {
            return None;
        }
        let content = lower.segment(&(lower_start..pane.end))?;
        if content.trim().is_empty()
            || is_prompt(&content)
            || horizontal_rule(&content)
            || is_list_item(&content)
        {
            return None;
        }
        let opener = content.trim_start_matches([
            '(', '[', '<', '{', '"', '\'', '`', '\u{ff08}', '\u{3010}', '\u{300c}', '\u{300a}',
            '\u{201c}', '\u{2018}',
        ]);
        if starts_web_address(opener) {
            return None;
        }
        let traced = self.traced_url_before(a, pane, upper_end);
        let starts = schemes(&traced, 0..traced.len());
        let first = *starts.first()?;
        let mut current = first;
        for &next in &starts[1..] {
            if unbalanced_close(&traced[current..next]).is_some() {
                current = next;
            }
        }
        let raw_url = &traced[current..];
        let (scheme, _) = raw_url.split_once("://")?;
        if !crate::url::web_scheme(scheme)
            || raw_url.len() < 16
            || raw_url.ends_with("..")
            || raw_url.ends_with('~')
        {
            return None;
        }
        let (check_url, incomplete_hex_needed) = if let Some(stem) = raw_url.strip_suffix('%') {
            (stem, 2usize)
        } else if raw_url.len() >= 2
            && raw_url.as_bytes()[raw_url.len() - 2] == b'%'
            && raw_url.as_bytes()[raw_url.len() - 1].is_ascii_hexdigit()
        {
            (&raw_url[..raw_url.len() - 2], 1usize)
        } else {
            (raw_url, 0usize)
        };
        if !crate::url::authority_ends(check_url)
            && !(p == 0 && i == 0 && content.starts_with(['/', '?', '#']))
        {
            return None;
        }
        let upper_forward = crate::url::parse(crate::url::trim_end(check_url))?;

        let (run, end_col) = lower.ascii_url_run(lower_start..pane.end);
        if run.is_empty()
            || run.contains("://")
            || run.contains("//")
            || is_path_line_diagnostic(&run)
        {
            return None;
        }
        if incomplete_hex_needed > 0
            && (run.len() < incomplete_hex_needed
                || !run.as_bytes()[..incomplete_hex_needed]
                    .iter()
                    .all(u8::is_ascii_hexdigit))
        {
            return None;
        }
        if !raw_url.ends_with('=')
            && (run.starts_with("./") || run.starts_with("../") || run.starts_with("~/"))
        {
            return None;
        }

        // Everything from `end_col` to `pane.end` must be blank, or at most one trailing sentence
        // mark and closing wrappers right after `run` followed only by blanks.
        let mut col = end_col;
        let mut saw_blank = false;
        let mut marks = 0usize;
        while col < pane.end {
            if lower.pad_blank(col) {
                saw_blank = true;
                col += 1;
                continue;
            }
            if saw_blank {
                return None;
            }
            let cell = lower.cell(col)?;
            let mut chars = lower.text[cell.bytes.clone()].chars();
            let c = chars.next()?;
            if chars.next().is_some() {
                return None;
            }
            if sentence_mark(c) && marks == 0 {
                marks += 1;
            } else if !is_closing_wrapper(c) {
                return None;
            }
            col = cell.end;
        }

        let no_punct = traced.trim_end_matches(['.', ',', ';', ':', '!']);
        if no_punct.ends_with([')', ']'])
            && brackets_closed(no_punct)
            && !run.starts_with(['?', '&', '#'])
        {
            return None;
        }
        let sentence_continues = crate::url::trim_end(raw_url).len() == raw_url.len()
            || raw_url.ends_with(['/', '?', '&', '=', '#'])
            || run.starts_with(['?', '&', '#'])
            || run.contains(['=', '&', '%']);
        if !sentence_continues {
            return None;
        }

        let lower_clean = crate::url::trim_end(&run);
        if lower_clean.is_empty() {
            return None;
        }
        if incomplete_hex_needed == 0
            && !raw_url.ends_with('=')
            && is_standalone_file_path(lower_clean, p, i)
        {
            return None;
        }
        let last_seg = raw_url.rsplit(['/', '?', '#']).next().unwrap_or("");
        let intra_break = has_intra_word_break(last_seg);
        let is_cmd = is_standalone_command_or_status(lower_clean);
        if end_col < upper_end - 1 {
            let first_byte = lower_clean.as_bytes()[0];
            let starts_lower_or_digit =
                first_byte.is_ascii_lowercase() || first_byte.is_ascii_digit();
            let unfinished_upper =
                incomplete_hex_needed > 0 || raw_url.ends_with(['-', '_', '?', '&', '=', '#', '%']);
            let strong_lower = lower_clean.contains(['/', '-', '_', '=', '&', '%', '?', '#'])
                || (!is_cmd
                    && starts_lower_or_digit
                    && lower_clean.bytes().any(|b| b.is_ascii_digit())
                    && lower_clean.bytes().all(|b| b.is_ascii_alphanumeric())
                    && (intra_break
                        || repeated_pad
                        || i > 0
                        || lower_clean.len() >= 8
                        || lower_clean.bytes().filter(|b| b.is_ascii_digit()).count() >= 2));
            let upper_supports_word = intra_break
                || ((repeated_pad || i > 0) && !last_seg.is_empty())
                || (last_seg.len() >= 6 && last_seg.bytes().all(|b| b.is_ascii_alphanumeric()));
            let lower_word = (2..=24).contains(&lower_clean.len())
                && starts_lower_or_digit
                && lower_clean.bytes().all(|b| b.is_ascii_alphanumeric())
                && upper_supports_word
                && (intra_break || repeated_pad || !is_cmd);
            if !unfinished_upper && !strong_lower && !lower_word {
                return None;
            }
        }

        let upper_supports_word_seam = intra_break
            || ((repeated_pad || i > 0) && !last_seg.is_empty())
            || (last_seg.len() >= 6 && last_seg.bytes().all(|b| b.is_ascii_alphanumeric()));
        let tail_hex_needed = incomplete_trailing_pct_needed(lower_clean);
        if tail_hex_needed > 0 {
            if !(end_col..pane.end).all(|col| lower.pad_blank(col)) {
                return None;
            }
            let stem_end = lower_clean.len() - (3 - tail_hex_needed);
            let lower_stem = &lower_clean[..stem_end];
            let lookahead_hex = self.peek_completing_hex(b, pane, end_col, tail_hex_needed);
            let stem_has_url_evidence = intra_break
                || incomplete_hex_needed > 0
                || raw_url.ends_with(['/', '-', '_', '?', '&', '=', '#'])
                || lower_stem.contains(['/', '?', '&', '=', '#'])
                || ((upper_supports_word_seam || end_col >= upper_end - 1)
                    && lower_stem.bytes().any(|b| b.is_ascii_alphanumeric()));
            if lookahead_hex.is_none() && !stem_has_url_evidence {
                return None;
            }
            let check_joined = match lookahead_hex {
                Some(hex) => format!("{raw_url}{lower_clean}{hex}"),
                None => format!("{raw_url}{lower_stem}"),
            };
            let joined_forward = crate::url::parse(crate::url::trim_end(&check_joined))?;
            if authority_of(&check_joined) != authority_of(check_url)
                || joined_forward != upper_forward
            {
                return None;
            }
        } else {
            let joined_url = format!("{raw_url}{lower_clean}");
            let joined_forward = crate::url::parse(&joined_url)?;
            if authority_of(&joined_url) != authority_of(check_url)
                || joined_forward != upper_forward
            {
                return None;
            }
        }

        Some(Joined {
            kind: Join::Margin,
            upper_end,
            lower_start,
        })
    }

    /// Bounded 1-row lookahead checking whether row `b + 1` starts with `needed` ASCII hex digits
    /// within the same pane/margin geometry to complete a `%` or `%X` escape at the end of row `b`.
    fn peek_completing_hex(
        &self,
        b: usize,
        pane: &Range<i32>,
        b_end_col: i32,
        needed: usize,
    ) -> Option<String> {
        let c = b + 1;
        let width = pane.end - pane.start;
        if c >= self.rows.len()
            || self.pane(c, pane.start).as_ref() != Some(pane)
            || !self.pane_clean(c, pane)
            || self.rows[c].has_unconfirmed_border(pane)
        {
            return None;
        }
        let next_start = self.first_non_blank(c, pane)?;
        let p_b = pane.end - b_end_col;
        let i_c = next_start - pane.start;
        let pad_ok = p_b == 0
            || (1..=4.min(width / 10)).contains(&p_b)
            || ((1..=12.min(width / 4)).contains(&p_b)
                && b_end_col >= pane.start + (width * 3 / 4)
                && self.has_repeated_right_margin(b, pane, b_end_col, next_start));
        let indent_ok = i_c == 0
            || ((1..=8.min(width / 5)).contains(&i_c)
                && self.matches_block_indent(b, pane, next_start));
        if !pad_ok || !indent_ok {
            return None;
        }
        let seg = self.rows[c].segment(&(next_start..pane.end))?;
        if seg.len() < needed || !seg.as_bytes()[..needed].iter().all(u8::is_ascii_hexdigit) {
            return None;
        }
        Some(seg[..needed].to_string())
    }

    /// Whether row `a` ending at `upper_end` has an intra-word break right before a standalone
    /// lowercase relative path on row `a + 1` (e.g. `https://example.org/getting-sta` + `rted/index.html`),
    /// making single-row direct open unsafe without user confirmation.
    fn has_ambiguous_path_seam(&self, a: usize, pane: &Range<i32>, upper_end: i32) -> bool {
        let b = a + 1;
        let width = pane.end - pane.start;
        if width < 24
            || b >= self.rows.len()
            || !self.pane_clean(a, pane)
            || !self.pane_clean(b, pane)
            || self.rows[a].has_unconfirmed_border(pane)
            || self.rows[b].has_unconfirmed_border(pane)
        {
            return false;
        }
        let Some(lower_start) = self.first_non_blank(b, pane) else {
            return false;
        };
        let p = pane.end - upper_end;
        let i = lower_start - pane.start;
        let repeated_pad = (1..=12.min(width / 4)).contains(&p)
            && upper_end >= pane.start + (width * 3 / 4)
            && self.has_repeated_right_margin(a, pane, upper_end, lower_start);
        let pad_ok = (1..=4.min(width / 10)).contains(&p) || repeated_pad;
        let indent_ok = i == 0
            || ((1..=8.min(width / 5)).contains(&i)
                && self.matches_block_indent(a, pane, lower_start));
        if !pad_ok || !indent_ok {
            return false;
        }
        let traced = self.traced_url_before(a, pane, upper_end);
        let starts = schemes(&traced, 0..traced.len());
        let Some(&first) = starts.first() else {
            return false;
        };
        let mut current = first;
        for &next in &starts[1..] {
            if unbalanced_close(&traced[current..next]).is_some() {
                current = next;
            }
        }
        let raw_url = &traced[current..];
        if !crate::url::authority_ends(raw_url) {
            return false;
        }
        let last_seg = raw_url.rsplit(['/', '?', '#']).next().unwrap_or("");
        let upper_supports_word = has_intra_word_break(last_seg)
            || raw_url.ends_with(['-', '_', '?', '&', '=', '#'])
            || ((repeated_pad || i > 0) && !last_seg.is_empty())
            || (last_seg.len() >= 6 && last_seg.bytes().all(|b| b.is_ascii_alphanumeric()));
        if !upper_supports_word {
            return false;
        }
        let (run, _) = self.rows[b].ascii_url_run(lower_start..pane.end);
        if run.is_empty() || is_path_line_diagnostic(&run) {
            return false;
        }
        let clean = crate::url::trim_end(&run);
        clean.contains('/')
            && !clean.starts_with(['/', '.', '~'])
            && clean
                .as_bytes()
                .first()
                .is_some_and(|ch| ch.is_ascii_lowercase() || ch.is_ascii_digit())
            && is_standalone_file_path(clean, p, i)
    }

    /// Collects unclosed prose opening brackets from preceding continuous content rows strictly
    /// within the same verified `pane`, stopping at blank pane slices, rules, prompts, or borders.
    pub(crate) fn prior_pane_openers(&self, first_row: i32, touch_col: i32) -> Vec<char> {
        let Some(pos) = self.index(first_row) else {
            return Vec::new();
        };
        let Some(pane) = self.pane(pos, touch_col) else {
            return Vec::new();
        };
        if !self.pane_clean(pos, &pane) || self.rows[pos].has_unconfirmed_border(&pane) {
            return Vec::new();
        }
        let limit = pos.saturating_sub(4);
        let mut slice_start = pos;
        for idx in (limit..pos).rev() {
            if self.pane(idx, pane.start).as_ref() != Some(&pane)
                || !self.pane_clean(idx, &pane)
                || self.rows[idx].has_unconfirmed_border(&pane)
            {
                break;
            }
            let Some(seg) = self.rows[idx].segment(&pane) else {
                break;
            };
            let trimmed = seg.trim();
            if trimmed.is_empty() || horizontal_rule(trimmed) || is_prompt(seg.trim_start()) {
                break;
            }
            slice_start = idx;
        }
        let mut stack = Vec::new();
        for row in &self.rows[slice_start..pos] {
            if let Some(seg) = row.segment(&pane) {
                push_prose_brackets(&seg, &mut stack);
            }
        }
        stack
    }

    /// Lays the reported lines over the grid; any mismatch discards the whole hint.
    fn verify(&self, hint: &PaneLines) -> Option<Hint> {
        let pane = hint.left_col..hint.right_col;
        if pane.start < 0 || pane.end > self.columns || pane.is_empty() {
            return None;
        }
        let first = self.index(hint.top_row)?;
        let mut joins = Vec::new();
        let mut i = first;
        'lines: for line in &hint.lines {
            let mut rest = line.as_str();
            loop {
                let Some(row) = self.rows.get(i) else {
                    break 'lines;
                };
                let segment = row.segment(&pane)?;
                let continues = rest.len() > segment.len()
                    && rest.starts_with(segment.as_str())
                    && !rest[segment.len()..].trim_end().is_empty();
                i += 1;
                if continues {
                    joins.push(true);
                    rest = &rest[segment.len()..];
                } else {
                    if segment.trim_end() != rest.trim_end() {
                        return None;
                    }
                    joins.push(false);
                    break;
                }
            }
        }
        Some(Hint { pane, first, joins })
    }

    /// The address text that ends at the upper row's pane edge, followed up through earlier rows
    /// filled with address characters.
    fn address_before(&self, a: usize, pane: &Range<i32>) -> String {
        let width = usize::try_from(pane.end - pane.start).unwrap_or(0);
        let mut parts = vec![upper_tail(&self.rows[a], pane)];
        let mut i = a;
        while i > 0 && parts.len() < MAX_CHAIN && parts.last().is_some_and(|t| t.len() == width) {
            i -= 1;
            let tail = upper_tail(&self.rows[i], pane);
            if tail.is_empty() {
                break;
            }
            parts.push(tail);
        }
        parts.reverse();
        parts.concat()
    }

    /// Whether the row boundary after row `a` falls inside an address's host or port.
    fn inside_authority(&self, a: usize, pane: &Range<i32>) -> bool {
        let text = self.address_before(a, pane);
        text.rfind("://")
            .is_some_and(|i| !text[i + 3..].contains(['/', '?', '#']))
    }

    /// Whether the upper row `a` continues on the next row within `pane`. Otherwise the evidence
    /// for the edge of an address that ends at the upper row's pane edge, and for one that starts
    /// at the lower row's pane edge.
    fn join(&self, a: usize, pane: &Range<i32>) -> Result<Joined, Stop> {
        use TextEdge::{Cut, Margin, Separated};
        let b = a + 1;
        if b >= self.rows.len() {
            return Err(Stop::new(Cut, Cut));
        }
        if let Some(hint) = &self.hint
            && hint.pane == *pane
            && a >= hint.first
            && b - hint.first < hint.joins.len()
        {
            if hint.joins[a - hint.first] {
                return Ok(Joined {
                    kind: Join::Pane,
                    upper_end: pane.end,
                    lower_start: pane.start,
                });
            }
            // Its own line, though the program may still have cut it at the edge.
            return Err(Stop::new(Separated, Separated));
        }
        let (upper, lower) = (&self.rows[a], &self.rows[b]);
        if *pane == (0..self.columns) && upper.wraps {
            return Ok(Joined {
                kind: Join::Wrap,
                upper_end: pane.end,
                lower_start: pane.start,
            });
        }
        if !self.pane_clean(b, pane) {
            return Err(Stop::new(Margin, Margin));
        }
        if !self.pane_clean(a, pane) {
            let (run, _) = lower.leading_run(pane);
            let opener = run.trim_start_matches(['(', '[', '<', '{', '"', '\'', '`']);
            let upper_touches = upper.char_at(pane.end - 1).is_some_and(url_char);
            let lower_edge = if !upper_touches || starts_web_address(opener) {
                Separated
            } else {
                Margin
            };
            return Err(Stop::new(Margin, lower_edge));
        }
        let upper_end = self.last_non_blank_end(a, pane);
        let lower_start = self.first_non_blank(b, pane).unwrap_or(pane.end);
        if upper_end < pane.end {
            if lower_start < pane.end
                && let Some(joined) = self.join_margin(a, pane, upper_end, lower_start)
            {
                return Ok(joined);
            }
            return Err(Stop::new(Separated, Separated));
        }
        match upper.char_at(pane.end - 1) {
            Some(c) if c.is_ascii() && url_char(c) => {}
            // A letter outside ASCII may still be part of an address cut by the edge, but such
            // rows are never joined by inference.
            Some(c) if url_char(c) => return Err(Stop::new(Margin, Separated)),
            // Nothing that could be a cut address touches the edge.
            _ => return Err(Stop::new(Separated, Separated)),
        }
        if upper.has_unconfirmed_border(pane) || lower.has_unconfirmed_border(pane) {
            return Err(Stop::new(Margin, Separated));
        }
        let segment = lower.segment(pane).unwrap_or_default();
        let content = segment.trim_start_matches(char::is_whitespace);
        // The row below is empty, a prompt or a rule: the upper address may have ended there, or been
        // cut by the edge.
        if segment.trim().is_empty() || is_prompt(&segment) || horizontal_rule(&segment) {
            return Err(Stop::new(Separated, Separated));
        }
        let opener = content.trim_start_matches(['(', '[', '<', '{', '"', '\'', '`']);
        if starts_web_address(opener) {
            // The next row starts a new address. Without a wrap marker or the pane's own lines it is
            // taken as one even after an open query value such as `?next=`.
            return Err(Stop::new(Separated, Separated));
        }
        if lower_start > pane.start {
            if let Some(joined) = self.join_margin(a, pane, upper_end, lower_start) {
                return Ok(joined);
            }
            return Err(Stop::new(Margin, Separated));
        }
        let (run, end) = lower.leading_run(pane);
        let tail = upper_tail(upper, pane);
        if run.is_empty() || !run.is_ascii() || content.len() != segment.len() {
            // Not an address continuation, but the upper address may still be cut by the edge.
            return Err(Stop::new(Margin, Separated));
        }
        if end < pane.end && !(end..pane.end).all(|col| lower.blank(col)) {
            // Words after the run: either the address ended on the upper row or it is cut.
            return Err(Stop::new(Margin, Margin));
        }
        if self.inside_authority(a, pane) && !run.starts_with(['/', '?', '#']) {
            // Joining here would change the host or port; a path, query or fragment starting the
            // next row leaves them as they are.
            return Err(Stop::new(Margin, Margin));
        }
        if let Some(i) = run.find("://")
            && !splits_scheme(&tail, &run[..i])
        {
            // An address of its own inside the next row's run.
            return Err(Stop::new(Margin, Separated));
        }
        // An upper row ending in sentence punctuation continues only into a full row or into
        // query syntax.
        let continues = crate::url::trim_end(&tail).len() == tail.len()
            || tail.ends_with(['/', '?', '&', '=', '#'])
            || run.starts_with(['?', '&', '#'])
            || end == pane.end
            || run.contains(['=', '&', '%']);
        if !continues {
            return Err(Stop::new(Margin, Margin));
        }
        Ok(Joined {
            kind: Join::Inferred,
            upper_end: pane.end,
            lower_start: pane.start,
        })
    }

    pub fn chain(&self, touch_row: i32, touch_col: i32) -> Option<Chain> {
        let t = self.index(touch_row)?;
        let pane = self.pane(t, touch_col)?;
        let (mut top, mut bottom) = (t, t);
        let mut steps: Vec<(usize, Joined)> = Vec::new();
        let mut left = loop {
            if bottom - top + 1 >= MAX_CHAIN {
                break TextEdge::Cut;
            }
            if top == 0 {
                // Nothing above is known, but a row starting with an address starts it.
                let (run, _) = self.rows[0].leading_run(&pane);
                break if run.contains("://") {
                    TextEdge::Separated
                } else {
                    TextEdge::Cut
                };
            }
            match self.join(top - 1, &pane) {
                Ok(step) => {
                    top -= 1;
                    steps.push((top, step));
                }
                Err(stop) => break stop.lower,
            }
        };
        let mut stopped = false;
        let mut right = loop {
            if bottom - top + 1 >= MAX_CHAIN {
                break TextEdge::Cut;
            }
            match self.join(bottom, &pane) {
                Ok(step) => {
                    steps.push((bottom, step));
                    bottom += 1;
                }
                Err(stop) => {
                    stopped = true;
                    break stop.upper;
                }
            }
        };
        steps.sort_by_key(|(idx, _)| *idx);

        // In a mixed chain that includes any `Join::Margin` seam, validate every `Join::Inferred`
        // seam with the same margin/tail rules so diagnostics or unrelated words after a full
        // continuation row are never swallowed and touch points stay symmetric across rows.
        let mut margin_verified_tail = false;
        if steps.iter().any(|(_, s)| s.kind == Join::Margin) {
            margin_verified_tail = true;
            let mut pos = 0;
            while pos < steps.len() {
                let (idx, step) = steps[pos];
                if step.kind == Join::Inferred {
                    if self
                        .join_margin(idx, &pane, step.upper_end, step.lower_start)
                        .is_some()
                    {
                        // Keep `Join::Inferred` on `p == 0 && i == 0` full-width seams so candidate
                        // truncation checks know the upper row touched `pane.end`.
                    } else if t <= idx {
                        steps.truncate(pos);
                        bottom = idx;
                        stopped = true;
                        right = TextEdge::Separated;
                        break;
                    } else {
                        steps.drain(..=pos);
                        top = idx + 1;
                        left = TextEdge::Separated;
                        continue;
                    }
                }
                pos += 1;
            }
            if !steps.iter().any(|(_, s)| s.kind == Join::Margin) {
                margin_verified_tail = false;
            }
        }

        let mut suspect_seams = Vec::new();
        if stopped {
            let bottom_end = self.last_non_blank_end(bottom, &pane);
            if bottom_end < pane.end && self.has_ambiguous_path_seam(bottom, &pane, bottom_end) {
                suspect_seams.push((self.rows[bottom].row, bottom_end));
            }
        }

        let maybe_cut = stopped && !self.rows[bottom].blank(pane.end - 1);
        let mut text = String::new();
        let mut cells = Vec::new();
        let mut touch = None;
        for (offset, row) in self.rows[top..=bottom].iter().enumerate() {
            let idx = top + offset;
            let slice_start = if idx == top {
                pane.start
            } else {
                steps[offset - 1].1.lower_start
            };
            let slice_end = if idx == bottom {
                pane.end
            } else {
                steps[offset].1.upper_end
            };
            if slice_start >= slice_end {
                return None;
            }
            let first = row.cell(slice_start)?;
            let last = row.cell(slice_end - 1)?;
            if first.start != slice_start || last.end != slice_end {
                return None;
            }
            for cell in &row.cells[row.at[slice_start as usize]..=row.at[(slice_end - 1) as usize]]
            {
                if row.row == touch_row && (cell.start..cell.end).contains(&touch_col) {
                    touch = Some(cells.len());
                }
                let start = text.len();
                text.push_str(&row.text[cell.bytes.clone()]);
                cells.push(Glyph {
                    span: GridSpan {
                        row: row.row,
                        start_col: cell.start,
                        end_col: cell.end,
                    },
                    bytes: start..text.len(),
                });
            }
        }
        let step_triples: Vec<(i32, i32, Join)> = steps
            .iter()
            .map(|(idx, step)| (self.rows[*idx].row, step.upper_end, step.kind))
            .collect();
        let joins = steps
            .into_iter()
            .map(|(idx, step)| (self.rows[idx].row, step.kind))
            .collect();
        Some(Chain {
            line: Line::new(text, cells, touch?),
            left,
            right,
            joins,
            steps: step_triples,
            suspect_seams,
            margin_verified_tail,
            pane_end: pane.end,
            bordered: pane.end < self.columns,
            maybe_cut,
        })
    }

    /// Builds a single-row fallback chain within `touch_row`'s verified pane when a multi-row
    /// chain failed URL validation downstream (such as an uncompleted `%` escape on a continuation
    /// row), preserving `full.steps` and `full.suspect_seams` so `seam_failed` / `suspect_seam`
    /// still prevent unconfirmed direct open.
    pub(crate) fn single_row_chain(
        &self,
        touch_row: i32,
        touch_col: i32,
        full: &Chain,
    ) -> Option<Chain> {
        if full.steps.is_empty() {
            return None;
        }
        let t = self.index(touch_row)?;
        let pane = self.pane(t, touch_col)?;
        if !self.pane_clean(t, &pane) || self.last_non_blank_end(t, &pane) >= pane.end {
            return None;
        }
        let left = if full.steps.first().is_some_and(|s| s.0 == touch_row) {
            full.left
        } else if t > 0
            && full
                .steps
                .iter()
                .any(|&(r, _, k)| r == self.rows[t - 1].row && matches!(k, Join::Pane | Join::Wrap))
            && self.rows[t - 1].blank(pane.end - 1)
        {
            TextEdge::Separated
        } else {
            TextEdge::Margin
        };
        let row = &self.rows[t];
        let first = row.cell(pane.start)?;
        let last = row.cell(pane.end - 1)?;
        if first.start != pane.start || last.end != pane.end {
            return None;
        }
        let mut text = String::new();
        let mut cells = Vec::new();
        let mut touch = None;
        for cell in &row.cells[row.at[pane.start as usize]..=row.at[(pane.end - 1) as usize]] {
            if (cell.start..cell.end).contains(&touch_col) {
                touch = Some(cells.len());
            }
            let start = text.len();
            text.push_str(&row.text[cell.bytes.clone()]);
            cells.push(Glyph {
                span: GridSpan {
                    row: row.row,
                    start_col: cell.start,
                    end_col: cell.end,
                },
                bytes: start..text.len(),
            });
        }
        Some(Chain {
            line: Line::new(text, cells, touch?),
            left,
            right: TextEdge::Separated,
            joins: Vec::new(),
            steps: full.steps.clone(),
            suspect_seams: full.suspect_seams.clone(),
            margin_verified_tail: false,
            pane_end: pane.end,
            bordered: pane.end < self.columns,
            maybe_cut: false,
        })
    }
}

fn dividers(rows: &[Row], i: usize, columns: i32) -> Vec<i32> {
    // The terminal wrapped this row across its full width, so it cannot be split into panes;
    // a `|` or box column here is log or tree decoration.
    if rows[i].wraps || i.checked_sub(1).is_some_and(|p| rows[p].wraps) {
        return Vec::new();
    }
    let at = |r: Option<usize>, col: i32| r.and_then(|r| rows.get(r)).and_then(|r| r.char_at(col));
    (0..columns)
        .filter(|&col| match at(Some(i), col) {
            Some('|') => (0..=2).any(|start| {
                (0..3).all(|k| {
                    (i + k)
                        .checked_sub(start)
                        .is_some_and(|r| at(Some(r), col) == Some('|'))
                })
            }),
            Some(c) if vertical(c) => {
                at(i.checked_sub(1), col).is_some_and(vertical)
                    || at(Some(i + 1), col).is_some_and(vertical)
            }
            _ => false,
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::TextRow;

    fn make_rows(lines: &[&str], columns: i32) -> Vec<TextRow> {
        lines
            .iter()
            .enumerate()
            .map(|(idx, line)| {
                let mut layout = Vec::new();
                let mut used = 0i32;
                for c in line.chars() {
                    let w: u8 = if c.is_ascii() { 1 } else { 2 };
                    layout.extend([w, c.len_utf16() as u8]);
                    used += i32::from(w);
                }
                let pad = usize::try_from(columns - used).unwrap();
                layout.extend([1, 1].repeat(pad));
                TextRow {
                    row: idx as i32,
                    start_col: 0,
                    wraps_next: false,
                    text: format!("{line}{}", " ".repeat(pad)),
                    layout,
                }
            })
            .collect()
    }

    #[test]
    fn upward_margin_trace_keeps_internal_chain_steps_identical_across_all_starting_rows() {
        // R6 Section 2: 27 cols, row 1 = `https://example.org/a` (21 cols, p=6),
        // row 2 = `1234567890123456789%2` (21 cols, p=6), row 3 = `Fabc` (4 cols).
        for (row0, expected_steps) in [
            ("", vec![]),
            ("- a new list item now", vec![]),
            ("    a new line begins", vec![]),
            (
                "plain paragraph words",
                vec![(1, 21, Join::Margin), (2, 21, Join::Margin)],
            ),
        ] {
            let rows = make_rows(
                &[
                    row0,
                    "https://example.org/a",
                    "1234567890123456789%2",
                    "Fabc",
                    "",
                ],
                27,
            );
            let grid = Grid::read(&rows, 27, None).unwrap();
            let s1 = grid.chain(1, 5).unwrap().steps;
            let s2 = grid.chain(2, 2).unwrap().steps;
            let s3 = grid.chain(3, 1).unwrap().steps;
            assert_eq!(s1, expected_steps, "row0={row0:?} from row 1");
            assert_eq!(s2, expected_steps, "row0={row0:?} from row 2");
            assert_eq!(s3, expected_steps, "row0={row0:?} from row 3");
        }

        // Unmatched continuation indentation on row 2 (`    123456789012345%2`) also records zero
        // internal seams regardless of whether `chain` starts on row 1, row 2, or row 3.
        let indented_rows = make_rows(
            &[
                "plain paragraph words",
                "https://example.org/a",
                "    123456789012345%2",
                "Fabc",
                "",
            ],
            27,
        );
        let grid_ind = Grid::read(&indented_rows, 27, None).unwrap();
        assert!(grid_ind.chain(1, 5).unwrap().steps.is_empty());
        assert!(grid_ind.chain(2, 5).unwrap().steps.is_empty());
        assert!(grid_ind.chain(3, 1).unwrap().steps.is_empty());
    }
}
