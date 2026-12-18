// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Synchronous adapters for external calling threads only.
use moke_ssh::runtime::SshExecutor;
use std::sync::OnceLock;

pub(crate) fn kernel() -> &'static moke_kernel::Kernel {
    // Leave the slot empty if startup panics so the next caller can retry.
    static KERNEL: OnceLock<moke_kernel::Kernel> = OnceLock::new();
    KERNEL.get_or_init(moke_kernel::Kernel::new)
}

pub(crate) fn wait<F: Future>(executor: &SshExecutor, work: F) -> F::Output {
    assert!(
        tokio::runtime::Handle::try_current().is_err(),
        "blocking entry requires an external thread"
    );
    executor.handle().block_on(work)
}
