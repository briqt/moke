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
    let root = PathBuf::from(root);
    let dir = root.join(platform);
    let headers = root.join("include");
    println!("cargo:rerun-if-changed={}", headers.display());
    println!("cargo:rerun-if-changed=src/bridge.c");
    println!("cargo:rerun-if-changed=src/input_probe.c");
    let mut build = cc::Build::new();
    if cfg!(feature = "replay") {
        build.file("src/input_probe.c").define("VT_REPLAY", None);
    }
    build
        .include(headers)
        .file("src/bridge.c")
        .std("c11")
        .flag("-fvisibility=hidden")
        .compile("vt_bridge");
    let archive = dir.join("libghostty-vt.a");
    assert!(archive.is_file(), "missing {}", archive.display());
    println!("cargo:rerun-if-changed={}", archive.display());
    println!("cargo:rustc-link-search=native={}", dir.display());
    println!("cargo:rustc-link-lib=static=ghostty-vt");
}
