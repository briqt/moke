nonce=$1
unknown() { printf 'UNKNOWN\n'; exit 0; }
case "$nonce" in ''|*[!a-f0-9]*) unknown;; esac
[ "${#nonce}" -eq 32 ] || unknown
moke_owner_base || unknown
if [ ! -e "$moke_record_dir" ] && [ ! -L "$moke_record_dir" ]; then printf 'PENDING\n'; exit 0; fi
moke_owner_identity || unknown
first_dir_id=$moke_record_dir_id
[ -f "$moke_record_dir/record" ] && [ ! -L "$moke_record_dir/record" ] || unknown
moke_owner_mode "$moke_record_dir/record" 600 || unknown
first_record_id=$(moke_stat '%d:%i:%u:%Op:%z' "$moke_record_dir/record") || unknown
record_size=${first_record_id##*:}
moke_uint "$record_size" && [ "$record_size" -gt 0 ] && [ "$record_size" -le 257 ] || unknown
# Preserve the terminal LF and bound reads even if the file changes after stat.
record_bytes=$(/usr/bin/head -c 258 "$moke_record_dir/record" 2>/dev/null && printf '!') || unknown
case "$record_bytes" in
    *'
!') expected=${record_bytes%'
!'};;
    *) unknown;;
esac
[ "${#expected}" -le 256 ] || unknown
IFS='|' read -r tag pid uid birth tty device boot extra <<MOKE_DARWIN_OWNER
$expected
MOKE_DARWIN_OWNER
[ "$tag" = OWNER ] && [ -z "$extra" ] && [ "$uid" = "$moke_owner_uid" ] || unknown
moke_uint "$pid" && [ "$pid" -gt 1 ] || unknown
actual=$(moke_native owner "$pid" "$nonce") || unknown
[ "$actual" = "$expected" ] || unknown
moke_owner_identity && [ "$moke_record_dir_id" = "$first_dir_id" ] || unknown
[ ! -L "$moke_record_dir/record" ] &&
    [ "$(moke_stat '%d:%i:%u:%Op:%z' "$moke_record_dir/record")" = "$first_record_id" ] || unknown
printf 'WITNESS|%s|%s|%s|%s\n' "$pid" "$uid" "$birth" "$tty"
