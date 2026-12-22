#!/system/bin/sh
# Start static tailscaled in userspace-networking mode (no Android VPN UI required).
# Supports single combined binary ($DIR/tailscale-combined) via tailscaled/tailscale symlinks.
# Kill switch: touch /data/local/tmp/waa_no_tailscale
DIR="${TS_DIR:-/data/local/tmp/ts}"
COMBINED="$DIR/tailscale-combined"
BIN="$DIR/tailscaled"
STATE="$DIR/state"
SOCK="$DIR/tailscaled.sock"
LOG="$DIR/ts.log"

[ -f /data/local/tmp/waa_no_tailscale ] && { echo "tailscale disabled (waa_no_tailscale)"; exit 0; }

if [ -x "$COMBINED" ]; then
  rm -f "$DIR/tailscaled" "$DIR/tailscale"
  ln -s tailscale-combined "$DIR/tailscaled"
  ln -s tailscale-combined "$DIR/tailscale"
fi

[ -x "$BIN" ] || { echo "missing $BIN"; exit 1; }

mkdir -p "$STATE"
chmod 700 "$STATE"
export TMPDIR="$DIR"
export GOMEMLIMIT="${TS_GOMEMLIMIT:-28MiB}"
export GOGC="${TS_GOGC:-25}"

if [ -f "$DIR/tailscaled.pid" ] && kill -0 "$(cat "$DIR/tailscaled.pid")" 2>/dev/null; then
  echo "tailscaled already running (pid $(cat "$DIR/tailscaled.pid"))"
  exit 0
fi

if [ -x /system/bin/nohup ]; then
  NOHUP="/system/bin/nohup"
elif [ -x /system/xbin/nohup ]; then
  NOHUP="/system/xbin/nohup"
elif [ -x /system/xbin/busybox ]; then
  NOHUP="/system/xbin/busybox nohup"
else
  NOHUP=""
fi

(
  trap '' HUP
  exec $NOHUP "$BIN" \
    --tun=userspace-networking \
    --statedir="$STATE" \
    --socket="$SOCK" \
    --socks5-server=127.0.0.1:1055 \
    --port=0
) >"$LOG" 2>&1 </dev/null &
echo $! > "$DIR/tailscaled.pid"
echo "tailscaled started (pid $(cat "$DIR/tailscaled.pid"), sock $SOCK, GOMEMLIMIT=$GOMEMLIMIT)"
