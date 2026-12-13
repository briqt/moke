// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::grid::{Grid, Join};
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
    /// Its extent is certain by every rule of `Line::certain`.
    certain: bool,
}

fn scheme_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '+' | '.' | '-')
}

/// Where each address starts within `range`: the first scheme of any kind, then every later `http` or
/// `https` scheme.
fn schemes(text: &str, range: Range<usize>) -> Vec<usize> {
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

/// Every byte offset within `range` where a literal `http://` or `https://` (in any letter case)
/// or another `scheme://` begins, even when glued onto letters, digits, `.`, `+` or `-`.
fn all_schemes(text: &str, range: Range<usize>) -> Vec<usize> {
    let bytes = text.as_bytes();
    let mut starts = schemes(text, range.clone());
    let mut from = range.start;
    while let Some(i) = text[from..range.end].find("://") {
        let colon = from + i;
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

/// Whether every bracket in `text` is closed in order.
fn balanced(text: &str) -> bool {
    let mut open = Vec::new();
    for c in text.chars() {
        if let Some((_, close)) = BRACKETS.iter().find(|(o, _)| *o == c) {
            open.push(*close);
        } else if BRACKETS.iter().any(|(_, close)| *close == c) && open.pop() != Some(c) {
            return false;
        }
    }
    open.is_empty()
}

/// Where `text` closes a round or square bracket it did not open.
fn unbalanced_close(text: &str) -> Option<usize> {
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

fn sentence_mark(c: char) -> bool {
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

    /// The address around the touch, and whether it may be opened without asking: only when every
    /// rule of [`Line::certain`] holds.
    fn link(
        &self,
        left_edge: TextEdge,
        right_edge: TextEdge,
        border_after_end: bool,
    ) -> Option<Found<'_>> {
        let tap = &self.cells[self.touch].bytes;
        let stop = |c: char| url::delimiter(c) || c == '|';
        if tap.is_empty() || self.text[tap.clone()].chars().any(stop) {
            return None;
        }
        // An unencoded vertical bar may be a pane border: the address never reaches across it.
        let left = self.text[..tap.start]
            .rfind(stop)
            .map_or(0, |i| i + self.text[i..].chars().next().unwrap().len_utf8());
        let right = self.text[tap.end..]
            .find(stop)
            .map_or(self.text.len(), |i| tap.end + i);
        // The unbroken run of text around the address. Trimming punctuation or stopping at a truncation
        // marker such as `>` or `...` does not make an address that runs into the edge complete.
        let token = self.text[..tap.start]
            .rfind(char::is_whitespace)
            .map_or(0, |i| i + self.text[i..].chars().next().unwrap().len_utf8())
            ..self.text[tap.end..]
                .find(char::is_whitespace)
                .map_or(self.text.len(), |i| tap.end + i);
        let schemes = schemes(&self.text, left..right);
        let first = *schemes.first()?;
        // A pane border touching the address can hide its left-hand context.
        if self.text[left..first].ends_with(|c| matches!(c, '\u{2500}'..='\u{257f}')) {
            return None;
        }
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
        if owner == 0 && left == 0 && !matches!(left_edge, TextEdge::Start | TextEdge::Separated) {
            return None;
        }
        let reaches_edge = end == right && token.end == self.text.len();
        if reaches_edge && !matches!(right_edge, TextEdge::Separated) {
            return None;
        }
        let uri = url::trim_end(&self.text[start..end]);
        let uri_end = start + uri.len();
        if tap.start < start || tap.end > uri_end {
            return None;
        }
        let mut after = self.text[end..].chars();
        let next = after.next();
        let following = after.next();
        // An apostrophe inside a word, or a full-width dot inside the host that does not end the sentence
        // (browsers read it as a label separator), leaves only part of the address before it.
        if end == right
            && ((next == Some('\'')
                && uri.ends_with(char::is_alphanumeric)
                && following.is_some_and(char::is_alphanumeric))
                || (next.is_some_and(url::host_dot)
                    && !url::authority_ends(uri)
                    && following.is_some_and(|c| !c.is_whitespace())))
        {
            return None;
        }
        let forward = url::parse(uri)?;
        let certain = self.certain(
            token.clone(),
            start..uri_end,
            left_edge,
            right_edge,
            border_after_end,
        );
        Some(Found {
            cells: self.covering_cells(start..uri_end)?,
            uri,
            forward,
            reaches_edge,
            certain,
        })
    }

    /// Whether the extent of `address` within the unbroken `token` is certain, so it may be opened
    /// without asking. Every rule must hold:
    /// - the token starts after a blank or at a known line start, and ends before a blank that is not
    ///   at the edge; the address fills it, apart from a `name=` or `name:` label before it and one
    ///   sentence mark after it (a full-width one may run on into text such as Chinese prose), or it is
    ///   wrapped in a bracket or quote pair;
    /// - the token holds no vertical bar and its brackets are balanced;
    /// - any other scheme in the token is inside a bracket pair, or a query value after `=`, within the
    ///   address, or the address is wrapped in a pair of its own;
    /// - no truncation marker (`...`, `…`, `~`) ends the token, and no border follows it closely.
    ///
    /// The host itself is checked by [`url::parse`], which accepts only ASCII labels.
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
            // After it, nothing or one sentence mark; a full-width clause mark may run on into
            // non-ASCII prose, as in Chinese text without spaces, never into an ASCII extension.
            let mut rest = after.chars();
            let ends = match rest.next() {
                None => true,
                Some(mark) if sentence_mark(mark) => match rest.next() {
                    None => true,
                    Some(next) => {
                        !mark.is_ascii()
                            && mark != '\u{3001}'
                            && !next.is_ascii()
                            && next.is_alphanumeric()
                            && rest.all(|c| !c.is_ascii())
                    }
                },
                Some(_) => false,
            };
            if !(before.is_empty() || label) || !ends {
                return false;
            }
        }
        // A bare colon right after a host with no port (`https://docs.example.org:`) may be a port
        // whose digits were cut off; a colon after a path or an explicit port is ordinary punctuation.
        if url::host_only(&self.text[address.clone()]) && after.starts_with(':') {
            return false;
        }
        if self.text[address.clone()].ends_with('~')
            || text.ends_with(['~', '…'])
            || text.ends_with("..")
        {
            return false;
        }
        // Schemes other than the address's own, including `http(s)://` glued onto letters, digits,
        // `.`, `+` or `-` (`a.https://...`, `?list=https://...+https://...`).
        for s in all_schemes(&self.text, token.clone()) {
            if s == address.start {
                continue;
            }
            if address.contains(&s) {
                let head = &self.text[address.start..s];
                let in_brackets = head.ends_with(|c| BRACKETS.iter().any(|(o, _)| *o == c));
                if !query_value_start(head) && !in_brackets {
                    return false;
                }
            } else if !wrapped {
                return false;
            }
        }
        !self.border_near(token.end, border_after_end)
    }

    /// Whether a border (a box line or a vertical bar) follows `offset` on its row, after at most one
    /// blank; `at_end` tells whether a border follows the end of the text. Two or more blanks before
    /// a border mean the token ended before the pane or box margin (such as a short address in the
    /// left pane of a vertical split), rather than running up against it.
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
    let mut actions = Vec::new();
    if caps.can_open {
        if forward.is_none() {
            actions.push(TextAction::Open);
        } else if caps.can_forward {
            actions.push(TextAction::ForwardOpen);
        } else {
            // A loopback address cannot be reached without forwarding.
            return copy_only();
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
    }
}

/// The extent of the address is not certain: the user has to pick it explicitly, and when even its host or
/// port may be cut or wrong it can only be copied.
fn mark_uncertain(hit: &mut TextHit) {
    hit.may_be_cut = true;
    if hit.url.as_deref().is_some_and(|u| !url::authority_ends(u)) {
        hit.actions = copy_only();
    }
}

/// The address up to an inferred row boundary, when that is valid itself.
fn prefix_at(
    line: &Line,
    cells: &Range<usize>,
    boundary: i32,
    caps: SelectionCaps,
) -> Option<LinkCandidate> {
    let last = cells
        .clone()
        .rfind(|i| line.cells[*i].span.row <= boundary)?;
    let start = line.cells[cells.start].bytes.start;
    let prefix = url::trim_end(&line.text[start..line.cells[last].bytes.end]);
    let forward = url::parse(prefix)?;
    let covered = line.covering_cells(start..start + prefix.len())?;
    Some(LinkCandidate {
        url: prefix.into(),
        spans: line.spans(covered, true),
        actions: link_actions(&forward, caps),
        forward,
    })
}

pub fn recognize_selection(snapshot: &TextSnapshot, caps: SelectionCaps) -> Option<TextHit> {
    let line = Line::read(snapshot)?;
    let grid = snapshot
        .grid
        .as_deref()
        .and_then(|rows| Grid::read(rows, snapshot.columns, snapshot.pane_lines.as_ref()));
    // A row split into panes mixes unrelated text; only the touched pane can hold the address.
    let split = grid.as_ref().is_some_and(|g| g.splits(snapshot.touch_row));
    if !split && let Some(found) = line.link(snapshot.left, snapshot.right, false) {
        let mut hit = url_hit(snapshot, &line, found.cells, found.uri, found.forward, caps);
        if !found.certain {
            mark_uncertain(&mut hit);
        }
        return Some(hit);
    }
    if let Some(chain) = grid
        .as_ref()
        .and_then(|g| g.chain(snapshot.touch_row, snapshot.touch_col))
        && let Some(found) = chain.line.link(chain.left, chain.right, chain.bordered)
    {
        let (cells, uri, forward) = (found.cells, found.uri, found.forward);
        let first_row = chain.line.cells[cells.start].span.row;
        let last = &chain.line.cells[cells.end - 1];
        let inferred: Vec<i32> = chain
            .joins
            .iter()
            .filter(|(row, kind)| {
                *kind == Join::Inferred && (first_row..last.span.row).contains(row)
            })
            .map(|(row, _)| *row)
            .collect();
        // The short last row of an inferred join is claimed only when it reads as address syntax
        // or the row before it ends inside the address; a word, file name or path there is most
        // likely output of its own.
        let text_of = |row: i32| {
            cells
                .clone()
                .filter(|i| chain.line.cells[*i].span.row == row)
                .map(|i| &chain.line.text[chain.line.cells[i].bytes.clone()])
                .collect::<String>()
        };
        let foreign_tail = inferred.contains(&(last.span.row - 1))
            && snapshot.touch_row == last.span.row
            && last.span.end_col < chain.pane_end
            && !text_of(last.span.row).contains(['=', '&', '%', '?', '#'])
            && !text_of(last.span.row - 1).ends_with(['/', '?', '&', '=', '#']);
        if !foreign_tail {
            // Besides the whole address, at most two shorter ones: up to the last row filled to the
            // edge, and the first row alone. A boundary between two filled rows is the least likely end,
            // and a long list of near-identical prefixes is hard to tell apart on a phone.
            let mut candidates: Vec<LinkCandidate> = Vec::new();
            for row in [inferred.last(), inferred.first()].into_iter().flatten() {
                if let Some(c) = prefix_at(&chain.line, &cells, *row, caps)
                    && c.url != uri
                    && candidates.iter().all(|p| p.url != c.url)
                {
                    candidates.push(c);
                }
            }
            let start = chain.line.cells[cells.start].bytes.start;
            let joins = inferred
                .iter()
                .filter_map(|row| {
                    let end = cells
                        .clone()
                        .filter(|i| chain.line.cells[*i].span.row <= *row)
                        .map(|i| chain.line.cells[i].bytes.end)
                        .max()?;
                    u32::try_from(chain.line.text[start..end].encode_utf16().count()).ok()
                })
                .collect();
            let mut hit = url_hit(snapshot, &chain.line, cells, uri, forward, caps);
            hit.inferred = !inferred.is_empty();
            hit.candidates = candidates;
            hit.joins = joins;
            if (chain.maybe_cut && found.reaches_edge) || !found.certain {
                mark_uncertain(&mut hit);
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
    Some(TextHit {
        stamp: snapshot.stamp.clone(),
        spans: span,
        copy_text,
        entity: TextEntity::Text,
        path: None,
        url: None,
        forward: None,
        actions: free_selection_actions(),
        inferred: false,
        candidates: Vec::new(),
        joins: Vec::new(),
        may_be_cut: false,
    })
}
