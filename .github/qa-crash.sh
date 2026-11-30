#!/bin/bash
mkdir -p crash-out; R=crash-out/report.txt; : > $R
log(){ echo "$*" | tee -a $R; }
OLD=$(ls apks/old/*x86_64.apk | head -1); NEW=$(ls apks/new/*x86_64.apk | head -1); echo "old=$OLD new=$NEW"
PK=app.routify
grant(){ for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION POST_NOTIFICATIONS; do adb shell pm grant $PK android.permission.$p >/dev/null 2>&1; done; }
launch(){ adb logcat -c; adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $PK/be.mygod.vpnhotspot.MainActivity >/dev/null; sleep 20; adb logcat -d > crash-out/logcat-$1.txt; adb exec-out screencap -p > crash-out/$1.png; if adb shell pidof $PK | grep -q .; then log "$1: process alive"; else log "$1: PROCESS DEAD"; fi; if grep -q "FATAL EXCEPTION" crash-out/logcat-$1.txt; then log "$1: FATAL"; grep -A25 "FATAL EXCEPTION" crash-out/logcat-$1.txt | head -45 | tee -a $R; else log "$1: no fatal"; fi; }
log "=== A: fresh install 0.3.53"
adb uninstall $PK >/dev/null 2>&1; adb install -r "$NEW" >/dev/null && log installed-new; grant; launch fresh
log "=== B: upgrade 0.3.52 -> 0.3.53"
adb uninstall $PK >/dev/null 2>&1; adb install -r "$OLD" >/dev/null && log installed-old; grant; launch old
for t in Clients VPN Settings; do :; done
adb install -r "$NEW" >/dev/null && log upgraded; grant; launch upgraded
