"""Captures the About section and the dialogs it opens, on the installed release APK.

Checks the rows and their order, the privacy dialog, and that tapping "Check for updates" opens
the update dialog. Screenshots of each state go to shots-<PFX>/.
"""
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PFX = os.environ.get('PFX', 'about')
APK = os.environ.get('APK', '/tmp/test.apk')
OUT = 'shots-' + PFX
os.makedirs(OUT, exist_ok=True)
LOG = []
FAILS = []


def sh(c, t=180):
    p = subprocess.run(c, shell=True, capture_output=True, text=True, timeout=t)
    return p.stdout + p.stderr


def adb(c, t=180):
    return sh('adb ' + c, t)


def log(s):
    LOG.append(s)
    print(s, flush=True)


def check(name, ok, detail=''):
    log(('PASS ' if ok else 'FAIL ') + name + ((' : ' + str(detail)) if detail else ''))
    if not ok:
        FAILS.append(name)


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


SZ = re.search(r'(\d+)x(\d+)', adb('shell wm size'))
W, H = int(SZ.group(1)), int(SZ.group(2))


def scroll_down():
    adb(f'shell input swipe {W // 2} {int(H * 0.72)} {W // 2} {int(H * 0.3)} 350')
    time.sleep(1.5)


def scroll_up():
    adb(f'shell input swipe {W // 2} {int(H * 0.3)} {W // 2} {int(H * 0.72)} 350')
    time.sleep(1.5)


def shot(name):
    with open(f'{OUT}/{name}.png', 'wb') as f:
        f.write(subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True).stdout)
    log(f'[{name}] ' + ' | '.join(texts()[:28]))


def back():
    adb('shell input keyevent 4')
    time.sleep(1.5)


adb(f'install -r -g {APK}')
adb('shell settings put global development_settings_enabled 1')
adb('shell am force-stop app.routify')
adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1')
time.sleep(9)
if 'Your phone is not rooted' in texts():
    tap('Ok')


def open_settings():
    for _ in range(6):
        t = texts()
        if 'Check for updates' in t or 'Privacy policy' in t:
            return True
        if not tap('Settings'):
            # the bottom navigation labels are not always clickable targets: tap the item itself
            adb(f'shell input tap {int(W * 0.875)} {int(H * 0.885)}')
        time.sleep(2.5)
    return 'Check for updates' in texts() or 'Privacy policy' in texts()


check('Settings opens from the bottom bar', open_settings())
found = False
for _ in range(14):
    t = texts()
    if 'Privacy policy' in t:
        found = True
        break
    scroll_down()
check('About rows reachable from Settings', found)
shot('about-rows')

t = texts()
for row in ('Check for updates', 'Source code', 'Report an issue', 'Contact developer',
            'Share the app', 'Privacy policy', 'Error log'):
    check(f'About row present: {row}', row in t)
order = [t.index(r) for r in ('Check for updates', 'Source code', 'Report an issue',
                             'Contact developer', 'Share the app', 'Privacy policy') if r in t]
check('About rows in order', order == sorted(order), order)
check('no version number in Settings', not any(re.search(r'\b0\.\d+\.\d+', x) for x in t),
      [x for x in t if re.search(r'\b0\.\d+\.\d+', x)])

# Privacy dialog
if tap('Privacy policy'):
    time.sleep(2)
    shot('privacy-dialog')
    dt = texts()
    check('privacy dialog title', 'Privacy policy' in dt, dt[:6])
    check('privacy dialog says it collects nothing', any('collects nothing' in x for x in dt))
    check('privacy dialog has Close', 'Close' in dt)
    adb(f'shell input swipe {W // 2} {int(H * 0.7)} {W // 2} {int(H * 0.35)} 400')
    time.sleep(1.5)
    shot('privacy-dialog-bottom')
    dt = texts()
    check('privacy dialog ends with nothing sent to the developer',
          any('Nothing is sent to the developer' in x for x in dt), dt[-4:])
    tap('Close')
    time.sleep(1)
else:
    check('privacy row opens a dialog', False)

# Update dialog, online
for _ in range(14):
    if 'Check for updates' in texts():
        break
    scroll_up()
if tap('Check for updates'):
    time.sleep(12)
    shot('update-dialog-online')
    ut = texts()
    check('update dialog opened', any(('up to date' in x.lower()) or ('version' in x.lower()) for x in ut), ut[:8])
    back()
else:
    check('update row tappable', False)

# Share the app -> system chooser, and the share text
for _ in range(14):
    if 'Share the app' in texts():
        break
    scroll_down()
if tap('Share the app'):
    time.sleep(3)
    shot('share-app-chooser')
    tap('Copy') or tap('Copy to clipboard')
else:
    check('share row tappable', False)

open(f'report-{PFX}.txt', 'w').write('\n'.join(LOG))
log('FAILED: ' + ', '.join(FAILS) if FAILS else 'ALL CHECKS PASSED')
if FAILS:
    raise SystemExit(1)
