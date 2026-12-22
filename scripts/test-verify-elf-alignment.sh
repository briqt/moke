#!/usr/bin/env bash
# 篡改回归测试：验证 verify-elf-alignment.sh 能准确拦截 4 KB (0x1000) 未对齐的 .so 与已停用的原生库。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMPD="$(mktemp -d "${TMPDIR:-/tmp}/moke-elf-align-test.XXXXXX")"
trap 'rm -rf -- "$TMPD"' EXIT

# 1) 正常基准通过
bash "$REPO_ROOT/scripts/verify-elf-alignment.sh" check >/dev/null

# 2) 构造一个包含 p_align = 0x1000 (4 KB) PT_LOAD 段的伪 APK，断言 apk 模式拒绝且退出码非 0
BAD_APK="$TMPD/bad.apk"
GOOD_APK="$TMPD/good.apk"
OLD_APK="$TMPD/old.apk"
python3 - "$BAD_APK" "$GOOD_APK" "$OLD_APK" <<'PY'
import struct, sys, zipfile

def make_elf64(p_align: int) -> bytes:
    buf = bytearray(128)
    buf[0:4] = b"\x7fELF"
    buf[4] = 2  # ELF64
    buf[5] = 1  # little-endian
    buf[6] = 1  # EV_CURRENT
    struct.pack_into("<Q", buf, 32, 64)       # e_phoff = 64
    struct.pack_into("<HH", buf, 54, 56, 1)   # e_phentsize = 56, e_phnum = 1
    # Program header #0: PT_LOAD = 1
    struct.pack_into("<IIQQQQQQ", buf, 64, 1, 5, 0, 0, 0, 128, 128, p_align)
    return bytes(buf)

with zipfile.ZipFile(sys.argv[1], "w") as z:
    z.writestr("lib/arm64-v8a/liblegacy.so", make_elf64(0x1000))

with zipfile.ZipFile(sys.argv[2], "w") as z:
    z.writestr("lib/arm64-v8a/libaligned.so", make_elf64(0x4000))

with zipfile.ZipFile(sys.argv[3], "w") as z:
    z.writestr("lib/arm64-v8a/libaligned.so", make_elf64(0x4000))
    z.writestr("lib/arm64-v8a/libmosh-client.so", make_elf64(0x4000))
PY

if bash "$REPO_ROOT/scripts/verify-elf-alignment.sh" apk "$BAD_APK" >/dev/null 2>&1; then
  echo "FAIL: verify-elf-alignment.sh accepted 4 KB aligned ELF" >&2
  exit 1
fi

bash "$REPO_ROOT/scripts/verify-elf-alignment.sh" apk "$GOOD_APK" >/dev/null

# 3) 已停用的原生库即使对齐也不得进包
if bash "$REPO_ROOT/scripts/verify-elf-alignment.sh" apk "$OLD_APK" >/dev/null 2>&1; then
  echo "FAIL: verify-elf-alignment.sh accepted a retired library" >&2
  exit 1
fi
echo "verify-elf-alignment tamper tests passed."
