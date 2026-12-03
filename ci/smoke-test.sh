#!/usr/bin/env bash
# Installs the APK on an emulator, checks it has no internet permission, scans two test
# images through the real app, and saves screenshots + recognized text to results/.
set -u
PKG=org.localocr.scanner
R=results; mkdir -p $R
fail=0
note() { echo "$*" | tee -a $R/summary.txt; }

adb install -r OCRScanner-x86_64.apk || { note "FAIL: install"; exit 1; }
adb shell dumpsys package $PKG > $R/dumpsys.txt
if grep -q "android.permission.INTERNET" $R/dumpsys.txt; then note "FAIL: INTERNET permission present"; fail=1
else note "OK: no INTERNET permission"; fi
adb shell pm grant $PKG android.permission.READ_MEDIA_IMAGES
adb logcat -c

# Launch normally once
adb shell am start -W -n $PKG/.MainActivity >/dev/null
sleep 4
adb exec-out screencap -p > $R/home-light.png

scan() {  # $1 = image name, $2 = night yes|no
  local img=$1
  adb shell cmd uimode night $2
  sleep 2
  adb shell mkdir -p /sdcard/Pictures/Screenshots
  adb push ci/$img.png /sdcard/Pictures/Screenshots/Screenshot_$img.png >/dev/null
  adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE \
      -d file:///sdcard/Pictures/Screenshots/Screenshot_$img.png >/dev/null 2>&1
  local id=""
  for t in 1 2 3 4 5 6 7 8 9 10; do
    id=$(adb shell "content query --uri content://media/external/images/media --projection _id --where \"_display_name='Screenshot_$img.png'\"" \
         | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
    [ -n "$id" ] && break
    sleep 2
  done
  if [ -z "$id" ]; then note "FAIL: $img not found in MediaStore"; fail=1; return; fi
  adb shell am start -W -n $PKG/.MainActivity -a org.localocr.scanner.SCAN_SCREENSHOT \
      -d content://media/external/images/media/$id >/dev/null
  sleep 12
  adb exec-out screencap -p > $R/$img-result.png
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null && adb pull /sdcard/ui.xml $R/$img-ui.xml >/dev/null
  python3 - "$R/$img-ui.xml" "$img" >> $R/summary.txt <<'PY'
import sys, xml.etree.ElementTree as ET
t = ET.parse(sys.argv[1]); txt = meta = ""
for n in t.iter("node"):
    rid = n.get("resource-id", "")
    if rid.endswith(":id/out"): txt = n.get("text", "")
    if rid.endswith(":id/meta"): meta = n.get("text", "")
print(f"--- {sys.argv[2]}: {meta}\n{txt}\n")
PY
}
scan sample no
scan dark-screenshot yes

adb logcat -d > $R/logcat.txt
if grep -E "FATAL EXCEPTION|AndroidRuntime.*$PKG" $R/logcat.txt | grep -q .; then
  note "FAIL: crash in logcat"; grep -A20 "FATAL EXCEPTION" $R/logcat.txt >> $R/summary.txt; fail=1
fi
grep -iE "datatransport|firelog|UnknownHost|SecurityException" $R/logcat.txt | head -20 > $R/network-attempts.txt
grep -q "Invoice #4521" $R/summary.txt || { note "FAIL: sample text not recognized"; fail=1; }
cat $R/summary.txt
exit $fail
