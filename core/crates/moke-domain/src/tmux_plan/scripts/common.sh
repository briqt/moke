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
moke_result() {
    printf '__MOKE_TMUX_V1__|OP_BEGIN\n__MOKE_TMUX_V1__|RESULT|%s\n' "$1"
    if [ -n "${2-}" ]; then printf '__MOKE_TMUX_V1__|DETAIL|%s\n' "$2"; fi
    printf '__MOKE_TMUX_V1__|OP_END|0\n'
}
