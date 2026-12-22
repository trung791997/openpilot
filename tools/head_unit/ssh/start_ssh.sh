#!/system/bin/sh
# Start key-only Dropbear SSH server on the 2019 Civic HU (Android 4.2.2) or emulator.
# Copies authorized_keys to /dev/hu_ssh (root-owned parent chain required by Dropbear).
# Kill switch: touch /data/local/tmp/waa_no_ssh
DIR="${SSH_DIR:-/data/local/tmp/ssh}"
RUN_DIR="${SSH_RUN_DIR:-/dev/hu_ssh}"
BIN="$DIR/dropbearmulti"
KEY="$DIR/ed25519_host_key"
AUTH="$DIR/authorized_keys"
PID="$RUN_DIR/dropbear.pid"
PORT="${SSH_PORT:-2222}"

[ -f /data/local/tmp/waa_no_ssh ] && { echo "ssh disabled (waa_no_ssh)"; exit 0; }
[ -x "$BIN" ] || { echo "missing $BIN"; exit 1; }
[ -f "$AUTH" ] || { echo "missing $AUTH"; exit 1; }

mkdir -p "$DIR" "$RUN_DIR"
chmod 700 "$DIR" "$RUN_DIR"
cp "$AUTH" "$RUN_DIR/authorized_keys"
chmod 600 "$RUN_DIR/authorized_keys"

if [ ! -f "$KEY" ]; then
  "$BIN" dropbearkey -t ed25519 -f "$KEY" || exit 1
fi

if [ -f "$PID" ] && kill -0 "$(cat "$PID")" 2>/dev/null; then
  echo "dropbear already running (pid $(cat "$PID"))"
  exit 0
fi

# -s disable password logins, -g disable password root logins, -e pass environment
"$BIN" dropbear -s -g -e -r "$KEY" -D "$RUN_DIR" -p "$PORT" -P "$PID" </dev/null >/dev/null 2>&1
sleep 1
echo "dropbear started on port $PORT (pid $(cat "$PID" 2>/dev/null))"
