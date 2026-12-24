#!/usr/bin/env bash
# TEST-ONLY device regression guardrail for GboardWeType.
# Exercises: install -> module UI smoke -> official APK import -> Gboard engine start
# -> clear import cleanup -> restore original IME. Targets a disposable device only.
# Usage: CONFIRM_TEST_DEVICE=1 ./scripts/regression_test_device.sh [--no-build]
set -euo pipefail

if [[ "${CONFIRM_TEST_DEVICE:-0}" != "1" ]]; then
  echo "Refusing: this script modifies a test device's module/import state." >&2
  echo "Set CONFIRM_TEST_DEVICE=1 and DEVICE_SERIAL=<disposable-device>." >&2
  exit 2
fi

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
DEVICE_SERIAL=${DEVICE_SERIAL:-<TEST_DEVICE_SERIAL>}
ADB_BIN=${ADB:-adb}
ADB_ARGS=()
if [[ -n "${ADB_SERVER_PORT:-}" ]]; then ADB_ARGS+=(-P "$ADB_SERVER_PORT"); fi
adb_cmd() { "$ADB_BIN" "${ADB_ARGS[@]}" -s "$DEVICE_SERIAL" "$@"; }
PKG=com.yifeplayte.gboardwetype
GBOARD=com.google.android.inputmethod.latin
GUEST=/data/user/0/$GBOARD/app_wetype_engine_guest
UI_XML=$(mktemp "${TMPDIR:-/tmp}/gwt-regression-ui.XXXXXX.xml")
trap 'rm -f "$UI_XML"' EXIT

if [[ ${1:-} != "--no-build" ]]; then
  ./gradlew :app:assembleRelease -q
fi
MODULE_APK=$(ls -t app/build/outputs/apk/release/GboardWeType-*.apk 2>/dev/null | head -1 || true)
[[ -n "$MODULE_APK" ]] || { echo "missing release APK"; exit 1; }

adb_cmd wait-for-device
ORIG_IME=$(adb_cmd shell settings get secure default_input_method | tr -d '\r')
WETYPE_APK_DEV=$(adb_cmd shell pm path com.tencent.wetype 2>/dev/null | head -1 | sed 's/package://' | tr -d '\r' || true)
[[ -n "$WETYPE_APK_DEV" ]] || { echo "WeType APK not installed on test device"; exit 1; }

cleanup() {
  set +e
  echo "== cleanup"
  adb_cmd shell "ime set '$ORIG_IME'" >/dev/null 2>&1
  adb_cmd shell "am force-stop $PKG; am force-stop com.android.documentsui; am force-stop com.google.android.documentsui" >/dev/null 2>&1
  adb_cmd shell "su -c 'killall $GBOARD 2>/dev/null; rm -f /sdcard/Download/wetype.apk /sdcard/ui.xml'" >/dev/null 2>&1
}
trap 'cleanup; rm -f "$UI_XML"' EXIT

ui_dump() {
  local attempt
  for attempt in 1 2 3; do
    adb_cmd shell 'uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; true'
    if adb_cmd pull /sdcard/ui.xml "$UI_XML" >/dev/null 2>&1; then
      [[ -s "$UI_XML" ]] && return 0
    fi
    sleep 1
  done
  return 1
}

ui_has() {
  python3 - "$UI_XML" "$1" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
needle = sys.argv[2]
for node in root.iter('node'):
    for attr in ('text', 'content-desc'):
        if needle in (node.attrib.get(attr) or ''):
            sys.exit(0)
sys.exit(1)
PY
}

wait_text() {
  local needle=$1 timeout_s=${2:-15} i
  for ((i = 0; i < timeout_s; i++)); do
    if ui_dump && ui_has "$needle"; then return 0; fi
    sleep 1
  done
  return 1
}

ui_tap_text() {
  local needle=$1 attempt coords x y
  for attempt in 1 2 3 4 5; do
    ui_dump || { sleep 1; continue; }
    coords=$(python3 - "$UI_XML" "$needle" <<'PY'
import re, sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
needle = sys.argv[2]
exact = []
partial = []
for node in root.iter('node'):
    values = (node.attrib.get('text') or '', node.attrib.get('content-desc') or '')
    m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.attrib.get('bounds', ''))
    if not m:
        continue
    x1, y1, x2, y2 = map(int, m.groups())
    center = ((x1 + x2) // 2, (y1 + y2) // 2)
    if any(value == needle for value in values):
        exact.append(center)
    elif any(needle in value for value in values):
        partial.append(center)
candidates = exact or partial
if not candidates:
    sys.exit(1)
print(candidates[0][0], candidates[0][1])
PY
    ) || coords=""
    if [[ -n "$coords" ]]; then
      read -r x y <<<"$coords"
      adb_cmd shell input tap "$x" "$y" >/dev/null
      return 0
    fi
    # Reveal lower content (engine row / clear button) then retry.
    adb_cmd shell input swipe 540 1800 540 800 250 >/dev/null 2>&1 || true
    sleep 1
  done
  return 1
}

echo "== install module APK ($MODULE_APK) on $DEVICE_SERIAL"
adb_cmd install -r "$MODULE_APK" >/dev/null
adb_cmd shell "su -c 'cp \"$WETYPE_APK_DEV\" /sdcard/Download/wetype.apk && chmod 644 /sdcard/Download/wetype.apk'"

echo "== UI smoke: open module settings"
adb_cmd shell "am force-stop $PKG; am force-stop com.android.documentsui; am force-stop com.google.android.documentsui; am start -n $PKG/.activity.MainActivity" >/dev/null
sleep 3
ui_dump
ui_has "GboardWeType" || { echo "FAIL: module home not visible"; exit 1; }
ui_tap_text "微信输入法引擎" || { echo "FAIL: cannot open engine page"; exit 1; }
sleep 2
ui_dump
ui_has "微信输入法引擎" || { echo "FAIL: engine page not visible"; exit 1; }

if ui_has "已导入"; then
  echo "== clear pre-existing engine import"
  ui_tap_text "清除已导入的 APK" || { echo "FAIL: clear button missing"; exit 1; }
  wait_text "选择官方微信输入法 APK" 15 || wait_text "导入官方微信输入法 APK 后运行" 5 || { echo "FAIL: clear did not return to unimported state"; exit 1; }
fi

echo "== import official WeType APK through module UI"
ui_tap_text "选择官方微信输入法 APK" || ui_tap_text "导入官方微信输入法 APK 后运行" || { echo "FAIL: import entry missing"; exit 1; }
wait_text "wetype.apk" 15 || { echo "FAIL: file picker did not show wetype.apk"; exit 1; }
ui_tap_text "wetype.apk" || { echo "FAIL: cannot select wetype.apk"; exit 1; }
sleep 30
wait_text "已导入 4.0.2" 20 || ui_has "导入成功" || { echo "FAIL: import not confirmed"; exit 1; }
echo "PASS import"

echo "== restart Gboard and verify in-process engine startup"
adb_cmd logcat -c
adb_cmd shell "ime set $GBOARD/com.android.inputmethod.latin.LatinIME"
adb_cmd shell "su -c 'killall $GBOARD 2>/dev/null'" || true
adb_cmd shell "am start -n $PKG/.activity.MainActivity" >/dev/null || true
sleep 12
adb_cmd logcat -d -s GboardWeType:* > "$UI_XML"
grep -Fq "WeType engine ready" "$UI_XML" || { echo "FAIL: engine ready log missing"; cat "$UI_XML"; exit 1; }
grep -Fq "WeType kernel ready" "$UI_XML" || { echo "FAIL: kernel ready log missing"; cat "$UI_XML"; exit 1; }
STATUS=$(adb_cmd shell "su -c 'cat $GUEST/runtime-status.json'" 2>/dev/null | tr -d '\r' || true)
echo "$STATUS" | grep -Fq '"engineReady":true' || { echo "FAIL: runtime-status engineReady missing: $STATUS"; exit 1; }
echo "PASS engine startup"

echo "== input-level smoke: T9 nihao -> first candidate -> committed text"
adb_cmd shell "am force-stop $PKG; am start -n $PKG/.activity.MainActivity" >/dev/null
sleep 3
ui_tap_text "点这里输入拼音" || { echo "FAIL: test input field not reachable"; exit 1; }
sleep 2
adb_cmd shell dumpsys input_method | grep -Fq "mInputShown=true" || { echo "FAIL: soft keyboard not shown"; exit 1; }
adb_cmd shell wm size | grep -Fq "1200x2608" || { echo "FAIL: unexpected test device resolution (expected 1200x2608)"; exit 1; }
adb_cmd logcat -c
for point in "910 2128" "340 2128" "340 2128" "340 1908" "910 2128"; do
  adb_cmd shell input tap $point >/dev/null
  sleep 0.25
done
sleep 2
# First candidate in the Gboard 9-key strip at 1200x2608 (grid from screenshot).
adb_cmd shell input tap 85 1758 >/dev/null
sleep 2
adb_cmd logcat -d -s GboardWeType:* > "$UI_XML" || true
COMMITTED=$(python3 - "$UI_XML" <<'PY'
import re, sys
text = open(sys.argv[1], encoding='utf-8', errors='replace').read()
for pattern in (
    r'WeType shell committed (.+?) \(index=',
    r'WeType committed (.+?) \(marker=',
):
    matches = re.findall(pattern, text)
    if matches:
        print(matches[-1].strip())
        break
PY
)
[[ -n "$COMMITTED" ]] || { echo "FAIL: WeType did not commit a candidate"; cat "$UI_XML"; exit 1; }
echo "committed=$COMMITTED"
ui_dump
ui_has "$COMMITTED" || { echo "FAIL: committed text not visible in input field"; exit 1; }
echo "PASS input smoke"

echo "== clear import and verify cleanup"
adb_cmd shell "am force-stop $PKG; am force-stop com.android.documentsui; am start -n $PKG/.activity.MainActivity" >/dev/null
sleep 3
# After Gboard start the module activity may already be on engine page; navigate safely.
ui_dump || true
if ! ui_has "清除已导入的 APK"; then
  ui_tap_text "微信输入法引擎" || true
  sleep 2
fi
ui_tap_text "清除已导入的 APK" || { echo "FAIL: clear button missing"; exit 1; }
wait_text "未导入官方 APK" 15 || wait_text "选择官方微信输入法 APK" 5 || { echo "FAIL: clear state not shown"; exit 1; }
adb_cmd shell "su -c 'ls -d $GUEST 2>/dev/null; ls /data/user/0/$GBOARD/shared_prefs/gboard_wetype_clipboard.xml /data/user/0/$GBOARD/shared_prefs/gboard_wetype_dex_cache.xml 2>/dev/null'" > "$UI_XML" || true
if [[ -s "$UI_XML" ]]; then
  echo "FAIL: guest/prefs residue after clear:"
  cat "$UI_XML"
  exit 1
fi
echo "PASS clear cleanup"

cleanup
trap - EXIT
rm -f "$UI_XML"
echo "ALL REGRESSION CHECKS PASSED ($DEVICE_SERIAL)"
