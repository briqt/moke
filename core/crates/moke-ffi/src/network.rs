// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::network::{names, url};

/// Whether a network form accepts this control server address.
#[uniffi::export]
pub fn form_control_url(text: String) -> bool {
    url::valid(&text)
}

/// The device name a tailnet node registers with when none was entered.
#[uniffi::export]
pub fn generated_device_name(model: String) -> String {
    names::default_device_name(&model)
}
