// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_vt::*;
use std::{env, fmt::Write, fs, hint::black_box, time::Instant};

enum Step {
    Data(Vec<u8>),
    Resize(Size, Point),
    Reset,
    Show,
    History,
    Find(String),
    Copy(Point, Point),
    Link(Point),
    Input,
}
struct Trace {
    name: String,
    size: Size,
    steps: Vec<Step>,
}

fn hex(bytes: impl AsRef<[u8]>) -> String {
    let mut s = String::new();
    for b in bytes.as_ref() {
        write!(s, "{b:02x}").unwrap();
    }
    s
}
fn parse(path: &str) -> Trace {
    let content = fs::read_to_string(path).unwrap();
    let mut lines = content.lines();
    let size = |p: &[&str]| Size {
        cols: p[1].parse().unwrap(),
        rows: p[2].parse().unwrap(),
        cell_width: 8,
        cell_height: 16,
    };
    let point = |p: &[&str]| Point {
        col: p[0].parse().unwrap(),
        row: p[1].parse().unwrap(),
    };
    let initial = size(&lines.next().unwrap().split_whitespace().collect::<Vec<_>>());
    let steps = lines
        .map(|l| {
            let p: Vec<_> = l.split_whitespace().collect();
            let data = || {
                (0..p[1].len())
                    .step_by(2)
                    .map(|i| u8::from_str_radix(&p[1][i..i + 2], 16).unwrap())
                    .collect()
            };
            match p[0] {
                "data" => Step::Data(data()),
                "reset" => Step::Reset,
                "show" => Step::Show,
                "history" => Step::History,
                "resize" => Step::Resize(size(&p), point(&p[3..])),
                "copy" => Step::Copy(point(&p[1..]), point(&p[3..])),
                "find" => Step::Find(String::from_utf8(data()).unwrap()),
                "input" => Step::Input,
                "link" => Step::Link(point(&p[1..])),
                _ => panic!("invalid trace"),
            }
        })
        .collect();
    Trace {
        name: path.rsplit('/').next().unwrap().to_owned(),
        size: initial,
        steps,
    }
}

fn show(t: &mut Terminal, version: u64) {
    let mut first = -(t.history().unwrap() as i32);
    let f = t.read_rows(version, 0, 0).unwrap();
    let m = &f.modes;
    println!(
        "S {} {} {} {} {} {} {} {} {} {} {} {} {} {} {} {}",
        f.size.cols,
        f.size.rows,
        f.history,
        f.alternate,
        f.cursor.col,
        f.cursor.row,
        f.visible,
        [2, 0, 1, 0][f.shape as usize],
        f.pending_wrap,
        m.cursor_keys,
        m.keypad,
        m.mouse || m.button_motion || m.any_motion,
        m.alternate_scroll,
        m.paste,
        m.reverse,
        hex(f.colors.concat())
    );
    while first < i32::from(f.size.rows) {
        let count = (i32::from(f.size.rows) - first).min(64) as usize;
        let page = t.read_rows(version, first, count).unwrap();
        for row in page.rows {
            let mut s = format!("R {} {}", first, row.wrapped);
            for cell in row.cells {
                let w = match cell.width {
                    Width::Single => 1,
                    Width::Double => 2,
                    Width::Tail => 0,
                    Width::Padding => 3,
                };
                let style = cell.style;
                let flags = (style.flags & 0x7b)
                    | ((style.flags & 4) << 6)
                    | if style.flags & 0x700 != 0 { 4 } else { 0 }
                    | if style.protected { 128 } else { 0 };
                write!(
                    s,
                    " {}:{w}:{}:{}:{flags}",
                    if cell.text.is_empty() {
                        "20".to_owned()
                    } else {
                        hex(cell.text)
                    },
                    style.fg,
                    style.bg
                )
                .unwrap();
                if let Some(i) = cell.link_index {
                    println!("L {} {} {}", first, cell.col, hex(&page.links[i]));
                }
            }
            println!("{s}");
            first += 1;
        }
    }
}

fn events(c: &Change, block: usize) {
    for event in &c.events {
        let payload = match &event.effect {
            Effect::Reply(b) => format!("reply {}", hex(b)),
            Effect::Bell => "bell".into(),
            Effect::Title(s) => format!("title {}", hex(s)),
            Effect::Directory(s) => format!("directory {}", hex(s)),
            Effect::Notification(t, b) => format!(
                "notify {} {}",
                t.as_ref().map(hex).unwrap_or("-".into()),
                hex(b)
            ),
            Effect::Clipboard(s) => format!("clipboard {}", hex(s)),
            Effect::Reset => "reset".into(),
        };
        println!("E {block} {} {payload}", event.sequence);
    }
}

#[derive(Default)]
struct Times {
    bytes: u64,
    parse: u64,
    resize: u64,
    lifecycle: u64,
    export: u64,
}

fn run(traces: &[Trace], palette: &Palette, dump: bool, times: &mut Times) {
    for trace in traces {
        let start = Instant::now();
        let mut t = Terminal::new(trace.size, 2000).unwrap();
        t.set_palette(*palette).unwrap();
        times.lifecycle += start.elapsed().as_nanos() as u64;
        let mut block = 0;
        if dump {
            println!("T {}", trace.name);
        }
        for step in &trace.steps {
            let v = t.version();
            match step {
                Step::Data(data) => {
                    block += 1;
                    let start = Instant::now();
                    let change = t.feed_with_visibility(data, true).unwrap();
                    times.parse += start.elapsed().as_nanos() as u64;
                    times.bytes += data.len() as u64;
                    if dump {
                        events(&change, block);
                    }
                    black_box(change);
                }
                Step::Reset => {
                    let change = t.reset().unwrap();
                    if dump {
                        events(&change, block);
                    }
                }
                Step::Resize(size, p) => {
                    let start = Instant::now();
                    let change = t.resize(*size, Some(*p)).unwrap();
                    times.resize += start.elapsed().as_nanos() as u64;
                    if dump {
                        events(&change, block);
                        if let Some(a) = change.anchor {
                            println!("A {} {}", a.col, a.row);
                        } else {
                            println!("A -");
                        }
                    }
                }
                _ if !dump => {}
                Step::History => {
                    let (raw, epoch, shift) = t.history_probe().unwrap();
                    println!("H {block} {} {epoch} {shift}", t.history().unwrap());
                    eprintln!("raw {} {block} {raw}", trace.name);
                }
                Step::Show => {
                    println!("B {block}");
                    let start = Instant::now();
                    show(&mut t, v);
                    times.export += start.elapsed().as_nanos() as u64;
                }
                Step::Copy(a, b) => println!("C {}", hex(t.select(v, *a, *b).unwrap())),
                Step::Find(query) => {
                    let mut s = String::from("F");
                    for m in t.search(v, query).unwrap() {
                        s.push(' ');
                        for span in m {
                            write!(s, "{},{},{}/", span.row, span.start, span.end).unwrap();
                        }
                    }
                    println!("{s}");
                }
                Step::Link(p) => {
                    let f = t.read_rows(v, p.row, 1).unwrap();
                    println!(
                        "U {}",
                        f.rows[0].cells[p.col as usize]
                            .link_index
                            .map(|i| hex(&f.links[i]))
                            .unwrap_or("-".into())
                    );
                }
                Step::Input => {
                    for data in t.input_probe().unwrap() {
                        println!("I {}", hex(data));
                    }
                }
            }
        }
        let start = Instant::now();
        drop(t);
        times.lifecycle += start.elapsed().as_nanos() as u64;
    }
}
fn main() {
    let args: Vec<_> = env::args().collect();
    let read = Instant::now();
    let data = fs::read(&args[2]).unwrap();
    assert_eq!(data.len(), 259 * 3);
    let palette = std::array::from_fn(|n| data[n * 3..n * 3 + 3].try_into().unwrap());
    let traces: Vec<_> = args[3..].iter().map(|s| parse(s)).collect();
    let preload = read.elapsed().as_nanos();
    let mut times = Times::default();
    if args[1] == "dump" {
        run(&traces, &palette, true, &mut times);
        eprintln!("export_ns {}", times.export);
        return;
    }
    for _ in 0..80 {
        run(&traces, &palette, false, &mut times);
    }
    times = Times::default();
    let total = Instant::now();
    for _ in 0..250 {
        run(&traces, &palette, false, &mut times);
    }
    println!(
        "{} {} {} {} {} {}",
        times.bytes,
        times.parse,
        total.elapsed().as_nanos(),
        preload,
        times.resize,
        times.lifecycle
    );
}
