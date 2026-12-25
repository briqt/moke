// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What programs say of their own state with OSC 7501. All of it is the text
//! of a stranger.
use base64ct::{Base64, Base64Unpadded, Encoding};

/// The whole sequence, with its introducer and the shortest terminator.
const SEQUENCE: usize = 4096 - 3;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProgramState {
    Idle,
    Working,
    /// It cannot go on without the user.
    Blocked,
    /// Finished, and nobody has seen it yet.
    Done,
    Failed,
}

/// What a blocked program waits for.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProgramNeed {
    Permission,
    Answer,
    Login,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProgramRecord {
    pub state: ProgramState,
    pub need: Option<ProgramNeed>,
    pub percent: Option<u8>,
    /// A stable name of the program. Only a label.
    pub app: String,
    pub title: String,
    pub message: String,
}

/// What a terminal hears of the programs in it, in order.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ProgramSignal {
    /// Replaces the record with this path. The root has an empty one.
    Report(String, ProgramRecord),
    /// Removes a record and all below it.
    Clear(String),
    /// A percentage without a state, from OSC 9;4.
    Percent(Option<u8>),
    /// A line editor reads a line, as a shell does between programs.
    Prompt,
    /// The terminal goes into a mode that no shell reads a line in, or is out
    /// of all of them again.
    Holds(bool),
    /// The terminal starts anew.
    Reset,
}

fn name(text: &str) -> bool {
    let known = |c: u8| c.is_ascii_alphanumeric() || b"_.+-".contains(&c);
    (1..=32).contains(&text.len()) && text.bytes().all(known)
}

fn path(text: &str) -> bool {
    text.len() <= 128 && text.split('/').count() <= 8 && text.split('/').all(name)
}

/// Text in base64, padded or not. None if a report with it is void.
fn text(value: &str, limit: usize) -> Option<String> {
    if value.len() > limit.div_ceil(3) * 4 {
        return None;
    }
    let bytes = if value.ends_with('=') {
        Base64::decode_vec(value)
    } else {
        Base64Unpadded::decode_vec(value)
    };
    let text = String::from_utf8(bytes.ok()?).ok()?;
    (text.len() <= limit && !text.chars().any(char::is_control)).then_some(text)
}

/// Reads what follows `7501;`. None if it is void as a whole.
pub(crate) fn report(body: &str) -> Option<ProgramSignal> {
    if body.len() + "7501;".len() > SEQUENCE {
        return None;
    }
    let mut id = "";
    let (mut state, mut need, mut percent) = (None, None, None);
    let (mut app, mut title, mut message) = ("", String::new(), String::new());
    for pair in body.split(':') {
        let Some((key, value)) = pair.split_once('=') else {
            continue;
        };
        let (key, value) = (key.trim(), value.trim());
        if key.len() > 16 {
            return None;
        }
        // One that is wrong must not stand for the root.
        if key == "id" && !path(value) {
            return None;
        }
        let known = |c: u8| c.is_ascii_alphanumeric() || b"_.,+/=-".contains(&c);
        if !value.bytes().all(known) {
            continue;
        }
        match key {
            "state" => state = Some(value),
            "id" => id = value,
            "kind" => {
                need = match value {
                    "permission" => Some(ProgramNeed::Permission),
                    "question" => Some(ProgramNeed::Answer),
                    "auth" => Some(ProgramNeed::Login),
                    _ => None,
                }
            }
            "progress" => percent = self::percent(value),
            "app" => app = if name(value) { value } else { "" },
            "title" => title = text(value, 192)?,
            "msg" => message = text(value, 2048)?,
            _ => {}
        }
    }
    let state = match state? {
        "idle" => ProgramState::Idle,
        "working" => ProgramState::Working,
        "blocked" => ProgramState::Blocked,
        "done" => ProgramState::Done,
        "error" => ProgramState::Failed,
        "clear" => return Some(ProgramSignal::Clear(id.into())),
        _ => return None,
    };
    let runs = matches!(state, ProgramState::Working | ProgramState::Blocked);
    Some(ProgramSignal::Report(
        id.into(),
        ProgramRecord {
            state,
            need: need.filter(|_| state == ProgramState::Blocked),
            percent: percent.filter(|_| runs),
            app: app.into(),
            title,
            message,
        },
    ))
}

/// Reads what follows `9;4;`. Programs disagree on what all but a plain
/// percentage means, so that is all it is taken for.
pub(crate) fn progress(body: &str) -> ProgramSignal {
    let (state, value) = body.split_once(';').unwrap_or((body, ""));
    let value = value.split(';').next().unwrap_or_default();
    ProgramSignal::Percent(percent(value).filter(|_| state == "1"))
}

fn percent(value: &str) -> Option<u8> {
    let digits = !value.is_empty() && value.bytes().all(|c| c.is_ascii_digit());
    value.parse().ok().filter(|n| digits && *n <= 100)
}

#[cfg(test)]
mod tests {
    use super::{ProgramNeed::*, ProgramSignal::*, ProgramState::*, *};

    fn record(state: ProgramState) -> ProgramRecord {
        ProgramRecord {
            state,
            need: None,
            percent: None,
            app: String::new(),
            title: String::new(),
            message: String::new(),
        }
    }

    #[test]
    fn a_report_is_taken_whole_or_not_at_all() {
        let root = |record| Some(Report(String::new(), record));
        let long = |n| Base64Unpadded::encode_string(&vec![b'x'; n]);
        let blocked = ProgramRecord {
            need: Some(Permission),
            app: "tool-a".into(),
            title: "Tool".into(),
            message: "approve: touch a.txt".into(),
            ..record(Blocked)
        };
        let percent = |percent, state| ProgramRecord { percent, ..record(state) };
        for (body, expected) in [
            ("state=working:app=tool-a", root(ProgramRecord { app: "tool-a".into(), ..record(Working) })),
            ("state=blocked:kind=permission:app=tool-a:title=VG9vbA==:msg=YXBwcm92ZTogdG91Y2ggYS50eHQ=", root(blocked.clone())),
            // Any order, no padding, and what is unknown or malformed left out.
            ("msg=YXBwcm92ZTogdG91Y2ggYS50eHQ:new=1:::x:title=VG9vbA:state= blocked :app=tool-a:kind=permission", root(blocked)),
            ("state=blocked:kind=later:app=two words", root(record(Blocked))),
            ("state=idle:state=error:kind=auth:progress=4", root(record(Failed))),
            ("state=working:progress=100", root(percent(Some(100), Working))),
            ("state=blocked:kind=auth:progress=101", root(ProgramRecord { need: Some(Login), ..record(Blocked) })),
            ("state=working:progress=+5", root(record(Working))),
            ("state=done:id=build/test-1", Some(Report("build/test-1".into(), record(Done)))),
            ("state=clear", Some(Clear(String::new()))),
            ("state=clear:id=build", Some(Clear("build".into()))),
            // Void as a whole.
            ("", None),
            ("?", None),
            ("app=tool-a", None),
            ("state=asleep", None),
            ("state=clear:id=", None),
            ("state=clear:id=job#2", None),
            ("state=clear:id=build:id=job#2", None),
            ("state=done:id=a//b", None),
            ("state=done:id=1/2/3/4/5/6/7/8/9", None),
            ("state=done:msg=YXB*", root(record(Done))),
            ("state=done:msg=YXBwc", None),
            ("state=done:msg=/w==", None),
            ("state=done:msg=YQpi", None),
            ("state=done:title=wp0=", None),
            ("state=done:averyveryverylongkey=1", None),
        ] {
            assert_eq!(report(body), expected, "{body}");
        }
        let text = |n| report(&format!("state=done:msg={}", long(n)));
        assert_eq!(text(2048), root(ProgramRecord { message: "x".repeat(2048), ..record(Done) }));
        assert_eq!(text(2049), None);
        assert_eq!(report(&format!("state=done:title={}", long(193))), None);
        assert!(report(&format!("state=done:{}", "a=1:".repeat(1019))).is_some());
        assert_eq!(report(&format!("state=done:{}", "a=1:".repeat(1020))), None);
    }

    #[test]
    fn only_a_plain_percentage_is_progress() {
        for (body, expected) in [
            ("1;40", Some(40)),
            ("1;40;x", Some(40)),
            ("0;0", None),
            ("1;-1", None),
            ("3;", None),
            ("4;100", None),
            ("2;50", None),
            ("1", None),
        ] {
            assert_eq!(progress(body), Percent(expected), "{body}");
        }
    }
}
