// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Names and locations for files pasted or shared into a terminal session.
//!
//! Every name produced here uses only Unicode letters and digits plus `._-`, so the remote path can be
//! inserted into any shell or program without quoting.

const MAX_NAME_CHARS: usize = 80;
const MAX_NAME_BYTES: usize = 200;
const MAX_COMPONENT_BYTES: usize = 255;
const MAX_EXTENSION_CHARS: usize = 10;
/// The private per-user directory under the remote temporary directory.
const DIRECTORY_PREFIX: &str = "moke-terminal-";

fn safe_char(c: char) -> bool {
    c.is_alphanumeric() && !c.is_control() || matches!(c, '.' | '_' | '-')
}

/// Replace everything outside the safe set with `-`, collapse runs and trim separators at both ends.
fn sanitize(raw: &str) -> String {
    let mut out = String::new();
    for c in raw.chars() {
        let c = if safe_char(c) { c } else { '-' };
        if c == '-' && out.ends_with('-') {
            continue;
        }
        out.push(c);
    }
    out.trim_matches(|c| c == '-' || c == '.').to_string()
}

fn extension_for_mime(mime: &str) -> Option<&'static str> {
    let mime = mime.split(';').next()?.trim().to_ascii_lowercase();
    Some(match mime.as_str() {
        "image/png" => "png",
        "image/jpeg" | "image/jpg" => "jpg",
        "image/webp" => "webp",
        "image/gif" => "gif",
        "image/heic" => "heic",
        "image/heif" => "heif",
        "image/bmp" => "bmp",
        "image/svg+xml" => "svg",
        "application/pdf" => "pdf",
        "application/zip" => "zip",
        "application/json" => "json",
        "text/plain" => "txt",
        "text/markdown" => "md",
        "text/csv" => "csv",
        "text/html" => "html",
        "video/mp4" => "mp4",
        "audio/mpeg" => "mp3",
        _ => return None,
    })
}

/// The remote directory for one account, or `None` when the user name has nothing usable.
pub fn attachment_directory(username: &str) -> Option<String> {
    let user = sanitize(username.trim());
    let room = MAX_COMPONENT_BYTES - DIRECTORY_PREFIX.len();
    let user = truncate(&user, MAX_NAME_CHARS, room);
    (!user.is_empty()).then(|| format!("/tmp/{DIRECTORY_PREFIX}{user}"))
}

fn truncate(text: &str, chars: usize, bytes: usize) -> &str {
    let bounded = &text[..text.floor_char_boundary(bytes)];
    match bounded.char_indices().nth(chars) {
        Some((end, _)) => &bounded[..end],
        None => bounded,
    }
}

/// A safe file name for an attachment; `fallback_stem` is used when the display name has nothing usable.
pub fn attachment_name(
    display_name: Option<&str>,
    mime: Option<&str>,
    fallback_stem: &str,
) -> String {
    let raw = display_name.unwrap_or("").trim();
    // An extension is kept only when it looks like one; otherwise the whole name is the stem.
    let split = raw.rsplit_once('.').and_then(|(stem, ext)| {
        let ext = sanitize(ext);
        (!stem.trim().is_empty()
            && !ext.is_empty()
            && ext.chars().count() <= MAX_EXTENSION_CHARS
            && !ext.contains('.'))
        .then_some((stem, ext))
    });
    let (stem, extension) = match split {
        Some((stem, ext)) => (stem, Some(ext)),
        None => (raw, mime.and_then(extension_for_mime).map(str::to_string)),
    };
    let mut stem = sanitize(stem);
    if stem.is_empty() {
        stem = sanitize(fallback_stem);
    }
    if stem.is_empty() {
        stem = "file".into();
    }
    let chars = MAX_NAME_CHARS - extension.as_ref().map_or(0, |ext| ext.chars().count() + 1);
    let bytes = MAX_NAME_BYTES - extension.as_ref().map_or(0, |ext| ext.len() + 1);
    let stem = truncate(&stem, chars, bytes);
    let stem = stem.trim_end_matches(['-', '.']);
    match extension {
        Some(ext) => format!("{stem}.{ext}"),
        None => stem.to_string(),
    }
}

/// The name to try after `attempt` earlier names were already taken: `a.png`, `a-1.png`, `a-2.png`, ...
pub fn attachment_candidate(name: &str, attempt: u32) -> String {
    let name = &name[..name.floor_char_boundary(MAX_NAME_BYTES)];
    if attempt == 0 {
        return name.to_string();
    }
    match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => format!("{stem}-{attempt}.{ext}"),
        _ => format!("{name}-{attempt}"),
    }
}

/// Paths to insert into the terminal, in order, each followed by one space so the next paste or argument
/// never runs into it. Any path outside the safe set (which this module never produces) is single-quoted
/// for POSIX shells as a last resort.
pub fn attachment_insertion(paths: &[String]) -> String {
    paths
        .iter()
        .map(|p| {
            if !p.is_empty() && p.chars().all(|c| safe_char(c) || c == '/') {
                p.clone()
            } else {
                format!("'{}'", p.replace('\'', r"'\''"))
            }
        })
        .map(|p| p + " ")
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_readable_names_and_extensions() {
        assert_eq!(
            attachment_name(
                Some("Screenshot 2026-12-12 at 10.13.png"),
                Some("image/png"),
                "x"
            ),
            "Screenshot-2026-12-12-at-10.13.png"
        );
        assert_eq!(
            attachment_name(Some("报告 最终版.pdf"), None, "x"),
            "报告-最终版.pdf"
        );
        assert_eq!(
            attachment_name(Some("notes.tar.gz"), None, "x"),
            "notes.tar.gz"
        );
    }

    #[test]
    fn removes_everything_a_shell_could_interpret() {
        for raw in [
            "$(rm -rf ~).png",
            "a;b|c&d.txt",
            "`x`.sh",
            "a\nb.txt",
            "../../etc/passwd",
            "-rf",
            ".hidden",
            "it's \"q\".md",
        ] {
            let name = attachment_name(Some(raw), None, "file");
            assert!(name.chars().all(safe_char), "{raw} -> {name}");
            assert!(!name.starts_with(['-', '.']), "{raw} -> {name}");
            assert!(!name.contains('/'), "{raw} -> {name}");
        }
    }

    #[test]
    fn falls_back_to_mime_and_stem() {
        assert_eq!(
            attachment_name(None, Some("image/jpeg"), "image-20261212-101300"),
            "image-20261212-101300.jpg"
        );
        assert_eq!(
            attachment_name(Some("   "), Some("application/x-unknown"), "file-1"),
            "file-1"
        );
        assert_eq!(
            attachment_name(Some("$$$"), Some("image/png"), ""),
            "file.png"
        );
        assert_eq!(
            attachment_name(
                Some("clip.weird-extension-too-long"),
                Some("image/png"),
                "x"
            ),
            "clip.weird-extension-too-long.png"
        );
    }

    #[test]
    fn bounds_the_length() {
        let name = attachment_name(Some(&format!("{}.png", "a".repeat(300))), None, "x");
        assert_eq!(name.chars().count(), MAX_NAME_CHARS);
        assert!(name.ends_with(".png"));
        let name = attachment_name(Some(&format!("{}.png", "长".repeat(300))), None, "x");
        assert_eq!(name, format!("{}.png", "长".repeat(65)));
    }

    #[test]
    fn bounds_utf8_names_including_extension_and_collision_suffix() {
        let letters = "𐐀".repeat(100);
        let name = attachment_name(Some(&letters), Some("image/png"), "file");
        assert_eq!(name, format!("{}.png", "𐐀".repeat(49)));
        assert_eq!(name.len(), MAX_NAME_BYTES);
        for attempt in [99, u32::MAX] {
            let candidate = attachment_candidate(&name, attempt);
            assert_eq!(candidate, format!("{}-{attempt}.png", "𐐀".repeat(49)));
            assert!(candidate.len() <= MAX_COMPONENT_BYTES);
        }
        let name = attachment_name(Some(&format!("{letters}.𐐀")), None, "file");
        assert_eq!(name, format!("{}.𐐀", "𐐀".repeat(48)));
        assert!(attachment_candidate(&letters, u32::MAX).len() <= MAX_COMPONENT_BYTES);
        let directory = attachment_directory(&letters).unwrap();
        assert!(directory.rsplit('/').next().unwrap().len() <= MAX_COMPONENT_BYTES);
    }

    #[test]
    fn numbers_later_candidates() {
        assert_eq!(attachment_candidate("a.png", 0), "a.png");
        assert_eq!(attachment_candidate("a.png", 2), "a-2.png");
        assert_eq!(attachment_candidate("notes", 1), "notes-1");
    }

    #[test]
    fn builds_the_directory_from_the_account() {
        assert_eq!(
            attachment_directory("dev").as_deref(),
            Some("/tmp/moke-terminal-dev")
        );
        assert_eq!(
            attachment_directory("DOMAIN\\user").as_deref(),
            Some("/tmp/moke-terminal-DOMAIN-user")
        );
        assert_eq!(
            attachment_directory("../x").as_deref(),
            Some("/tmp/moke-terminal-x")
        );
        assert_eq!(attachment_directory("  "), None);
    }

    #[test]
    fn joins_paths_without_quotes_when_safe() {
        let paths = vec![
            "/tmp/moke-terminal-dev/a.png".to_string(),
            "/tmp/moke-terminal-dev/报告.pdf".to_string(),
        ];
        assert_eq!(
            attachment_insertion(&paths),
            "/tmp/moke-terminal-dev/a.png /tmp/moke-terminal-dev/报告.pdf "
        );
        assert_eq!(
            attachment_insertion(&["/tmp/it's here".to_string()]),
            r"'/tmp/it'\''s here' "
        );
    }
}
