// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::whitespace;
use serde_json::Value;
use std::collections::HashSet;
use std::fmt::Write;
use std::sync::LazyLock;

pub const MAX_LAYOUT_BYTES: usize = 65_536;
const MIN_COLUMNS: usize = 6;
const MAX_COLUMNS: usize = 8;
const TAIL: [&str; 2] = ["panel", "composer"];
pub const LEGACY_DEFAULT: &str = "esc,ctrl,alt,up,home,end|tab,btab,left,down,right,cc";
/// Generation of the built-in default a layout was derived from. Layouts stored before
/// generations existed carry no marker and belong to the first one.
pub const LEGACY_BASE: u32 = 1;
pub const DEFAULT_BASE: u32 = 2;
static LEGACY: LazyLock<KeyLayout> =
    LazyLock::new(|| legacy(LEGACY_DEFAULT).expect("built-in layout"));
static DEFAULT: LazyLock<KeyLayout> = LazyLock::new(current_default);

fn pair(primary: &str, secondary: Option<&str>) -> ShortcutSlot {
    ShortcutSlot {
        primary: ShortcutSpec::builtin(primary),
        secondary: secondary.map(ShortcutSpec::builtin),
    }
}

/// The first default with Home and End moved onto the arrows' swipe-up (beside paging),
/// freeing their places for the two shell symbols a soft keyboard hides behind a layout
/// switch. Every other key keeps its place.
fn current_default() -> KeyLayout {
    KeyLayout {
        height: KeyHeight::Standard,
        compact: false,
        base: DEFAULT_BASE,
        rows: vec![
            vec![
                pair("esc", None),
                pair("ctrl", None),
                pair("alt", None),
                pair("up", Some("pgup")),
                pair("slash", Some("tilde")),
                pair("minus", Some("pipe")),
                pair("panel", None),
            ],
            vec![
                pair("tab", None),
                pair("btab", None),
                pair("left", Some("home")),
                pair("down", Some("pgdn")),
                pair("right", Some("end")),
                pair("cc", None),
                pair("composer", None),
            ],
        ],
        stash: vec![vec![], vec![]],
    }
}

const MODIFIERS: &[&str] = &["ctrl", "alt", "shift"];
const KEYS: &[&str] = &[
    "esc", "tab", "btab", "up", "down", "left", "right", "home", "end", "pgup", "pgdn", "ins",
    "del", "bs", "enter", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "f10", "f11",
    "f12", "ca", "ce", "cu", "ck", "cw", "cy", "cl", "cd", "cz", "cr", "cp", "cn", "cb", "cc",
    "altenter", "slash", "minus", "pipe", "tilde", "under", "bslash", "grave",
];
const PADDING: [&[&str]; 2] = [
    &[
        "end", "pgup", "home", "del", "ins", "esc", "f1", "f2", "f3", "f4",
    ],
    &[
        "cc", "pgdn", "btab", "bs", "enter", "tab", "cd", "cz", "cb", "cr",
    ],
];
const SYMBOLS: &[&str] = &[
    "space", "pct", "dquote", "lbrack", "rbrack", "lbrace", "rbrace", "lparen", "rparen", "bang",
    "minus", "under", "plus", "eq", "star", "pipe", "colon", "semi", "qmark", "slash", "bslash",
    "caret", "at", "hash", "dollar", "amp", "comma", "dot", "squote", "grave", "tilde",
];
const ICONS: &[&str] = &[
    "return",
    "backspace",
    "tab",
    "space",
    "first_page",
    "last_page",
    "top",
    "bottom",
    "split_v",
    "split_h",
    "add",
    "close",
    "stop",
    "search",
    "history",
    "terminal",
    "swap_h",
    "window",
];

fn combo_target(key: &str) -> bool {
    matches!(key.as_bytes(), [b'a'..=b'z' | b'0'..=b'9'])
        || SYMBOLS.contains(&key)
        || (KEYS.contains(&key) && key != "btab" && !key.starts_with('c') && key != "altenter")
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeyHeight {
    Compact,
    Standard,
    Comfortable,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ShortcutStep {
    pub key: String,
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ShortcutAction {
    Builtin { id: String },
    Combo { steps: Vec<ShortcutStep> },
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ShortcutSpec {
    pub action: ShortcutAction,
    pub label: String,
    pub icon: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ShortcutSlot {
    pub primary: ShortcutSpec,
    pub secondary: Option<ShortcutSpec>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StashedSlot {
    pub slot: ShortcutSlot,
    pub at_end: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct KeyLayout {
    pub height: KeyHeight,
    pub compact: bool,
    pub base: u32,
    pub rows: Vec<Vec<ShortcutSlot>>,
    pub stash: Vec<Vec<StashedSlot>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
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

pub fn shortcut_label(raw: &str) -> String {
    raw.chars()
        .filter(|c| !c.is_control() && *c != '\u{fffd}')
        .collect::<String>()
        .trim_matches(whitespace)
        .chars()
        .take(4)
        .collect()
}

impl ShortcutSpec {
    pub fn builtin(id: &str) -> Self {
        Self {
            action: ShortcutAction::Builtin { id: id.into() },
            label: String::new(),
            icon: None,
        }
    }

    fn id(&self) -> Option<&str> {
        match &self.action {
            ShortcutAction::Builtin { id } => Some(id),
            ShortcutAction::Combo { .. } => None,
        }
    }

    fn modifier(&self) -> Option<&str> {
        self.id().filter(|s| MODIFIERS.contains(s))
    }

    fn valid(&self) -> bool {
        if self
            .icon
            .as_deref()
            .is_some_and(|icon| !ICONS.contains(&icon))
        {
            return false;
        }
        match &self.action {
            ShortcutAction::Builtin { id } => [KEYS, MODIFIERS, &TAIL]
                .iter()
                .any(|keys| keys.contains(&id.as_str())),
            ShortcutAction::Combo { steps } => {
                (1..=2).contains(&steps.len()) && steps.iter().all(|s| combo_target(&s.key))
            }
        }
    }
}

impl ShortcutSlot {
    fn builtin(id: &str) -> Self {
        Self {
            primary: ShortcutSpec::builtin(id),
            secondary: None,
        }
    }
    fn valid(&self) -> bool {
        self.primary.valid()
            && self
                .secondary
                .as_ref()
                .is_none_or(|s| s.valid() && s.modifier().is_none())
    }
}

impl KeyLayout {
    fn valid(&self) -> bool {
        if self.rows.len() != 2 || self.stash.len() != 2 {
            return false;
        }
        let cols = self.rows[0].len();
        let mut modifiers = HashSet::new();
        (MIN_COLUMNS..=MAX_COLUMNS).contains(&cols)
            && self.rows.iter().all(|row| {
                row.len() == cols
                    && row.iter().all(|slot| {
                        slot.valid()
                            && slot
                                .primary
                                .modifier()
                                .is_none_or(|id| modifiers.insert(id))
                    })
            })
            && self.stash.iter().all(|row| {
                row.len() <= MAX_COLUMNS - cols && row.iter().all(|entry| entry.slot.valid())
            })
    }

    pub fn is_default(&self) -> bool {
        self == &*DEFAULT
    }

    /// Keys of the default this layout was derived from that are no longer on the bar.
    pub fn displaced_defaults(&self) -> Vec<String> {
        let active = self.used();
        let basis: &KeyLayout = if self.base == LEGACY_BASE {
            &LEGACY
        } else {
            &DEFAULT
        };
        basis
            .rows
            .iter()
            .flatten()
            .filter_map(|s| s.primary.id())
            .filter(|id| *id != "panel" && !active.contains(*id))
            .map(str::to_owned)
            .collect()
    }

    fn used(&self) -> HashSet<String> {
        self.rows
            .iter()
            .flatten()
            .filter_map(|s| s.primary.id().map(str::to_owned))
            .collect()
    }
}

fn legacy(raw: &str) -> Option<KeyLayout> {
    let mut rows = Vec::new();
    for (i, row) in raw.split('|').enumerate() {
        let tail = TAIL.get(i)?;
        let mut slots = Vec::new();
        for id in row.split(',') {
            if slots.len() >= 6 || TAIL.contains(&id) {
                return None;
            }
            slots.push(ShortcutSlot::builtin(id));
        }
        if slots.len() != 6 {
            return None;
        }
        slots.push(ShortcutSlot::builtin(tail));
        rows.push(slots);
    }
    let layout = KeyLayout {
        height: KeyHeight::Standard,
        compact: false,
        base: LEGACY_BASE,
        rows,
        stash: vec![vec![], vec![]],
    };
    layout.valid().then_some(layout)
}

// The old reader coerces numeric strings for v/cols, but requires actual booleans for flags.
fn integer(value: &Value) -> Option<i32> {
    if let Some(n) = value.as_i64() {
        return Some(n as i32);
    }
    let n = value
        .as_f64()
        .or_else(|| value.as_str()?.trim().parse().ok())?;
    Some(n as i32)
}

fn flag(obj: &Value, key: &str) -> Option<bool> {
    obj.get(key).map_or(Some(false), Value::as_bool)
}

fn spec(v: &Value) -> Option<ShortcutSpec> {
    let label = if v["label"].is_null() {
        String::new()
    } else {
        shortcut_label(v["label"].as_str()?)
    };
    let icon = if v["icon"].is_null() {
        None
    } else {
        Some(v["icon"].as_str()?.to_owned()).filter(|s| !s.is_empty())
    };
    let action = match v["t"].as_str()? {
        "id" => ShortcutAction::Builtin {
            id: v["id"].as_str()?.into(),
        },
        "combo" => {
            let raw = v["steps"].as_array()?;
            if !(1..=2).contains(&raw.len()) {
                return None;
            }
            let mut steps = Vec::new();
            for s in raw {
                let key = match &s["k"] {
                    Value::String(k) => k.clone(),
                    Value::Number(n) => n.to_string(),
                    _ => return None,
                };
                steps.push(ShortcutStep {
                    key,
                    ctrl: flag(s, "c")?,
                    alt: flag(s, "a")?,
                    shift: flag(s, "s")?,
                });
            }
            ShortcutAction::Combo { steps }
        }
        _ => return None,
    };
    Some(ShortcutSpec {
        action,
        label,
        icon,
    })
}

fn slot(v: &Value) -> Option<ShortcutSlot> {
    let secondary = if v["s"].is_null() {
        None
    } else {
        Some(spec(&v["s"])?)
    };
    Some(ShortcutSlot {
        primary: spec(&v["p"])?,
        secondary,
    })
}

fn parse_json(raw: &str) -> Option<KeyLayout> {
    let v: Value = serde_json::from_str(raw).ok()?;
    let implicit = match integer(&v["v"])? {
        1 => true,
        2 => false,
        _ => return None,
    };
    let cols = integer(&v["cols"]).unwrap_or(7) as usize;
    if !(MIN_COLUMNS..=MAX_COLUMNS).contains(&cols) {
        return None;
    }
    let height = match v.get("height").map_or(Some("STANDARD"), Value::as_str)? {
        "COMPACT" => KeyHeight::Compact,
        "STANDARD" => KeyHeight::Standard,
        "COMFORTABLE" => KeyHeight::Comfortable,
        _ => return None,
    };
    let compact = flag(&v, "compact")?;
    let base = match v.get("base") {
        None => LEGACY_BASE,
        Some(n) => u32::try_from(n.as_u64()?).ok()?,
    };
    let raw_rows = v["rows"].as_array()?;
    if raw_rows.len() != 2 {
        return None;
    }
    let mut rows = Vec::new();
    for (i, row) in raw_rows.iter().enumerate() {
        let row = row.as_array()?;
        if row.len() != cols - usize::from(implicit) {
            return None;
        }
        let mut parsed = row.iter().map(slot).collect::<Option<Vec<_>>>()?;
        if implicit {
            parsed.push(ShortcutSlot::builtin(TAIL[i]));
        }
        rows.push(parsed);
    }
    let mut stash = vec![vec![], vec![]];
    if !v["stash"].is_null() {
        let raw_stash = v["stash"].as_array()?;
        if raw_stash.len() != 2 {
            return None;
        }
        for (i, row) in raw_stash.iter().enumerate() {
            let row = row.as_array()?;
            if row.len() > MAX_COLUMNS - cols {
                return None;
            }
            for entry in row {
                stash[i].push(StashedSlot {
                    slot: slot(entry)?,
                    at_end: flag(entry, "end")? && !implicit,
                });
            }
        }
    }
    let layout = KeyLayout {
        height,
        compact,
        base,
        rows,
        stash,
    };
    layout.valid().then_some(layout)
}

fn parse(stored: &str) -> Option<KeyLayout> {
    if stored.len() > MAX_LAYOUT_BYTES {
        return None;
    }
    let mut layout = if stored.trim_start_matches(whitespace).starts_with('{') {
        parse_json(stored)?
    } else {
        legacy(stored)?
    };
    // Keys never rearranged from an earlier default follow the current one; height and
    // symbol style stay as chosen. Any other layout is the user's own and is kept.
    if layout.base == LEGACY_BASE
        && layout.rows == LEGACY.rows
        && layout.stash.iter().all(Vec::is_empty)
    {
        layout.rows = DEFAULT.rows.clone();
        layout.base = DEFAULT_BASE;
    }
    Some(layout)
}

pub fn decode_extra_keys(stored: &str) -> KeyLayout {
    parse(stored).unwrap_or_else(|| DEFAULT.clone())
}

pub fn legacy_key_slots(stored: &str) -> Vec<Vec<String>> {
    let json = stored.trim_start_matches(whitespace).starts_with('{');
    let parsed = parse(stored);
    let limit = if json && parsed.is_some() {
        MAX_COLUMNS
    } else {
        6
    };
    parsed
        .as_ref()
        .unwrap_or(&DEFAULT)
        .rows
        .iter()
        .map(|row| {
            row.iter()
                .take(limit)
                .map(|s| s.primary.id().unwrap_or("custom").to_owned())
                .collect()
        })
        .collect()
}

pub fn encode_legacy_keys(rows: &[Vec<String>]) -> String {
    rows.iter()
        .map(|row| row.join(","))
        .collect::<Vec<_>>()
        .join("|")
}

// Preserve the original field order and slash escaping when writing a compact v2 record.
fn write_spec(out: &mut String, s: &ShortcutSpec) {
    match &s.action {
        ShortcutAction::Builtin { id } => write!(out, r#"{{"t":"id","id":"{id}""#).unwrap(),
        ShortcutAction::Combo { steps } => {
            out.push_str(r#"{"t":"combo","steps":["#);
            for (i, step) in steps.iter().enumerate() {
                if i != 0 {
                    out.push(',');
                }
                write!(out, r#"{{"k":"{}""#, step.key).unwrap();
                for (name, value) in [("c", step.ctrl), ("a", step.alt), ("s", step.shift)] {
                    if value {
                        write!(out, r#","{name}":true"#).unwrap();
                    }
                }
                out.push('}');
            }
            out.push(']');
        }
    }
    let label = shortcut_label(&s.label);
    if !label.is_empty() {
        out.push_str(r#","label":"#);
        out.push_str(&serde_json::to_string(&label).unwrap().replace('/', r"\/"));
    }
    if let Some(icon) = &s.icon {
        write!(out, r#","icon":"{icon}""#).unwrap();
    }
    out.push('}');
}

fn write_row<'a>(out: &mut String, entries: impl Iterator<Item = (&'a ShortcutSlot, bool)>) {
    out.push('[');
    for (i, (slot, end)) in entries.enumerate() {
        if i != 0 {
            out.push(',');
        }
        out.push_str(r#"{"p":"#);
        write_spec(out, &slot.primary);
        if let Some(sec) = &slot.secondary {
            out.push_str(r#","s":"#);
            write_spec(out, sec);
        }
        if end {
            out.push_str(r#","end":true"#);
        }
        out.push('}');
    }
    out.push(']');
}

pub fn encode_extra_keys(layout: &KeyLayout) -> String {
    if !layout.valid() || layout.is_default() {
        return String::new();
    }
    let height = match layout.height {
        KeyHeight::Compact => "COMPACT",
        KeyHeight::Standard => "STANDARD",
        KeyHeight::Comfortable => "COMFORTABLE",
    };
    let mut out = format!(
        r#"{{"v":2,"cols":{},"height":"{height}","compact":{},"rows":["#,
        layout.rows[0].len(),
        layout.compact
    );
    for (i, row) in layout.rows.iter().enumerate() {
        if i != 0 {
            out.push(',');
        }
        write_row(&mut out, row.iter().map(|slot| (slot, false)));
    }
    out.push(']');
    if layout.stash.iter().any(|r| !r.is_empty()) {
        out.push_str(r#","stash":["#);
        for (i, row) in layout.stash.iter().enumerate() {
            if i != 0 {
                out.push(',');
            }
            write_row(&mut out, row.iter().map(|s| (&s.slot, s.at_end)));
        }
        out.push(']');
    }
    if layout.base != LEGACY_BASE {
        write!(out, r#","base":{}"#, layout.base).unwrap();
    }
    out.push('}');
    out
}

fn anchored(row: &[ShortcutSlot]) -> bool {
    row.last()
        .and_then(|s| s.primary.id())
        .is_some_and(|id| TAIL.contains(&id))
}

fn padding(row: usize, used: &HashSet<String>) -> &'static str {
    PADDING[row]
        .iter()
        .chain(KEYS)
        .copied()
        .find(|&id| !used.contains(id))
        .unwrap_or("esc")
}

impl KeyLayout {
    // Omit the stash only when automatic expansion would restore the same slots and positions.
    fn normalize_stash(&mut self) {
        if self.stash.iter().all(Vec::is_empty) {
            return;
        }
        let mut used = self.used();
        for (i, entries) in self.stash.iter().enumerate() {
            let end = !anchored(&self.rows[i]);
            for entry in entries {
                let id = padding(i, &used);
                if entry.at_end != end || entry.slot != ShortcutSlot::builtin(id) {
                    return;
                }
                used.insert(id.to_owned());
            }
        }
        for row in &mut self.stash {
            row.clear();
        }
    }

    fn shrink(&mut self) {
        for (row, stash) in self.rows.iter_mut().zip(&mut self.stash) {
            let at_end = !anchored(row);
            let slot = row.remove(row.len() - if at_end { 1 } else { 2 });
            stash.insert(0, StashedSlot { slot, at_end });
        }
        self.normalize_stash();
    }

    fn expand(&mut self) {
        let mut used = self.used();
        for (i, (row, stash)) in self.rows.iter_mut().zip(&mut self.stash).enumerate() {
            let mut entry = if stash.is_empty() {
                StashedSlot {
                    slot: ShortcutSlot::builtin(padding(i, &used)),
                    at_end: false,
                }
            } else {
                stash.remove(0)
            };
            if entry
                .slot
                .primary
                .modifier()
                .is_some_and(|id| used.contains(id))
            {
                let replacement = KEYS
                    .iter()
                    .copied()
                    .find(|&id| !used.contains(id))
                    .unwrap_or("esc");
                entry.slot.primary = ShortcutSpec::builtin(replacement);
            }
            if let Some(id) = entry.slot.primary.id() {
                used.insert(id.to_owned());
            }
            let index = row.len() - usize::from(!entry.at_end && anchored(row));
            row.insert(index, entry.slot);
        }
        self.normalize_stash();
    }

    fn position(&self, row: i32, col: i32) -> Option<(usize, usize)> {
        self.rows.get(row as usize)?.get(col as usize)?;
        Some((row as usize, col as usize))
    }

    pub fn edit(mut self, edit: LayoutEdit) -> Self {
        if !self.valid() {
            return DEFAULT.clone();
        }
        match edit {
            LayoutEdit::Resize { columns } => {
                let columns = columns.clamp(MIN_COLUMNS as i32, MAX_COLUMNS as i32) as usize;
                while self.rows[0].len() > columns {
                    self.shrink();
                }
                while self.rows[0].len() < columns {
                    self.expand();
                }
                return self;
            }
            LayoutEdit::Primary { row, col, mut spec } => {
                let Some((r, c)) = self.position(row, col) else {
                    return self;
                };
                if !spec.valid() {
                    return self;
                }
                spec.label = shortcut_label(&spec.label);
                if let Some(id) = spec.modifier() {
                    let old = self.rows[r][c].primary.clone();
                    if let Some(existing) = self
                        .rows
                        .iter_mut()
                        .flatten()
                        .find(|s| s.primary.id() == Some(id))
                    {
                        existing.primary = old;
                    }
                }
                self.rows[r][c].primary = spec;
            }
            LayoutEdit::Secondary { row, col, mut spec } => {
                let Some((r, c)) = self.position(row, col) else {
                    return self;
                };
                if let Some(s) = &mut spec {
                    if !s.valid() || s.modifier().is_some() {
                        return self;
                    }
                    s.label = shortcut_label(&s.label);
                }
                self.rows[r][c].secondary = spec;
            }
            LayoutEdit::Swap {
                row,
                col,
                other_row,
                other_col,
            } => {
                let Some((r, c)) = self.position(row, col) else {
                    return self;
                };
                let Some((rr, cc)) = self.position(other_row, other_col) else {
                    return self;
                };
                if (r, c) == (rr, cc) {
                    return self;
                }
                let old = self.rows[r][c].clone();
                self.rows[r][c] = std::mem::replace(&mut self.rows[rr][cc], old);
            }
        }
        self.normalize_stash();
        self
    }
}
