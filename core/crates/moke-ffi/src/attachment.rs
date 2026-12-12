// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain as domain;

#[uniffi::export]
pub fn attachment_directory(username: String) -> Option<String> {
    domain::attachment_directory(&username)
}

#[uniffi::export]
pub fn attachment_name(
    display_name: Option<String>,
    mime: Option<String>,
    fallback_stem: String,
) -> String {
    domain::attachment_name(display_name.as_deref(), mime.as_deref(), &fallback_stem)
}

#[uniffi::export]
pub fn attachment_candidate(name: String, attempt: u32) -> String {
    domain::attachment_candidate(&name, attempt)
}

#[uniffi::export]
pub fn attachment_insertion(paths: Vec<String>) -> String {
    domain::attachment_insertion(&paths)
}
