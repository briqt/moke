// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::Size;
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VtExtraKey {
    Named { name: String },
    Chars { text: String },
    Macro { bytes: Vec<u8> },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VtKeyStep {
    pub key: VtExtraKey,
    pub modifiers: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VtInput {
    Physical {
        key: String,
        modifiers: u8,
    },
    Character {
        scalar: u32,
        physical: bool,
        modifiers: u8,
    },
    Extra {
        key: VtExtraKey,
        modifiers: u8,
    },
    Combo {
        steps: Vec<VtKeyStep>,
        modifiers: u8,
    },
    Mouse {
        button: u8,
        x: i32,
        y: i32,
        pressed: bool,
    },
    Paste {
        text: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VtScrollMode {
    Smart,
    Wheel,
    Arrows,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VtScrollRoute {
    Local,
    Wheel,
    Arrows,
    Ignore,
}

const NUM: u8 = 1;
const SHIFT: u8 = 2;
const CTRL: u8 = 4;
const ALT: u8 = 8;

pub fn consume_modifiers(modifiers: u8) -> u8 {
    // High nibble holds locks. Low nibble contains active keys.
    let locks = modifiers & 0xe0;
    locks | (locks >> 4) | (modifiers & NUM)
}
pub(crate) fn mouse(state: u32) -> u16 {
    match state >> 12 & 7 {
        1 => 9,
        2 => 1000,
        3 => 1002,
        4 => 1003,
        _ => 0,
    }
}
pub(crate) fn format_id(state: u32) -> u16 {
    match state >> 16 & 7 {
        1 => 1005,
        2 => 1006,
        3 => 1015,
        4 => 1016,
        _ => 0,
    }
}
fn modified(prefix: &str, last: char, mods: u8) -> Vec<u8> {
    let m = 1 + ((mods & SHIFT) >> 1) + ((mods & ALT) >> 2) + (mods & CTRL);
    if m == 1 {
        format!("\x1b{prefix}{last}")
    } else {
        format!("\x1b{prefix};{m}{last}")
    }
    .into_bytes()
}
fn named(name: &str, mods: u8, app: bool) -> Option<Vec<u8>> {
    let alt = mods & ALT != 0;
    let cursor = match name {
        "Up" => 'A',
        "Down" => 'B',
        "Right" => 'C',
        "Left" => 'D',
        "Home" => 'H',
        "End" => 'F',
        "F1" => 'P',
        "F2" => 'Q',
        "F3" => 'R',
        "F4" => 'S',
        "Insert" | "Delete" | "PageUp" | "PageDown" | "F5" | "F6" | "F7" | "F8" | "F9" | "F10"
        | "F11" | "F12" => {
            let prefix = match name {
                "Insert" => "[2",
                "Delete" => "[3",
                "PageUp" => "[5",
                "PageDown" => "[6",
                "F5" => "[15",
                "F6" => "[17",
                "F7" => "[18",
                "F8" => "[19",
                "F9" => "[20",
                "F10" => "[21",
                "F11" => "[23",
                _ => "[24",
            };
            return Some(modified(prefix, '~', mods));
        }
        "Esc" => return Some(vec![27]),
        "Tab" if mods & SHIFT != 0 => return Some(b"\x1b[Z".to_vec()),
        "Enter" | "Tab" | "Backspace" => {
            let c = match name {
                "Enter" => 13,
                "Tab" => 9,
                _ if mods & CTRL != 0 => 8,
                _ => 127,
            };
            return Some(if alt { vec![27, c] } else { vec![c] });
        }
        _ if name
            .strip_prefix('F')
            .is_some_and(|s| s.parse::<i32>().is_ok()) =>
        {
            return Some(vec![]);
        }
        _ => return None,
    };
    Some(if mods & (CTRL | ALT | SHIFT) != 0 {
        modified("[1", cursor, mods)
    } else {
        modified(
            if app || name.starts_with('F') {
                "O"
            } else {
                "["
            },
            cursor,
            0,
        )
    })
}
fn physical(key: &str, mods: u8, state: u32) -> Option<Vec<u8>> {
    let app = state & 1 != 0;
    let keypad = state & 2 != 0;
    let num = mods & NUM != 0;
    let name = match key {
        "BACK" => return None,
        "PAGE_UP" | "PAGE_DOWN" if mods & SHIFT != 0 => return None,
        "DPAD_CENTER" => return Some(vec![13]),
        "DPAD_UP" => "Up",
        "DPAD_DOWN" => "Down",
        "DPAD_LEFT" => "Left",
        "DPAD_RIGHT" => "Right",
        "MOVE_HOME" => "Home",
        "MOVE_END" => "End",
        "PAGE_UP" => "PageUp",
        "PAGE_DOWN" => "PageDown",
        "ESCAPE" => "Esc",
        "INSERT" => "Insert",
        "FORWARD_DEL" => "Delete",
        "DEL" => "Backspace",
        "TAB" => return named("Tab", mods & !ALT, app),
        "ENTER" => "Enter",
        "SPACE" => return (mods & CTRL != 0).then(|| vec![0]),
        "SYSRQ" => return Some(b"\x1b[32~".to_vec()),
        "BREAK" => return Some(b"\x1b[34~".to_vec()),
        "NUM_LOCK" => return keypad.then(|| b"\x1bOP".to_vec()),
        "NUMPAD_COMMA" => return Some(vec![b',']),
        "NUMPAD_DOT" if num => {
            return Some(if keypad {
                b"\x1bOn".to_vec()
            } else {
                vec![b'.']
            });
        }
        "NUMPAD_DOT" => "Delete",
        "NUMPAD_0" if !num => "Insert",
        "NUMPAD_1" if !num => "End",
        "NUMPAD_2" if !num => "Down",
        "NUMPAD_3" if !num => return named("PageDown", 0, app),
        "NUMPAD_4" if !num => "Left",
        "NUMPAD_6" if !num => "Right",
        "NUMPAD_7" if !num => "Home",
        "NUMPAD_8" if !num => "Up",
        "NUMPAD_9" if !num => return named("PageUp", 0, app),
        _ if key.starts_with("NUMPAD_") => {
            let (normal, last) = match &key[7..] {
                "ENTER" => (10, 'M'),
                "MULTIPLY" => (b'*', 'j'),
                "ADD" => (b'+', 'k'),
                "SUBTRACT" => (b'-', 'm'),
                "DIVIDE" => (b'/', 'o'),
                "EQUALS" => (b'=', 'X'),
                s if matches!(s.as_bytes(), [b'0'..=b'9']) => {
                    (s.as_bytes()[0], (s.as_bytes()[0] - b'0' + b'p') as char)
                }
                _ => return None,
            };
            return Some(if keypad {
                modified("O", last, mods)
            } else {
                vec![normal]
            });
        }
        "F1" | "F2" | "F3" | "F4" | "F5" | "F6" | "F7" | "F8" | "F9" | "F10" | "F11" | "F12" => key,
        _ => return None,
    };
    named(name, mods, app)
}
/// Character input has no mode dependencies, including before the first resize.
pub fn encode_character(scalar: u32, physical: bool, modifiers: u8) -> Result<Vec<u8>> {
    Ok(character(
        char::from_u32(scalar).ok_or(Error::Bounds)?,
        modifiers,
        physical,
        false,
    ))
}

fn character(mut c: char, mods: u8, physical: bool, extra: bool) -> Vec<u8> {
    if mods & CTRL != 0 {
        c = match c {
            'a'..='z' | 'A'..='Z' => ((c as u8) & 31) as char,
            ' ' | '2' => '\0',
            '[' | '3' => '\x1b',
            '\\' | '4' => '\x1c',
            ']' | '5' => '\x1d',
            '^' | '6' => '\x1e',
            '_' | '/' | '7' => '\x1f',
            '8' => '\x7f',
            '@' if extra => '\0',
            '~' if extra => '\x1e',
            '-' if extra => '\x1f',
            '?' if extra => '\x7f',
            _ => c,
        }
    }
    if physical {
        c = match c {
            '\u{2dc}' => '~',
            '\u{2cb}' => '\x60',
            '\u{2c6}' => '^',
            _ => c,
        };
    }
    let mut out = Vec::with_capacity(5);
    if mods & ALT != 0 {
        out.push(27)
    }
    out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
    out
}
fn extra(key: VtExtraKey, mods: u8, app: bool, step: bool) -> Option<Vec<u8>> {
    match key {
        VtExtraKey::Named { name } => named(&name, mods, app),
        VtExtraKey::Macro { bytes } => Some(bytes),
        VtExtraKey::Chars { text } => {
            let mut chars = text.chars();
            if let Some(mut c) = chars.next()
                && c.len_utf16() == 1
                && chars.next().is_none()
            {
                if step && mods & (SHIFT | CTRL) == SHIFT {
                    let mut upper = c.to_uppercase();
                    if let Some(u) = upper.next()
                        && upper.next().is_none()
                    {
                        c = u
                    }
                }
                Some(character(c, mods, false, true))
            } else {
                Some(text.into_bytes())
            }
        }
    }
}
fn mouse_bytes(
    state: u32,
    size: Size,
    button: u8,
    x: i32,
    y: i32,
    pressed: bool,
) -> Option<Vec<u8>> {
    let tracking = mouse(state);
    // xterm X10 reports only presses of buttons 1..3, with no
    // modifier bits. Wheel and motion codes do not represent buttons.
    let button = if tracking == 9 {
        if !pressed || button >= 32 || button & 3 == 3 {
            return None;
        }
        button & 3
    } else {
        if button & 32 != 0 && !matches!(tracking, 1002 | 1003) {
            return None;
        }
        button
    };
    let x = x.clamp(1, size.cols.into()) as u32;
    let y = y.clamp(1, size.rows.into()) as u32;
    let code = if pressed { button } else { 3 };
    let format = format_id(state);
    match format {
        1006 | 1016 => {
            let (x, y) = if format == 1016 {
                (
                    (x - 1) * u32::from(size.cell_width) + 1,
                    (y - 1) * u32::from(size.cell_height) + 1,
                )
            } else {
                (x, y)
            };
            let last = if pressed { 'M' } else { 'm' };
            Some(format!("\x1b[<{button};{x};{y}{last}").into_bytes())
        }
        1015 => Some(format!("\x1b[{};{x};{y}M", u16::from(code) + 32).into_bytes()),
        1005 if x <= 2015 && y <= 2015 => Some(
            format!(
                "\x1b[M{}{}{}",
                char::from_u32(32 + u32::from(code))?,
                char::from_u32(x + 32)?,
                char::from_u32(y + 32)?
            )
            .into_bytes(),
        ),
        0 if x <= 223 && y <= 223 => Some(vec![
            27,
            b'[',
            b'M',
            code.checked_add(32)?,
            x as u8 + 32,
            y as u8 + 32,
        ]),
        _ => None,
    }
}

fn encode(state: u32, size: Size, input: VtInput) -> Result<Option<Vec<u8>>> {
    let app = state & 1 != 0;
    Ok(match input {
        VtInput::Physical { key, modifiers } => physical(&key, modifiers, state),
        VtInput::Character {
            scalar,
            physical,
            modifiers,
        } => Some(encode_character(scalar, physical, modifiers)?),
        VtInput::Extra { key, modifiers } => extra(key, modifiers, app, false),
        VtInput::Combo { steps, modifiers } => {
            let single = steps.len() == 1;
            let mut out = Vec::new();
            for step in steps {
                let m = if single && step.modifiers & 14 == 0 {
                    modifiers
                } else {
                    step.modifiers
                };
                let Some(part) = extra(step.key, m, app, true) else {
                    return Ok(None);
                };
                out.extend(part);
            }
            Some(out)
        }
        VtInput::Mouse {
            button,
            x,
            y,
            pressed,
        } => mouse_bytes(state, size, button, x, y, pressed),
        VtInput::Paste { mut text } => {
            text.retain(|c| !matches!(c, '\x1b' | '\u{80}'..='\u{9f}'));
            let text = text.replace("\r\n", "\r").replace('\n', "\r");
            Some(
                if state & 16 != 0 {
                    format!("\x1b[200~{text}\x1b[201~")
                } else {
                    text
                }
                .into_bytes(),
            )
        }
    })
}

fn route(state: u32, mode: VtScrollMode, selecting: bool, running: bool) -> VtScrollRoute {
    use VtScrollRoute::*;
    if selecting {
        return Local;
    }
    let route = match mode {
        VtScrollMode::Smart | VtScrollMode::Wheel if mouse(state) == 9 => Ignore,
        VtScrollMode::Wheel => Wheel,
        VtScrollMode::Arrows => Arrows,
        VtScrollMode::Smart if mouse(state) != 0 => Wheel,
        VtScrollMode::Smart if state & 128 != 0 => Arrows,
        VtScrollMode::Smart => Local,
    };
    if running || route == Local {
        route
    } else {
        Ignore
    }
}
impl Terminal {
    pub fn encode_input(&self, revision: i64, input: VtInput) -> Result<Option<Vec<u8>>> {
        let engine = self.engine()?;
        if self.life.eof {
            return Err(Error::Closed);
        }
        if engine.frame_revisions()[1] as i64 != revision {
            return Err(Error::Stale);
        }
        encode(engine.input_state(), self.size, input)
    }
    pub fn current_scroll_route(&self, mode: VtScrollMode) -> Result<VtScrollRoute> {
        Ok(route(
            self.engine()?.input_state(),
            mode,
            false,
            !self.life.eof,
        ))
    }
    pub fn scroll_route(
        &self,
        stamp: &VtFrameStamp,
        generation: i64,
        mode: VtScrollMode,
        selecting: bool,
        running: bool,
    ) -> Result<VtScrollRoute> {
        let engine = self.engine()?;
        // A gesture belongs to the view and screen. Output and repaint
        // between publication and pointer-down do not change that identity.
        let published = &self.frames.published.as_ref().ok_or(Error::Stale)?.stamp;
        if stamp.session_id != published.session_id
            || stamp.binding != published.binding
            || stamp.alternate != self.screen.1
            || stamp.screen_epoch != self.life.screen_epoch
            || stamp.history_generation != self.life.generation[usize::from(self.screen.1)]
            || engine.frame_revisions()[0] as i64 != generation
        {
            return Err(Error::Stale);
        }
        Ok(route(
            engine.input_state(),
            mode,
            selecting,
            running && !self.life.eof,
        ))
    }
}

#[cfg(test)]
#[path = "input_tests.rs"]
mod tests;
