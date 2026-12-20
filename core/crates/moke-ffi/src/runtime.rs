// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::sync::OnceLock;

pub(crate) fn kernel() -> &'static moke_kernel::Kernel {
    // Leave the slot empty if startup panics so the next caller can retry.
    static KERNEL: OnceLock<moke_kernel::Kernel> = OnceLock::new();
    KERNEL.get_or_init(moke_kernel::Kernel::new)
}
