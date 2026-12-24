moke_attach_failure() {
    printf '\n[moke-terminal] tmux attach failed; the following terminal is an ordinary shell.\n' || exit 1
    moke_restore_locale
    moke_login_shell=${SHELL:-/bin/sh}
    moke_login_name=${moke_login_shell##*/}
    # Reuse the default-login argv[0]/BASH_ENV contract, without making bash
    # capability a prerequisite for the user to retain an ordinary terminal.
    if [ -x /bin/bash ] && BASH_ENV=/dev/null /bin/bash --noprofile --norc -c \
        'exec -a moke-fallback-check /bin/bash --noprofile --norc -c '\''[ "$0" = moke-fallback-check ]'\''' >/dev/null 2>&1; then
        BASH_ENV=/dev/null /bin/bash --noprofile --norc -c '
            if [ "$3" = x ]; then export BASH_ENV="$4"; else unset BASH_ENV; fi
            exec -a "$1" "$2"
        ' moke-fallback "-$moke_login_name" "$moke_login_shell" "${BASH_ENV+x}" "${BASH_ENV-}"
        exit "$?"
    fi
    exec ${SHELL:-/bin/sh} -l
}
