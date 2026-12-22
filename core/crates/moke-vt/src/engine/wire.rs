// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{
    paint::{self, Borrow, Brush, Paint},
    *,
};
use crate::native::{Links, Native};
use crate::{Style, Width};

pub(super) const MAX_PART: usize = 8 << 20;
/// Header bytes before the rows, excluding the session ID text.
pub(super) const HEADER: usize = 1242;
const MAX_TOTAL: usize = 64 << 20;

fn number(bytes: &mut Vec<u8>, value: usize) {
    bytes.extend_from_slice(&(value as u32).to_le_bytes());
}
fn string(bytes: &mut Vec<u8>, value: &[u8]) {
    number(bytes, value.len());
    bytes.extend_from_slice(value);
}

impl Snapshot {
    fn header(&self) -> Vec<u8> {
        let stamp = &self.stamp;
        let mut b = Vec::with_capacity(HEADER + stamp.session_id.len());
        b.extend_from_slice(b"VTF1");
        b.resize(24, 0);
        b.extend_from_slice(&self.base_id.to_le_bytes());
        string(&mut b, stamp.session_id.as_bytes());
        b.extend_from_slice(&stamp.binding.to_le_bytes());
        b.extend_from_slice(&stamp.frame_id.to_le_bytes());
        b.push(stamp.alternate as u8);
        for n in [
            stamp.screen_epoch,
            stamp.layout_epoch,
            stamp.history_generation,
            stamp.shift,
            stamp.text_version,
            stamp.view_revision,
            stamp.window_id,
        ] {
            b.extend_from_slice(&n.to_le_bytes());
        }
        for n in [
            stamp.first_row,
            stamp.row_count,
            stamp.columns,
            stamp.terminal_rows,
        ] {
            b.extend_from_slice(&n.to_le_bytes());
        }
        b.extend_from_slice(&stamp.fraction_q16.to_le_bytes());
        for n in [
            self.sequence,
            self.palette_version,
            self.input_generation,
            self.encoding_revision,
        ] {
            b.extend_from_slice(&n.to_le_bytes());
        }
        for n in [self.history, self.cursor.row, self.cursor.col] {
            b.extend_from_slice(&n.to_le_bytes());
        }
        b.push(self.cursor.shape);
        b.push(self.flags);
        for color in self.palette {
            b.extend_from_slice(&color.to_le_bytes());
        }
        let (id, revision, kind, start, end) = self.selection.map_or_else(Default::default, |s| {
            (
                s.id,
                s.revision,
                super::anchor::Record::kind_code(s.kind),
                (s.start.row, i32::from(s.start.col)),
                (s.end.row, i32::from(s.end.col)),
            )
        });
        b.extend_from_slice(&id.to_le_bytes());
        b.extend_from_slice(&revision.to_le_bytes());
        b.push(kind);
        for n in [start.0, start.1, end.0, end.1] {
            b.extend_from_slice(&n.to_le_bytes());
        }
        debug_assert_eq!(b.len(), HEADER + stamp.session_id.len());
        b
    }
    pub(super) fn split(&self) -> Result<Vec<std::ops::Range<usize>>> {
        let header = self.header().len();
        let mut parts = Vec::new();
        let (mut start, mut size, mut total) = (0, header, header);
        let limit = 256.min(65536 / self.stamp.columns as usize);
        for (i, row) in self.rows.iter().enumerate() {
            let full = row.payload.len() + 4;
            if full + header > MAX_PART {
                return Err(Error::Limit);
            }
            let len = if row.source.is_some() { 8 } else { full };
            if i - start == limit || size + len > MAX_PART {
                parts.push(start..i);
                start = i;
                size = header;
                total += header;
            }
            total += full;
            if total > MAX_TOTAL {
                return Err(Error::Limit);
            }
            size += len;
        }
        parts.push(start..self.rows.len());
        Ok(parts)
    }
    pub(super) fn part(&self, index: usize, parts: &[std::ops::Range<usize>]) -> Vec<u8> {
        let mut b = self.header();
        let range = &parts[index];
        for row in &self.rows[range.clone()] {
            if let Some(source) = row.source {
                number(&mut b, 0);
                b.extend_from_slice(&source.to_le_bytes());
            } else {
                number(&mut b, row.payload.len());
                b.extend_from_slice(&row.payload);
            }
        }
        for (i, n) in [b.len(), index, parts.len(), range.start, range.len()]
            .into_iter()
            .enumerate()
        {
            b[4 + i * 4..8 + i * 4].copy_from_slice(&(n as u32).to_le_bytes());
        }
        b
    }
}

fn run(out: &mut Vec<u8>, start: u16, end: u16, p: Paint) {
    number(out, start.into());
    number(out, end.into());
    for color in p.colors {
        out.extend_from_slice(&color.to_le_bytes());
    }
    out.extend_from_slice(&[p.flags, p.underline]);
    for color in p.line_color {
        out.extend_from_slice(&color.to_le_bytes());
    }
    out.extend_from_slice(&p.link.to_le_bytes());
}

// Scratch belongs to one assembly. The snapshot owns only the packed rows.
#[derive(Default)]
pub(super) struct Writer {
    clusters: Vec<u8>,
    runs: Vec<u8>,
    marks: Vec<u8>,
    tails: Vec<bool>,
    digest: super::anchor::Digest,
}
/// The terminal's own text follows the row, which is drawn with other cells.
pub(super) const SHADOWED: u8 = 4;

type Visit<'a> = dyn FnMut(u16, Width, Style, Option<usize>, &[u32]) -> Result<()> + 'a;

impl Writer {
    /// Only drawing sees the shadow. The digest, the edges of the marks and
    /// the text are those of the terminal's own row.
    pub(super) fn row(
        &mut self,
        native: &Native,
        y: u32,
        cols: u16,
        brush: &Brush<'_>,
        overlays: &[Mark],
        shadow: &[ShadowCell],
    ) -> Result<(Arc<[u8]>, u64)> {
        self.tails.clear();
        self.digest.reset();
        let mut links = Links::default();
        if shadow.is_empty() {
            let (bytes, digest) = self.encode(cols, brush, overlays, true, |visit| {
                let wrap = native.visit_row(y, cols, &mut { MAX_PART }, Some(&mut links), visit)?;
                Ok((wrap, links.finish()))
            })?;
            return Ok((Arc::from(bytes), digest));
        }
        let mut row = native.row(y, cols, &mut { MAX_PART }, Some(&mut links))?;
        let mut text = String::new();
        for cell in &row.cells {
            let chars = cell.text.chars().map(u32::from);
            self.digest
                .cell(cell.col, cell.width, cell.link_index, chars);
            self.tails.push(cell.width == Width::Tail);
            match cell.width {
                Width::Single | Width::Double if cell.text.is_empty() => text.push(' '),
                _ => text.push_str(&cell.text),
            }
        }
        // A mark covers whole glyphs of the terminal, also where only half of
        // one is still drawn. Coloring and borrowing go by the same columns.
        let marks: Vec<_> = overlays.iter().map(|m| self.whole(m)).collect();
        if !super::shadow::lay(&mut row, shadow) {
            return Err(Error::Native);
        }
        let mut chars = Vec::new();
        let (mut bytes, digest) = self.encode(cols, brush, &marks, false, |visit| {
            for cell in &row.cells {
                chars.clear();
                chars.extend(cell.text.chars().map(u32::from));
                visit(cell.col, cell.width, cell.style, cell.link_index, &chars)?;
            }
            Ok((row.wrapped, links.finish()))
        })?;
        bytes[0] |= SHADOWED;
        for unit in text.trim_end_matches(' ').encode_utf16() {
            bytes.extend_from_slice(&unit.to_le_bytes());
        }
        if bytes.len() > MAX_PART {
            return Err(Error::Limit);
        }
        Ok((Arc::from(bytes), digest))
    }

    /// Include an adjacent half only if its cluster crossed this edge.
    fn whole(&self, mark: &Mark) -> Mark {
        let tail = |x: u16| self.tails.get(usize::from(x)).is_some_and(|t| *t);
        Mark {
            start: mark.start.saturating_sub(tail(mark.start).into()),
            end: mark.end + u16::from(tail(mark.end)),
            ..*mark
        }
    }

    fn encode(
        &mut self,
        cols: u16,
        brush: &Brush<'_>,
        overlays: &[Mark],
        // Otherwise the digest and the tails are already those of the row.
        measure: bool,
        source: impl FnOnce(&mut Visit<'_>) -> Result<(bool, Vec<Vec<u8>>)>,
    ) -> Result<(Vec<u8>, u64)> {
        self.clusters.clear();
        self.runs.clear();
        self.marks.clear();
        self.marks.resize(cols.into(), 0);
        for mark in overlays {
            for slot in &mut self.marks[mark.start as usize..mark.end as usize] {
                *slot |= 1 << mark.kind;
            }
        }
        let mut bytes = vec![0; 21];
        let mut tail = false;
        let mut pad = false;
        let mut last = None::<(u16, Paint)>;
        let mut borrow = None::<(usize, Borrow)>;
        // Pending only for odd positions of a physical row's indicator run.
        // A conflict consumes both positions, so the next pair never slides left.
        let mut indicator = None;
        let (wrap, links) = source(&mut |x, width, style, link, chars| {
            if measure {
                self.digest.cell(x, width, link, chars.iter().copied());
                self.tails.push(tail);
            }
            if tail != (width == Width::Tail) {
                return Err(Error::Native);
            }
            if tail {
                tail = false;
                return Ok(());
            }
            pad = width == Width::Padding;
            if pad && x != cols - 1 {
                return Err(Error::Native);
            }
            tail = width == Width::Double;
            if tail && x == cols - 1 {
                return Err(Error::Native);
            }
            let w = if tail { 2 } else { 1 };
            let begin = (bytes.len() - 21) / 2;
            let cp = chars.first().copied().unwrap_or(32);
            if !pad {
                if chars.is_empty() {
                    bytes.extend_from_slice(&32u16.to_le_bytes());
                }
                for &scalar in chars {
                    let ch = char::from_u32(scalar).ok_or(Error::Native)?;
                    for u in ch.encode_utf16(&mut [0; 2]) {
                        bytes.extend_from_slice(&u.to_le_bytes());
                    }
                }
            }
            let end = (bytes.len() - 21) / 2;
            // A retained search hit can cross a newly painted wide cell
            // before the debounced refresh. Paint both halves together.
            let mark = if tail {
                let m = self.marks[x as usize] | self.marks[x as usize + 1];
                self.marks[x as usize..x as usize + 2].fill(m);
                m
            } else {
                self.marks[x as usize]
            };
            let cursor = brush
                .cursor
                .filter(|c| (i32::from(x)..i32::from(x + w)).contains(&c.col));
            let p = brush.resolve(
                style,
                mark & 9 != 0,
                mark & 4 != 0,
                cursor.is_some_and(|c| c.shape == 0),
                link.map_or(-1, |n| n as i32),
            );
            if p.underline > 5 {
                return Err(Error::Native);
            }
            if let Some((start, old)) = last
                && p != old
            {
                run(&mut self.runs, start, x, old);
                last = None;
            }
            last.get_or_insert((x, p));
            let cell = Borrow {
                style,
                background: p.colors[1],
                covered: mark != 0,
                cursor: cursor.is_some(),
            };
            if let Some((at, symbol)) = borrow.take()
                && w == 1
                && (pad || (cp == 32 && chars.len() <= 1))
            {
                self.clusters[at] |= symbol.mask(cell);
            }
            number(&mut self.clusters, x.into());
            number(&mut self.clusters, begin);
            number(&mut self.clusters, end);
            self.clusters.push(w as u8);
            let single = !pad && chars.len() == 1;
            let graphic = if single { paint::primitive(cp) } else { [0; 3] };
            let symbol = single && w == 1 && graphic[0] == 0 && paint::symbol(cp);
            let ri = single && w == 1 && (0x1f1e6..=0x1f1ff).contains(&cp);
            if ri {
                let eligible = cursor.is_none() && mark & 6 == 0;
                if let Some((at, first)) = indicator.take() {
                    if eligible && first == Some((style, p.link, mark)) {
                        self.clusters[at] |= paint::FLAG_START;
                    }
                } else {
                    indicator = Some((
                        self.clusters.len(),
                        eligible.then_some((style, p.link, mark)),
                    ));
                }
            } else {
                indicator = None;
                if symbol {
                    borrow = Some((self.clusters.len(), cell));
                }
            }
            self.clusters.push(u8::from(symbol) << 2);
            self.clusters.extend_from_slice(&graphic);
            Ok(())
        })?;
        if tail {
            return Err(Error::Native);
        }
        let (start, p) = last.ok_or(Error::Native)?;
        run(&mut self.runs, start, cols, p);
        let digest = self.digest.finish(wrap, &links);
        bytes[0] = wrap as u8 | ((pad as u8) << 1);
        for (index, count) in [
            (bytes.len() - 21) / 2,
            self.clusters.len() / 17,
            self.runs.len() / 38,
            overlays.len(),
            links.len(),
        ]
        .into_iter()
        .enumerate()
        {
            bytes[1 + 4 * index..5 + 4 * index].copy_from_slice(&(count as u32).to_le_bytes());
        }
        bytes.extend_from_slice(&self.clusters);
        bytes.extend_from_slice(&self.runs);
        for m in overlays {
            let m = self.whole(m);
            bytes.push(m.kind);
            number(&mut bytes, m.start.into());
            number(&mut bytes, m.end.into());
        }
        for link in links {
            if link.is_empty() || std::str::from_utf8(&link).is_err() {
                bytes.push(0);
            } else {
                bytes.push(1);
                string(&mut bytes, &link);
            }
        }
        if bytes.len() > MAX_PART {
            return Err(Error::Limit);
        }
        Ok((bytes, digest))
    }
}
