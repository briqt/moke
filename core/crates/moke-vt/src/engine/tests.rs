// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later
use super::{reference::*, *};
use crate::{Point, Size, Span};

pub(super) fn terminal(cols: u16, rows: u16) -> Terminal {
    with_history(cols, rows, 2000)
}
fn with_history(cols: u16, rows: u16, history: usize) -> Terminal {
    let size = Size {
        cols,
        rows,
        cell_width: 8,
        cell_height: 16,
    };
    Terminal::new(size, history).unwrap()
}

#[test]
fn translated_sources_match_full_after_random_scroll() {
    let mut a = with_history(20, 8, 200);
    let mut b = with_history(20, 8, 200);
    let mut previous = None;
    let mut rng = 7u32;
    let mut translated = 0;
    let mut evicted = 0;
    for i in 0..512 {
        rng = rng.wrapping_mul(1664525).wrapping_add(1013904223);
        let data = format!("{}{:08x}界\r\n", "\r\n".repeat((rng % 3) as usize), rng);
        a.feed(data.as_bytes()).unwrap();
        b.feed(data.as_bytes()).unwrap();
        let mut q = request(previous.as_ref().map_or(0, |p: &Image| p.stamp.frame_id));
        // Any window, some up to the oldest row, of another size every time.
        let depth = a.history().unwrap() as u32;
        let up = if i % 5 == 0 { depth } else { (rng >> 4) % (depth.min(24) + 1) };
        q.first_row = -(up as i32);
        q.extra_rows = (rng >> 12) % (up.min(24) + 1);
        let inc = receive(&mut a, q.clone(), previous.as_ref(), |_| {}).unwrap();
        q.base_id = 0;
        let full = receive(&mut b, q, None, |_| {}).unwrap();
        assert_eq!(inc.stamp, full.stamp);
        assert_eq!(inc.meta, full.meta);
        assert_eq!(inc.rows, full.rows, "step {i}");
        if let Some(old) = previous
            && inc.stamp.shift > old.stamp.shift
            && inc.reused > 0
        {
            translated += 1;
            evicted += u32::from(inc.meta.history == old.meta.history);
        }
        previous = Some(inc);
    }
    assert!(translated > 250 && evicted > 200, "{translated} {evicted}");
}

#[test]
fn a_window_ends_with_the_screen_and_starts_with_the_history() {
    let mut t = terminal(8, 3);
    t.feed(b"0\r\n1\r\n2\r\n3\r\n4\r\n5\r\n6").unwrap();
    let mut window = |first_row, extra_rows| {
        let request = VtFrameRequest {
            first_row,
            extra_rows,
            ..request(0)
        };
        let image = receive(&mut t, request, None, |_| {})?;
        assert_eq!(image.rows.len(), image.stamp.row_count as usize);
        let text = |row: &Row| row.cells[0].text.to_string();
        Ok::<_, Error>(image.rows.iter().map(|row| text(row)).collect::<String>())
    };
    assert_eq!(window(0, 0), Ok("456".into()));
    assert_eq!(window(-1, 1), Ok("3456".into()));
    assert_eq!(window(-4, 2), Ok("01234".into()));
    assert_eq!(window(-4, 4), Ok("0123456".into()));
    for (first, extra) in [(0, 1), (-1, 2), (-4, 5), (-5, 0), (1, 0), (-4, u32::MAX)] {
        assert_eq!(window(first, extra), Err(Error::Bounds));
    }
}

#[test]
fn a_window_keeps_to_its_rows_while_output_moves_them() {
    let mut t = with_history(8, 3, 9);
    let read = |t: &mut Terminal, first_row, shift, extra_rows| {
        let request = VtFrameRequest {
            first_row,
            shift,
            extra_rows,
            ..request(0)
        };
        let image = receive(t, request, None, |_| {})?;
        let text = |row: &Row| row.cells[0].text.to_string();
        let rows = image.rows.iter().map(|row| text(row)).collect::<String>();
        Ok::<_, Error>((image.stamp.first_row, rows))
    };
    t.feed(b"a\r\nb\r\nc\r\nd\r\ne\r\nf").unwrap();
    let then = draw(&mut t, None).stamp.shift;
    let seen = Ok((-2, "bcde".into()));
    assert_eq!(read(&mut t, -2, Some(then), 1), seen);
    t.feed(b"\r\ng\r\nh").unwrap();
    assert_eq!(read(&mut t, -2, Some(then), 1), Ok((-4, "bcde".into())));
    assert_eq!(read(&mut t, -2, None, 1), Ok((-2, "defg".into())));
    // The history is full now, and its oldest rows are gone.
    t.feed(b"\r\ni\r\nj\r\nk\r\nl").unwrap();
    assert_eq!(read(&mut t, -2, Some(then), 1), Ok((-6, "defg".into())));
    assert_eq!(read(&mut t, -2, None, 0), Ok((-2, "hij".into())));
}

fn point(row: i32, col: u16) -> Point {
    Point { row, col }
}
fn compare_full(t: &mut Terminal, previous: &Image) -> Image {
    let delta = draw(t, Some(previous));
    let full = draw(t, None);
    assert_eq!(delta.meta, full.meta);
    assert_eq!(delta.rows, full.rows);
    full
}

#[test]
fn corruption_does_not_publish_or_chain_old_tables() {
    let mut t = terminal(8, 4);
    t.feed(b"\x1b]8;;https://a.example\x07a\x1b]8;;\x07\r\nb")
        .unwrap();
    let first = draw(&mut t, None);
    let id = first.stamp.frame_id;
    t.feed(b"\r\x1b]8;;https://b.example\x07b\x1b]8;;\x07")
        .unwrap();
    let mut attempts = 0;
    let second = receive(&mut t, request(id), Some(&first), |parts| {
        attempts += 1;
        if attempts == 1 {
            parts[0][0] = 0;
        } else {
            assert_eq!(&parts[0][24..32], &[0; 8]);
        }
    })
    .unwrap();
    assert_eq!(attempts, 2);
    assert_eq!(
        second.rows[0].cells[0].link.as_deref(),
        Some("https://a.example")
    );
    assert_eq!(
        second.rows[1].cells[0].link.as_deref(),
        Some("https://b.example")
    );
    let mut attempts = 0;
    assert!(
        receive(
            &mut t,
            request(second.stamp.frame_id),
            Some(&second),
            |parts| {
                attempts += 1;
                parts[0].pop();
            }
        )
        .is_err()
    );
    assert_eq!(attempts, 2);
    assert_eq!(t.frames.published.as_ref().unwrap().stamp, second.stamp);
    let recovered = draw(&mut t, Some(&second));
    assert_eq!(recovered.reused, 0);
    let mut parts = collect(&mut t, request(recovered.stamp.frame_id)).unwrap();
    let end = parts[0].len();
    parts[0][end - 4..].copy_from_slice(&0i32.to_le_bytes());
    assert!(decode(&parts, Some(&recovered)).is_err());
    let full = receive(&mut t, request(id), Some(&first), |_| {}).unwrap();
    assert_eq!(full.reused, 0);
    let mut all = collect(&mut t, request(0)).unwrap();
    for i in 0..all[0].len() {
        assert!(decode(&[all[0][..i].to_vec()], None).is_err());
    }
    all[0][4..8].copy_from_slice(&u32::MAX.to_le_bytes());
    assert!(decode(&all, None).is_err());
}

#[test]
fn atomic_parts_identity_and_limits() {
    let mut t = terminal(8, 260);
    let old = draw(&mut t, None);
    let q = request(old.stamp.frame_id);
    let first = t.frame_part(q.clone()).unwrap();
    assert_eq!(u32::from_le_bytes(first[12..16].try_into().unwrap()), 2);
    let partial = t.frames.candidate.as_ref().unwrap().snapshot.stamp.clone();
    assert_eq!(t.publish_frame(partial), Err(Error::Stale));
    assert_eq!(t.frames.published.as_ref().unwrap().stamp, old.stamp);
    let mut parts = collect(&mut t, q.clone()).unwrap();
    assert_eq!(decode(&parts, None).unwrap().reused, 0);
    parts[1][40] ^= 1;
    assert!(decode(&parts, None).is_err());
    let mut bad = t.frames.candidate.as_ref().unwrap().snapshot.stamp.clone();
    bad.text_version += 1;
    assert_eq!(t.publish_frame(bad), Err(Error::Stale));
    let done = draw(&mut t, Some(&old));
    assert_eq!(done.reused, 0);
    let mut bad = q.clone();
    bad.session_id = "other".into();
    assert_eq!(t.frame_part(bad), Err(Error::Stale));
    let mut bad = q.clone();
    bad.session_id = "x".repeat(4097);
    assert_eq!(t.frame_part(bad), Err(Error::Limit));
    t.frame_part(q.clone()).unwrap();
    let id = t.frames.candidate.as_ref().unwrap().snapshot.stamp.frame_id;
    t.feed(b"x").unwrap();
    assert_eq!(
        t.frame_part(VtFrameRequest {
            part: 1,
            pending_id: id,
            ..q.clone()
        }),
        Err(Error::Stale)
    );
    t.detach_view(1).unwrap();
    assert_eq!(t.frame_part(q.clone()), Err(Error::Stale));
    let rebound = receive(
        &mut t,
        VtFrameRequest { binding: 2, ..q },
        Some(&done),
        |_| {},
    )
    .unwrap();
    assert_eq!(rebound.reused, 0);
    t.close().unwrap();
    assert_eq!(t.frame_part(request(0)), Err(Error::Closed));
}

#[test]
fn overlays_cursor_phases_and_wide_tail() {
    let mut t = terminal(12, 4);
    t.feed("\x1b[2;31;44m界ab ab\x1b[1;2H".as_bytes()).unwrap();
    let first = draw(&mut t, None);
    let c = &first.rows[0].cells;
    assert_eq!((c[0].width, c[1].width), (2, 0));
    assert_eq!(c[0].colors, c[1].colors);
    assert_eq!(c[0].colors[3], first.meta.palette[1]);
    assert_eq!(c[0].colors[1], first.meta.palette[4]);
    let s = t
        .update_overlay(&first.stamp, Overlay::Select(point(0, 1), point(0, 1)))
        .unwrap();
    assert_eq!((s.start, s.end), (Some(point(0, 0)), Some(point(0, 1))));
    let selected = draw(&mut t, Some(&first));
    assert_eq!(selected.reused, 3);
    assert_eq!(selected.stamp.text_version, first.stamp.text_version);
    assert!(selected.stamp.view_revision > first.stamp.view_revision);
    assert_eq!(t.copy_selection(&selected.stamp).unwrap(), "界");
    assert_eq!(
        selected.rows[0].cells[0].colors[1],
        selected.rows[0].cells[0].colors[3]
    );
    assert_eq!(t.copy_selection(&first.stamp), Err(Error::Stale));
    let search = t
        .find_text(&selected.stamp, 1, Find::Start("ab".into()))
        .unwrap();
    assert_eq!((search.count, search.focused), (2, Some(1)));
    let found = draw(&mut t, Some(&selected));
    assert_eq!(found.rows[0].cells[2].marks, 2);
    assert_eq!(found.rows[0].cells[5].colors[0], 0xff141516);
    t.find_text(&found.stamp, 1, Find::Step(true)).unwrap();
    let next = draw(&mut t, Some(&found));
    assert_eq!(next.rows[0].cells[2].marks, 4);
    let suppressed = t
        .update_overlay(
            &next.stamp,
            Overlay::Entity {
                spans: vec![Span {
                    row: 0,
                    start: 2,
                    end: 4,
                }],
                tap: true,
            },
        )
        .unwrap();
    assert_eq!(suppressed.start, Some(point(0, 0)));
    let active = draw(&mut t, Some(&next));
    t.update_overlay(&active.stamp, Overlay::Clear).unwrap();
    let next = draw(&mut t, Some(&active));
    t.update_overlay(
        &next.stamp,
        Overlay::Entity {
            spans: vec![Span {
                row: 0,
                start: 2,
                end: 4,
            }],
            tap: true,
        },
    )
    .unwrap();
    let tap = draw(&mut t, Some(&next));
    assert_eq!(tap.rows[0].cells[2].marks, 12);
    assert_eq!(tap.rows[0].cells[2].colors[0], tap.meta.palette[4]);
    assert!(matches!(
        t.find_text(&tap.stamp, 2, Find::Step(true)),
        Err(Error::Stale)
    ));
    assert!(matches!(
        t.update_overlay(&tap.stamp, Overlay::Select(point(0, 0), point(0, 12))),
        Err(Error::Bounds)
    ));
}

#[test]
fn primitives_styles_and_borrowing() {
    let mut t = terminal(20, 4);
    t.feed("\u{e100} \u{2500}╭╱█░▟\u{e0b7}\x1b[1;2H".as_bytes())
        .unwrap();
    let a = draw(&mut t, None);
    let cells = &a.rows[0].cells;
    assert_eq!(cells[0].borrow, 1);
    for cell in &cells[2..9] {
        assert_eq!(cell.graphic, [8, 0, 0]);
        assert!(!cell.symbol && cell.borrow == 0);
    }
    t.feed(b"\x1b[?25l").unwrap();
    let b = draw(&mut t, Some(&a));
    assert_eq!(b.rows[0].cells[0].borrow, 3);
    t.update_overlay(&b.stamp, Overlay::Select(point(0, 1), point(0, 1)))
        .unwrap();
    let s = draw(&mut t, Some(&b));
    assert_eq!(s.rows[0].cells[0].borrow, 0);
    // Selecting the icon itself forbids borrowing as well.
    t.update_overlay(&s.stamp, Overlay::Select(point(0, 0), point(0, 0)))
        .unwrap();
    let own = draw(&mut t, Some(&s));
    assert_eq!(own.rows[0].cells[0].borrow, 0);
    t.feed(b"\x1b[2;1H\x1b[3;4;5;8;9;31mX\x1b[0;7mY").unwrap();
    let painted = draw(&mut t, Some(&own));
    let cell = &painted.rows[1].cells[0];
    assert_eq!((cell.flags, cell.line), (31, 1));
    assert_eq!(cell.colors[0], painted.meta.palette[9]);
    t.feed(b"\x1b[?5h").unwrap();
    let inv = draw(&mut t, Some(&painted));
    assert_eq!(inv.reused, 0);
    assert_eq!(inv.rows[1].cells[1].colors[0], inv.meta.palette[256]);
    let mut palette = t.read_rows(t.version(), 0, 0).unwrap().colors;
    palette[9] = [0xab, 0xcd, 0xef];
    t.set_palette(palette).unwrap();
    let colored = draw(&mut t, Some(&inv));
    assert_eq!(colored.stamp.text_version, inv.stamp.text_version);
    assert_eq!(colored.reused, 0);
    assert_eq!(colored.rows[1].cells[0].colors[1], 0xffabcdef);
}

#[test]
fn a_frame_tells_how_a_console_host_leaves_a_lower_screen() {
    let mut t = terminal(10, 4);
    t.set_console(true).unwrap();
    assert_eq!(draw(&mut t, None).meta.flags & 32, 32);
}

#[test]
fn modes_are_effective_even_for_transient_changes() {
    let mut t = terminal(10, 4);
    let a = draw(&mut t, None);
    // The mouse counts by what it is, all else that input depends on by each change.
    t.feed(b"\x1b[?1002h\x1b[?1000l").unwrap();
    let b = draw(&mut t, Some(&a));
    assert_eq!(b.meta.flags & (8 | 32), 0);
    assert_eq!(b.meta.revisions[2], a.meta.revisions[2]);
    t.feed(b"\x1b[?1h\x1b[?1l").unwrap();
    let b = draw(&mut t, Some(&b));
    assert_ne!(b.meta.revisions[2], a.meta.revisions[2]);
    t.feed(b"\x1b[?1049h\x1b[?1049l").unwrap();
    let c = draw(&mut t, Some(&b));
    assert_eq!(c.reused, 0);
    assert!(c.stamp.layout_epoch > b.stamp.layout_epoch);
    t.feed(b"\x1b[?2004h").unwrap();
    let d = draw(&mut t, Some(&c));
    assert_eq!(c.meta.revisions[2], d.meta.revisions[2]);
    assert!(d.meta.revisions[3] > c.meta.revisions[3]);
}

#[test]
fn random_delta_matches_independent_full_frames() {
    let mut t = terminal(31, 7);
    let mut image = draw(&mut t, None);
    let mut rng = 314159u32;
    for i in 0..2000 {
        rng = rng.wrapping_mul(1664525).wrapping_add(1013904223);
        let x = (rng % 28) as u16;
        match rng >> 28 {
            0 => {
                t.feed(b"\x1b[?1049h").unwrap();
            }
            1 => {
                t.feed(b"\x1b[?1049l").unwrap();
            }
            2 => {
                t.feed(b"\x1b[?5h").unwrap();
            }
            3 => {
                t.feed(b"\x1b[?5l").unwrap();
            }
            4 => {
                t.feed(format!("\x1b]4;2;#{:06x}\x07", rng & 0xffffff).as_bytes())
                    .unwrap();
            }
            5 => {
                t.update_overlay(&image.stamp, Overlay::Select(point(0, x), point(0, x + 2)))
                    .unwrap();
            }
            6 => {
                t.update_overlay(&image.stamp, Overlay::Clear).unwrap();
            }
            7 => {
                t.find_text(&image.stamp, i + 1, Find::Start("a".into()))
                    .unwrap();
            }
            8 => {
                t.feed(format!("\x1b]8;;urn:{i}\x07a\x1b]8;;\x07").as_bytes())
                    .unwrap();
            }
            9 => {
                let _dropped = collect(&mut t, request(image.stamp.frame_id)).unwrap();
            }
            10 => {
                t.feed(format!("\x1b[{};{}H", 1 + rng % 7, x + 1).as_bytes())
                    .unwrap();
            }
            11 => {
                t.feed(b"\r\n").unwrap();
            }
            12 => {
                t.feed("界🦀e\u{301}".as_bytes()).unwrap();
            }
            13 => {
                t.feed(b"\x1b[2K\x1b[1;2;4;33m").unwrap();
            }
            _ => {
                t.feed(format!("a{rng:08x}").as_bytes()).unwrap();
            }
        }
        image = compare_full(&mut t, &image);
    }
}

#[test]
#[ignore = "host CPU and bytes, release build only"]
fn frame_costs() {
    use std::{hint::black_box, time::Instant};
    for case in ["steady", "scroll", "history", "full"] {
        let mut results = [vec![], vec![]];
        for round in 0..5 {
            for index in 0..2 {
                let vtf = (round + index) % 2 == 1;
                let mut vt = terminal(80, 24);
                for i in 0..2048 {
                    vt.feed(format!("row {i:04}  \x1b[31mcolored\x1b[0m 界  \r\n").as_bytes())
                        .unwrap();
                }
                let mut version = None;
                let mut q = request(0);
                let mut ns = 0u128;
                let mut bytes = 0usize;
                let mut reused = 0;
                for i in 0..550 {
                    if case == "scroll" {
                        vt.feed(format!("next {i:04} 界\r\n").as_bytes()).unwrap();
                    }
                    q.first_row = if case == "history" { -100 - i % 100 } else { 0 };
                    let req = q.clone();
                    let start = Instant::now();
                    let len = if vtf {
                        let part = black_box(vt.frame_part(req).unwrap());
                        assert_eq!(u32::from_le_bytes(part[12..16].try_into().unwrap()), 1);
                        let candidate = &vt.frames.candidate.as_ref().unwrap().snapshot;
                        let stamp = candidate.stamp.clone();
                        if i >= 50 {
                            reused += candidate
                                .rows
                                .iter()
                                .filter(|row| row.source.is_some())
                                .count();
                        }
                        if case != "full" {
                            q.base_id = stamp.frame_id;
                        }
                        vt.publish_frame(stamp).unwrap();
                        part.len()
                    } else {
                        let data = black_box(
                            vt.packed_rows(vt.version(), q.first_row, 24, version)
                                .unwrap(),
                        );
                        if case != "full" {
                            version = Some(vt.version())
                        }
                        data.len()
                    };
                    if i >= 50 {
                        ns += start.elapsed().as_nanos();
                        bytes += len;
                    }
                }
                println!(
                    "sample {case} {round} {vtf} {} {} {reused}",
                    ns / 500,
                    bytes / 500
                );
                results[vtf as usize].push((ns / 500, bytes / 500));
            }
        }
        for samples in &mut results {
            samples.sort_unstable();
        }
        println!(
            "{case} VTW1 {:?} VTF1 {:?} (median ns, bytes)",
            results[0][2], results[1][2]
        );
    }
}

#[test]
fn paged_search_preserves_history_progress_and_rejects_late_queries() {
    let mut t = terminal(12, 5);
    for _ in 0..400 {
        t.feed(b"abc\r\n").unwrap();
    }
    let mut image = draw(&mut t, None);
    let mut status = t
        .find_text(&image.stamp, 3, Find::Start("abc".into()))
        .unwrap();
    assert!(!status.complete);
    for _ in 0..6 {
        if status.complete {
            break;
        }
        t.feed(b"abc\r\n").unwrap();
        image = draw(&mut t, Some(&image));
        status = t.find_text(&image.stamp, 3, Find::Continue).unwrap();
    }
    assert!(status.complete);
    assert_eq!(
        status.count as usize,
        t.search(t.version(), "abc").unwrap().len()
    );
    image = draw(&mut t, Some(&image));
    assert!(matches!(
        t.find_text(&image.stamp, 2, Find::Start("old".into())),
        Err(Error::Stale)
    ));
    let mut req = request(0);
    req.first_row = -10;
    req.extra_rows = 1;
    let history = receive(&mut t, req, None, |_| {}).unwrap();
    assert_eq!(history.stamp.row_count, 6);
    assert_eq!(history.rows[0].cells[0].marks, 2);
}

#[test]
fn passive_link_table_and_non_contiguous_copy() {
    let mut t = terminal(16, 4);
    t.feed(b"\x1b]8;;urn:a\x07left\x1b]8;;\x07  xx\r\nright")
        .unwrap();
    let a = draw(&mut t, None);
    t.feed(b"\r\x1b]8;;urn:b\x07right\x1b]8;;\x07").unwrap();
    let b = draw(&mut t, Some(&a));
    assert!(Arc::ptr_eq(&a.rows[0], &b.rows[0]));
    assert_eq!(b.rows[0].cells[0].link.as_deref(), Some("urn:a"));
    assert_eq!(b.rows[1].cells[0].link.as_deref(), Some("urn:b"));
    t.update_overlay(
        &b.stamp,
        Overlay::Entity {
            spans: vec![
                Span {
                    row: 0,
                    start: 0,
                    end: 4,
                },
                Span {
                    row: 1,
                    start: 0,
                    end: 5,
                },
            ],
            tap: false,
        },
    )
    .unwrap();
    let c = draw(&mut t, Some(&b));
    assert_eq!(t.copy_selection(&c.stamp).unwrap(), "leftright");
    assert_eq!(c.rows[0].cells[5].marks, 0);
}

#[test]
fn detached_candidate_cannot_return_and_repaint_cannot_split_selection() {
    let mut t = terminal(8, 4);
    let _ = collect(&mut t, request(0)).unwrap();
    t.detach_view(1).unwrap();
    assert!(matches!(t.frame_part(request(0)), Err(Error::Stale)));
    let mut q = request(0);
    q.binding = 2;
    t.feed(b"ab").unwrap();
    let a = receive(&mut t, q.clone(), None, |_| {}).unwrap();
    t.update_overlay(&a.stamp, Overlay::Select(point(0, 1), point(0, 1)))
        .unwrap();
    let b = receive(&mut t, q.clone(), None, |_| {}).unwrap();
    assert_eq!(t.copy_selection(&b.stamp).unwrap(), "b");
    t.feed("\r界".as_bytes()).unwrap();
    let c = receive(&mut t, q, None, |_| {}).unwrap();
    assert!(matches!(t.copy_selection(&c.stamp), Err(Error::Stale)));
}

#[test]
fn combination_flags_keep_phase_and_overlay_order() {
    use crate::Style;
    let mut palette = [0xff010203; 259];
    palette[1] = 0xff306090;
    palette[2] = 0xffc06030;
    for mask in 0..32 {
        let reverse = mask & 1 != 0;
        let inverse = mask & 2 != 0;
        let selected = mask & 4 != 0;
        let focus = mask & 8 != 0;
        let block = mask & 16 != 0;
        let brush = paint::Brush {
            palette: &palette,
            reverse,
            cursor: None,
        };
        let style = Style {
            fg: 1,
            bg: 2,
            underline: -1,
            flags: 4 | if inverse { 16 } else { 0 },
            protected: false,
        };
        let p = brush.resolve(style, selected, focus, block, -1);
        for on in [false, true] {
            let cursor = on && block;
            let swap = (reverse || selected || cursor) != inverse;
            let fg = if focus && !selected && !cursor {
                0xff141516
            } else if focus {
                palette[if swap { 2 } else { 1 }]
            } else if swap {
                0xff804020
            } else {
                0xff204060
            };
            let off = usize::from(on) * 2;
            assert_eq!(
                p.colors[off..off + 2],
                [fg, palette[if swap { 1 } else { 2 }]]
            );
        }
    }
}

#[test]
fn search_survives_output_and_refresh_until_evicted() {
    let mut t = Terminal::new(terminal(8, 3).size, 4).unwrap();
    t.feed(b"a\r\na").unwrap();
    let first = draw(&mut t, None);
    t.find_text(&first.stamp, 1, Find::Start("a".into()))
        .unwrap();
    t.feed(b"b").unwrap();
    let next = draw(&mut t, Some(&first));
    assert!(t.frames.overlays.refresh_needed);
    assert_eq!(next.rows[0].cells[0].marks, 2);
    assert_eq!(next.rows[1].cells[0].marks, 4);
    t.feed(b"\r\na\r\n").unwrap();
    let moved = draw(&mut t, Some(&next));
    assert_eq!(moved.rows[0].cells[0].marks, 4);
    let status = t
        .find_text(&moved.stamp, 2, Find::Start("a".into()))
        .unwrap();
    assert_eq!(
        (status.focused, status.count, status.target),
        (Some(1), 3, Some(point(0, 0)))
    );
    t.feed(b"\r\n").unwrap();
    let older = draw(&mut t, None);
    let status = t
        .find_text(&older.stamp, 3, Find::Start("a".into()))
        .unwrap();
    assert_eq!(
        (status.focused, status.count, status.target),
        (Some(0), 2, Some(point(-1, 0)))
    );
    t.feed(b"\r\n\r\n").unwrap();
    let last = draw(&mut t, None);
    assert!(
        last.rows
            .iter()
            .flat_map(|r| &r.cells)
            .all(|c| c.marks == 0)
    );
    assert!(t.frames.overlays.marks(-1).is_empty());
}

#[test]
fn reuse_beyond_the_screen_and_phase_underline() {
    let mut t = terminal(8, 3);
    t.feed(b"\r\n\r\n\r\n\x1b[4mA\r\x1b[?12h").unwrap();
    let mut q = request(0);
    q.first_row = -1;
    q.extra_rows = 1;
    let first = receive(&mut t, q.clone(), None, |_| {}).unwrap();
    q.base_id = first.stamp.frame_id;
    let inc = receive(&mut t, q.clone(), Some(&first), |_| {}).unwrap();
    q.base_id = 0;
    let full = receive(&mut t, q, None, |_| {}).unwrap();
    assert_eq!(inc.rows, full.rows);
    assert_eq!(inc.reused, 4);
    assert_eq!(inc.meta.flags & 2, 0);
    let cell = &inc.rows[3].cells[0];
    assert_eq!(cell.line_color, [cell.colors[0], cell.colors[2]]);
    assert_ne!(cell.colors[0], cell.colors[2]);
}

#[test]
fn explicit_link_fixtures() {
    fn unhex(s: &str) -> Vec<u8> {
        s.as_bytes()
            .as_chunks::<2>()
            .0
            .iter()
            .map(|b| u8::from_str_radix(std::str::from_utf8(b).unwrap(), 16).unwrap())
            .collect()
    }
    let mut count = 0;
    for line in include_str!("../../../../../scripts/vt-review/golden/links.tsv")
        .lines()
        .skip(1)
    {
        let p: Vec<_> = line.split('\t').collect();
        for size in [1, 9, usize::MAX] {
            let mut t = terminal(32, 4);
            for chunk in unhex(p[1]).chunks(size) {
                t.feed(chunk).unwrap();
            }
            let image = draw(&mut t, None);
            let view = t.recognition_window(&image.stamp, point(0, 0)).unwrap();
            let target = view.rows[0].cells[0]
                .link_index
                .map(|i| std::str::from_utf8(&view.links[i]).unwrap_or_default());
            let expected = match p[3] {
                "none" => None,
                "unavailable" => Some(String::new()),
                "complete" => Some(String::from_utf8(unhex(p[4])).unwrap()),
                _ => panic!(),
            };
            assert_eq!(target, expected.as_deref(), "{}", p[0]);
            assert_eq!(image.rows[0].cells[0].link.as_deref(), target);
            assert_eq!(
                t.visible_text(&image.stamp).unwrap().trim_end().as_bytes(),
                unhex(p[2])
            );
        }
        count += 1;
    }
    assert_eq!(count, 7);
}

fn feed_event(t: &mut Terminal, data: &[u8], visible: bool, visibility_epoch: i64) -> EngineUpdate {
    t.apply_mutation(
        "test".into(),
        Mutation::Feed {
            bytes: data.to_vec(),
            visible,
            visibility_epoch,
        },
    )
    .unwrap()
}

#[test]
fn a_request_for_focus_stands_until_it_is_taken_back() {
    let mut t = with_history(20, 5, 10);
    // What is fed, and the request that stands then.
    for (i, (fed, request)) in [
        ("$ \x1b[?2004h", 0),
        ("\x1b[?2004l\r\n\x1b[?2004h\x1b[?1004h", 1),
        // Some set their modes again with the first key after a while.
        ("\x1b[?2004h", 1),
        ("\x1b[?1049h\x1b[?1000h\x1b[?1006h", 1),
        ("\x1b[?2004h\x1b[?1000h\x1b[?1006h", 1),
        ("\x1b[?1004h", 1),
        ("\x1b[?1004l\x1b[?1004h", 2),
        ("\x1b[?2004l\x1b[?1004l\x1b[?1049l", 0),
        ("\r\n$ \x1b[?2004h", 0),
        ("\x1b[?1004h", 3),
        ("\x1bc", 0),
        ("\x1b[?1004h", 4),
    ]
    .into_iter()
    .enumerate()
    {
        let update = feed_event(&mut t, fed.as_bytes(), false, 1);
        assert_eq!(update.focus_request, request, "{i}: {fed:?}");
    }
}

#[test]
fn what_programs_say_of_themselves_arrives_in_order_however_it_is_split() {
    use crate::status::ProgramSignal::*;
    let stream = b"\x1b]7501;state=working:app=tool-a\x1b\\text\x1b]9;4;1;40\x07\x1b[?1004h\x1b[?1049h\x1bc\
        \x1b]7501;state=done:msg=\xff\x07\x1b]7501;state=done:id=a\x07\x1b[!p\x1b]133;A;k=i\x07\
        \x1b]133;D;0\x07\x1b]133;AB\x07\x1b]9;40;1\x07\
        \x1b[?1000h\x1b]7501;state=clear:id=a\x1b\\\x1b[?1000l";
    for size in [1, 7, stream.len()] {
        let mut t = with_history(20, 5, 10);
        let mut heard = Vec::new();
        for part in stream.chunks(size) {
            let update = feed_event(&mut t, part, false, 1);
            assert!(update.events.iter().all(|e| !matches!(e.effect, EngineEffect::Notification(..))));
            heard.extend(update.programs);
        }
        assert!(
            matches!(&heard[..], [Report(root, _), Percent(Some(40)), Holds(true), Holds(false), Reset, Report(id, _),
                Prompt, Holds(true), Clear(gone), Holds(false)]
                if root.is_empty() && id == "a" && gone == "a"),
            "{size}: {heard:?}"
        );
    }
    let mut t = with_history(20, 5, 10);
    assert_eq!(t.apply_mutation("test".into(), Mutation::Reset).unwrap().programs, [Reset]);
}

/// The one that asks sends both, and takes the first answer.
#[test]
fn a_program_learns_that_reports_are_read_before_what_the_terminal_is() {
    let mut t = with_history(20, 5, 10);
    let update = feed_event(&mut t, b"\x1b]7501;?\x07\x1b[c\x1b]7501;?;x\x07", false, 1);
    assert!(update.programs.is_empty());
    let replies: Vec<_> = update.events.into_iter().map(|e| e.effect).collect();
    let [EngineEffect::Reply(first), EngineEffect::Reply(second)] = &replies[..] else {
        panic!("{replies:?}")
    };
    assert_eq!(first, b"\x1b]7501;?\x1b\\");
    assert!(second.starts_with(b"\x1b[?"));
}

/// Only a program that clears the history takes rows away. Output that fills
/// it, also in one piece, and other sizes leave what was drawn as it was.
#[test]
fn a_cleared_history_is_told_from_one_that_moved() {
    let lines = |n: usize| "text\r\n".repeat(n);
    let feed = |t: &mut Terminal, text: &str| feed_event(t, text.as_bytes(), true, 1);
    let size = |cols, rows| Size {
        cols,
        rows,
        cell_width: 0,
        cell_height: 0,
    };
    for total in [24, 2000] {
        let mut t = Terminal::new(size(12, 4), total).unwrap();
        for count in [1, 3, 60, 3000, 700, 9000] {
            assert_eq!(feed(&mut t, &lines(count)).cleared, 0, "{total} {count}");
        }
        assert_eq!(feed(&mut t, &"\n".repeat(12_000)).cleared, 0);
        for rows in [9, 3, 4] {
            let next = Mutation::Resize {
                size: size(12 + rows, rows),
                anchor: None,
            };
            assert_eq!(t.apply_mutation("test".into(), next).unwrap().cleared, 0);
        }
        assert_eq!(feed(&mut t, "\x1b[2J\x1b[H\x1b[?1049h\x1b[3J").cleared, 0);
        assert_eq!(feed(&mut t, "\x1b[?1049l").cleared, 0);
        let depth = t.history().unwrap();
        assert_eq!(depth, total - 4);
        // Alone, before output that fills it again, and after some of its own.
        for text in [
            "\x1b[3J".to_owned(),
            format!("\x1b[3J{}", lines(15)),
            format!("\x1b[H\x1b[2J\x1b[3J{}", lines(20)),
            format!("{}\x1b[3J", lines(9)),
            format!("\x1b[3J{}", "\n".repeat(2100)),
        ] {
            // The sequence may come in pieces as well.
            for at in [0, 1, text.find("3J").unwrap(), text.find("3J").unwrap() + 1] {
                let before = feed(&mut t, &lines(8));
                feed(&mut t, &text[..at]);
                let u = feed(&mut t, &text[at..]);
                assert!(before.cleared < u.cleared, "{total} {at} {text:?}");
                assert_eq!(u.cleared, u.text_version);
                assert_eq!(feed(&mut t, &lines(3)).cleared, u.cleared);
            }
        }
        // Nothing was there to clear.
        feed(&mut t, "\x1b[H\x1b[2J\x1b[3J");
        let u = feed(&mut t, "");
        assert_eq!(feed(&mut t, "\x1b[3J").cleared, u.cleared);
    }
}

#[test]
fn clipboard_requires_continuous_ownership() {
    let bytes = b"\x1b]52;c;YQ==\x1b\\";
    for split in 1..bytes.len() {
        for changed in [false, true] {
            let mut t = terminal(12, 3);
            let epoch = 5 + i64::from(changed);
            assert!(
                feed_event(&mut t, &bytes[..split], true, 5)
                    .events
                    .is_empty()
            );
            let u = feed_event(&mut t, &bytes[split..], true, epoch);
            if changed {
                assert!(u.events.is_empty(), "{split}");
                continue;
            }
            assert_eq!(
                u.events[0].effect,
                EngineEffect::Clipboard {
                    text: "a".into(),
                    session_id: "test".into(),
                    visibility_epoch: 5
                }
            );
            assert!(t.clipboard_current("test", 5, true).unwrap());
            assert!(!t.clipboard_current("test", 6, true).unwrap());
            assert!(!t.clipboard_current("other", 5, true).unwrap());
            assert!(!t.clipboard_current("test", 5, false).unwrap());
            feed_event(&mut t, b"", false, 6);
            assert!(!t.clipboard_current("test", 5, true).unwrap());
        }
    }
    let mut t = terminal(16, 4);
    let s = draw(&mut t, None);
    feed_event(&mut t, &bytes[..4], true, 1);
    t.detach_view(s.stamp.binding).unwrap();
    assert!(feed_event(&mut t, &bytes[4..], true, 2).events.is_empty());
    assert!(matches!(
        t.apply_mutation("other".into(), Mutation::Eof),
        Err(Error::Stale)
    ));
}

#[test]
fn local_reset_once_and_read_after_eof() {
    let size = Size {
        cols: 12,
        rows: 3,
        cell_width: 0,
        cell_height: 0,
    };
    let mut t = Terminal::new(size, 6).unwrap();
    assert_eq!((t.size.cell_width, t.size.cell_height), (1, 1));
    let u = feed_event(
        &mut t,
        b"first\r\nsecond\r\nthird\r\nlast\x1b[?1002;1006;2004;5h",
        false,
        0,
    );
    let reset = t.apply_mutation("test".into(), Mutation::Reset).unwrap();
    assert_ne!(reset.input_generation, u.input_generation);
    assert_eq!(reset.encoding_revision, u.encoding_revision + 1);
    assert_eq!(reset.events.len(), 2);
    assert_eq!(
        reset.events[0].effect,
        EngineEffect::Reset(VtResetKind::Local)
    );
    assert!(matches!(reset.events[1].effect, EngineEffect::Color { .. }));
    let end = feed_event(
        &mut t,
        b"\x1b]777;notify;t;b\x07\x07\x1b[6n\x1b]52;c;YQ==",
        true,
        1,
    );
    assert!(matches!(
        end.events.as_slice(),
        [
            EngineEvent {
                effect: EngineEffect::Notification(..),
                ..
            },
            EngineEvent {
                effect: EngineEffect::Bell,
                ..
            },
            EngineEvent {
                effect: EngineEffect::Reply(_),
                ..
            }
        ]
    ));
    for _ in 0..2 {
        let eof = t.apply_mutation("test".into(), Mutation::Eof).unwrap();
        assert!(eof.eof && eof.events.is_empty());
    }
    assert!(matches!(t.feed(b"x"), Err(Error::Closed)));
    assert_eq!(
        t.encode_input(
            0,
            VtInput::Paste {
                text: String::new()
            }
        ),
        Err(Error::Closed)
    );
    let mut q = request(0);
    q.first_row = -1;
    let image = receive(&mut t, q, None, |_| {}).unwrap();
    assert_eq!(image.meta.revisions[0], end.events[2].sequence);
    assert_eq!(
        t.visible_text(&image.stamp).unwrap(),
        "first\nsecond\nthird"
    );
    assert_eq!(
        t.scroll_route(
            &image.stamp,
            end.input_generation,
            VtScrollMode::Wheel,
            false,
            true
        )
        .unwrap(),
        VtScrollRoute::Ignore
    );
    assert_eq!(
        t.scroll_route(
            &image.stamp,
            end.input_generation,
            VtScrollMode::Smart,
            false,
            false
        )
        .unwrap(),
        VtScrollRoute::Local
    );
    assert!(matches!(
        t.recognition_window(&image.stamp, point(2, 0)),
        Err(Error::Bounds)
    ));
    t.close().unwrap();
    t.close().unwrap();
    assert!(matches!(t.visible_text(&image.stamp), Err(Error::Closed)));
    let mut t = terminal(12, 3);
    feed_event(&mut t, b"x", true, 1);
    t.close().unwrap();
    t.close().unwrap();
}

#[test]
fn directory_keeps_primary_shift_across_roundtrip_and_history_cap() {
    for split in [1, 4, 4096] {
        let mut t = Terminal::new(terminal(12, 3).size, 5).unwrap();
        let mut bytes = b"\r\n".repeat(20);
        bytes.extend(b"\x1b]7;one\x07\x1b[?1049h\x1b]7;two\x07\x1b[?1049l\r\n\x1b]7;three\x07\x1b]7;\xff\x07");
        let mut dirs = Vec::new();
        for data in bytes.chunks(split) {
            for event in feed_event(&mut t, data, false, 0).events {
                if let EngineEffect::Directory {
                    point,
                    alternate,
                    screen_epoch,
                    history_generation,
                    shift,
                    ..
                } = event.effect
                {
                    dirs.push((
                        point.is_some(),
                        alternate,
                        screen_epoch,
                        history_generation,
                        shift,
                    ));
                }
            }
        }
        assert_eq!(
            dirs,
            [
                (true, false, 0, 0, 18),
                (true, true, 1, 1, 0),
                (true, false, 2, 0, 19),
                (false, false, 2, 0, 19)
            ]
        );
        let im = draw(&mut t, None);
        assert_eq!((im.stamp.shift, im.meta.history), (19, 2));
    }
}

#[test]
fn scroll_on_screens_without_history() {
    for split in [1, 7, 4096] {
        for alt in [false, true] {
            let mut t = Terminal::new(terminal(12, 4).size, if alt { 100 } else { 4 }).unwrap();
            let mut data = Vec::new();
            if alt {
                data.extend(b"\x1b[?1049h")
            }
            data.extend(b"\r\n".repeat(24));
            data.extend(b"\x1b]7;test\x07");
            for part in data.chunks(split) {
                for e in feed_event(&mut t, part, true, 1).events {
                    if let EngineEffect::Directory {
                        shift, alternate, ..
                    } = e.effect
                    {
                        assert_eq!((shift, alternate), (21, alt));
                    }
                }
            }
            assert_eq!(t.shift, 21);
            assert_eq!(t.history(), Ok(0));
        }
    }
}

#[test]
fn mutation_routes_revisions_and_lossless_order() {
    let mut t = terminal(20, 4);
    assert!(matches!(
        t.apply_mutation(
            "bad".into(),
            Mutation::Resize {
                size: Size { cols: 1, ..t.size },
                anchor: None
            }
        ),
        Err(Error::Bounds)
    ));
    let u = feed_event(&mut t, b"\x1b[?1002h\x1b[?1000l\x1b[?2004h", true, 3);
    assert_eq!(
        (u.mouse_mode, u.input_generation, u.encoding_revision),
        (0, 0, 3)
    );
    let f = draw(&mut t, None);
    assert_eq!(
        t.scroll_route(&f.stamp, 0, VtScrollMode::Smart, false, true),
        Ok(VtScrollRoute::Local)
    );
    assert_eq!(
        t.scroll_route(&f.stamp, 1, VtScrollMode::Smart, false, true),
        Err(Error::Stale)
    );
    assert_eq!(
        t.encode_input(3, VtInput::Paste { text: "x\n".into() }),
        Ok(Some(b"\x1b[200~x\r\x1b[201~".to_vec()))
    );
    assert!(matches!(t.feed(b"\x07"), Err(Error::Unavailable)));
    let resize = t
        .apply_mutation(
            "test".into(),
            Mutation::Resize {
                size: Size {
                    cols: 21,
                    cell_width: 0,
                    cell_height: 0,
                    ..t.size
                },
                anchor: Some(point(0, 0)),
            },
        )
        .unwrap();
    assert!(resize.history_generation > u.history_generation);
    assert_eq!(resize.input_generation, u.input_generation);
    assert!(resize.anchor.is_some());
    let u = feed_event(&mut t, b"\x07\x1b[?1h\x1b]52;c;YQ==\x07\x1b[6n", true, 3);
    assert_eq!(
        u.events.iter().map(|e| e.sequence).collect::<Vec<_>>(),
        [4, 5, 6, 7]
    );
    assert!(matches!(u.events[2].effect, EngineEffect::Clipboard { .. }));
    let im = draw(&mut t, Some(&f));
    assert_eq!(im.meta.revisions[0], 7);
    assert_eq!(im.meta.revisions[3], u.encoding_revision);
    assert_eq!(t.visible_text(&f.stamp), Err(Error::Stale));
    t.detach_view(1).unwrap();
    assert!(
        feed_event(&mut t, b"\x1b]52;c;YQ==\x07", true, 3)
            .events
            .is_empty()
    );
}

#[test]
fn search_refresh_preserves_ordinal_after_epoch_changes() {
    for op in ["resize", "alternate", "local", "soft", "hard"] {
        let mut t = terminal(16, 4);
        feed_event(&mut t, b"a a a a", false, 0);
        let first = draw(&mut t, None);
        let r = t
            .find_text(&first.stamp, 1, Find::Start("a".into()))
            .unwrap();
        assert_eq!(r.focused, Some(3));
        let focused = draw(&mut t, None);
        assert_eq!(
            t.find_text(&focused.stamp, 1, Find::Step(false))
                .unwrap()
                .focused,
            Some(2)
        );
        let u = match op {
            "resize" => t
                .apply_mutation(
                    "test".into(),
                    Mutation::Resize {
                        size: Size { cols: 18, ..t.size },
                        anchor: None,
                    },
                )
                .unwrap(),
            "alternate" => {
                let u = feed_event(&mut t, b"\x1b[?1049h", false, 0);
                assert!(u.search_refresh_needed);
                feed_event(&mut t, b"\x1b[?1049l", false, 0)
            }
            "local" => t.apply_mutation("test".into(), Mutation::Reset).unwrap(),
            "soft" => feed_event(&mut t, b"\x1b[!p", false, 0),
            _ => feed_event(&mut t, b"\x1bc", false, 0),
        };
        assert!(u.search_refresh_needed, "{op}");
        let changed = draw(&mut t, None);
        assert!(
            changed
                .rows
                .iter()
                .flat_map(|row| &row.cells)
                .all(|c| c.marks == 0)
        );
        assert!(matches!(
            t.find_text(&changed.stamp, 1, Find::Continue),
            Err(Error::Stale)
        ));
        let short = op == "hard";
        let data = if short {
            b"\x1b[Ha a".as_slice()
        } else {
            b"\x1b[Ha a a a a"
        };
        assert!(feed_event(&mut t, data, false, 0).search_refresh_needed);
        let next = draw(&mut t, None);
        let result = t
            .find_text(&next.stamp, 2, Find::Start("a".into()))
            .unwrap();
        assert_eq!(result.focused, Some(if short { 1 } else { 2 }), "{op}");
        assert!(!t.frames.overlays.refresh_needed);
    }
}

#[test]
fn scroll_route_checks_gesture_identity_across_repaints() {
    let mut t = terminal(12, 4);
    let old = draw(&mut t, None);
    let update = feed_event(&mut t, b"hello\r\none\r\ntwo\r\nthree\r\nfour", false, 0);
    let route = |t: &Terminal, stamp: &VtFrameStamp, g| {
        t.scroll_route(stamp, g, VtScrollMode::Smart, false, true)
    };
    assert_eq!(route(&t, &old.stamp, 0), Ok(VtScrollRoute::Local));
    let next = draw(&mut t, Some(&old));
    t.find_text(&next.stamp, 1, Find::Start("one".into()))
        .unwrap();
    assert_eq!(route(&t, &next.stamp, 0), Ok(VtScrollRoute::Local));
    assert_eq!(route(&t, &old.stamp, 0), Ok(VtScrollRoute::Local));
    for field in 0..5 {
        let mut bad = next.stamp.clone();
        match field {
            0 => bad.session_id.push('x'),
            1 => bad.binding += 1,
            2 => bad.alternate = !bad.alternate,
            3 => bad.screen_epoch += 1,
            _ => bad.history_generation += 1,
        }
        assert_eq!(route(&t, &bad, 0), Err(Error::Stale));
    }
    let mode = feed_event(&mut t, b"\x1b[?1000h", false, 0);
    assert_eq!(
        route(&t, &next.stamp, update.input_generation),
        Err(Error::Stale)
    );
    assert_eq!(
        route(&t, &next.stamp, mode.input_generation),
        Ok(VtScrollRoute::Wheel)
    );
    let switched = feed_event(&mut t, b"\x1b[?1049h\x1b[?1049l", false, 0);
    assert_eq!(
        route(&t, &next.stamp, switched.input_generation),
        Err(Error::Stale)
    );
    let last = draw(&mut t, None);
    t.detach_view(1).unwrap();
    assert_eq!(
        route(&t, &last.stamp, switched.input_generation),
        Err(Error::Stale)
    );
}

#[test]
fn a_scroll_outlives_mouse_modes_that_report_the_wheel_alike() {
    let mut t = terminal(12, 4);
    let start = feed_event(&mut t, b"\x1b[?1049h\x1b[?1000;1002;1003;1006h", false, 0);
    let frame = draw(&mut t, None);
    let route = |t: &Terminal, generation| {
        t.scroll_route(&frame.stamp, generation, VtScrollMode::Smart, false, true)
    };
    let gesture = start.input_generation;
    // A program sets its modes again at the first input after a pause. Output
    // may end between any two of them.
    for part in ["\x1b[?1000h", "\x1b[?1002h", "\x1b[?1003h", "\x1b[?1006h"] {
        let u = feed_event(&mut t, part.as_bytes(), false, 0);
        assert_eq!(u.input_generation, gesture, "{part:?}");
        assert_eq!(route(&t, gesture), Ok(VtScrollRoute::Wheel), "{part:?}");
    }
    // It may take the mouse off first, as tmux does for each new size. Until it
    // is on again a scroll goes nowhere.
    for part in [
        "\x1b[?1006l\x1b[?1000l\x1b[?1002l\x1b[?1003l",
        "\x1b[?1006h\x1b[?1000h\x1b[?1002h",
    ] {
        let u = feed_event(&mut t, part.as_bytes(), false, 0);
        let on = u.mouse_mode != 0;
        assert_eq!(u.input_generation == gesture, on);
        assert_eq!(route(&t, gesture).is_ok(), on);
    }
    // What else is reported does depend on the mode.
    let same = feed_event(&mut t, b"", false, 0).encoding_revision;
    let narrower = feed_event(&mut t, b"\x1b[?1000h", false, 0);
    assert_ne!(narrower.encoding_revision, same);
    // Another encoding, no wheel or no mouse at all end the scroll.
    let mut last = gesture;
    for part in ["\x1b[?1015h", "\x1b[?9h", "\x1b[?1003h", "\x1b[?1003l"] {
        let u = feed_event(&mut t, part.as_bytes(), false, 0);
        assert_ne!(u.input_generation, last, "{part:?}");
        last = u.input_generation;
    }
    assert_eq!(route(&t, last), Ok(VtScrollRoute::Arrows));
    // A program that sets the same modes in the place of another ends it too.
    let first = feed_event(&mut t, b"\x1b[?1003;1006h", false, 0);
    let next = b"\x1b[?1049l\x1b[?1003;1006l\x1b[?1049h\x1b[?1003;1006h";
    let next = feed_event(&mut t, next, false, 0);
    assert_eq!(first.mouse_mode, next.mouse_mode);
    assert_ne!(first.input_generation, next.input_generation);
}

#[test]
fn osc8_closes_with_parameters_and_obeys_byte_limit() {
    let mut t = terminal(20, 4);
    for params in ["", "foo=bar", "id=", "id=x"] {
        t.feed(format!("\x1b]8;;https://old.test\x07\x1b]8;{params};\x1b\\x").as_bytes())
            .unwrap();
    }
    let image = draw(&mut t, None);
    for c in &image.rows[0].cells[..4] {
        assert_eq!(c.text.as_ref(), "x");
        assert_eq!(c.link, None);
    }
    for n in [2047, 2048] {
        let prefix = "id=y;https://example.org/文";
        let body = format!("{prefix}{}", "a".repeat(n - prefix.len()));
        let uri = body.split_once(';').unwrap().1;
        let mut t = terminal(20, 4);
        for part in format!("\x1b]8;;old\x07\x1b]8;{body}\x07x")
            .as_bytes()
            .chunks(7)
        {
            t.feed(part).unwrap();
        }
        let image = draw(&mut t, None);
        let view = t.recognition_window(&image.stamp, point(0, 0)).unwrap();
        let target = &view.links[view.rows[0].cells[0].link_index.unwrap()];
        if n == 2047 {
            assert_eq!(target, uri.as_bytes());
            assert_eq!(image.rows[0].cells[0].link.as_deref(), Some(uri));
        } else {
            assert!(std::str::from_utf8(target).is_err());
            assert_eq!(image.rows[0].cells[0].link.as_deref(), Some(""));
        }
    }
}

#[test]
fn cursor_shape_follows_the_last_writer() {
    let mut t = terminal(16, 4);
    let prefer = |t: &mut Terminal, shape| {
        t.apply_mutation("test".into(), Mutation::CursorStyle(shape))
            .unwrap()
    };
    let shape = |t: &mut Terminal| draw(t, None).meta.cursor.2;
    for pref in [1, 2] {
        for code in 0..=6 {
            prefer(&mut t, pref);
            let old = draw(&mut t, None);
            assert_eq!(old.meta.cursor.2, pref);
            let u = feed_event(&mut t, format!("\x1b[{code} q").as_bytes(), false, 0);
            assert!(u.events.is_empty());
            let frame = draw(&mut t, Some(&old));
            assert_eq!(
                frame.meta.cursor.2,
                match code {
                    0..=2 => 0,
                    3 | 4 => 1,
                    _ => 2,
                }
            );
        }
    }
    let before = draw(&mut t, None);
    let update = prefer(&mut t, 1);
    let changed = draw(&mut t, Some(&before));
    assert_eq!(changed.meta.cursor.2, 1);
    assert_eq!(update.text_version, before.stamp.text_version);
    assert!(update.view_revision > before.stamp.view_revision);
    assert_eq!(changed.reused, 3);
    for reset in [b"\x1bc".as_slice(), b"\x1b[!p"] {
        feed_event(&mut t, b"\x1b[6 q", false, 0);
        feed_event(&mut t, reset, false, 0);
        assert_eq!(shape(&mut t), 1);
        feed_event(&mut t, &[reset, b"\x1b[2 q"].concat(), false, 0);
        assert_eq!(shape(&mut t), 0);
    }
    t.apply_mutation("test".into(), Mutation::Reset).unwrap();
    assert_eq!(shape(&mut t), 1);
    feed_event(&mut t, b"\x1b[", false, 0);
    prefer(&mut t, 2);
    assert_eq!(shape(&mut t), 2);
    feed_event(&mut t, b"0 q", false, 0);
    assert_eq!(shape(&mut t), 0);
    assert!(matches!(
        t.apply_mutation("test".into(), Mutation::CursorStyle(3)),
        Err(Error::Bounds)
    ));
}

#[test]
fn symbol_flag_is_independent_of_borrow_permission() {
    let mut t = terminal(12, 4);
    t.feed("\x1b[3méжλ\u{e123}X\u{e123} ".as_bytes()).unwrap();
    let image = draw(&mut t, None);
    let cells = &image.rows[0].cells;
    for cell in &cells[0..3] {
        assert!(!cell.symbol && cell.borrow == 0);
    }
    assert!(cells[3].symbol && cells[3].borrow == 0);
    assert!(cells[5].symbol && cells[5].borrow == 3);
}

#[test]
fn the_place_read_stays_its_text_through_sizes_of_either_screen() {
    let mut t = terminal(12, 4);
    let feed = |t: &mut Terminal, bytes: &[u8]| {
        feed_event(t, bytes, false, 0);
    };
    let width = |t: &mut Terminal, cols| {
        let size = Size { cols, ..t.size };
        let resize = Mutation::Resize { size, anchor: None };
        t.apply_mutation("test".into(), resize).unwrap();
    };
    let place = |t: &Terminal, row: i32| {
        let now = t.basis();
        Some(Place {
            history_generation: now.history_generation,
            position: i64::from(row) + now.shift,
        })
    };
    let shown = |t: &Terminal| {
        let row = t.reading().unwrap().row;
        t.select(t.version(), point(row, 0), point(row + 1, 1))
            .unwrap()
    };
    feed(
        &mut t,
        b"0123456789\r\nbookmark\r\nabcdefghij\r\n1234567890\r\nrow4\r\nrow5",
    );
    // The host has not seen the last row yet.
    let seen = place(&t, -1);
    feed(&mut t, b"\r\nrow6");
    t.read_from(seen).unwrap();
    let told = t.reading().unwrap();
    assert_eq!((Some(told.place), told.row), (seen, -2));
    // The other screen has no history to read, and marks no row of this one.
    feed(&mut t, b"\x1b[?1049h");
    assert_eq!(t.reading(), None);
    assert_eq!(t.read_from(place(&t, 0)), Err(Error::Stale));
    assert_eq!(t.read_from(seen), Err(Error::Stale));
    width(&mut t, 7);
    feed(&mut t, b"\x1b[!p");
    width(&mut t, 6);
    feed(&mut t, b"\x1b[?1049l");
    assert_eq!(shown(&t), "bookmark");
    let now = t.reading().unwrap();
    assert!(now.row < told.row && now.place == told.place);
    // One size after the other on this screen, for the middle of a line.
    assert_eq!(t.read_from(seen), Err(Error::Stale));
    t.read_from(place(&t, now.row + 1)).unwrap();
    for cols in [12, 5, 9, 6] {
        width(&mut t, cols);
    }
    assert_eq!(t.reading().unwrap().row, now.row + 1);
    // It goes with its rows, and with a reset of its own screen.
    feed(&mut t, b"\x1b[!p");
    assert_eq!(t.reading(), None);
    t.read_from(place(&t, -1)).unwrap();
    feed(&mut t, b"\x1b[3J");
    assert_eq!(t.reading(), None);
    t.read_from(place(&t, 1)).unwrap();
    assert_eq!(t.reading().unwrap().row, 1);
    t.read_from(None).unwrap();
    assert_eq!(t.reading(), None);
    // A full reset is one of both screens.
    t.read_from(place(&t, 1)).unwrap();
    feed(&mut t, b"\x1b[?1049h\x1bc");
    assert_eq!((t.screen.1, t.reading()), (false, None));
}

#[test]
fn search_catches_up_with_faster_than_page_output() {
    let mut t = Terminal::new(terminal(16, 5).size, 700).unwrap();
    t.feed(&b"old\r\n".repeat(750)).unwrap();
    let mut image = draw(&mut t, None);
    let mut result = t
        .find_text(&image.stamp, 7, Find::Start("hit".into()))
        .unwrap();
    assert!(!result.complete);
    for n in 0..6 {
        let line = if n % 2 == 0 {
            b"hit\r\n".as_slice()
        } else {
            b"xyz\r\n"
        };
        for _ in 0..3 {
            t.feed(&line.repeat(70)).unwrap();
        }
        assert_eq!(t.history(), Ok(695));
        image = draw(&mut t, Some(&image));
        result = t.find_text(&image.stamp, 7, Find::Continue).unwrap();
        if result.complete {
            break;
        }
    }
    assert!(result.complete);
    let fresh = t.search(t.version(), "hit").unwrap();
    assert!(result.count > 0);
    assert_eq!(result.count as usize, fresh.len());
    let last = fresh.last().unwrap()[0];
    assert_eq!(result.target, Some(point(last.row, last.start)));
    let mut req = request(0);
    req.first_row = -695;
    let history = receive(&mut t, req, None, |_| {}).unwrap();
    for (n, row) in history.rows.iter().enumerate() {
        assert_eq!(
            row.cells[0].marks != 0,
            fresh.iter().any(|hit| hit[0].row == n as i32 - 695)
        );
    }
}

#[test]
fn eviction_trims_wrapped_search_prefix_without_splitting_utf8() {
    let mut t = Terminal::new(terminal(5, 4).size, 310).unwrap();
    t.feed("éabcd".repeat(340).as_bytes()).unwrap();
    let mut image = draw(&mut t, None);
    let mut result = t
        .find_text(&image.stamp, 1, Find::Start("dé".into()))
        .unwrap();
    for n in [70, 160, 331] {
        if result.complete {
            break;
        }
        t.feed("éabcd".repeat(n).as_bytes()).unwrap();
        image = draw(&mut t, Some(&image));
        result = t.find_text(&image.stamp, 1, Find::Continue).unwrap();
    }
    assert!(result.complete);
    assert_eq!(result.count, 309);
}

#[test]
fn discard_invalid_draw_selection_keeps_search() {
    let mut t = terminal(12, 4);
    t.feed(b"hit").unwrap();
    let first = draw(&mut t, None);
    t.find_text(&first.stamp, 1, Find::Start("hit".into()))
        .unwrap();
    let next = draw(&mut t, None);
    t.update_overlay(&next.stamp, Overlay::Select(point(0, 0), point(0, 2)))
        .unwrap();
    let selected = draw(&mut t, None);
    assert!(matches!(
        t.update_overlay(&selected.stamp, Overlay::Select(point(-99, 0), point(0, 0))),
        Err(Error::Bounds)
    ));
    assert_eq!(t.discard_selection(2), Err(Error::Stale));
    t.discard_selection(1).unwrap();
    let clean = draw(&mut t, Some(&selected));
    assert_eq!(clean.rows[0].cells[0].marks, 4);
    assert_eq!(t.copy_selection(&clean.stamp), Err(Error::Stale));
}

#[test]
fn cursor_shape_is_session_wide_across_screen_modes() {
    for mode in [47, 1047, 1049] {
        let mut t = terminal(12, 4);
        let enter = format!("\x1b[?{mode}h");
        let leave = format!("\x1b[?{mode}l");
        let save = format!("\x1b[?{mode}s");
        let restore = format!("\x1b[?{mode}r");
        let check = |t: &mut Terminal, bytes: String, alternate, shape| {
            feed_event(t, bytes.as_bytes(), false, 0);
            let frame = draw(t, None);
            assert_eq!(
                (frame.stamp.alternate, frame.meta.cursor.2),
                (alternate, shape),
                "mode {mode}, input {bytes:?}"
            );
        };

        // Explicit block overrides the preferred bar on both screens.
        t.apply_mutation("test".into(), Mutation::CursorStyle(2))
            .unwrap();
        check(&mut t, format!("\x1b[2 q{enter}"), true, 0);
        check(&mut t, leave.clone(), false, 0);

        // Restore a saved alternate state, then a saved primary state.
        check(
            &mut t,
            format!("{enter}{save}{leave}\x1b[4 q{restore}"),
            true,
            1,
        );
        check(
            &mut t,
            format!("{leave}{save}{enter}\x1b[6 q{restore}"),
            false,
            2,
        );

        check(&mut t, format!("{enter}\x1b[6 q{leave}"), false, 2);
        feed_event(&mut t, enter.as_bytes(), false, 0);
        t.apply_mutation("test".into(), Mutation::CursorStyle(0))
            .unwrap();
        check(&mut t, leave.clone(), false, 0);
        check(&mut t, format!("{enter}\x1b[4 q{leave}\x1b[6 q"), false, 2);
    }
}

#[test]
fn graphics_and_indicator_pairs_round_trip_and_reject_damage() {
    let mut t = terminal(20, 4);
    t.feed("┌─┐⣿🬀🇨🇳🇯🇵🇺 ".as_bytes()).unwrap();
    let parts = collect(&mut t, request(0)).unwrap();
    let image = decode(&parts, None).unwrap();
    let cells = &image.rows[0].cells;
    assert_eq!(
        cells[..5]
            .iter()
            .map(|c| c.text.as_ref())
            .collect::<String>(),
        "┌─┐⣿🬀"
    );
    assert!(
        cells[..5]
            .iter()
            .all(|c| c.graphic == [8, 0, 0] && !c.symbol && c.borrow == 0)
    );
    assert_eq!(
        cells
            .iter()
            .enumerate()
            .filter(|(_, c)| c.flag_start)
            .map(|(i, _)| i)
            .collect::<Vec<_>>(),
        [5, 7]
    );
    assert!(cells[5..10].iter().all(|c| c.borrow == 0));
    let row = super::wire::HEADER + request(0).session_id.len() + 4;
    let units = u32::from_le_bytes(parts[0][row + 1..row + 5].try_into().unwrap());
    let first = row + 21 + 2 * units as usize;
    for (i, field, value) in [
        (0, 13, 4),
        (1, 14, 9),
        (2, 15, 1),
        (3, 16, 2),
        (4, 13, 8),
        (6, 13, 12),
        (9, 13, 12),
        (19, 13, 12),
    ] {
        let mut broken = parts.clone();
        broken[0][first + i * 17 + field] = value;
        assert!(decode(&broken, None).is_err(), "{i} {field}");
    }
}

#[test]
fn indicator_conflicts_never_shift_pairing_or_cross_a_row() {
    let mut t = terminal(10, 5);
    t.feed(
        "🇨\x1b[31m🇳🇯🇵\r\n🇨\x1b]8;;urn:x\x07🇳\x1b]8;;\x07🇯🇵\r\n🇨🇳🇯🇵\r\n123456789🇨🇳\x1b[3;2H"
            .as_bytes(),
    )
    .unwrap();
    let a = draw(&mut t, None);
    for row in &a.rows[..3] {
        assert!(!row.cells[0].flag_start && !row.cells[1].flag_start && row.cells[2].flag_start);
    }
    assert!(!a.rows[3].cells[9].flag_start && !a.rows[4].cells[0].flag_start);
    t.update_overlay(&a.stamp, Overlay::Select(point(2, 2), point(2, 2)))
        .unwrap();
    let b = draw(&mut t, Some(&a));
    assert!(!b.rows[2].cells[2].flag_start);
}

#[test]
fn text_clusters_and_private_symbols_keep_distinct_borrow_rules() {
    let mut t = terminal(16, 4);
    t.feed("─\u{301} \u{e0d2} \u{e0d4} \u{e0d2}X\u{e0d4}\u{301} \u{e0b0} ".as_bytes())
        .unwrap();
    let a = draw(&mut t, None);
    let cells = &a.rows[0].cells;
    for x in [0, 8] {
        assert_eq!(cells[x].text.chars().count(), 2);
        assert_eq!(cells[x].graphic, [0; 3]);
        assert!(!cells[x].symbol && cells[x].borrow == 0);
    }
    for x in [2, 4, 6] {
        assert_eq!(cells[x].graphic, [0; 3]);
        assert!(cells[x].symbol);
        assert_eq!(cells[x].borrow, if x == 6 { 0 } else { 3 });
    }
    assert_eq!(cells[10].graphic, [8, 0, 0]);
    assert!(!cells[10].symbol && cells[10].borrow == 0);
}

#[test]
fn frozen_parts_survive_activity_and_old_receipts_cannot_confirm_new_rows() {
    let mut t = terminal(8, 260);
    t.feed(b"a").unwrap();
    assert!(matches!(
        t.freeze_charged(request(0), 1 << 20, |_| Err(Error::Limit)),
        Err(Error::Limit)
    ));
    let mut charges = Vec::new();
    let a = t
        .freeze_charged(request(0), 1 << 20, |cost| {
            charges.push(cost);
            Ok(())
        })
        .unwrap();
    assert_eq!(charges.iter().sum::<usize>(), a.retained_bytes());
    assert!(charges.iter().all(|&n| n < a.retained_bytes()));
    let first = a.part(0).unwrap();
    t.feed(b"\rb").unwrap();
    let old = decode(&[first, a.part(1).unwrap()], None).unwrap();
    t.feed(b"\rc").unwrap();
    t.confirm_frame(a.stamp()).unwrap();
    let b = t
        .freeze_frame(request(old.stamp.frame_id), 1 << 20)
        .unwrap();
    let delta = decode(&[b.part(0).unwrap(), b.part(1).unwrap()], Some(&old)).unwrap();
    assert_ne!(delta.rows[0], old.rows[0]);
    t.confirm_frame(b.stamp()).unwrap();
    let full = draw(&mut t, None);
    assert_eq!(full.rows, delta.rows);
    let abandoned = t
        .freeze_frame(request(full.stamp.frame_id), 1 << 20)
        .unwrap();
    t.discard_frame(1, abandoned.stamp().frame_id).unwrap();
    let retry = t
        .freeze_frame(request(full.stamp.frame_id), 1 << 20)
        .unwrap();
    assert_eq!(retry.snapshot.base_id, 0);
    t.detach_view(1).unwrap();
    let next = t
        .freeze_frame(
            VtFrameRequest {
                binding: 2,
                ..request(0)
            },
            1 << 20,
        )
        .unwrap();
    assert_eq!(t.confirm_frame(retry.stamp()), Err(Error::Stale));
    t.confirm_frame(next.stamp()).unwrap();
}

/// Freeze and confirm a frame of binding 1 the way the kernel's view does.
fn confirmed(t: &mut Terminal, first_row: i32) -> FrozenFrame {
    let q = VtFrameRequest {
        first_row,
        ..request(0)
    };
    let frame = t.freeze_frame(q, 64 << 20).unwrap();
    t.confirm_frame(frame.stamp()).unwrap();
    frame
}

/// The view draws a confirmed frame that lags the newest version. Search
/// still pages through thousands of rows while output arrives, and its rows
/// map back to the frame on screen.
#[test]
fn search_completes_while_the_drawn_frame_lags() {
    let mut t = Terminal::new(terminal(20, 6).size, 10_000).unwrap();
    // A wide cluster that does not fit the last column wraps its line.
    let wrapped = format!("{}界\r\n", "a".repeat(19));
    t.feed(wrapped.as_bytes()).unwrap();
    for n in 1..=3000 {
        t.feed(format!("{n}\r\n").as_bytes()).unwrap();
    }
    t.feed(wrapped.as_bytes()).unwrap();
    let shown = confirmed(&mut t, 0).stamp().clone();
    let find = |t: &mut Terminal, id, action| t.find_bound(1, id, action);
    let mut found = find(&mut t, 1, Find::Start("A界".into())).unwrap();
    let mut pages = 1;
    let mut update = None;
    while !found.complete {
        // Each update between pages reports that matches may have moved.
        let u = feed_event(&mut t, b"tick\r\n", false, 0);
        assert!(u.search_refresh_needed);
        update = Some(u);
        found = find(&mut t, 1, Find::Continue).unwrap();
        pages += 1;
    }
    assert!(pages > 20, "{pages}");
    // The last page covers every update reported before it, so a host
    // holding those updates can take this pass as current.
    assert_eq!(found.text_version, update.unwrap().text_version);
    assert!(!t.frames.overlays.refresh_needed);
    let all = t.search(t.version(), "a界").unwrap();
    let last = all[1][0];
    assert_eq!(
        all[1],
        [
            Span {
                row: last.row,
                start: 18,
                end: 19
            },
            Span {
                row: last.row + 1,
                start: 0,
                end: 2
            }
        ]
    );
    assert_eq!(
        (found.count, found.focused, found.target),
        (2, Some(1), Some(point(last.row, 18)))
    );
    // Shown three rows from the top before the output that moved it.
    assert_eq!(i64::from(last.row) + found.basis.shift - shown.shift, 3);
    assert_eq!(found.basis, t.basis());
    let frame = confirmed(&mut t, last.row);
    let marks = |row: usize| {
        frame.snapshot.rows[row]
            .marks
            .iter()
            .map(|m| (m.kind, m.start, m.end))
            .collect::<Vec<_>>()
    };
    assert_eq!((marks(0), marks(1)), (vec![(2, 18, 19)], vec![(2, 0, 2)]));
    let oldest = find(&mut t, 1, Find::Step(true)).unwrap();
    assert_eq!(oldest.target, Some(point(all[0][0].row, 18)));
    assert_eq!(
        t.find_bound(2, 1, Find::Step(true)).err(),
        Some(Error::Stale)
    );
    t.detach_view(1).unwrap();
    assert_eq!(find(&mut t, 2, Find::Clear).err(), Some(Error::Stale));
}

#[test]
fn a_shadow_is_drawn_and_nothing_that_reads_the_terminal_sees_it() {
    let drawn = |row: &Row| -> String { row.cells.iter().map(|c| c.text.as_ref()).collect() };
    let style = crate::Style {
        fg: 1,
        bg: -1,
        underline: -1,
        flags: 1 << 8,
        protected: false,
    };
    let cell = |col, text| ShadowCell {
        row: 1,
        col,
        text,
        style,
    };
    let cast = |t: &mut Terminal, cursor, cells: &[ShadowCell]| {
        let shadow = Shadow {
            cursor: Some(point(1, cursor)),
            cells: cells.into(),
        };
        t.apply_mutation("test".into(), Mutation::Shadow(Some(shadow)))
            .unwrap()
    };
    let feed = |t: &mut Terminal, bytes: &[u8]| {
        let feed = Mutation::Feed {
            bytes: bytes.into(),
            visible: true,
            visibility_epoch: 0,
        };
        t.apply_mutation("test".into(), feed).unwrap();
    };
    let digests = |t: &Terminal| -> Vec<u64> {
        let rows = &t.frames.published.as_ref().unwrap().rows;
        rows.iter().map(|r| r.digest).collect()
    };
    let mut t = terminal(10, 3);
    t.feed("top\r\n$ \x1b]8;;http://a\x07ab\x1b]8;;\x07界c\x1b[2;3H".as_bytes())
        .unwrap();
    let plain = draw(&mut t, None);
    let (version, before) = (t.version(), digests(&t));

    let update = cast(&mut t, 5, &[cell(3, Some('X')), cell(4, Some('Y'))]);
    let shown = draw(&mut t, Some(&plain));
    // Only that row is sent again, with the cursor where typing goes on.
    assert_eq!((shown.reused, shown.meta.cursor), (2, (1, 5, 0)));
    let row = &shown.rows[1];
    // The other half of the wide glyph is gone, and the link stays elsewhere.
    assert_eq!(drawn(row), "$ aXY c   ");
    assert!(row.cells[2].link.is_some() && row.cells[3].link.is_none());
    assert_eq!((row.cells[3].line, row.cells[2].line), (1, 0));
    assert_eq!(row.text.as_deref(), Some("$ ab界c"));
    // The host has to fetch it, although no text changed.
    assert_eq!(update.text_version, plain.stamp.text_version);
    assert!(update.view_revision > plain.stamp.view_revision);
    assert_eq!((t.version(), digests(&t)), (version, before));
    assert_eq!(t.search(version, "XY").unwrap().len(), 0);
    assert_eq!(t.search(version, "ab界c").unwrap().len(), 1);
    assert_eq!(t.transcript_text().unwrap().lines().nth(1), Some("$ ab界c"));

    // The same again is no news. Another style alone is, and so is its end,
    // even while no cursor is visible.
    let same = cast(&mut t, 5, &[cell(3, Some('X')), cell(4, Some('Y'))]);
    assert_eq!(same.view_revision, update.view_revision);
    feed(&mut t, b"\x1b[?25l");
    let hidden = draw(&mut t, Some(&shown));
    let bare = ShadowCell {
        style: crate::Style { flags: 0, ..style },
        ..cell(3, Some('X'))
    };
    cast(&mut t, 5, &[bare, cell(4, Some('Y'))]);
    let bared = draw(&mut t, Some(&hidden));
    assert_eq!((bared.reused, bared.rows[1].cells[3].line), (2, 0));
    feed(&mut t, b"\x1b[4;31m");
    let pen = t.pen().unwrap();
    assert_eq!((pen.fg, pen.flags), (1, 1 << 8));
    feed(&mut t, b"\x1b[m");
    // Rows that move into history leave it behind.
    feed(&mut t, b"\x1b[3;1H\r\nend");
    let moved = draw(&mut t, Some(&bared));
    assert!(moved.rows[0].text.is_none() && drawn(&moved.rows[0]).starts_with("$ ab界"));
    assert_eq!(drawn(&moved.rows[1]), "   XY     ");
    t.apply_mutation("test".into(), Mutation::Shadow(None))
        .unwrap();
    compare_full(&mut t, &moved);

    // Too much of it, or anything that cannot be drawn, is not shown in part.
    // A new grid starts without any.
    cast(&mut t, 5, &[cell(3, Some('X')); 257]);
    assert!(!t.shadowed());
    cast(&mut t, 5, &[cell(3, Some('\u{7}'))]);
    assert!(matches!(collect(&mut t, request(0)), Err(Error::Native)));
    cast(&mut t, 10, &[cell(3, Some('X'))]);
    assert!(matches!(collect(&mut t, request(0)), Err(Error::Native)));
    let size = Size { cols: 9, ..t.size };
    t.apply_mutation("test".into(), Mutation::Resize { size, anchor: None })
        .unwrap();
    assert!(!t.shadowed());
    assert!(draw(&mut t, None).rows.iter().all(|r| r.text.is_none()));
}

#[test]
fn a_hit_on_a_covered_wide_glyph_marks_both_of_its_columns() {
    let mut t = terminal(6, 2);
    t.feed("\u{e100}ab\x1b[2;1H".as_bytes()).unwrap();
    let first = draw(&mut t, None);
    t.find_text(&first.stamp, 1, Find::Start("b".into()))
        .unwrap();
    // The hit is still there when a wide glyph takes its place, and half of
    // that is covered. The symbol must not borrow a column that is marked.
    t.feed("\x1b[1;2H界\x1b[2;1H".as_bytes()).unwrap();
    let style = t.pen().unwrap();
    let cell = ShadowCell {
        row: 0,
        col: 2,
        text: Some('X'),
        style,
    };
    let shadow = Shadow {
        cursor: None,
        cells: vec![cell],
    };
    t.apply_mutation("test".into(), Mutation::Shadow(Some(shadow)))
        .unwrap();
    let cells = &draw(&mut t, None).rows[0].cells;
    assert_eq!((&*cells[1].text, &*cells[2].text), (" ", "X"));
    assert!(cells[1].marks != 0 && cells[1].marks == cells[2].marks);
    assert_eq!((cells[0].marks, cells[0].borrow), (0, 0));
    // Without a peer that draws, nothing is expected any more.
    t.apply_mutation("test".into(), Mutation::Drawn(None))
        .unwrap();
    assert!(!t.shadowed());
}
