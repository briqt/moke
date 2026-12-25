// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{
    input::{format_id, mouse},
    *,
};
use crate::{Change, Effect, Event, Palette, Point, Size};
use std::time::Duration;

pub enum Mutation {
    Feed {
        bytes: Vec<u8>,
        visible: bool,
        visibility_epoch: i64,
    },
    Resize {
        size: Size,
        anchor: Option<Point>,
    },
    Palette(Box<Palette>),
    CursorStyle(u8),
    PrimaryOnly(bool),
    /// The host is a console on Windows. It draws its screen again after every
    /// change of size.
    Console,
    /// Show this over the screen until it is replaced.
    Shadow(Option<super::Shadow>),
    /// A peer draws the screen while this holds the account its copies use.
    Drawn(Option<crate::replica::Budget>),
    Reset,
    Eof,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum VtResetKind {
    Local,
    Soft,
    Hard,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct VtColorChange {
    pub index: u16,
    pub argb: i32,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum EngineEffect {
    Reply(Vec<u8>),
    Bell,
    Title(String),
    Clipboard {
        text: String,
        visibility_epoch: i64,
        session_id: String,
    },
    Notification(Option<String>, String),
    Directory {
        uri: String,
        point: Option<Point>,
        alternate: bool,
        screen_epoch: i64,
        history_generation: i64,
        shift: i64,
    },
    Color {
        palette_version: i64,
        changes: Vec<VtColorChange>,
    },
    Mode {
        id: u16,
        enabled: bool,
    },
    SaveMode(u16),
    RestoreMode(u16),
    SaveCursor,
    RestoreCursor,
    Screen {
        alternate: bool,
        screen_epoch: i64,
    },
    Reset(VtResetKind),
}
#[derive(Clone, Debug)]
pub struct EngineEvent {
    pub sequence: i64,
    pub effect: EngineEffect,
}
#[derive(Clone, Debug)]
pub struct EngineUpdate {
    pub session_id: String,
    pub text_version: i64,
    pub view_revision: i64,
    pub input_generation: i64,
    pub encoding_revision: i64,
    pub screen_epoch: i64,
    pub layout_epoch: i64,
    pub alternate: bool,
    pub history_generation: i64,
    pub shift: i64,
    pub history: i32,
    /// The text version that history was last cleared in, or zero. Earlier
    /// frames show rows that are gone. Rows that output pushes out or another
    /// size moves are no such rows.
    pub cleared: i64,
    pub anchor: Option<Point>,
    pub events: Vec<EngineEvent>,
    pub search_refresh_needed: bool,
    pub eof: bool,
    pub mouse_mode: u16,
    pub mouse_format: u16,
    pub focus_reporting: bool,
    /// The number of the last program that wants to hear of focus, or 0 if it
    /// is gone, even if it left the mode on.
    pub focus_request: u64,
}

#[derive(Debug)]
pub(crate) enum Signal {
    Host(Effect),
    Directory {
        uri: String,
        point: Point,
        alternate: bool,
        screen_epoch: i64,
        history_generation: i64,
        shift: i64,
        row: Option<i32>,
    },
    Action {
        op: u8,
        id: u16,
        enabled: bool,
        changed: u32,
        state: u32,
    },
    Colors(Box<Palette>),
    Failed,
}

/// A program that sets its modes again, as after a stop, is done in this time.
const SETS: Duration = Duration::from_secs(1);

/// Who wants to hear of focus. A program that was killed leaves the mode on,
/// and a shell takes the reports for keys.
#[derive(Default)]
pub(crate) struct FocusRequest {
    count: u64,
    stands: bool,
    /// When a program asked last, or was taken for gone.
    at: Duration,
}
impl FocusRequest {
    fn number(&self) -> u64 {
        if self.stands { self.count } else { 0 }
    }

    /// A mode was set, or anything else that `changed` some of them. Both are
    /// bits of `vt_input_state`.
    fn follow(&mut self, set: Option<u16>, changed: u32, state: u32, now: Duration) {
        const FOCUS: u32 = 1 << 2;
        const PASTE: u32 = 1 << 4;
        let together = now < self.at + SETS;
        if state & FOCUS == 0 {
            self.stands = false;
        } else if changed & FOCUS != 0 || set == Some(1004) {
            if changed & FOCUS != 0 || !self.stands && !together {
                self.count += 1;
            }
            (self.stands, self.at) = (true, now);
        } else if self.stands && !together && set == Some(2004) && changed & PASTE == 0 {
            // Line editors turn bracketed paste on for every line they read. It
            // was on already, so the program before did not leave in order.
            (self.stands, self.at) = (false, now);
        }
    }
}

#[derive(Default)]
pub(crate) struct Lifecycle {
    pub(crate) eof: bool,
    pub(crate) visibility: Option<i64>,
    pub(crate) retired: Option<i64>,
    pub(crate) shifts: [u64; 2],
    pub(crate) generation: [i64; 2],
    pub(crate) screen_epoch: i64,
    pub(crate) cleared: i64,
    /// What `read_from` was told last.
    pub(crate) read: super::Place,
    pub(crate) formal: bool,
    pub(crate) bound: bool,
    pub(crate) focus: FocusRequest,
}

impl Terminal {
    pub(crate) fn check_writer(&self) -> Result<()> {
        self.engine()?;
        if self.life.bound && !self.life.formal {
            return Err(if self.life.eof {
                Error::Closed
            } else {
                Error::Unavailable
            });
        }
        Ok(())
    }
    pub fn clipboard_current(&self, session: &str, epoch: i64, visible: bool) -> Result<bool> {
        self.engine()?;
        Ok(visible
            && !self.life.eof
            && self.frames.session.as_deref() == Some(session)
            && self.life.visibility == Some(epoch))
    }
    pub(crate) fn revoke_visibility(&mut self) {
        if let Some(epoch) = self.life.visibility.take() {
            self.life.retired = Some(epoch);
        }
        self.hidden_escape = true;
        if let Some(osc) = &mut self.osc {
            osc.restrict(false)
        }
    }
    pub fn apply_mutation(
        &mut self,
        session_id: String,
        mutation: Mutation,
    ) -> Result<EngineUpdate> {
        self.engine()?;
        if session_id.is_empty() {
            return Err(Error::Bounds);
        }
        if session_id.len() > 4096 {
            return Err(Error::Limit);
        }
        if self
            .frames
            .session
            .as_ref()
            .is_some_and(|s| s != &session_id)
        {
            return Err(Error::Stale);
        }
        if self.life.eof
            && matches!(
                mutation,
                Mutation::Feed { .. } | Mutation::Reset | Mutation::PrimaryOnly(_)
            )
        {
            return Err(Error::Closed);
        }
        let unbound = self.frames.session.is_none();
        self.frames
            .session
            .get_or_insert_with(|| session_id.clone());
        self.life.formal = true;
        let result = self.mutate(mutation);
        self.life.formal = false;
        if self.native.is_none() {
            // Nothing is left that could show the copies again.
            self.drawn = None;
        }
        if result.is_err() && unbound {
            self.frames.session = None
        }
        let change = result?;
        self.life.bound = true;
        let state = self.engine()?.input_state();
        let [input, encoding, screen_epoch] = self.engine()?.frame_revisions();
        if self.life.screen_epoch != screen_epoch as i64 {
            return Err(Error::Native);
        }
        Ok(EngineUpdate {
            session_id,
            text_version: self.frames.text_version,
            view_revision: self.frames.view_revision,
            input_generation: input as i64,
            encoding_revision: encoding as i64,
            screen_epoch: self.life.screen_epoch,
            layout_epoch: self.frames.layout_epoch,
            alternate: self.screen.1,
            history_generation: self.life.generation[self.screen.1 as usize],
            shift: self.shift as i64,
            history: self.history()? as i32,
            cleared: self.life.cleared,
            anchor: change.anchor,
            events: change.stream,
            search_refresh_needed: self.frames.overlays.refresh_needed,
            eof: self.life.eof,
            mouse_mode: mouse(state),
            mouse_format: format_id(state),
            focus_reporting: state & 4 != 0,
            focus_request: self.life.focus.number(),
        })
    }
    fn mutate(&mut self, mutation: Mutation) -> Result<Change> {
        match mutation {
            Mutation::Feed {
                bytes,
                visible,
                visibility_epoch,
            } => {
                if visibility_epoch < 0 {
                    return Err(Error::Bounds);
                }
                if !visible || self.life.visibility != Some(visibility_epoch) {
                    self.revoke_visibility();
                }
                if !visible {
                    self.life.retired = Some(
                        self.life
                            .retired
                            .map_or(visibility_epoch, |old| old.max(visibility_epoch)),
                    );
                }
                let current = visible && self.life.retired.is_none_or(|old| visibility_epoch > old);
                self.life.visibility = current.then_some(visibility_epoch);
                if !bytes.is_empty() {
                    return self.feed_with_visibility(&bytes, current);
                }
            }
            Mutation::Resize { size, anchor } => {
                if let Some(p) = anchor
                    && (p.col >= self.size.cols
                        || p.row < -(self.history()? as i32)
                        || p.row >= i32::from(self.size.rows))
                {
                    return Err(Error::Bounds);
                }
                return self.resize(size, anchor);
            }
            Mutation::CursorStyle(shape) => {
                if shape > 2 {
                    return Err(Error::Bounds);
                }
                self.native
                    .as_mut()
                    .ok_or(Error::Closed)?
                    .set_cursor_shape(shape);
                self.frames.redraw();
            }
            Mutation::Palette(colors) => return self.set_palette(*colors),
            Mutation::PrimaryOnly(enabled) => self.primary_only(enabled)?,
            Mutation::Console => self.set_console(true)?,
            Mutation::Shadow(shadow) => self.frames.cast(shadow),
            Mutation::Drawn(budget) => {
                if budget.is_none() {
                    self.frames.cast(None);
                }
                self.set_drawn(budget)?;
            }
            Mutation::Reset => return self.reset(),
            Mutation::Eof => {
                // Mutations are synchronous. All complete effects have already
                // been handed off before this barrier. Discard incomplete OSC.
                self.life.eof = true;
                self.set_console(false)?;
                self.frames.cast(None);
                self.osc = None;
                self.revoke_visibility();
            }
        }
        Ok(Change {
            version: self.version,
            events: vec![],
            stream: vec![],
            anchor: None,
        })
    }

    pub(crate) fn change(&mut self, signals: Vec<Signal>, anchor: Option<Point>) -> Result<Change> {
        use EngineEffect as E;
        self.version += 1;
        let mut stream = Vec::new();
        let mut events = Vec::new();
        let formal = self.life.formal;
        let mut sequence = self.sequence;
        let mut issue = |effect| {
            if formal {
                sequence += 1;
                stream.push(EngineEvent {
                    sequence: sequence as i64,
                    effect,
                });
            }
        };
        for signal in signals {
            let mut directory_row = None;
            let legacy = match signal {
                Signal::Failed => return Err(Error::Native),
                Signal::Host(host) => host,
                Signal::Directory {
                    uri,
                    point,
                    alternate,
                    screen_epoch,
                    history_generation,
                    shift,
                    row,
                } => {
                    if formal {
                        issue(E::Directory {
                            point: (!uri.is_empty()).then_some(point),
                            uri,
                            alternate,
                            screen_epoch,
                            history_generation,
                            shift,
                        });
                        continue;
                    }
                    directory_row = row;
                    Effect::Directory(uri)
                }
                Signal::Colors(colors) => {
                    self.frames.palette_version += 1;
                    if formal {
                        let changes = colors
                            .iter()
                            .zip(&self.colors)
                            .enumerate()
                            .filter(|(_, (a, b))| a != b)
                            .map(|(index, (&[r, g, b], _))| VtColorChange {
                                index: index as u16,
                                argb: i32::from_be_bytes([255, r, g, b]),
                            })
                            .collect();
                        issue(E::Color {
                            palette_version: self.frames.palette_version,
                            changes,
                        });
                    }
                    self.colors = *colors;
                    continue;
                }
                Signal::Action {
                    op,
                    id,
                    enabled,
                    changed,
                    state,
                } => {
                    let set = (op == 0 && enabled).then_some(id);
                    self.life.focus.follow(set, changed, state, self.height.now);
                    let reset = matches!(op, 3 | 7 | 8);
                    if reset || changed & 128 != 0 {
                        self.life.screen_epoch += 1;
                    }
                    if !reset && changed & 32 != 0 {
                        self.frames.palette_version += 1
                    }
                    match op {
                        0 | 6 => (),
                        1 => issue(E::SaveMode(id)),
                        2 => issue(E::RestoreMode(id)),
                        3 => issue(E::Reset(VtResetKind::Soft)),
                        4 => issue(E::SaveCursor),
                        5 => issue(E::RestoreCursor),
                        7 => issue(E::Reset(VtResetKind::Hard)),
                        8 => issue(E::Reset(VtResetKind::Local)),
                        _ => return Err(Error::Native),
                    }
                    if matches!(op, 0 | 2) && id == 1048 {
                        issue(if enabled {
                            E::SaveCursor
                        } else {
                            E::RestoreCursor
                        })
                    }
                    if changed & 128 != 0 {
                        issue(E::Screen {
                            alternate: state & 128 != 0,
                            screen_epoch: self.life.screen_epoch,
                        });
                    }
                    if !reset {
                        for (bit, id) in [1, 66, 1004, 1007, 2004, 5, 25, 0, 6, 7, 69]
                            .into_iter()
                            .enumerate()
                        {
                            if id != 0 && changed & (1 << bit) != 0 {
                                issue(E::Mode {
                                    id,
                                    enabled: state & (1 << bit) != 0,
                                })
                            }
                        }
                        for get in [mouse, format_id] {
                            let (old, new) = (get(state ^ changed), get(state));
                            if old != new {
                                issue(E::Mode {
                                    id: if new == 0 { old } else { new },
                                    enabled: new != 0,
                                })
                            }
                        }
                    }
                    if formal || !matches!(op, 7 | 8) {
                        continue;
                    }
                    Effect::Reset
                }
            };
            if !formal {
                self.sequence += 1;
                events.push(Event {
                    sequence: self.sequence,
                    effect: legacy,
                    directory_row,
                });
                continue;
            }
            issue(match legacy {
                Effect::Reply(b) => E::Reply(b),
                Effect::Title(s) => E::Title(s),
                Effect::Bell => E::Bell,
                Effect::Notification(t, b) => E::Notification(t, b),
                Effect::Clipboard(text) => {
                    let Some(visibility_epoch) = self.life.visibility else {
                        continue;
                    };
                    E::Clipboard {
                        text,
                        visibility_epoch,
                        session_id: self.frames.session.clone().ok_or(Error::Stale)?,
                    }
                }
                Effect::Directory(_) | Effect::Reset => return Err(Error::Native),
            });
        }
        if formal {
            self.sequence = sequence
        }
        Ok(Change {
            version: self.version,
            events,
            stream,
            anchor,
        })
    }
}
