// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Text rules for key input and comments.
//!
//! These follow the JVM string semantics the app shipped with, so stored keys, comments and
//! public key lines stay byte-for-byte identical: "whitespace" is the union of the Unicode
//! space separators and the ASCII control whitespace (including the four information
//! separators), and length limits count UTF-16 code units.

use zeroize::Zeroizing;

/// Whitespace as the app has always defined it for trimming key text and comments.
pub(crate) fn is_whitespace(c: char) -> bool {
    matches!(
        c,
        '\t' | '\n'
            | '\u{b}'
            | '\u{c}'
            | '\r'
            | '\u{1c}'..='\u{1f}'
            | ' '
            | '\u{a0}'
            | '\u{1680}'
            | '\u{2000}'..='\u{200a}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{202f}'
            | '\u{205f}'
            | '\u{3000}'
    )
}

pub(crate) fn trim(s: &str) -> &str {
    s.trim_matches(is_whitespace)
}

pub(crate) fn is_blank(s: &str) -> bool {
    s.chars().all(is_whitespace)
}

/// Trims ASCII control characters and spaces only (`<= U+0020`).
pub(crate) fn trim_ascii_controls(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

pub(crate) fn utf16_len(s: &str) -> usize {
    s.chars().map(char::len_utf16).sum()
}

/// Removes everything that is not part of a base64 body.
pub(crate) fn strip_whitespace(s: &str) -> Zeroizing<String> {
    let mut out = Zeroizing::new(String::with_capacity(s.len()));
    out.extend(s.chars().filter(|c| !is_whitespace(*c)));
    out
}

/// Drops one leading byte order mark, unifies line endings to `\n` and trims the result.
pub fn normalize_pem(pem: &str) -> String {
    // Both CR and LF are trimmed at the edges. Transform the remaining text
    // directly into the returned allocation, with no intermediate PEM copies.
    let pem = trim(pem.strip_prefix('\u{feff}').unwrap_or(pem));
    let mut out = String::with_capacity(pem.len());
    let mut chars = pem.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\r' {
            chars.next_if_eq(&'\n');
            out.push('\n');
        } else {
            out.push(c);
        }
    }
    out
}

fn is_comment_control(c: char) -> bool {
    c <= '\u{1f}' || matches!(c, '\u{7f}' | '\u{85}' | '\u{2028}' | '\u{2029}')
}

/// Makes a comment safe to show and to paste into a terminal: every run of control
/// characters, line or paragraph separators becomes one space, then the result is trimmed.
pub fn sanitize_comment(comment: &str) -> String {
    let mut out = String::with_capacity(comment.len());
    let mut in_run = false;
    for c in comment.chars() {
        if is_comment_control(c) {
            if !in_run {
                out.push(' ');
                in_run = true;
            }
        } else {
            out.push(c);
            in_run = false;
        }
    }
    trim(&out).to_owned()
}

/// ASCII case-insensitive prefix test.
pub(crate) fn starts_with_ignore_case(s: &str, prefix: &str) -> bool {
    s.len() >= prefix.len() && s.as_bytes()[..prefix.len()].eq_ignore_ascii_case(prefix.as_bytes())
}

fn is_regex_space(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | b'\x0b' | b'\x0c' | b'\r')
}

/// Whether the text carries a legacy `Proc-Type: 4,ENCRYPTED` header anywhere (spacing and
/// ASCII case are not significant).
pub(crate) fn has_proc_type_encrypted(s: &str) -> bool {
    let b = s.as_bytes();
    let key = b"proc-type:";
    let mut start = 0;
    while start + key.len() <= b.len() {
        if b[start..start + key.len()].eq_ignore_ascii_case(key) {
            let mut i = start + key.len();
            let skip = |i: &mut usize| {
                while *i < b.len() && is_regex_space(b[*i]) {
                    *i += 1;
                }
            };
            skip(&mut i);
            if i < b.len() && b[i] == b'4' {
                i += 1;
                skip(&mut i);
                if i < b.len() && b[i] == b',' {
                    i += 1;
                    skip(&mut i);
                    let word = b"encrypted";
                    if i + word.len() <= b.len() && b[i..i + word.len()].eq_ignore_ascii_case(word)
                    {
                        return true;
                    }
                }
            }
        }
        start += 1;
    }
    false
}

/// Parses `DEK-Info: <cipher>,<hex iv>` (ASCII case-insensitive, flexible spacing) from a
/// trimmed header line. The cipher is returned upper-cased.
pub(crate) fn parse_dek_info(line: &str) -> Option<(String, String)> {
    if !starts_with_ignore_case(line, "DEK-Info:") {
        return None;
    }
    let rest = line["DEK-Info:".len()..]
        .trim_start_matches(|c: char| c.is_ascii() && is_regex_space(c as u8));
    let (cipher, iv) = rest.split_once(',')?;
    let cipher = cipher.trim_end_matches(|c: char| c.is_ascii() && is_regex_space(c as u8));
    let iv = iv.trim_matches(|c: char| c.is_ascii() && is_regex_space(c as u8));
    let cipher_ok = !cipher.is_empty()
        && cipher
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-');
    let iv_ok = !iv.is_empty() && iv.bytes().all(|b| b.is_ascii_hexdigit());
    (cipher_ok && iv_ok).then(|| (cipher.to_ascii_uppercase(), iv.to_owned()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_bom_line_endings_and_outer_whitespace() {
        assert_eq!(normalize_pem("\u{feff} \r\na\r\nb\rc \u{3000}"), "a\nb\nc");
        assert_eq!(normalize_pem("\u{1c}x\u{1f}"), "x");
        assert_eq!(normalize_pem("\u{85}x"), "\u{85}x");
        assert_eq!(normalize_pem("\r\n𐀀\r\r\nb\n\r"), "𐀀\n\nb");
        assert_eq!(normalize_pem("\u{feff}\u{feff}x"), "\u{feff}x");
    }

    #[test]
    fn cleans_comment_controls() {
        assert_eq!(sanitize_comment("a\r\n\tb"), "a b");
        assert_eq!(
            sanitize_comment("x\u{7f}\u{80}\u{85}\u{9f}y"),
            "x \u{80} \u{9f}y"
        );
        assert_eq!(sanitize_comment("\u{200b}z"), "\u{200b}z");
    }

    #[test]
    fn detects_proc_type_and_dek_info() {
        assert!(has_proc_type_encrypted("x\nproc-type:  4 ,\tEncrypted\n"));
        assert!(!has_proc_type_encrypted("Proc-Type: 4,NONE"));
        assert_eq!(
            parse_dek_info("DEK-Info: aes-128-cbc , 0A1b"),
            Some(("AES-128-CBC".to_owned(), "0A1b".to_owned()))
        );
        assert_eq!(parse_dek_info("DEK-Info: AES_128,00"), None);
    }
}
