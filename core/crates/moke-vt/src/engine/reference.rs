// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Independent, deliberately allocating VTF1 reader for differential tests.
use super::*;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Cell {
    pub text: Arc<str>,
    pub width: u8,
    pub borrow: u8,
    pub symbol: bool,
    pub graphic: [u8; 3],
    pub flag_start: bool,
    pub colors: [u32; 4],
    pub flags: u8,
    pub line: u8,
    pub line_color: [u32; 2],
    pub marks: u8,
    pub link: Option<Arc<str>>,
}
#[derive(Debug, PartialEq, Eq)]
pub(super) struct Row {
    pub wrapped: bool,
    pub padded: bool,
    pub cells: Vec<Cell>,
    /// The terminal's own text, if the row is drawn with other cells.
    pub text: Option<String>,
    len: usize,
}
#[derive(Debug, PartialEq, Eq)]
pub(super) struct Metadata {
    pub revisions: [i64; 4],
    pub history: i32,
    pub cursor: (i32, i32, u8),
    pub flags: u8,
    pub palette: Vec<u32>,
    /// ID, revision, kind and inclusive start and end cells, zero when none.
    pub selection: (i64, i64, u8, [i32; 4]),
}
#[derive(Debug)]
pub(super) struct Image {
    pub stamp: VtFrameStamp,
    pub meta: Metadata,
    pub rows: Vec<Arc<Row>>,
    pub reused: usize,
}

struct Reader<'a>(&'a [u8]);
fn check(b: bool) -> Result<()> {
    if b { Ok(()) } else { Err(Error::Bounds) }
}
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        let (head, tail) = self.0.split_at_checked(n).ok_or(Error::Bounds)?;
        self.0 = tail;
        Ok(head)
    }
    fn array<const N: usize>(&mut self) -> Result<[u8; N]> {
        self.take(N)?.try_into().map_err(|_| Error::Bounds)
    }
    fn byte(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }
    fn n(&mut self) -> Result<usize> {
        Ok(u32::from_le_bytes(self.array()?) as usize)
    }
    fn int(&mut self) -> Result<i32> {
        Ok(i32::from_le_bytes(self.array()?))
    }
    fn id(&mut self) -> Result<i64> {
        let id = i64::from_le_bytes(self.array()?);
        check(id >= 0)?;
        Ok(id)
    }
    fn string(&mut self) -> Result<&'a str> {
        let n = self.n()?;
        std::str::from_utf8(self.take(n)?).map_err(|_| Error::Bounds)
    }
    fn header(&mut self) -> Result<(VtFrameStamp, Metadata)> {
        let session_id = self.string()?.to_owned();
        let binding = self.id()?;
        let frame_id = self.id()?;
        let alt = self.byte()?;
        check(alt <= 1 && binding > 0 && frame_id > 0 && (1..=4096).contains(&session_id.len()))?;
        let stamp = VtFrameStamp {
            session_id,
            binding,
            frame_id,
            alternate: alt == 1,
            screen_epoch: self.id()?,
            layout_epoch: self.id()?,
            history_generation: self.id()?,
            shift: self.id()?,
            text_version: self.id()?,
            view_revision: self.id()?,
            window_id: self.id()?,
            first_row: self.int()?,
            row_count: self.int()?,
            columns: self.int()?,
            terminal_rows: self.int()?,
            fraction_q16: u16::from_le_bytes(self.array()?),
        };
        let meta = Metadata {
            revisions: [self.id()?, self.id()?, self.id()?, self.id()?],
            history: self.int()?,
            cursor: (self.int()?, self.int()?, self.byte()?),
            flags: self.byte()?,
            palette: (0..259)
                .map(|_| self.array().map(u32::from_le_bytes))
                .collect::<Result<_>>()?,
            selection: (
                self.id()?,
                self.id()?,
                self.byte()?,
                [self.int()?, self.int()?, self.int()?, self.int()?],
            ),
        };
        check(
            (2..=65535).contains(&stamp.columns)
                && (2..=50000).contains(&stamp.terminal_rows)
                && (0..=50000 - stamp.terminal_rows).contains(&meta.history)
                && (!stamp.alternate || meta.history == 0)
                && (-meta.history..=0).contains(&stamp.first_row)
                && (stamp.first_row != 0 || stamp.fraction_q16 == 0)
                && stamp.row_count == stamp.terminal_rows + i32::from(stamp.fraction_q16 != 0)
                && i64::from(stamp.columns) * i64::from(stamp.row_count) <= 1_048_576
                && (0..stamp.terminal_rows).contains(&meta.cursor.0)
                && (0..stamp.columns).contains(&meta.cursor.1)
                && meta.cursor.2 <= 2
                && (16..32).contains(&meta.flags),
        )?;
        // After the history depth is known to be in range.
        let (id, revision, kind, [top, left, bottom, right]) = meta.selection;
        let row = -meta.history..stamp.terminal_rows;
        let col = 0..stamp.columns;
        check(if id == 0 {
            meta.selection == (0, 0, 0, [0; 4])
        } else {
            revision > 0
                && (1..=3).contains(&kind)
                && row.contains(&top)
                && row.contains(&bottom)
                && col.contains(&left)
                && col.contains(&right)
                && (top, left) <= (bottom, right)
        })?;
        Ok((stamp, meta))
    }

    fn row(&mut self, cols: usize, cursor: Option<usize>) -> Result<Row> {
        let len = self.0.len();
        let flags = self.byte()?;
        let (units, clusters, runs, overlays, links) =
            (self.n()?, self.n()?, self.n()?, self.n()?, self.n()?);
        check(
            flags <= 7
                && (1..=cols).contains(&clusters)
                && (1..=clusters).contains(&runs)
                && links <= cols
                && overlays <= cols * 4,
        )?;
        let text: Vec<_> = self
            .take(units.checked_mul(2).ok_or(Error::Bounds)?)?
            .as_chunks::<2>()
            .0
            .iter()
            .map(|b| u16::from_le_bytes([b[0], b[1]]))
            .collect();
        let mut cells = Vec::with_capacity(cols);
        let mut offset = 0;
        let mut odd = false;
        let mut pending = false;
        for _ in 0..clusters {
            let (x, start, end, width, attributes) =
                (self.n()?, self.n()?, self.n()?, self.byte()?, self.byte()?);
            let graphic: [u8; 3] = self.array()?;
            let borrow = attributes & 3;
            let symbol = attributes & 4 != 0;
            check(
                x == cells.len()
                    && (1..=2).contains(&width)
                    && x + width as usize <= cols
                    && start == offset
                    && end >= start
                    && end <= units
                    && (attributes < 8 || attributes == 12)
                    && (!symbol || (width == 1 && graphic[0] == 0 && start < end))
                    && (borrow == 0 || (symbol && x + 1 < cols)),
            )?;
            let pad = flags & 2 != 0 && x + 1 == cols;
            check((start == end) == pad)?;
            let glyph: String = String::from_utf16(&text[start..end]).map_err(|_| Error::Bounds)?;
            let mut chars = glyph.chars();
            let cp = chars.next().map(u32::from);
            let single = cp.is_some() && chars.next().is_none();
            check(!symbol || single)?;
            let custom = single && cp.is_some_and(moke_glyph::classify);
            check(graphic == if custom { [8, 0, 0] } else { [0; 3] })?;
            let flag_start = attributes & 8 != 0;
            let ri = single && width == 1 && matches!(cp, Some(0x1f1e6..=0x1f1ff));
            check(!ri || (symbol && borrow == 0))?;
            check(!pending || ri)?;
            check(
                !flag_start
                    || (ri && !odd && x + 1 < cols && cursor != Some(x) && cursor != Some(x + 1)),
            )?;
            odd = ri && !odd;
            pending = flag_start;
            offset = end;
            let mut cell = Cell {
                text: glyph.into(),
                width,
                borrow,
                symbol,
                graphic,
                flag_start,
                colors: [0; 4],
                flags: 0,
                line: 0,
                line_color: [0; 2],
                marks: 0,
                link: None,
            };
            if width == 2 {
                cells.push(cell.clone());
                cell.width = 0;
            }
            cells.push(cell);
        }
        check(
            cells.len() == cols
                && offset == units
                && (flags & 2 == 0 || cells[cols - 1].text.is_empty()),
        )?;
        let mut refs = Vec::new();
        let mut next = 0;
        for _ in 0..runs {
            let (start, end) = (self.n()?, self.n()?);
            check(
                start == next
                    && end > start
                    && end <= cols
                    && cells[start].width != 0
                    && !cells[end - 1].flag_start
                    && (end == cols || cells[end].width != 0),
            )?;
            let colors = [
                self.n()? as u32,
                self.n()? as u32,
                self.n()? as u32,
                self.n()? as u32,
            ];
            let (attributes, line, line_color, id) = (
                self.byte()?,
                self.byte()?,
                [self.n()? as u32, self.n()? as u32],
                self.int()?,
            );
            check(attributes < 32 && line <= 5 && (-1..links as i32).contains(&id))?;
            for cell in &mut cells[start..end] {
                cell.colors = colors;
                cell.flags = attributes;
                cell.line = line;
                cell.line_color = line_color;
            }
            if id >= 0 {
                refs.push((start..end, id as usize));
            }
            next = end;
        }
        check(next == cols)?;
        for _ in 0..overlays {
            let (kind, start, end) = (self.byte()?, self.n()?, self.n()?);
            check(
                kind <= 3
                    && start < end
                    && end <= cols
                    && cells[start].width != 0
                    && (end == cols || cells[end].width != 0),
            )?;
            for cell in &mut cells[start..end] {
                cell.marks |= 1 << kind;
            }
        }
        let mut table: Vec<Arc<str>> = Vec::new();
        for _ in 0..links {
            let value = match self.byte()? {
                0 => "",
                1 => {
                    let s = self.string()?;
                    check(!s.is_empty())?;
                    s
                }
                _ => return Err(Error::Bounds),
            };
            table.push(value.into());
        }
        for (range, id) in refs {
            for cell in &mut cells[range] {
                cell.link = Some(table[id].clone());
            }
        }
        for (x, c) in cells.iter().enumerate() {
            if c.flag_start {
                check(c.marks & 6 == 0 && c.marks == cells[x + 1].marks)?;
            }
            if c.borrow != 0 {
                let neighbor = cells.get(x + 1).ok_or(Error::Bounds)?;
                check(
                    c.marks == 0
                        && neighbor.marks == 0
                        && neighbor.width == 1
                        && (neighbor.text.as_ref() == " " || neighbor.text.is_empty()),
                )?;
            }
        }
        let text = if flags & super::wire::SHADOWED == 0 {
            None
        } else {
            let (units, rest) = std::mem::take(&mut self.0).as_chunks::<2>();
            check(rest.is_empty())?;
            let units: Vec<_> = units.iter().map(|b| u16::from_le_bytes(*b)).collect();
            Some(String::from_utf16(&units).map_err(|_| Error::Bounds)?)
        };
        check(self.0.is_empty())?;
        Ok(Row {
            cells,
            text,
            len,
            wrapped: flags & 1 != 0,
            padded: flags & 2 != 0,
        })
    }
}

pub(super) fn decode(parts: &[Vec<u8>], base: Option<&Image>) -> Result<Image> {
    let mut image: Option<Image> = None;
    let mut retained = 0;
    let mut base_id = None;
    for (i, bytes) in parts.iter().enumerate() {
        let mut r = Reader(bytes);
        check(
            bytes.len() <= 8 << 20
                && r.take(4)? == b"VTF1"
                && r.n()? == bytes.len()
                && r.n()? == i
                && r.n()? == parts.len(),
        )?;
        let (first, count, id) = (r.n()?, r.n()?, r.id()?);
        check(id == *base_id.get_or_insert(id))?;
        let (stamp, meta) = r.header()?;
        check(bytes.len() - r.0.len() == super::wire::HEADER + stamp.session_id.len())?;
        let cols = stamp.columns as usize;
        check((1..=256).contains(&count) && count * cols <= 65536)?;
        if id != 0 {
            let old = base.ok_or(Error::Stale)?;
            check(
                old.stamp.frame_id == id
                    && stamp.frame_id > id
                    && stamp.compatible(&old.stamp)
                    && old.meta.palette == meta.palette
                    && old.meta.revisions[1] == meta.revisions[1]
                    && (old.meta.flags ^ meta.flags) & 4 == 0,
            )?;
        }
        if let Some(frame) = &image {
            check(frame.stamp == stamp && frame.meta == meta)?;
        }
        let frame = image.get_or_insert_with(|| Image {
            stamp,
            meta,
            rows: vec![],
            reused: 0,
        });
        check(frame.rows.len() == first && first + count <= frame.stamp.row_count as usize)?;
        retained += bytes.len() - r.0.len();
        for j in first..first + count {
            let len = r.n()?;
            let row = if len == 0 {
                check(id != 0)?;
                frame.reused += 1;
                let source = r.int()?;
                let old = base.ok_or(Error::Stale)?;
                check(
                    source >= 0
                        && i128::from(old.stamp.shift)
                            + i128::from(old.stamp.first_row)
                            + i128::from(source)
                            == i128::from(frame.stamp.shift)
                                + i128::from(frame.stamp.first_row)
                                + j as i128,
                )?;
                let cursor = |m: &Metadata, y: i32| {
                    (m.flags & 1 != 0 && m.cursor.0 == y).then_some(m.cursor)
                };
                check(
                    cursor(&old.meta, old.stamp.first_row + source)
                        == cursor(&frame.meta, frame.stamp.first_row + j as i32),
                )?;
                old.rows.get(source as usize).ok_or(Error::Stale)?.clone()
            } else {
                let cursor = (frame.meta.flags & 1 != 0
                    && frame.meta.cursor.0 == frame.stamp.first_row + j as i32)
                    .then_some(frame.meta.cursor.1 as usize);
                Arc::new(Reader(r.take(len)?).row(cols, cursor)?)
            };
            retained += row.len + 4;
            check(retained <= 64 << 20)?;
            frame.rows.push(row);
        }
        check(r.0.is_empty())?;
    }
    let image = image.ok_or(Error::Bounds)?;
    check(image.rows.len() == image.stamp.row_count as usize)?;
    Ok(image)
}

pub(super) fn request(base: i64) -> VtFrameRequest {
    VtFrameRequest {
        session_id: "test".into(),
        binding: 1,
        window_id: 1,
        first_row: 0,
        fraction_q16: 0,
        base_id: base,
        pending_id: 0,
        part: 0,
    }
}
pub(super) fn collect(t: &mut Terminal, mut req: VtFrameRequest) -> Result<Vec<Vec<u8>>> {
    let first = t.frame_part(req.clone())?;
    let mut r = Reader(&first[24..]);
    r.id()?;
    let (stamp, _) = r.header()?;
    req.pending_id = stamp.frame_id;
    let count = u32::from_le_bytes(first[12..16].try_into().unwrap());
    let mut parts = vec![first];
    for i in 1..count {
        req.part = i;
        parts.push(t.frame_part(req.clone())?);
    }
    Ok(parts)
}

pub(super) fn receive(
    t: &mut Terminal,
    mut req: VtFrameRequest,
    base: Option<&Image>,
    mut transport: impl FnMut(&mut [Vec<u8>]),
) -> Result<Image> {
    for attempt in 0..2 {
        let mut parts = collect(t, req.clone())?;
        transport(&mut parts);
        match decode(&parts, base) {
            Ok(image) => {
                t.publish_frame(image.stamp.clone())?;
                return Ok(image);
            }
            Err(e) if attempt == 1 => return Err(e),
            Err(_) => req.base_id = 0,
        }
    }
    unreachable!()
}
pub(super) fn draw(t: &mut Terminal, base: Option<&Image>) -> Image {
    receive(
        t,
        request(base.map_or(0, |b| b.stamp.frame_id)),
        base,
        |_| {},
    )
    .unwrap()
}
