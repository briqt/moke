#!/usr/bin/env bash
# Isolated regression fixtures: no real Go sources, compiler or Android tools are changed.
# An optional builder path permits replaying these assertions against an older builder.
set -euo pipefail
SOURCE_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILDER="${1:-$SOURCE_ROOT/scripts/build-netbridge.sh}"
FIXTURE="$(mktemp -d)"
trap 'rm -rf -- "$FIXTURE"' EXIT
mkdir -p "$FIXTURE"/{scripts,netbridge,app/libs,tools,ndk}
cp "$BUILDER" "$FIXTURE/scripts/build-netbridge.sh"
cp "$SOURCE_ROOT/scripts/verify-netbridge.sh" "$FIXTURE/scripts/verify-netbridge.sh"
cp "$SOURCE_ROOT/scripts/notices.py" "$FIXTURE/scripts/notices.py"
printf 'Copyright 2009 The Go Authors.\n' > "$FIXTURE/tools/LICENSE"
printf 'module fixture\n\ngo 1.27.0\ntoolchain go1.27.2\n' > "$FIXTURE/netbridge/go.mod"
printf 'fixture module sum\n' > "$FIXTURE/netbridge/go.sum"
printf 'package fixture\n// production one\n' > "$FIXTURE/netbridge/bridge.go"
printf 'package fixture\n// test one\n' > "$FIXTURE/netbridge/bridge_test.go"
printf 'Pkg.Revision = 30.0.16248370\n' > "$FIXTURE/ndk/source.properties"

ndk_bin="$FIXTURE/ndk/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin"
mkdir -p "$ndk_bin" "$FIXTURE/module-cache/dep" "$FIXTURE/module-cache/tool"
touch "$ndk_bin/aarch64-linux-android30-clang"
chmod +x "$ndk_bin/aarch64-linux-android30-clang"
export TEST_MODULE="$FIXTURE/module-cache/dep"
printf 'Copyright 2026 A Holder\nPermission is hereby granted, free of charge. Not licensed under the GNU General Public License.\n' > "$TEST_MODULE/LICENSE"
cp "$TEST_MODULE/LICENSE" "$TEST_MODULE/../tool/COPYING"
mkdir "$TEST_MODULE/sub"
cat > "$FIXTURE/tools/go" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
if [ "$*" = 'env GOVERSION' ]; then printf 'go1.27.2\n'; exit 0; fi
# Every other call must stay on the locked modules in the local cache.
[ "$GOPROXY $GONOPROXY $GOSUMDB $GOVCS" = 'off none off *:off' ] || { echo "go $1 may reach the network" >&2; exit 98; }
[[ " $GOFLAGS " = *' -mod=readonly '* ]] || { echo "go $1 may use other modules" >&2; exit 98; }
if [ "$*" = 'env GOMODCACHE' ]; then dirname "$TEST_MODULE"; exit 0; fi
if [ "$*" = 'env GOROOT' ]; then printf '%s\n' "$TEST_TOOLS"; exit 0; fi
if [ "$1" = list ]; then
  if [ "${TEST_COLD_LIST:-}" = "${!#}" ]; then exit 37; fi
  if [ "${!#}" = . ]; then
    [ "$GOOS" = android ] && [ "$GOARCH" = arm64 ] && [ "$CGO_ENABLED" = 1 ] && [ -x "$CC" ] || exit 98
    printf 'example.org/dep\tv1.0.0\t%s\t%s\n' "$TEST_MODULE" "$TEST_MODULE/sub"
  else
    printf 'example.org/tool\tv1.0.0\t%s\t%s\n' "$(dirname "$TEST_MODULE")/tool" "$(dirname "$TEST_MODULE")/tool"
  fi
  exit 0
fi
if [ "$1 $2" = 'mod edit' ]; then
  # The temporary module starts from the locked files, before anything is added.
  cmp go.mod "$TEST_NETBRIDGE/go.mod"
  cmp go.sum "$TEST_NETBRIDGE/go.sum"
  want="-module=gobind -replace=fixture=$TEST_NETBRIDGE -require=fixture@v0.0.0-00010101000000-000000000000 go.mod"
  [ "${*:3}" = "$want" ] || { echo "unexpected edit: $*" >&2; exit 98; }
  : > edited
  exit 0
fi
[ "$1" = install ] || exit 99
mkdir -p "$GOBIN"
cp "$TEST_TOOLS/gomobile" "$GOBIN/gomobile"
STUB
cat > "$FIXTURE/tools/gomobile" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
out=''
while [ "$#" -gt 0 ]; do
  if [ "$1" = -o ]; then out="$2"; shift; fi
  shift
done
[ -n "$out" ]
printf 'bind\n' >> "$TEST_BIND_LOG"
# Like the real tool, tidy a temporary module of its own.
work="$(mktemp -d "$TEST_TIDY/XXXXXXXX")"
printf 'module gobind\n' > "$work/go.mod"
(cd "$work" && go mod tidy)
[ -e "$work/edited" ] || { echo 'the temporary module was not given the locked files' >&2; exit 96; }
python3 -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1], "w").close()' "$out"
case "${TEST_BIND_MODE:-success}" in
  fail) printf 'partial build\n' > "$out"; exit 17 ;;
  interrupt)
    printf 'partial build\n' > "$out"
    : > "$TEST_BIND_READY"
    until [ -e "$TEST_BIND_CONTINUE" ]; do sleep 0.01; done
    exit 143 ;;
  source-change) printf '// changed during bind\n' >> bridge.go ;;
esac
STUB
chmod +x "$FIXTURE/tools/go" "$FIXTURE/tools/gomobile"
export PATH="$FIXTURE/tools:$PATH" ANDROID_NDK_HOME="$FIXTURE/ndk"
export TEST_TOOLS="$FIXTURE/tools" TEST_BIND_LOG="$FIXTURE/binds.log"
export TEST_NETBRIDGE="$(cd "$FIXTURE/netbridge" && pwd)" TEST_TIDY="$FIXTURE/tidy"
mkdir "$TEST_TIDY"
# Settings of the machine that the build must not follow.
export GOPROXY=https://proxy.invalid GONOPROXY=example.org GOPRIVATE=example.org GOSUMDB=sum.invalid GOVCS='*:all' GOFLAGS=-mod=mod
export TEST_BIND_READY="$FIXTURE/ready" TEST_BIND_CONTINUE="$FIXTURE/continue"
CHECK="$FIXTURE/scripts/verify-netbridge.sh"
BUILD="$FIXTURE/scripts/build-netbridge.sh"
AAR="$FIXTURE/app/libs/netbridge.aar"

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }
reject() {
  if bash "$CHECK" check > "$FIXTURE/check.log" 2>&1; then fail "$1 was accepted"; fi
  grep -q 'Rebuild with: bash scripts/build-netbridge.sh' "$FIXTURE/check.log" || fail 'missing rebuild guidance'
  printf 'PASS: rejected %s\n' "$1"
  while IFS= read -r line; do printf '  %s\n' "$line"; done < "$FIXTURE/check.log"
}
current() { bash "$CHECK" check; }

reject 'missing AAR'
# A known-good existing artifact, including a stamp from the same algorithm.
printf 'previous valid AAR\n' > "$AAR"
bash "$CHECK" record "$AAR" "$(bash "$CHECK" fingerprint)"
current
cp "$AAR" "$FIXTURE/previous.aar"

# No change and test-only changes reuse the artifact even if a bind would fail.
if ! TEST_BIND_MODE=fail bash "$BUILD"; then
  cmp -s "$AAR" "$FIXTURE/previous.aar" || fail 'failed build replaced or deleted the previous AAR'
  fail 'unchanged inputs attempted a bind'
fi
printf '// test changed\n' >> "$FIXTURE/netbridge/bridge_test.go"
TEST_BIND_MODE=fail bash "$BUILD"
[ ! -e "$TEST_BIND_LOG" ] || fail 'unchanged/test-only inputs invoked gomobile'
printf 'PASS: no-change and test-only reuse\n'

mv "$AAR.fingerprint" "$FIXTURE/stamp.saved"
reject 'missing stamp'
mv "$FIXTURE/stamp.saved" "$AAR.fingerprint"
printf 'replacement AAR\n' > "$AAR"
reject 'replaced AAR'
cp "$FIXTURE/previous.aar" "$AAR"
current

# Fingerprints follow contents, not timestamps, for every non-Go build input too.
for path in netbridge/go.mod netbridge/go.sum scripts/build-netbridge.sh scripts/notices.py scripts/verify-netbridge.sh; do
  cp -p "$FIXTURE/$path" "$FIXTURE/input.saved"
  printf '\n# changed\n' >> "$FIXTURE/$path"
  touch -r "$FIXTURE/input.saved" "$FIXTURE/$path"
  reject "$path content with preserved mtime"
  cp -p "$FIXTURE/input.saved" "$FIXTURE/$path"
done
cp -p "$FIXTURE/netbridge/bridge.go" "$FIXTURE/input.saved"
printf 'package fixture\n// production two\n' > "$FIXTURE/netbridge/bridge.go"
touch -r "$FIXTURE/input.saved" "$FIXTURE/netbridge/bridge.go"
reject 'Go source content with preserved mtime'

# A rejected dependency must never reach bind or disturb a previously published AAR.
license_failure() {
  if bash "$BUILD" > "$FIXTURE/license.log" 2>&1; then fail "accepted $1"; fi
  grep -q "$2" "$FIXTURE/license.log" || fail "missing license failure for $1"
  cmp -s "$AAR" "$FIXTURE/previous.aar" || fail 'license rejection changed the previous AAR'
  [ ! -e "$TEST_BIND_LOG" ] || fail 'license rejection reached bind'
  printf 'PASS: rejected %s before binding\n' "$1"
}
mv "$TEST_MODULE/LICENSE" "$FIXTURE/approved-license"
license_failure 'missing license' 'Missing or unrecognized root license'
printf 'Unrecognized terms\n' > "$TEST_MODULE/LICENSE"
license_failure 'unknown license' 'Missing or unrecognized root license'
printf 'GNU GENERAL PUBLIC LICENSE\nVersion 3\n' > "$TEST_MODULE/LICENSE"
license_failure 'GPL dependency' 'Disallowed license'
mv "$FIXTURE/approved-license" "$TEST_MODULE/LICENSE"
printf 'SPDX-License-Identifier: LGPL-2.1-only\n' > "$TEST_MODULE/sub/cOpYiNg.txt"
license_failure 'nested copyleft license' 'Disallowed license'
rm "$TEST_MODULE/sub/cOpYiNg.txt"
printf 'GNU Affero General Public License\n' > "$TEST_MODULE/../tool/COPYING"
license_failure 'copyleft binding tool dependency' 'Disallowed license: example.org/tool'
cp "$TEST_MODULE/LICENSE" "$TEST_MODULE/../tool/COPYING"

for pkg in . golang.org/x/mobile/cmd/gobind; do
  if TEST_COLD_LIST="$pkg" bash "$BUILD" > "$FIXTURE/cold.log" 2>&1; then fail 'cold cache reached bind'; fi
  grep -Fq '(cd netbridge && go mod download)' "$FIXTURE/cold.log" || fail 'missing cold cache guidance'
  [ ! -e "$TEST_BIND_LOG" ] || fail 'offline listing failure reached bind'
done
printf 'PASS: offline cache failures explain how to populate the cache\n'

mkdir "$FIXTURE/a:b"
cp -R "$FIXTURE/scripts" "$FIXTURE/netbridge" "$FIXTURE/a:b/"
if bash "$FIXTURE/a:b/scripts/build-netbridge.sh" > "$FIXTURE/colon.log" 2>&1; then fail 'a path that splits PATH was accepted'; fi
grep -Fq "$FIXTURE/a:b" "$FIXTURE/colon.log" && [ ! -e "$TEST_BIND_LOG" ] || fail 'a path that splits PATH reached bind'
printf 'PASS: rejected a repository path that would split PATH\n'

# A full MPL grant permits its standard definition, but not a separate copyleft grant.
mv "$TEST_MODULE/LICENSE" "$FIXTURE/approved-license"
cp "$SOURCE_ROOT/scripts/fixtures/licenses/MPL-2.0.txt" "$TEST_MODULE/LICENCE"
license_failure 'terms without any copyright line' 'No copyright line: example.org/dep v1.0.0'
printf 'Copyright 2026 A Part\n' > "$TEST_MODULE/sub/LICENSE"
printf '\nAlso licensed under the GNU General Public License.\n' >> "$TEST_MODULE/LICENCE"
license_failure 'MPL with an additional GPL grant' 'Disallowed license'
cp "$SOURCE_ROOT/scripts/fixtures/licenses/MPL-2.0.txt" "$TEST_MODULE/LICENCE"
for dir in LICENSES licences; do
  mkdir -p "$TEST_MODULE/$dir"
  for grant in 'GPL 3' 'LGPL v2.1' 'AGPL version 3'; do
    printf '%s\n' "$grant" > "$TEST_MODULE/$dir/terms.txt"
    license_failure "$dir/$grant" 'Disallowed license'
  done
  rm "$TEST_MODULE/$dir/terms.txt"
done

if TEST_BIND_MODE=fail bash "$BUILD" > "$FIXTURE/build.log" 2>&1; then fail 'failed bind succeeded'; fi
[ -s "$TEST_BIND_LOG" ] || fail 'standard MPL-2.0 in LICENCE did not reach bind'
printf 'PASS: accepted standard MPL-2.0 in LICENCE\n'
mv "$TEST_MODULE/LICENCE" "$TEST_MODULE/LICENSES/MPL-2.0.txt"
cmp -s "$AAR" "$FIXTURE/previous.aar" || fail 'failed build replaced or deleted the previous AAR'
printf 'PASS: failed build preserves previous AAR\n'

TEST_BIND_MODE=interrupt bash "$BUILD" > "$FIXTURE/build.log" 2>&1 &
pid=$!
for ((i=0; i<200; i++)); do
  [ -e "$TEST_BIND_READY" ] && break
  sleep 0.01
done
[ -e "$TEST_BIND_READY" ] || fail 'interrupted build never reached its partial output'
kill -TERM "$pid"
: > "$TEST_BIND_CONTINUE"
if wait "$pid"; then fail 'interrupted build succeeded'; fi
cmp -s "$AAR" "$FIXTURE/previous.aar" || fail 'interrupted build replaced or deleted the previous AAR'
printf 'PASS: interrupted build preserves previous AAR\n'

if TEST_BIND_MODE=source-change bash "$BUILD" > "$FIXTURE/build.log" 2>&1; then fail 'input changes during bind were published'; fi
cmp -s "$AAR" "$FIXTURE/previous.aar" || fail 'racing source edit replaced the previous AAR'
printf 'PASS: source change during bind prevents publication\n'

bash "$BUILD"
[ -L "$AAR" ] || fail 'new generation was not atomically linked'
current
unzip -p "$AAR" assets/notices/go.txt > "$FIXTURE/go.txt"
for text in 'The Go Authors' 'A Part' 'Mozilla Public License' '== example.org/dep v1.0.0 =='; do
  grep -q "$text" "$FIXTURE/go.txt" || fail "bundled notices lack: $text"
done
! grep -q 'example.org/tool' "$FIXTURE/go.txt" || fail 'bundled notices name a build tool'
printf 'PASS: the AAR bundles the notices of linked packages\n'

# A copyright line found only in a source file is quoted before the terms. The name alone does not replace it.
python3 -B - "$SOURCE_ROOT/scripts" "$FIXTURE/quoted" <<'PY'
import sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from notices import REQUIRED, collect
root = Path(sys.argv[2])
(root / "tun").mkdir(parents=True)
(root / "LICENSE").write_text("Permission is hereby granted\n")
source = root / "tun/tun.go"
line = " * Copyright (C) 2026 WireGuard LLC.\n"
header = f"/* Author: WireGuard LLC\n{line} * (c) Tailscale Inc & contributors\n * PROVIDED BY WireGuard LLC\n */\n\npackage tun\n"
source.write_text(header)
read = lambda: [text for _, text in collect("github.com/tailscale/wireguard-go v1", [root])]
assert read() == ["Author: WireGuard LLC\nCopyright (C) 2026 WireGuard LLC.\n(c) Tailscale Inc & contributors\n"
                  "PROVIDED BY WireGuard LLC", "Permission is hereby granted\n"]
source.write_text(header.replace(line, ""))
try:
    read()
except SystemExit as error:
    assert "no copyright line of WireGuard LLC in tun/tun.go" in str(error)
else:
    raise SystemExit("a lost copyright line was accepted")

# Acknowledgements and source headers do not replace the license of the component.
name, root = "curve25519-dalek", root / "crate"
for file, holder in REQUIRED[name]:
    (root / file).parent.mkdir(parents=True, exist_ok=True)
    (root / file).write_text(f"// Copyright (c) {holder}\n")
assert len(collect(f"{name} 1", [root])) == len(REQUIRED[name])
(root / "LICENSE").unlink()
try:
    collect(f"{name} 1", [root])
except SystemExit as error:
    assert str(error) == f"No license file: {name} 1"
else:
    raise SystemExit("a missing license was accepted")
PY
printf 'PASS: licenses and copyright lines are taken from the sources that carry them\n'
before="$(wc -l < "$TEST_BIND_LOG")"
TEST_BIND_MODE=fail bash "$BUILD"
[ "$(wc -l < "$TEST_BIND_LOG")" = "$before" ] || fail 'verified generation was rebuilt'
printf 'PASS: rebuilt AAR/stamp generation is reusable\n'

# Each published link resolves to an adjacent, complete stamp. Partial output
# generations were discarded by EXIT/TERM cleanup and can never be selected.
resolved="$(readlink -f "$AAR")"
[ -s "$resolved.fingerprint" ] || fail 'published generation lacks its stamp'
[ "$(find "$FIXTURE/app/libs/netbridge-artifacts" -name '*.aar' | wc -l)" -eq 1 ] || fail 'partial build generation leaked'
# Go 会省略与 go 行相同的冗余 toolchain 行；缺省形式仍必须精确锁定编译器。
printf 'module fixture\n\ngo 1.27.2\n' > "$FIXTURE/netbridge/go.mod"
bash "$BUILD" > "$FIXTURE/canonical.log" 2>&1 || fail 'canonical go-only version lock could not build'
current
printf 'PASS: canonical go-only version lock builds\n'
cp "$AAR" "$FIXTURE/canonical.aar"
before="$(wc -l < "$TEST_BIND_LOG")"
printf 'module fixture\n\ngo 1.27.3\n' > "$FIXTURE/netbridge/go.mod"
if bash "$BUILD" > "$FIXTURE/version.log" 2>&1; then fail 'mismatched Go compiler was accepted'; fi
grep -q '需要 go1.27.3，当前为 go1.27.2' "$FIXTURE/version.log" || fail 'missing exact compiler mismatch guidance'
cmp -s "$AAR" "$FIXTURE/canonical.aar" || fail 'compiler mismatch changed the previous AAR'
[ "$(wc -l < "$TEST_BIND_LOG")" = "$before" ] || fail 'compiler mismatch invoked gomobile'
printf 'PASS: canonical version lock rejects a different compiler without binding\n'
printf 'module fixture\n' > "$FIXTURE/netbridge/go.mod"
if bash "$BUILD" > "$FIXTURE/version.log" 2>&1; then fail 'missing Go version lock was accepted'; fi
cmp -s "$AAR" "$FIXTURE/canonical.aar" || fail 'missing version lock changed the previous AAR'
[ "$(wc -l < "$TEST_BIND_LOG")" = "$before" ] || fail 'missing version lock invoked gomobile'
printf 'PASS: missing version lock is rejected without replacing the previous AAR\n'
printf 'PASS: all isolated freshness and publication regressions\n'
