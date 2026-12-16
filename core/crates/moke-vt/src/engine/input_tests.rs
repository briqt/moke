// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
fn bytes(hex: &str) -> Vec<u8> {
    if hex == "_" {
        return vec![];
    }
    hex.as_bytes()
        .as_chunks::<2>()
        .0
        .iter()
        .map(|b| u8::from_str_radix(std::str::from_utf8(b).unwrap(), 16).unwrap())
        .collect()
}
fn check(state: u32, input: VtInput, expected: &str) {
    let size = Size {
        cols: 240,
        rows: 240,
        cell_width: 8,
        cell_height: 16,
    };
    let want = (!matches!(expected, "-" | "local" | "platform")).then(|| bytes(expected));
    assert_eq!(
        encode(state, size, input.clone()).unwrap(),
        want,
        "{input:?} {state}"
    );
}
#[test]
fn matrices() {
    let mut counts = [0; 4];
    for row in include_str!("../../../../../scripts/vt-review/golden/inputs.tsv")
        .lines()
        .skip(1)
    {
        let p: Vec<_> = row.split('\t').collect();
        let (group, offset) = match p[0] {
            "key" => (0, 4),
            "char" => (1, 2),
            "mouse" => (2, 5),
            "paste" => (3, 2),
            _ => panic!(),
        };
        for (i, &expected) in p[offset..].iter().enumerate() {
            counts[group] += 1;
            let n = i as u8;
            let (state, input) = match group {
                0 => (
                    p[3].parse().unwrap(),
                    VtInput::Physical {
                        key: p[2].into(),
                        modifiers: n,
                    },
                ),
                1 => (
                    0,
                    VtInput::Character {
                        scalar: p[1].parse().unwrap(),
                        physical: i & 4 != 0,
                        modifiers: (n & 3) << 2,
                    },
                ),
                2 => {
                    let m = match p[1] {
                        "0" => 0,
                        "1000" => 2,
                        "1002" => 3,
                        "1003" => 4,
                        _ => panic!(),
                    };
                    (
                        m << 12 | if p[2] == "1" { 2 << 16 } else { 0 },
                        VtInput::Mouse {
                            button: [0, 32, 64, 65][i / 2],
                            x: p[3].parse().unwrap(),
                            y: p[4].parse().unwrap(),
                            pressed: i % 2 == 0,
                        },
                    )
                }
                _ => (
                    (i as u32) << 4,
                    VtInput::Paste {
                        text: String::from_utf8(bytes(p[1])).unwrap(),
                    },
                ),
            };
            check(state, input, expected);
        }
    }
    assert_eq!(counts, [3200, 824, 448, 10]);
}
fn mods(s: &str) -> u8 {
    s.bytes()
        .zip([CTRL, ALT, SHIFT])
        .map(|(n, flag)| match n {
            b'0' => 0,
            b'1' => flag,
            b'2' => flag * 17,
            _ => panic!(),
        })
        .sum()
}
#[test]
fn extra_keys() {
    let mut lines = include_str!("../../../../../scripts/vt-review/golden/extra.tsv").lines();
    let header: Vec<_> = lines
        .next()
        .unwrap()
        .split('\t')
        .skip(2)
        .map(|s| s.split_once('>').unwrap())
        .collect();
    let mut count = 0;
    for row in lines {
        let mut fields = row.split('\t');
        let name = fields.next().unwrap();
        let app = fields.next().unwrap().parse().unwrap();
        for (i, s) in fields.enumerate() {
            count += 1;
            let modifiers = mods(header[i].0);
            assert_eq!(consume_modifiers(modifiers), mods(header[i].1));
            let input = if let Some(combo) = name.strip_prefix("combo:") {
                let steps = combo
                    .split(',')
                    .map(|k| {
                        let (modifiers, k) = match k.split_once('-') {
                            Some(("S", k)) => (SHIFT, k),
                            Some(("C", k)) => (CTRL, k),
                            _ => (0, k),
                        };
                        let key = if k.len() == 1 {
                            VtExtraKey::Chars { text: k.into() }
                        } else {
                            VtExtraKey::Named { name: k.into() }
                        };
                        VtKeyStep { key, modifiers }
                    })
                    .collect();
                VtInput::Combo { steps, modifiers }
            } else {
                let key = match name.split_once(':') {
                    Some(("chars", s)) => VtExtraKey::Chars {
                        text: String::from_utf8(bytes(s)).unwrap(),
                    },
                    Some(("macro", s)) => VtExtraKey::Macro { bytes: bytes(s) },
                    _ => VtExtraKey::Named { name: name.into() },
                };
                VtInput::Extra { key, modifiers }
            };
            check(app, input, s)
        }
    }
    assert_eq!(count, 7074);
}
#[test]
fn routes_and_effective_mouse() {
    use VtScrollRoute::*;
    for (state, smart) in [
        (0, Local),
        (128, Arrows),
        (2 << 12, Wheel),
        (128 | 2 << 12, Wheel),
    ] {
        for (mode, want) in [
            (VtScrollMode::Smart, smart),
            (VtScrollMode::Wheel, Wheel),
            (VtScrollMode::Arrows, Arrows),
        ] {
            assert_eq!(route(state, mode.clone(), false, true), want);
            assert_eq!(
                route(state, mode.clone(), false, false),
                if want == Local { Local } else { Ignore }
            );
            for running in [true, false] {
                assert_eq!(route(state, mode.clone(), true, running), Local)
            }
        }
    }
    let mut t = super::super::tests::terminal(240, 10);
    let input = VtInput::Mouse {
        button: 0,
        x: 224,
        y: 2,
        pressed: true,
    };
    for (mode, expected) in [
        (9, None),
        (1005, Some("\x1b[M Ā\"")),
        (1015, Some("\x1b[32;224;2M")),
        (1016, Some("\x1b[<0;1785;17M")),
        (1006, Some("\x1b[<0;224;2M")),
    ] {
        t.feed(format!("\x1b[?{mode}h").as_bytes()).unwrap();
        let e = t.engine().unwrap();
        assert_eq!(mouse(e.input_state()), 9);
        assert_eq!(
            t.encode_input(e.frame_revisions()[1] as i64, input.clone())
                .unwrap()
                .as_deref(),
            expected.map(str::as_bytes)
        );
    }
    assert_eq!(t.encode_input(0, input), Err(Error::Stale));
}

#[test]
fn x10_only_reports_button_presses_and_consumes_wheel_gestures() {
    use VtScrollRoute::*;
    let mut t = super::super::tests::terminal(20, 5);
    t.feed(b"\x1b[?9h").unwrap();
    let state = t.engine().unwrap().input_state();
    assert_eq!(mouse(state), 9);
    for button in 0..=2 {
        assert_eq!(
            mouse_bytes(state, t.size, button, 1, 2, true),
            Some(vec![27, 91, 77, 32 + button, 33, 34])
        );
        assert_eq!(
            mouse_bytes(state, t.size, button | 16, 1, 2, true),
            mouse_bytes(state, t.size, button, 1, 2, true)
        );
        assert_eq!(mouse_bytes(state, t.size, button, 1, 2, false), None);
    }
    for flags in [0, 128, 128 | 8] {
        for mode in [VtScrollMode::Smart, VtScrollMode::Wheel] {
            assert_eq!(route(state | flags, mode.clone(), false, true), Ignore);
            assert_eq!(route(state | flags, mode, true, true), Local);
        }
        assert_eq!(
            route(state | flags, VtScrollMode::Arrows, false, true),
            Arrows
        );
    }
    for format in [0, 1005, 1006, 1015, 1016] {
        if format != 0 {
            t.feed(format!("\x1b[?{format}h").as_bytes()).unwrap();
        }
        let e = t.engine().unwrap();
        for button in [3, 32, 35, 64, 65, 128] {
            for pressed in [true, false] {
                let input = VtInput::Mouse {
                    button,
                    x: 1,
                    y: 1,
                    pressed,
                };
                assert_eq!(
                    t.encode_input(e.frame_revisions()[1] as i64, input),
                    Ok(None)
                );
            }
        }
    }
    t.feed(b"\x1b[?1000h").unwrap();
    assert_eq!(
        route(
            t.engine().unwrap().input_state(),
            VtScrollMode::Smart,
            false,
            true
        ),
        Wheel
    );
}
