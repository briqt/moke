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

# adb logs one normalized line per call: STATE, or SH followed by the command the device shell
# would run (a root call is unwrapped from su -c first), or the subcommand name.
cat >"$BIN/adb" <<'EOF'
#!/usr/bin/env bash
[ "$1" = "-s" ] && shift 2
case "$1" in
  get-state) echo STATE >>"$FAKE_LOG"; echo "${FAKE_STATE:-device}"; exit "${FAKE_STATE_RC:-0}" ;;
  shell) ;;
  *) echo "$1" >>"$FAKE_LOG"; exit 0 ;;
esac
shift
cmd="$*"
if [[ $cmd == "su -c "* ]]; then eval "set -- ${cmd#su -c }"; cmd=$1; fi
echo "SH $cmd" >>"$FAKE_LOG"
case "$cmd" in
  *"pm list packages"*)
    case "${FAKE_LIST:-absent}" in
      installed) echo "package:com.example.app" ;;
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
  *old.apk) echo "package: name='${FAKE_OLD_PKG:-com.example.app}' versionCode='1'" ;;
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

# run <name> <0|fail> <uninstalls> <pre|install|any> [VAR=value...] -- [script args...]
#   pre:     only read-only queries reached the device (STATE and pm list)
#   install: the run got as far as the no-replace first install and stopped there
run() {
  local name=$1 want=$2 uninstalls=$3 phase=$4; shift 4
  local envs=(FAKE_OLD_CERT="$CERT_A")
  while [ "$1" != "--" ]; do envs+=("$1"); shift; done
  shift
  local log="$TMPD/$name.log" out="$TMPD/$name.out" rc=0
  : >"$log"
  env PATH="$BIN:$PATH" AAPT2="$BIN/aapt2" APKSIGNER="$BIN/apksigner" FAKE_LOG="$log" "${envs[@]}" \
    bash "$REPO_ROOT/scripts/verify-upgrade-smoke.sh" --serial fake \
    --from "$TMPD/old.apk" --to "$TMPD/new.apk" "$@" >"$out" 2>&1 || rc=$?
  fail() { echo "FAIL $name: $1"; cat "$out"; cat "$log"; exit 1; }
  if [ "$want" = 0 ]; then [ "$rc" -eq 0 ] || fail "exit $rc"; else [ "$rc" -ne 0 ] || fail "expected a refusal"; fi
  local got
  got=$(grep -c '^SH pm uninstall' "$log" || true)
  [ "$got" -eq "$uninstalls" ] || fail "$got uninstalls, expected $uninstalls"
  case "$phase" in
    pre) if grep -Evq '^(STATE|SH pm list packages .*)$' "$log"; then fail "wrote to the device before refusing"; fi ;;
    install)
      grep -q "^SH pm install -R .*from.apk" "$log" || fail "never tried the no-replace first install"
      if grep -Eq 'run-as|am start|datastore|to\.apk' "$log"; then fail "went on after the first install failed"; fi ;;
  esac
  echo "ok   $name"
}

run package-mismatch   fail 0 pre FAKE_NEW_PKG=com.example.other --
run package-flag       fail 0 pre -- --package com.example.other
run package-flag-empty fail 0 pre -- --package ""
run aapt-exit-fails    fail 0 pre FAKE_AAPT_RC=1 --
run cert-mismatch      fail 0 pre FAKE_NEW_CERT="$CERT_B" --
run signer-exit-fails  fail 0 pre FAKE_SIGN_RC=1 --
run device-offline     fail 0 pre FAKE_STATE=offline --
run state-exit-fails   fail 0 pre FAKE_STATE_RC=1 --
run already-installed  fail 0 pre FAKE_LIST=installed --
run other-user         fail 0 pre FAKE_LIST=other-user --
run retained-data      fail 0 pre FAKE_LIST=retained --
run query-unanswered   fail 0 pre FAKE_LIST=broken --
run query-garbage      fail 0 pre FAKE_LIST=garbage --
run query-exit-fails   fail 0 pre FAKE_LIST=exit-fails --
run first-install-fails  fail 0 install FAKE_FIRST=fail --
run first-install-raced  fail 0 install FAKE_FIRST=raced --
run first-install-silent fail 0 install FAKE_FIRST=silent --
run same-prefix-package  0    1 any FAKE_LIST=prefix --
run candidate-fails      fail 1 any FAKE_CANDIDATE=fail --
run candidate-fails-kept fail 0 any FAKE_CANDIDATE=fail -- --keep-installed
run upgrade-passes       0    1 any --
run keep-installed       0    0 any -- --keep-installed
run root-upgrade-passes  0    1 any -- --root
