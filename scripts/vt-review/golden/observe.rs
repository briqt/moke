// SPDX-License-Identifier: GPL-3.0-or-later
use crate::{
    Size, Terminal,
    engine::{EngineEffect as E, Mutation, VtResetKind},
};

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn collect(input: &[u8], primary: bool, seed: usize) -> String {
    let mut vt = Terminal::new(
        Size {
            cols: 16,
            rows: 4,
            cell_width: 8,
            cell_height: 16,
        },
        2000,
    )
    .unwrap();
    // Match the Java reset colors for every palette entry touched by this corpus.
    let mut palette = [[0; 3]; 259];
    palette[1] = [205, 0, 0];
    palette[2] = [0, 205, 0];
    palette[256] = [255; 3];
    palette[258] = [255; 3];
    let initial = vt
        .apply_mutation("test".into(), Mutation::Palette(Box::new(palette)))
        .unwrap();
    assert_eq!(initial.events.len(), 1);
    assert_eq!(initial.events[0].sequence, 1);
    vt.apply_mutation("test".into(), Mutation::PrimaryOnly(primary))
        .unwrap();
    let mut sequence = 1;
    let mut generation = 0;
    let mut stream = Vec::new();
    let mut colors = vt.read_rows(vt.version(), 0, 0).unwrap().colors;
    let mut rest = input;
    let mut rng = seed as u32;
    while !rest.is_empty() {
        rng = rng.wrapping_mul(1664525).wrapping_add(1013904223);
        let count = match seed {
            0 => rest.len(),
            1 => 1,
            _ => (1 + (rng >> 24) as usize % 9).min(rest.len()),
        };
        let update = vt
            .apply_mutation(
                "test".into(),
                Mutation::Feed {
                    bytes: rest[..count].to_vec(),
                    visible: false,
                    visibility_epoch: 0,
                },
            )
            .unwrap();
        generation = update.input_generation;
        rest = &rest[count..];
        for e in update.events {
            sequence += 1;
            assert_eq!(e.sequence, sequence);
            match e.effect {
                E::Mode { id, enabled } => stream.push(format!("mode:{id}:{}", enabled as u8)),
                E::Screen { alternate, .. } => stream.push(format!("screen:{}", alternate as u8)),
                E::SaveMode(id) => stream.push(format!("save:{id}")),
                E::RestoreMode(id) => stream.push(format!("restore:{id}")),
                E::SaveCursor => stream.push("saveCursor".into()),
                E::RestoreCursor => stream.push("restoreCursor".into()),
                E::Reset(VtResetKind::Hard) => stream.push("hard".into()),
                E::Reset(VtResetKind::Soft) => stream.push("soft".into()),
                E::Color { changes, .. } => {
                    let mut event = "color".to_owned();
                    for item in changes {
                        event.push_str(&format!(":{}={:08x}", item.index, item.argb));
                        let [_, r, g, b] = item.argb.to_be_bytes();
                        colors[item.index as usize] = [r, g, b];
                    }
                    stream.push(event);
                }
                E::Reply(b) => stream.push(format!("reply:{}", hex(&b))),
                E::Bell => stream.push("bell".into()),
                E::Title(t) => stream.push(format!("title:{}", hex(t.as_bytes()))),
                E::Directory {
                    uri,
                    point: Some(p),
                    alternate,
                    shift,
                    ..
                } => stream.push(format!(
                    "dir:{}:{}:{}:{shift}:{}",
                    alternate as u8,
                    p.row,
                    p.col,
                    hex(uri.as_bytes())
                )),
                other => panic!("unexpected event {other:?}"),
            }
        }
    }
    let final_state = vt.engine().unwrap().input_state();
    let image = super::reference::draw(&mut vt, None);
    assert_eq!(image.meta.revisions[0], sequence);
    assert_eq!(image.meta.revisions[2], generation);
    let frame = vt.read_rows(vt.version(), 0, 0).unwrap();
    assert_eq!(frame.alternate, final_state & 128 != 0);
    assert_eq!(frame.modes.cursor_keys, final_state & 1 != 0);
    assert_eq!(frame.modes.keypad, final_state & 2 != 0);
    assert_eq!(frame.modes.alternate_scroll, final_state & 8 != 0);
    assert_eq!(frame.modes.paste, final_state & 16 != 0);
    assert_eq!(frame.modes.reverse, final_state & 32 != 0);
    assert_eq!(frame.visible, final_state & 64 != 0);
    assert_eq!(frame.modes.mouse, mouse(final_state) != 0);
    assert_eq!(frame.modes.button_motion, mouse(final_state) == 1002);
    assert_eq!(frame.modes.any_motion, mouse(final_state) == 1003);
    assert_eq!(frame.modes.sgr, format_id(final_state) == 1006);
    assert_eq!(frame.colors, colors);
    let mut fields = (0..BITS.len())
        .map(|i| ((final_state >> i) & 1).to_string())
        .collect::<Vec<_>>();
    fields.extend([
        mouse(final_state).to_string(),
        format_id(final_state).to_string(),
    ]);
    // The generation counts every change but those of the mouse, whose state is in
    // its low bits.
    let wheel = (final_state >> 12 & 7).min(2) | (final_state >> 16 & 7) << 4;
    assert_eq!(generation & 255, i64::from(wheel));
    let of_mouse = |e: &&String| {
        let id = e.strip_prefix("mode:").and_then(|e| e.split(':').next());
        id.is_some_and(|id| {
            ["9", "1000", "1002", "1003", "1005", "1006", "1015", "1016"].contains(&id)
        })
    };
    let changes = (generation >> 8) + stream.iter().filter(of_mouse).count() as i64;
    format!("{changes}\t{}\t{}", stream.join(","), fields.join(","))
}

const BITS: [u16; 11] = [1, 66, 1004, 1007, 2004, 5, 25, 1049, 6, 7, 69];
fn mouse(s: u32) -> u16 {
    [0, 9, 1000, 1002, 1003][(s >> 12 & 7) as usize]
}
fn format_id(s: u32) -> u16 {
    [0, 1005, 1006, 1015, 1016][(s >> 16 & 7) as usize]
}

// Exact substitutions only. The old observation must still match before
// an adjudicated xterm difference can be applied.
fn expected(name: &str, java: &str) -> String {
    let (before, after) = match name {
        "mouse" => (
            "5\tmode:1000:1,mode:1002:1,mode:1002:0,",
            "6\tmode:1000:1,mode:1002:1,mode:1003:1,mode:1003:0,",
        ),
        "mosh" => (
            "mode:1002:1,mode:1:0,mode:1002:0",
            "mode:1003:1,mode:1:0,mode:1003:0",
        ),
        "crossDisable" => (
            "1\tmode:1002:1\t0,0,0,0,0,0,1,0,0,1,0,1002,0",
            "2\tmode:1002:1,mode:1002:0\t0,0,0,0,0,0,1,0,0,1,0,0,0",
        ),
        "altRis" => (
            "hard,color\t0,0,0,0,0,0,1,1,0,1,0,0,0",
            "hard,screen:0,color\t0,0,0,0,0,0,1,0,0,1,0,0,0",
        ),
        "softBits" => (
            "soft,color\t0,0,0,0,0,0,1,0,0,1,0,0,0",
            "soft,color\t0,0,1,1,1,1,1,0,0,1,0,1002,1006",
        ),
        "utfMouse" => (
            "1\tmode:1002:1\t0,0,0,0,0,0,1,0,0,1,0,1002,0",
            "2\tmode:1002:1,mode:1005:1\t0,0,0,0,0,0,1,0,0,1,0,1002,1005",
        ),
        "urxvtMouse" => (
            "1\tmode:1002:1\t0,0,0,0,0,0,1,0,0,1,0,1002,0",
            "2\tmode:1003:1,mode:1015:1\t0,0,0,0,0,0,1,0,0,1,0,1003,1015",
        ),
        _ => return java.into(),
    };
    assert_eq!(
        java.matches(before).count(),
        1,
        "unexpected Java baseline {name}"
    );
    java.replacen(before, after, 1)
}
#[test]
fn observers() {
    let mut cases = std::collections::HashSet::new();
    for line in include_str!("events.tsv").lines().skip(1) {
        let parts: Vec<_> = line.split('\t').collect();
        let bytes: Vec<_> = parts[2]
            .as_bytes()
            .as_chunks::<2>()
            .0
            .iter()
            .map(|s| u8::from_str_radix(std::str::from_utf8(s).unwrap(), 16).unwrap())
            .collect();
        assert_eq!(parts.len(), 6);
        assert!(cases.insert(parts[0]));
        let expected = expected(parts[0], &parts[3..].join("\t"));
        for seed in 0..34 {
            assert_eq!(
                collect(&bytes, parts[1] == "1", seed),
                expected,
                "{} seed {seed}",
                parts[0]
            );
        }
        println!("{}: whole + bytewise + 32 partitions passed", parts[0]);
    }
    assert_eq!(cases.len(), 28);
}
