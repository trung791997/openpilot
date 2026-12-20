#!/usr/bin/env bash
# Instant-on-boot Civic 1.F1A3.79 RAM-only CPU overclock + voltage watchdog (1.4 GHz @ 1170 mV).
# Runs from /data/hu_oc.sh (continue.sh) or $OPENPILOT/scripts/civic_hu_oc/hu_oc.sh (launch_chffrplus.sh).
# Off switch: touch /data/hu_oc_off (comma) or /data/local/tmp/waa_no_oc (HU).
HU=192.168.77.1:5555
KHZ=1400000
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ -x "$SCRIPT_DIR/rg_oc" ] && [ -x "$SCRIPT_DIR/oc.sh" ]; then
  BIN_DIR="$SCRIPT_DIR"
else
  BIN_DIR=/data/hu_oc
fi
REMOTE_DIR=/data/local/tmp/civic-oc
LAST=""
APTRY=0

while true; do
  if [ -e /data/hu_oc_off ]; then
    sleep 15
    continue
  fi

  # Ensure comma is connected to hu-ap (try immediately on boot, then at most every 60 s when not yet applied)
  if ! nmcli -t -f NAME con show --active 2>/dev/null | grep -qx hu-ap; then
    now=$(date +%s)
    if [ "$APTRY" -eq 0 ] || { [ "$(cat /data/params/d/IsOffroad 2>/dev/null)" = 0 ] && [ $((now - APTRY)) -ge 60 ]; }; then
      APTRY=$now
      timeout 25 nmcli con up hu-ap >/dev/null 2>&1 || true
    fi
    sleep 2
    continue
  fi

  if ! timeout 5 adb connect $HU >/dev/null 2>&1; then
    sleep 2
    continue
  fi

  st=$(timeout 10 adb -s $HU shell "cat /proc/sys/kernel/random/boot_id; su -c 'cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq 2>/dev/null || echo 0'; [ -e /data/local/tmp/waa_no_oc ] && echo off" 2>/dev/null | tr -d '\r')
  if [ -z "$st" ]; then
    adb disconnect $HU >/dev/null 2>&1
    sleep 2
    continue
  fi

  boot=$(sed -n 1p <<<"$st")
  cur=$(sed -n 2p <<<"$st")
  if [ -z "$boot" ]; then
    sleep 2
    continue
  fi

  if [ "$boot" = "$LAST" ]; then
    sleep 15
    continue
  fi

  if grep -q '^off$' <<<"$st"; then
    LAST=$boot
    sleep 15
    continue
  fi

  if [ "$cur" = "900000" ]; then
    local_sz=$(stat -c%s "$BIN_DIR/rg_oc" 2>/dev/null || echo 0)
    rem_sz=$(timeout 8 adb -s $HU shell "stat -c%s $REMOTE_DIR/rg_oc 2>/dev/null || busybox stat -c%s $REMOTE_DIR/rg_oc 2>/dev/null || echo 0" 2>/dev/null | tr -d '\r')
    if [ "$rem_sz" != "$local_sz" ] || [ "$local_sz" = "0" ]; then
      timeout 10 adb -s $HU shell "mkdir -p $REMOTE_DIR; su -c 'mkdir -p /dev/rg'" >/dev/null 2>&1 || { sleep 2; continue; }
      timeout 15 adb -s $HU push "$BIN_DIR/rg_oc" "$REMOTE_DIR/rg_oc" >/dev/null 2>&1 || { sleep 2; continue; }
      timeout 15 adb -s $HU push "$BIN_DIR/oc.sh" "$REMOTE_DIR/oc.sh" >/dev/null 2>&1 || { sleep 2; continue; }
      timeout 8 adb -s $HU shell "chmod 755 $REMOTE_DIR/rg_oc $REMOTE_DIR/oc.sh" >/dev/null 2>&1 || { sleep 2; continue; }
    else
      timeout 8 adb -s $HU shell "su -c 'mkdir -p /dev/rg'" >/dev/null 2>&1 || { sleep 2; continue; }
    fi
    out=$(timeout 15 adb -s $HU shell "su -c '$REMOTE_DIR/oc.sh start $KHZ'" 2>&1 | tr -d '\r')
    rc=$?
    echo "$(date) hu boot $boot start $KHZ rc=$rc: $out" >> /data/hu_oc.log
    if [ "$rc" -eq 0 ]; then
      LAST=$boot
      sleep 15
    else
      # HU may still be mid-boot; retry quickly
      sleep 2
    fi
  else
    # Already overclocked (or manual setting)
    LAST=$boot
    sleep 15
  fi
done
