// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use save::{
    SaveEvidence, SaveField, SaveLink, SaveReason, SaveRequest, SaveResult::*, SaveStage::*,
};

fn attrs(size: u64, mode: u32) -> SftpAttrs {
    SftpAttrs {
        size: Some(size),
        mode: Some(mode),
        uid: Some(0),
        gid: Some(0),
        mtime: Some(0),
    }
}

async fn metadata(peer: &mut DuplexStream, id: u32, a: &SftpAttrs) {
    let owner: Vec<u32> = a.uid.into_iter().chain(a.gid).collect();
    peer.write_u32(29 + 4 * owner.len() as u32).await.unwrap();
    peer.write_u8(105).await.unwrap();
    peer.write_u32(id).await.unwrap();
    let flags = if owner.is_empty() { 13 } else { 15 };
    peer.write_u32(flags).await.unwrap();
    peer.write_u64(a.size.unwrap()).await.unwrap();
    for value in owner
        .into_iter()
        .chain([a.mode.unwrap(), 0, a.mtime.unwrap()])
    {
        peer.write_u32(value).await.unwrap();
    }
}

async fn name(peer: &mut DuplexStream, id: u32, value: &str) {
    peer.write_u32(21 + value.len() as u32).await.unwrap();
    peer.write_u8(104).await.unwrap();
    for n in [id, 1, value.len() as u32] {
        peer.write_u32(n).await.unwrap();
    }
    peer.write_all(value.as_bytes()).await.unwrap();
    peer.write_u64(0).await.unwrap();
}

#[derive(Default, Debug)]
struct Trace {
    live: Vec<u8>,
    temp: Option<Vec<u8>>,
    opens: usize,
    truncations: usize,
    renames: usize,
    removes: usize,
    closes: usize,
    writes: usize,
    masks: Vec<u32>,
    /// Whose the new file is, and what it was to be given.
    owner: (u32, u32),
    owners: Vec<(u32, u32)>,
}

fn original() -> SaveEvidence {
    SaveEvidence {
        path: "/dir/file".into(),
        link: None,
        attrs: Some(attrs(3, 0o100640)),
        recreate_mask: None,
        folder: Some("/real".into()),
    }
}

async fn run(case: &str, mut expected: SaveEvidence, bytes: &[u8]) -> (save::SaveResult, Trace) {
    let inplace = case.starts_with("direct");
    let (client, _file, mut peer) = fixture_with_limits(!inplace, BLOCK as u64).await;
    let mut trace = Trace {
        live: b"old".to_vec(),
        ..Default::default()
    };
    // Another group for the new file, and another owner. The original is 0:0.
    trace.owner = match case {
        _ if case.starts_with("group") || case.starts_with("untold") => (0, 9),
        _ if case.starts_with("owner") => (5, 9),
        _ => (0, 0),
    };
    let mut mask = match case {
        "zero" => 0,
        _ if case.ends_with("public") => 0o644,
        _ => 0o640,
    };
    if mask != 0o640 {
        expected.attrs = Some(attrs(3, 0o100000 | mask));
    }
    let link = case.starts_with("link");
    if link {
        expected.link = Some(SaveLink {
            raw: "file2".into(),
            resolved: "/dir/file2".into(),
        });
    }
    let mut missing = case.starts_with("missing");
    let target = expected.path.clone();
    let save = client.save_text(SaveRequest {
        path: target.clone(),
        expected,
        bytes: bytes.into(),
        review_only: case == "review",
    });
    tokio::pin!(save);
    let mut temp_path = String::new();
    let mut temp_mode = 0;
    let mut checks = 0;
    let mut committed = false;
    let mut live_owner = (0, 0);
    loop {
        let packet = tokio::select! {
            result = &mut save => return (result, trace),
            packet = request(&mut peer) => packet,
        };
        let id = packet.get_request_id();
        let live_attrs = SftpAttrs {
            uid: Some(live_owner.0),
            gid: Some(live_owner.1),
            ..attrs(trace.live.len() as u64, 0o100000 | mask)
        };
        let temp_attrs = || SftpAttrs {
            uid: Some(trace.owner.0),
            gid: Some(trace.owner.1),
            ..attrs(
                trace.temp.as_ref().unwrap().len() as u64,
                0o100000 | temp_mode,
            )
        };
        // The old file itself was opened, not the new one.
        let direct = match &packet {
            Packet::Open(p) => p.filename.as_bytes() == target.as_bytes(),
            Packet::Fstat(p) => p.handle.as_bytes() == [3],
            Packet::FSetStat(p) => p.handle.as_bytes() == [3],
            Packet::Write(p) => p.handle.as_bytes() == [3],
            Packet::Close(p) => p.handle.as_bytes() == [3],
            _ => false,
        };
        let code = match packet {
            Packet::Lstat(p) if p.path.as_bytes() == target.as_bytes() => {
                checks += 1;
                if case == "lookup" || (committed && case == "refresh") {
                    3
                } else if case == "cancel-before" || (committed && case == "cancel-after") {
                    client.abort();
                    return (save.await, trace);
                } else if missing {
                    2
                } else {
                    let mut a = live_attrs;
                    if link || (case == "switch" && checks == 3) {
                        a.mode = Some(0o120777);
                    }
                    if case == "changed" {
                        a.mtime = Some(1);
                    }
                    if case == "changed-again" {
                        a.mtime = Some(2);
                    }
                    if case == "special" {
                        a.mode = Some(0);
                    }
                    if case == "refresh-mismatch" && committed {
                        a.size = Some(100);
                    }
                    if case == "direct-overtaken" && committed {
                        a.mtime = Some(1);
                    }
                    metadata(&mut peer, id, &a).await;
                    continue;
                }
            }
            Packet::Lstat(p) => {
                assert_eq!(p.path.as_bytes(), temp_path.as_bytes());
                if case == "denied" {
                    2
                } else {
                    let a = if matches!(case, "collision" | "swap-temp") {
                        attrs(3, 0o120777)
                    } else {
                        temp_attrs()
                    };
                    metadata(&mut peer, id, &a).await;
                    continue;
                }
            }
            Packet::ReadLink(_) => {
                name(
                    &mut peer,
                    id,
                    if case == "link-changed" && checks == 3 {
                        "other"
                    } else {
                        "file2"
                    },
                )
                .await;
                continue;
            }
            // Asked right before the entry, `checks` of which were looked at.
            Packet::RealPath(p) if p.path.as_bytes() == b"/dir" => {
                let turned = match case {
                    "turned" | "missing-turned" => true,
                    "turned-while-writing" | "direct-turned" => checks == 2,
                    "turned-after" => committed,
                    _ => false,
                };
                let refusal = match case {
                    "unresolved" => Some(8),
                    "missing-unresolved" => Some(2),
                    "unresolved-while-writing" | "direct-unresolved" if checks == 2 => Some(3),
                    _ => None,
                };
                if let Some(code) = refusal {
                    status(&mut peer, id, code).await;
                } else {
                    name(&mut peer, id, if turned { "/other" } else { "/real" }).await;
                }
                continue;
            }
            Packet::RealPath(_) => {
                name(&mut peer, id, "/dir/file2").await;
                continue;
            }
            Packet::Stat(_) if case == "link-dangling" => 2,
            Packet::Stat(_) => {
                metadata(&mut peer, id, &live_attrs).await;
                continue;
            }
            Packet::Open(p) => {
                trace.opens += 1;
                if direct {
                    assert_eq!(p.pflags.bits(), 2);
                    assert!(p.attrs.permissions.is_none());
                    // Nothing was sent yet, wherever it goes.
                    assert!(trace.temp.as_ref().is_none_or(Vec::is_empty));
                    if case.contains("readonly") {
                        status(&mut peer, id, 3).await;
                        continue;
                    }
                } else {
                    assert_eq!(p.pflags.bits(), 42);
                    temp_path = p.filename.into_string().unwrap();
                    assert!(temp_path.starts_with("/dir/.moke-tmp-"));
                    temp_mode = p.attrs.permissions.unwrap();
                    assert_eq!(temp_mode, if missing { 0o400 } else { mask & 0o600 });
                    if matches!(case, "denied" | "collision" | "open-failed") {
                        status(&mut peer, id, if case == "open-failed" { 4 } else { 3 }).await;
                        continue;
                    }
                    if case == "wide" {
                        temp_mode |= 4;
                    }
                    trace.temp = Some(vec![]);
                }
                peer.write_u32(10).await.unwrap();
                peer.write_u8(102).await.unwrap();
                peer.write_u32(id).await.unwrap();
                peer.write_u32(1).await.unwrap();
                peer.write_u8(if direct { 3 } else { 2 }).await.unwrap();
                continue;
            }
            Packet::Fstat(_) if case == "stat-failed" => 4,
            Packet::Fstat(_) if case == "direct-unwitnessed" && trace.writes > 0 => 4,
            Packet::Fstat(_) => {
                let mut a = if case == "direct-mismatch" {
                    attrs(9, 0o100640)
                } else if direct {
                    live_attrs
                } else {
                    temp_attrs()
                };
                if case.starts_with("untold") {
                    (a.uid, a.gid) = (None, None);
                }
                metadata(&mut peer, id, &a).await;
                continue;
            }
            Packet::FSetStat(p) if p.attrs.uid.is_some() => {
                assert!(!direct && p.attrs.permissions.is_none() && p.attrs.size.is_none());
                // Before anybody else may open it, or could find anything in it.
                assert_eq!((temp_mode & 0o077, trace.writes), (0, 0));
                let owner = (p.attrs.uid.unwrap(), p.attrs.gid.unwrap());
                trace.owners.push(owner);
                match case {
                    "group-given" => trace.owner = owner,
                    // Given to the group alone.
                    _ if case.starts_with("owner") && owner.0 == 5 => trace.owner = owner,
                    _ => {}
                }
                if owner == trace.owner || case == "group-ignored" {
                    0
                } else {
                    3
                }
            }
            Packet::FSetStat(p) if direct => {
                assert_eq!(p.attrs.size, Some(0));
                assert!(p.attrs.permissions.is_none());
                trace.truncations += 1;
                if case == "direct-rejected" {
                    3
                } else {
                    trace.live.clear();
                    if case == "direct-lost" {
                        client.abort();
                        return (save.await, trace);
                    }
                    0
                }
            }
            Packet::FSetStat(p) => {
                assert!(p.attrs.size.is_none());
                trace.masks.push(p.attrs.permissions.unwrap());
                if case == "chmod" {
                    3
                } else {
                    temp_mode = p.attrs.permissions.unwrap();
                    0
                }
            }
            Packet::Write(p) => {
                trace.writes += 1;
                if case == "write"
                    || case == "direct-write"
                    || (case == "second-batch" && p.offset >= MAX_BATCH as u64)
                {
                    4
                } else {
                    let dest = if direct {
                        &mut trace.live
                    } else {
                        trace.temp.as_mut().unwrap()
                    };
                    assert_eq!(p.offset, dest.len() as u64);
                    dest.extend(p.data);
                    0
                }
            }
            Packet::Close(_) => {
                trace.closes += 1;
                committed = direct;
                if matches!(case, "close" | "direct-close") {
                    4
                } else {
                    0
                }
            }
            Packet::Extended(p) => {
                assert_eq!(p.request, extensions::POSIX_RENAME);
                assert!(!missing);
                assert_eq!(trace.closes, 1);
                // Nobody gets in through a group that could not before.
                assert!(trace.owner.1 == 0 || temp_mode & 0o070 == (temp_mode & 0o007) << 3);
                trace.renames += 1;
                match case {
                    "unsupported" => 8,
                    "rename" | "cleanup" => 4,
                    "rename-denied" => 3,
                    _ => {
                        trace.live = trace.temp.take().unwrap();
                        live_owner = trace.owner;
                        committed = true;
                        if case == "lost" {
                            client.abort();
                            return (save.await, trace);
                        }
                        0
                    }
                }
            }
            Packet::Rename(p) => {
                assert!(missing);
                assert_eq!(p.newpath.as_bytes(), target.as_bytes());
                trace.renames += 1;
                missing = false;
                if case == "missing-race" {
                    4
                } else {
                    trace.live = trace.temp.take().unwrap();
                    mask = temp_mode;
                    committed = true;
                    0
                }
            }
            Packet::Remove(p) => {
                assert_eq!(p.filename.as_bytes(), temp_path.as_bytes());
                trace.removes += 1;
                if case == "cleanup" {
                    3
                } else {
                    trace.temp = None;
                    0
                }
            }
            other => panic!("{case}: {other:?}"),
        };
        status(&mut peer, id, code).await;
    }
}

#[test]
fn preparation_errors_never_touch_the_target() {
    block_on(async {
        for case in [
            "lookup",
            "special",
            "link-dangling",
            "collision",
            "open-failed",
            "wide",
            "write",
            "chmod",
            "close",
            "swap-temp",
            "stat-failed",
            "rename",
            "rename-denied",
            "cleanup",
            "direct-mismatch",
            "cancel-before",
            "second-batch",
        ] {
            let data = vec![
                1;
                if case == "second-batch" {
                    MAX_BATCH + 1
                } else {
                    3
                }
            ];
            let (result, trace) = run(case, original(), &data).await;
            let NotWritten { temporary_left, .. } = result else {
                panic!("{case}: {result:?}")
            };
            assert_eq!(trace.live, b"old", "{case}");
            assert_eq!(trace.truncations, 0, "{case}");
            assert_eq!(
                temporary_left,
                matches!(case, "swap-temp" | "stat-failed" | "cleanup")
            );
            assert_eq!(trace.temp.is_some(), temporary_left);
            if matches!(case, "collision" | "swap-temp" | "stat-failed") {
                assert_eq!(trace.removes, 0);
            }
            if case == "wide" {
                assert_eq!(trace.writes, 0);
            }
        }
    });
}

#[test]
fn evidence_is_bound_to_each_confirmation() {
    block_on(async {
        let mut expected = original();
        for case in ["changed", "changed-again", "missing"] {
            let (result, t) = run(case, expected, b"new").await;
            assert_eq!(t.opens, 0);
            let Conflict { observed, .. } = result else {
                panic!("{result:?}")
            };
            expected = observed;
        }
        assert_eq!(expected.recreate_mask, Some(0o600));
        expected.recreate_mask = Some(0o400);
        let (result, t) = run("missing-race", expected.clone(), b"new").await;
        assert!(matches!(result, Conflict { .. }));
        assert_eq!(t.live, b"old");
        assert_eq!(t.removes, 1);
        assert_eq!(t.truncations, 0);
        let (result, t) = run("missing", expected, b"new").await;
        assert!(matches!(result, Committed { .. }));
        assert_eq!(t.masks, [0o400]);
        for case in ["switch", "link-changed", "review"] {
            let (result, t) = run(case, original(), b"new").await;
            assert!(matches!(result, Conflict { .. }), "{case}: {result:?}");
            assert_eq!(t.truncations + t.renames, 0);
            assert!(t.temp.is_none());
            if case == "review" {
                assert_eq!(t.opens, 0);
            }
        }
        let mut incomplete = original();
        let a = incomplete.attrs.as_mut().unwrap();
        a.mode = None;
        a.mtime = None;
        let (result, t) = run("missing", incomplete, b"new").await;
        assert_eq!(t.opens, 0);
        assert_eq!(
            result,
            NotWritten {
                stage: Verify,
                reason: SaveReason::MissingAttributes {
                    fields: vec![SaveField::Mtime, SaveField::Mode]
                },
                temporary_left: false
            }
        );
    });
}

/// The same path, name and attributes, in another directory.
#[test]
fn a_draft_stays_with_the_directory_it_came_from() {
    block_on(async {
        // Before anything is written, right before the new file takes its
        // place, and before the old one is emptied.
        for case in ["turned", "turned-while-writing", "direct-turned"] {
            let (result, t) = run(case, original(), b"new").await;
            let Conflict {
                observed,
                temporary_left: false,
            } = result
            else {
                panic!("{case}: {result:?}")
            };
            assert_eq!(observed.folder.as_deref(), Some("/other"), "{case}");
            assert_eq!(observed.attrs, original().attrs, "{case}");
            assert_eq!((t.renames, t.truncations), (0, 0), "{case}");
            assert!(t.temp.is_none(), "{case}");
            assert_eq!(t.live, b"old", "{case}");
            // The answer to the question that follows names the other one.
            if case == "turned" {
                let (result, t) = run(case, observed, b"new").await;
                assert!(matches!(result, Committed { .. }), "{result:?}");
                assert_eq!(t.live, b"new");
            }
        }
        // What is there now cannot serve as the next baseline.
        let (result, _) = run("turned-after", original(), b"new").await;
        assert!(matches!(result, CommittedNeedsRefresh { .. }), "{result:?}");
        // Where the folder cannot be told for now, nothing is written, and
        // nothing is asked either: a yes would count for any folder.
        for case in [
            "unresolved",
            "missing-unresolved",
            "unresolved-while-writing",
            "direct-unresolved",
        ] {
            let (result, t) = run(case, original(), b"new").await;
            let refusal = NotWritten {
                stage: Verify,
                reason: SaveReason::Failed,
                temporary_left: false,
            };
            assert_eq!(result, refusal, "{case}");
            assert_eq!((t.renames, t.truncations), (0, 0), "{case}");
            assert!(t.temp.is_none(), "{case}");
            assert_eq!(t.live, b"old", "{case}");
        }
        // The next save is checked against the same, and by then finds another
        // folder, with a file like this one or without.
        for (case, there) in [("turned", true), ("missing-turned", false)] {
            let (result, t) = run(case, original(), b"new").await;
            let Conflict { observed, .. } = result else {
                panic!("{case}: {result:?}")
            };
            assert_eq!(observed.folder.as_deref(), Some("/other"), "{case}");
            assert_eq!((observed.attrs.is_some(), t.opens), (there, 0), "{case}");
        }
        // A server that never told is used as before.
        let untold = SaveEvidence {
            folder: None,
            ..original()
        };
        for case in ["unresolved", "normal"] {
            let (result, t) = run(case, untold.clone(), b"new").await;
            assert!(matches!(result, Committed { .. }), "{case}: {result:?}");
            assert_eq!(t.live, b"new", "{case}");
        }
        for (path, parent) in [
            ("/a", "/"),
            ("a", "."),
            ("/a/../b", "/a/.."),
            ("/a/b", "/a"),
        ] {
            assert_eq!(save::folder(path), parent);
        }
    });
}

#[test]
fn only_authorized_fallbacks_truncate_and_only_once() {
    block_on(async {
        for case in ["direct", "denied", "unsupported", "link"] {
            let (result, t) = run(case, original(), b"new text").await;
            assert!(matches!(result, Committed { .. }), "{case}: {result:?}");
            assert_eq!(t.live, b"new text");
            assert_eq!(t.truncations, 1);
            assert_eq!(t.removes, usize::from(case == "unsupported"));
            assert_eq!(t.renames, t.removes);
            assert_eq!(t.closes, t.removes + 1);
        }
        let (result, t) = run("zero", original(), b"").await;
        assert!(matches!(result, Committed { .. }));
        assert_eq!(t.masks, [0]);
        assert_eq!(t.writes, 0);
        assert!(t.live.is_empty());
        let data = vec![7; MAX_BATCH + 7];
        let (result, t) = run("normal", original(), &data).await;
        assert!(matches!(result, Committed { .. }));
        assert_eq!(t.masks, [0o640]);
        assert_eq!(t.live, data);
    });
}

#[test]
fn a_save_lets_nobody_in_and_shuts_nobody_out() {
    block_on(async {
        let given = (0, 0);
        for (case, owners, owner) in [
            ("group-given", vec![given], given),
            // Their own group alone would not be enough: both are readable.
            ("owner-readonly-public", vec![given, (5, 0)], (5, 0)),
            ("group-readonly-public", vec![given], (0, 9)),
        ] {
            let (result, t) = run(case, original(), b"new text").await;
            assert!(matches!(result, Committed { .. }), "{case}: {result:?}");
            assert_eq!((t.owners, t.owner), (owners, owner), "{case}");
            assert_eq!((t.renames, t.truncations, t.removes), (1, 0, 0), "{case}");
            assert_eq!(t.live, b"new text", "{case}");
        }
        // The file itself keeps what the new one cannot be given.
        for case in ["group", "group-ignored", "group-public", "owner"] {
            let (result, t) = run(case, original(), b"new text").await;
            assert!(matches!(result, Committed { .. }), "{case}: {result:?}");
            assert_eq!((t.renames, t.truncations, t.removes), (0, 1, 1), "{case}");
            assert!(t.masks.is_empty() && t.temp.is_none(), "{case}");
            assert_eq!(t.live, b"new text", "{case}");
        }
        for case in ["group-readonly", "owner-readonly"] {
            let (result, t) = run(case, original(), b"new text").await;
            let refusal = NotWritten {
                stage: Permissions,
                reason: SaveReason::Ownership,
                temporary_left: false,
            };
            assert_eq!(result, refusal, "{case}");
            assert_eq!((t.renames, t.truncations, t.writes), (0, 0, 0), "{case}");
            assert!(t.masks.is_empty() && t.temp.is_none(), "{case}");
            assert_eq!(t.live, b"old", "{case}");
        }
        // The owner is told of a path and not of a handle. Nothing shows then
        // whose the new file is, so nobody is let in on the way to refusing.
        for (case, stage, reason) in [
            ("untold", Verify, SaveReason::InvalidTarget),
            ("untold-readonly", Permissions, SaveReason::Ownership),
        ] {
            let (result, t) = run(case, original(), b"new text").await;
            let refusal = NotWritten {
                stage,
                reason,
                temporary_left: false,
            };
            assert_eq!(result, refusal, "{case}");
            assert_eq!((t.renames, t.truncations, t.writes), (0, 0, 0), "{case}");
            assert!(t.masks.is_empty() && t.owners.is_empty(), "{case}");
            assert!(t.temp.is_none(), "{case}");
            assert_eq!(t.live, b"old", "{case}");
        }
        // Once it holds the text, a file that cannot be told apart is left.
        let (result, t) = run("untold-readonly-public", original(), b"new text").await;
        let left = NotWritten {
            stage: Verify,
            reason: SaveReason::InvalidTarget,
            temporary_left: true,
        };
        assert_eq!((result, t.removes), (left, 0));
        assert_eq!(t.live, b"old");
    });
}

#[test]
fn lost_replies_and_post_commit_failures_keep_their_stage() {
    block_on(async {
        for case in [
            "lost",
            "direct-lost",
            "direct-rejected",
            "direct-write",
            "direct-close",
            "direct-overtaken",
            "direct-unwitnessed",
            "refresh",
            "refresh-mismatch",
            "cancel-after",
        ] {
            let (result, t) = run(case, original(), b"edit").await;
            assert_eq!(t.truncations + t.renames, 1);
            assert_eq!(t.removes, 0);
            match case {
                "lost" => assert_eq!(
                    result,
                    Unknown {
                        stage: Rename,
                        temporary_left: true
                    }
                ),
                "direct-lost" => assert_eq!(
                    result,
                    Unknown {
                        stage: Truncate,
                        temporary_left: false
                    }
                ),
                "direct-rejected" => assert!(matches!(
                    result,
                    NotWritten {
                        stage: Truncate,
                        ..
                    }
                )),
                "direct-write" => assert_eq!(result, PossiblyPartial { stage: Write }),
                "direct-close" => assert_eq!(result, PossiblyPartial { stage: Close }),
                _ => assert!(
                    matches!(result, CommittedNeedsRefresh { .. }),
                    "{case}: {result:?}"
                ),
            }
            assert_eq!(
                t.live,
                match case {
                    "direct-rejected" => &b"old"[..],
                    "direct-lost" | "direct-write" => b"",
                    _ => b"edit",
                }
            );
        }
    });
}

#[test]
fn cancellation_before_dispatch_is_not_a_lost_reply() {
    block_on(async {
        let (client, file, _peer) = fixture_with_limits(true, 4).await;
        client.abort();
        let mut started = false;
        assert_eq!(
            client
                .rename_tracked("temp", "target", true, &mut started)
                .await,
            Err(SshError::Cancelled)
        );
        assert!(!started);
        assert_eq!(
            file.set_len_tracked(0, &mut started).await,
            Err(SshError::Cancelled)
        );
        assert!(!started);
    });
}
