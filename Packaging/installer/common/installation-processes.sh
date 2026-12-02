health=$(content call --uri content://ru.big.town.anative.ota --method health) || health=
if [ "${request_native_start:-0}" = 1 ]; then
    case "$health" in
        *serviceReady=true*) exit 0 ;;
    esac
    am broadcast -a com.qinggan.intent.QINGGAN_BOOT_COMPLETE --include-stopped-packages \
        -n ru.big.town.anative/.SetModesReceiverStatic
    exit $?
fi

if [ "${check_updater:-0}" = 1 ]; then
    updater_health=$(/data/local/bin/voyahtune-updater --health) || updater_health=
    printf 'updaterHealth=%s\n' "$updater_health"
fi
printf '%s\n' "$health"
pidof -s ru.big.town.anative || echo 0
pidof -s ru.big.town.restoremode || echo 0
