// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{exec::Cache, *};
use crate::port::Port;

pub(super) struct Change {
    pub bytes: Option<StoreBytes>,
    pub waiter: Option<u64>,
    pub result: StoreResult,
}
impl StoreEdit {
    pub(super) fn blocks(&self) -> (Vec<Block>, Option<Block>) {
        match self {
            Self::EpochAdvance { .. } => (vec![], None),
            Self::Replace { name, .. } => (vec![*name], Some(*name)),
        }
    }
    pub(super) fn retryable(&self) -> bool {
        false
    }
    pub(super) fn evaluate(&self, cache: &Cache, _port: &Port) -> Result<Change, StoreResult> {
        match self {
            Self::EpochAdvance { .. } => unreachable!(),
            Self::Replace {
                name,
                expected,
                doc,
            } => {
                if cache.blocks[name].revision != *expected {
                    return Err(StoreStatus::Conflict.into());
                }
                Ok(Change {
                    bytes: doc.clone(),
                    waiter: None,
                    result: StoreStatus::Saved.into(),
                })
            }
        }
    }
}
