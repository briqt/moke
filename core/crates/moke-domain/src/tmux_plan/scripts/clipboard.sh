if [ -n "${TERM-}" ] && moke_overrides=$(tmux $moke_no_start -u -S "$moke_socket" show-options -s -v terminal-overrides 2>/dev/null); then
    case "$moke_overrides" in
        *Ms=*) :;;
        *) tmux $moke_no_start -u -S "$moke_socket" set-option -s -a terminal-overrides ",$TERM"':Ms=\E]52;c;%p1%.0s%p2%s\007' >/dev/null 2>&1 || :;;
    esac
fi
