// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;
use serde_json::Value;

fn signature(layout: &KeyLayout) -> String {
    layout
        .rows
        .iter()
        .map(|row| {
            row.iter()
                .map(|s| match &s.primary.action {
                    ShortcutAction::Builtin { id } => id.as_str(),
                    ShortcutAction::Combo { .. } => "custom",
                })
                .collect::<Vec<_>>()
                .join(",")
        })
        .collect::<Vec<_>>()
        .join("|")
}

fn apply(mut layout: KeyLayout, op: &str) -> KeyLayout {
    use LayoutEdit::*;
    let edit = match op {
        "move" => Swap {
            row: 0,
            col: 0,
            other_row: 1,
            other_col: 5,
        },
        "tail" => Swap {
            row: 0,
            col: 6,
            other_row: 1,
            other_col: 2,
        },
        "mod" => Primary {
            row: 1,
            col: 0,
            spec: ShortcutSpec::builtin("ctrl"),
        },
        "dup" => Primary {
            row: 0,
            col: 5,
            spec: ShortcutSpec::builtin("shift"),
        },
        "reassign" => Primary {
            row: 1,
            col: 2,
            spec: ShortcutSpec::builtin("shift"),
        },
        "sub" => Secondary {
            row: 0,
            col: 5,
            spec: Some(ShortcutSpec {
                label: "↘".into(),
                icon: Some("return".into()),
                ..ShortcutSpec::builtin("tab")
            }),
        },
        "badsub" => Secondary {
            row: 0,
            col: 0,
            spec: Some(ShortcutSpec::builtin("ctrl")),
        },
        "combo" => Primary {
            row: 0,
            col: 5,
            spec: ShortcutSpec {
                action: ShortcutAction::Combo {
                    steps: vec![
                        ShortcutStep {
                            key: "b".into(),
                            ctrl: true,
                            alt: false,
                            shift: false,
                        },
                        ShortcutStep {
                            key: "slash".into(),
                            ctrl: true,
                            alt: true,
                            shift: true,
                        },
                    ],
                },
                label: "/\"\\字".into(),
                icon: Some("split_h".into()),
            },
        },
        "replace" => Primary {
            row: 1,
            col: 6,
            spec: ShortcutSpec::builtin("f12"),
        },
        "compact" => {
            layout.height = KeyHeight::Comfortable;
            layout.compact = true;
            return layout;
        }
        _ => Resize {
            columns: op.parse().unwrap(),
        },
    };
    layout.edit(edit)
}

#[test]
fn android_layout_contract() {
    for (i, line) in include_str!("fixtures/extra-keys/layouts.jsonl")
        .lines()
        .enumerate()
        .skip(1)
    {
        let case: Value = serde_json::from_str(line).unwrap();
        let mut raw = case["raw"].as_str().unwrap().to_owned();
        if let Some(limit) = case["limit"].as_u64() {
            raw.extend(std::iter::repeat_n(' ', limit as usize - raw.len()));
        }
        let mut layout = decode_extra_keys(&raw);
        if case["loose"] == true {
            assert!(layout.is_default(), "case {i}");
            assert!(!case["default"].as_bool().unwrap());
            continue;
        }
        assert_eq!(signature(&layout), case["before"], "case {i}");
        for op in case["ops"].as_str().unwrap().split_whitespace() {
            layout = apply(layout, op);
        }
        assert_eq!(signature(&layout), case["after"], "case {i}");
        assert_eq!(
            layout.displaced_defaults(None).join(","),
            case["displaced"],
            "case {i}"
        );
        assert_eq!(layout.is_default(), case["default"], "case {i}");
        let encoded = encode_extra_keys(&layout);
        assert_eq!(encoded, case["encoded"], "case {i}");
        assert_eq!(decode_extra_keys(&encoded), layout, "case {i}");
    }
}

#[test]
fn default_provenance_is_explicit() {
    assert!(is_previous_default(LEGACY_DEFAULT));
    assert!(!is_previous_default(""));
    assert!(!is_previous_default("bad"));
    let current = decode_extra_keys("");
    let mut basis = current.clone();
    basis.rows[0][0].primary = ShortcutSpec::builtin("f2");
    assert_eq!(current.displaced_defaults(Some(&basis)), ["f2"]);
    assert_eq!(basis.displaced_defaults(None), ["esc"]);
    assert!(!is_previous_default(&encode_extra_keys(&basis)));
    assert_eq!(encode_legacy_keys(&legacy_key_slots("")), LEGACY_DEFAULT);
}

#[test]
fn invalid_edits_are_no_ops() {
    let layout = decode_extra_keys("");
    for edit in [
        LayoutEdit::Primary {
            row: -1,
            col: 0,
            spec: ShortcutSpec::builtin("esc"),
        },
        LayoutEdit::Primary {
            row: 0,
            col: 0,
            spec: ShortcutSpec::builtin("invalid"),
        },
        LayoutEdit::Secondary {
            row: 1,
            col: 1,
            spec: Some(ShortcutSpec::builtin("alt")),
        },
        LayoutEdit::Swap {
            row: 1,
            col: 1,
            other_row: 0,
            other_col: 7,
        },
    ] {
        assert_eq!(layout.clone().edit(edit), layout);
    }
}
