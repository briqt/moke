// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::collections::BTreeSet;

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn collect(input: &[u8], primary: bool, seed: usize) -> (usize, String) {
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
    let mut modes = BTreeSet::from([7, 25]);
    let mut alternate = false;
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
                Effect::Observed(1, id, _) => stream.push(format!("save:{id}")),
                Effect::Observed(op @ (0 | 2), id, value) => {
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
                        continue;
                    }
                    if matches!(id, 47 | 1047 | 1049) {
                        if alternate != (value != 0) {
                            alternate = value != 0;
                            generation += 1;
                            stream.push(format!("screen:{value}"));
                        }
                        continue;
                    }
                    // The Java input surface aliases 1003 to 1002 and makes
                    // press and motion mutually exclusive in a single update.
                    let id = if id == 1003 { 1002 } else { id };
                    if value == 1 && matches!(id, 1000 | 1002) {
                        modes.remove(&(if id == 1000 { 1002 } else { 1000 }));
                    }
                    let changed = if value == 1 {
                        modes.insert(id)
                    } else {
                        modes.remove(&id)
                    };
                    if changed {
                        if matches!(id, 1 | 66 | 1000 | 1002 | 1004 | 1006 | 1007) {
                            generation += 1;
                        }
                        stream.push(format!("mode:{id}:{value}"));
                    }
                }
                Effect::Observed(3, ..) | Effect::Reset => {
                    generation += 1;
                    modes = BTreeSet::from([7, 25]);
                    stream.push(
                        if e.effect == Effect::Reset {
                            "hard"
                        } else {
                            "soft"
                        }
                        .into(),
                    );
                    // The Java client receives one palette invalidation on reset.
                    stream.push("color".into());
                }
                Effect::Observed(4, ..) => stream.push("saveCursor".into()),
                Effect::Observed(5, ..) => stream.push("restoreCursor".into()),
                Effect::Observed(6, id, rgb) => stream.push(format!("color:{id}=ff{rgb:06x}")),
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
    let final_state = vt.read_rows(vt.version(), 0, 0).unwrap();
    assert_eq!(alternate, final_state.alternate);
    assert_eq!(modes.contains(&1), final_state.modes.cursor_keys);
    assert_eq!(modes.contains(&66), final_state.modes.keypad);
    assert_eq!(modes.contains(&2004), final_state.modes.paste);
    assert_eq!(modes.contains(&5), final_state.modes.reverse);
    assert_eq!(modes.contains(&25), final_state.visible);
    for id in [1, 2, 256, 257, 258] {
        assert_eq!(palette[id], final_state.colors[id], "palette index {id}");
    }
    (generation, stream.join(","))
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
        for seed in 0..34 {
            let (g, events) = collect(&bytes, parts[1] == "1", seed);
            assert_eq!(events, parts[4], "{} seed {seed}", parts[0]);
            assert_eq!(
                g,
                parts[3].parse::<usize>().unwrap(),
                "{} seed {seed}",
                parts[0]
            );
        }
        println!("{}: whole + bytewise + 32 partitions passed", parts[0]);
    }
}
