#!/usr/bin/env bash
# 通用跨版本「满载存量态（含非空 latest_seen_tag）原位覆盖升级」冒烟脚本。
#
# 用法：
#   bash scripts/verify-upgrade-smoke.sh \
#     --serial <adb-serial> \
#     --from <old.apk> \
#     --to <new.apk> \
#     [--package com.briqt.moke] \
#     [--seed-tag v9.9.9] \
#     [--root]
#
# 流程：
#   1. 在写设备之前核对两包可解析、包名一致（与 --package 一致）、签名证书一致，且目标设备上
#      任何用户都没有安装该包、也没有卸载后保留的数据；任一项不满足或无法确认即停止，不写设备。
#      随后以禁止替换的方式（pm install -R）首装旧版 APK，必须得到明确的 Success；
#   2. 写入标准合法的 Preferences DataStore（含最新时间戳 last_update_check_at 与非空 latest_seen_tag）；
#   3. 冷启动旧版确认正常就绪并强停；
#   4. 不清数据原位覆盖安装新版 APK（pm install -r）；
#   5. 冷启动新版，校验进程持续存活、logcat 零 Java/Native 崩溃、files/crashes/ 无新增报告且存量种子键留存；
#   6. 首装成功后，退出时卸载该包（--keep-installed 时保留）；首装未成功则不卸载任何东西。
# 请在专用的隔离设备上运行：运行期间被他人替换的同名包无法被识别。
set -euo pipefail

SERIAL=""
FROM_APK=""
TO_APK=""
PKG=""
SEED_TAG="v9.9.9"
USE_ROOT=false
KEEP_INSTALLED=false
INSTALLED_BY_SCRIPT=false
PKG_GIVEN=false

usage() {
  cat <<'EOF' >&2
Usage: verify-upgrade-smoke.sh --serial <serial> --from <old.apk> --to <new.apk> [--package <pkg>] [--seed-tag <tag>] [--root] [--keep-installed]
EOF
  exit 2
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --serial) [ "$#" -ge 2 ] || usage; SERIAL="$2"; shift 2 ;;
    --from) [ "$#" -ge 2 ] || usage; FROM_APK="$2"; shift 2 ;;
    --to) [ "$#" -ge 2 ] || usage; TO_APK="$2"; shift 2 ;;
    --package) [ "$#" -ge 2 ] || usage; PKG="$2"; PKG_GIVEN=true; shift 2 ;;
    --seed-tag) [ "$#" -ge 2 ] || usage; SEED_TAG="$2"; shift 2 ;;
    --root) USE_ROOT=true; shift ;;
    --keep-installed) KEEP_INSTALLED=true; shift ;;
    *) usage ;;
  esac
done

[ -n "$SERIAL" ] && [ -f "$FROM_APK" ] && [ -f "$TO_APK" ] || usage

# Everything below up to the first device write only reads the two APKs and queries the device.
build_tool() {
  ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/*/"$1" 2>/dev/null | sort -V | tail -1 || true
}
AAPT2="${AAPT2:-$(build_tool aapt2)}"
APKSIGNER="${APKSIGNER:-$(build_tool apksigner)}"
[ -n "$AAPT2" ] && [ -n "$APKSIGNER" ] || { echo "❌ 找不到 aapt2 或 apksigner，无法在写设备前核对两个 APK" >&2; exit 1; }

valid_package() { [[ $1 =~ ^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$ ]]; }

# Each reader takes a tool's whole output only when the tool succeeded and walks it line by line
# (no pipe that a matching grep could close early under pipefail), failing on an empty or
# ambiguous answer instead of guessing.
apk_package() {
  local out line count=0 name=""
  out="$("$AAPT2" dump badging "$1")" || return 1
  while IFS= read -r line; do
    case "$line" in
      "package: "*) count=$((count + 1)); [[ $line =~ ^package:\ name=\'([^\']*)\' ]] && name=${BASH_REMATCH[1]} || name="" ;;
    esac
  done <<<"$out"
  [ "$count" = 1 ] && valid_package "$name" || return 1
  printf '%s\n' "$name"
}
apk_signers() {
  local out line digests=()
  out="$("$APKSIGNER" verify --print-certs "$1")" || return 1
  while IFS= read -r line; do
    if [[ $line =~ ^Signer\ \#[0-9]+\ certificate\ SHA-256\ digest:\ (.*)$ ]]; then
      local digest=${BASH_REMATCH[1]}
      [[ $digest =~ ^[0-9a-f]{64}$ ]] || return 1
      digests+=("$digest")
    fi
  done <<<"$out"
  [ "${#digests[@]}" -gt 0 ] || return 1
  printf '%s\n' "${digests[@]}" | sort
}

FROM_PKG="$(apk_package "$FROM_APK")" || { echo "❌ 无法解析旧版 APK 的包名" >&2; exit 1; }
TO_PKG="$(apk_package "$TO_APK")" || { echo "❌ 无法解析候选 APK 的包名" >&2; exit 1; }
if [ "$FROM_PKG" != "$TO_PKG" ]; then
  echo "❌ 旧版包名 ($FROM_PKG) 与候选包名 ($TO_PKG) 不一致，无法原位覆盖升级" >&2
  exit 1
fi
if [ "$PKG_GIVEN" = true ] && [ "$PKG" != "$TO_PKG" ]; then
  echo "❌ --package ($PKG) 与 APK 包名 ($TO_PKG) 不一致" >&2
  exit 1
fi
PKG="$TO_PKG"
valid_package "$PKG" || { echo "❌ 非法包名：$PKG" >&2; exit 1; }

FROM_CERTS="$(apk_signers "$FROM_APK")" || { echo "❌ 无法读取旧版 APK 的签名证书" >&2; exit 1; }
TO_CERTS="$(apk_signers "$TO_APK")" || { echo "❌ 无法读取候选 APK 的签名证书" >&2; exit 1; }
[ "$FROM_CERTS" = "$TO_CERTS" ] || { echo "❌ 旧版与候选 APK 的签名证书不同，无法原位覆盖升级" >&2; exit 1; }
[[ "$SEED_TAG" =~ ^[A-Za-z0-9._+-]+$ ]] || { echo "❌ 非法种子标签：$SEED_TAG" >&2; exit 1; }

PKG_RE="$(printf '%s' "$PKG" | sed 's/[.[\*^$()+?{|]/\\&/g')"

adb_cmd() { adb -s "$SERIAL" "$@"; }
sh_priv() {
  if [ "$USE_ROOT" = true ]; then
    adb_cmd shell "su -c $(printf '%q' "$1")"
  else
    adb_cmd shell "$1"
  fi
}

# The device must be reachable and must not know the package for any user, installed or kept
# after an uninstall: this script never touches an installation or data it did not create, so a
# known package or an answer that is not clean stops the run before the first write.
# Sets ANSWER to a device command's whole answer, stdout and stderr, keeping every line it sent:
# command substitution would drop trailing blank lines, so a sentinel holds them, and only one
# final line ending (LF or CRLF) is removed. Returns the command's failure.
ANSWER=""
device_answer() {
  local status=0
  ANSWER="$(sh_priv "$1" 2>&1; status=$?; printf .; exit "$status")" || status=$?
  ANSWER=${ANSWER%.}
  ANSWER=${ANSWER%$'\n'}
  ANSWER=${ANSWER%$'\r'}
  return "$status"
}
refuse_unknown() { echo "❌ 无法确认设备上是否已有 $PKG（$1），未做任何改动" >&2; exit 1; }
STATE="$(adb_cmd get-state 2>/dev/null)" || { echo "❌ 设备 $SERIAL 不可用" >&2; exit 1; }
[ "$(printf '%s' "$STATE" | tr -d '\r\n')" = "device" ] || { echo "❌ 设备 $SERIAL 不可用" >&2; exit 1; }
device_answer "pm list packages -u --user all '$PKG'; echo rc=\$?" || refuse_unknown "查询未完成"
PM_LIST=$ANSWER
# A clean answer is zero or more package records followed by exactly one final rc=0; anything
# else, including the target itself, stops here.
PM_RC_SEEN=false
while IFS= read -r line; do
  line=${line%$'\r'}
  [ "$PM_RC_SEEN" = false ] || refuse_unknown "回答异常"
  case "$line" in
    rc=0) PM_RC_SEEN=true ;;
    "package:$PKG")
      echo "❌ 设备上已有 $PKG（某个用户已安装或卸载后保留了数据）。脚本不会动既有安装，请换一台没有该包的隔离设备" >&2
      exit 1 ;;
    package:*) valid_package "${line#package:}" || refuse_unknown "回答异常" ;;
    *) refuse_unknown "回答异常" ;;
  esac
done <<<"$PM_LIST"
[ "$PM_RC_SEEN" = true ] || refuse_unknown "查询失败"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/moke-upgrade-smoke.XXXXXXXX")"
REMOTE_TMP="/data/local/tmp/moke-upgrade-smoke-$$"
cleanup() {
  adb_cmd shell "rm -rf '$REMOTE_TMP'" >/dev/null 2>&1 || true
  if [ "$KEEP_INSTALLED" = false ] && [ "$INSTALLED_BY_SCRIPT" = true ]; then
    sh_priv "pm uninstall '$PKG'" >/dev/null 2>&1 || true
  fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

# 构造合法 androidx.datastore.preferences PreferencesProto 二进制文件
# 同时写入当前时间戳 last_update_check_at，防止 Step 3 旧版启动时静默联网将 latest_seen_tag 清空
SEED_PB="$TMP_DIR/moke_settings.preferences_pb"
python3 - "$SEED_PB" "$SEED_TAG" <<'PY'
import sys, time

out_path, seed_tag = sys.argv[1], sys.argv[2]

def varint(v: int) -> bytes:
    buf = bytearray()
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            buf.append(b | 0x80)
        else:
            buf.append(b)
            return bytes(buf)

def field_varint(num: int, v: int) -> bytes:
    return varint((num << 3) | 0) + varint(v)

def field_bytes(num: int, payload: bytes) -> bytes:
    return varint((num << 3) | 2) + varint(len(payload)) + payload

def string_entry(key: str, val: str) -> bytes:
    # PreferencesProto.Value: field 5 = string
    val_msg = field_bytes(5, val.encode("utf-8"))
    entry_msg = field_bytes(1, key.encode("utf-8")) + field_bytes(2, val_msg)
    return field_bytes(1, entry_msg)

def long_entry(key: str, val: int) -> bytes:
    # PreferencesProto.Value: field 4 = int64 (long)
    val_msg = field_varint(4, val)
    entry_msg = field_bytes(1, key.encode("utf-8")) + field_bytes(2, val_msg)
    return field_bytes(1, entry_msg)

now_ms = int(time.time() * 1000)
data = b"".join([
    long_entry("last_update_check_at", now_ms),
    string_entry("latest_seen_tag", seed_tag),
    string_entry("latest_seen_url", f"https://github.com/briqt/moke-terminal/releases/tag/{seed_tag}"),
    string_entry("color_scheme_id", "tokyo_night"),
])
with open(out_path, "wb") as f:
    f.write(data)
PY

echo "==> [1/5] 准备并安装旧版基线 APK ($PKG)"
adb_cmd shell "mkdir -p '$REMOTE_TMP'"
adb_cmd push "$FROM_APK" "$REMOTE_TMP/from.apk" >/dev/null
adb_cmd push "$TO_APK" "$REMOTE_TMP/to.apk" >/dev/null
adb_cmd push "$SEED_PB" "$REMOTE_TMP/moke_settings.preferences_pb" >/dev/null
# -R refuses to replace: if the package appeared since the check, the install fails and nothing
# is claimed. Only an explicit Success makes the package ours to remove later.
device_answer "pm install -R '$REMOTE_TMP/from.apk'" || {
  echo "❌ 旧版安装失败，未改动设备上的既有安装：$ANSWER" >&2; exit 1; }
FIRST_INSTALL=$ANSWER
[ "$FIRST_INSTALL" = "Success" ] || {
  echo "❌ 旧版安装的回执不是唯一的 Success：$FIRST_INSTALL" >&2; exit 1; }
INSTALLED_BY_SCRIPT=true

echo "==> [2/5] 注入满载存量 DataStore（含 latest_seen_tag=$SEED_TAG）"
if [ "$USE_ROOT" = true ]; then
  APP_UID="$(sh_priv "stat -c '%u' /data/data/$PKG" | tr -d '\r\n')"
  [ -n "$APP_UID" ] || { echo "无法获取应用 UID" >&2; exit 1; }
  sh_priv "mkdir -p /data/data/$PKG/files/datastore && cp '$REMOTE_TMP/moke_settings.preferences_pb' /data/data/$PKG/files/datastore/moke_settings.preferences_pb && chown -R $APP_UID:$APP_UID /data/data/$PKG/files && chmod 700 /data/data/$PKG/files /data/data/$PKG/files/datastore && chmod 600 /data/data/$PKG/files/datastore/moke_settings.preferences_pb && (restorecon -RF /data/data/$PKG/files 2>/dev/null || true)"
else
  adb_cmd shell "run-as '$PKG' sh -c 'mkdir -p files/datastore && cat > files/datastore/moke_settings.preferences_pb'" < "$SEED_PB"
fi

echo "==> [3/5] 冷启动旧版确认基线运行后强停"
adb_cmd logcat -c
sh_priv "am start -W -n '$PKG/com.briqt.moke.MainActivity'"
sleep 2
sh_priv "am force-stop '$PKG'"
if [ "$USE_ROOT" = true ]; then
  sh_priv "rm -rf /data/data/$PKG/files/crashes"
else
  adb_cmd shell "run-as '$PKG' rm -rf files/crashes" >/dev/null 2>&1 || true
fi

echo "==> [4/5] 不清数据原位覆盖安装候选 APK（pm install -r）"
sh_priv "pm install -r '$REMOTE_TMP/to.apk'"

echo "==> [5/5] 冷启动候选版本并校验零崩溃与存量留存"
adb_cmd logcat -c
sh_priv "am start -W -n '$PKG/com.briqt.moke.MainActivity'"
sleep 4

PID="$(adb_cmd shell "pidof '$PKG'" | tr -d '\r\n' || true)"
[ -n "$PID" ] || {
  echo "❌ 覆盖升级后冷启动失败：进程未存活！" >&2
  adb_cmd logcat -d -b crash | tail -n 60 >&2 || true
  exit 1
}

CRASH_LOG="$(adb_cmd logcat -d -b crash || true)"
if grep -Eq "Process: ${PKG_RE}(:[^,[:space:]]+)?,|>>> ${PKG_RE}(:[^,[:space:]]+)? <<<" <<<"$CRASH_LOG"; then
  echo "❌ 覆盖升级后检测到崩溃日志：" >&2
  printf '%s\n' "$CRASH_LOG" | grep -E -A 15 "Process: ${PKG_RE}(:[^,[:space:]]+)?,|>>> ${PKG_RE}(:[^,[:space:]]+)? <<<" >&2 || true
  exit 1
fi

if [ "$USE_ROOT" = true ]; then
  CRASH_FILES="$(sh_priv "ls /data/data/$PKG/files/crashes/report_*.json 2>/dev/null || true" | tr -d '\r')"
  SEED_PRESENT="$(sh_priv "grep -a -F -q -- '$SEED_TAG' /data/data/$PKG/files/datastore/moke_settings.preferences_pb && echo OK || echo MISSING" | tr -d '\r\n')"
else
  CRASH_FILES="$(adb_cmd shell "run-as '$PKG' sh -c 'ls files/crashes/report_*.json 2>/dev/null || true'" | tr -d '\r')"
  SEED_PRESENT="$(adb_cmd shell "run-as '$PKG' sh -c \"grep -a -F -q -- '$SEED_TAG' files/datastore/moke_settings.preferences_pb && echo OK || echo MISSING\"" | tr -d '\r\n')"
fi

if [ -n "$CRASH_FILES" ]; then
  echo "❌ 覆盖升级后检测到端侧捕获的新崩溃报告：" >&2
  echo "$CRASH_FILES" >&2
  exit 1
fi
[ "$SEED_PRESENT" = "OK" ] || { echo "❌ 覆盖升级后存量 DataStore 缺失或种子键 ($SEED_TAG) 未保留！" >&2; exit 1; }

echo "✅ 存量原位覆盖升级冒烟通过（$PKG, pid=$PID, seed=$SEED_TAG, 零崩溃）"
