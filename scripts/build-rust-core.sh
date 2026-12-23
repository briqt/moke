#!/usr/bin/env bash
# 构建 core/（Rust 通用内核 + UniFFI Kotlin 绑定 + 本机单测动态库）→ app/libs/rust-core（不入库）。
#
# 版本全部锁定：Rust 编译器与目标取 core/rust-toolchain.toml（本机不符即失败，不静默下载），
# 依赖取 core/Cargo.lock（--locked），NDK 锁定 30.0.16248370，同时校验第三方依赖许可证不含传染性
# GPL/LGPL 且产物满足 16 KB 页大小对齐与路径脱敏。
set -euo pipefail

unset RUSTFLAGS CARGO_ENCODED_RUSTFLAGS

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CORE_DIR="$REPO_ROOT/core"
OUT="$REPO_ROOT/app/libs/rust-core"
WORK="$REPO_ROOT/build/rust-target"
ASSET="$REPO_ROOT/app/src/main/assets/build/NOTICES.txt"
VERIFY="$REPO_ROOT/scripts/verify-rust-core.sh"
NDK_VERSION="30.0.16248370"

if [ -d "$HOME/.cargo/bin" ]; then
  export PATH="$HOME/.cargo/bin:$PATH"
fi

# The independent comparison builds only the distributed files in a fresh tree.
distribution=false
if [[ ${1:-} == --distribution-only ]]; then
  [[ $# == 1 ]] || { echo "Distribution rebuilds do not accept cache options" >&2; exit 2; }
  distribution=true
elif verified="$(bash "$VERIFY" check 2>/dev/null)"; then
  printf '%s\n' "$verified"
  exit 0
fi

inputs="$(bash "$VERIFY" fingerprint)"

want="$(sed -n 's/^channel = "\(.*\)"/\1/p' "$CORE_DIR/rust-toolchain.toml")"
[ -n "$want" ] || { echo "无法从 core/rust-toolchain.toml 读取锁定版本"; exit 1; }
export RUSTUP_AUTO_INSTALL=0
unset RUSTUP_TOOLCHAIN
have="$(cd "$CORE_DIR" && rustc -V 2>/dev/null | awk '{print $2}' || true)"
[ "$have" = "$want" ] || { echo "需要 rustc $want，当前为 ${have:-未安装}"; exit 1; }

target_libdir="$(cd "$CORE_DIR" && rustc --print target-libdir --target aarch64-linux-android 2>/dev/null || true)"
[ -n "$target_libdir" ] && [ -d "$target_libdir" ] || {
  echo "缺少 Rust 交叉目标标准库 aarch64-linux-android（rustup target add aarch64-linux-android）"
  exit 1
}

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
[ -n "$NDK" ] || NDK="${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/$NDK_VERSION"
[ -d "$NDK" ] || { echo "找不到 NDK $NDK_VERSION，请设置 ANDROID_NDK_HOME"; exit 1; }
grep -Fxq "Pkg.Revision = $NDK_VERSION" "$NDK/source.properties" || { echo "NDK 版本不是 $NDK_VERSION：$NDK"; exit 1; }

case "$(uname -s)" in
  Linux)
    HOST_TAG="linux-x86_64"
    HOST_LIB_NAME="libmoke_core.so"
    ;;
  Darwin)
    HOST_TAG="darwin-x86_64"
    HOST_LIB_NAME="libmoke_core.dylib"
    ;;
  *)
    echo "不支持的构建宿主系统：$(uname -s)"
    exit 1
    ;;
esac

# Upstream's Zig build also consults ANDROID_NDK_HOME.
export ANDROID_NDK_HOME="$(cd "$NDK" && pwd -P)"
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
CLANG="$TC/bin/aarch64-linux-android30-clang"
READELF="$TC/bin/llvm-readelf"
STRIP="$TC/bin/llvm-strip"
[ -x "$CLANG" ] || { echo "找不到 NDK 编译器：$CLANG"; exit 1; }

echo "==> 校验 core 第三方依赖许可证（禁止仅传染性 GPL / AGPL / LGPL 依赖）"
META_JSON="$(mktemp "${TMPDIR:-/tmp}/moke-cargo-meta.XXXXXX")"
TREE="$META_JSON.tree"
STAGE=""
LINK_DIR=""
complete=false
cleanup() {
  rm -f -- "$META_JSON" "$TREE"
  if [ "$complete" = false ] && [ -n "$STAGE" ]; then rm -rf -- "$STAGE"; fi
  if [ -n "$LINK_DIR" ]; then rm -rf -- "$LINK_DIR"; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

(cd "$CORE_DIR" && cargo metadata --format-version 1 --locked > "$META_JSON")
python3 - "$META_JSON" <<'PY'
import json, re, sys

ALLOWED_LICENSES = {
    "MIT", "Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "ISC",
    "MPL-2.0", "Unicode-3.0", "Unicode-DFS-2016", "Unlicense",
    "Zlib", "CC0-1.0", "BSL-1.0",
}
ALLOWED_EXCEPTIONS = {"LLVM-exception"}

def eval_spdx(expr: str) -> bool:
    tokens = re.findall(r"\(|\)|\bAND\b|\bOR\b|\bWITH\b|[A-Za-z0-9.\-+]+", expr)
    pos = 0

    def parse_or() -> bool:
        nonlocal pos
        val = parse_and()
        while pos < len(tokens) and tokens[pos] == "OR":
            pos += 1
            rhs = parse_and()
            val = val or rhs
        return val

    def parse_and() -> bool:
        nonlocal pos
        val = parse_atom()
        while pos < len(tokens) and tokens[pos] == "AND":
            pos += 1
            rhs = parse_atom()
            val = val and rhs
        return val

    def parse_atom() -> bool:
        nonlocal pos
        if pos >= len(tokens):
            raise ValueError("unexpected end")
        tok = tokens[pos]
        if tok == "(":
            pos += 1
            val = parse_or()
            if pos >= len(tokens) or tokens[pos] != ")":
                raise ValueError("unclosed '('")
            pos += 1
            return val
        pos += 1
        ok = tok in ALLOWED_LICENSES
        if pos < len(tokens) and tokens[pos] == "WITH":
            pos += 1
            if pos >= len(tokens):
                raise ValueError("dangling WITH")
            exc = tokens[pos]
            pos += 1
            ok = ok and (exc in ALLOWED_EXCEPTIONS)
        return ok

    # Handle legacy slash separator such as "MIT/Apache-2.0"
    normalized = re.sub(r"(?<=[A-Za-z0-9])/(?=[A-Za-z0-9])", " OR ", expr)
    tokens = re.findall(r"\(|\)|\bAND\b|\bOR\b|\bWITH\b|[A-Za-z0-9.\-+]+", normalized)
    if not tokens:
        return False
    res = parse_or()
    if pos != len(tokens):
        raise ValueError(f"trailing tokens: {tokens[pos:]}")
    return res

with open(sys.argv[1], encoding="utf-8") as f:
    meta = json.load(f)

pkgs = {p["id"]: p for p in meta["packages"]}
resolve = {n["id"]: n["deps"] for n in meta["resolve"]["nodes"]}
roots = {"moke-ffi", "moke-mosh"}

seen, stack = set(), [pid for pid in meta["workspace_members"] if pkgs[pid]["name"] in roots]
if {pkgs[pid]["name"] for pid in stack} != roots:
    sys.exit("Missing core license check root")
while stack:
    cur = stack.pop()
    if cur in seen:
        continue
    seen.add(cur)
    for d in resolve[cur]:
        if any(k.get("kind") in (None, "build") for k in d.get("dep_kinds", [{"kind": None}])):
            stack.append(d["pkg"])

bad = []
for pid in sorted(seen):
    p = pkgs[pid]
    if p.get("source") is None:
        continue
    lic = (p.get("license") or "").strip()
    if not lic:
        bad.append(f"{p['name']}@{p['version']}: missing license metadata")
        continue
    try:
        allowed = eval_spdx(lic)
    except ValueError as err:
        bad.append(f"{p['name']}@{p['version']}: invalid SPDX '{lic}' ({err})")
        continue
    if not allowed:
        bad.append(f"{p['name']}@{p['version']}: disallowed license '{lic}'")

if bad:
    for item in bad:
        print(f"ERROR: {item}", file=sys.stderr)
    sys.exit(1)
PY

echo "==> 验签并离线构建 libghostty-vt"
mkdir -p "$WORK"
if "$distribution"; then
  mkdir "$REPO_ROOT/build/distribution"
  STAGE="$REPO_ROOT/build/distribution"
  set -- build-android "$STAGE/native"
else
  mkdir -p "$(dirname "$OUT")/rust-core-artifacts"
  STAGE="$(mktemp -d "$(dirname "$OUT")/rust-core-artifacts/gen.XXXXXXXX")"
  mkdir "$STAGE/host"
  set -- build "$STAGE/native" "$@"
fi
mkdir -p "$STAGE/jniLibs/arm64-v8a" "$STAGE/kotlin" "$STAGE/assets/notices"

echo "==> 收集编入 Android 库的 crate 与标准库的许可声明"
(cd "$CORE_DIR" && cargo tree -p moke-ffi --target aarch64-linux-android -e normal,no-proc-macro \
  --prefix none --format '{p}' --locked) > "$TREE"
python3 -B - "$REPO_ROOT/scripts" "$META_JSON" "$TREE" "$target_libdir" "$STAGE/assets/notices/rust.txt" <<'PY'
import html, json, re, sys
from pathlib import Path

scripts, meta, tree, libdir = map(Path, sys.argv[1:5])
sys.path.insert(0, str(scripts))
from notices import collect, write

crates = {(p["name"], "v" + p["version"]): p for p in json.loads(meta.read_text())["packages"]}

def root(crate):
    return Path(crate["manifest_path"]).parent

# These crates are published without a license file.
terms = {
    "Apache-2.0": root(next(c for (name, _), c in crates.items() if name == "russh-sftp")) / "LICENSE",
    "MPL-2.0": scripts / "fixtures/licenses/MPL-2.0.txt",
}
absent = {
    **dict.fromkeys(["russh", "russh-cryptovec", "russh-util"], "Apache-2.0"),
    **dict.fromkeys(["uniffi", "uniffi_core", "uniffi_pipeline"], "MPL-2.0"),
}
entries = []
for name, version in sorted({tuple(line.split()[:2]) for line in tree.read_text().splitlines()}):
    crate = crates[name, version]
    if crate["source"] is None:
        continue
    fallback = []
    if absent.get(name) == crate["license"]:
        fallback = [terms[crate["license"]].read_text(encoding="utf-8")]
        if crate["license"] == "MPL-2.0":
            fallback = [f"The source code is available from {crate['repository']}\n\n{fallback[0]}"]
    # A crate can carry the sources of another project below its own root.
    folders = [root(crate), *sorted(p for p in root(crate).rglob("*") if p.is_dir())]
    entries += collect(f"{name} {version[1:]}", folders, fallback)

# The toolchain documents the standard library, its own sources first.
docs = libdir.parents[3] / "share/doc/rust"
library, everything = ((docs / name).read_text(encoding="utf-8") for name in ("COPYRIGHT-library.html", "COPYRIGHT.html"))
plain = lambda part: html.unescape(re.sub(r"<[^>]+>", "", part))
own = plain(library[library.index('<h2 id="in-tree-files"'):library.index('<h2 id="out-of-tree-dependencies"')])
own = "\n".join(line.strip() for line in own.splitlines() if line.strip())
own = "\n\n".join([own, *((docs / f"licenses/{name}.txt").read_text(encoding="utf-8")
                          for name in ("Apache-2.0", "LLVM-exception", "Unicode-3.0"))])
entries.append(("Rust standard library", own))
# Members of the library itself, then what only its test and macro support use.
members = set("alloc compiler_builtins core panic_abort panic_unwind proc_macro profiler_builtins rustc_std_workspace_alloc "
              "rustc_std_workspace_core rustc_std_workspace_std std std_detect sysroot test unwind "
              "getopts rustc_literal_escaper".split())
for name in sorted({p.name[3:].rsplit("-", 1)[0] for p in libdir.glob("lib*.rlib")} - members):
    heading = rf"<h3>📦 {name.replace('_', '[-_]')}-\d[^<]*</h3>(.*?)(?=<h3>|\Z)"
    found = next(filter(None, (re.findall(heading, page, re.S) for page in (library, everything))), [])
    found = [html.unescape(text) for part in found for text in re.findall(r"<pre>(.*?)</pre>", part, re.S)]
    if not found:
        sys.exit(f"No license text for {name} in the Rust standard library")
    entries += [(f"{name} (Rust standard library)", text) for text in found]
write(sys.argv[5], entries)
PY

export MOKE_VT_NATIVE="$STAGE/native"
python3 "$REPO_ROOT/scripts/vt/native.py" "$@"

export CARGO_TARGET_DIR="$WORK"
CARGO_HOME_DIR="${CARGO_HOME:-$HOME/.cargo}"
RUSTUP_HOME_DIR="${RUSTUP_HOME:-$HOME/.rustup}"
SEP=$'\x1f'
COMMON_REMAP="--remap-path-prefix=${REPO_ROOT}=.${SEP}--remap-path-prefix=${CARGO_HOME_DIR}=/cargo${SEP}--remap-path-prefix=${RUSTUP_HOME_DIR}=/rustup"

# Normalize registry and mirror names in file!() and panic locations.
for registry in "$CARGO_HOME_DIR"/registry/src/*; do
  [ -d "$registry" ] || continue
  COMMON_REMAP+="$SEP--remap-path-prefix=$registry=/cargo/src"
done

if ! "$distribution"; then
  echo "==> 构建本机测试动态库（rustc $want，$HOST_LIB_NAME）"
  (
    cd "$CORE_DIR"
    export CARGO_ENCODED_RUSTFLAGS="$COMMON_REMAP"
    cargo build -p moke-ffi --release --locked
  )
  cp -f "$WORK/release/$HOST_LIB_NAME" "$STAGE/host/$HOST_LIB_NAME"
fi

echo "==> 构建 Android arm64-v8a 动态库（NDK $NDK_VERSION，API 30，16 KB 页对齐）"
(
  cd "$CORE_DIR"
  export CC_aarch64_linux_android="$CLANG"
  export AR_aarch64_linux_android="$TC/bin/llvm-ar"
  export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
  export CARGO_ENCODED_RUSTFLAGS="-C${SEP}link-arg=-Wl,-z,max-page-size=16384${SEP}-C${SEP}link-arg=-Wl,--build-id=none${SEP}${COMMON_REMAP}"
  cargo build -p moke-ffi --target aarch64-linux-android --release --locked
)
ANDROID_RAW_SO="$WORK/aarch64-linux-android/release/libmoke_core.so"
ANDROID_SO="$STAGE/jniLibs/arm64-v8a/libmoke_core.so"
cp -f "$ANDROID_RAW_SO" "$ANDROID_SO"

# Verify the engine was pulled into the actual shared object before stripping.
for symbol in ghostty_terminal_new moke_vt_set_observer moke_vt_input_snapshot; do
  "$TC/bin/llvm-nm" --defined-only "$ANDROID_RAW_SO" | grep -E " [Tt] ${symbol}$" >/dev/null || {
    echo "Missing statically linked terminal symbol: $symbol" >&2
    exit 1
  }
done
if "$READELF" -d "$ANDROID_RAW_SO" | grep -E 'NEEDED.*ghostty' >/dev/null; then
  echo "Unexpected dynamic terminal dependency" >&2
  exit 1
fi

echo "==> 生成 UniFFI Kotlin 强类型绑定"
(
  cd "$CORE_DIR"
  cargo run -p moke-bindgen --locked -- generate \
    --library "$ANDROID_RAW_SO" \
    --language kotlin \
    --out-dir "$STAGE/kotlin" \
    --no-format
)

"$STRIP" --strip-unneeded "$ANDROID_SO"
if ! "$distribution" && command -v strip >/dev/null 2>&1 && [ "$(uname -s)" = "Linux" ]; then
  strip --strip-unneeded "$STAGE/host/$HOST_LIB_NAME"
fi

# 校验所有 PT_LOAD 段对齐 >= 16 KB (0x4000)，且至少存在一个 LOAD 段（兼容 mawk / BSD 环境）
"$READELF" -lW "$ANDROID_SO" | python3 -c '
import sys
loads = []
for line in sys.stdin:
    parts = line.split()
    if parts and parts[0] == "LOAD":
        loads.append((line.rstrip(), int(parts[-1], 0)))
if not loads:
    print("ERROR: no PT_LOAD segments found in libmoke_core.so", file=sys.stderr)
    sys.exit(1)
bad = [raw for raw, align in loads if align < 16384 or align % 16384 or
       (int(raw.split()[2], 0) - int(raw.split()[1], 0)) % 16384]
if bad:
    print("ERROR: libmoke_core.so invalid PT_LOAD alignment or page offset:", file=sys.stderr)
    for raw in bad:
        print(raw, file=sys.stderr)
    sys.exit(1)
'

# Partial rebuilds are compared directly, never published as a full generation.
if "$distribution"; then
  [[ "$(bash "$VERIFY" fingerprint)" == "$inputs" ]] || { echo "Inputs changed during rebuild" >&2; exit 1; }
  complete=true
  exit 0
fi

# The APK asset follows the same atomic generation switch as the libraries.
mkdir -p "$(dirname "$ASSET")"
asset_target="../../../../libs/rust-core/native/NOTICES.txt"
if [ ! -L "$ASSET" ]; then
  ln -s "$asset_target" "$ASSET"
fi
[ "$(readlink "$ASSET")" = "$asset_target" ] || { echo "Unexpected asset: $ASSET"; exit 1; }

bash "$VERIFY" record "$STAGE" "$inputs"

complete=true
LINK_DIR="$(mktemp -d "$(dirname "$OUT")/.rust-core-publish.XXXXXXXX")"
ln -s "rust-core-artifacts/$(basename "$STAGE")" "$LINK_DIR/rust-core"
if [ "$(uname -s)" = "Darwin" ]; then
  # -h exists only in the system mv, and GNU coreutils may come first in PATH.
  /bin/mv -fh "$LINK_DIR/rust-core" "$OUT"
else
  mv -fT -- "$LINK_DIR/rust-core" "$OUT"
fi
bash "$VERIFY" check
echo "==> 完成：$OUT（Android .so $(du -h "$ANDROID_SO" | cut -f1)）"
