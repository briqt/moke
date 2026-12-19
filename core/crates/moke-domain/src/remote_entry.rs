// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Rules for remote file entries and the recovery of a failed file connection.

/// Whether another dial may fix a network failure with this stable code.
/// Codes that need the user to sign in, review the network or edit the host
/// are not retried, nor is a cancelled dial.
pub fn dial_retryable(code: &str) -> bool {
    !matches!(
        code,
        "NEEDS_LOGIN"
            | "LOGIN_EXPIRED"
            | "NEEDS_MACHINE_AUTH"
            | "PROXY_AUTH"
            | "PROXY_TLS"
            | "PROXY_NO_UDP"
            | "PROXY_REFUSED"
            | "INVALID_ARGUMENT"
            | "CONTROL_CHANGED"
            | "NOT_IN_TAILNET"
            | "NAME_NOT_FOUND"
            | "CANCELLED"
    )
}

/// A name a listing may show and a path may address: never empty, `.`,
/// `..`, and without a separator or NUL. The same rule admits upload names.
pub fn safe_entry_name(name: &str) -> bool {
    !name.is_empty() && name != "." && name != ".." && !name.contains(['/', '\0'])
}

/// The name a user typed, without surrounding white space.
pub fn trim_entry_name(raw: &str) -> &str {
    raw.trim_matches(crate::whitespace)
}

/// A typed name for a new or renamed entry: once trimmed, a safe name
/// without a line break.
pub fn valid_entry_name(raw: &str) -> bool {
    let name = trim_entry_name(raw);
    safe_entry_name(name) && !name.contains(['\r', '\n'])
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RenameCheck {
    Unchanged,
    Invalid,
    Valid { name: String },
}

pub fn check_rename(current: &str, raw: &str) -> RenameCheck {
    if !valid_entry_name(raw) {
        return RenameCheck::Invalid;
    }
    let name = trim_entry_name(raw);
    if name == current {
        RenameCheck::Unchanged
    } else {
        RenameCheck::Valid { name: name.into() }
    }
}

/// Collapses separators and resolves `.` and `..`. A relative path stays
/// relative and keeps a leading `..`; the root has no parent.
pub fn normalize_remote_path(path: &str) -> String {
    if path.is_empty() {
        return String::new();
    }
    let absolute = path.starts_with('/');
    let mut out: Vec<&str> = Vec::new();
    for segment in path.split('/') {
        match segment {
            "" | "." => {}
            ".." => {
                if out.last().is_some_and(|last| *last != "..") {
                    out.pop();
                } else if !absolute {
                    out.push("..");
                }
            }
            segment => out.push(segment),
        }
    }
    let joined = out.join("/");
    if absolute { format!("/{joined}") } else { joined }
}

/// `name` below `base`; an absolute `name` stands on its own.
pub fn join_remote_path(base: &str, name: &str) -> String {
    if name.starts_with('/') {
        return normalize_remote_path(name);
    }
    if base.ends_with('/') {
        normalize_remote_path(&format!("{base}{name}"))
    } else {
        normalize_remote_path(&format!("{base}/{name}"))
    }
}

pub fn remote_parent(path: &str) -> String {
    let normalized = normalize_remote_path(path);
    if normalized == "/" || normalized.is_empty() {
        return "/".into();
    }
    match normalized.rfind('/') {
        Some(index) if index > 0 => normalized[..index].into(),
        _ => "/".into(),
    }
}

pub fn remote_name(path: &str) -> String {
    let normalized = normalize_remote_path(path);
    if normalized == "/" || normalized.is_empty() {
        return "/".into();
    }
    match normalized.rfind('/') {
        Some(index) => normalized[index + 1..].into(),
        None => normalized,
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EntryKind {
    Regular,
    Directory,
    Symlink,
    Other,
}

/// The kind a mode states. A missing mode is never a directory.
pub fn entry_kind(mode: Option<u32>) -> EntryKind {
    match mode.map(|m| m & 0xf000) {
        Some(0x8000) => EntryKind::Regular,
        Some(0x4000) => EntryKind::Directory,
        Some(0xa000) => EntryKind::Symlink,
        _ => EntryKind::Other,
    }
}

/// `drwxr-xr-x` style text, or empty without a mode.
pub fn permissions_text(mode: Option<u32>, link: bool) -> String {
    let Some(mode) = mode else {
        return String::new();
    };
    let kind = match entry_kind(Some(mode)) {
        _ if link => 'l',
        EntryKind::Symlink => 'l',
        EntryKind::Directory => 'd',
        _ => '-',
    };
    let mut text = String::with_capacity(10);
    text.push(kind);
    for (i, bit) in "rwxrwxrwx".chars().enumerate() {
        text.push(if mode & (1 << (8 - i)) != 0 { bit } else { '-' });
    }
    text
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn entry_names_and_paths_follow_posix_rules() {
        for (raw, valid) in [
            ("a", true),
            (" a.txt\u{a0}", true),
            ("", false),
            ("  ", false),
            (".", false),
            ("..", false),
            ("a/b", false),
            ("a\0b", false),
            ("a\nb", false),
            ("a\rb", false),
        ] {
            assert_eq!(valid_entry_name(raw), valid, "{raw:?}");
        }
        assert!(safe_entry_name("a\nb"));
        assert_eq!(check_rename("a", " a "), RenameCheck::Unchanged);
        assert_eq!(check_rename("a", "b "), RenameCheck::Valid { name: "b".into() });
        assert_eq!(check_rename("a", "x/y"), RenameCheck::Invalid);
        assert_eq!(normalize_remote_path("/a//b/./c/../"), "/a/b");
        assert_eq!(normalize_remote_path("/../a"), "/a");
        assert_eq!(normalize_remote_path("../a/.."), "..");
        assert_eq!(join_remote_path("/a/", "b"), "/a/b");
        assert_eq!(join_remote_path("/a", "/c"), "/c");
        assert_eq!(remote_parent("/a"), "/");
        assert_eq!(remote_parent("/a/b/"), "/a");
        assert_eq!(remote_parent("/"), "/");
        assert_eq!(remote_name("/a/b"), "b");
        assert_eq!(remote_name("/"), "/");
        assert_eq!(permissions_text(Some(0o040755), false), "drwxr-xr-x");
        assert_eq!(permissions_text(Some(0o100640), true), "lrw-r-----");
        assert_eq!(permissions_text(Some(0o120777), false), "lrwxrwxrwx");
        assert_eq!(permissions_text(None, false), "");
        assert_eq!(entry_kind(None), EntryKind::Other);
    }
}
