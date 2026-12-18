#!/bin/bash
# Measures the tunnel's speed with multiplexing on and off. The link to the test server is shaped to 5 Mbit/s with
# 30 ms each way, so one TCP connection behaves like one on a phone network instead of a loopback.
set -x
mkdir -p /tmp/srv && cd /tmp/srv && unzip -q -o /tmp/test.apk 'lib/x86_64/libxray.so' && chmod +x lib/x86_64/libxray.so
cat > /tmp/srv/server.json <<'JS'
{"log":{"loglevel":"warning"},"inbounds":[{"port":10452,"listen":"0.0.0.0","protocol":"vless","settings":{"clients":[{"id":"11111111-2222-3333-4444-555555555555"}],"decryption":"none"},"streamSettings":{"network":"tcp","security":"none"}}],"outbounds":[{"protocol":"freedom","settings":{"domainStrategy":"AsIs","finalRules":[{"action":"allow"}]}}]}
JS
head -c 3000000 /dev/urandom > /tmp/srv/big.bin
echo "routify small page" > /tmp/srv/small.txt
cd /tmp/srv && python3 -m http.server 8000 --bind 127.0.0.1 > /tmp/srv/web.out 2>&1 &
/tmp/srv/lib/x86_64/libxray.so run -c /tmp/srv/server.json > /tmp/srv/server.out 2>&1 &
sudo tc qdisc del dev lo root 2>/dev/null
sudo ip link set dev lo mtu 1500
sudo tc qdisc add dev lo root handle 1: prio 2 2>/dev/null
sudo tc qdisc add dev lo parent 1:3 handle 30: tbf rate 5mbit burst 32kbit latency 400ms 2>/dev/null
# 30 ms each way: about the round trip of a phone network, which is what makes one TCP connection the bottleneck.
sudo tc qdisc add dev lo parent 30: handle 40: netem delay 30ms 2>/dev/null
sudo tc filter add dev lo parent 1:0 protocol ip prio 1 u32 match ip dport 10452 0xffff flowid 1:3 2>/dev/null
sudo tc filter add dev lo parent 1:0 protocol ip prio 1 u32 match ip sport 10452 0xffff flowid 1:3 2>/dev/null
tc qdisc show dev lo
sleep 2
cd "$GITHUB_WORKSPACE"
python3 .github/ci/bench.py
rc=$?
adb forward --remove-all >/dev/null 2>&1
pkill -f 'http.server 8000' 2>/dev/null
pkill -f 'libxray.so run' 2>/dev/null
sudo tc qdisc del dev lo root 2>/dev/null
sudo ip link set dev lo mtu 65536
exit $rc
