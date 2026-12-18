#!/usr/bin/env python3
"""Photographs the Error log page of one APK, so a change to that page can be shown before and after.

Usage: error-log-shot.py <apk> <before|after>

Installs the APK, opens Settings -> Error log and saves shots-errorlog/error-log-<label>.png.
Nothing is asserted here: the picture is the evidence.
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APK = sys.argv[1]
LABEL = sys.argv[2]
OUT = 'shots-errorlog'
os.makedirs(OUT, exist_ok=True)


def sh(c, t=240):
    p = subprocess.run(c, shell=True, capture_output=True, text=True, timeout=t)
    return p.stdout + p.stderr


def adb(c, t=240):
    return sh('adb ' + c, t)


def nodes():
    adb('shell uiautomator dump /sdcard/e.xml')
    adb('pull /sdcard/e.xml e.xml')
    out = []
    try:
        for n in ET.parse('e.xml').iter('node'):
            m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', n.get('bounds', ''))
            if m:
                a = list(map(int, m.groups()))
                out.append((n.get('text', ''), n.get('content-desc', ''),
                            ((a[0] + a[2]) // 2, (a[1] + a[3]) // 2)))
        os.remove('e.xml')
    except Exception:
        pass
    return out


def texts():
    return [t for t, d, xy in nodes() if t]


def tap(label):
    for t, d, xy in nodes():
        if t == label or d == label:
            adb(f'shell input tap {xy[0]} {xy[1]}')
            time.sleep(2.5)
            return True
    return False


def size():
    m = re.search(r'(\d+)x(\d+)', adb('shell wm size'))
    return int(m.group(1)), int(m.group(2))


W, H = size()


def scroll(times=1):
    for _ in range(times):
        adb(f'shell input swipe {W // 2} {int(H * 0.75)} {W // 2} {int(H * 0.3)} 300')
        time.sleep(1.2)


def scroll_to(label, tries=12):
    for _ in range(tries):
        if tap(label):
            return True
        scroll()
    return False


def shot(name):
    with open(f'{OUT}/{name}.png', 'wb') as f:
        f.write(subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True).stdout)
    print(f'[{name}] ' + ' | '.join(texts()[:16]), flush=True)


adb('root')
time.sleep(3)
adb('wait-for-device')
adb('shell settings put global hide_error_dialogs 1')
adb('shell settings put global development_settings_enabled 1')
print('install: ' + adb('install -r -d ' + APK).strip()[-120:], flush=True)
for p in ['ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'POST_NOTIFICATIONS']:
    adb('shell pm grant app.routify android.permission.' + p)

adb('shell am force-stop app.routify')
adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1')
time.sleep(10)
if 'Your phone is not rooted' in texts():
    tap('Ok')
adb(f'shell input tap {int(W * 0.875)} {int(H * 0.885)}')   # Settings tab
time.sleep(3)
if not scroll_to('Error log'):
    print('could not reach the Error log row', flush=True)
    shot(f'error-log-{LABEL}-settings')
    sys.exit(1)
shot(f'error-log-{LABEL}')
