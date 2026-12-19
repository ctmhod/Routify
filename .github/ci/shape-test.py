#!/usr/bin/env python3
"""What a device with a speed limit really gets.

The shaper scripts this applies are the app's own output: `LimitsScriptTest` writes them from `LimitsEnforcer` into
`mobile/build/shaper`, they are shipped in the build artifact, and here they are applied unchanged on the emulator's
network interface. A known amount of traffic is then sent through the shaped class and measured at the receiving end,
so the number below is what a limited device would actually see.

Three things are checked:
  * a class set to 500 kB/s delivers close to 500 kB/s, not much less;
  * the speed is held by queueing: the class drops nothing, only the queue in front of it may signal;
  * a device with no speed of its own keeps the whole line.

Run on the runner with the emulator up (`adb` available); exits non-zero when the shaper does not hold the speed.
"""
import re
import socket
import subprocess
import sys
import time

DEV = "eth0"
HOST = "10.0.2.2"          # the emulator's gateway, which is this runner
GUEST = "10.0.2.15"        # the emulator's own address, replaced with the one it really has
GUEST_SCRIPT = "10.0.2.15"  # the address the generated upload script was written with
BLOCK = 65536
COUNT = 80                 # 5 MiB
PORT = 9999
LIMIT = 500                # kB/s set on the class
TOLERANCE_LOW = 380        # a paced TCP flow lands a little under the class rate
TOLERANCE_HIGH = 650

report = []


def log(line):
    print(line, flush=True)
    report.append(line)


def adb(*args, timeout=180):
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)


def shell(cmd, timeout=180):
    r = adb("shell", cmd, timeout=timeout)
    return (r.stdout or "") + (r.stderr or "")


def push(local, remote):
    r = adb("push", local, remote)
    if r.returncode != 0:
        log(f"could not push {local}: {r.stderr.strip()}")
        sys.exit(1)


def measure(label):
    """Sends COUNT blocks from the emulator and times how fast they arrive here."""
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", PORT))
    srv.listen(1)
    srv.settimeout(180)
    sender = subprocess.Popen(
        ["adb", "shell", f"dd if=/dev/zero bs={BLOCK} count={COUNT} 2>/dev/null | nc {HOST} {PORT}"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        conn, _ = srv.accept()
    except socket.timeout:
        sender.kill()
        log(f"{label}: nothing arrived")
        sys.exit(1)
    conn.settimeout(90)
    start = time.time()
    received = 0
    try:
        while received < COUNT * BLOCK:
            chunk = conn.recv(1 << 16)
            if not chunk:
                break
            received += len(chunk)
    except socket.timeout:
        pass
    elapsed = time.time() - start
    conn.close()
    srv.close()
    try:
        sender.wait(timeout=60)
    except subprocess.TimeoutExpired:
        sender.kill()
    rate = received / 1024.0 / elapsed if elapsed > 0 else 0
    log(f"{label}: {received / 1048576.0:.2f} MiB in {elapsed:.2f} s = {rate:.0f} kB/s")
    return rate


def class_stats():
    """(classid, dropped) for every class, plus the dropped count of every queue under them."""
    text = shell(f"/system/bin/tc -s class show dev {DEV}")
    classes = {}
    current = None
    for line in text.splitlines():
        found = re.search(r"class htb (\S+)", line)
        if found:
            current = found.group(1)
            classes.setdefault(current, 0)
        dropped = re.search(r"\(dropped (\d+)", line)
        if dropped and current:
            classes[current] += int(dropped.group(1))
    queues = 0
    for line in shell(f"/system/bin/tc -s qdisc show dev {DEV}").splitlines():
        dropped = re.search(r"\(dropped (\d+)", line)
        if dropped:
            queues += int(dropped.group(1))
    return classes, queues


def check(what, value, low, high):
    ok = low <= value <= high
    log(f"{what}: {'ok' if ok else 'WRONG'} ({value:.0f} kB/s, expected {low}-{high})")
    return ok


def device():
    """The interface the emulator really sends by: recent images use wlan0, not eth0."""
    out = shell("ip route get 10.0.2.2 2>/dev/null || ip route get 8.8.8.8")
    found = re.search(r"\bdev (\S+)", out)
    return found.group(1) if found else DEV


def guest_address(dev):
    out = shell(f"ip -4 addr show dev {dev}")
    found = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/", out)
    return found.group(1) if found else GUEST


def main():
    adb("root")
    adb("wait-for-device")
    time.sleep(3)
    whoami = shell("id -u").strip()
    log(f"shell uid {whoami}")
    if whoami != "0":
        log("no root on this emulator; the shaper cannot be measured")
        sys.exit(1)
    version = shell("/system/bin/tc -V").strip() or "(no tc)"
    log(f"tc: {version}")
    global DEV, GUEST
    DEV = device()
    GUEST = guest_address(DEV)
    log(f"the emulator sends by {DEV}, its address is {GUEST}")
    # The scripts are the app's own output; only the interface name is the emulator's rather than a phone's.
    for name in ("down", "up"):
        script = open(f"out/shaper/{name}.sh").read().replace("'eth0'", f"'{DEV}'")
        if name == "up":
            script = script.replace(GUEST_SCRIPT, GUEST)
        open(f"/tmp/shaper-{name}.sh", "w").write(script)
        push(f"/tmp/shaper-{name}.sh", f"/data/local/tmp/shaper-{name}.sh")

    # 1. nothing shaped: the whole line, which is what an unlimited device keeps.
    shell(f"/system/bin/tc qdisc del dev {DEV} root 2>/dev/null")
    baseline = measure("no shaper")

    # 2. download: what the client receives, queued on the interface the client is on.
    shell("sh /data/local/tmp/shaper-down.sh")
    classes = shell(f"/system/bin/tc class show dev {DEV}")
    log(classes.strip())
    log(shell(f"/system/bin/tc filter show dev {DEV}").strip())
    if "7a01:16" not in classes:
        log("the download class was not installed")
        sys.exit(1)
    down = measure("download limited to 500 kB/s")
    down_classes, down_queues = class_stats()
    log(f"download classes: {down_classes}, queues: {down_queues} dropped")

    # 3. upload: what the client sends, queued where it leaves for the internet. The emulator's own traffic is not
    # forwarded, so it never passes PREROUTING; the app's mark is applied from OUTPUT here to reach the same class.
    shell(f"/system/bin/tc qdisc del dev {DEV} root 2>/dev/null")
    shell("iptables -t mangle -F routify_lim_in 2>/dev/null")
    shell("sh /data/local/tmp/shaper-up.sh")
    shell(f"iptables -t mangle -A OUTPUT -s {GUEST} -j MARK --set-xmark 0x00200000/0x0fe00000")
    classes = shell(f"/system/bin/tc class show dev {DEV}")
    if "7a02:16" not in classes:
        log("the upload class was not installed")
        sys.exit(1)
    up = measure("upload limited to 500 kB/s")
    up_classes, up_queues = class_stats()
    log(f"upload classes: {up_classes}, queues: {up_queues} dropped")
    shell(f"iptables -t mangle -D OUTPUT -s {GUEST} -j MARK --set-xmark 0x00200000/0x0fe00000")
    shell(f"/system/bin/tc qdisc del dev {DEV} root 2>/dev/null")

    ok = True
    ok &= check("download", down, TOLERANCE_LOW, TOLERANCE_HIGH)
    ok &= check("upload", up, TOLERANCE_LOW, TOLERANCE_HIGH)
    # The emulator's own link varies between runs (1.4 to 5 MB/s), so the comparison is against the shaped rate:
    # an unlimited device must get well over what a limited one gets, not some fixed number.
    unlimited_ok = baseline > 2.5 * LIMIT and baseline > 2.5 * max(down, up)
    log(f"an unlimited device keeps the line: {'ok' if unlimited_ok else 'WRONG'} ({baseline:.0f} kB/s)")
    ok &= unlimited_ok
    # The class itself must not throw anything away: a limited device retransmitting is what the queueing replaced.
    for name, classes in (("download", down_classes), ("upload", up_classes)):
        dropped = classes.get("7a01:16" if name == "download" else "7a02:16", 0)
        held = dropped == 0
        log(f"the {name} class dropped {dropped} packets: {'ok' if held else 'WRONG'}")
        ok &= held

    with open("report-shape.txt", "w") as f:
        f.write("\n".join(report) + "\n")
    if not ok:
        log("the shaper did not hold the speed")
        sys.exit(1)


if __name__ == "__main__":
    main()
