#!/bin/bash
mkdir -p ut-out; R=ut-out/report.txt; : > $R
log(){ echo "$*" | tee -a $R; }
PK=app.routify
OLD=$(ls apks/old1/*x86_64*.apk | head -1); NEW=$(ls apks/new/*x86_64.apk | head -1)
SZ=$(adb shell wm size | grep -o "[0-9]*x[0-9]*" | tail -1); W=${SZ%x*}; H=${SZ#*x}; log "screen $SZ"
grant(){ for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION POST_NOTIFICATIONS NEARBY_WIFI_DEVICES; do adb shell pm grant $PK android.permission.$p >/dev/null 2>&1; done; }
shot(){ adb exec-out screencap -p > ut-out/$1.png; }
dump(){ for i in 1 2 3 4 5; do adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1 && adb pull /sdcard/u.xml /tmp/u.xml >/dev/null 2>&1 && [ -s /tmp/u.xml ] && return 0; sleep 3; done; return 1; }
has(){ dump; grep -qi "$1" /tmp/u.xml; }
tap(){ dump; c=$(python3 - "$1" <<'PY'
import re,sys
l=sys.argv[1].lower(); x=open('/tmp/u.xml',encoding='utf-8',errors='ignore').read(); m=[]
for tag in re.findall(r'<node[^>]*>',x):
    b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',tag)
    if not b: continue
    t=[re.search(a+r'="([^"]*)"',tag) for a in ('text','content-desc')]
    t=[k.group(1) for k in t if k]
    h=[k for k in t if l in k.lower()]
    if h: m.append((0 if 'clickable="true"' in tag else 1,len(min(h,key=len)),(int(b.group(1))+int(b.group(3)))//2,(int(b.group(2))+int(b.group(4)))//2))
m.sort()
if m: print(m[0][2],m[0][3])
PY
); if [ -n "$c" ]; then adb shell input tap $c; return 0; else return 1; fi; }
open_check(){
  adb shell am force-stop $PK; adb shell am start -W -n $PK/be.mygod.vpnhotspot.MainActivity >/dev/null; sleep 15
  tap "Settings" || adb shell input tap $((W*7/8)) $((H*93/100)); sleep 4
  for i in $(seq 1 12); do has "Check for updates" && break; adb shell input swipe $((W/2)) $((H*3/4)) $((W/2)) $((H/4)) 400; sleep 2; done
  tap "Check for updates" || log "FAIL row not found"
}
log "=== A: 0.0.1 build, update available"
adb uninstall $PK >/dev/null 2>&1; adb install -r "$OLD" >/dev/null && log installed-old1; grant
open_check; sleep 10; shot available
if has "A new version is available"; then log "PASS available text"; else log "FAIL available text"; fi
has "Check updates" && log "PASS title Check updates" || log "FAIL title"
tap "Download" || log "FAIL no Download button"
sleep 1; shot downloading
if has "Downloading update"; then log "PASS downloading text"; tap "Cancel" && sleep 3 && { has "A new version is available" && log "PASS cancel returns to available" || log "FAIL cancel"; shot cancelled; tap "Download"; }; else log "NOTE download finished before Cancel test"; fi
for i in $(seq 1 30); do dump; grep -qiE "Do you want to|package-installer|packageinstaller|Allow Routify|install other apps|Open settings" /tmp/u.xml && break; sleep 4; done
shot after-download
if grep -qiE "Do you want to|package-installer|packageinstaller" /tmp/u.xml; then log "PASS straight to Android installer"; elif grep -qiE "Allow Routify|install other apps|Open settings" /tmp/u.xml; then log "PASS straight to allow-installs step"; else log "FAIL did not reach installer"; fi
grep -q 'text="Ready to install"' /tmp/u.xml && log "NOTE Ready text behind installer (dialog under it)" || true
log "=== B: upgrade to new, up to date"
adb shell input keyevent 4; adb shell input keyevent 4
adb install -r "$NEW" >/dev/null && log upgraded; grant
open_check; sleep 10; shot latest
has "You are on the latest version" && log "PASS latest text" || log "FAIL latest text"
adb logcat -d > ut-out/logcat.txt
grep -q "FATAL EXCEPTION" ut-out/logcat.txt && log "FATAL" || log "no fatal"
