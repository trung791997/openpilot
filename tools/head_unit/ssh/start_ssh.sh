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
# Keep $DIR traversable (755) so unprivileged WaaService can detect start_ssh.sh on boot;
# secret keys stay 600 and $RUN_DIR (/dev/hu_ssh) stays 700 root:root for Dropbear's check.
chmod 755 "$DIR"
chmod 700 "$RUN_DIR"
cp "$AUTH" "$RUN_DIR/authorized_keys"
chmod 600 "$RUN_DIR/authorized_keys"

if [ ! -f "$KEY" ]; then
  "$BIN" dropbearkey -t ed25519 -f "$KEY" || exit 1
fi

if [ -f "$PID" ] && kill -0 "$(cat "$PID")" 2>/dev/null; then
  echo "dropbear already running (pid $(cat "$PID"))"
  exit 0
fi

# -F foreground inside HUP-ignored subshell so Dropbear reliably survives su -c exit.
# -s disable password logins, -g disable password root logins, -e pass environment.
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
  exec $NOHUP "$BIN" dropbear -F -s -g -e -r "$KEY" -D "$RUN_DIR" -p "$PORT" -P "$PID"
) >"$DIR/dropbear.log" 2>&1 </dev/null &
echo $! > "$PID"
sleep 1
echo "dropbear started on port $PORT (pid $(cat "$PID" 2>/dev/null))"
