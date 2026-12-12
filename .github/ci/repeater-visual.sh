#!/bin/bash
# Pictures of the Repeater row in its off / starting / retry states, then a check that the row and its
# switch keep exactly the same place when the group starts (no jitter, spinner inside the row).
set -x
mkdir -p rep-visual
adb shell settings put global hide_error_dialogs 1
adb install -r "${APK:?APK is not set}"
for state in off starting retry; do
  adb shell am force-stop app.routify
  adb shell am start -W -n app.routify/be.mygod.vpnhotspot.qa.RepeaterVisualQaActivity --es state "$state"
  sleep 5
  adb exec-out screencap -p > "rep-visual/$state.png"
  adb shell uiautomator dump "/sdcard/u-$state.xml" > /dev/null
  adb pull "/sdcard/u-$state.xml" "rep-visual/u-$state.xml" > /dev/null
  adb logcat -d -b crash > "rep-visual/crash-$state.txt" || true
done
python3 .github/ci/repeater-visual.py
