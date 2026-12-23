#!/usr/bin/env bash
# Build, install and enable GboardWeType on the 设备A test device.
# Test-only: edits LSPosed config SQLite and restarts Android framework.
# Requires: adb, sqlite3, root (KernelSU) on the device.
set -euo pipefail

ADB=${ADB:-"adb -P <ADB_SERVER_PORT> -s <TEST_DEVICE_SERIAL>"}
PKG=com.yifeplayte.gboardwetype
MODULE_APK=$(ls -t app/build/outputs/apk/release/GboardWeType-*.apk 2>/dev/null | head -1 || true)

if [[ ${1:-} != "--no-build" ]]; then
  ./gradlew :app:assembleRelease -q
  MODULE_APK=$(ls -t app/build/outputs/apk/release/GboardWeType-*.apk | head -1)
fi
[[ -n "$MODULE_APK" ]] || { echo "missing release APK"; exit 1; }

echo "== install $MODULE_APK"
$ADB install -r -d "$MODULE_APK" >/dev/null
APK_PATH=$($ADB shell pm path $PKG | sed 's/package://' | tr -d '\r')

echo "== enable module in LSPosed: $APK_PATH"
TMP=$(mktemp)
$ADB shell "su -c 'cat /data/adb/lspd/config/modules_config.db'" > "$TMP"
sqlite3 "$TMP" "
insert or replace into modules(module_pkg_name, apk_path) values('$PKG', '$APK_PATH');
insert or replace into modules_state(module_pkg_name, user_id, enabled, scope_request_blocked) values('$PKG', 0, 1, 0);
insert or replace into scope(module_pkg_name, app_pkg_name, user_id) values('$PKG', 'com.google.android.inputmethod.latin', 0);
delete from modules where module_pkg_name='com.yifeplayte.gboardcloudpinyin';
delete from modules_state where module_pkg_name='com.yifeplayte.gboardcloudpinyin';
delete from scope where module_pkg_name='com.yifeplayte.gboardcloudpinyin';
"
$ADB push "$TMP" /data/local/tmp/lspd.db >/dev/null
$ADB shell "su -c 'cp /data/local/tmp/lspd.db /data/adb/lspd/config/modules_config.db; rm -f /data/adb/lspd/config/modules_config.db-wal /data/adb/lspd/config/modules_config.db-shm; chmod 666 /data/adb/lspd/config/modules_config.db'"
rm -f "$TMP"

echo "== restart Android framework (reloads LSPosed module config)"
$ADB shell "su -c 'stop; sleep 2; start'" || true
sleep 5
$ADB wait-for-device
for _ in $(seq 1 60); do
  [[ $($ADB shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]] && break
  sleep 2
done

echo "== select Gboard and start engine service"
$ADB shell "ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
$ADB shell "am start -n $PKG/.activity.MainActivity" >/dev/null
echo "done"
