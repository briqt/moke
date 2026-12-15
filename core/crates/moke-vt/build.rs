// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::{env, path::PathBuf};

fn main() {
    let platform = match env::var("TARGET").unwrap().as_str() {
        "aarch64-apple-darwin" => "host",
        "aarch64-linux-android" => "android",
        target => panic!("unsupported target: {target}"),
    };
    println!("cargo:rerun-if-env-changed=MOKE_VT_NATIVE");
    let root = env::var_os("MOKE_VT_NATIVE")
        .expect("missing MOKE_VT_NATIVE: use this feature only through scripts/vt-review/build.sh");
    let dir = PathBuf::from(root).join(platform);
    let archive = dir.join("libghostty-vt.a");
    assert!(archive.is_file(), "missing {}", archive.display());
    println!("cargo:rerun-if-changed={}", archive.display());
    println!("cargo:rustc-link-search=native={}", dir.display());
    println!("cargo:rustc-link-lib=static=ghostty-vt");
}
