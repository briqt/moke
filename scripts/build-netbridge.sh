#!/usr/bin/env bash
# 构建 netbridge（Go：tailnet 节点、代理与 mosh 中继）的 Android AAR → app/libs/netbridge.aar（不入库）。
#
# 版本全部锁定：Go 优先取 go.mod 的 toolchain，缺省时取 go 行（本机版本不符即失败，不自动下载），
# gomobile/gobind 取 go.mod 的 tool 依赖；-trimpath 与空 buildid 使产物可复现。
# 依赖：上述 Go、Android NDK r30、Android SDK（ANDROID_HOME）、Bash、Python 3 和 GNU coreutils。
# 用法：ANDROID_NDK_HOME=/path/to/ndk bash scripts/build-netbridge.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODULE="$REPO_ROOT/netbridge"
OUT="$REPO_ROOT/app/libs/netbridge.aar"
WORK="$REPO_ROOT/build/netbridge"
VERIFY="$REPO_ROOT/scripts/verify-netbridge.sh"
NDK_VERSION="30.0.16248370"

# Reusing an already verified library needs no compiler or toolchain download.
if verified="$(bash "$VERIFY" check 2>/dev/null)"; then
  printf '%s\n' "$verified"
  exit 0
fi
inputs="$(bash "$VERIFY" fingerprint)"
want="$(sed -n 's/^toolchain //p' "$MODULE/go.mod")"
# Go 规范化会省略冗余 toolchain；此时 go 行是隐式建议，本脚本仍要求精确版本。
if [ -z "$want" ]; then
  version="$(sed -n 's/^go //p' "$MODULE/go.mod")"
  [ -z "$version" ] || want="go$version"
fi
have="$(GOTOOLCHAIN=local go env GOVERSION 2>/dev/null || true)"
[ -n "$want" ] && [ "$have" = "$want" ] || { echo "需要 $want，当前为 ${have:-未安装}"; exit 1; }

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
[ -n "$NDK" ] || NDK="${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/$NDK_VERSION"
[ -d "$NDK" ] || { echo "找不到 NDK $NDK_VERSION，请设置 ANDROID_NDK_HOME"; exit 1; }
grep -Fxq "Pkg.Revision = $NDK_VERSION" "$NDK/source.properties" || { echo "NDK 版本不是 $NDK_VERSION：$NDK"; exit 1; }

# The stand-in below is found through PATH, which a colon would split.
case "$REPO_ROOT" in *:*) echo "仓库路径不能含冒号：$REPO_ROOT"; exit 1 ;; esac

export GOTOOLCHAIN=local GOWORK=off GOFLAGS="-trimpath -buildvcs=false -mod=readonly" CGO_ENABLED=1 ANDROID_NDK_HOME="$NDK"
# Every step reads the pinned local module cache only, whatever the machine is set to.
export GOPROXY=off GONOPROXY=none GOSUMDB=off GOVCS="*:off"
mkdir -p "$WORK/bin" "$(dirname "$OUT")/netbridge-artifacts"
STAGE="$(mktemp -d "$(dirname "$OUT")/netbridge-artifacts/aar.XXXXXXXX")"
LINK_DIR=""
complete=false
cleanup() {
  # Complete generations may already be the atomic publication target. Never
  # remove one on interruption after rename; incomplete ones are unpublished.
  if [ "$complete" = false ]; then rm -rf -- "$STAGE"; fi
  if [ -n "$LINK_DIR" ]; then rm -rf -- "$LINK_DIR"; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Audit the Android build graph and host binding tools from the pinned local module cache.
case "$(uname -s)" in
  Linux) host_tag=linux-x86_64 ;;
  Darwin) host_tag=darwin-x86_64 ;;
  *) echo "Unsupported NDK host" >&2; exit 1 ;;
esac
cc="$NDK/toolchains/llvm/prebuilt/$host_tag/bin/aarch64-linux-android30-clang"
[ -x "$cc" ] || { echo "Missing Android arm64 compiler: $cc" >&2; exit 1; }
(
  cd "$MODULE"
  format='{{with .Module}}{{if not .Main}}{{.Path}}{{"\t"}}{{.Version}}{{"\t"}}{{.Dir}}{{"\t"}}{{$.Dir}}{{end}}{{end}}'
  list_deps() {
    go list -deps -f "$format" "$@" || {
      echo 'Offline dependency enumeration failed. Populate the cache with: (cd netbridge && go mod download)' >&2
      return 1
    }
  }
  # The generated entry point also links the binding support.
  GOOS=android GOARCH=arm64 CC="$cc" list_deps golang.org/x/mobile/bind/java . > "$STAGE/linked.tsv"
  list_deps golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind > "$STAGE/tools.tsv"
)

cache_dir="$(cd "$MODULE" && go env GOMODCACHE)"
goroot="$(go env GOROOT)"
python3 -B - "$STAGE" "$cache_dir" "$REPO_ROOT/scripts" "$goroot" "$want" <<'PY_LICENSE'
from pathlib import Path
import os
import re
import sys

allowed = re.compile(
    r"Apache License,? (?:Version )?2\.0|Permission is hereby granted,? free of charge|"
    r"Redistribution and use in source and binary forms|Permission to use, copy, modify, and|"
    r"Mozilla Public License,? (?:Version |v\. )?2\.0|"
    r"This is free and unencumbered software released into the public domain|SPDX-License-Identifier: Unlicense\b", re.I)
mpl_title = re.compile(r"\bMozilla Public License,? (?:Version |v\. )?2\.0\b", re.I)
mpl_secondary = re.compile(
    r'1\.12\. ["“]Secondary License["”] means either the GNU General Public License, Version 2\.0, '
    r'the GNU Lesser General Public License, Version 2\.1, the GNU Affero General Public License, '
    r'Version 3\.0, or any later versions of those licenses\.', re.I)
copyleft = re.compile(
    r"\bGNU (?:Affero |Lesser |Library )?General Public License\b|"
    r"\b(?:AGPL|LGPL|GPL)(?:-[123]|\s*(?:v(?:ersion)?\s*)?[23])(?:\.\d+)?\b|\b(?:AGPL|LGPL)\b", re.I)
# A negative comparison in a permissive notice does not grant a second license.
negative_reference = re.compile(r"\b(?:not (?:licensed|distributed) under|unlike) (?:the )?(?:" + copyleft.pattern + r")", re.I)

def walk_error(error):
    raise error

stage, cache = Path(sys.argv[1]), Path(sys.argv[2]).resolve()
linked, tools = ({tuple(row.split("\t")) for row in (stage / name).read_text().splitlines() if row}
                 for name in ("linked.tsv", "tools.tsv"))
modules = sorted({row[:3] for row in linked | tools})
for module, version, directory in modules:
    root = Path(directory)
    if not version or not root.is_absolute() or not root.is_dir() or not root.resolve().is_relative_to(cache):
        sys.exit(f"Missing cached dependency: {module}@{version}")
    approved = False
    for parent, dirs, files in os.walk(root, onerror=walk_error):
        dirs.sort()
        parts = Path(parent).relative_to(root).parts
        collections = ("licenses", "licences")
        in_collection = any(part.lower() in collections for part in parts)
        for name in sorted(files):
            if not in_collection and not name.lower().startswith(("license", "licence", "copying", "unlicense")):
                continue
            path = Path(parent, name)
            content = " ".join(path.read_text(encoding="utf-8", errors="replace").split())
            if mpl_title.search(content):
                # MPL 2.0 defines these names without granting any secondary license here.
                content = mpl_secondary.sub("", content, count=1)
            if copyleft.search(negative_reference.sub("", content)):
                sys.exit(f"Disallowed license: {module}@{version} ({path.relative_to(root)})")
            module_license = not parts or parts[0].lower() in collections
            if module_license and path.suffix.lower() != ".go" and allowed.search(content):
                approved = True
    if not approved:
        sys.exit(f"Missing or unrecognized root license: {module}@{version}")
print(f"License check passed for {len(modules)} Go modules")

# Bundle the notices of the linked packages, from each package up to the root of its module.
sys.path.insert(0, sys.argv[3])
from notices import collect, license_files, write

# Some distributions keep the license next to the toolchain instead of in it.
goroot = Path(sys.argv[4])
toolchain = next((text for p in (goroot / "LICENSE", goroot.parent / "LICENSE") if p.is_file()
                  for text in [p.read_text(encoding="utf-8")] if "The Go Authors" in text), None)
if toolchain is None:
    sys.exit(f"No license file for Go in {goroot}")
entries = [("Go " + sys.argv[5].removeprefix("go"), toolchain)]
folders = {}
for module, version, directory, package in sorted(linked):
    root, folder = Path(directory), Path(package)
    known = folders.setdefault((module, version), [root])
    while folder != root and folder not in known:
        known.append(folder)
        folder = folder.parent
for (module, version), known in folders.items():
    if not license_files(known[0]):
        known += [d for d in sorted(known[0].iterdir()) if d.name.lower() in ("licenses", "licences")]
    entries += collect(f"{module} {version}", known)
write(stage / "go.txt", entries)
PY_LICENSE
rm "$STAGE/linked.tsv" "$STAGE/tools.tsv"

(cd "$MODULE" && GOBIN="$WORK/bin" go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind)

# gomobile builds in a temporary module and would let `go mod tidy` fill in its go.sum, reading
# several hundred files that no checksum here covers. Give it this module's own go.mod and
# go.sum instead. The build then fails on any input they do not lock, and needs no network.
real_go="$(command -v go)"
mkdir "$STAGE/bin"
{
  printf '#!/usr/bin/env bash\nset -euo pipefail\ngo=%q module=%q\n' "$real_go" "$MODULE"
  cat <<'SHIM'
[ "${1:-} ${2:-}" = 'mod tidy' ] || exec "$go" "$@"
path="$(sed -n 's/^module //p' "$module/go.mod")"
cp "$module/go.mod" "$module/go.sum" .
exec "$go" mod edit -module=gobind -replace="$path=$module" \
  -require="$path@v0.0.0-00010101000000-000000000000" go.mod
SHIM
} > "$STAGE/bin/go"
chmod +x "$STAGE/bin/go"

echo "==> gomobile bind（$want，NDK $NDK_VERSION，arm64，API 30）"
candidate="$STAGE/netbridge.aar"
(cd "$MODULE" && PATH="$STAGE/bin:$WORK/bin:$PATH" gomobile bind \
  -target=android/arm64 -androidapi=30 -javapkg=com.briqt.moke.go \
  -ldflags="-s -w -buildid=" -o "$candidate" .)
rm -f "${candidate%.aar}-sources.jar" "$STAGE/bin/go"
rmdir "$STAGE/bin"
python3 - "$candidate" "$STAGE/go.txt" <<'PY_ASSET'
import sys, zipfile
from pathlib import Path

with zipfile.ZipFile(sys.argv[1], "a") as aar:
    aar.writestr(zipfile.ZipInfo("assets/notices/go.txt"), Path(sys.argv[2]).read_bytes(), zipfile.ZIP_DEFLATED)
PY_ASSET
rm "$STAGE/go.txt"
bash "$VERIFY" record "$candidate" "$inputs"

# A single rename publishes the immutable AAR and its adjacent fingerprint as
# one generation. A failed/interrupted bind never removes the previous AAR.
complete=true
LINK_DIR="$(mktemp -d "$(dirname "$OUT")/.netbridge-publish.XXXXXXXX")"
ln -s "netbridge-artifacts/$(basename "$STAGE")/netbridge.aar" "$LINK_DIR/netbridge.aar"
mv -f -- "$LINK_DIR/netbridge.aar" "$OUT"
bash "$VERIFY" check
echo "==> 完成：$OUT（$(du -h "$candidate" | cut -f1)）"
