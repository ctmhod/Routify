"""Proves the theme choice really changes the app: the same screen in Light and in Dark."""
import os, re, subprocess, time, xml.etree.ElementTree as ET

OUT = 'shots-theme'
os.makedirs(OUT, exist_ok=True)
R = []


def sh(c, t=180):
    p = subprocess.run(c, shell=True, capture_output=True, text=True, timeout=t)
    return p.stdout + p.stderr


def adb(c, t=180):
    return sh('adb ' + c, t)


def log(s):
    R.append(s)
    print(s, flush=True)


def nodes():
    adb('shell uiautomator dump /sdcard/u.xml')
    adb(f'pull /sdcard/u.xml {OUT}/ui.xml')
    out = []
    try:
        for n in ET.parse(f'{OUT}/ui.xml').iter('node'):
            m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', n.get('bounds', ''))
            if m:
                a = list(map(int, m.groups()))
                out.append((n.get('text', ''), n.get('content-desc', ''), ((a[0] + a[2]) // 2, (a[1] + a[3]) // 2)))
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


def shot(name):
    with open(f'{OUT}/{name}.png', 'wb') as f:
        f.write(subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True).stdout)
    log(f'[{name}] ' + ' | '.join(texts()[:10]))


m = re.search(r'(\d+)x(\d+)', adb('shell wm size'))
W, H = int(m.group(1)), int(m.group(2))


def scroll_to(label, tries=16):
    for _ in range(tries):
        if tap(label):
            return True
        adb(f'shell input swipe {W // 2} {int(H * 0.75)} {W // 2} {int(H * 0.35)} 300')
        time.sleep(1.0)
    return False


def launch():
    adb('shell am force-stop app.routify')
    adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1')
    time.sleep(9)


adb('install -r /tmp/test.apk')
launch()
if 'Your phone is not rooted' in texts():
    tap('Ok')
adb(f'shell input tap {int(W * 0.875)} {int(H * 0.885)}')   # Settings tab
time.sleep(3)
ok = scroll_to('Theme')
log('theme row found: ' + str(ok))
if ok:
    if tap('Light'):
        time.sleep(2)
        shot('10-light-settings')
        adb('shell input keyevent 4')
        time.sleep(2)
        adb(f'shell input tap {int(W * 0.125)} {int(H * 0.885)}')
        time.sleep(3)
        shot('11-light-tethering')
        adb(f'shell input tap {int(W * 0.625)} {int(H * 0.885)}')
        time.sleep(3)
        shot('12-light-vpn')
        adb(f'shell input tap {int(W * 0.875)} {int(H * 0.885)}')
        time.sleep(2)
    if scroll_to('Theme') and tap('Dark'):
        time.sleep(2)
        shot('20-dark-settings')
        adb('shell input keyevent 4')
        time.sleep(2)
        adb(f'shell input tap {int(W * 0.125)} {int(H * 0.885)}')
        time.sleep(3)
        shot('21-dark-tethering')
        adb(f'shell input tap {int(W * 0.625)} {int(H * 0.885)}')
        time.sleep(3)
        shot('22-dark-vpn')
open(f'report-theme.txt', 'w').write('\n'.join(R))
