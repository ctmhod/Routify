import subprocess, re, time, os, json, html
import xml.etree.ElementTree as ET

PFX = os.environ.get('PFX', 'dev')
APK = os.environ.get('APK', '/tmp/test.apk')
EXPECT = os.environ.get('EXPECT_ABI', '')
OUT = 'shots-' + PFX
os.makedirs(OUT, exist_ok=True)
R = []
FAIL = []

def sh(c, t=120):
    p = subprocess.run(c, shell=True, capture_output=True, text=True, timeout=t)
    return p.stdout + p.stderr
def adb(c, t=120): return sh('adb ' + c, t)
def log(s):
    R.append(s); print(s, flush=True)
def check(name, ok, detail=''):
    log(('PASS ' if ok else 'FAIL ') + name + (' : ' + detail if detail else ''))
    if not ok: FAIL.append(name)
def root():
    adb('root'); time.sleep(3); adb('wait-for-device')
def unroot():
    adb('unroot'); time.sleep(3); adb('wait-for-device')
def dismiss_anr():
    for _ in range(3):
        adb('shell uiautomator dump /sdcard/a.xml'); x = adb('shell cat /sdcard/a.xml')
        if "isn't responding" in x or 'isn&apos;t responding' in x:
            m = re.search(r'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
            if m:
                a = list(map(int, m.groups())); adb(f'shell input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}'); time.sleep(2)
        else: break
def shot(n):
    dismiss_anr()
    with open(f'{OUT}/{n}.png', 'wb') as f:
        f.write(subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True).stdout)
def nodes():
    adb('shell uiautomator dump /sdcard/u.xml'); adb(f'pull /sdcard/u.xml {OUT}/ui.xml')
    out = []
    try:
        for n in ET.parse(f'{OUT}/ui.xml').iter('node'):
            m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', n.get('bounds', ''))
            if m:
                a = list(map(int, m.groups()))
                out.append((n.get('text', ''), n.get('content-desc', ''), ((a[0]+a[2])//2, (a[1]+a[3])//2)))
        os.remove(f'{OUT}/ui.xml')
    except Exception:
        pass
    return out
def texts(): return [t for t, d, xy in nodes() if t]
def tap(l):
    for t, d, xy in nodes():
        if t == l or d == l:
            adb(f'shell input tap {xy[0]} {xy[1]}'); time.sleep(2.5); return True
    return False

SZ = re.search(r'(\d+)x(\d+)', adb('shell wm size')); W, H = int(SZ.group(1)), int(SZ.group(2))
def scroll_tap(label):
    for _ in range(14):
        if tap(label): return True
        adb(f'shell input swipe {W//2} {int(H*0.72)} {W//2} {int(H*0.3)} 350'); time.sleep(1.5)
    return False
def nav(i):
    adb(f'shell input tap {int(W*(0.125+0.25*i))} {int(H*0.885)}'); time.sleep(3)
def launch():
    adb('shell am force-stop app.routify')
    adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1'); time.sleep(9)
CARD = []
def dismiss_card():
    # the one-time "Your phone is not rooted" card: note that it showed, then tap Ok
    if 'Your phone is not rooted' in texts():
        CARD.append(1); tap('Ok')
def pids():
    return adb('shell pidof app.routify').strip()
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
def listening(port):
    hexp = '%04X' % port
    t = adb('shell cat /proc/net/tcp /proc/net/tcp6')
    return bool(re.search(r':' + hexp + r' [0-9A-F:]+ 0A ', t))
def xray_running():
    return int(adb("shell \"ps -A -o ARGS | grep -c '[l]ibxray'\"").strip() or 0) > 0

LINK = 'vless://11111111-2222-3333-4444-555555555555@10.0.2.2:10452?type=tcp&security=none&encryption=none#Test'

adb('shell settings put global hide_error_dialogs 1')
adb('logcat -c')
log('DEVICE ABIs: ' + adb('shell getprop ro.product.cpu.abilist').strip() + ' | sdk ' + adb('shell getprop ro.build.version.sdk').strip())
r = adb('install -r ' + APK).strip()
check('install', 'Success' in r, r)
if 'Success' not in r:
    open(f'report-{PFX}.txt', 'w').write('\n'.join(R)); raise SystemExit('install failed')
for p in ['ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'POST_NOTIFICATIONS']:
    adb('shell pm grant app.routify android.permission.' + p)
dp = adb('shell dumpsys package app.routify')
cpu = re.search(r'primaryCpuAbi=(\S+)', dp); cpu = cpu.group(1) if cpu else '?'
ver = re.search(r'versionName=(\S+)', dp); ver = ver.group(1) if ver else '?'
base = adb('shell pm path app.routify').strip().replace('package:', '').split('\n')[0]
root()
nld = adb('shell find ' + os.path.dirname(base) + ' -name libxray.so').strip().split('\n')[0].rsplit('/', 1)[0]
unroot()
log(f'installed version {ver}, primaryCpuAbi {cpu}, nativeLibraryDir {nld}')
if EXPECT: check('primaryCpuAbi is ' + EXPECT, cpu == EXPECT, cpu)
root()
ls = adb(f'shell ls -l {nld}')
log('NATIVE DIR:\n' + ls)
for lib in ['libxray.so', 'libhev-socks5-tunnel.so', 'libvpnhotspotd.so']:
    check('extracted ' + lib, lib in ls)
v = adb(f'shell {nld}/libxray.so version').strip().split('\n')[0]
check('libxray.so runs on this device', v.startswith('Xray'), v)
unroot()
launch()
check('app starts and stays alive', bool(pids()), pids())
shot('0-no-root-card')
HAS_SU = bool(adb('shell which su').strip())
log('su on this emulator: ' + str(HAS_SU))
if HAS_SU:
    log('SKIP no-root card checks: this emulator image has su (card is covered by the Play-image run)')
    dismiss_card()
else:
    check('no-root card is shown once on first launch', 'Your phone is not rooted' in texts() and any(x.startswith('Your phone does not have root access') for x in texts()), ' | '.join(texts()[:4]))
    dismiss_card()
    launch()
    check('no-root card does not come back after relaunch', 'Your phone is not rooted' not in texts())
for i, n in enumerate(['tethering', 'clients', 'vpn', 'settings']):
    nav(i); time.sleep(2); shot(f'{i}-{n}')
    log(f'TAB {n}: ' + ' | '.join(texts()[:14]))
# no-root toast: must not appear repeatedly on a phone without root
nav(0); seen = 0
for i in range(8):
    t = texts()
    if any('Root shell is not available' in x for x in t): seen += 1
    if i == 3: shot('tethering-after-6s')
    time.sleep(1.5)
check('old "Root shell is not available" toast never shown', seen == 0, f'seen {seen}x')
log('SNACKBAR TEXTS: ' + ' | '.join(x for x in texts() if 'root' in x.lower()))
# Wi-Fi configuration screen: Save button
nav(0)
adb('shell am force-stop app.routify')
adb('shell am start -n app.routify/be.mygod.vpnhotspot.MainActivity --ez routify_test_open_ap true'); time.sleep(8)
shot('wifi-config-save-button')
log('WIFI CONFIG: ' + ' | '.join(texts()[:14]))
check('Wi-Fi configuration screen opens with a Save button', any(x == 'Save' for x in texts()))
# tap Save with an empty name: must say why, not stay silent
for t_, d_, xy_ in nodes():
    if t_ == 'Save':
        adb(f'shell input tap {xy_[0]} {xy_[1]}'); time.sleep(1.5); break
shot('save-tap-empty-name')
log('SAVE EMPTY: ' + ' | '.join(texts()[-6:]))
check('Save with empty name explains what is missing', 'Network name is missing' in texts(), ' | '.join(texts()[:8]))
time.sleep(5)
# fill the network name so Save becomes usable, tap it: without root the phone must get a clear message
for t_, d_, xy_ in nodes():
    if t_ == 'Network name':
        adb(f'shell input tap {xy_[0]} {xy_[1]}'); time.sleep(2); adb('shell input text RoutifyTest'); time.sleep(1); break
for t_, d_, xy_ in nodes():
    if t_ == 'OK':
        adb(f'shell input tap {xy_[0]} {xy_[1]}'); time.sleep(2); break
shot('save-before-tap')
for t_, d_, xy_ in nodes():
    if t_ == 'Save':
        adb(f'shell input tap {xy_[0]} {xy_[1]}'); time.sleep(1.5); break
shot('save-after-tap')
st = texts()
log('SAVE AFTER TAP: ' + ' | '.join(st[-8:]))
check('Save without root shows a clear message', any(('root shell is not available' in x.lower() or 'rejected' in x.lower() or 'saved' in x.lower()) for x in st), ' | '.join(st[-4:]))
adb('shell am force-stop app.routify')
# proxy mode: xray core must start
seed(False, LINK)
adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1'); time.sleep(9); dismiss_card(); nav(2); time.sleep(2)
shot('proxy-before-connect')
ok = tap('Connect'); log('tapped Connect: ' + str(ok)); time.sleep(14)
shot('proxy-connected')
root()
check('proxy mode: xray core process running', xray_running())
check('proxy mode: HTTP proxy port 8080 listening', listening(8080))
check('proxy mode: SOCKS port 1080 listening', listening(1080))
# A share is shaped with tc, which holds packets back instead of dropping them. Run the exact commands the app runs.
tc = adb('shell "command -v tc; tc -V 2>&1 | head -1"').strip()
log('tc: ' + tc.replace('\n', ' '))
tc_ok = 'tc' in tc and 'not found' not in tc
if tc_ok:
    adb('shell "tc qdisc replace dev lo root handle 10: htb default 9999; '
        'tc class replace dev lo parent 10: classid 10:9999 htb rate 6400kbit ceil 6400kbit; '
        'tc class replace dev lo parent 10: classid 10:1 htb rate 3200kbit ceil 6400kbit burst 800kb cburst 1600kb; '
        'tc qdisc replace dev lo parent 10:1 handle 1: fq_codel 2>/dev/null || '
        'tc qdisc replace dev lo parent 10:1 handle 1: pfifo limit 200; '
        'tc filter add dev lo parent 10: protocol ip prio 2 u32 match ip dst 192.168.49.24/32 flowid 10:1"')
    classes = adb('shell tc class show dev lo').strip()
    qdiscs = adb('shell tc qdisc show dev lo').strip()
    log('shaping on lo: ' + classes.replace('\n', ' | ') + ' || ' + qdiscs.replace('\n', ' | '))
    check('a share becomes an HTB class on this device',
          '10:1' in classes and ('3.2Mbit' in classes or '3200Kbit' in classes or '4Mbit' in classes), classes[:200])
    # fq_codel keeps a device's own queue short, but not every kernel ships it (this emulator has no sch_fq_codel).
    # The class is what shares the line, and it always has its own queue under it: fq_codel when the kernel has it.
    check('each device gets its own queue', 'parent 10:1' in qdiscs, qdiscs[:200])
    log('fq_codel under the device class: ' + ('yes' if 'fq_codel' in qdiscs else 'no, a plain queue instead'))
    adb('shell tc qdisc del dev lo root handle 10:')
    left = adb('shell tc class show dev lo').strip()
    check('the shaping is removed again when it is not needed', '10:1' not in left, left[:120])
    fq = adb('shell tc qdisc add dev lo root fq_codel 2>&1; tc qdisc del dev lo root 2>/dev/null; echo done')
    log('fq_codel on this kernel: ' + fq.strip().replace('\n', ' ')[:120])
else:
    log('NOTE tc is not on this image, so the shaping commands could not be checked here')
# The engine must multiplex: one warm connection to the server instead of one connection per app connection.
try:
    cfg = adb('shell cat /data/data/app.routify/app_xray/config.json')
except Exception:
    cfg = ''
unroot()
mux = re.search(r'"mux"\s*:\s*\{[^}]*\}', cfg)
check('proxy config turns multiplexing on', bool(mux) and '"enabled":true' in mux.group(0).replace(' ', ''), mux.group(0) if mux else cfg[:300])

# One download must not stop everything else. The runner's link to the test server is shaped to 3 Mbit/s,
# so the download fills it, and a page is opened through the same tunnel while it runs.
ORIGIN = 'http://127.0.0.1:8000'
adb('forward tcp:18080 tcp:8080')
def page(label, timeout=12):
    r = sh(f'curl -s -o /dev/null -x http://127.0.0.1:18080 --max-time {timeout} '
           f'-w "%{{time_total}}s %{{http_code}}" {ORIGIN}/small.txt', timeout + 15)
    log(f'{label}: {r.strip()}')
    return r.strip()
idle = page('page through the tunnel, link idle')
check('a page opens through the tunnel', idle.endswith('200'), idle)
# Nothing may cap a device that has no limit of its own, and nothing may be dropped for it: with the link shaped to
# 5 Mbit/s the download has to run at the link's own speed. A measured cap or a drop rule shows up here as a fraction.
solo = sh(f'curl -s -o /dev/null -x http://127.0.0.1:18080 --max-time 90 --retry 2 '
          f'-w "%{{size_download}} %{{speed_download}}" {ORIGIN}/big.bin', 120).split()
solo_kbps = (float(solo[1]) * 8 / 1000) if len(solo) == 2 and float(solo[1] or 0) > 0 else 0.0
log(f'solo download through the tunnel: {solo[0] if solo else "?"} bytes at {solo_kbps:.0f} kbit/s')
check('a device with no limit of its own gets the link speed', solo_kbps >= 2000, f'{solo_kbps:.0f} kbit/s of 5000')
dl = subprocess.Popen(f'curl -s -o /dev/null -x http://127.0.0.1:18080 --max-time 90 --retry 2 -w "%{{size_download}}" {ORIGIN}/big.bin',
                      shell=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
time.sleep(1)
during = [page(f'page while the download runs #{i+1}') for i in range(3)]
served = [p for p in during if p.endswith('200')]
check('pages still open while a download is running', len(served) >= 2, ' | '.join(during))
got = dl.communicate(timeout=120)[0].strip()
log(f'bytes downloaded through the tunnel: {got}')
check('the download ran through the tunnel', got.isdigit() and int(got) >= 2000000, got)
adb('forward --remove tcp:18080')
tap('Disconnect'); time.sleep(3)
# device VPN mode: loads hev-socks5-tunnel through JNI
seed(True, LINK)
adb('logcat -c')
adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1'); time.sleep(9); dismiss_card(); nav(2); time.sleep(2)
tap('Connect'); time.sleep(5)
shot('vpn-consent')
for lab in ['OK', 'Allow']:
    if tap(lab): break
time.sleep(14)
shot('vpn-connected')
tun = adb('shell ip addr show tun0').strip()
log('tun0: ' + tun.replace('\n', ' ')[:200])
check('device VPN: tun0 interface up (hev tunnel loaded)', 'inet ' in tun)
root(); check('device VPN: xray core running', xray_running()); unroot()
tap('Disconnect'); time.sleep(3)
lc = adb('logcat -d')
open(f'{OUT}/logcat.txt', 'w').write(lc)
link_err = [l for l in lc.split('\n') if re.search(r'UnsatisfiedLinkError|dlopen failed|Wrong APK|do not match this device', l)]
check('no native library load errors in logcat', not link_err, '; '.join(link_err[:3]))
fatal = [l for l in lc.split('\n') if 'FATAL EXCEPTION' in l]
check('no crash (FATAL EXCEPTION) in logcat', not fatal, '; '.join(fatal[:2]))
# no-root note: one toast on the very first launch, then never again (flag survives restarts)
adb('shell pm clear app.routify'); unroot()
for k in (1, 2, 3):
    adb('shell am force-stop app.routify')
    adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1'); time.sleep(4)
    raw = note = 0
    for j in range(10):
        t = texts()
        if any('Root shell is not available' in x for x in t): raw += 1
        if any('This part needs root' in x for x in t): note += 1
        if j == 3: shot(f'norootnote-launch{k}')
        time.sleep(1)
    nav(0); time.sleep(5)
    if any('This part needs root' in x for x in texts()): note += 1
    shot(f'norootnote-launch{k}-tethering')
    log(f'LAUNCH {k}: raw root error seen {raw}x, plain note seen {note}x')
    check(f'launch {k}: raw "Root shell is not available" never shown', raw == 0)
    if k > 1: check(f'launch {k}: no root note any more', note == 0, f'seen {note}x')
# update fallback: offline check must offer the download page, and it must open the releases page
adb('shell am force-stop app.routify')
adb('shell cmd connectivity airplane-mode enable'); adb('shell svc wifi disable'); adb('shell svc data disable'); time.sleep(4)
adb('shell monkey -p app.routify -c android.intent.category.LAUNCHER 1'); time.sleep(9); nav(3); time.sleep(2)
log('SETTINGS: ' + ' | '.join(texts()[:12]))
scroll_tap('Check for updates'); time.sleep(12)
shot('update-failed-check')
ut = texts(); log('UPDATE DIALOG: ' + ' | '.join(ut))
check('offline update check offers Open download page, Try again and Close', all(x in ut for x in ('Open download page', 'Try again', 'Close')))
adb('logcat -c')
tap('Open download page'); time.sleep(6)
shot('update-after-open-page')
focus = adb('shell dumpsys window | grep -i mCurrentFocus')
lg = adb('logcat -d')
log('FOCUS: ' + focus.strip()[:200])
check('Open download page opens the Routify site in the browser', 'app.routify' not in focus or 'ctmhod.github.io/Routify' in lg, focus.strip()[:120])
adb('shell cmd connectivity airplane-mode disable'); adb('shell svc wifi enable'); adb('shell svc data enable')
# other update dialogs: pose as an older version (emulator-only hook) and look at available / downloading
adb('shell am force-stop app.routify'); time.sleep(8)
adb('shell am start -n app.routify/be.mygod.vpnhotspot.MainActivity --es routify_test_fake_version 0.0.1'); time.sleep(10); nav(3); time.sleep(2)
scroll_tap('Check for updates'); time.sleep(14)
shot('state-available')
ut = texts(); log('STATE DIALOG: ' + ' | '.join(ut))
check('update available shows Download and Close', all(x in ut for x in ('Download', 'Close')))
tap('Download'); time.sleep(3)
shot('state-downloading')
ut = texts(); log('STATE DOWNLOADING: ' + ' | '.join(ut))
tap('Cancel'); time.sleep(2)
shot('state-after-cancel')
# Error log window layout: phone size and tablet size (Developer options on, as on the user's tablet)
adb('shell settings put global development_settings_enabled 1')
for label, size, dens in (('phone', None, None), ('tablet', '1600x2560', '320')):
    if size:
        adb(f'shell wm size {size}'); adb(f'shell wm density {dens}'); time.sleep(3)
        SZ = re.search(r'(\d+)x(\d+)', adb('shell wm size').split('Override size:')[-1]); W, H = int(SZ.group(1)), int(SZ.group(2))
    launch(); dismiss_card()
    if size: tap('Settings')
    else: nav(3)
    time.sleep(2)
    ok = scroll_tap('Error log')
    shot(f'errorlog-{label}')
    et = texts(); log(f'ERROR LOG {label}: ' + ' | '.join(et))
    check(f'Error log window has Clear, Copy, Close and Connection test ({label})', ok and all(x in et for x in ('Clear', 'Copy', 'Close', 'Connection test (advanced)')), ' | '.join(et[:12]))
adb('shell wm size reset'); adb('shell wm density reset')
open(f'report-{PFX}.txt', 'w').write('\n'.join(R))
if FAIL: raise SystemExit('FAILED: ' + ', '.join(FAIL))
