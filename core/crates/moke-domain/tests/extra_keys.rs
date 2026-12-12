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
            layout.displaced_defaults().join(","),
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
fn untouched_earlier_defaults_follow_the_current_default() {
    let current = decode_extra_keys("");
    assert!(current.is_default());
    assert_eq!(current.base, DEFAULT_BASE);
    // Explicit spelling of the first default, and a v2 record that only changed height.
    assert!(decode_extra_keys(LEGACY_DEFAULT).is_default());
    let mut taller = decode_extra_keys(LEGACY_DEFAULT);
    taller.height = KeyHeight::Comfortable;
    let mut stored = encode_extra_keys(&current_with(KeyHeight::Comfortable));
    assert!(stored.ends_with(r#","base":2}"#));
    assert_eq!(decode_extra_keys(&stored), taller);
    stored = r#"{"v":2,"cols":7,"height":"COMFORTABLE","compact":true,"rows":[[{"p":{"t":"id","id":"esc"}},{"p":{"t":"id","id":"ctrl"}},{"p":{"t":"id","id":"alt"}},{"p":{"t":"id","id":"up"}},{"p":{"t":"id","id":"home"}},{"p":{"t":"id","id":"end"}},{"p":{"t":"id","id":"panel"}}],[{"p":{"t":"id","id":"tab"}},{"p":{"t":"id","id":"btab"}},{"p":{"t":"id","id":"left"}},{"p":{"t":"id","id":"down"}},{"p":{"t":"id","id":"right"}},{"p":{"t":"id","id":"cc"}},{"p":{"t":"id","id":"composer"}}]]}"#.into();
    let migrated = decode_extra_keys(&stored);
    assert_eq!(migrated.rows, current.rows);
    assert_eq!(
        (migrated.height, migrated.compact),
        (KeyHeight::Comfortable, true)
    );
}

fn current_with(height: KeyHeight) -> KeyLayout {
    KeyLayout {
        height,
        ..decode_extra_keys("")
    }
}

#[test]
fn customised_layouts_keep_their_keys_and_basis() {
    let legacy_custom = "f1,ctrl,alt,up,home,end|tab,btab,left,down,right,cc";
    let layout = decode_extra_keys(legacy_custom);
    assert_eq!(layout.base, LEGACY_BASE);
    assert_eq!(layout.displaced_defaults(), ["esc"]);
    // Edits keep the generation, so the stored bytes keep their old shape.
    let edited = layout.edit(LayoutEdit::Resize { columns: 8 });
    assert_eq!(edited.base, LEGACY_BASE);
    assert!(!encode_extra_keys(&edited).contains("base"));

    // A layout built from the current default that recreates the first default stays put.
    let mut rebuilt = decode_extra_keys("");
    rebuilt.rows = decode_extra_keys("f1,ctrl,alt,up,home,end|tab,btab,left,down,right,cc").rows;
    rebuilt.rows[0][0].primary = ShortcutSpec::builtin("esc");
    let stored = encode_extra_keys(&rebuilt);
    assert!(stored.ends_with(r#","base":2}"#));
    let back = decode_extra_keys(&stored);
    assert_eq!(back, rebuilt);
    assert!(!back.is_default());
    assert_eq!(back.displaced_defaults(), ["slash", "minus"]);
}

#[test]
fn current_default_uses_symbols_and_swipe_secondaries() {
    let d = decode_extra_keys("");
    let ids = |row: usize| -> Vec<(String, Option<String>)> {
        d.rows[row]
            .iter()
            .map(|s| {
                let id = |spec: &ShortcutSpec| match &spec.action {
                    ShortcutAction::Builtin { id } => id.clone(),
                    ShortcutAction::Combo { .. } => unreachable!(),
                };
                (id(&s.primary), s.secondary.as_ref().map(id))
            })
            .collect()
    };
    let p = |a: &str, b: Option<&str>| (a.to_owned(), b.map(str::to_owned));
    assert_eq!(
        ids(0),
        [
            p("esc", None),
            p("ctrl", None),
            p("alt", None),
            p("up", Some("pgup")),
            p("slash", Some("tilde")),
            p("minus", Some("pipe")),
            p("panel", None)
        ]
    );
    assert_eq!(
        ids(1),
        [
            p("tab", None),
            p("btab", None),
            p("left", Some("home")),
            p("down", Some("pgdn")),
            p("right", Some("end")),
            p("cc", None),
            p("composer", None)
        ]
    );
    assert_eq!(encode_extra_keys(&d), "");
    assert!(d.displaced_defaults().is_empty());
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
