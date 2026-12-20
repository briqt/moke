// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{
    Change, Error, Grid, Result,
    codec::{Fields, bytes, number},
};

impl Grid {
    pub(super) fn check(self) -> Result<Self> {
        if self.cols < 2
            || self.rows < 2
            || self.rows > 50_000
            || usize::from(self.cols) * usize::from(self.rows) > 1 << 20
        {
            Err(Error::Limit)
        } else {
            Ok(self)
        }
    }
}

pub(super) fn keys(out: &mut Vec<u8>, data: &[u8]) {
    let mut inner = Vec::new();
    bytes(&mut inner, 4, data);
    push(out, 2, &inner);
}

pub(super) fn resize(out: &mut Vec<u8>, grid: Grid) {
    let mut inner = Vec::new();
    number(&mut inner, 5, grid.cols.into());
    number(&mut inner, 6, grid.rows.into());
    push(out, 3, &inner);
}

fn push(out: &mut Vec<u8>, tag: u32, inner: &[u8]) {
    let mut op = Vec::new();
    bytes(&mut op, tag, inner);
    bytes(out, 1, &op);
}

pub(super) fn host(diff: &[u8]) -> Result<Vec<Change>> {
    let mut fields = Fields(diff);
    let mut changes = Vec::new();
    while let Some((tag, kind)) = fields.next()? {
        if tag != 1 {
            fields.skip(tag, kind)?;
            continue;
        }
        if changes.len() == 8192 {
            return Err(Error::Limit);
        }
        let mut op = Fields(fields.bytes(kind)?);
        let (action, wire) = op.next()?.ok_or(Error::Malformed)?;
        let mut item = Fields(op.bytes(wire)?);
        if !op.0.is_empty() {
            return Err(Error::Malformed);
        }
        let (mut text, mut width, mut height, mut echo) = (None, None, None, None);
        while let Some((key, kind)) = item.next()? {
            match (action, key) {
                (2, 4) => text = Some(item.bytes(kind)?),
                (3, 5) => {
                    width = Some(u16::try_from(item.number(kind)?).map_err(|_| Error::Limit)?)
                }
                (3, 6) => {
                    height = Some(u16::try_from(item.number(kind)?).map_err(|_| Error::Limit)?)
                }
                (7, 8) => echo = Some(item.number(kind)?),
                _ => item.skip(key, kind)?,
            }
        }
        changes.push(match action {
            2 => Change::Draw(text.ok_or(Error::Malformed)?.to_vec()),
            3 => Change::Resize(
                Grid {
                    cols: width.ok_or(Error::Malformed)?,
                    rows: height.ok_or(Error::Malformed)?,
                }
                .check()?,
            ),
            7 => Change::Echo(echo.ok_or(Error::Malformed)?),
            _ => return Err(Error::Malformed),
        });
    }
    Ok(changes)
}
