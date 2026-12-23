// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Wipe credential fields owned by the backup and its preview, including
//! copies in the change lists. This does not cover external record owners.
use super::Preview;
use moke_domain::store::{Bundle, Value};
use zeroize::{Zeroize, Zeroizing};

pub(super) struct Opened(Bundle);

impl Opened {
    pub(super) fn protect(file: Bundle) -> Zeroizing<Self> {
        Zeroizing::new(Self(file))
    }
}

impl std::ops::Deref for Opened {
    type Target = Bundle;
    fn deref(&self) -> &Bundle {
        &self.0
    }
}

impl std::ops::DerefMut for Opened {
    fn deref_mut(&mut self) -> &mut Bundle {
        &mut self.0
    }
}

fn strings(value: &mut Value) {
    match value {
        Value::String(s) => s.zeroize(),
        Value::Object(map) => map.values_mut().for_each(strings),
        Value::Array(items) => items.iter_mut().for_each(strings),
        _ => {}
    }
}

impl Zeroize for Opened {
    fn zeroize(&mut self) {
        self.0.snapshot.zeroize();
        strings(&mut self.0.settings);
        #[cfg(test)]
        super::tests::after_wipe(&self.0);
    }
}

impl Zeroize for Preview {
    fn zeroize(&mut self) {
        self.local.zeroize();
        strings(&mut self.prefs);
        self.changes.zeroize();
    }
}
