#!/bin/bash
# Starts a local test server (the same Xray binary taken from the APK, x86_64 build runs on the runner)
# so Connect can succeed, then runs the emulator test.
set -x
mkdir -p /tmp/srv && cd /tmp/srv && unzip -q -o /tmp/test.apk 'lib/x86_64/libxray.so' && chmod +x lib/x86_64/libxray.so
cat > /tmp/srv/server.json <<'JS'
{"log":{"loglevel":"warning"},"inbounds":[{"port":10452,"listen":"0.0.0.0","protocol":"vless","settings":{"clients":[{"id":"11111111-2222-3333-4444-555555555555"}],"decryption":"none"},"streamSettings":{"network":"tcp","security":"none"}}],"outbounds":[{"protocol":"freedom"}]}
JS
/tmp/srv/lib/x86_64/libxray.so run -c /tmp/srv/server.json > /tmp/srv/server.out 2>&1 &
sleep 2
cd "$GITHUB_WORKSPACE"
python3 .github/ci/abi-test.py
