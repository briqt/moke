// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::grid::{Chain, Grid, Join};
use std::ops::Range;

pub(crate) struct Glyph {
    pub span: GridSpan,
    pub bytes: Range<usize>,
}

pub(crate) struct Line {
    text: String,
    cells: Vec<Glyph>,
    touch: usize,
}

/// An address around the touch.
struct Found<'a> {
    cells: Range<usize>,
    uri: &'a str,
    forward: Option<ForwardEndpoint>,
    /// The address, or the unbroken text it ends in, runs to the end of the text, so it may continue past
    /// the edge.
    reaches_edge: bool,
    /// There is truncation or unclosed-authority evidence at the right end of the address.
    right_cut: bool,
    /// The unbroken token contains invisible/control/variation-selector characters or unapproved
    /// glued schemes, so external open/forward/share actions must be withheld.
    unsafe_token: bool,
    /// Its extent is certain by every rule of `Line::certain`.
    certain: bool,
}

fn unsafe_token_char(c: char) -> bool {
    c.is_control() || url::invisible_control(c) || url::variation_selector(c)
}

fn scheme_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '+' | '.' | '-')
}

/// Where each address starts within `range`: the first scheme of any kind, then every later `http` or
/// `https` scheme.
pub(crate) fn schemes(text: &str, range: Range<usize>) -> Vec<usize> {
    let mut starts = Vec::new();
    let mut from = range.start;
    while let Some(i) = text[from..range.end].find("://") {
        let colon = from + i;
        let scheme = range.start + text[range.start..colon].trim_end_matches(scheme_char).len();
        if starts.is_empty() || url::web_scheme(&text[scheme..colon]) {
            starts.push(scheme);
        }
        from = colon + 3;
    }
    starts
}

/// Every byte offset within `range` where any valid RFC 3986 `scheme://`
/// (`[A-Za-z][A-Za-z0-9+.-]*://`) or a literal `http://` / `https://` (in any letter case, even
/// glued onto letters, digits, `.`, `+`, or `-`) begins.
fn all_schemes(text: &str, range: Range<usize>) -> Vec<usize> {
    let bytes = text.as_bytes();
    let mut starts = Vec::new();
    let mut from = range.start;
    while let Some(i) = text[from..range.end].find("://") {
        let colon = from + i;
        let run_start = range.start + text[range.start..colon].trim_end_matches(scheme_char).len();
        if let Some(rel) = text[run_start..colon].find(|c: char| c.is_ascii_alphabetic()) {
            let s = run_start + rel;
            if !starts.contains(&s) {
                starts.push(s);
            }
        }
        let literal = if colon >= range.start + 5
            && bytes[colon - 5..colon].eq_ignore_ascii_case(b"https")
        {
            Some(colon - 5)
        } else if colon >= range.start + 4 && bytes[colon - 4..colon].eq_ignore_ascii_case(b"http")
        {
            Some(colon - 4)
        } else {
            None
        };
        if let Some(s) = literal
            && !starts.contains(&s)
        {
            starts.push(s);
        }
        from = colon + 3;
    }
    starts.sort_unstable();
    starts
}

/// Whether `head` (from the start of an outer address up to an embedded scheme) ends right at the
/// value start of a top-level query parameter (`?name=` or `&name=`, with no `#`, no extra `?`,
/// and no earlier embedded `://` in the query).
fn query_value_start(head: &str) -> bool {
    if head.contains('#') || head.matches("://").count() != 1 {
        return false;
    }
    let Some((_, query)) = head.split_once('?') else {
        return false;
    };
    if query.contains('?') {
        return false;
    }
    let item = query.rsplit('&').next().unwrap_or("");
    item.strip_suffix('=').is_some_and(|name| {
        !name.is_empty()
            && name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
    })
}

fn closer(open: char) -> Option<char> {
    Some(match open {
        '(' => ')',
        '[' => ']',
        '{' => '}',
        '<' => '>',
        '"' => '"',
        '\'' => '\'',
        '`' => '`',
        '\u{201c}' => '\u{201d}',
        '\u{2018}' => '\u{2019}',
        '\u{300c}' => '\u{300d}',
        '\u{300a}' => '\u{300b}',
        '\u{3010}' => '\u{3011}',
        '\u{ff08}' => '\u{ff09}',
        _ => return None,
    })
}

pub(crate) fn is_closing_wrapper(c: char) -> bool {
    matches!(
        c,
        ')' | ']'
            | '}'
            | '>'
            | '"'
            | '\''
            | '`'
            | '\u{201d}'
            | '\u{2019}'
            | '\u{300d}'
            | '\u{300f}'
            | '\u{300b}'
            | '\u{3011}'
            | '\u{ff09}'
    )
}

const BRACKETS: [(char, char); 8] = [
    ('(', ')'),
    ('[', ']'),
    ('{', '}'),
    ('<', '>'),
    ('\u{300c}', '\u{300d}'),
    ('\u{300a}', '\u{300b}'),
    ('\u{3010}', '\u{3011}'),
    ('\u{ff08}', '\u{ff09}'),
];

/// Bracket pairs that can wrap multi-word prose across spaces or wrapped lines (excluding `<...>`
/// so shell redirections or comparisons like `a < b` never pair with a trailing `>`).
const PROSE_BRACKETS: [(char, char); 8] = [
    ('(', ')'),
    ('[', ']'),
    ('{', '}'),
    ('\u{300c}', '\u{300d}'),
    ('\u{300e}', '\u{300f}'),
    ('\u{300a}', '\u{300b}'),
    ('\u{3010}', '\u{3011}'),
    ('\u{ff08}', '\u{ff09}'),
];

pub(crate) fn push_prose_brackets(text: &str, stack: &mut Vec<char>) {
    for c in text.chars() {
        if let Some((_, close)) = PROSE_BRACKETS.iter().find(|(o, _)| *o == c) {
            stack.push(*close);
        } else if PROSE_BRACKETS.iter().any(|(_, close)| *close == c) && stack.last() == Some(&c) {
            stack.pop();
        }
    }
}

fn is_prose_closer(c: char) -> bool {
    PROSE_BRACKETS.iter().any(|(_, close)| *close == c)
}

fn matched_by_prior_openers(mut stack: Vec<char>, closers: &str) -> bool {
    if closers.is_empty() {
        return false;
    }
    for c in closers.chars() {
        if !is_prose_closer(c) || stack.pop() != Some(c) {
            return false;
        }
    }
    true
}

/// Number of still-open brackets at the end of `text`, or `None` if any closing bracket in `text`
/// is unmatched or mismatched.
fn bracket_depth(text: &str) -> Option<usize> {
    let mut open = Vec::new();
    for c in text.chars() {
        if let Some((_, close)) = BRACKETS.iter().find(|(o, _)| *o == c) {
            open.push(*close);
        } else if BRACKETS.iter().any(|(_, close)| *close == c) && open.pop() != Some(c) {
            return None;
        }
    }
    Some(open.len())
}

/// Whether every bracket in `text` is closed in order.
fn balanced(text: &str) -> bool {
    bracket_depth(text) == Some(0)
}

/// Where `text` closes a round or square bracket it did not open.
pub(crate) fn unbalanced_close(text: &str) -> Option<usize> {
    let mut depth = 0i32;
    for (i, c) in text.char_indices() {
        match c {
            '(' | '[' => depth += 1,
            ')' | ']' if depth > 0 => depth -= 1,
            ')' | ']' => return Some(i),
            _ => {}
        }
    }
    None
}

pub(crate) fn sentence_mark(c: char) -> bool {
    matches!(
        c,
        '.' | ','
            | ';'
            | ':'
            | '!'
            | '?'
            | '\u{3002}'
            | '\u{ff0c}'
            | '\u{ff1b}'
            | '\u{ff1a}'
            | '\u{ff01}'
            | '\u{ff1f}'
            | '\u{3001}'
    )
}

fn cjk_char(c: char) -> bool {
    matches!(
        c,
        '\u{3040}'..='\u{30ff}'
            | '\u{3400}'..='\u{4dbf}'
            | '\u{4e00}'..='\u{9fff}'
            | '\u{ac00}'..='\u{d7af}'
            | '\u{f900}'..='\u{faff}'
            | '\u{20000}'..='\u{323af}'
    )
}

fn fullwidth_clause_punct(c: char) -> bool {
    matches!(
        c,
        '\u{ff1a}' | '\u{ff0c}' | '\u{3002}' | '\u{3001}' | '\u{ff1b}' | '\u{ff01}' | '\u{ff1f}'
    )
}

fn prose_cjk_or_letter(c: char) -> bool {
    cjk_char(c)
        || (!c.is_ascii()
            && c.is_alphabetic()
            && !('\u{ff00}'..='\u{ffef}').contains(&c)
            && !url::invisible_control(c))
}

/// Whether `s` consists of one or more complete, balanced bracket groups (`[b](https://...)`)
/// followed only by clean trailing sentence/clause prose `post_ok`.
fn adjacent_bracket_groups(mut s: &str, post_ok: impl Fn(&str) -> bool) -> bool {
    let mut groups = 0usize;
    while let Some(first) = s.chars().next()
        && let Some((_, first_close)) = BRACKETS.iter().find(|(o, _)| *o == first)
    {
        let mut stack = vec![*first_close];
        let mut end_idx = None;
        for (idx, ch) in s[first.len_utf8()..].char_indices() {
            if let Some((_, close)) = BRACKETS.iter().find(|(o, _)| *o == ch) {
                stack.push(*close);
            } else if BRACKETS.iter().any(|(_, close)| *close == ch) {
                if stack.pop() != Some(ch) {
                    return false;
                }
                if stack.is_empty() {
                    end_idx = Some(first.len_utf8() + idx + ch.len_utf8());
                    break;
                }
            }
        }
        let Some(next_start) = end_idx else {
            return false;
        };
        groups += 1;
        s = &s[next_start..];
    }
    groups > 0 && post_ok(s)
}

/// Whether `mark` followed by `rest` inside the same unbroken token is a clean sentence mark or
/// full-width clause punctuation continuing into genuine non-ASCII prose (never ASCII, full-width
/// digits/Latin/punctuation lookalikes `\u{ff00}..=\u{ffef}`, or invisible/control characters).
/// Once a full-width clause mark transitions into CJK prose, trailing CJK quote marks belong to
/// that surrounding prose rather than URL authority truncation.
fn prose_after_clause_mark(mark: char, rest: &str) -> bool {
    if !sentence_mark(mark) {
        return false;
    }
    let mut chars = rest.chars();
    let Some(first) = chars.next() else {
        return true;
    };
    !mark.is_ascii()
        && mark != '\u{3001}'
        && prose_cjk_or_letter(first)
        && chars.all(|c| {
            fullwidth_clause_punct(c)
                || (!c.is_ascii()
                    && !c.is_control()
                    && !url::invisible_control(c)
                    && !('\u{ff00}'..='\u{ffef}').contains(&c))
        })
}

/// Clean non-ASCII CJK prose or label/clause punctuation immediately before `address`:
/// - contains no `://`, `@`, `/`, `=`, `|`, `\`, or control/invisible characters;
/// - either ends with full-width punctuation (`：`, `，`, `。`, `、`, `；`, `！`, `？`) or ASCII `:`
///   after non-ASCII CJK/letter label characters (no glued ASCII alphanumerics right before scheme),
/// - or consists of non-ASCII CJK characters directly preceding literal `http://` or `https://`.
fn clean_cjk_prefix(before: &str, address: &str) -> bool {
    if before.is_empty()
        || before.contains("://")
        || before.chars().any(|c| {
            c.is_control() || url::invisible_control(c) || matches!(c, '@' | '/' | '=' | '|' | '\\')
        })
    {
        return false;
    }
    if let Some(stem) = before.strip_suffix(':') {
        return !stem.is_empty() && stem.chars().all(prose_cjk_or_letter);
    }
    if let Some(last) = before.chars().next_back()
        && fullwidth_clause_punct(last)
    {
        let stem = &before[..before.len() - last.len_utf8()];
        return !stem.is_empty()
            && stem.chars().any(prose_cjk_or_letter)
            && stem
                .chars()
                .all(|c| prose_cjk_or_letter(c) || fullwidth_clause_punct(c));
    }
    (address.starts_with("http://") || address.starts_with("https://"))
        && before.chars().next_back().is_some_and(cjk_char)
        && before
            .chars()
            .all(|c| cjk_char(c) || fullwidth_clause_punct(c))
}

impl Line {
    pub(crate) fn new(text: String, cells: Vec<Glyph>, touch: usize) -> Self {
        Self { text, cells, touch }
    }

    fn read(snapshot: &TextSnapshot) -> Option<Self> {
        if snapshot.rows.is_empty() || snapshot.rows.len() > 255 || snapshot.columns <= 0 {
            return None;
        }
        let mut text = String::new();
        let mut cells = Vec::new();
        let mut touch = None;
        let mut units = 0usize;
        for (i, row) in snapshot.rows.iter().enumerate() {
            let more = i + 1 < snapshot.rows.len();
            if row.layout.is_empty()
                || !row.layout.len().is_multiple_of(2)
                || row.start_col < 0
                || (more && !row.wraps_next)
                || cells.len() + row.layout.len() / 2 > 4098
                || text.len().checked_add(row.text.len())? > (4096 + 255) * 4
            {
                return None;
            }
            if i > 0 && (snapshot.rows[i - 1].row.checked_add(1)? != row.row || row.start_col != 0)
            {
                return None;
            }
            let base = text.len();
            text.push_str(&row.text);
            let mut chars = row.text.char_indices().peekable();
            let mut col = row.start_col;
            for pair in row.layout.as_chunks::<2>().0 {
                let start = chars.peek().map_or(row.text.len(), |(index, _)| *index);
                let width = i32::from(pair[0]);
                let end_col = col.checked_add(width)?;
                let length = usize::from(pair[1]);
                if !(1..=2).contains(&width)
                    || end_col > snapshot.columns
                    || (length == 0
                        && !(row.wraps_next && width == 1 && end_col == snapshot.columns))
                {
                    return None;
                }
                units += length;
                if units > 4096 + 255 {
                    return None;
                }
                let mut remaining = length;
                while remaining > 0 {
                    remaining = remaining.checked_sub(chars.next()?.1.len_utf16())?;
                }
                let end = chars.peek().map_or(row.text.len(), |(index, _)| *index);
                if row.row == snapshot.touch_row && (col..end_col).contains(&snapshot.touch_col) {
                    touch = Some(cells.len());
                }
                cells.push(Glyph {
                    span: GridSpan {
                        row: row.row,
                        start_col: col,
                        end_col,
                    },
                    bytes: base + start..base + end,
                });
                col = end_col;
            }
            if chars.next().is_some() || (more && col != snapshot.columns) {
                return None;
            }
        }
        Some(Self {
            text,
            cells,
            touch: touch?,
        })
    }

    fn word(&self) -> Range<usize> {
        let row = self.cells[self.touch].span.row;
        let word_cell = |i: usize| {
            let cell = &self.cells[i];
            cell.span.row == row
                && self.text[cell.bytes.clone()]
                    .chars()
                    .next()
                    .is_some_and(|c| !c.is_whitespace())
        };
        let mut start = self.touch;
        let mut end = start + 1;
        if word_cell(start) {
            while start > 0 && word_cell(start - 1) {
                start -= 1;
            }
            while end < self.cells.len() && word_cell(end) {
                end += 1;
            }
        }
        start..end
    }

    /// The unbroken run of non-blank visible glyph cells around `self.touch`. A zero-width
    /// separator such as U+2028/U+2029 attached to a preceding visible glyph does not occupy its
    /// own blank column and never splits the token.
    fn token_cells(&self) -> Range<usize> {
        let is_visible_space_cell = |idx: usize| -> bool {
            let bytes = &self.cells[idx].bytes;
            !bytes.is_empty()
                && self.text[bytes.clone()]
                    .chars()
                    .all(|c| c.is_whitespace() && !url::invisible_control(c))
        };
        if is_visible_space_cell(self.touch) {
            return self.touch..self.touch;
        }
        let mut tok_first = self.touch;
        while tok_first > 0 && !is_visible_space_cell(tok_first - 1) {
            tok_first -= 1;
        }
        let mut tok_end = self.touch + 1;
        while tok_end < self.cells.len() && !is_visible_space_cell(tok_end) {
            tok_end += 1;
        }
        tok_first..tok_end
    }

    /// Whether the non-visible-whitespace character slice containing `self.touch` is a
    /// `scheme://`-shaped string tainted by control, invisible, or variation-selector characters.
    /// Splitting on visible whitespace characters prevents a space cell carrying a trailing
    /// zero-width mark (`"hello \u{200b}https://..."`) from tainting the independent plain word on
    /// its left while still keeping the mark attached to the URL on its right.
    fn is_unsafe_scheme_token(&self) -> bool {
        let is_visible_ws = |c: char| c.is_whitespace() && !url::invisible_control(c);
        let tap = &self.cells[self.touch].bytes;
        if tap.is_empty() || self.text[tap.clone()].starts_with(is_visible_ws) {
            return false;
        }
        let left = self.text[..tap.start]
            .rfind(is_visible_ws)
            .map_or(0, |i| i + self.text[i..].chars().next().unwrap().len_utf8());
        let right = self.text[tap.end..]
            .find(is_visible_ws)
            .map_or(self.text.len(), |i| tap.end + i);
        let tok = &self.text[left..right];
        if !tok.chars().any(unsafe_token_char) {
            return false;
        }
        let stripped: String = tok.chars().filter(|c| !unsafe_token_char(*c)).collect();
        !all_schemes(&stripped, 0..stripped.len()).is_empty()
    }

    /// The address around the touch, together with truncation, token-safety, and context-certainty
    /// assessments, plus any unsafe-token grid spans discovered before full URL parsing.
    fn link_with_risk(
        &self,
        left_edge: TextEdge,
        right_edge: TextEdge,
        border_after_end: bool,
        prior_openers: &[char],
    ) -> (Option<Found<'_>>, Option<Vec<GridSpan>>) {
        let tok_cells = self.token_cells();
        if tok_cells.is_empty() {
            return (None, None);
        }
        let token =
            self.cells[tok_cells.start].bytes.start..self.cells[tok_cells.end - 1].bytes.end;
        if token.is_empty() {
            return (None, None);
        }
        let has_invisible = self.text[token.clone()].chars().any(unsafe_token_char);
        let tap = &self.cells[self.touch].bytes;
        let stop = |c: char| url::delimiter(c) || c == '|';
        if tap.is_empty() || self.text[tap.clone()].chars().any(stop) {
            return (None, has_invisible.then(|| self.spans(tok_cells, true)));
        }
        // An unencoded vertical bar may be a pane border: the address never reaches across it.
        let left = self.text[..tap.start]
            .rfind(stop)
            .map_or(0, |i| i + self.text[i..].chars().next().unwrap().len_utf8());
        let right = self.text[tap.end..]
            .find(stop)
            .map_or(self.text.len(), |i| tap.end + i);
        let schemes = schemes(&self.text, left..right);
        let Some(&first) = schemes.first() else {
            return (None, has_invisible.then(|| self.spans(tok_cells, true)));
        };
        // A later scheme starts an address of its own only where the one before has visibly ended, at a
        // bracket it did not open (`[a](...)[b](...)`). Otherwise it is part of the address before it, as
        // in `?next=https://...` or `?next=(https://...)`, so no address is ever cut after an open bracket.
        let mut addresses = Vec::new();
        let mut current = first;
        for &next in &schemes[1..] {
            if let Some(cut) = unbalanced_close(&self.text[current..next]) {
                addresses.push(current..current + cut);
                current = next;
            }
        }
        addresses.push(current..right);
        let owner = addresses
            .iter()
            .rposition(|a| a.start <= tap.start)
            .unwrap_or(0);
        let Range { start, end } = addresses[owner].clone();
        let uri = url::trim_end(&self.text[start..end]);
        let uri_end = start + uri.len();
        let unsafe_token = has_invisible || !self.schemes_approved(token.clone(), start..uri_end);
        let risk_spans = unsafe_token.then(|| self.spans(tok_cells, true));

        // A pane border touching the address can hide its left-hand context.
        if self.text[left..first].ends_with(|c| matches!(c, '\u{2500}'..='\u{257f}')) {
            return (None, risk_spans);
        }
        if owner == 0 && left == 0 && !matches!(left_edge, TextEdge::Start | TextEdge::Separated) {
            return (None, risk_spans);
        }
        let reaches_edge = end == right && token.end == self.text.len();
        if reaches_edge && !matches!(right_edge, TextEdge::Separated) {
            return (None, risk_spans);
        }
        if tap.start < start || tap.end > uri_end {
            return (None, risk_spans);
        }
        let mut open_stack = prior_openers.to_vec();
        let prose_prefix_start = self.text[..start]
            .rfind(|c| c == '|' || matches!(c, '\u{2500}'..='\u{257f}'))
            .map_or(0, |i| i + self.text[i..].chars().next().unwrap().len_utf8());
        push_prose_brackets(&self.text[prose_prefix_start..start], &mut open_stack);
        let mut after = self.text[end..].chars();
        let next = after.next();
        let following = after.next();
        // An apostrophe inside a word, or a full-width dot inside the host that does not end the sentence
        // (browsers read it as a label separator), leaves only part of the address before it.
        if end == right {
            if next == Some('\'')
                && uri.ends_with(char::is_alphanumeric)
                && following.is_some_and(char::is_alphanumeric)
            {
                return (None, risk_spans);
            }
            if next.is_some_and(url::host_dot)
                && !url::authority_ends(uri)
                && following.is_some_and(|c| !c.is_whitespace())
            {
                let paired_sentence_close = next == Some('\u{3002}')
                    && matched_by_prior_openers(
                        open_stack.clone(),
                        &self.text[end + '\u{3002}'.len_utf8()..token.end],
                    );
                if !paired_sentence_close {
                    return (None, risk_spans);
                }
            }
        }
        let Some(forward) = url::parse(uri) else {
            return (None, risk_spans);
        };
        let base_cut =
            self.right_may_be_cut(token.clone(), start..uri_end, right_edge, border_after_end);
        let authority_cut = !url::authority_ends(uri)
            && !self.authority_right_complete(token.clone(), start..uri_end, base_cut, &open_stack);
        let right_cut = base_cut || authority_cut;
        let certain = !right_cut
            && !unsafe_token
            && self.certain(
                token.clone(),
                start..uri_end,
                left_edge,
                right_edge,
                border_after_end,
            );
        let Some(cells) = self.covering_cells(start..uri_end) else {
            return (None, risk_spans);
        };
        (
            Some(Found {
                cells,
                uri,
                forward,
                reaches_edge,
                right_cut,
                unsafe_token,
                certain,
            }),
            risk_spans,
        )
    }

    fn link(
        &self,
        left_edge: TextEdge,
        right_edge: TextEdge,
        border_after_end: bool,
        prior_openers: &[char],
    ) -> Option<Found<'_>> {
        self.link_with_risk(left_edge, right_edge, border_after_end, prior_openers)
            .0
    }

    /// Whether there is truncation evidence at the URL's right end: running into an unseparated
    /// right edge, an explicit truncation suffix (`..`, `…`, `~`), a bare colon right after a
    /// host without port (`https://host:`), or a nearby pane/box border within at most one blank.
    fn right_may_be_cut(
        &self,
        token: Range<usize>,
        address: Range<usize>,
        right_edge: TextEdge,
        border_after_end: bool,
    ) -> bool {
        if token.end == self.text.len() && !matches!(right_edge, TextEdge::Separated) {
            return true;
        }
        let subtoken_end = self.text[address.end..token.end]
            .find('|')
            .map_or(token.end, |i| address.end + i);
        let clean = |s: &str| -> String { s.chars().filter(|c| !unsafe_token_char(*c)).collect() };
        let clean_address = clean(&self.text[address.clone()]);
        let subtoken = clean(&self.text[address.start..subtoken_end]);
        let after = clean(&self.text[address.end..subtoken_end]);
        if url::host_only(&clean_address) && (after.starts_with(':') || after == "\u{ff1a}") {
            return true;
        }
        if clean_address.ends_with('~')
            || clean_address.ends_with("..")
            || (clean_address.ends_with('.') && after.starts_with('.'))
            || after.starts_with("..")
            || after.starts_with('…')
            || subtoken.ends_with(['~', '…'])
            || subtoken.ends_with("..")
        {
            return true;
        }
        self.border_near(subtoken_end, border_after_end)
    }

    /// Whitelist proving that a bare authority (`!url::authority_ends`) genuinely ended its host
    /// and port on the right rather than stopping at a full-width port, full-width host tail, or
    /// unpaired delimiter such as `https://docs.example.org>`.
    fn authority_right_complete(
        &self,
        token: Range<usize>,
        address: Range<usize>,
        base_cut: bool,
        open_stack: &[char],
    ) -> bool {
        if base_cut {
            return false;
        }
        let clean = |s: &str| -> String { s.chars().filter(|c| !unsafe_token_char(*c)).collect() };
        let before = clean(&self.text[token.start..address.start]);
        let after = clean(&self.text[address.end..token.end]);
        if after.is_empty() {
            return true;
        }
        if after.contains('|') {
            return false;
        }
        let full_token = clean(&self.text[token]);
        let full_token = full_token.as_str();
        let after = after.as_str();
        let address_text = &self.text[address];
        let post_ok = |post: &str| -> bool {
            if post.is_empty() {
                return true;
            }
            let Some(mark) = post.chars().next() else {
                return true;
            };
            mark != ':'
                && mark != '\u{ff1a}'
                && prose_after_clause_mark(mark, &post[mark.len_utf8()..])
        };

        // 1. Paired wrapper opened right before the address in the same token (`<...>`, `(...)`,
        // `"..."`, `（...。）`, `[a](https://a.example)[b](https://b.example)`).
        let tail = after.strip_prefix('\u{3002}').unwrap_or(after);
        if let Some(open) = before.chars().next_back()
            && let Some(close) = closer(open)
            && let Some(post) = tail.strip_prefix(close)
        {
            let asymmetric = !matches!(open, '"' | '\'' | '`');
            let quotes_ok = if !asymmetric {
                !post.contains(open)
            } else {
                balanced(full_token)
            };
            let post_valid =
                post_ok(post) || (asymmetric && adjacent_bracket_groups(post, post_ok));
            if quotes_ok && post_valid {
                return true;
            }
        }

        // 2. Closing prose brackets matched by an earlier opener on this line or immediately
        // preceding non-blank grid rows (`(…官网是\nhttps://www.example.tech。)`).
        let closer_bytes: usize = tail
            .chars()
            .take_while(|c| is_prose_closer(*c))
            .map(char::len_utf8)
            .sum();
        if closer_bytes > 0
            && matched_by_prior_openers(open_stack.to_vec(), &tail[..closer_bytes])
            && post_ok(&tail[closer_bytes..])
        {
            return true;
        }

        // 3. Clean sentence or full-width clause punctuation (never a port colon).
        let Some(mark) = after.chars().next() else {
            return true;
        };
        let rest = &after[mark.len_utf8()..];
        if url::host_only(address_text) && (mark == ':' || (mark == '\u{ff1a}' && rest.is_empty()))
        {
            return false;
        }
        prose_after_clause_mark(mark, rest)
    }

    /// Whether the surrounding prose and bracket boundaries of an already safety-approved `address`
    /// within `token` are canonical (`needs_confirm == false`). Caller guarantees `!unsafe_token`.
    fn certain(
        &self,
        token: Range<usize>,
        address: Range<usize>,
        left_edge: TextEdge,
        right_edge: TextEdge,
        border_after_end: bool,
    ) -> bool {
        let text = &self.text[token.clone()];
        if text.contains('|') || !balanced(text) {
            return false;
        }
        if token.start == 0 && !matches!(left_edge, TextEdge::Start | TextEdge::Separated) {
            return false;
        }
        if token.end == self.text.len() && !matches!(right_edge, TextEdge::Separated) {
            return false;
        }
        let before = &self.text[token.start..address.start];
        let after = &self.text[address.end..token.end];
        let address_text = &self.text[address];
        let wrapped = before
            .chars()
            .next_back()
            .and_then(closer)
            .is_some_and(|c| after.starts_with(c));
        if !wrapped {
            let label = before.strip_suffix(['=', ':']).is_some_and(|name| {
                !name.is_empty()
                    && name
                        .chars()
                        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
            });
            let cjk_before = clean_cjk_prefix(before, address_text);
            let ends = match after.chars().next() {
                None => true,
                Some(mark) => {
                    let rest = &after[mark.len_utf8()..];
                    !(url::host_only(address_text)
                        && (mark == ':' || (mark == '\u{ff1a}' && rest.is_empty())))
                        && prose_after_clause_mark(mark, rest)
                }
            };
            if !(before.is_empty() || label || cjk_before) || !ends {
                return false;
            }
        }
        if url::host_only(address_text) && (after.starts_with(':') || after == "\u{ff1a}") {
            return false;
        }
        if address_text.ends_with('~') || text.ends_with(['~', '…']) || text.ends_with("..") {
            return false;
        }
        !self.border_near(token.end, border_after_end)
    }

    /// Whether every scheme inside the `|`-delimited subtoken containing `address` is either
    /// `address` itself, at most one top-level `?name=` / `&name=` query value or properly closed
    /// single-level bracketed value inside `address`, or another address outside a paired wrapper
    /// around `address` within a balanced subtoken.
    fn schemes_approved(&self, token: Range<usize>, address: Range<usize>) -> bool {
        let sub_start = self.text[token.start..address.start]
            .rfind('|')
            .map_or(token.start, |i| token.start + i + 1);
        let sub_end = self.text[address.end..token.end]
            .find('|')
            .map_or(token.end, |i| address.end + i);
        let subtoken = sub_start..sub_end;
        let subtoken_balanced = balanced(&self.text[subtoken.clone()]);
        let address_balanced = balanced(&self.text[address.clone()]);
        let before = &self.text[subtoken.start..address.start];
        let after = &self.text[address.end..subtoken.end];
        let wrapped = before
            .chars()
            .next_back()
            .and_then(|open| {
                let close = closer(open)?;
                let quotes_ok = if matches!(open, '"' | '\'' | '`') {
                    before.matches(open).count() % 2 == 1 && after.matches(open).count() % 2 == 1
                } else {
                    subtoken_balanced
                };
                (quotes_ok && after.starts_with(close)).then_some(())
            })
            .is_some();
        let mut embedded = 0usize;
        for s in all_schemes(&self.text, subtoken) {
            if s == address.start {
                continue;
            }
            if address.contains(&s) {
                embedded += 1;
                if embedded > 1 || !address_balanced {
                    return false;
                }
                let head = &self.text[address.start..s];
                let depth = bracket_depth(head);
                let top_level_query = depth == Some(0) && query_value_start(head);
                let single_bracket = depth == Some(1)
                    && subtoken_balanced
                    && head.matches("://").count() == 1
                    && head.ends_with(|c| BRACKETS.iter().any(|(o, _)| *o == c));
                if !top_level_query && !single_bracket {
                    return false;
                }
            } else if !wrapped {
                return false;
            }
        }
        true
    }

    /// Whether a border (a box line or a vertical bar) follows `offset` on its row, after at most one
    /// blank; `at_end` tells whether a border follows the end of the text.
    fn border_near(&self, offset: usize, at_end: bool) -> bool {
        let index = self.cells.partition_point(|c| c.bytes.start < offset);
        let row = index
            .checked_sub(1)
            .and_then(|i| self.cells.get(i))
            .map(|c| c.span.row);
        let mut blanks = 0;
        for cell in &self.cells[index..] {
            if Some(cell.span.row) != row {
                return false;
            }
            match self.text[cell.bytes.clone()].chars().next() {
                Some(' ') if blanks == 0 => blanks += 1,
                Some(c) => return c == '|' || matches!(c, '\u{2500}'..='\u{257f}'),
                None => {}
            }
        }
        at_end
    }

    fn covering_cells(&self, bytes: Range<usize>) -> Option<Range<usize>> {
        let first = self
            .cells
            .iter()
            .position(|c| !c.bytes.is_empty() && c.bytes.start == bytes.start)?;
        let last = self
            .cells
            .iter()
            .rposition(|c| !c.bytes.is_empty() && c.bytes.end == bytes.end)?;
        Some(first..last + 1)
    }

    // Only a suffix inside a single engine glyph can be a combining mark.
    fn attached_mark(&self, offset: usize) -> bool {
        let index = self.cells.partition_point(|cell| cell.bytes.end <= offset);
        self.cells
            .get(index)
            .is_some_and(|cell| cell.bytes.start < offset)
    }

    fn spans(&self, range: Range<usize>, skip_pad: bool) -> Vec<GridSpan> {
        let mut spans: Vec<GridSpan> = Vec::new();
        for glyph in &self.cells[range] {
            if skip_pad && glyph.bytes.is_empty() {
                continue;
            }
            if let Some(last) = spans.last_mut()
                && last.row == glyph.span.row
                && last.end_col == glyph.span.start_col
            {
                last.end_col = glyph.span.end_col;
            } else {
                spans.push(glyph.span.clone());
            }
        }
        spans
    }
}

fn link_actions(forward: &Option<ForwardEndpoint>, caps: SelectionCaps) -> Vec<TextAction> {
    if forward.is_some() && !caps.can_forward {
        // A loopback address cannot be reached without forwarding.
        return copy_only();
    }
    let mut actions = Vec::new();
    if caps.can_open {
        if forward.is_none() {
            actions.push(TextAction::Open);
        } else {
            actions.push(TextAction::ForwardOpen);
        }
    }
    actions.extend([TextAction::CopyLink, TextAction::Share, TextAction::Paste]);
    actions
}

/// Copying the address is all it offers; paste stays reachable from the selection.
fn copy_only() -> Vec<TextAction> {
    vec![TextAction::CopyLink, TextAction::Paste]
}

fn url_hit(
    snapshot: &TextSnapshot,
    line: &Line,
    cells: Range<usize>,
    uri: &str,
    forward: Option<ForwardEndpoint>,
    caps: SelectionCaps,
) -> TextHit {
    TextHit {
        stamp: snapshot.stamp.clone(),
        spans: line.spans(cells, true),
        copy_text: uri.into(),
        entity: TextEntity::Url,
        path: None,
        url: Some(uri.into()),
        actions: link_actions(&forward, caps),
        forward,
        inferred: false,
        candidates: Vec::new(),
        joins: Vec::new(),
        may_be_cut: false,
        needs_confirm: false,
    }
}

/// Separates actual right-end truncation risk (`may_be_cut`) from non-cut context ambiguity
/// (`needs_confirm`), stripping external open/forward/share actions to copy-only when the host or
/// port itself may be truncated, when control/invisible/variation-selector characters appear in
/// the token, or when extra schemes are glued into the token outside approved query/bracket forms.
fn apply_uncertainty(hit: &mut TextHit, certain: bool, may_be_cut: bool, unsafe_token: bool) {
    hit.may_be_cut = may_be_cut;
    hit.needs_confirm = !certain && !may_be_cut && !unsafe_token;
    if unsafe_token || (may_be_cut && hit.url.as_deref().is_some_and(|u| !url::authority_ends(u))) {
        hit.actions = copy_only();
    }
}

pub(crate) fn authority_of(url: &str) -> Option<&str> {
    url.split_once("://")
        .and_then(|(_, rest)| rest.split(['/', '?', '#']).next())
}

/// The address up to an inferred row boundary, when that is valid itself, with actions computed
/// from that prefix's own end boundary.
fn prefix_at(
    chain: &Chain,
    cells: &Range<usize>,
    boundary: i32,
    join_kind: Join,
    unsafe_token: bool,
    caps: SelectionCaps,
) -> Option<LinkCandidate> {
    let line = &chain.line;
    let last = cells
        .clone()
        .rfind(|i| line.cells[*i].span.row <= boundary)?;
    let start = line.cells[cells.start].bytes.start;
    let raw_end = line.cells[last].bytes.end;
    let raw_prefix = &line.text[start..raw_end];
    let prefix = url::trim_end(raw_prefix);
    let forward = url::parse(prefix)?;
    let covered = line.covering_cells(start..start + prefix.len())?;
    let spans = line.spans(covered, true);
    let end_col = line.cells[last].span.end_col;
    let after = &raw_prefix[prefix.len()..];
    let boundary_cut = (end_col == chain.pane_end && join_kind == Join::Inferred)
        || (chain.bordered && chain.pane_end - end_col <= 1)
        || (url::host_only(prefix) && after.starts_with([':', '\u{ff1a}']))
        || prefix.ends_with('~')
        || after.starts_with("..")
        || after.starts_with('…')
        || raw_prefix.ends_with(['~', '…'])
        || raw_prefix.ends_with("..");
    let tok_cells = line.token_cells();
    let tok_start = if tok_cells.is_empty() {
        start
    } else {
        line.cells[tok_cells.start].bytes.start.min(start)
    };
    let prefix_unsafe =
        unsafe_token || !line.schemes_approved(tok_start..raw_end, start..start + prefix.len());
    let actions = if prefix_unsafe || (boundary_cut && !url::authority_ends(raw_prefix)) {
        copy_only()
    } else {
        link_actions(&forward, caps)
    };
    Some(LinkCandidate {
        url: prefix.into(),
        spans,
        actions,
        forward,
    })
}

fn chain_url_hit_with_risk(
    snapshot: &TextSnapshot,
    grid: &Grid<'_>,
    chain: &Chain,
    caps: SelectionCaps,
) -> (Option<(TextHit, bool)>, Option<Vec<GridSpan>>) {
    let Some(first_cell) = chain.line.cells.first() else {
        return (None, None);
    };
    let prior_openers = grid.prior_pane_openers(first_cell.span.row, snapshot.touch_col);
    let (found_opt, risk_spans) =
        chain
            .line
            .link_with_risk(chain.left, chain.right, chain.bordered, &prior_openers);
    let hit = (|| -> Option<(TextHit, bool)> {
        let found = found_opt?;
        let (cells, uri, forward) = (found.cells, found.uri, found.forward);
        let first_row = chain.line.cells[cells.start].span.row;
        let last = &chain.line.cells[cells.end - 1];
        let crossed_non_wrap = chain
            .joins
            .iter()
            .any(|(row, kind)| *kind != Join::Wrap && (first_row..last.span.row).contains(row));
        let inferred: Vec<(i32, Join)> = chain
            .joins
            .iter()
            .copied()
            .filter(|(row, kind)| kind.is_inferred() && (first_row..last.span.row).contains(row))
            .collect();
        // Every content-margin (`Join::Margin`) continuation must keep the exact same authority and
        // forwarding endpoint as the upper prefix before the join. Check `authority_ends` before
        // `trim_end` so an upper row ending in `?` (e.g. `https://docs.example.org?` + `key=value`)
        // preserves its terminated authority.
        for &(row, kind) in &inferred {
            if kind == Join::Margin {
                let last_cell = cells
                    .clone()
                    .rfind(|i| chain.line.cells[*i].span.row <= row)?;
                let start = chain.line.cells[cells.start].bytes.start;
                let raw_prefix = &chain.line.text[start..chain.line.cells[last_cell].bytes.end];
                let raw_without_pct = if let Some(stem) = raw_prefix.strip_suffix('%') {
                    stem
                } else if raw_prefix.len() >= 2
                    && raw_prefix.as_bytes()[raw_prefix.len() - 2] == b'%'
                    && raw_prefix.as_bytes()[raw_prefix.len() - 1].is_ascii_hexdigit()
                {
                    &raw_prefix[..raw_prefix.len() - 2]
                } else {
                    raw_prefix
                };
                let clean_prefix = url::trim_end(raw_without_pct);
                let prefix_forward = url::parse(clean_prefix)?;
                if !url::authority_ends(raw_without_pct)
                    || authority_of(clean_prefix) != authority_of(uri)
                    || prefix_forward != forward
                {
                    return None;
                }
            }
        }
        // For an unpadded full-width (`Join::Inferred`) join, the short last row is claimed on direct
        // touch only when it reads as address syntax or the row before it ends inside the address.
        // Content-margin (`Join::Margin`) joins already pass the strict short-tail & margin guards, so
        // touching either row returns the exact same candidates symmetrically.
        let text_of = |row: i32| {
            cells
                .clone()
                .filter(|i| chain.line.cells[*i].span.row == row)
                .map(|i| &chain.line.text[chain.line.cells[i].bytes.clone()])
                .collect::<String>()
        };
        let last_join_full_width = inferred
            .iter()
            .any(|(row, kind)| *row == last.span.row - 1 && *kind == Join::Inferred);
        let foreign_tail = last_join_full_width
            && !chain.margin_verified_tail
            && snapshot.touch_row == last.span.row
            && last.span.end_col < chain.pane_end
            && !text_of(last.span.row).contains(['=', '&', '%', '?', '#'])
            && !text_of(last.span.row - 1).ends_with(['/', '?', '&', '=', '#']);
        if foreign_tail {
            return None;
        }
        let mut candidates: Vec<LinkCandidate> = Vec::new();
        let candidate_seams: &[&(i32, Join)] = match (inferred.last(), inferred.first()) {
            (Some(last), Some(first)) if last.0 != first.0 => &[last, first],
            (Some(only), _) => &[only],
            (None, _) => &[],
        };
        for &(row, kind) in candidate_seams {
            if let Some(c) = prefix_at(chain, &cells, *row, *kind, found.unsafe_token, caps)
                && c.url != uri
                && candidates.iter().all(|p| p.url != c.url)
            {
                candidates.push(c);
            }
        }
        let start = chain.line.cells[cells.start].bytes.start;
        let joins = inferred
            .iter()
            .filter_map(|(row, _)| {
                let end = cells
                    .clone()
                    .filter(|i| chain.line.cells[*i].span.row <= *row)
                    .map(|i| chain.line.cells[i].bytes.end)
                    .max()?;
                u32::try_from(chain.line.text[start..end].encode_utf16().count()).ok()
            })
            .collect();
        let (seam_failed, suspect_seam) = single_line_seam_risks(&chain.line, &cells, chain);
        let seam_cut =
            seam_failed && (chain.maybe_cut || !matches!(chain.right, TextEdge::Separated));
        let mut hit = url_hit(snapshot, &chain.line, cells, uri, forward, caps);
        hit.inferred = !inferred.is_empty();
        hit.candidates = candidates;
        hit.joins = joins;
        let may_be_cut = (chain.maybe_cut && found.reaches_edge) || found.right_cut || seam_cut;
        let certain = found.certain && !seam_failed && !suspect_seam;
        apply_uncertainty(&mut hit, certain, may_be_cut, found.unsafe_token);
        Some((hit, crossed_non_wrap))
    })();
    (hit, risk_spans)
}

/// Returns `(seam_failed, suspect_seam)` when `found` on the single logical `line` ends right at
/// an established continuation seam that failed later, or at an ambiguous margin/path boundary.
fn single_line_seam_risks(line: &Line, cells: &Range<usize>, chain: &Chain) -> (bool, bool) {
    let last_cell = &line.cells[cells.end - 1];
    let last_row = last_cell.span.row;
    let mut token_end_col = last_cell.span.end_col;
    for cell in &line.cells[cells.end..] {
        if cell.span.row != last_row {
            break;
        }
        if !cell.bytes.is_empty()
            && line.text[cell.bytes.clone()]
                .chars()
                .all(|c| c.is_whitespace() && !url::invisible_control(c))
        {
            break;
        }
        token_end_col = cell.span.end_col;
    }
    let seam_failed = chain.steps.iter().any(|&(step_row, upper_end, kind)| {
        kind != Join::Wrap
            && step_row == last_row
            && last_cell.span.end_col <= upper_end
            && token_end_col == upper_end
    });
    let suspect_seam = chain.suspect_seams.iter().any(|&(seam_row, upper_end)| {
        seam_row == last_row && last_cell.span.end_col <= upper_end && token_end_col == upper_end
    });
    (seam_failed, suspect_seam)
}

pub fn recognize_selection(snapshot: &TextSnapshot, caps: SelectionCaps) -> Option<TextHit> {
    let line = Line::read(snapshot)?;
    let grid = snapshot
        .grid
        .as_deref()
        .and_then(|rows| Grid::read(rows, snapshot.columns, snapshot.pane_lines.as_ref()));
    // A row split into panes mixes unrelated text; only the touched pane can hold the address.
    let split = grid.as_ref().is_some_and(|g| g.splits(snapshot.touch_row));
    let raw_chain = grid
        .as_ref()
        .and_then(|g| g.chain(snapshot.touch_row, snapshot.touch_col));
    let (chained, chain_unsafe_spans) = grid
        .as_ref()
        .zip(raw_chain.as_ref())
        .map_or((None, None), |(g, c)| {
            chain_url_hit_with_risk(snapshot, g, c, caps)
        });
    let overlaps_unsafe_chain = |spans: &[GridSpan]| -> bool {
        chain_unsafe_spans
            .as_deref()
            .is_some_and(|u| spans_overlap(spans, u))
    };
    if split {
        if let Some((hit, _)) = chained {
            return Some(hit);
        }
        if let Some((mut hit, _)) = grid.as_ref().zip(raw_chain.as_ref()).and_then(|(g, c)| {
            let single = g.single_row_chain(snapshot.touch_row, snapshot.touch_col, c)?;
            chain_url_hit_with_risk(snapshot, g, &single, caps).0
        }) {
            if overlaps_unsafe_chain(&hit.spans) {
                let cut = hit.may_be_cut;
                apply_uncertainty(&mut hit, false, cut, true);
                for cand in &mut hit.candidates {
                    cand.actions = copy_only();
                }
            }
            return Some(hit);
        }
    } else {
        if let Some((hit, true)) = chained {
            return Some(hit);
        }
        let prior_openers = grid
            .as_ref()
            .zip(line.cells.first())
            .map(|(g, c)| g.prior_pane_openers(c.span.row, snapshot.touch_col))
            .unwrap_or_default();
        if let Some(found) = line.link(snapshot.left, snapshot.right, false, &prior_openers) {
            let (seam_failed, suspect_seam) = raw_chain.as_ref().map_or((false, false), |c| {
                single_line_seam_risks(&line, &found.cells, c)
            });
            let seam_cut = seam_failed
                && raw_chain
                    .as_ref()
                    .is_some_and(|c| c.maybe_cut || !matches!(c.right, TextEdge::Separated));
            let certain = found.certain && !seam_failed && !suspect_seam;
            let right_cut = found.right_cut || seam_cut;
            let mut hit = url_hit(snapshot, &line, found.cells, found.uri, found.forward, caps);
            let unsafe_token = found.unsafe_token || overlaps_unsafe_chain(&hit.spans);
            apply_uncertainty(&mut hit, certain, right_cut, unsafe_token);
            return Some(hit);
        }
        if let Some((mut hit, false)) = chained {
            if overlaps_unsafe_chain(&hit.spans) {
                let cut = hit.may_be_cut;
                apply_uncertainty(&mut hit, false, cut, true);
                for cand in &mut hit.candidates {
                    cand.actions = copy_only();
                }
            }
            return Some(hit);
        }
    }
    if let Some((bytes, entity, path)) = path::at(
        &line.text,
        &line.cells[line.touch].bytes,
        snapshot.left,
        snapshot.right,
        |i| line.attached_mark(i),
    ) && let Some(cells) = line.covering_cells(bytes.clone())
    {
        let mut path = path;
        if entity == TextEntity::RelativePath {
            // Only output written while the directory was in effect, on a screen showing the pane
            // the directory belongs to, is relative to it.
            let rows = line.cells[cells.start].span.row..=line.cells[cells.end - 1].span.row;
            path.resolved = snapshot
                .directories
                .iter()
                .find(|d| {
                    d.from_row <= *rows.start()
                        && *rows.end() < d.until_row
                        && (!d.single_pane || grid.as_ref().is_some_and(|g| !g.has_panes()))
                })
                .and_then(|d| resolve_relative(&d.path, &path.spelling));
        }
        let mut actions = Vec::new();
        if caps.can_sftp && path.resolved.is_some() {
            actions.push(TextAction::Preview);
        }
        actions.extend([TextAction::Copy, TextAction::Paste]);
        return Some(TextHit {
            stamp: snapshot.stamp.clone(),
            spans: line.spans(cells, true),
            copy_text: line.text[bytes].into(),
            entity,
            path: Some(path),
            url: None,
            forward: None,
            actions,
            inferred: false,
            candidates: Vec::new(),
            joins: Vec::new(),
            may_be_cut: false,
            needs_confirm: false,
        });
    }
    let range = line.word();
    let span = line.spans(range.clone(), false);
    let text = &line.text[line.cells[range.start].bytes.start..line.cells[range.end - 1].bytes.end];
    let row = snapshot.rows.iter().find(|r| r.row == snapshot.touch_row)?;
    let copy_text = if row.wraps_next && span.last()?.end_col == snapshot.columns {
        if line.cells[range.end - 1].bytes.is_empty() {
            format!("{text} ")
        } else {
            text.into()
        }
    } else {
        text.trim_end_matches(' ').into()
    };
    let restrict_share = line.is_unsafe_scheme_token()
        || raw_chain
            .as_ref()
            .is_some_and(|c| c.line.is_unsafe_scheme_token());
    let actions = if restrict_share {
        vec![TextAction::Copy, TextAction::Paste]
    } else {
        free_selection_actions()
    };
    Some(TextHit {
        stamp: snapshot.stamp.clone(),
        spans: span,
        copy_text,
        entity: TextEntity::Text,
        path: None,
        url: None,
        forward: None,
        actions,
        inferred: false,
        candidates: Vec::new(),
        joins: Vec::new(),
        may_be_cut: false,
        needs_confirm: false,
    })
}

fn spans_overlap(a: &[GridSpan], b: &[GridSpan]) -> bool {
    a.iter().any(|x| {
        b.iter()
            .any(|y| x.row == y.row && x.start_col < y.end_col && y.start_col < x.end_col)
    })
}
