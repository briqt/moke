// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Network rules against samples frozen from the platform implementation.

fn rows(text: &str) -> impl Iterator<Item = &str> {
    text.lines().filter(|l| !l.is_empty() && !l.starts_with('#'))
}

#[test]
fn frozen_error_codes_follow_the_dial_retry_rule() {
    for line in rows(include_str!("fixtures/network/codes.tsv")) {
        let [code, _, retry] = line.split('\t').collect::<Vec<_>>()[..] else {
            panic!("{line}");
        };
        assert_eq!(moke_domain::dial_retryable(code), retry == "1", "{line}");
    }
}
