"""Walks every Routify screen and saves a screenshot of each state, for a visual review.

Driven by the emulator harness in abi-test.py: same adb helpers, same seeding of saved servers.
Nothing here asserts product behaviour; it only collects screenshots and the text on each screen
so the layout can be looked at afterwards.
"""
import html
import json
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PFX = os.environ.get('PFX', 'screens')
APK = os.environ.get('APK', '/tmp/test.apk')
OUT = 'shots-' + PFX
os.makedirs(OUT, exist_ok=True)
LOG = []


def sh(c, t=180):
    p = subprocess.run(c, shell=True, capture_output=True, text=True, timeout=t)
    return p.stdout + p.stderr


def adb(c, t=180):
    return sh('adb ' + c, t)


def log(s):
    LOG.append(s)
    print(s, flush=True)


def shot(name):
    dismiss_anr()
    with open(f'{OUT}/{name}.png', 'wb') as f:
        f.write(subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True).stdout)
    t = texts()
    log(f'[{name}] ' + ' | '.join(t[:24]))


def dismiss_anr():
    for _ in range(3):
        adb('shell uiautomator dump /sdcard/a.xml')
        x = adb('shell cat /sdcard/a.xml')
        if "isn't responding" in x or 'isn&apos;t responding' in x:
            m = re.search(r'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
            if m:
                a = list(map(int, m.groups()))
                adb(f'shell input tap {(a[0] + a[2]) // 2} {(a[1] + a[3]) // 2}')
                time.sleep(2)
        else:
            return


def nodes():
    adb('shell uiautomator dump /sdcard/u.xml')
    adb(f'pull /sdcard/u.xml {OUT}/ui.xml')
    out = []
    try:
        for n in ET.parse(f'{OUT}/ui.xml').iter('node'):
            m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', n.get('bounds', ''))
            if m:
                a = list(map(int, m.groups()))
                out.append((n.get('text', ''), n.get('content-desc', ''),
                            ((a[0] + a[2]) // 2, (a[1] + a[3]) // 2)))
        os.remove(f'{OUT}/ui.xml')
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


def scroll(times=1, up=False):
    y1, y2 = (int(H * 0.3), int(H * 0.75)) if up else (int(H * 0.75), int(H * 0.3))
    for _ in range(times):
        adb(f'shell input swipe {W // 2} {y1} {W // 2} {y2} 300')
        time.sleep(1.2)


def scroll_to(label, tries=10):
    for _ in range(tries):
        if tap(label):
            return True
        scroll()
    return False


def back():
    adb('shell input keyevent 4')
    time.sleep(2)


def nav(i):
    adb(f'shell input tap {int(W * (0.125 + 0.25 * i))} {int(H * 0.885)}')
    time.sleep(3)


def launch(extra=''):
    adb('shell am force-stop app.routify')
    if extra:
        adb('shell am start -n app.routify/be.mygod.vpnhotspot.MainActivity ' + extra)
    else:
        adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1')
    time.sleep(9)


def root():
    adb('root')
    time.sleep(3)
    adb('wait-for-device')


def unroot():
    adb('unroot')
    time.sleep(3)
    adb('wait-for-device')


def dismiss_card():
    if 'Your phone is not rooted' in texts():
        tap('Ok')


LONG = ('vless://11111111-2222-3333-4444-555555555555@'
        'a-very-long-server-address-that-keeps-going-vpnjantit.example.com:443'
        '?type=ws&security=tls&sni=a-very-long-server-address-that-keeps-going-vpnjantit.example.com'
        '&path=%2Fsome%2Frather%2Flong%2Fpath%2Fthat%2Fgoes%2Fon#'
        'My very long server name that will not fit on one line at all')
SHORT = 'vless://11111111-2222-3333-4444-555555555555@10.0.2.2:10452?type=tcp&security=none#Test'


def seed(links):
    adb('shell am force-stop app.routify')
    root()
    adb('shell mkdir -p /data/data/app.routify/shared_prefs')
    px = ('<?xml version="1.0" encoding="utf-8" standalone="yes" ?><map><string name="log_level">info</string>'
          '<string name="mode">proxy</string><boolean name="allow_insecure" value="false" />'
          '<boolean name="phone_vpn" value="false" /><boolean name="force_allowlist" value="false" />'
          '<int name="selected" value="0" /><string name="links">%s</string></map>') % (
        html.escape(json.dumps(links), quote=False))
    open('p.xml', 'w').write(px)
    adb('push p.xml /data/data/app.routify/shared_prefs/routify_xray.xml')
    os.remove('p.xml')
    uid = adb('shell stat -c %u /data/data/app.routify').strip()
    adb(f'shell chown -R {uid}:{uid} /data/data/app.routify/shared_prefs')
    adb('shell restorecon -R /data/data/app.routify/shared_prefs')
    unroot()


adb('shell settings put global hide_error_dialogs 1')
adb('shell settings put global development_settings_enabled 1')
r = adb('install -r ' + APK).strip()
log('install: ' + r[-120:])
for p in ['ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'POST_NOTIFICATIONS']:
    adb('shell pm grant app.routify android.permission.' + p)

# --- phone, no servers at all -------------------------------------------------
# The launch window itself: the app icon on its tile, before the app draws.
adb('shell am force-stop app.routify')
adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1')
time.sleep(0.7)
with open(f'{OUT}/00-splash.png', 'wb') as f:
    f.write(subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True).stdout)
log('[00-splash] captured the launch window')
time.sleep(8)
dismiss_card()
dismiss_card()
shot('01-tethering-top')
scroll(3)
shot('02-tethering-bottom')
scroll(3, up=True)

# Repeater Wi-Fi settings (the row opens the repeater configuration, the switch starts it)
if tap('Repeater'):
    shot('03-repeater-config')
    scroll(3)
    shot('04-repeater-config-bottom')
    back()
else:
    log('MISSING repeater row')

# Wi-Fi hotspot configuration
if tap('Manage Wi-Fi hotspot'):
    shot('05-wifi-config')
    scroll(3)
    shot('06-wifi-config-bottom')
    back()
else:
    log('MISSING manage wi-fi row')

nav(1)
shot('07-clients-empty')

nav(2)
shot('08-vpn-empty')
scroll(2)
shot('09-vpn-empty-bottom')
scroll(3, up=True)

nav(3)
shot('10-settings-top')
for i in range(1, 6):
    scroll()
    shot(f'1{i}-settings-scroll')
scroll(8, up=True)

# About: the privacy dialog, before the sheet walk (which can leave the page in another state)
for _ in range(12):
    if tap('Privacy policy'):
        time.sleep(2)
        shot('53-privacy-policy')
        adb(f'shell input swipe {W // 2} {int(H * 0.7)} {W // 2} {int(H * 0.35)} 400'); time.sleep(1.5)
        shot('54-privacy-policy-bottom')
        back()
        break
    scroll()
else:
    log('MISSING privacy row')
scroll(8, up=True)

# Settings sheets and dialogs, opened by their row titles
for label, name in (('Mode', '20-sheet-mode'),
                    ('What Connect covers', '21-sheet-coverage'),
                    ('If the server stops working', '22-sheet-fail'),
                    ('Keep the connection healthy', '23-health-row'),
                    ('DNS server', '24-dialog-dns'),
                    ('VPN log detail', '25-sheet-loglevel')):
    if scroll_to(label):
        shot(name)
        back()
    else:
        log('MISSING settings row: ' + label)
scroll(8, up=True)
if scroll_to('Default limits for all devices'):
    shot('26-dialog-default-limits')
    scroll(2)
    shot('27-dialog-default-limits-bottom')
    back()
else:
    log('MISSING default limits row')
scroll(8, up=True)
if scroll_to('Theme'):
    shot('28-sheet-theme')
    back()
scroll(8, up=True)
if scroll_to('Check for updates'):
    time.sleep(4)
    shot('29-update-dialog')
    back()
scroll(8, up=True)
if scroll_to('Privacy policy'):
    shot('53-privacy-policy')
    back()
if scroll_to('Error log'):
    shot('30-error-log')
    back()
else:
    log('MISSING error log row')

# Theme: the proof that the choice changes the app, not only a stored value.
scroll(8, up=True)
if scroll_to('Theme'):
    shot('50-theme-sheet')
    if tap('Light'):
        time.sleep(2)
        shot('51-theme-light')
    if scroll_to('Theme'):
        if tap('Dark'):
            time.sleep(2)
            shot('52-theme-dark')
    if scroll_to('Theme'):
        if tap('Auto (follow system)'):
            time.sleep(1)
else:
    log('MISSING theme row')

# --- phone, with saved servers whose values are long --------------------------
seed([LONG, SHORT])
launch()
dismiss_card()
nav(2)
shot('31-vpn-servers-long')
if tap('Share this server'):
    shot('35-share-server')
    back()
if tap('Edit this server'):
    shot('32-server-editor')
    scroll(3)
    shot('33-server-editor-bottom')
    scroll(3, up=True)
    back()
else:
    log('MISSING Edit button')
shot('34-vpn-after-edit')

# --- tablet: the same screens at the size he actually uses -------------------
adb('shell wm size 1600x2560')
adb('shell wm density 320')
time.sleep(4)
W, H = size()
launch()
dismiss_card()
shot('40-tablet-tethering')
scroll(3)
shot('41-tablet-tethering-bottom')
scroll(3, up=True)
tap('Clients')
shot('42-tablet-clients-empty')
tap('VPN')
shot('43-tablet-vpn-servers')
if tap('Share this server'):
    shot('48-tablet-share-server')
    back()
tap('Settings')
shot('44-tablet-settings-top')
scroll(4)
shot('45-tablet-settings-bottom')
scroll(6, up=True)
tap('Tethering')
shot('46-tablet-tethering-again')
if tap('Repeater'):
    shot('47-tablet-repeater-config')
    back()
adb('shell wm size reset')
adb('shell wm density reset')

open(f'report-{PFX}.txt', 'w').write('\n'.join(LOG))
print('done', len(os.listdir(OUT)))
