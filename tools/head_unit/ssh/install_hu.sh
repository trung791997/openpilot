#!/bin/sh
# Zero-/system-write installer for Dropbear SSH + slim single-binary Tailscale
# on the 2019 Honda Civic HU (ARMv7, Android 4.2.2) via ADB.
#
# Usage:
#   HU_SERIAL=<ip:5555> bash tools/head_unit/ssh/install_hu.sh [--with-apks] [--no-tailscale] [--force-arch]
#   bash tools/head_unit/ssh/install_hu.sh <ip:5555> [--with-apks] [--no-tailscale] [--force-arch]
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
REPO_HU=$(cd "$HERE/.." && pwd)
BUILD_DIR="${BUILD_DIR:-/tmp/hu_ssh_build}"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
if [ ! -x "$ADB" ]; then
  ADB=$(command -v adb || true)
fi
[ -n "$ADB" ] && [ -x "$ADB" ] || { echo "ERROR: adb not found" >&2; exit 1; }

SERIAL="${HU_SERIAL:-}"
WITH_APKS=0
WITH_TS=1
FORCE_ARCH=0

for arg in "$@"; do
  case "$arg" in
    --with-apks) WITH_APKS=1 ;;
    --no-tailscale) WITH_TS=0 ;;
    --force-arch) FORCE_ARCH=1 ;;
    -h|--help)
      sed -n '2,8p' "$0"
      exit 0
      ;;
    -*)
      echo "ERROR: unknown option: $arg" >&2
      exit 1
      ;;
    *)
      if [ -z "$SERIAL" ]; then
        SERIAL="$arg"
      else
        echo "ERROR: unexpected argument: $arg" >&2
        exit 1
      fi
      ;;
  esac
done

# Auto-detect only if exactly one non-blocked device is attached.
if [ -z "$SERIAL" ]; then
  CANDS=$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}' | grep -vE '^(RFCN90QFDEX|100\.86\.34\.56:5555)$' || true)
  COUNT=$(printf '%s\n' "$CANDS" | sed '/^$/d' | wc -l | tr -d ' ')
  if [ "$COUNT" -ne 1 ]; then
    echo "ERROR: specify HU_SERIAL=<ip:5555> (found $COUNT non-phone ADB device(s))" >&2
    "$ADB" devices -l >&2
    exit 1
  fi
  SERIAL="$CANDS"
fi

# Hard safety guard against touching personal test phones.
case "$SERIAL" in
  RFCN90QFDEX|100.86.34.56:5555)
    echo "ERROR: refusing to target personal phone serial '$SERIAL'" >&2
    exit 1
    ;;
esac

MODEL=$("$ADB" -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
case "$MODEL" in
  SM_G781U|SM-G781U|SM_S928U1|SM-S928U1)
    echo "ERROR: refusing to target phone model '$MODEL' ($SERIAL)" >&2
    exit 1
    ;;
esac

ABI=$("$ADB" -s "$SERIAL" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')
echo "Target: $SERIAL  model=${MODEL:-unknown}  abi=${ABI:-unknown}"
if [ "$FORCE_ARCH" -eq 0 ]; then
  case "$ABI" in
    armeabi-v7*) ;;
    *)
      echo "ERROR: expected armeabi-v7* ABI for Civic HU, got '$ABI' (use --force-arch to override)" >&2
      exit 1
      ;;
  esac
fi

SU_BIN=""
for cand in /system/xbin/su /system/bin/su su; do
  if "$ADB" -s "$SERIAL" shell "$cand -c 'id'" 2>/dev/null | grep -q 'uid=0'; then
    SU_BIN="$cand"
    break
  fi
done
[ -n "$SU_BIN" ] || { echo "ERROR: root su binary not found on $SERIAL" >&2; exit 1; }
echo "Root su: $SU_BIN"

DROPBEAR_BIN="$BUILD_DIR/dropbearmulti-armv7"
TS_BIN="$BUILD_DIR/tailscale-combined-armv7"
[ -f "$DROPBEAR_BIN" ] || { echo "ERROR: missing $DROPBEAR_BIN (run $HERE/build.sh first)" >&2; exit 1; }
if [ "$WITH_TS" -eq 1 ] && [ ! -f "$TS_BIN" ]; then
  echo "ERROR: missing $TS_BIN (run $HERE/build_tailscale.sh first)" >&2
  exit 1
fi

KEY_PATH="${SSH_KEY:-$HOME/.ssh/civic_hu_ed25519}"
if [ -n "${PUBKEY:-}" ]; then
  PUBKEY_FILE="$PUBKEY"
else
  if [ ! -f "$KEY_PATH.pub" ]; then
    echo "Generating dedicated SSH keypair: $KEY_PATH"
    mkdir -p "$(dirname "$KEY_PATH")"
    ssh-keygen -t ed25519 -N "" -C "civic-hu" -f "$KEY_PATH" >/dev/null
  fi
  PUBKEY_FILE="$KEY_PATH.pub"
fi
[ -f "$PUBKEY_FILE" ] || { echo "ERROR: missing public key file $PUBKEY_FILE" >&2; exit 1; }

echo "=== Installing Dropbear SSH to /data/local/tmp/ssh ==="
"$ADB" -s "$SERIAL" shell "mkdir -p /data/local/tmp/ssh && chmod 755 /data/local/tmp/ssh"
"$ADB" -s "$SERIAL" push "$DROPBEAR_BIN" /data/local/tmp/ssh/dropbearmulti
"$ADB" -s "$SERIAL" push "$HERE/start_ssh.sh" /data/local/tmp/ssh/start_ssh.sh
"$ADB" -s "$SERIAL" push "$PUBKEY_FILE" /data/local/tmp/ssh/authorized_keys
"$ADB" -s "$SERIAL" shell "chmod 755 /data/local/tmp/ssh/dropbearmulti /data/local/tmp/ssh/start_ssh.sh && chmod 600 /data/local/tmp/ssh/authorized_keys"
"$ADB" -s "$SERIAL" shell "$SU_BIN -c 'sh /data/local/tmp/ssh/start_ssh.sh'"

if [ "$WITH_TS" -eq 1 ]; then
  echo "=== Installing slim Tailscale to /data/local/tmp/ts ==="
  "$ADB" -s "$SERIAL" shell "mkdir -p /data/local/tmp/ts && chmod 755 /data/local/tmp/ts"
  "$ADB" -s "$SERIAL" push "$TS_BIN" /data/local/tmp/ts/tailscale-combined
  "$ADB" -s "$SERIAL" push "$HERE/start_tailscale.sh" /data/local/tmp/ts/start_tailscale.sh
  "$ADB" -s "$SERIAL" shell "chmod 755 /data/local/tmp/ts/tailscale-combined /data/local/tmp/ts/start_tailscale.sh && rm -f /data/local/tmp/ts/tailscaled /data/local/tmp/ts/tailscale && ln -s tailscale-combined /data/local/tmp/ts/tailscaled && ln -s tailscale-combined /data/local/tmp/ts/tailscale"
  "$ADB" -s "$SERIAL" shell "$SU_BIN -c 'sh /data/local/tmp/ts/start_tailscale.sh'"

  # Wait up to 6s for tailscaled control socket
  I=0
  while [ "$I" -lt 6 ]; do
    if "$ADB" -s "$SERIAL" shell "[ -S /data/local/tmp/ts/tailscaled.sock ] && echo OK" 2>/dev/null | grep -q OK; then
      break
    fi
    sleep 1
    I=$((I + 1))
  done

  echo "=== Tailscale status ==="
  TS_STATUS=$("$ADB" -s "$SERIAL" shell "$SU_BIN -c '/data/local/tmp/ts/tailscale --socket=/data/local/tmp/ts/tailscaled.sock status'" 2>&1 | tr -d '\r' || true)
  echo "$TS_STATUS"
  if printf '%s' "$TS_STATUS" | grep -qiE 'Logged out|NeedsLogin|failed to connect|stopped'; then
    echo "=== Starting tailscale up (authorize URL below) ==="
    "$ADB" -s "$SERIAL" shell "$SU_BIN -c '/data/local/tmp/ts/tailscale --socket=/data/local/tmp/ts/tailscaled.sock up --hostname=civic-hu --timeout=8s'" 2>&1 | tr -d '\r' || true
  fi
fi

if [ "$WITH_APKS" -eq 1 ]; then
  echo "=== Installing updated APKs (waabridge + aaroad) ==="
  for apk in "$REPO_HU/waa_bridge/out/waabridge.apk" "$REPO_HU/aaroad/out/aaroad.apk"; do
    if [ -f "$apk" ]; then
      echo "Installing $apk"
      "$ADB" -s "$SERIAL" install -r "$apk"
    else
      echo "WARN: APK not found: $apk" >&2
    fi
  done
fi

echo "=== Done (zero /system writes) ==="
echo "SSH helper: HU_HOST=<hu-ip-or-civic-hu> bash tools/head_unit/ssh/sshadb.sh shell"
