case "$moke_platform" in
    Darwin) moke_cap=$(moke_darwin_capability)
        case "$moke_cap" in SUPPORTED) moke_cap='SUPPORTED|Darwin';; UNSUPPORTED|FAILURE) :;; *) moke_cap=FAILURE;; esac
        printf '__MOKE_TMUX_V1__|CAPABILITY|%s\n' "$moke_cap"; exit 0;;
    Linux) :;;
    *) printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0;;
esac
for moke_tool in id stat readlink grep sed tty mkdir chmod mv rm rmdir cat; do
    command -v "$moke_tool" >/dev/null 2>&1 || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
done
moke_fields=$(stat -c '%d %i %u %a' -- /dev/null 2>/dev/null) || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
set -- $moke_fields
[ "$#" -eq 4 ] && moke_uint "$1" && moke_uint "$2" && moke_uint "$3" && moke_uint "$4" &&
    [ "$(readlink -f -- / 2>/dev/null)" = / ] || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
[ -e /proc/sys/kernel/random/boot_id ] && [ -d /proc/self ] || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
moke_boot && moke_ticks "$$" >/dev/null && moke_default || { printf '__MOKE_TMUX_V1__|CAPABILITY|FAILURE\n'; exit 0; }
moke_base=${TMPDIR:-/tmp}
moke_meta=$(stat -c '%u %a' -- "$moke_base" 2>/dev/null)
[ -d "$moke_base" ] && [ ! -L "$moke_base" ] &&
    [ "$(readlink -f -- "$moke_base")" = "$moke_base" ] || { printf '__MOKE_TMUX_V1__|CAPABILITY|FAILURE\n'; exit 0; }
case "$moke_meta" in '0 1777'|"$moke_uid 700") :;; *) printf '__MOKE_TMUX_V1__|CAPABILITY|FAILURE\n'; exit 0;; esac
printf 'moke\000' | grep -Fzqx -- moke || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
moke_fields=$(stat -c '%d %i %u %a' -- "/proc/$$" 2>/dev/null) || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
set -- $moke_fields
[ "$#" -eq 4 ] && moke_uint "$1" && moke_uint "$2" && moke_uint "$3" && moke_uint "$4" || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
moke_hex=$(stat -c '%t:%T' -- /dev/null 2>/dev/null)
case "$moke_hex" in ''|*[!0-9a-fA-F:]*|:|:*|*:) printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0;; esac
[ -x /bin/bash ] && BASH_ENV=/dev/null /bin/bash --noprofile --norc -c \
    'exec -a moke-capability /bin/bash --noprofile --norc -c '\''[ "$0" = moke-capability ]'\''' || { printf '__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n'; exit 0; }
printf '__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED|Linux\n'
