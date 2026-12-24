// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Backup filename convention: `moke-terminal_<yyyyMMdd-HHmmss>[-n]_<device>_<platform>_<version>.mokesync`.

pub const EXTENSION: &str = ".mokesync";
pub const PLATFORM_ANDROID: &str = "android";
pub const PREFIX: &str = "moke-terminal";
/// What names began with up to 0.3.0-rc.1.
const EARLIER_PREFIX: &str = "moke";
const MAX_SEGMENT_CHARS: usize = 32;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedBackupName {
    pub year: i32,
    pub month: u8,
    pub day: u8,
    pub hour: u8,
    pub minute: u8,
    pub second: u8,
    pub device: String,
    pub platform: String,
    pub version: String,
}

fn is_kotlin_whitespace_or_control(c: char) -> bool {
    c.is_whitespace() || c.is_control() || matches!(c, '\u{001C}'..='\u{001F}' | '\u{000B}')
}

/// Sanitize a filename segment by replacing path/separator/whitespace/control characters with `'-'`,
/// trimming leading/trailing `'-'` and `'.'`, capping at 32 Unicode scalar values, and defaulting to `"unknown"`.
pub fn sanitize_segment(raw: &str) -> String {
    let trimmed = raw.trim_matches(is_kotlin_whitespace_or_control);
    let mapped: String = trimmed
        .chars()
        .map(|c| match c {
            '_' | '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' | '%' => '-',
            c if is_kotlin_whitespace_or_control(c) => '-',
            other => other,
        })
        .collect();
    let stripped = mapped.trim_matches(['-', '.']);
    let bounded: String = stripped.chars().take(MAX_SEGMENT_CHARS).collect();
    if bounded.is_empty() {
        "unknown".to_owned()
    } else {
        bounded
    }
}

#[allow(clippy::too_many_arguments)]
pub fn build_backup_name(
    year: i32,
    month: u8,
    day: u8,
    hour: u8,
    minute: u8,
    second: u8,
    device: &str,
    version: &str,
    platform: &str,
    suffix: i32,
) -> String {
    let base_stamp = format!("{year:04}{month:02}{day:02}-{hour:02}{minute:02}{second:02}");
    let stamp = if suffix > 1 {
        format!("{base_stamp}-{suffix}")
    } else {
        base_stamp
    };
    format!(
        "{PREFIX}_{stamp}_{}_{}_{}{EXTENSION}",
        sanitize_segment(device),
        sanitize_segment(platform),
        sanitize_segment(version),
    )
}

pub fn is_backup_name(name: &str) -> bool {
    name.len() > EXTENSION.len() && name.ends_with(EXTENSION)
}

fn is_leap_year(year: i32) -> bool {
    (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
}

fn days_in_month(year: i32, month: u8) -> Option<u8> {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => Some(31),
        4 | 6 | 9 | 11 => Some(30),
        2 => Some(if is_leap_year(year) { 29 } else { 28 }),
        _ => None,
    }
}

fn parse_stamp(stamp: &str) -> Option<(i32, u8, u8, u8, u8, u8)> {
    // Matches `(\d{8}-\d{6})(?:-(\d{1,3}))?`
    if stamp.len() < 15 || !stamp.is_ascii() {
        return None;
    }
    let (main, rest) = stamp.split_at(15);
    if !rest.is_empty() {
        let suffix = rest.strip_prefix('-')?;
        if !(1..=3).contains(&suffix.len()) || !suffix.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
    }
    let (date_part, time_part) = main.split_once('-')?;
    if date_part.len() != 8
        || time_part.len() != 6
        || !date_part.bytes().all(|b| b.is_ascii_digit())
        || !time_part.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }

    let year: i32 = date_part[0..4].parse().ok()?;
    let month: u8 = date_part[4..6].parse().ok()?;
    let day: u8 = date_part[6..8].parse().ok()?;
    let max_day = days_in_month(year, month)?;
    if day < 1 || day > max_day {
        return None;
    }

    let hour: u8 = time_part[0..2].parse().ok()?;
    let minute: u8 = time_part[2..4].parse().ok()?;
    let second: u8 = time_part[4..6].parse().ok()?;
    if hour > 23 || minute > 59 || second > 59 {
        return None;
    }

    Some((year, month, day, hour, minute, second))
}

pub fn parse_backup_name(name: &str) -> Option<ParsedBackupName> {
    if !is_backup_name(name) {
        return None;
    }
    let stem = name.strip_suffix(EXTENSION)?;
    let parts: Vec<&str> = stem.split('_').collect();
    if parts.len() != 5 || ![PREFIX, EARLIER_PREFIX].contains(&parts[0]) {
        return None;
    }
    let (year, month, day, hour, minute, second) = parse_stamp(parts[1])?;
    if parts[2].is_empty() || parts[3].is_empty() || parts[4].is_empty() {
        return None;
    }
    Some(ParsedBackupName {
        year,
        month,
        day,
        hour,
        minute,
        second,
        device: parts[2].to_owned(),
        platform: parts[3].to_owned(),
        version: parts[4].to_owned(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_and_parses_backup_names() {
        let name = build_backup_name(2026, 11, 15, 14, 30, 5, "我的手机", "0.2.2", PLATFORM_ANDROID, 1);
        assert_eq!(name, "moke-terminal_20261115-143005_我的手机_android_0.2.2.mokesync");

        let with_suffix =
            build_backup_name(2026, 11, 15, 14, 30, 5, "Pixel 9", "0.2.2-rc.1", PLATFORM_ANDROID, 2);
        assert_eq!(
            with_suffix,
            "moke-terminal_20261115-143005-2_Pixel-9_android_0.2.2-rc.1.mokesync"
        );
        let parsed = parse_backup_name(&with_suffix).expect("parse suffixed name");
        assert_eq!(
            parsed,
            ParsedBackupName {
                year: 2026,
                month: 11,
                day: 15,
                hour: 14,
                minute: 30,
                second: 5,
                device: "Pixel-9".into(),
                platform: "android".into(),
                version: "0.2.2-rc.1".into(),
            }
        );
    }

    #[test]
    fn sanitizes_segments_and_rejects_malformed_dates() {
        assert_eq!(sanitize_segment("a_b/c\\d"), "a-b-c-d");
        assert_eq!(sanitize_segment("  __ "), "unknown");
        assert_eq!(sanitize_segment(&"x".repeat(80)).len(), 32);
        assert_eq!(sanitize_segment(&"好".repeat(40)).chars().count(), 32);

        assert!(parse_backup_name("notes.txt").is_none());
        assert!(parse_backup_name("my-backup.mokesync").is_none());
        assert!(parse_backup_name("moke-terminal_20260229-120000_x_android_1.mokesync").is_none());
        for prefix in ["moke-terminal", "moke"] {
            let name = format!("{prefix}_20240229-120000_x_android_1.mokesync");
            assert!(parse_backup_name(&name).is_some(), "{name}");
        }
        assert!(parse_backup_name("other_20240229-120000_x_android_1.mokesync").is_none());
        assert!(is_backup_name("my-backup.mokesync"));
    }
}
