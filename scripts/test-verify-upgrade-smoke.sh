#!/usr/bin/env bash
# Regression test for verify-upgrade-smoke.sh with stand-in adb, aapt2 and apksigner:
# no refusal path may write to the device, and only an installation the script made is removed.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMPD="$(mktemp -d "${TMPDIR:-/tmp}/moke-upgrade-smoke-test.XXXXXX")"
trap 'rm -rf -- "$TMPD"' EXIT
BIN="$TMPD/bin"
mkdir -p "$BIN"
: >"$TMPD/old.apk"
: >"$TMPD/new.apk"

# The stand-ins read their behaviour from FAKE_* variables and log every adb call.
cat >"$BIN/adb" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >>"$FAKE_LOG"
[ "$1" = "-s" ] && shift 2
case "$1" in
  get-state) echo "${FAKE_STATE:-device}" ;;
  push|logcat) exit 0 ;;
  shell)
    shift
    cmd="$*"
    case "$cmd" in
      *"pm list packages"*)
        [ "${FAKE_LIST:-absent}" = installed ] && echo "package:com.example.app"
        [ "${FAKE_LIST:-absent}" = broken ] && { echo "rc=1"; exit 0; }
        echo "rc=0" ;;
      *"pm install"*) [ "${FAKE_INSTALL:-ok}" = fail ] && { echo "Failure"; exit 1; }; echo "Success" ;;
      *pidof*) echo 4242 ;;
      *"echo OK || echo MISSING"*) echo OK ;;
      *) : ;;
    esac ;;
esac
EOF
cat >"$BIN/aapt2" <<'EOF'
#!/usr/bin/env bash
case "$3" in
  *old.apk) echo "package: name='${FAKE_OLD_PKG:-com.example.app}' versionCode='1'" ;;
  *) echo "package: name='${FAKE_NEW_PKG:-com.example.app}' versionCode='2'" ;;
esac
EOF
cat >"$BIN/apksigner" <<'EOF'
#!/usr/bin/env bash
case "$3" in
  *old.apk) echo "Signer #1 certificate SHA-256 digest: ${FAKE_OLD_CERT:-aa}" ;;
  *) echo "Signer #1 certificate SHA-256 digest: ${FAKE_NEW_CERT:-aa}" ;;
esac
EOF
printf '#!/usr/bin/env bash\nexit 0\n' >"$BIN/sleep"
chmod +x "$BIN"/*

run() { # run <name> <expected exit: 0|fail> <expected uninstalls> [env...] -- [args...]
  local name=$1 want=$2 uninstalls=$3; shift 3
  local envs=()
  while [ "$1" != "--" ]; do envs+=("$1"); shift; done
  shift
  local log="$TMPD/$name.log" rc=0
  : >"$log"
  env PATH="$BIN:$PATH" AAPT2="$BIN/aapt2" APKSIGNER="$BIN/apksigner" FAKE_LOG="$log" "${envs[@]}" \
    bash "$REPO_ROOT/scripts/verify-upgrade-smoke.sh" --serial fake \
    --from "$TMPD/old.apk" --to "$TMPD/new.apk" "$@" >"$TMPD/$name.out" 2>&1 || rc=$?
  if [ "$want" = 0 ] && [ "$rc" -ne 0 ]; then echo "FAIL $name: exit $rc"; cat "$TMPD/$name.out"; exit 1; fi
  if [ "$want" = fail ] && [ "$rc" -eq 0 ]; then echo "FAIL $name: expected a refusal"; exit 1; fi
  local got
  got=$(grep -c 'pm uninstall' "$log" || true)
  [ "$got" -eq "$uninstalls" ] || { echo "FAIL $name: $got uninstalls, expected $uninstalls"; cat "$log"; exit 1; }
  if [ "$want" = fail ] && [ "$name" != install-fails ] && grep -Eq 'push|pm install|run-as|am start' "$log"; then
    echo "FAIL $name: wrote to the device before refusing"; cat "$log"; exit 1
  fi
  echo "ok   $name"
}

run package-mismatch  fail 0 FAKE_NEW_PKG=com.example.other --
run package-flag      fail 0 -- --package com.example.other
run cert-mismatch     fail 0 FAKE_NEW_CERT=bb --
run device-missing    fail 0 FAKE_STATE=offline --
run already-installed fail 0 FAKE_LIST=installed --
run query-unanswered  fail 0 FAKE_LIST=broken --
run install-fails     fail 0 FAKE_INSTALL=fail --
run upgrade-passes    0    1 --
run keep-installed    0    0 -- --keep-installed
