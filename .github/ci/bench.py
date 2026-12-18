"""Measures the tunnel's real speed with multiplexing on and off, in both modes.

Run on an emulator by .github/workflows/bench.yml: the runner shapes its link to the test server to 5 Mbit/s with
30 ms each way, so a single TCP connection behaves like one on a phone network. Nothing here asserts product behaviour;
it prints the numbers that decide whether multiplexing costs speed.
"""
import html
import json
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PFX = os.environ.get('PFX', 'bench')
APK = os.environ.get('APK', '/tmp/test.apk')
OUT = 'shots-' + PFX
os.makedirs(OUT, exist_ok=True)
R = []


def sh(c, t=240):
    p = subprocess.run(c, shell=True, capture_output=True, text=True, timeout=t)
    return p.stdout + p.stderr


def adb(c, t=240):
    return sh('adb ' + c, t)


def log(s):
    R.append(s)
    print(s, flush=True)


def root():
    adb('root'); time.sleep(3); adb('wait-for-device')


def unroot():
    adb('unroot'); time.sleep(3); adb('wait-for-device')


def nodes():
    adb('shell uiautomator dump /sdcard/u.xml'); adb(f'pull /sdcard/u.xml {OUT}/ui.xml')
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
    return [t for t, d, xy in nodes()]


def tap(l):
    for t, d, xy in nodes():
        if t == l or d == l:
            adb(f'shell input tap {xy[0]} {xy[1]}'); time.sleep(2.5); return True
    return False


SZ = re.search(r'(\d+)x(\d+)', adb('shell wm size')); W, H = int(SZ.group(1)), int(SZ.group(2))


def nav(i):
    adb(f'shell input tap {int(W * (0.125 + 0.25 * i))} {int(H * 0.885)}'); time.sleep(3)


def launch():
    adb('shell am force-stop app.routify')
    adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1'); time.sleep(9)


def seed(phone, link):
    adb('shell am force-stop app.routify'); root()
    adb('shell mkdir -p /data/data/app.routify/shared_prefs')
    px = ('<?xml version="1.0" encoding="utf-8" standalone="yes" ?><map><string name="log_level">info</string>'
          '<string name="mode">proxy</string><boolean name="allow_insecure" value="false" />'
          '<boolean name="phone_vpn" value="%s" /><boolean name="force_allowlist" value="false" />'
          '<int name="selected" value="0" /><string name="links">%s</string></map>') % (
             'true' if phone else 'false', html.escape(json.dumps([link]), quote=False))
    open('p.xml', 'w').write(px)
    adb('push p.xml /data/data/app.routify/shared_prefs/routify_xray.xml'); os.remove('p.xml')
    uid = adb('shell stat -c %u /data/data/app.routify').strip()
    adb(f'shell chown -R {uid}:{uid} /data/data/app.routify/shared_prefs')
    adb('shell restorecon -R /data/data/app.routify/shared_prefs')
    adb('shell rm -rf /data/data/app.routify/app_xray')
    unroot()


BASE = 'vless://11111111-2222-3333-4444-555555555555@10.0.2.2:10452?type=tcp&security=none&encryption=none&mux=%s#Test'
ORIGIN = 'http://10.0.2.2:8000'
SIZE = 3000000


def connect_proxy(link):
    seed(False, link)
    launch(); nav(2); time.sleep(2)
    tap('Connect'); time.sleep(14)


def connect_vpn(link):
    seed(True, link)
    launch(); nav(2); time.sleep(2)
    tap('Connect'); time.sleep(6)
    for lab in ('OK', 'Allow'):
        if tap(lab):
            break
    time.sleep(14)


def disconnect():
    tap('Disconnect'); time.sleep(4)


def proxy_download():
    """A download from the host through the phone's HTTP proxy: the path a hotspot device takes."""
    adb('forward tcp:18080 tcp:8080')
    time.sleep(1)
    t0 = time.time()
    out = sh(f'curl -s -o /dev/null -x http://127.0.0.1:18080 --max-time 120 -w "%{{size_download}}" {ORIGIN}/big.bin', 150)
    dt = time.time() - t0
    adb('forward --remove tcp:18080')
    try:
        got = int(out.strip())
    except ValueError:
        got = 0
    return got, dt


def tunnel_download():
    """A download from inside the emulator: with the device VPN up it goes through tun0."""
    tool = adb('shell "command -v curl || command -v nc || command -v wget"').strip().split('\n')[0].strip()
    if not tool:
        return 0, 0.0, 'no download tool in the emulator'
    t0 = time.time()
    if tool.endswith('curl'):
        out = adb(f'shell "curl -s --max-time 120 -o /dev/null -w %{{size_download}} {ORIGIN}/big.bin"', 150)
        got = int(out.strip() or 0) if out.strip().isdigit() else 0
    elif tool.endswith('nc'):
        out = adb(f'shell "printf \'GET /big.bin HTTP/1.0\\r\\nHost: 10.0.2.2\\r\\n\\r\\n\' | nc 10.0.2.2 8000 | wc -c"', 150)
        got = int(re.sub(r'\D', '', out) or 0)
    else:
        out = adb(f'shell "cd /data/local/tmp && wget -q -O b.bin {ORIGIN}/big.bin && stat -c %s b.bin"', 150)
        got = int(re.sub(r'\D', '', out) or 0)
    dt = time.time() - t0
    return got, dt, tool


def report(label, got, dt):
    kbit = got * 8 / dt / 1000 if dt > 0 else 0
    log(f'{label}: {got} bytes in {dt:.1f} s = {kbit:.0f} kbit/s')
    return kbit


for p in ['ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'POST_NOTIFICATIONS']:
    adb('shell pm grant app.routify android.permission.' + p)
adb('shell settings put global hide_error_dialogs 1')
r = adb('install -r ' + APK).strip()
log('install: ' + r.split('\n')[-1][:120])

# 1. proxy mode, multiplexing on and off
for mux in ('1', '0'):
    connect_proxy(BASE % mux)
    got, dt = proxy_download()
    report(f'proxy, mux={mux}', got, dt)
    disconnect()

# 2. device VPN mode, multiplexing on and off
for mux in ('1', '0'):
    connect_vpn(BASE % mux)
    got, dt, tool = tunnel_download()
    log(f'through the tunnel (tool: {tool})')
    report(f'vpn, mux={mux}', got, dt)
    disconnect()

open(f'report-{PFX}.txt', 'w').write('\n'.join(R))
print('done')
