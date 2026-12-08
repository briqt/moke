#!/usr/bin/env bash
# 构建 moke 的 mosh native 产物（可复现，16 KB 页大小对齐）：
#   - libmosh-client.so : mosh-client 可执行文件（mosh 1.4.0 前端 + rjyo/mosh-android 预编译静态库，GPLv3）
# 产物输出到 app/src/main/jniLibs/<abi>/（该目录下的 *.so 不入库，见 .gitignore）。
# 注：PTY 子进程管理已由 Rust core（libmoke_core.so / moke-pty）统一承载，不再构建旧版 libtermux.so。
#
# 依赖：Android NDK r30（或兼容）、curl、tar、git、python3。
# 用法：ANDROID_NDK=/path/to/ndk ./scripts/build-mosh-native.sh [abi ...]
#   abi 默认 arm64-v8a，可传 armeabi-v7a / x86_64。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ABIS=("$@"); [ ${#ABIS[@]} -eq 0 ] && ABIS=(arm64-v8a)
API=30
MOSH_TAG="mosh-1.4.0"
MOSH_COMMIT="bc73a26316ede2a79259d859f8ee309b32412420"
RJYO_URL="https://github.com/rjyo/mosh-android/releases/download/v1.0.0/mosh-android-libs-v1.0.0.tar.gz"
RJYO_SHA256="8a6c88d9d7646d796db0a7f58571564d59b8dcdc7836b0dbf679318a23141005"

# 定位 NDK
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
if [ -z "$NDK" ]; then
  NDK="$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/ndk/30.* "$HOME"/android-sdk/ndk/30.* 2>/dev/null | head -1 || true)"
fi
[ -n "$NDK" ] && [ -d "$NDK" ] || { echo "找不到 NDK，请设置 ANDROID_NDK_HOME 或 ANDROID_NDK"; exit 1; }
HOSTTAG="$(uname | tr '[:upper:]' '[:lower:]')-x86_64"
TC="$NDK/toolchains/llvm/prebuilt/$HOSTTAG"

WORK="$REPO_ROOT/build/mosh-native"
RJYO="$WORK/rjyo/android-libs"
MOSH="$WORK/mosh-src"
mkdir -p "$WORK"

# 1) rjyo 预编译静态库 + 头文件（强制 SHA-256 完整性校验并每次从已校验归档干净解压，防缓存目录残留或篡改）
verify_rjyo_tarball() {
  local actual
  actual="$(sha256sum < "$1")"
  actual="${actual%% *}"
  [ "$actual" = "$RJYO_SHA256" ] || {
    echo "❌ rjyo.tar.gz SHA-256 校验失败！期望 $RJYO_SHA256，实际 $actual" >&2
    rm -rf "$1" "$WORK/rjyo"
    exit 1
  }
}
if [ ! -f "$WORK/rjyo.tar.gz" ]; then
  echo "==> 下载 rjyo/mosh-android 预编译库"
  curl -fsSL "$RJYO_URL" -o "$WORK/rjyo.tar.gz"
fi
verify_rjyo_tarball "$WORK/rjyo.tar.gz"
rm -rf "$WORK/rjyo"
mkdir -p "$WORK/rjyo"
tar xzf "$WORK/rjyo.tar.gz" -C "$WORK/rjyo"

# 2) mosh 源码（前端，强制锁定不可变 Git Commit SHA 并硬重置工作树，防可变 Tag 劫持或缓存目录污染）
if [ ! -d "$MOSH/.git" ]; then
  echo "==> 克隆 mosh $MOSH_TAG ($MOSH_COMMIT)"
  rm -rf "$MOSH"
  git clone --depth 1 --branch "$MOSH_TAG" https://github.com/mobile-shell/mosh.git "$MOSH"
fi
ACTUAL_MOSH_COMMIT="$(git -C "$MOSH" rev-parse HEAD 2>/dev/null || true)"
[ "$ACTUAL_MOSH_COMMIT" = "$MOSH_COMMIT" ] || {
  echo "❌ mosh 源码 Commit 校验失败！期望 $MOSH_COMMIT，实际 $ACTUAL_MOSH_COMMIT" >&2
  rm -rf "$MOSH"
  exit 1
}
git -C "$MOSH" reset --hard "$MOSH_COMMIT" >/dev/null
git -C "$MOSH" clean -fdx >/dev/null

# 3) 用 rjyo 打过 Android 补丁的头覆盖到 mosh 源码树对应位置 + 补 config/version/pb.h
INC="$RJYO/include"
for h in "$INC"/*.h; do
  b="$(basename "$h")"; dst="$(find "$MOSH/src" -name "$b" 2>/dev/null | head -1)"
  [ -n "$dst" ] && cp -f "$h" "$dst" || true
done
cp -f "$INC/config.h"  "$MOSH/src/include/config.h" 2>/dev/null || true
cp -f "$INC/version.h" "$MOSH/src/frontend/version.h" 2>/dev/null || true
cp -f "$INC"/hostinput.pb.h "$INC"/transportinstruction.pb.h "$INC"/userinput.pb.h "$MOSH/src/protobufs/" 2>/dev/null || true
printf '#pragma once\n#include <string>\n#include <vector>\n#include <list>\n#include <map>\n#include <deque>\nusing namespace std;\n' > "$WORK/prelude.h"

for ABI in "${ABIS[@]}"; do
  case "$ABI" in
    arm64-v8a) TR=aarch64-linux-android ;;
    armeabi-v7a) TR=armv7a-linux-androideabi ;;
    x86_64) TR=x86_64-linux-android ;;
    *) echo "未知 ABI $ABI"; exit 1 ;;
  esac
  CXX="$TC/bin/${TR}${API}-clang++"
  OUT="$REPO_ROOT/app/src/main/jniLibs/$ABI"; mkdir -p "$OUT"
  rm -f "$OUT/libtermux.so"
  LIBDIR="$RJYO/static/$ABI"; FE="$MOSH/src/frontend"

  echo "==> [$ABI] libmosh-client.so (16 KB page-aligned)"
  "$CXX" -std=c++17 -O2 -fPIE -pie -fexceptions -frtti -DHAVE_CONFIG_H -Wno-deprecated-declarations \
    -ffile-prefix-map="$REPO_ROOT"=mosh-build \
    -ffile-prefix-map="$NDK"=/ndk \
    -include "$WORK/prelude.h" \
    -I"$INC" -I"$INC/ncursesw" -I"$MOSH" \
    -I"$FE" -I"$MOSH/src/terminal" -I"$MOSH/src/network" -I"$MOSH/src/crypto" \
    -I"$MOSH/src/statesync" -I"$MOSH/src/util" -I"$MOSH/src/protobufs" -I"$MOSH/src/include" \
    "$FE/mosh-client.cc" "$FE/stmclient.cc" "$FE/terminaloverlay.cc" \
    -o "$OUT/libmosh-client.so" \
    -Wl,-z,max-page-size=16384 \
    -Wl,-z,common-page-size=16384 \
    -Wl,--build-id=none \
    -Wl,--start-group \
      "$LIBDIR/libmoshnetwork.a" "$LIBDIR/libmoshstatesync.a" "$LIBDIR/libmoshterminal.a" \
      "$LIBDIR/libmoshcrypto.a" "$LIBDIR/libmoshutil.a" "$LIBDIR/libmoshprotos.a" "$LIBDIR/libprotobuf.a" \
      $(ls "$LIBDIR"/libabsl_*.a 2>/dev/null) $(ls "$LIBDIR"/libutf8_*.a 2>/dev/null) \
      "$LIBDIR/libssl.a" "$LIBDIR/libcrypto.a" "$LIBDIR/libncursesw.a" \
    -Wl,--end-group -static-libstdc++ -llog -lz -lm
  "$TC/bin/llvm-strip" --strip-unneeded "$OUT/libmosh-client.so"
  echo "==> [$ABI] 完成: $(ls -lh "$OUT"/*.so | awk '{print $9, $5}')"
done

bash "$REPO_ROOT/scripts/verify-elf-alignment.sh" check
echo "全部完成。"
