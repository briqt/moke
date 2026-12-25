// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

fn decode_hex(hex: &str) -> String {
    let bytes: Vec<u8> = (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
        .collect();
    String::from_utf8(bytes).unwrap()
}

fn name(c: TmuxCapability) -> &'static str {
    match c {
        TmuxCapability::Supported => "SUPPORTED",
        TmuxCapability::Unsupported => "UNSUPPORTED",
        TmuxCapability::Failure => "FAILURE",
    }
}

#[test]
fn capability_matches_golden_cases() {
    let text = include_str!("fixtures/tmux-probe/capability.tsv");
    let mut count = 0;
    for line in text
        .lines()
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
    {
        let (expected, hex) = line.split_once('\t').unwrap();
        let output = decode_hex(hex);
        assert_eq!(name(tmux_capability(&output)), expected, "{output:?}");
        count += 1;
    }
    assert!(count > 20);
}

#[test]
fn the_probe_names_the_system() {
    use TmuxCapability::*;
    for (said, expected) in [
        ("SUPPORTED|Linux", (Supported, Some(TmuxSystem::Linux))),
        ("SUPPORTED|Darwin", (Supported, Some(TmuxSystem::Darwin))),
        ("SUPPORTED", (Supported, None)),
        ("SUPPORTED|Other", (Failure, None)),
        ("UNSUPPORTED|Linux", (Failure, None)),
    ] {
        let output = format!("__MOKE_TMUX_V1__|CAPABILITY|{said}\n");
        assert_eq!(tmux_probed(&output), expected, "{said}");
    }
}

#[test]
fn length_bound_counts_utf16_units() {
    let record = "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED\n";
    let pad = format!(
        "{}\n",
        "x".repeat(TMUX_PROBE_OUTPUT_LIMIT - record.len() - 1)
    );
    assert_eq!(
        tmux_capability(&format!("{pad}{record}")),
        TmuxCapability::Supported
    );
    assert_eq!(
        tmux_capability(&format!("x{pad}{record}")),
        TmuxCapability::Failure
    );
    let wide = format!(
        "{}\n",
        "\u{1F600}".repeat((TMUX_PROBE_OUTPUT_LIMIT - record.len() - 1) / 2)
    );
    assert_eq!(
        tmux_capability(&format!("{wide}{record}")),
        TmuxCapability::Supported
    );
    assert_eq!(
        tmux_capability(&format!("\u{1F600}{wide}{record}")),
        TmuxCapability::Failure
    );
}
