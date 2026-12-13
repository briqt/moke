// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{PathTarget, TextEdge, TextEntity};
use std::ops::Range;

/// An apostrophe between two letters or digits, as in `joe's_notes.txt`: part of a word, not a quote.
fn inner_apostrophe(text: &str, i: usize) -> bool {
    text[i..].starts_with('\'')
        && text[..i].ends_with(char::is_alphanumeric)
        && text[i + 1..].starts_with(char::is_alphanumeric)
}

/// Keep quoted or escaped spaces inside their original token, including in unsupported syntax.
fn token_at(text: &str, tap: usize) -> Option<Range<usize>> {
    let mut start = 0;
    let mut quote = None;
    let mut escaped = false;
    for (i, c) in text.char_indices() {
        if escaped {
            escaped = false;
        } else if c == '\\' {
            escaped = true;
        } else if let Some(q) = quote {
            if c == q {
                quote = None;
            }
        } else if matches!(c, '"' | '\'' | '`') && !inner_apostrophe(text, i) {
            quote = Some(c);
        } else if c.is_whitespace() {
            if tap < i {
                return Some(start..i);
            }
            if tap < i + c.len_utf8() {
                return None;
            }
            start = i + c.len_utf8();
        }
    }
    (quote.is_none() && !escaped).then_some(start..text.len())
}

fn position(s: &str) -> Option<u32> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<u32>().ok().filter(|n| *n > 0)
}

fn split_location(s: &str) -> Option<(&str, Option<u32>, Option<u32>)> {
    let mut fields = s.split(':');
    let path = fields.next()?;
    let line = match fields.next() {
        Some(n) => Some(position(n)?),
        None => None,
    };
    let column = match fields.next() {
        Some(n) => Some(position(n)?),
        None => None,
    };
    fields.next().is_none().then_some((path, line, column))
}

fn classify(path: &str, located: bool) -> Option<TextEntity> {
    if path.contains("//") {
        return None;
    }
    let name = path.strip_suffix('/').unwrap_or(path);
    if name.is_empty() || matches!(name, "." | ".." | "~") {
        return None;
    }
    if name.starts_with('/') {
        return Some(TextEntity::AbsolutePath);
    }
    if ["~/", "./", "../"]
        .iter()
        .any(|prefix| name.starts_with(prefix))
    {
        return Some(TextEntity::RelativePath);
    }
    if !name.contains('/') {
        let (stem, extension) = name.rsplit_once('.')?;
        return (located && !stem.is_empty() && extension.starts_with(char::is_alphabetic))
            .then_some(TextEntity::RelativePath);
    }
    if name.split('/').all(|part| {
        part.strip_prefix(['v', 'V'])
            .unwrap_or(part)
            .chars()
            .all(|c| c.is_numeric() || matches!(c, '.' | '-'))
    }) {
        return None;
    }
    if let Some((first, second)) = name.split_once('/')
        && !second.contains('/')
        && (!name.contains(char::is_alphabetic)
            || (first.chars().count() == 1 && second.chars().count() == 1))
    {
        return None;
    }
    Some(TextEntity::RelativePath)
}

/// Joins a relative path spelling to an absolute working directory without touching the file
/// system: `./` is dropped, `..` is kept for the server to resolve, and `~/` is never expanded.
pub fn resolve_relative(directory: &str, spelling: &str) -> Option<String> {
    if !directory.starts_with('/')
        || directory.starts_with("//")
        || directory.chars().any(char::is_control)
        || spelling.is_empty()
        || spelling.starts_with(['/', '~'])
    {
        return None;
    }
    let mut relative = spelling;
    while let Some(rest) = relative.strip_prefix("./") {
        relative = rest.trim_start_matches('/');
    }
    if relative.is_empty() {
        return None;
    }
    let base = directory.trim_end_matches('/');
    Some(format!("{base}/{relative}"))
}

pub(crate) fn at(
    text: &str,
    tap: &Range<usize>,
    left: TextEdge,
    right: TextEdge,
    is_attached_mark: impl Fn(usize) -> bool,
) -> Option<(Range<usize>, TextEntity, PathTarget)> {
    if tap.is_empty() {
        return None;
    }
    let token = token_at(text, tap.start)?;
    if (token.start == 0 && !matches!(left, TextEdge::Start | TextEdge::Separated))
        || (token.end == text.len() && right != TextEdge::Separated)
    {
        return None;
    }
    let raw = &text[token.clone()];
    if raw.contains("://") {
        return None;
    }
    let mut body = raw;
    let mut start = token.start;
    for (open, close) in [('(', ')'), ('[', ']')] {
        if let Some(inner) = body.strip_prefix(open) {
            body = inner.strip_suffix(close)?;
            start += 1;
            break;
        }
    }
    let quote = body.chars().next().filter(|c| matches!(c, '"' | '\''));
    let (path, line, column) = if let Some(quote) = quote {
        // A closing quote can be followed by a sentence delimiter (e.g. a traceback).
        body = body.strip_suffix([',', ';', '.']).unwrap_or(body);
        body = body.strip_prefix(quote)?.strip_suffix(quote)?;
        start += 1;
        (body, None, None)
    } else {
        if body.ends_with(':') && text[token.end..].starts_with(char::is_whitespace) {
            body = body.strip_suffix(':')?;
            if !body.contains(':') {
                return None;
            }
        }
        if body.ends_with('.') {
            return None;
        }
        split_location(body)?
    };
    let range = start..start + body.len();
    if tap.start < range.start || tap.end > range.end {
        return None;
    }
    for (i, c) in path.char_indices() {
        if c.is_control()
            || matches!(c, '\u{00ad}' | '\u{061c}' | '\u{180e}' | '\u{200b}'..='\u{200f}'
            | '\u{2028}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{feff}' | '\u{fff9}'..='\u{fffb}'
            | '\u{13430}'..='\u{1343f}' | '\u{1bca0}'..='\u{1bca3}' | '\u{1d173}'..='\u{1d17a}' | '\u{e0000}'..='\u{e007f}')
        {
            return None;
        }
        if let Some(q) = quote {
            if c == q || matches!(c, '\\' | '$' | '`' | '*' | '?' | '[' | ']') {
                return None;
            }
        } else if !(c.is_alphanumeric()
            || matches!(c, '.' | '_' | '+' | '-' | '/')
            || inner_apostrophe(path, i)
            || (c == '~' && i == 0 && path.starts_with("~/"))
            || (!c.is_ascii() && !c.is_whitespace() && is_attached_mark(start + i)))
        {
            return None;
        }
    }
    let entity = classify(path, line.is_some())?;
    Some((
        range,
        entity,
        PathTarget {
            spelling: path.into(),
            line,
            column,
            resolved: (entity == TextEntity::AbsolutePath).then(|| path.into()),
        },
    ))
}
