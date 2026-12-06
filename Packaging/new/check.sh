#!/bin/sh
set -eu

SOURCE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
JAVA_HOME=$(PYTHONPATH="$SOURCE/scripts" python3 -c 'from android_toolchain import java_home; print(java_home())')
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

mkdir -p "$SOURCE/cache/go-build" "$SOURCE/cache/go-mod"
python3 "$SOURCE/scripts/check_java_agents.py"
python3 "$SOURCE/tests/test_native_patch_bytes.py"
python3 "$SOURCE/tests/test_native_bundle.py"
python3 "$SOURCE/tests/test_navigation_fonts.py"
python3 "$SOURCE/../tests/test_acc_preferences.py"
python3 "$SOURCE/../tests/test_native_maintenance.py"
python3 "$SOURCE/../tests/test_stop_loader.py"
sh "$SOURCE/../tests/test_apollo_safe_device.sh"
sh -n "$SOURCE/build.sh" "$SOURCE/system/voyahtune.load.sh" "$SOURCE/system/stop-loader.sh"
