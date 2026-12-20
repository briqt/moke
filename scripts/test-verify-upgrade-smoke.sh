#!/usr/bin/env bash
# Regression test for verify-upgrade-smoke.sh with stand-in adb, aapt2 and apksigner:
# a refusal before the first install issues nothing but read-only device queries, a failed first
# install claims nothing, and only a package the script installed is removed (not with --keep-installed).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMPD="$(mktemp -d "${TMPDIR:-/tmp}/moke-upgrade-smoke-test.XXXXXX")"
trap 'rm -rf -- "$TMPD"' EXIT
BIN="$TMPD/bin"
mkdir -p "$BIN"
: >"$TMPD/old.apk"
: >"$TMPD/new.apk"
CERT_A=$(printf 'a%.0s' {1..64})
CERT_B=$(printf 'b%.0s' {1..64})

# adb logs one normalized line per call: STATE; SH, or SU for a call wrapped in su -c (which must
# carry exactly one argument), followed by the command the device shell would run; or the
# subcommand name. The package query is answered only when it really ends with `echo rc=$?`.
cat >"$BIN/adb" <<'EOF'
#!/usr/bin/env bash
[ "$1" = "-s" ] && shift 2
case "$1" in
  get-state) echo STATE >>"$FAKE_LOG"; echo "${FAKE_STATE:-device}"; exit "${FAKE_STATE_RC:-0}" ;;
  shell) ;;
  logcat)
    echo logcat >>"$FAKE_LOG"
    if [ "$2" = -d ] && [ "${FAKE_CRASH:-}" = long ]; then
      echo "Process: com.example.app, PID: 4242"
      for i in $(seq 1 5000); do echo "    at frame$i"; done
    fi
    exit 0 ;;
  *) echo "$1" >>"$FAKE_LOG"; exit 0 ;;
esac
shift
cmd="$*"
tag=SH
if [[ $cmd == "su -c "* ]]; then
  eval "set -- ${cmd#su -c }"
  [ "$#" -eq 1 ] || { echo "BAD su arguments: $#" >>"$FAKE_LOG"; exit 1; }
  cmd=$1 tag=SU
fi
echo "$tag $cmd" >>"$FAKE_LOG"
# Enough records to overflow a pipe buffer, so an early-exiting reader would break the writer.
prefix_records() { for i in $(seq 1 4096); do echo "package:com.example.app.extra$i"; done; }
case "$cmd" in
  *"pm list packages"*)
    [[ $cmd == *'; echo rc=$?' ]] || exit 0
    case "${FAKE_LIST:-absent}" in
      installed) echo "package:com.example.app" ;;
      long-hit) echo "package:com.example.app"; prefix_records ;;
      long-garbage) echo "Error: unknown user"; prefix_records ;;
      stderr-error) echo "Error: unknown user" >&2 ;;
      blank-line) echo "" ;;
      bad-dots) echo "package:com.example.app..bad" ;;
      trailing-blank) echo "rc=0"; echo ""; exit 0 ;;
      other-user) [[ $cmd == *"--user all"* ]] && echo "package:com.example.app" ;;
      retained) [[ $cmd == *" -u "* ]] && echo "package:com.example.app" ;;
      prefix) echo "package:com.example.app.extra" ;;
      garbage) echo "Error: unknown user" ;;
      broken) echo "rc=1"; exit 0 ;;
      exit-fails) echo "rc=0"; exit 1 ;;
    esac
    echo "rc=0" ;;
  *"pm install"*from.apk*)
    case "${FAKE_FIRST:-ok}" in
      fail) echo "Failure [INSTALL_FAILED_INVALID_APK]"; exit 1 ;;
      raced) [[ $cmd == *" -R "* ]] && { echo "Failure [INSTALL_FAILED_ALREADY_EXISTS]"; exit 1; }; echo "Success" ;;
      silent) echo "Failure [INSTALL_FAILED_INTERNAL_ERROR]" ;;
      mixed) echo "Success"; echo "Failure [INSTALL_FAILED_INTERNAL_ERROR]" ;;
      cr-inside) printf 'Suc\rcess\n' ;;
      extra-cr) printf 'Success\r\r\n' ;;
      crlf) printf 'Success\r\n' ;;
      trailing-blank) printf 'Success\n\n' ;;
      *) echo "Success" ;;
    esac ;;
  *"pm install"*to.apk*) [ "${FAKE_CANDIDATE:-ok}" = fail ] && { echo "Failure"; exit 1; }; echo "Success" ;;
  *pidof*) echo 4242 ;;
  *"stat -c"*) echo 10123 ;;
  *"echo OK || echo MISSING"*) echo OK ;;
esac
exit 0
EOF
cat >"$BIN/aapt2" <<'EOF'
#!/usr/bin/env bash
case "$3" in
  *old.apk) echo "package: name='${FAKE_OLD_PKG:-com.example.app}' versionCode='1'"
    [ -z "${FAKE_AAPT_DUP:-}" ] || echo "package: name='' versionCode='1'" ;;
  *) echo "package: name='${FAKE_NEW_PKG:-com.example.app}' versionCode='2'" ;;
esac
exit "${FAKE_AAPT_RC:-0}"
EOF
cat >"$BIN/apksigner" <<'EOF'
#!/usr/bin/env bash
case "$3" in
  *old.apk) echo "Signer #1 certificate SHA-256 digest: ${FAKE_OLD_CERT}" ;;
  *) echo "Signer #1 certificate SHA-256 digest: ${FAKE_NEW_CERT:-$FAKE_OLD_CERT}" ;;
esac
exit "${FAKE_SIGN_RC:-0}"
EOF
printf '#!/usr/bin/env bash\nexit 0\n' >"$BIN/sleep"
chmod +x "$BIN"/*

# run <name> <0|fail> <uninstalls> <pre|install|root|any> [EXPECT=text] [VAR=value...] -- [script args...]
#   EXPECT:  the refusal message must contain this text, so a case cannot pass by failing earlier
#   pre:     only read-only queries reached the device (STATE and pm list)
#   install: the run got as far as the no-replace first install, then only removed its temp dir
#   root:    the query and both installs went through su -c
run() {
  local name=$1 want=$2 uninstalls=$3 phase=$4; shift 4
  local envs=(FAKE_OLD_CERT="$CERT_A") expect=""
  while [ "$1" != "--" ]; do
    case "$1" in EXPECT=*) expect=${1#EXPECT=} ;; *) envs+=("$1") ;; esac
    shift
  done
  shift
  local log="$TMPD/$name.log" out="$TMPD/$name.out" rc=0
  : >"$log"
  env PATH="$BIN:$PATH" AAPT2="$BIN/aapt2" APKSIGNER="$BIN/apksigner" FAKE_LOG="$log" "${envs[@]}" \
    bash "$REPO_ROOT/scripts/verify-upgrade-smoke.sh" --serial fake \
    --from "$TMPD/old.apk" --to "$TMPD/new.apk" "$@" >"$out" 2>&1 || rc=$?
  fail() { echo "FAIL $name: $1"; cat "$out"; cat "$log"; exit 1; }
  if [ "$want" = 0 ]; then [ "$rc" -eq 0 ] || fail "exit $rc"; else [ "$rc" -ne 0 ] || fail "expected a refusal"; fi
  [ -z "$expect" ] || grep -qF -- "$expect" "$out" || fail "refused for another reason (expected: $expect)"
  local got
  got=$(grep -Ec '^S[HU] pm uninstall' "$log" || true)
  [ "$got" -eq "$uninstalls" ] || fail "$got uninstalls, expected $uninstalls"
  case "$phase" in
    pre) if grep -Evq '^(STATE|S[HU] pm list packages .*)$' "$log"; then fail "wrote to the device before refusing"; fi ;;
    install)
      # In order: the queries, this run's temp dir, three pushes, one no-replace first install,
      # then exactly one removal of that same temp dir and nothing else.
      local dir expected
      dir=$(sed -n "s/^SH mkdir -p '\(\/data\/local\/tmp\/moke-upgrade-smoke-[0-9]*\)'$/\1/p" "$log")
      [ -n "$dir" ] || fail "no temp dir was made before the first install"
      expected=$(printf '%s\n' STATE "$(grep '^SH pm list packages ' "$log")" "SH mkdir -p '$dir'" push push push \
        "SH pm install -R '$dir/from.apk'" "SH rm -rf '$dir'")
      [ "$(cat "$log")" = "$expected" ] || fail "did more than clean up its own temp dir after the first install failed" ;;
    root)
      grep -q '^SU pm list packages -u --user all .*; echo rc=\$?$' "$log" || fail "query did not go through su"
      grep -q '^SU pm install -R .*from.apk' "$log" || fail "first install did not go through su"
      grep -q '^SU pm install -r .*to.apk' "$log" || fail "candidate install did not go through su" ;;
  esac
  echo "ok   $name"
}

run package-mismatch   fail 0 pre EXPECT='不一致，无法原位覆盖升级' FAKE_NEW_PKG=com.example.other --
run package-flag       fail 0 pre EXPECT='--package' -- --package com.example.other
run package-flag-empty fail 0 pre EXPECT='--package' -- --package ""
run aapt-exit-fails    fail 0 pre EXPECT='无法解析旧版 APK 的包名' FAKE_AAPT_RC=1 --
run cert-mismatch      fail 0 pre EXPECT='签名证书不同' FAKE_NEW_CERT="$CERT_B" --
run signer-exit-fails  fail 0 pre EXPECT='无法读取旧版 APK 的签名证书' FAKE_SIGN_RC=1 --
run device-offline     fail 0 pre EXPECT='不可用' FAKE_STATE=offline --
run state-exit-fails   fail 0 pre EXPECT='不可用' FAKE_STATE_RC=1 --
run already-installed  fail 0 pre EXPECT='设备上已有' FAKE_LIST=installed --
run other-user         fail 0 pre EXPECT='设备上已有' FAKE_LIST=other-user --
run retained-data      fail 0 pre EXPECT='设备上已有' FAKE_LIST=retained --
run query-unanswered   fail 0 pre EXPECT='回答异常' FAKE_LIST=broken --
run query-garbage      fail 0 pre EXPECT='回答异常' FAKE_LIST=garbage --
run query-exit-fails   fail 0 pre EXPECT='查询未完成' FAKE_LIST=exit-fails --
run long-list-hit      fail 0 pre EXPECT='设备上已有' FAKE_LIST=long-hit --
run long-list-garbage  fail 0 pre EXPECT='回答异常' FAKE_LIST=long-garbage --
run query-stderr       fail 0 pre EXPECT='回答异常' FAKE_LIST=stderr-error --
run query-blank-line   fail 0 pre EXPECT='回答异常' FAKE_LIST=blank-line --
run query-trailing-blank fail 0 pre EXPECT='回答异常' FAKE_LIST=trailing-blank --
run package-bad-dots   fail 0 pre EXPECT='回答异常' FAKE_LIST=bad-dots --
run package-empty-dup  fail 0 pre EXPECT='无法解析旧版 APK 的包名' FAKE_AAPT_DUP=1 --
run first-install-fails  fail 0 install EXPECT='旧版安装失败' FAKE_FIRST=fail --
run first-install-raced  fail 0 install EXPECT='旧版安装失败' FAKE_FIRST=raced --
run first-install-silent fail 0 install EXPECT='不是唯一的 Success' FAKE_FIRST=silent --
run first-install-mixed  fail 0 install EXPECT='不是唯一的 Success' FAKE_FIRST=mixed --
run first-install-cr-inside fail 0 install EXPECT='不是唯一的 Success' FAKE_FIRST=cr-inside --
run first-install-extra-cr  fail 0 install EXPECT='不是唯一的 Success' FAKE_FIRST=extra-cr --
run first-install-trailing  fail 0 install EXPECT='不是唯一的 Success' FAKE_FIRST=trailing-blank --
run first-install-crlf      0    1 any FAKE_FIRST=crlf --
run same-prefix-package  0    1 any FAKE_LIST=prefix --
run candidate-fails      fail 1 any FAKE_CANDIDATE=fail --
run candidate-fails-kept fail 0 any FAKE_CANDIDATE=fail -- --keep-installed
run crash-in-long-log    fail 1 any EXPECT='检测到崩溃日志' FAKE_CRASH=long --
run upgrade-passes       0    1 any --
run keep-installed       0    0 any -- --keep-installed
run root-upgrade-passes  0    1 root -- --root
