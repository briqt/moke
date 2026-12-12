// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

fn probe(value: &str) -> Option<Vec<u8>> {
    match value {
        "none" => None,
        "empty" => Some(Vec::new()),
        "last" => {
            let mut bytes = vec![1; 8192];
            bytes[8191] = 0;
            Some(bytes)
        }
        hex => Some(
            (0..hex.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
                .collect(),
        ),
    }
}

fn kind(s: &str) -> Option<PreviewTextKind> {
    if matches!(s, "-" | "other") {
        return None;
    }
    let format = match &s[1..] {
        "CODE_OR_TEXT" => PreviewFormat::CodeOrText,
        "HTML" => PreviewFormat::Html,
        "MARKDOWN" => PreviewFormat::Markdown,
        _ => panic!("{s}"),
    };
    Some(PreviewTextKind {
        format,
        large: s.starts_with('L'),
    })
}

fn mode(s: &str) -> PreviewMode {
    match s {
        "SOURCE" => PreviewMode::Source,
        "PREVIEW" => PreviewMode::Preview,
        "EDIT" => PreviewMode::Edit,
        _ => panic!("{s}"),
    }
}

fn variant(value: impl std::fmt::Debug) -> String {
    format!("{value:?}").to_ascii_uppercase()
}

#[test]
fn preview_contract() {
    for line in include_str!("fixtures/preview/preview.tsv").lines().skip(1) {
        let f: Vec<_> = line.split('\t').collect();
        match f[0] {
            "limits" => {
                let plan = plan_preview("", 0, false, None);
                assert_eq!(plan.probe_bytes, f[1].parse::<i32>().unwrap());
                assert_eq!(plan.editable_text_bytes, f[2].parse::<i64>().unwrap());
                assert_eq!(plan.tail_read_bytes, f[3].parse::<i32>().unwrap());
            }
            "read" => {
                let plan = plan_preview(
                    f[1],
                    f[2].parse().unwrap(),
                    f[3].parse().unwrap(),
                    probe(f[4]).as_deref(),
                );
                assert_eq!(variant(plan.format), f[5].replace('_', ""), "{line}");
                assert_eq!(variant(plan.read), f[6].replace('_', ""), "{line}");
                assert_eq!(plan.soft_bytes, f[7].parse::<i64>().unwrap(), "{line}");
                assert_eq!(plan.hard_bytes, f[8].parse::<i64>().unwrap(), "{line}");
            }
            "new" => assert_eq!(
                new_file_preview_format(f[1])
                    .map(variant)
                    .as_deref()
                    .unwrap_or("-"),
                f[2].replace('_', ""),
                "{line}"
            ),
            "mode" => assert_eq!(
                preview_mode(kind(f[1]), kind(f[2]), mode(f[3])),
                mode(f[4]),
                "{line}"
            ),
            _ => panic!("{line}"),
        }
    }
}

#[test]
fn bytes_after_probe_do_not_change_the_plan() {
    let mut bytes = vec![1; 8193];
    bytes[8192] = 0;
    assert_eq!(
        plan_preview("a", 8193, false, Some(&bytes)).read,
        PreviewRead::MemoryText
    );
}
