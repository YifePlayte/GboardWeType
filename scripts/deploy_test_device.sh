#!/usr/bin/env bash
# TEST-ONLY deployment helper for a disposable test device.
# WARNING: edits the LSPosed SQLite config, deletes old module configs, and
# restarts the Android framework. Never run this on a daily/production device.
# Set CONFIRM_TEST_DEVICE=1 to acknowledge the target is disposable.
# Target via required DEVICE_SERIAL=<serial>; optional ADB_SERVER_PORT.
# Requires: adb, sqlite3, root (KernelSU) on the device.
set -euo pipefail

if [[ "${CONFIRM_TEST_DEVICE:-0}" != "1" ]]; then
  echo "Refusing: deploy_test_device.sh is TEST-ONLY and restarts the Android framework." >&2
  echo "Set CONFIRM_TEST_DEVICE=1 and target a disposable test device via DEVICE_SERIAL." >&2
  exit 2
fi

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
DEVICE_SERIAL=${DEVICE_SERIAL:?Set DEVICE_SERIAL to the disposable test device serial}
ADB_BIN=${ADB:-adb}
ADB_ARGS=()
if [[ -n "${ADB_SERVER_PORT:-}" ]]; then
  ADB_ARGS+=(-P "$ADB_SERVER_PORT")
fi
adb_cmd() { "$ADB_BIN" "${ADB_ARGS[@]}" -s "$DEVICE_SERIAL" "$@"; }

PKG=com.yifeplayte.gboardwetype
MODULE_APK=$(ls -t app/build/outputs/apk/release/GboardWeType-*.apk 2>/dev/null | head -1 || true)

if [[ ${1:-} != "--no-build" ]]; then
  ./gradlew :app:assembleRelease -q
  MODULE_APK=$(ls -t app/build/outputs/apk/release/GboardWeType-*.apk | head -1)
fi
[[ -n "$MODULE_APK" ]] || { echo "missing release APK"; exit 1; }

echo "== install $MODULE_APK on $DEVICE_SERIAL"
adb_cmd install -r -d "$MODULE_APK" >/dev/null
APK_PATH=$(adb_cmd shell pm path $PKG | sed 's/package://' | tr -d '\r')

echo "== enable module in LSPosed: $APK_PATH"
TMP=$(mktemp)
adb_cmd shell "su -c 'cat /data/adb/lspd/config/modules_config.db'" > "$TMP"
sqlite3 "$TMP" "
insert or replace into modules(module_pkg_name, apk_path) values('$PKG', '$APK_PATH');
insert or replace into modules_state(module_pkg_name, user_id, enabled, scope_request_blocked) values('$PKG', 0, 1, 0);
insert or replace into scope(module_pkg_name, app_pkg_name, user_id) values('$PKG', 'com.google.android.inputmethod.latin', 0);
-- Remove legacy GboardCloudPinyin module config if present.
delete from modules where module_pkg_name='com.yifeplayte.gboardcloudpinyin';
delete from modules_state where module_pkg_name='com.yifeplayte.gboardcloudpinyin';
delete from scope where module_pkg_name='com.yifeplayte.gboardcloudpinyin';
"
adb_cmd push "$TMP" /data/local/tmp/lspd.db >/dev/null
adb_cmd shell "su -c 'cp /data/local/tmp/lspd.db /data/adb/lspd/config/modules_config.db; rm -f /data/adb/lspd/config/modules_config.db-wal /data/adb/lspd/config/modules_config.db-shm; chmod 666 /data/adb/lspd/config/modules_config.db'"
rm -f "$TMP"

echo "== restart Android framework (reloads LSPosed module config)"
adb_cmd shell "su -c 'stop; sleep 2; start'" || true
sleep 5
adb_cmd wait-for-device
for _ in $(seq 1 60); do
  [[ $(adb_cmd shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]] && break
  sleep 2
done

echo "== select Gboard and start engine service"
adb_cmd shell "ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
adb_cmd shell "am start -n $PKG/.activity.MainActivity" >/dev/null
echo "done"
