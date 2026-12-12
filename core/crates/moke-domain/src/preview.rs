// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

const MB: i64 = 1_000_000;
const PROBE_BYTES: usize = 8 * 1024;
const EDITABLE_TEXT_BYTES: i64 = 5 * MB;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PreviewFormat {
    CodeOrText,
    Markdown,
    Html,
    Svg,
    BitmapImage,
    Pdf,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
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

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct PreviewPlan {
    pub format: PreviewFormat,
    pub read: PreviewRead,
    pub soft_bytes: i64,
    pub hard_bytes: i64,
    pub probe_bytes: i32,
    pub editable_text_bytes: i64,
    pub tail_read_bytes: i32,
}

impl PreviewFormat {
    fn for_name(name: &str) -> Self {
        let extension = name.rsplit_once('.').map_or("", |(_, suffix)| suffix);
        match extension.to_lowercase().as_str() {
            "png" | "jpg" | "jpeg" | "webp" | "gif" | "bmp" | "ico" => Self::BitmapImage,
            "svg" => Self::Svg,
            "pdf" => Self::Pdf,
            "md" | "markdown" => Self::Markdown,
            "html" | "htm" => Self::Html,
            _ => Self::CodeOrText,
        }
    }
}

fn binary_probe(bytes: &[u8]) -> bool {
    match bytes {
        [0xff, 0xfe, 0, 0, ..] | [0, 0, 0xfe, 0xff, ..] => true,
        [0xff, 0xfe, ..] | [0xfe, 0xff, ..] => false,
        _ => bytes.contains(&0),
    }
}

/// None requests the first probe for text. An empty slice is a completed read at EOF.
/// The caller must enforce the returned byte limits while reading a file that may grow.
pub fn plan_preview(
    name: &str,
    size_bytes: i64,
    confirmed: bool,
    probe: Option<&[u8]>,
) -> PreviewPlan {
    use PreviewRead::*;
    let format = PreviewFormat::for_name(name);
    let (text, soft_bytes, hard_bytes) = match format {
        PreviewFormat::BitmapImage | PreviewFormat::Svg => (false, 10 * MB, 100 * MB),
        PreviewFormat::Pdf => (false, 20 * MB, 200 * MB),
        PreviewFormat::CodeOrText | PreviewFormat::Markdown | PreviewFormat::Html => {
            (true, 10 * MB, 50 * MB)
        }
    };
    let read = match probe {
        None if text => Probe,
        Some(bytes) if text && binary_probe(&bytes[..bytes.len().min(PROBE_BYTES)]) => Binary,
        _ if size_bytes > hard_bytes && text => OversizedText,
        _ if size_bytes > hard_bytes => OversizedMedia,
        _ if size_bytes > soft_bytes && !confirmed => Confirm,
        _ if !text => StreamMedia,
        _ if size_bytes > EDITABLE_TEXT_BYTES => StreamText,
        _ => MemoryText,
    };
    PreviewPlan {
        format,
        read,
        soft_bytes,
        hard_bytes,
        probe_bytes: PROBE_BYTES as i32,
        editable_text_bytes: EDITABLE_TEXT_BYTES,
        tail_read_bytes: 512 * 1024,
    }
}

pub fn new_file_preview_format(name: &str) -> Option<PreviewFormat> {
    match PreviewFormat::for_name(name) {
        PreviewFormat::BitmapImage | PreviewFormat::Pdf => None,
        PreviewFormat::Svg => Some(PreviewFormat::CodeOrText),
        format => Some(format),
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PreviewMode {
    Source,
    Preview,
    Edit,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct PreviewTextKind {
    pub format: PreviewFormat,
    pub large: bool,
}

/// Use the actual loaded kind after any switch to streaming. Only text can retain a mode.
pub fn preview_mode(
    loaded: Option<PreviewTextKind>,
    previous: Option<PreviewTextKind>,
    previous_mode: PreviewMode,
) -> PreviewMode {
    let Some(text) = loaded else {
        return PreviewMode::Source;
    };
    if previous_mode != PreviewMode::Edit && previous == Some(text) {
        return previous_mode;
    }
    match text.format {
        PreviewFormat::Html => PreviewMode::Preview,
        PreviewFormat::Markdown if !text.large => PreviewMode::Preview,
        _ => PreviewMode::Source,
    }
}
