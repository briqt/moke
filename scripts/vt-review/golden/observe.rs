// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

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
    vt.set_palette(palette).unwrap();
    vt.primary_only(primary).unwrap();
    let mut sequence = 0;
    let mut generation = 0;
    let mut stream = Vec::new();
    let mut previous = vt.engine().unwrap().probe_state();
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
        let update = vt.feed(&rest[..count]).unwrap();
        rest = &rest[count..];
        for e in update.events {
            sequence += 1;
            assert_eq!(e.sequence, sequence);
            match e.effect {
                Effect::Observed(op, id, value, state) => {
                    // Both samples are actual execution snapshots. Never infer active
                    // mouse routing from the independent DEC request bits.
                    let old = previous;
                    previous = state;
                    match op {
                        0 | 2 => {
                            if op == 2 {
                                stream.push(format!("restore:{id}"));
                            }
                            if id == 1048 {
                                stream.push(
                                    if value == 1 {
                                        "saveCursor"
                                    } else {
                                        "restoreCursor"
                                    }
                                    .into(),
                                );
                            }
                            if (old ^ state) & 128 != 0 {
                                stream.push(format!("screen:{}", (state >> 7) & 1));
                            }
                            for (bit, mode) in BITS.iter().enumerate() {
                                if bit != 7 && (old ^ state) & (1 << bit) != 0 {
                                    stream.push(format!("mode:{mode}:{}", (state >> bit) & 1));
                                }
                            }
                            for (before, after) in [
                                (mouse(old), mouse(state)),
                                (format_id(old), format_id(state)),
                            ] {
                                if before != after {
                                    if after == 0 {
                                        stream.push(format!("mode:{before}:0"));
                                    } else {
                                        stream.push(format!("mode:{after}:1"));
                                    }
                                }
                            }
                            if (old ^ state) & 0x77_08f != 0 {
                                generation += 1;
                            }
                        }
                        1 => stream.push(format!("save:{id}")),
                        3 | 7 => {
                            generation += 1;
                            stream.push(if op == 7 { "hard" } else { "soft" }.into());
                            if (old ^ state) & 128 != 0 {
                                stream.push(format!("screen:{}", (state >> 7) & 1));
                            }
                        }
                        4 => stream.push("saveCursor".into()),
                        5 => stream.push("restoreCursor".into()),
                        6 => (), // The following snapshot covers repeated writes and reset-all.
                        _ => panic!("unexpected action {op}"),
                    }
                }
                Effect::Reset => (), // observed synchronously in the upstream RIS callback
                Effect::Colors(current) => {
                    assert_eq!(current.len(), 259 * 3);
                    let mut event = "color".to_owned();
                    for (id, pair) in current.chunks_exact(3).enumerate() {
                        if pair != colors[id] {
                            event.push_str(&format!(":{id}=ff{}", hex(pair)));
                            colors[id].copy_from_slice(pair);
                        }
                    }
                    stream.push(event);
                }
                Effect::Reply(b) => stream.push(format!("reply:{}", hex(&b))),
                Effect::Bell => stream.push("bell".into()),
                Effect::Title(t) => stream.push(format!("title:{}", hex(t.as_bytes()))),
                Effect::Directory(d) => {
                    let mut fields = d.splitn(5, ':');
                    let pos = fields.by_ref().take(4).collect::<Vec<_>>().join(":");
                    stream.push(format!(
                        "dir:{pos}:{}",
                        hex(fields.next().unwrap().as_bytes())
                    ));
                }
                other => panic!("unexpected event {other:?}"),
            }
        }
    }
    let final_state = vt.engine().unwrap().probe_state();
    assert_eq!(final_state, previous, "lost state transition");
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
    format!("{generation}\t{}\t{}", stream.join(","), fields.join(","))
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
    for line in include_str!("events.tsv").lines().skip(1) {
        let parts: Vec<_> = line.split('\t').collect();
        let bytes: Vec<_> = parts[2]
            .as_bytes()
            .chunks_exact(2)
            .map(|s| u8::from_str_radix(std::str::from_utf8(s).unwrap(), 16).unwrap())
            .collect();
        assert_eq!(parts.len(), 6);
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
}
