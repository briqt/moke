// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Rules for remote file entries.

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

/// Whether `real`, which a server gave as the path of the directory `shown`,
/// can take its place in the paths of what is in there.
///
/// Not below the process file system: a link there leads to a directory that
/// its text does not name, perhaps in another root, and it is resolved by its
/// text. Nor where a name added to `real` could be too long for a server,
/// some of which take no path over 1 KiB, while the way through a link is not.
pub fn stands_for_directory(shown: &str, real: &str) -> bool {
    const LONGEST: usize = 1023 - "/".len() - 255;
    let shown = normalize_remote_path(shown);
    real.starts_with('/')
        && !real.contains('\0')
        && normalize_remote_path(real) == real
        && shown != "/proc"
        && !shown.starts_with("/proc/")
        && (real == shown || real.len() <= LONGEST)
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
    fn a_real_path_stands_for_a_directory_only_where_it_can_be_used() {
        let long = |length: usize| format!("/{}", "d".repeat(length - 1));
        for (shown, real, stands) in [
            ("/srv/current", "/srv/releases/a", true),
            ("/srv/current/", "/srv/current", true),
            ("/", "/", true),
            (".", "/home/u", true),
            ("/procedures", "/procedures", true),
            ("/srv/current", "", false),
            ("/srv/current", "releases/a", false),
            ("/srv/current", "C:/releases/a", false),
            ("/srv/current", "//server/share", false),
            ("/srv/current", "/srv/releases/../a", false),
            ("/srv/current", "/srv/\0", false),
            ("/proc", "/proc", false),
            ("/proc/7/root/etc", "/etc", false),
            ("/x/../proc/7/cwd", "/home/u", false),
            ("/srv/current", &long(767), true),
            ("/srv/current", &long(768), false),
            (&long(2000), &long(2000), true),
        ] {
            assert_eq!(stands_for_directory(shown, real), stands, "{shown} {real}");
        }
    }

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
