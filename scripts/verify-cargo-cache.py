"""Discard registry archives not covered by the workspace lock before Cargo runs."""
import hashlib
from pathlib import Path
import re
import sys
import tomllib


def checksums():
    lock = Path(__file__).resolve().parents[1] / "core/Cargo.lock"
    with lock.open("rb") as stream:
        packages = tomllib.load(stream)["package"]
    expected = {}
    for package in packages:
        if not package.get("source", "").startswith("registry+"):
            continue
        name = f"{package['name']}-{package['version']}.crate"
        digest = package["checksum"]
        if not re.fullmatch("[0-9a-f]{64}", digest) or expected.setdefault(name, digest) != digest:
            sys.exit(f"Invalid or conflicting checksum for {name}")
    if not expected:
        sys.exit("No registry checksums in Cargo.lock")
    return expected


def main():
    expected = checksums()
    cache = Path.home() / ".cargo/registry/cache"
    checked = removed = 0
    if cache.is_symlink():
        sys.exit("Refusing a symlinked registry cache")
    if cache.exists():
        for registry in cache.iterdir():
            if registry.is_symlink():
                sys.exit("Refusing a symlinked registry directory")
            if not registry.is_dir():
                continue
            for archive in registry.glob("*.crate"):
                checked += 1
                if not archive.is_symlink() and archive.is_file():
                    with archive.open("rb") as stream:
                        digest = hashlib.file_digest(stream, "sha256").hexdigest()
                    if expected.get(archive.name) == digest:
                        continue
                archive.unlink()
                removed += 1
    print(f"Cargo archives checked={checked} removed={removed}")


if __name__ == "__main__":
    main()
