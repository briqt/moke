// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Enum)]
pub enum PreviewFormat {
    CodeOrText,
    Markdown,
    Html,
    Svg,
    BitmapImage,
    Pdf,
}

#[uniffi::remote(Enum)]
pub enum PreviewRead {
    Probe,
    Binary,
    Confirm,
    OversizedText,
    OversizedMedia,
    MemoryText,
    StreamText,
    StreamMedia,
}

#[uniffi::remote(Record)]
pub struct PreviewPlan {
    pub format: PreviewFormat,
    pub read: PreviewRead,
    pub soft_bytes: i64,
    pub hard_bytes: i64,
    pub probe_bytes: i32,
    pub editable_text_bytes: i64,
    pub tail_read_bytes: i32,
}

#[uniffi::remote(Enum)]
pub enum PreviewMode {
    Source,
    Preview,
    Edit,
}

#[uniffi::remote(Record)]
pub struct PreviewTextKind {
    pub format: PreviewFormat,
    pub large: bool,
}

#[uniffi::export]
pub fn plan_preview(
    name: String,
    size_bytes: i64,
    confirmed: bool,
    probe: Option<Vec<u8>>,
) -> PreviewPlan {
    domain::plan_preview(&name, size_bytes, confirmed, probe.as_deref())
}

#[uniffi::export]
pub fn new_file_preview_format(name: String) -> Option<PreviewFormat> {
    domain::new_file_preview_format(&name)
}

#[uniffi::export]
pub fn preview_mode(
    loaded: Option<PreviewTextKind>,
    previous: Option<PreviewTextKind>,
    previous_mode: PreviewMode,
) -> PreviewMode {
    domain::preview_mode(loaded, previous, previous_mode)
}
