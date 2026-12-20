#!/usr/bin/env python3
"""Assert the dependency direction between Rust workspace members.

Only declared dependencies are inspected (no dependency resolution, no network).
Pass --metadata FILE to check a saved `cargo metadata` document instead.
"""
import argparse
import json
import subprocess
import sys
from pathlib import Path

FOUNDATION = {"moke-glyph", "moke-vt", "moke-text", "moke-mosh", "moke-pty", "moke-ssh", "moke-telnet", "moke-sync"}
DOMAIN = {"moke-domain", "moke-kernel"}
EXPORT = {"moke-ffi"}
TOOLS = {"moke-bindgen"}
UNIFFI_OWNERS = {"moke-ffi", "moke-bindgen"}

# member -> workspace members it must not depend on (normal and build dependencies)
FORBIDDEN = {
    "moke-domain": {"moke-kernel", "moke-ffi", "moke-bindgen"},
    "moke-kernel": {"moke-ffi", "moke-bindgen"},
}


def check(metadata):
    members = {p["name"]: p for p in metadata["packages"] if p["id"] in set(metadata["workspace_members"])}
    errors = []
    classified = FOUNDATION | DOMAIN | EXPORT | TOOLS
    for name in sorted(members):
        if name not in classified:
            errors.append(f"{name}: workspace member is not classified; add it to a layer in scripts/verify-core-layering.py")
    for name in sorted(members):
        for dep in members[name]["dependencies"]:
            dname, dev = dep["name"], dep.get("kind") == "dev"
            if dname.startswith("uniffi") and name not in UNIFFI_OWNERS:
                errors.append(f"{name} -> {dname}: uniffi packages are only allowed in moke-ffi and moke-bindgen")
            if dev or dname not in members:
                continue
            if dname in TOOLS:
                errors.append(f"{name} -> {dname}: no member may depend on the generator tool")
            if name in FOUNDATION and dname not in FOUNDATION:
                errors.append(f"{name} -> {dname}: foundation crates may only depend on foundation crates")
            if dname in FORBIDDEN.get(name, ()):
                errors.append(f"{name} -> {dname}: {name} must not depend on {dname}")
    return sorted(set(errors)), len(members)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--metadata", help="read saved cargo metadata JSON instead of running cargo")
    args = parser.parse_args()
    if args.metadata:
        metadata = json.loads(Path(args.metadata).read_text())
    else:
        manifest = Path(__file__).resolve().parents[1] / "core/Cargo.toml"
        out = subprocess.run(
            ["cargo", "metadata", "--no-deps", "--format-version", "1", "--locked", "--manifest-path", str(manifest)],
            # The project toolchain is selected by the working directory.
            check=True, capture_output=True, text=True, cwd=manifest.parent,
        ).stdout
        metadata = json.loads(out)
    errors, count = check(metadata)
    if errors:
        print("Core layering violations:", file=sys.stderr)
        for e in errors:
            print(f"  {e}", file=sys.stderr)
        sys.exit(1)
    print(f"Core layering OK: {count} workspace members")


if __name__ == "__main__":
    main()
