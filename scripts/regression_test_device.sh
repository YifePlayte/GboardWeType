#!/usr/bin/env bash
# TEST-ONLY device regression guardrail for WeBoard.
# Exercises: install -> module UI smoke -> official APK import -> Gboard engine start
# -> clear import cleanup -> restore original IME. Targets a disposable device only.
# Keyboard coordinates/resolution checks below target the reference 1200x2608 test profile.
# Usage: CONFIRM_TEST_DEVICE=1 DEVICE_SERIAL=<serial> ./scripts/regression_test_device.sh [--no-build]
set -euo pipefail

if [[ "${CONFIRM_TEST_DEVICE:-0}" != "1" ]]; then
  echo "Refusing: this script modifies a test device's module/import state." >&2
  echo "Set CONFIRM_TEST_DEVICE=1 and DEVICE_SERIAL=<disposable-device>." >&2
  exit 2
fi

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
DEVICE_SERIAL=${DEVICE_SERIAL:?Set DEVICE_SERIAL to the disposable test device serial}
ADB_BIN=${ADB:-adb}
ADB_ARGS=()
if [[ -n "${ADB_SERVER_PORT:-}" ]]; then ADB_ARGS+=(-P "$ADB_SERVER_PORT"); fi
adb_cmd() { "$ADB_BIN" "${ADB_ARGS[@]}" -s "$DEVICE_SERIAL" "$@"; }
PKG=io.github.yifeplayte.weboard
GBOARD=com.google.android.inputmethod.latin
GUEST=/data/user/0/$GBOARD/app_wetype_engine_guest
UI_XML=$(mktemp "${TMPDIR:-/tmp}/gwt-regression-ui.XXXXXX.xml")
trap 'rm -f "$UI_XML"' EXIT

if [[ ${1:-} != "--no-build" ]]; then
  ./gradlew :app:assembleRelease -q
fi
MODULE_APK=$(ls -t app/build/outputs/apk/release/WeBoard-*.apk 2>/dev/null | head -1 || true)
[[ -n "$MODULE_APK" ]] || { echo "missing release APK"; exit 1; }

adb_cmd wait-for-device
ORIG_IME=$(adb_cmd shell settings get secure default_input_method | tr -d '\r')
ORIG_SUBTYPE=$(adb_cmd shell settings get secure selected_input_method_subtype 2>/dev/null | tr -d '\r' || true)
ORIG_HISTORY=$(adb_cmd shell settings get secure input_methods_subtype_history 2>/dev/null | tr -d '\r' || true)
WETYPE_APK_DEV=$(adb_cmd shell pm path com.tencent.wetype 2>/dev/null | head -1 | sed 's/package://' | tr -d '\r' || true)
[[ -n "$WETYPE_APK_DEV" ]] || { echo "WeType APK not installed on test device"; exit 1; }

cleanup() {
  set +e
  echo "== cleanup"
  adb_cmd shell "ime set '$ORIG_IME'" >/dev/null 2>&1
  adb_cmd shell "am force-stop $PKG; am force-stop com.android.documentsui; am force-stop com.google.android.documentsui" >/dev/null 2>&1
  adb_cmd shell "su -c 'killall $GBOARD 2>/dev/null; rm -f /sdcard/Download/wetype.apk /sdcard/ui.xml'" >/dev/null 2>&1
  if [[ "$ORIG_SUBTYPE" =~ ^-?[0-9]+$ ]]; then
    adb_cmd shell "su -c 'settings put secure selected_input_method_subtype $ORIG_SUBTYPE'" >/dev/null 2>&1
  fi
  if [[ -n "$ORIG_HISTORY" && "$ORIG_HISTORY" != "null" ]]; then
    adb_cmd shell "su -c 'settings put secure input_methods_subtype_history \"$ORIG_HISTORY\"'" >/dev/null 2>&1
  fi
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

wait_log() {
  local needle=$1 timeout_s=${2:-10} i
  for ((i = 0; i < timeout_s * 2; i++)); do
    adb_cmd logcat -d -s WeBoard:* > "$UI_XML" 2>/dev/null || true
    if grep -Fq "$needle" "$UI_XML"; then return 0; fi
    sleep 0.5
  done
  return 1
}

committed_from_log() {
  adb_cmd logcat -d -s WeBoard:* > "$UI_XML" 2>/dev/null || true
  python3 - "$UI_XML" <<'PY'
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
}

read_input_text() {
  ui_dump || return 1
  python3 - "$UI_XML" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
for node in root.iter('node'):
    if node.attrib.get('class') == 'android.widget.EditText':
        print(node.attrib.get('text') or '')
        sys.exit(0)
sys.exit(1)
PY
}

ensure_26key() {
  local subtype attempt
  for attempt in 1 2 3 4; do
    subtype=$(adb_cmd shell settings get secure selected_input_method_subtype 2>/dev/null | tr -d '\r' || true)
    [[ "$subtype" == "617035939" ]] && return 0
    # Bottom-row globe key switches Gboard subtypes at 1200x2608.
    adb_cmd shell input tap 350 2500 >/dev/null
    sleep 1
  done
  subtype=$(adb_cmd shell settings get secure selected_input_method_subtype 2>/dev/null | tr -d '\r' || true)
  [[ "$subtype" == "617035939" ]]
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
ui_has "WeBoard" || { echo "FAIL: module home not visible"; exit 1; }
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
if ! wait_text "wetype.apk" 5; then
  # DocumentsUI may open on Recents without indexing freshly pushed files.
  ui_tap_text "显示根目录" || { echo "FAIL: file picker drawer missing"; exit 1; }
  sleep 1
  ui_tap_text "下载" || { echo "FAIL: Downloads shortcut missing"; exit 1; }
  sleep 1
fi
wait_text "wetype.apk" 15 || { echo "FAIL: file picker did not show wetype.apk"; exit 1; }
ui_tap_text "wetype.apk" || { echo "FAIL: cannot select wetype.apk"; exit 1; }
sleep 30
wait_text "已导入 4.0.5" 20 || ui_has "导入成功" || { echo "FAIL: import not confirmed"; exit 1; }
echo "PASS import"

echo "== restart Gboard and verify in-process engine startup"
adb_cmd logcat -c
adb_cmd shell "ime set $GBOARD/com.android.inputmethod.latin.LatinIME"
adb_cmd shell "su -c 'killall $GBOARD 2>/dev/null'" || true
adb_cmd shell "am start -n $PKG/.activity.MainActivity" >/dev/null || true
sleep 12
adb_cmd logcat -d -s WeBoard:* > "$UI_XML"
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
adb_cmd logcat -d -s WeBoard:* > "$UI_XML" || true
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

echo "== 26-key composition/backspace/space commit/association/delete/punctuation smoke"
ensure_26key || { echo "FAIL: could not switch Gboard to 26-key Chinese subtype"; exit 1; }
sleep 1
adb_cmd logcat -c
for point in "855 2320" "910 1960" "740 2140" "140 2140" "1030 1960"; do
  adb_cmd shell input tap $point >/dev/null
  sleep 0.2
done
wait_log "input=nihao" 10 || { echo "FAIL: 26-key nihao not delivered to WeType"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }

adb_cmd logcat -c
adb_cmd shell input tap 1100 2320 >/dev/null
wait_log "input=niha" 10 || { echo "FAIL: 26-key composition backspace did not reach niha"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
adb_cmd logcat -c
adb_cmd shell input tap 1030 1960 >/dev/null
wait_log "input=nihao" 10 || { echo "FAIL: 26-key retype did not restore nihao"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
sleep 1

adb_cmd logcat -c
adb_cmd shell input tap 650 2490 >/dev/null
wait_log "WeType shell committed" 10 || { echo "FAIL: 26-key space commit missing"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
wait_log "WeType association shown" 10 || { echo "FAIL: association strip not shown after space commit"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
SPACE_COMMITTED=$(committed_from_log)
[[ -n "$SPACE_COMMITTED" ]] || { echo "FAIL: cannot parse 26-key committed text"; exit 1; }
AFTER_SPACE=$(read_input_text) || { echo "FAIL: cannot read input text after space commit"; exit 1; }
[[ "$AFTER_SPACE" == *"$SPACE_COMMITTED"* ]] || { echo "FAIL: 26-key committed text not visible: $AFTER_SPACE"; exit 1; }

adb_cmd logcat -c
adb_cmd shell input tap 1100 2320 >/dev/null
wait_log "WeType associations hidden" 10 || { echo "FAIL: first delete did not hide association strip"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
AFTER_HIDE=$(read_input_text) || { echo "FAIL: cannot read input text after delete hides association"; exit 1; }
[[ "$AFTER_HIDE" == "$AFTER_SPACE" ]] || { echo "FAIL: delete hiding association changed text: $AFTER_SPACE -> $AFTER_HIDE"; exit 1; }
adb_cmd logcat -c
adb_cmd shell input tap 1100 2320 >/dev/null
sleep 1
AFTER_DELETE=$(read_input_text) || { echo "FAIL: cannot read input text after delete"; exit 1; }
[[ "$AFTER_DELETE" != "$AFTER_HIDE" ]] || { echo "FAIL: delete did not remove editor text"; exit 1; }

adb_cmd logcat -c
adb_cmd shell input tap 855 2320 >/dev/null
wait_log "input=n" 10 || { echo "FAIL: 26-key single letter not delivered"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
sleep 1
BEFORE_PUNCT=$(read_input_text) || { echo "FAIL: cannot read input text before punctuation"; exit 1; }
adb_cmd logcat -c
adb_cmd shell input tap 245 2490 >/dev/null
wait_log "WeType shell committed" 10 || { echo "FAIL: punctuation commit missing"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
AFTER_PUNCT=$(read_input_text) || { echo "FAIL: cannot read input text after punctuation"; exit 1; }
[[ "$AFTER_PUNCT" == "$BEFORE_PUNCT"* ]] || { echo "FAIL: punctuation changed prior text: $BEFORE_PUNCT -> $AFTER_PUNCT"; exit 1; }
[[ "$AFTER_PUNCT" == *"，" ]] || { echo "FAIL: punctuation not appended: $AFTER_PUNCT"; exit 1; }
echo "PASS 26-key/backspace/space/association/delete/punctuation smoke"

echo "== rapid async 26-key burst (no per-key blocking)"
ensure_26key || { echo "FAIL: could not switch Gboard to 26-key Chinese subtype"; exit 1; }
sleep 1
adb_cmd logcat -c
BURST=""
for _ in 1 2 3; do
  for point in "855 2320" "910 1960" "740 2140" "140 2140" "1030 1960"; do
    BURST="$BURST input tap $point; sleep 0.02;"
  done
done
adb_cmd shell "$BURST sleep 1.2" >/dev/null 2>&1
adb_cmd logcat -d -s WeBoard:* > "$UI_XML" || true
grep -Fq "input=nihaonihaonihao" "$UI_XML" || {
  echo "FAIL: rapid burst candidates did not converge to nihaonihaonihao"
  tail -60 "$UI_XML"
  exit 1
}
if grep -Eq "took [1-9][0-9]{3}ms|wait_cand took 2500" "$UI_XML"; then
  echo "FAIL: rapid burst hit a blocking engine wait"
  grep -E "took [1-9][0-9]{3}ms|wait_cand took 2500" "$UI_XML"
  exit 1
fi
BEFORE_BURST=$(read_input_text) || { echo "FAIL: cannot read input text before burst commit"; exit 1; }
adb_cmd logcat -c
adb_cmd shell input tap 650 2490 >/dev/null
wait_log "WeType shell committed" 10 || { echo "FAIL: rapid burst space commit missing"; adb_cmd logcat -d -s WeBoard:* | tail -40; exit 1; }
sleep 1
AFTER_BURST=$(read_input_text) || { echo "FAIL: cannot read input text after burst commit"; exit 1; }
[[ "$AFTER_BURST" == "$BEFORE_BURST"* && ${#AFTER_BURST} -gt ${#BEFORE_BURST} ]] || {
  echo "FAIL: rapid burst commit did not append text: $BEFORE_BURST -> $AFTER_BURST"
  exit 1
}
echo "PASS rapid async burst"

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
adb_cmd shell "su -c 'ls -d $GUEST 2>/dev/null; ls /data/user/0/$GBOARD/shared_prefs/weboard_clipboard.xml /data/user/0/$GBOARD/shared_prefs/weboard_dex_cache.xml 2>/dev/null'" > "$UI_XML" || true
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
