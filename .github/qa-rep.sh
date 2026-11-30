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
# Tethering page: normal scrolling, no scrollbar
adb shell input swipe $((W/2)) $((H*3/4)) $((W/2)) $((H/4)) 400; sleep 2; shot tethering-scrolled
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml rp-out/tethering-scrolled.xml >/dev/null 2>&1
grep -qi 'Static IP\|Advanced' rp-out/tethering-scrolled.xml && log 'PASS bottom of Tethering page reachable by scrolling' || log 'NOTE bottom rows not seen after scroll (page may fit)'
adb shell input swipe $((W/2)) $((H/4)) $((W/2)) $((H*3/4)) 400; sleep 2
# tap the real Repeater switch (node with content-desc Repeater and checkable)
python3 - <<'PY' > rp-out/rep.xy
import re
x=open('rp-out/tethering.xml',encoding='utf-8',errors='ignore').read()
for tag in re.findall(r'<node[^>]*>',x):
    if 'content-desc="Repeater"' in tag and 'checkable="true"' in tag:
        b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',tag)
        if b: print((int(b.group(1))+int(b.group(3)))//2,(int(b.group(2))+int(b.group(4)))//2); break
PY
if [ -s rp-out/rep.xy ]; then
  adb shell dumpsys deviceidle whitelist +$PK >/dev/null 2>&1
  adb shell input tap $(cat rp-out/rep.xy); log "tapped Repeater switch at $(cat rp-out/rep.xy)"
  for t in 3 10 30 45 70; do
    sleep $((t==3?3:(t==10?7:(t==30?20:(t==45?15:25))))); shot toggle-${t}s
    adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml rp-out/toggle-${t}s.xml >/dev/null 2>&1
    log "t=${t}s: $(grep -o 'Starting the group[^"]*\|Trying again[^"]*\|Running on[^"]*\|Wi-Fi Direct[^"]*\|P2P[^"]*\|not supported[^"]*' rp-out/toggle-${t}s.xml | head -3 | tr '\n' '|')"
  done
else log "FAIL could not find Repeater switch"; fi
adb logcat -d > rp-out/logcat.txt
grep -q "FATAL EXCEPTION" rp-out/logcat.txt && log "FATAL" || log "no fatal"
grep -i "repeater" rp-out/logcat.txt | head -20 >> $R
