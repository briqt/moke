nonce=$1; mode=$2; payload=${3-}
case "$nonce" in ''|*[!a-f0-9]*) exit 64;; esac
[ "${#nonce}" -eq 32 ] || exit 64
owned=0; record_identity=; record_value=
cleanup() {
    result=$?; trap - 0 HUP TERM
    if [ "$owned" -eq 1 ] && moke_owner_base && moke_owner_identity && [ "$moke_record_dir_id" = "$record_identity" ]; then
        for leaf in record record.new; do
            if [ -f "$moke_record_dir/$leaf" ] && [ ! -L "$moke_record_dir/$leaf" ] &&
                moke_owner_mode "$moke_record_dir/$leaf" 600 &&
                [ "$(/usr/bin/head -c 258 "$moke_record_dir/$leaf" 2>/dev/null && printf '!')" = "$record_value
!" ]; then rm -f "$moke_record_dir/$leaf"; fi
        done
        rmdir "$moke_record_dir" 2>/dev/null || :
    fi
    exit "$result"
}
trap cleanup 0; trap 'exit 129' HUP; trap 'exit 143' TERM
# Keep this shell PID and nonce alive; the original terminal always starts on failure.
if moke_owner_base; then
    record_value=$(moke_native owner "$$" "$nonce") || record_value=
    case "$record_value" in OWNER\|*)
        umask 077
        if mkdir -m 700 "$moke_record_dir" 2>/dev/null; then
            owned=1
            if moke_owner_identity; then
                record_identity=$moke_record_dir_id
                printf '%s\n' "$record_value" > "$moke_record_dir/record.new" &&
                    chmod 600 "$moke_record_dir/record.new" && mv "$moke_record_dir/record.new" "$moke_record_dir/record"
            fi
        fi;;
    esac
fi
moke_restore_locale
case "$mode" in
    shell)
        shell_path=${SHELL:-/bin/sh}; shell_name=${shell_path##*/}
        BASH_ENV=/dev/null /bin/bash --noprofile --norc -c '
            if [ "$3" = x ]; then export BASH_ENV="$4"; else unset BASH_ENV; fi
            exec -a "$1" "$2"
        ' moke-login "-$shell_name" "$shell_path" "${BASH_ENV+x}" "${BASH_ENV-}";;
    command) sh -c "$payload";;
    *) exit 64;;
esac
exit "$?"
