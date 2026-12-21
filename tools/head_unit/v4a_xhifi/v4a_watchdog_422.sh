#!/system/bin/sh
# Android 4.2.2 (MY16ADA) OOM-killer protector & service watchdog for V4A FX + XHiFi
# Ported from programminghoch10/ViPER4AndroidRepackaged ("Keep the vibes alive")
# Avoids pidof, grep -q, awk, and head/tail for Android 4.2.2 toolbox compatibility.

PKGS="com.audlabs.viperfx com.vipercn.viper4android.xhifi"

find_pid() {
  TARGET="$1"
  ps | while read USER PID PPID VSIZE RSS WCHAN PC S NAME; do
    if [ "$NAME" = "$TARGET" ]; then
      echo "$PID"
      break
    fi
  done
}

# Wait until Android boot completes
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 5
done
sleep 30

while true; do
  for PKG in $PKGS; do
    PID="$(find_pid "$PKG")"
    if [ -z "$PID" ]; then
      am broadcast -a android.intent.action.BOOT_COMPLETED -p "$PKG" >/dev/null 2>&1 || true
    else
      if [ -w "/proc/$PID/oom_score_adj" ]; then
        echo -1000 > "/proc/$PID/oom_score_adj" 2>/dev/null || true
      fi
      if [ -w "/proc/$PID/oom_adj" ]; then
        echo -17 > "/proc/$PID/oom_adj" 2>/dev/null || true
      fi
    fi
  done
  sleep 20
done
