// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Enum)]
pub enum KeyHeight {
    Compact,
    Standard,
    Comfortable,
}

#[uniffi::remote(Record)]
pub struct ShortcutStep {
    pub key: String,
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
}

#[uniffi::remote(Enum)]
pub enum ShortcutAction {
    Builtin { id: String },
    Combo { steps: Vec<ShortcutStep> },
}

#[uniffi::remote(Record)]
pub struct ShortcutSpec {
    pub action: ShortcutAction,
    pub label: String,
    pub icon: Option<String>,
}

#[uniffi::remote(Record)]
pub struct ShortcutSlot {
    pub primary: ShortcutSpec,
    pub secondary: Option<ShortcutSpec>,
}

#[uniffi::remote(Record)]
pub struct StashedSlot {
    pub slot: ShortcutSlot,
    pub at_end: bool,
}

#[uniffi::remote(Record)]
pub struct KeyLayout {
    pub height: KeyHeight,
    pub compact: bool,
    pub rows: Vec<Vec<ShortcutSlot>>,
    pub stash: Vec<Vec<StashedSlot>>,
}

#[uniffi::remote(Enum)]
pub enum LayoutEdit {
    Resize {
        columns: i32,
    },
    Primary {
        row: i32,
        col: i32,
        spec: ShortcutSpec,
    },
    Secondary {
        row: i32,
        col: i32,
        spec: Option<ShortcutSpec>,
    },
    Swap {
        row: i32,
        col: i32,
        other_row: i32,
        other_col: i32,
    },
}

#[uniffi::export]
pub fn decode_extra_keys(stored: String) -> KeyLayout {
    domain::decode_extra_keys(&stored)
}

#[uniffi::export]
pub fn encode_extra_keys(layout: KeyLayout) -> String {
    domain::encode_extra_keys(&layout)
}

#[uniffi::export]
pub fn edit_extra_keys(layout: KeyLayout, edit: LayoutEdit) -> KeyLayout {
    layout.edit(edit)
}

#[uniffi::export]
pub fn displaced_defaults(layout: KeyLayout, basis: Option<KeyLayout>) -> Vec<String> {
    layout.displaced_defaults(basis.as_ref())
}

#[uniffi::export]
pub fn is_previous_default(stored: String) -> bool {
    domain::is_previous_default(&stored)
}

#[uniffi::export]
pub fn legacy_default_keys() -> String {
    domain::LEGACY_DEFAULT.to_owned()
}

#[uniffi::export]
pub fn legacy_key_slots(stored: String) -> Vec<Vec<String>> {
    domain::legacy_key_slots(&stored)
}

#[uniffi::export]
pub fn encode_legacy_keys(rows: Vec<Vec<String>>) -> String {
    domain::encode_legacy_keys(&rows)
}

#[uniffi::export]
pub fn shortcut_label(raw: String) -> String {
    domain::shortcut_label(&raw)
}
