#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
ADB_ARGS=()
[ -n "$SERIAL" ] && ADB_ARGS=(-s "$SERIAL")

if [ ! -x out/civic-relayd-armv7 ]; then
  ./build.sh
fi

echo "=== Deploying civic-relayd-armv7 to Civic HU ==="
"$ADB" "${ADB_ARGS[@]}" push out/civic-relayd-armv7 /data/local/tmp/civic-relayd
"$ADB" "${ADB_ARGS[@]}" shell "chmod 755 /data/local/tmp/civic-relayd"
"$ADB" "${ADB_ARGS[@]}" shell "pkill -x civic-relayd 2>/dev/null || killall civic-relayd 2>/dev/null || true"
"$ADB" "${ADB_ARGS[@]}" shell "nohup /data/local/tmp/civic-relayd --cstream 192.168.77.1:5290 --feed 47312 --health 127.0.0.1:18777 >/data/local/tmp/civic-relayd.log 2>&1 &"
sleep 1

"$ADB" "${ADB_ARGS[@]}" forward tcp:18777 tcp:18777 >/dev/null
python3 - << 'PYEOF'
import socket
s = socket.create_connection(("127.0.0.1", 18777), timeout=3)
s.sendall(b"GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n")
resp = s.recv(4096).decode()
s.close()
print(resp.strip())
assert "200 OK" in resp and "daemon=civic-relayd-rust" in resp, "health check failed"
PYEOF
"$ADB" "${ADB_ARGS[@]}" forward --remove tcp:18777 >/dev/null || true
echo "civic-relayd deployed and healthy."
