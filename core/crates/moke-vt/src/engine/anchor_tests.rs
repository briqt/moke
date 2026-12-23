// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Rule tables for drawn-frame selections. Each case feeds bytes, freezes
//! and confirms frames and sends gestures to a real terminal.
use super::super::{
    reference::{decode, request},
    tests::terminal,
};
use super::*;
use crate::Size;

const B: i64 = 1;

fn shot_at(t: &mut Terminal, first_row: i32) -> VtFrameStamp {
    let frame = t
        .freeze_frame(
            VtFrameRequest {
                first_row,
                ..request(0)
            },
            64 << 20,
        )
        .unwrap();
    t.confirm_frame(frame.stamp()).unwrap();
    frame.stamp().clone()
}
fn shot(t: &mut Terminal) -> VtFrameStamp {
    shot_at(t, 0)
}
fn at(stamp: &VtFrameStamp, row: i32, col: u16) -> FrameCell {
    FrameCell {
        frame_id: stamp.frame_id,
        row,
        col,
        first_row: stamp.first_row,
        rows: stamp.row_count,
    }
}
fn done<T>(o: Outcome<T>) -> T {
    match o {
        Outcome::Done(v) => v,
        Outcome::Rejected(r) => panic!("rejected: {r:?}"),
    }
}
fn rejected<T>(o: Outcome<T>) -> Reject {
    match o {
        Outcome::Rejected(r) => r,
        Outcome::Done(_) => panic!("accepted"),
    }
}
fn probe(t: &mut Terminal, serial: u64, cell: FrameCell) -> Probe {
    done(t.probe_cell(B, serial, cell).unwrap())
}
fn commit(t: &mut Terminal, p: &Probe, spans: &[(i32, u16, u16)], kind: Kind) -> Outcome<Held> {
    let spans = spans
        .iter()
        .map(|&(row, start, end)| Span { row, start, end })
        .collect();
    t.commit_selection(p, spans, kind, 7).unwrap()
}
/// Select columns `start..end` of the touched row as one entity.
fn select(t: &mut Terminal, serial: u64, cell: FrameCell, start: u16, end: u16) -> Held {
    let p = probe(t, serial, cell);
    done(commit(t, &p, &[(p.point.row, start, end)], Kind::Entity))
}
fn text(t: &mut Terminal, h: Held) -> Outcome<String> {
    t.selection_text(B, h.id, h.revision).unwrap()
}
fn spans(t: &Terminal) -> Option<Vec<Span>> {
    t.selection_state().map(|(_, s)| s)
}
fn span(row: i32, start: u16, end: u16) -> Span {
    Span { row, start, end }
}
fn shift(t: &Terminal) -> i64 {
    t.basis().shift
}
fn parts(frame: &FrozenFrame) -> Vec<Vec<u8>> {
    (0..frame.parts.len() as u32)
        .map(|i| frame.part(i).unwrap())
        .collect()
}

#[test]
fn drawn_frames_resolve_through_retained_identities() {
    // A frame drawn before 500 unseen lines still resolves its word.
    let mut t = terminal(20, 4);
    t.feed(b"hello world").unwrap();
    let a = shot(&mut t);
    for i in 0..500 {
        t.feed(format!("\r\nline{i}").as_bytes()).unwrap();
    }
    let p = probe(&mut t, 1, at(&a, 0, 7));
    assert_eq!(p.point.row, -(shift(&t) as i32));
    assert!(p.cut_below && !p.cut_above);
    let h = done(commit(&mut t, &p, &[(p.point.row, 6, 11)], Kind::Entity));
    assert_eq!(done(text(&mut t, h)), "world");

    // Three more confirmed frames keep it, a fourth evicts it.
    let mut t = terminal(20, 4);
    t.feed(b"abc").unwrap();
    let a = shot(&mut t);
    t.confirm_frame(&a).unwrap();
    for _ in 0..3 {
        shot(&mut t);
    }
    probe(&mut t, 1, at(&a, 0, 1));
    shot(&mut t);
    assert_eq!(
        rejected(t.probe_cell(B, 2, at(&a, 0, 1)).unwrap()),
        Reject::UnknownFrame
    );

    // Frames over 1024 rows are never registered.
    let mut t = terminal(8, 1100);
    let a = shot(&mut t);
    assert_eq!(
        rejected(t.probe_cell(B, 1, at(&a, 0, 0)).unwrap()),
        Reject::UnknownFrame
    );

    // A rewritten touch row, an unknown frame and cells outside the window.
    let mut t = terminal(20, 4);
    t.feed(b"hello world").unwrap();
    let a = shot(&mut t);
    t.feed(b"\rHELLO").unwrap();
    for (serial, cell, reason) in [
        (1, at(&a, 0, 1), Reject::Changed),
        (
            2,
            FrameCell {
                frame_id: a.frame_id - 1,
                ..at(&a, 0, 1)
            },
            Reject::UnknownFrame,
        ),
        (3, at(&a, a.row_count, 0), Reject::Bounds),
        (4, at(&a, 1, 20), Reject::Bounds),
    ] {
        assert_eq!(rejected(t.probe_cell(B, serial, cell).unwrap()), reason);
        assert!(spans(&t).is_none());
    }
}

#[test]
fn windows_hold_only_proven_rows() {
    // A row rewritten after the frame cuts the window below the touch.
    let mut t = terminal(20, 6);
    t.feed(b"r0\r\nr1\r\nr2\r\nr3\r\nr4").unwrap();
    let a = shot(&mut t);
    t.feed(b"\x1b[4;1HXX").unwrap();
    let p = probe(&mut t, 1, at(&a, 1, 0));
    assert_eq!((p.window.first, p.window.rows.len()), (0, 3));
    assert!(p.cut_below && !p.cut_above);

    // History rows of a frame scrolled back are proven, active rows are not.
    let mut t = terminal(20, 4);
    for i in 0..12 {
        t.feed(format!("h{i}\r\n").as_bytes()).unwrap();
    }
    let a = shot_at(&mut t, -4);
    let p = probe(&mut t, 1, at(&a, -2, 0));
    assert_eq!(p.window.first + p.window.rows.len() as i32, 0);
    assert!(p.window.first < -4 && p.cut_below && !p.cut_above);

    // Of a frame that holds more rows, only those that were drawn are seen.
    let q = VtFrameRequest {
        session_id: "test".into(),
        binding: B,
        first_row: -6,
        extra_rows: 6,
        ..request(0)
    };
    let frame = t.freeze_frame(q, 64 << 20).unwrap();
    t.confirm_frame(frame.stamp()).unwrap();
    let a = frame.stamp().clone();
    let drawn = |first_row, row| FrameCell {
        first_row,
        rows: 4,
        ..at(&a, row, 0)
    };
    for (serial, first, end) in [(2, -3, 1), (3, 0, 4), (4, -6, 0)] {
        let p = probe(&mut t, serial, drawn(first, first));
        assert_eq!(p.window.first + p.window.rows.len() as i32, end);
        assert_eq!((p.window.first < -6, p.cut_below), (true, end < 4));
    }
    for (serial, first, row) in [(5, -3, 1), (6, -3, -4), (7, -7, -6), (8, 1, 1)] {
        let r = t.probe_cell(B, serial, drawn(first, row));
        assert_eq!(rejected(r.unwrap()), Reject::Bounds);
    }

    // The fallback range covers the touched cluster, both halves of a wide one.
    let mut t = terminal(20, 4);
    t.feed("a界b".as_bytes()).unwrap();
    let a = shot(&mut t);
    let p = probe(&mut t, 1, at(&a, 0, 2));
    let h = done(commit(&mut t, &p, &[(0, 2, 3)], Kind::Range));
    assert_eq!(h.kind, Kind::Range);
    assert_eq!(spans(&t), Some(vec![span(0, 1, 3)]));
    assert_eq!(done(text(&mut t, h)), "界");
}

#[test]
fn drags_need_proof_for_every_row_that_gains_cells() {
    fn unchanged(t: &mut Terminal, before: Option<(Anchor, Vec<Span>)>, marks: Vec<Mark>) {
        assert_eq!(t.selection_state(), before);
        assert!(t.frames.overlays.marks(0) == marks);
    }
    // A rewritten middle row.
    let mut t = terminal(20, 6);
    t.feed(b"aaa\r\nbbb\r\nccc").unwrap();
    let a = shot(&mut t);
    let h = select(&mut t, 1, at(&a, 0, 0), 0, 3);
    t.feed(b"\x1b[2;1HBBB").unwrap();
    let (before, marks) = (t.selection_state(), t.frames.overlays.marks(0));
    let r = t.drag_selection(B, 2, h.id, false, at(&a, 2, 2)).unwrap();
    assert_eq!(rejected(r), Reject::Changed);
    unchanged(&mut t, before, marks);

    // The old end row gains cells that changed outside the selection.
    let mut t = terminal(20, 6);
    t.feed(b"abc OLD\r\nxyz").unwrap();
    let a = shot(&mut t);
    let h = select(&mut t, 1, at(&a, 0, 0), 0, 3);
    t.feed(b"\x1b[1;5HNEW").unwrap();
    let (before, marks) = (t.selection_state(), t.frames.overlays.marks(0));
    let r = t.drag_selection(B, 2, h.id, false, at(&a, 1, 1)).unwrap();
    assert_eq!(rejected(r), Reject::Changed);
    unchanged(&mut t, before, marks);

    // The gap of a discontiguous entity, rewritten and then intact.
    for (gap, accepted) in [(&b"\x1b[1;4HX"[..], false), (b"", true)] {
        let mut t = terminal(20, 4);
        t.feed(b"abc  def\r\ngh").unwrap();
        let a = shot(&mut t);
        let p = probe(&mut t, 1, at(&a, 1, 1));
        let entity = [(0, 0, 3), (0, 5, 8), (1, 0, 2)];
        let h = done(commit(&mut t, &p, &entity, Kind::Entity));
        t.feed(gap).unwrap();
        let r = t.drag_selection(B, 2, h.id, false, at(&a, 1, 1)).unwrap();
        if accepted {
            let moved = done(r);
            assert_eq!((moved.kind, moved.revision), (Kind::Range, h.revision + 1));
            assert_eq!(spans(&t), Some(vec![span(0, 0, 20), span(1, 0, 2)]));
        } else {
            assert_eq!(rejected(r), Reject::Changed);
            let kept = entity.map(|(row, start, end)| span(row, start, end));
            assert_eq!(spans(&t), Some(kept.to_vec()));
        }
    }

    // Shrinking needs no proof, even where the dropped row changed.
    let mut t = terminal(20, 4);
    t.feed(b"abcdef\r\nghijkl").unwrap();
    let a = shot(&mut t);
    let p = probe(&mut t, 1, at(&a, 1, 0));
    let h = done(commit(&mut t, &p, &[(0, 4, 6), (1, 0, 6)], Kind::Entity));
    t.feed(b"\x1b[1;1HAB").unwrap();
    let moved = done(t.drag_selection(B, 2, h.id, true, at(&a, 1, 2)).unwrap());
    assert_eq!(spans(&t), Some(vec![span(1, 2, 6)]));
    assert_eq!(done(text(&mut t, moved)), "ijkl");

    // A range follows its own first cell, not the cell first pressed.
    let mut t = Terminal::new(
        Size {
            cols: 20,
            rows: 4,
            cell_width: 8,
            cell_height: 16,
        },
        6,
    )
    .unwrap();
    t.feed(b"r0\r\nr1\r\nr2\r\nr3").unwrap();
    let a = shot(&mut t);
    let h = select(&mut t, 1, at(&a, 0, 0), 0, 2);
    done(t.drag_selection(B, 2, h.id, false, at(&a, 2, 1)).unwrap());
    let moved = done(t.drag_selection(B, 3, h.id, true, at(&a, 1, 0)).unwrap());
    // Unmoved handles change nothing.
    assert_eq!(
        done(t.drag_selection(B, 4, h.id, true, at(&a, 1, 0)).unwrap()),
        moved
    );
    t.feed(b"\r\n\r\n\r\n").unwrap();
    assert_eq!(spans(&t), Some(vec![span(-2, 0, 20), span(-1, 0, 2)]));
    assert_eq!(done(text(&mut t, moved)), "r1\nr2");
    t.feed(b"\r\n").unwrap();
    assert!(spans(&t).is_none());
}

#[test]
fn gesture_serials_order_presses_drags_and_clears() {
    // A clear without a selection still takes its serial.
    let mut t = terminal(20, 4);
    t.feed(b"abc def").unwrap();
    let a = shot(&mut t);
    done(t.clear_selection(B, 5).unwrap());
    for serial in [3, 5] {
        let late = t.probe_cell(B, serial, at(&a, 0, 0)).unwrap();
        assert_eq!(rejected(late), Reject::Superseded);
        assert_eq!(
            rejected(t.clear_selection(B, serial).unwrap()),
            Reject::Superseded
        );
    }
    let h = select(&mut t, 6, at(&a, 0, 0), 0, 3);
    let held = t.selection_state();
    assert_eq!(
        rejected(t.probe_cell(B, 6, at(&a, 0, 4)).unwrap()),
        Reject::Superseded
    );
    assert_eq!(
        rejected(t.clear_selection(B, 6).unwrap()),
        Reject::Superseded
    );
    let late = t.drag_selection(B, 4, h.id, false, at(&a, 0, 6)).unwrap();
    assert_eq!(rejected(late), Reject::Superseded);
    assert_eq!(t.selection_state(), held);

    // An accepted press revokes the highlight whatever happens next.
    let tap = |t: &mut Terminal, serial| {
        let p = probe(t, serial, at(&a, 0, 4));
        done(commit(t, &p, &[(0, 4, 7)], Kind::Tap));
        assert!(!t.frames.overlays.marks(0).is_empty());
    };
    tap(&mut t, 7);
    let _uncommitted = probe(&mut t, 8, at(&a, 0, 0));
    assert!(spans(&t).is_none() && t.frames.overlays.marks(0).is_empty());
    tap(&mut t, 9);
    let p = probe(&mut t, 10, at(&a, 0, 0));
    assert!(spans(&t).is_none());
    t.feed(b"\x1b[2;1Hnew").unwrap();
    assert_eq!(
        rejected(commit(&mut t, &p, &[(0, 0, 3)], Kind::Entity)),
        Reject::Changed
    );
    let a = shot(&mut t);
    let p = probe(&mut t, 11, at(&a, 0, 4));
    done(commit(&mut t, &p, &[(0, 4, 7)], Kind::Tap));
    let unknown = FrameCell {
        frame_id: 0,
        ..at(&a, 0, 0)
    };
    assert_eq!(
        rejected(t.probe_cell(B, 12, unknown).unwrap()),
        Reject::UnknownFrame
    );
    assert!(spans(&t).is_none() && t.frames.overlays.marks(0).is_empty());
    assert_eq!(
        rejected(t.clear_selection(B, 11).unwrap()),
        Reject::Superseded
    );
}

#[test]
fn commits_check_what_happened_since_the_probe() {
    let setup = || {
        let mut t = terminal(20, 4);
        t.feed(b"abc def\r\nrow1\r\nrow2").unwrap();
        let a = shot(&mut t);
        (t, a)
    };
    // One resample after Changed, never a second or across a newer gesture.
    let (mut t, a) = setup();
    let p = probe(&mut t, 10, at(&a, 0, 0));
    t.feed(b"\x1b[3;1HROW2").unwrap();
    assert_eq!(
        rejected(commit(&mut t, &p, &[(0, 0, 3)], Kind::Entity)),
        Reject::Changed
    );
    let revision = t.frames.view_revision;
    let again = done(t.probe_again(&p, at(&a, 0, 0)).unwrap());
    assert_eq!(t.frames.view_revision, revision);
    assert!(again.cut_below && again.window.rows.len() == 2);
    assert_eq!(
        rejected(t.probe_again(&again, at(&a, 0, 0)).unwrap()),
        Reject::Superseded
    );
    done(commit(&mut t, &again, &[(0, 0, 3)], Kind::Entity));
    for intervening in [0, 1] {
        let (mut t, a) = setup();
        let p = probe(&mut t, 10, at(&a, 0, 0));
        t.feed(b"\x1b[3;1HROW2").unwrap();
        assert_eq!(
            rejected(commit(&mut t, &p, &[(0, 0, 3)], Kind::Entity)),
            Reject::Changed
        );
        if intervening == 0 {
            done(t.clear_selection(B, 11).unwrap());
        } else {
            probe(&mut t, 12, at(&a, 0, 4));
        }
        assert_eq!(
            rejected(t.probe_again(&p, at(&a, 0, 0)).unwrap()),
            Reject::Superseded
        );
    }

    // Clears, presses, screen round trips and detaching invalidate a probe.
    type Step = fn(&mut Terminal);
    let steps: [(Step, Reject); 5] = [
        (
            |t| done(t.clear_selection(B, 2).unwrap()),
            Reject::Superseded,
        ),
        (
            |t| {
                let unknown = FrameCell {
                    frame_id: 0,
                    row: 0,
                    col: 0,
                    first_row: 0,
                    rows: 1,
                };
                rejected(t.probe_cell(B, 2, unknown).unwrap());
            },
            Reject::Superseded,
        ),
        (
            |t| drop(t.feed(b"\x1b[?1049h\x1b[?1049l").unwrap()),
            Reject::Gone,
        ),
        (|t| t.detach_view(B).unwrap(), Reject::Gone),
        (
            |t| {
                t.detach_view(B).unwrap();
                let q = VtFrameRequest {
                    binding: 2,
                    ..request(0)
                };
                let frame = t.freeze_frame(q, 64 << 20).unwrap();
                t.confirm_frame(frame.stamp()).unwrap();
            },
            Reject::Gone,
        ),
    ];
    for (step, reason) in steps {
        let (mut t, a) = setup();
        let p = probe(&mut t, 1, at(&a, 0, 0));
        step(&mut t);
        assert_eq!(
            rejected(commit(&mut t, &p, &[(0, 0, 3)], Kind::Entity)),
            reason
        );
    }
    // The newer press keeps its own selection.
    let (mut t, a) = setup();
    let old = probe(&mut t, 1, at(&a, 0, 0));
    let new = probe(&mut t, 2, at(&a, 0, 4));
    assert_eq!(
        rejected(commit(&mut t, &old, &[(0, 0, 3)], Kind::Entity)),
        Reject::Superseded
    );
    let h = done(commit(&mut t, &new, &[(0, 4, 7)], Kind::Entity));
    assert_eq!(done(text(&mut t, h)), "def");

    // Scrolling between probe and commit selects the original row, even
    // beside an identical one.
    let mut t = terminal(20, 3);
    t.feed(b"same\r\nsame\r\nz").unwrap();
    let a = shot(&mut t);
    let p = probe(&mut t, 1, at(&a, 1, 0));
    t.feed(b"\r\nq\r\nr").unwrap();
    let h = done(commit(&mut t, &p, &[(1, 0, 4)], Kind::Entity));
    assert_eq!(spans(&t), Some(vec![span(-1, 0, 4)]));
    assert_eq!(done(text(&mut t, h)), "same");
}

#[test]
fn selections_follow_history_and_revoke_on_changed_content() {
    // Output scrolls the selection without changing its identity.
    let mut t = terminal(20, 4);
    t.feed(b"alpha beta\r\n").unwrap();
    let a = shot(&mut t);
    let h = select(&mut t, 1, at(&a, 0, 7), 6, 10);
    t.feed(b"1\r\n2\r\n3\r\n4\r\n5\r\n").unwrap();
    let moved = shift(&t) as i32;
    assert!(moved > 0);
    assert_eq!(spans(&t), Some(vec![span(-moved, 6, 10)]));
    assert_eq!(done(text(&mut t, h)), "beta");

    // An equal-width rewrite revokes at the next freeze.
    let mut t = terminal(20, 4);
    t.feed(b"abc def").unwrap();
    let a = shot(&mut t);
    let h = select(&mut t, 1, at(&a, 0, 0), 0, 3);
    t.feed(b"\rXYZ").unwrap();
    let frame = t.freeze_frame(request(a.frame_id), 64 << 20).unwrap();
    assert!(frame.snapshot.rows[0].marks.is_empty() && spans(&t).is_none());
    assert_eq!(rejected(text(&mut t, h)), Reject::Superseded);

    // Rewritten and scrolled into history in one batch, read directly
    // or after a freeze.
    for freeze in [false, true] {
        let mut t = terminal(20, 3);
        t.feed(b"abc\r\nx\r\ny").unwrap();
        let a = shot(&mut t);
        let h = select(&mut t, 1, at(&a, 0, 0), 0, 3);
        t.feed(b"\x1b[1;1HXYZ\x1b[3;1H\r\n").unwrap();
        assert_eq!(spans(&t), Some(vec![span(-1, 0, 3)]));
        if freeze {
            t.freeze_frame(request(0), 64 << 20).unwrap();
        }
        assert!(matches!(text(&mut t, h), Outcome::Rejected(_)));
    }

    // Wrap and final pad belong to the copied text, other cells do not.
    for (bytes, kept) in [
        ("\x1b[1;5HDEF".as_bytes(), true),
        (b"\x1b[1;4Hxxxxyz", false),
        ("\x1b[1;7H界".as_bytes(), false),
    ] {
        let mut t = terminal(7, 4);
        t.feed(b"abc def").unwrap();
        let a = shot(&mut t);
        let h = select(&mut t, 1, at(&a, 0, 0), 0, 3);
        t.feed(bytes).unwrap();
        assert_eq!(
            matches!(text(&mut t, h), Outcome::Done(s) if s == "abc"),
            kept
        );
    }

    // Freezing never fails because a selection did.
    let mut t = terminal(20, 4);
    t.feed(b"abc").unwrap();
    for serial in 1..6 {
        let a = shot(&mut t);
        select(&mut t, serial, at(&a, 0, 0), 0, 3);
        t.feed(format!("\r{serial}{serial}{serial}").as_bytes())
            .unwrap();
        shot(&mut t);
        assert!(spans(&t).is_none());
    }

    // Viewport changes alone keep the selection.
    let mut t = terminal(20, 4);
    for i in 0..8 {
        t.feed(format!("line{i}\r\n").as_bytes()).unwrap();
    }
    let a = shot(&mut t);
    let h = select(&mut t, 1, at(&a, 1, 0), 0, 5);
    for first in [-2, 0, -3, 0] {
        shot_at(&mut t, first);
        assert_eq!(done(text(&mut t, h)), "line6");
    }

    // Screen switches, reflow, reset, erased history and eviction revoke.
    type Step = fn(&mut Terminal);
    let steps: [Step; 5] = [
        |t| drop(t.feed(b"\x1b[?1049h").unwrap()),
        |t| {
            drop(
                t.resize(
                    Size {
                        cols: 15,
                        rows: 4,
                        cell_width: 8,
                        cell_height: 16,
                    },
                    None,
                )
                .unwrap(),
            )
        },
        |t| drop(t.reset().unwrap()),
        |t| drop(t.feed(b"\x1b[3J").unwrap()),
        |t| drop(t.feed("\r\n".repeat(30).as_bytes()).unwrap()),
    ];
    for step in steps {
        let mut t = Terminal::new(
            Size {
                cols: 20,
                rows: 4,
                cell_width: 8,
                cell_height: 16,
            },
            12,
        )
        .unwrap();
        t.feed(b"0\r\n1\r\n2\r\n3\r\n4\r\n5\r\nabc").unwrap();
        let a = shot(&mut t);
        select(&mut t, 1, at(&a, 3, 0), 0, 3);
        step(&mut t);
        assert!(spans(&t).is_none());
    }
}

#[test]
fn identities_watermarks_and_origins() {
    let mut t = terminal(20, 4);
    t.feed(b"abc def\r\nghi").unwrap();
    let a = shot(&mut t);
    // The watermark is the last frame issued before the commit.
    let p = probe(&mut t, 1, at(&a, 0, 1));
    let h = done(
        t.commit_selection(&p, vec![span(0, 0, 3)], Kind::Entity, 0xabc)
            .unwrap(),
    );
    assert_eq!(h.after_frame, a.frame_id);
    let next = t.freeze_frame(request(0), 64 << 20).unwrap();
    assert!(next.stamp().frame_id > h.after_frame);
    assert!(!next.snapshot.rows[0].marks.is_empty());
    // The frame carries the record; damage to it is rejected.
    let mut bytes = parts(&next);
    assert_eq!(
        decode(&bytes, None).unwrap().meta.selection,
        (h.id, h.revision, 2, [0, 0, 0, 2])
    );
    for (offset, value) in [(16, 4), (16, 0), (8, 0)] {
        let at = super::super::wire::HEADER - 33 + next.stamp().session_id.len() + offset;
        let saved = bytes[0][at];
        bytes[0][at] = value;
        assert!(decode(&bytes, None).is_err());
        bytes[0][at] = saved;
    }
    // A corrupt history depth is refused before the record is checked against it.
    let depth = super::super::wire::HEADER - 33 + next.stamp().session_id.len() - 1050;
    let saved: [u8; 4] = bytes[0][depth..depth + 4].try_into().unwrap();
    assert_eq!(
        i32::from_le_bytes(saved),
        decode(&bytes, None).unwrap().meta.history
    );
    bytes[0][depth..depth + 4].copy_from_slice(&i32::MIN.to_le_bytes());
    assert!(decode(&bytes, None).is_err());
    bytes[0][depth..depth + 4].copy_from_slice(&saved);
    t.confirm_frame(next.stamp()).unwrap();

    // A drag advances the revision; the old pair no longer names it.
    let moved = done(t.drag_selection(B, 2, h.id, false, at(&a, 0, 5)).unwrap());
    assert_eq!((moved.id, moved.revision), (h.id, h.revision + 1));
    assert_eq!(rejected(text(&mut t, h)), Reject::Superseded);
    let stale = t.selection_origin(B, h.id, h.revision).unwrap();
    assert_eq!(rejected(stale), Reject::Superseded);
    t.feed(b"\r\n1\r\n2\r\n3").unwrap();
    assert!(shift(&t) > 0);
    assert_eq!(done(text(&mut t, moved)), "abc de");
    let frame = t.freeze_frame(request(0), 64 << 20).unwrap();
    let record = decode(&parts(&frame), None).unwrap().meta.selection;
    assert_eq!(record, (moved.id, moved.revision, 1, [-1, 0, -1, 5]));

    // The touch follows history and the mark survives; ranges carry none.
    let mut t = terminal(20, 4);
    t.feed(b"abc def\r\nghi").unwrap();
    let a = shot(&mut t);
    let p = probe(&mut t, 1, at(&a, 1, 1));
    let h = done(
        t.commit_selection(&p, vec![span(1, 0, 3)], Kind::Entity, 0xabc)
            .unwrap(),
    );
    t.feed(b"\r\n1\r\n2\r\n3").unwrap();
    let moved = shift(&t) as i32;
    let origin = done(t.selection_origin(B, h.id, h.revision).unwrap());
    assert_eq!(
        (origin.point, origin.mark),
        (
            Point {
                row: 1 - moved,
                col: 1
            },
            0xabc
        )
    );
    assert_eq!(origin.basis, t.basis());
    let a = shot(&mut t);
    let p = probe(&mut t, 2, at(&a, 0, 0));
    let h = done(
        t.commit_selection(&p, vec![span(0, 0, 1)], Kind::Range, 0xabc)
            .unwrap(),
    );
    assert_eq!(
        done(t.selection_origin(B, h.id, h.revision).unwrap()).mark,
        0
    );
}

#[test]
fn samples_share_the_basis_of_the_next_frame() {
    // Anchors, probes and origins sample the same basis a frame reports.
    let mut t = terminal(20, 4);
    for i in 0..6 {
        t.feed(format!("line{i}\r\n").as_bytes()).unwrap();
    }
    let basis = |s: &VtFrameStamp| Basis {
        alternate: s.alternate,
        screen_epoch: s.screen_epoch,
        history_generation: s.history_generation,
        shift: s.shift,
    };
    let anchor = t.cursor_anchor().unwrap();
    let a = shot(&mut t);
    assert_eq!(anchor.basis, basis(&a));
    assert_eq!(anchor.row, t.frames.published.as_ref().unwrap().cursor.row);
    let p = probe(&mut t, 1, at(&a, 0, 0));
    assert_eq!(p.basis, basis(&a));
    let h = done(commit(&mut t, &p, &[(0, 0, 5)], Kind::Entity));
    let origin = done(t.selection_origin(B, h.id, h.revision).unwrap());
    let b = shot(&mut t);
    assert_eq!(origin.basis, basis(&b));
    t.feed(b"\x1b[1;1H\r\n").unwrap();
    assert_eq!(t.cursor_anchor().unwrap().row, 1);
}

#[test]
fn digests_match_content_and_history_does_not_move() {
    // Digests of frozen rows, reused ones included, equal fresh ones.
    let mut t = terminal(12, 4);
    let mut previous = 0;
    for chunk in [
        &b"\x1b]8;;urn:a\x07link\x1b]8;;\x07 \x1b[31mred\r\n"[..],
        "界e\u{301} ab\x1b[1;12H界\r\n".as_bytes(),
        b"0123456789abcdef\r\n",
        b"tail",
    ] {
        t.feed(chunk).unwrap();
        for first in [0, -1] {
            if first < -(t.history().unwrap() as i32) {
                continue;
            }
            let q = VtFrameRequest {
                first_row: first,
                ..request(previous)
            };
            let frame = t.freeze_frame(q, 64 << 20).unwrap();
            let digests = Terminal::frame_digests(&frame);
            for (i, &digest) in digests.iter().enumerate() {
                assert_eq!(t.current_digest(first + i as i32).unwrap(), digest);
            }
            t.confirm_frame(frame.stamp()).unwrap();
            previous = frame.stamp().frame_id;
        }
    }
    // §9: within one generation history rows keep their digests, and the
    // shift translation agrees with a tracked pin.
    let history = t.history().unwrap() as i32;
    let before: Vec<_> = (-history..0)
        .map(|y| t.current_digest(y).unwrap())
        .collect();
    let pin = {
        let native = t.native.as_ref().unwrap();
        native.track(3, (t.screen.0 as i32 - 1) as u32).unwrap()
    };
    let (generation, start) = (t.basis().history_generation, shift(&t));
    t.feed(b"\r\nmore\r\nlines").unwrap();
    let delta = (shift(&t) - start) as i32;
    assert!(delta > 0 && t.basis().history_generation == generation);
    for (i, digest) in before.into_iter().enumerate() {
        assert_eq!(
            t.current_digest(-history + i as i32 - delta).unwrap(),
            digest
        );
    }
    assert_eq!(
        pin.resolve(t.screen.0),
        Some(Point {
            row: -1 - delta,
            col: 3
        })
    );
}
