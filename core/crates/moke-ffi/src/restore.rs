// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_sync::restore_apply::{self as apply, RestoreOverall, RestoreStep};
use moke_sync::restore_plan::RestoreOptions;

#[uniffi::remote(Record)]
pub struct RestoreOptions {
    pub replace: bool,
    pub hosts: bool,
    pub networks: bool,
    pub keys: bool,
    pub fingerprints: bool,
    pub default_device_name: String,
}

#[uniffi::remote(Enum)]
pub enum RestoreStep {
    Committed,
    Unchanged,
    Partial,
    Skipped,
    Failed,
}

#[uniffi::remote(Enum)]
pub enum RestoreOverall {
    AllSucceeded,
    PartlyRestored,
    Failed,
}

#[uniffi::export]
pub fn summarize_restore(steps: Vec<RestoreStep>) -> RestoreOverall {
    apply::summarize_restore(&steps)
}
