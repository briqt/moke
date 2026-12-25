moke_saved_lc_set=${LC_ALL+x}; moke_saved_lc=${LC_ALL-}
export LC_ALL=C
moke_restore_locale() {
    if [ "$moke_saved_lc_set" = x ]; then export LC_ALL="$moke_saved_lc"; else unset LC_ALL; fi
}
moke_user_locale() ( moke_restore_locale; "$@"; )
moke_version=
# 2.6 is the first whose formats can hold our conditions. -N, with which no
# command starts a server, came with 3.2. Older ones get only commands that
# start none anyway: list-keys, attach-session and new-session would.
moke_known_tmux() {
    [ -z "$moke_version" ] || return 0
    moke_no_start=-N
    moke_version=$(tmux -N -V 2>/dev/null) || {
        moke_no_start=
        # Before 2.6 not even this works without a UTF-8 locale.
        moke_version=$(LC_ALL=C.UTF-8 tmux -V 2>/dev/null) || return 1
    }
    case "$moke_version" in 'tmux 0.'*|'tmux 1.'*|'tmux 2.'[0-5]*) return 4;; esac
}
moke_uint() { case "$1" in ''|*[!0-9]*) return 1;; esac; }
moke_boot() {
    IFS= read -r moke_boot_id < /proc/sys/kernel/random/boot_id || return 1
    case "$moke_boot_id" in ????????-????-????-????-????????????) :;; *) return 1;; esac
    case "$moke_boot_id" in *[!a-f0-9-]*) return 1;; esac
}
moke_ticks() {
    IFS= read -r moke_stat < "/proc/$1/stat" || return 1
    moke_tail=${moke_stat##*) }
    set -- $moke_tail
    [ "$#" -ge 20 ] || return 1
    moke_uint "${20}" && [ "${20}" -gt 0 ] || return 1
    printf '%s\n' "${20}"
}
# Absence is proof only on a readable, unhidden Linux procfs. A hidden PID or
# an unsupported stat/proc layout is UNKNOWN, not evidence of remote exit.
moke_proc_visible() (
    [ "$(stat -f -c %T -- /proc 2>/dev/null)" = proc ] || return 1
    moke_proc_mount=0
    set -f
    while IFS=' ' read -r moke_source moke_mount moke_fs moke_options moke_rest; do
        [ "$moke_mount" = /proc ] || continue
        [ "$moke_fs" = proc ] || return 1
        moke_proc_mount=1
        IFS=,
        for moke_option in $moke_options; do
            case "$moke_option" in hidepid=0) :;; hidepid=*) return 1;; esac
        done
    done < /proc/mounts
    [ "$moke_proc_mount" -eq 1 ]
)
moke_private_dir() {
    [ -d "$1" ] && [ ! -L "$1" ] || return 1
    [ "$(stat -c %u -- "$1" 2>/dev/null)" = "$(id -u)" ] || return 1
    moke_mode=$(stat -c %a -- "$1" 2>/dev/null) || return 1
    case "$moke_mode" in ''|*[!0-7]*) return 1;; esac
    [ "$((0$moke_mode & 7))" -eq 0 ]
}
moke_safe_base() {
    [ -d "$1" ] && [ ! -L "$1" ] || return 1
    moke_base_uid=$(stat -c %u -- "$1" 2>/dev/null) || return 1
    [ "$moke_base_uid" = 0 ] || [ "$moke_base_uid" = "$(id -u)" ] || return 1
    moke_base_mode=$(stat -c %a -- "$1" 2>/dev/null) || return 1
    case "$moke_base_mode" in ''|*[!0-7]*) return 1;; esac
    [ "$((0$moke_base_mode & 0022))" -eq 0 ] || [ "$((0$moke_base_mode & 01000))" -ne 0 ]
}
moke_default_at() {
    moke_uid=$(id -u) || return 1
    moke_uint "$moke_uid" || return 1
    moke_base=$1
    [ "$(readlink -f -- "$moke_base" 2>/dev/null)" = "$moke_base" ] && moke_safe_base "$moke_base" || return 1
    moke_dir="$moke_base/tmux-$moke_uid"
    moke_socket="$moke_dir/default"
    if [ -e "$moke_dir" ] || [ -L "$moke_dir" ]; then moke_private_dir "$moke_dir" || return 1; fi
}
moke_default() {
    # Upstream make_label: first realpath-able TMUX_TMPDIR, then /tmp;
    # TMPDIR is not tmux's socket base. Do not invoke make_label: it mkdirs.
    moke_base=
    if [ -n "${TMUX_TMPDIR-}" ]; then moke_base=$(readlink -f -- "$TMUX_TMPDIR" 2>/dev/null); fi
    if [ -z "$moke_base" ] || [ ! -e "$moke_base" ]; then moke_base=$(readlink -f -- /tmp 2>/dev/null); fi
    moke_default_at "$moke_base"
}
moke_select_socket() {
    moke_uid=$(id -u) || return 1
    moke_uint "$moke_uid" || return 1
    moke_known_parent=${moke_socket%/*}
    moke_base=${moke_known_parent%/*}
    # A pin may come from default discovery or an explicit custom socket. Only the
    # canonical default layout can authorize an absent parent, without creating it.
    case "$moke_socket" in
        "$moke_base/tmux-$moke_uid/default") moke_default_at "$moke_base";;
        *) moke_dir=
            [ "$(readlink -f -- "$moke_known_parent" 2>/dev/null)" = "$moke_known_parent" ] &&
                moke_safe_base "$moke_known_parent";;
    esac
}
moke_create_parent() {
    moke_parent=${moke_socket%/*}
    if [ -e "$moke_parent" ] || [ -L "$moke_parent" ]; then
        moke_private_dir "$moke_parent" || return 1
    else
        [ "$moke_parent" = "$moke_dir" ] || return 1
        # Atomic single-directory creation; never claim an unverified existing path.
        (umask 077; mkdir -m 700 -- "$moke_parent") 2>/dev/null || return 1
        moke_private_dir "$moke_parent" || return 1
    fi
    [ "$(readlink -f -- "$moke_parent")" = "$moke_parent" ]
}
moke_socket_identity() {
    [ -S "$moke_socket" ] && [ ! -L "$moke_socket" ] || return 1
    [ "$(readlink -f -- "$moke_socket" 2>/dev/null)" = "$moke_socket" ] || return 1
    [ "$(stat -c %u -- "$moke_socket" 2>/dev/null)" = "$(id -u)" ] || return 1
    moke_dev=$(stat -c %d -- "$moke_socket" 2>/dev/null) || return 1
    moke_ino=$(stat -c %i -- "$moke_socket" 2>/dev/null) || return 1
    moke_uint "$moke_dev" && moke_uint "$moke_ino" && [ "$moke_ino" -gt 0 ]
}
moke_server() {
    moke_known_tmux || return "$?"
    [ ! -L "$moke_socket" ] || return 3
    moke_socket_before=
    if [ -e "$moke_socket" ]; then
        moke_socket_identity || return 3
        moke_socket_before="$moke_dev:$moke_ino"
    fi
    moke_raw=$(tmux $moke_no_start -u -S "$moke_socket" display-message -p '#{pid}|#{start_time}|#{socket_path}' 2>&1)
    moke_rc=$?
    if [ "$moke_rc" -ne 0 ]; then
        [ ! -L "$moke_socket" ] || return 3
        if [ -n "$moke_socket_before" ]; then
            moke_socket_identity && [ "$moke_socket_before" = "$moke_dev:$moke_ino" ] || return 3
        else
            [ ! -e "$moke_socket" ] || return 3
        fi
        case "$moke_raw" in
            "error connecting to $moke_socket (No such file or directory)"|"error connecting to $moke_socket (Connection refused)"|"no server running on $moke_socket") return 2;;
            *) return 1;;
        esac
    fi
    IFS='|' read -r moke_pid moke_started moke_reported <<MOKE_SERVER_ROW
$moke_raw
MOKE_SERVER_ROW
    moke_uint "$moke_pid" && [ "$moke_pid" -gt 1 ] &&
        moke_uint "$moke_started" && [ "$moke_started" -gt 0 ] || return 3
    [ "$moke_reported" = "$moke_socket" ] || return 3
    moke_boot && moke_socket_identity || return 3
    [ "$moke_socket_before" = "$moke_dev:$moke_ino" ] || return 3
    [ "$(stat -c %u -- "/proc/$moke_pid" 2>/dev/null)" = "$(id -u)" ] || return 3
    moke_start_ticks=$(moke_ticks "$moke_pid") || return 3
    moke_server_row="$moke_pid|$moke_started|$moke_start_ticks|$moke_dev|$moke_ino|$moke_boot_id|$moke_socket"
}
moke_result() {
    printf '__MOKE_TMUX_V1__|OP_BEGIN\n__MOKE_TMUX_V1__|RESULT|%s\n' "$1"
    if [ -n "${2-}" ]; then printf '__MOKE_TMUX_V1__|DETAIL|%s\n' "$2"; fi
    printf '__MOKE_TMUX_V1__|OP_END|0\n'
}
moke_verify() {
    # Frozen /proc birth + peer boot + socket inode are checked in this very invocation.
    moke_boot && moke_socket_identity || return 3
    [ "$moke_boot_id" = "$moke_expected_boot" ] &&
        [ "$moke_dev" = "$moke_expected_dev" ] && [ "$moke_ino" = "$moke_expected_ino" ] || return 2
    [ -d "/proc/$moke_expected_pid" ] || return 2
    moke_actual_ticks=$(moke_ticks "$moke_expected_pid") || return 3
    [ "$moke_actual_ticks" = "$moke_expected_ticks" ] || return 2
    moke_server
    case "$?" in 0) :;; 2) return 2;; *) return 3;; esac
    [ "$moke_server_row" = "$moke_expected_row" ] || return 2
}
