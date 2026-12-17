#!/bin/bash
# Starts a local test server (the same Xray binary taken from the APK, x86_64 build runs on the runner)
# so Connect can succeed, plus a local web server the tunnel can reach, then runs the emulator test.
set -x
mkdir -p /tmp/srv && cd /tmp/srv && unzip -q -o /tmp/test.apk 'lib/x86_64/libxray.so' && chmod +x lib/x86_64/libxray.so
# The tunnel reaches this server through the engine's freedom outbound, which blocks loopback by default.
cat > /tmp/srv/server.json <<'JS'
{"log":{"loglevel":"warning"},"inbounds":[{"port":10452,"listen":"0.0.0.0","protocol":"vless","settings":{"clients":[{"id":"11111111-2222-3333-4444-555555555555"}],"decryption":"none"},"streamSettings":{"network":"tcp","security":"none"}}],"outbounds":[{"protocol":"freedom","settings":{"domainStrategy":"AsIs","finalRules":[{"action":"allow"}]}}]}
JS
head -c 3000000 /dev/urandom > /tmp/srv/big.bin
echo "routify small page" > /tmp/srv/small.txt
cd /tmp/srv && python3 -m http.server 8000 --bind 127.0.0.1 > /tmp/srv/web.out 2>&1 &
/tmp/srv/lib/x86_64/libxray.so run -c /tmp/srv/server.json > /tmp/srv/server.out 2>&1 &
# Shape only the traffic to the test server, so the link behaves like a phone's mobile link during the test
# while adb keeps its full speed. Best effort: the test still runs on a runner that refuses tc.
sudo tc qdisc del dev lo root 2>/dev/null
# Loopback carries 64 KB packets (GSO) by default, which a rate limiter counts as one packet and then
# cannot pace; 1500 bytes makes the shaped link behave like a real one.
sudo ip link set dev lo mtu 1500
sudo tc qdisc add dev lo root handle 1: prio 2>/dev/null
sudo tc qdisc add dev lo parent 1:3 handle 30: tbf rate 5mbit burst 32kbit latency 400ms 2>/dev/null
sudo tc filter add dev lo parent 1:0 protocol ip prio 1 u32 match ip dport 10452 0xffff flowid 1:3 2>/dev/null
sudo tc filter add dev lo parent 1:0 protocol ip prio 1 u32 match ip sport 10452 0xffff flowid 1:3 2>/dev/null
tc qdisc show dev lo
sleep 2
cd "$GITHUB_WORKSPACE"
python3 .github/ci/abi-test.py
rc=$?
# Leave nothing behind that could hold this step open.
adb forward --remove-all >/dev/null 2>&1
pkill -f 'http.server 8000' 2>/dev/null
pkill -f 'libxray.so run' 2>/dev/null
sudo tc qdisc del dev lo root 2>/dev/null
sudo ip link set dev lo mtu 65536
exit $rc
