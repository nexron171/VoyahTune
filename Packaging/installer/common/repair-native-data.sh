#!/system/bin/sh
set -eu

native_package=ru.big.town.anative
native_de=/data/user_de/0/ru.big.town.anative
if [ -L "$native_de" ] || { [ -e "$native_de" ] && [ ! -d "$native_de" ]; }; then
    echo "Unexpected Native DE path: $native_de" >&2
    exit 1
fi
if [ ! -d "$native_de" ]; then
    am force-stop --user 0 "$native_package"
    pm uninstall -k --user 0 "$native_package" || true
    cmd package install-existing --user 0 "$native_package"
    [ -d "$native_de" ] && [ ! -L "$native_de" ] || exit 1
    echo REPAIRED
elif [ "${verify_native_de_metadata:-0}" = 1 ]; then
    native_uid=$(pm list packages -U --user 0 "$native_package" |
        sed -n "s/^package:$native_package uid://p")
    case "$native_uid" in ''|*[!0-9]*) exit 1 ;; esac
    owner=$(stat -c '%u:%g' "$native_de")
    context=$(ls -Zd "$native_de")
    if [ "$owner" != "$native_uid:$native_uid" ] || ! printf '%s\n' "$context" | grep -q 'u:object_r:privapp_data_file:'; then
        am force-stop --user 0 "$native_package"
        chown "$native_uid:$native_uid" "$native_de"
        restorecon -RF "$native_de"
        echo REPAIRED
    fi
fi
