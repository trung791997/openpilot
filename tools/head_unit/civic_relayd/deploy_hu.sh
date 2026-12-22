#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL=""
TUNE_HU=0
PERF_HU=0
for arg in "$@"; do
  case "$arg" in
    --tune-hu) TUNE_HU=1 ;;
    --perf) PERF_HU=1 ;;
    *) SERIAL="$arg" ;;
  esac
done
ADB_ARGS=()
[ -n "$SERIAL" ] && ADB_ARGS=(-s "$SERIAL")

if [ "$PERF_HU" = "1" ]; then
  echo "=== Capturing aaroad GL parts & GC profiler lines from Civic HU ==="
  "$ADB" "${ADB_ARGS[@]}" logcat -d | grep -E "aaroad: (gl parts|gpu roads|opaque GL|FreeView|GlCull)" | tail -n 25 || true
  exit 0
fi

if [ ! -x out/civic-relayd-armv7 ]; then
  ./build.sh
fi

echo "=== Deploying civic-relayd-armv7 to Civic HU ==="
# Push to .new first, then stop + mv to avoid ETXTBSY ("Text file busy") on re-deploy.
"$ADB" "${ADB_ARGS[@]}" push out/civic-relayd-armv7 /data/local/tmp/civic-relayd.new
"$ADB" "${ADB_ARGS[@]}" shell "chmod 755 /data/local/tmp/civic-relayd.new && (pkill -x civic-relayd 2>/dev/null || killall civic-relayd 2>/dev/null || true) && mv /data/local/tmp/civic-relayd.new /data/local/tmp/civic-relayd"
# Run at lower priority (nice -n 5 when available) so mediaserver audio DSP and GLES2 UI always preempt network relays.
# Avoid nohup (missing on stock Android 4.2.2 toolbox) and close stdin/stdout/stderr so adb shell returns immediately.
"$ADB" "${ADB_ARGS[@]}" shell "( (nice -n 5 /data/local/tmp/civic-relayd --cstream 192.168.77.1:5290 --feed 47312 --health 127.0.0.1:18777 || /data/local/tmp/civic-relayd --cstream 192.168.77.1:5290 --feed 47312 --health 127.0.0.1:18777) </dev/null >/data/local/tmp/civic-relayd.log 2>&1 &)"
sleep 1

if [ "$TUNE_HU" = "1" ]; then
  echo "=== Applying RAM-only audio/snappiness tuning (zero /system writes) ==="
  "$ADB" "${ADB_ARGS[@]}" shell "setprop af.resampler.quality 4 2>/dev/null || true; echo 'resampler='$(getprop af.resampler.quality); head -n 3 /proc/meminfo"
fi

trap '"$ADB" "${ADB_ARGS[@]}" forward --remove tcp:18777 >/dev/null 2>&1 || true' EXIT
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
echo "civic-relayd deployed and healthy."
