#!/bin/bash
mkdir -p rp-out; R=rp-out/report.txt; : > $R
log(){ echo "$*" | tee -a $R; }
PK=app.routify
NEW=$(ls apks/new/*x86_64.apk | head -1)
SZ=$(adb shell wm size | grep -o "[0-9]*x[0-9]*" | tail -1); W=${SZ%x*}; H=${SZ#*x}; log "screen $SZ api $(adb shell getprop ro.build.version.sdk)"
shot(){ adb exec-out screencap -p > rp-out/$1.png; }
grant(){ for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION POST_NOTIFICATIONS NEARBY_WIFI_DEVICES; do adb shell pm grant $PK android.permission.$p >/dev/null 2>&1; done; }
adb uninstall $PK >/dev/null 2>&1; adb install -r "$NEW" >/dev/null && log installed; grant
adb logcat -c
adb shell am start -W -n $PK/be.mygod.vpnhotspot.MainActivity >/dev/null; sleep 15; shot tethering
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml rp-out/tethering.xml >/dev/null 2>&1
grep -qi "Repeater" rp-out/tethering.xml && log "PASS Tethering page with Repeater row shown" || log "NOTE no Repeater row (no Wi-Fi Direct on emulator)"
# try the Repeater switch if present: find the Repeater row and tap its right side
python3 - <<'PY' > rp-out/rep.xy
import re
x=open('rp-out/tethering.xml',encoding='utf-8',errors='ignore').read()
for tag in re.findall(r'<node[^>]*>',x):
    if 'Repeater' in tag:
        b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',tag)
        if b: print(int(b.group(3))-60,(int(b.group(2))+int(b.group(4)))//2); break
PY
if [ -s rp-out/rep.xy ]; then adb shell input tap $(cat rp-out/rep.xy); sleep 8; shot after-toggle; log "tapped Repeater switch"; sleep 30; shot after-30s; fi
adb logcat -d > rp-out/logcat.txt
grep -q "FATAL EXCEPTION" rp-out/logcat.txt && log "FATAL" || log "no fatal"
grep -i "repeater" rp-out/logcat.txt | head -20 >> $R
