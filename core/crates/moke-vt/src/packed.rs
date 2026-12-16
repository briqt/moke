// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Private row-window encoding, little endian. No borrowed data crosses the ABI.
//! Header: magic, version, base version (-1 for full), first, count, columns,
//! table offset, 259 ARGB colors. Each row starts with a u32 descriptor:
//! zero reuses the same row, otherwise bits 0..3 are present/wrap/pad/links
//! and bits 4..31 count UTF-16 units. Arrays follow in physical column order:
//! widths (u8), exclusive text ends (u32), style indices (u16), optional
//! link indices (i32, -1 absent), then the UTF-16 text. Trailing tables hold
//! style triples (fg, bg, flags) and length-prefixed URI bytes.

use super::{
    Error, Result, Terminal, Width,
    native::{Links, RowStamp},
};
use std::collections::HashMap;

pub(super) struct Baseline {
    version: u64,
    epoch: u64,
    shift: u64,
    first: i32,
    rows: Vec<RowStamp>,
}

type StyleKey = (i32, i32, u16);

#[derive(Default)]
struct Styles {
    indices: HashMap<StyleKey, u16>,
    values: Vec<StyleKey>,
}

impl Styles {
    fn index(&mut self, key: StyleKey) -> u16 {
        // A window contains at most 65,536 physical cells.
        *self.indices.entry(key).or_insert_with(|| {
            let index = self.values.len() as u16;
            self.values.push(key);
            index
        })
    }
}

fn put(out: &mut Vec<u8>, n: i32) {
    out.extend_from_slice(&n.to_le_bytes());
}

impl Terminal {
    pub fn packed_rows(
        &mut self,
        version: u64,
        first: i32,
        count: usize,
        previous: Option<u64>,
    ) -> Result<Vec<u8>> {
        self.check_window(version, first, count)?;
        let cols = usize::from(self.size.cols);
        let engine = self.native.as_mut().ok_or(Error::Closed)?;
        let view = engine.view()?;
        let mut stamps = vec![RowStamp::default(); count];
        let history = first.saturating_neg().max(0) as usize;
        if history < count {
            engine.stamps(first.max(0) as u16, &mut stamps[history..])?;
        }
        let base = self.exported.as_ref().filter(|b| {
            previous == Some(b.version)
                && b.first == first
                && b.rows.len() == count
                && b.epoch == self.epoch
                && b.shift == self.shift
        });
        let mut out = Vec::with_capacity(1100 + count * (4 + cols * 9));
        out.extend_from_slice(b"VTW1");
        out.extend_from_slice(&version.to_le_bytes());
        out.extend_from_slice(&base.map_or(u64::MAX, |b| b.version).to_le_bytes());
        put(&mut out, first);
        put(&mut out, count as i32);
        put(&mut out, cols as i32);
        let offset = out.len();
        put(&mut out, 0);
        for [r, g, b] in view.colors {
            out.extend_from_slice(&[b, g, r, 255]);
        }

        let mut budget = 8 << 20;
        let mut styles = Styles::default();
        let mut links = Links::default();
        let mut text = Vec::new();
        let mut indices = Vec::new();
        for (i, stamp) in stamps.iter().enumerate() {
            // Negative rows outside RenderState have no stable row id.
            if let Some(b) = base
                && (version == b.version
                    || (i >= history
                        && stamp.dirty == 0
                        && stamp.id == b.rows[i].id
                        && stamp.wrapped == b.rows[i].wrapped
                        && stamp.padded == b.rows[i].padded))
            {
                put(&mut out, 0);
                continue;
            }
            let descriptor = out.len();
            let widths = descriptor + 4;
            let ends = widths + cols;
            let attrs = ends + 4 * cols;
            out.resize(attrs + 2 * cols, 0);
            text.clear();
            indices.clear();
            let mut last = None;
            let mut flags = 1;
            let y = (self.screen.0 as i64 + i64::from(first) + i as i64) as u32;
            let wrap = engine.visit_row(
                y,
                self.size.cols,
                &mut budget,
                Some(&mut links),
                |x, width, style, link, chars| {
                    let x = usize::from(x);
                    let w = match width {
                        Width::Single => 1,
                        Width::Double => 2,
                        Width::Tail => 0,
                        Width::Padding => {
                            flags |= 4;
                            1
                        }
                    };
                    if w != 0 {
                        if chars.is_empty() {
                            text.extend_from_slice(&32u16.to_le_bytes());
                        }
                        for &cp in chars {
                            let c = char::from_u32(cp).ok_or(Error::Native)?;
                            for unit in c.encode_utf16(&mut [0; 2]) {
                                text.extend_from_slice(&unit.to_le_bytes());
                            }
                        }
                    }
                    out[widths + x] = w;
                    let end = (text.len() / 2) as u32;
                    out[ends + x * 4..ends + x * 4 + 4].copy_from_slice(&end.to_le_bytes());
                    let key = (style.fg, style.bg, style.flags);
                    let index = match last {
                        Some((k, index)) if k == key => index,
                        _ => {
                            let index = styles.index(key);
                            last = Some((key, index));
                            index
                        }
                    };
                    out[attrs + x * 2..attrs + x * 2 + 2].copy_from_slice(&index.to_le_bytes());
                    if let Some(index) = link {
                        if indices.is_empty() {
                            indices.resize(cols, -1i32);
                        }
                        indices[x] = index as i32;
                    }
                    Ok(())
                },
            )?;
            if wrap {
                flags |= 2;
            }
            if !indices.is_empty() {
                flags |= 8;
                for &index in &indices {
                    put(&mut out, index);
                }
            }
            let tag = ((text.len() as u32 / 2) << 4) | flags;
            out[descriptor..descriptor + 4].copy_from_slice(&tag.to_le_bytes());
            out.extend_from_slice(&text);
        }
        let tables = out.len() as u32;
        out[offset..offset + 4].copy_from_slice(&tables.to_le_bytes());
        put(&mut out, styles.values.len() as i32);
        for (fg, bg, flags) in styles.values {
            put(&mut out, fg);
            put(&mut out, bg);
            put(&mut out, flags.into());
        }
        let links = links.finish();
        put(&mut out, links.len() as i32);
        for uri in links {
            put(&mut out, uri.len() as i32);
            out.extend_from_slice(&uri);
        }
        // A rejected read must not consume dirtiness. A different window or a
        // missed delivery requires a new baseline, even for the same version.
        engine.clean()?;
        self.frames.invalidate_dirty_baseline();
        self.exported = Some(Baseline {
            version,
            epoch: self.epoch,
            shift: self.shift,
            first,
            rows: stamps,
        });
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Size;

    fn take<const N: usize>(data: &mut &[u8]) -> [u8; N] {
        let (v, rest) = data.split_at(N);
        *data = rest;
        v.try_into().unwrap()
    }
    fn int(data: &mut &[u8]) -> i32 {
        i32::from_le_bytes(take(data))
    }

    #[test]
    fn overwriting_wrapped_wide_char_invalidates_previous_row_padding() {
        let size = Size {
            cols: 8,
            rows: 3,
            cell_width: 8,
            cell_height: 16,
        };
        let mut t = Terminal::new(size, 100).unwrap();
        let first_tag = |bytes: &[u8]| int(&mut &bytes[36 + 259 * 4..]);
        let base = t.feed("\x1b[1;8H界".as_bytes()).unwrap().version;
        assert_eq!(first_tag(&t.packed_rows(base, 0, 3, None).unwrap()), 0x87);

        let next = t.feed(b"\ra").unwrap().version;
        let delta = t.packed_rows(next, 0, 3, Some(base)).unwrap();
        let full = t.packed_rows(next, 0, 3, None).unwrap();
        assert_eq!(first_tag(&full), 0x83);
        assert_eq!(first_tag(&delta), first_tag(&full));
    }

    #[test]
    fn packed_window_matches_grid_and_only_reuses_acknowledged_rows() {
        let size = Size {
            cols: 10,
            rows: 4,
            cell_width: 8,
            cell_height: 16,
        };
        let mut t = Terminal::new(size, 100).unwrap();
        let v=t.feed("\x1b[?2027h\x1b[1;31;44m\x1b]8;;urn:x\x07👩\u{200d}💻界\x1b]8;;\x07\x1b[0me\u{301}\r\n123456789界\x1b[4;1H".as_bytes()).unwrap().version;
        let grid = t.read_rows(v, 0, 4).unwrap();
        let bytes = t.packed_rows(v, 0, 4, None).unwrap();
        let mut data = &bytes[..];
        assert_eq!(take::<4>(&mut data), *b"VTW1");
        assert_eq!(u64::from_le_bytes(take(&mut data)), v);
        assert_eq!(i64::from_le_bytes(take(&mut data)), -1);
        assert_eq!([int(&mut data), int(&mut data), int(&mut data)], [0, 4, 10]);
        let table = int(&mut data) as usize;
        let mut tables = &bytes[table..];
        let styles = (0..int(&mut tables))
            .map(|_| (int(&mut tables), int(&mut tables), int(&mut tables)))
            .collect::<Vec<_>>();
        assert!(styles.len() < 10);
        assert_eq!(int(&mut tables), 1);
        assert_eq!(int(&mut tables), 5);
        assert_eq!(tables, b"urn:x");
        assert_eq!(grid.links, [tables]);
        for [r, g, b] in grid.colors {
            assert_eq!(take::<4>(&mut data), [b, g, r, 255]);
        }
        for row in grid.rows {
            let tag = int(&mut data);
            assert_eq!(tag & 2 != 0, row.wrapped);
            assert_eq!(
                tag & 4 != 0,
                row.cells.last().unwrap().width == Width::Padding
            );
            let widths = take::<10>(&mut data);
            let ends: [i32; 10] = std::array::from_fn(|_| int(&mut data));
            let indices: [u16; 10] = std::array::from_fn(|_| u16::from_le_bytes(take(&mut data)));
            let links: [i32; 10] =
                std::array::from_fn(|_| if tag & 8 == 0 { -1 } else { int(&mut data) });
            let text = (0..tag >> 4)
                .map(|_| u16::from_le_bytes(take(&mut data)))
                .collect::<Vec<_>>();
            let mut offset = 0;
            for (x, c) in row.cells.iter().enumerate() {
                assert_eq!(
                    widths[x],
                    match c.width {
                        Width::Double => 2,
                        Width::Tail => 0,
                        _ => 1,
                    }
                );
                let s = &c.style;
                assert_eq!(styles[indices[x] as usize], (s.fg, s.bg, s.flags.into()));
                assert_eq!(links[x], c.link_index.map_or(-1, |i| i as i32));
                let end = ends[x] as usize;
                assert_eq!(
                    String::from_utf16(&text[offset..end]).unwrap(),
                    if c.width == Width::Tail {
                        ""
                    } else if c.text.is_empty() {
                        " "
                    } else {
                        &c.text
                    }
                );
                offset = end;
            }
            assert_eq!(offset, text.len());
        }
        assert_eq!(bytes.len() - data.len(), table);

        // Two mutations with an intervening status read must not lose damage.
        t.feed(b"\x1b[4;1Hx").unwrap();
        t.read_rows(t.version(), 0, 0).unwrap();
        let next = t.feed(b"\x1b[4;2Hy").unwrap().version;
        let delta = t.packed_rows(next, 0, 4, Some(v)).unwrap();
        let mut data = &delta[36 + 259 * 4..];
        assert_eq!([int(&mut data), int(&mut data), int(&mut data)], [0; 3]);
        assert_ne!(int(&mut data), 0);
        let full = t.packed_rows(next, 0, 4, Some(v)).unwrap();
        assert_eq!(&full[12..20], &(-1i64).to_le_bytes());
        assert_ne!(int(&mut &full[36 + 259 * 4..]), 0);
    }
}
