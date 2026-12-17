#!/usr/bin/env bash
# Installs the debug APK, launches it, and keeps a screenshot and the log as evidence.
# Usage: ci/launch-check.sh <package keyword>
set -uo pipefail
KEYWORD="${1:?package keyword}"
mkdir -p shots
apk="$(find . -path '*/build/outputs/apk/debug/*.apk' | sort | head -1)"
[ -n "$apk" ] || { echo "No debug APK was built"; exit 1; }
echo "APK: $apk"
adb install -r --no-incremental "$apk" || exit 1
pkg="$(adb shell pm list packages | sed 's/^package://' | tr -d '\r' | grep -i -m1 "$KEYWORD")"
[ -n "$pkg" ] || { echo "No installed package matches '$KEYWORD'"; exit 1; }
echo "Package: $pkg"
adb shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1
sleep 15
if ! adb shell pidof "$pkg" > shots/pid.txt; then
  echo "The app is not running after launch"
  adb logcat -d > shots/logcat.txt
  adb exec-out screencap -p > shots/launch.png
  exit 1
fi
adb exec-out screencap -p > shots/launch.png
adb logcat -d > shots/logcat.txt
if grep -q 'FATAL EXCEPTION' shots/logcat.txt; then
  echo "The app crashed during launch"
  exit 1
fi
echo "Launch check passed for $pkg"
