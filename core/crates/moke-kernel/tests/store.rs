// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_kernel::store::*;

#[test]
fn only_a_live_conditional_edit_can_commit() {
    let v = Version(1);
    for (snapshot, fenced, live, expected) in [
        (Snapshot::Unreadable, false, true, Err(Outcome::Unreadable)),
        (Snapshot::Missing(v), false, true, Ok(())),
        (Snapshot::Values(v, ""), false, true, Err(Outcome::Conflict)),
        (
            Snapshot::Values(v, "old"),
            false,
            false,
            Err(Outcome::Conflict),
        ),
        (
            Snapshot::Values(Version(2), "old"),
            false,
            true,
            Err(Outcome::Conflict),
        ),
        (
            Snapshot::Values(v, "old"),
            true,
            true,
            Err(Outcome::Unknown),
        ),
        (Snapshot::Values(v, "old"), false, true, Ok(())),
    ] {
        assert_eq!(
            check(&snapshot, v, fenced, |s| live
                && matches!(
                    s,
                    Snapshot::Missing(_) | Snapshot::Values(_, "old")
                )),
            expected
        );
    }
}
