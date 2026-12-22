#!/bin/sh
# Build a single slim, stripped Tailscale combined binary (tailscaled + tailscale CLI via argv[0] symlink)
# for the 2019 Civic HU (ARMv7 Cortex-A9, Android 4.2.2 / Linux 3.1.10+) and freddy36 emulator (ARM64).
# Uses Go's -ldflags="-s -w" (do NOT run external llvm-strip on Go ELF binaries).
set -eu

TS_VER="${TS_VER:-v1.106.7}"
W="${BUILD_DIR:-/tmp/hu_ssh_build}"
SRC="$W/src/tailscale"
mkdir -p "$W/src"

if [ ! -d "$SRC/.git" ]; then
  echo "=== Cloning tailscale $TS_VER ==="
  git clone --depth 1 --branch "$TS_VER" https://github.com/tailscale/tailscale.git "$SRC"
else
  CUR_TAG="$(git -C "$SRC" describe --tags --exact-match 2>/dev/null || true)"
  if [ "$CUR_TAG" != "$TS_VER" ]; then
    echo "=== Updating tailscale checkout ($CUR_TAG -> $TS_VER) ==="
    git -C "$SRC" fetch --depth 1 origin "refs/tags/$TS_VER:refs/tags/$TS_VER"
    git -C "$SRC" checkout -f "$TS_VER"
  fi
fi

# KEEP: netstack (userspace networking + TCP forward to 127.0.0.1:2222),
#       outboundproxy, bakedroots (Android 4.2.2 has 2013 CA certs),
#       dns, nattraversal, portmapper, udptransport.
TS_TAGS="ts_include_cli,ts_omit_acme,ts_omit_ace,ts_omit_advertiseexitnode,ts_omit_advertiseroutes,ts_omit_appconnectors,ts_omit_aws,ts_omit_bird,ts_omit_c2n,ts_omit_captiveportal,ts_omit_capture,ts_omit_cliconndiag,ts_omit_clientmetrics,ts_omit_clientupdate,ts_omit_cloud,ts_omit_colorable,ts_omit_completion,ts_omit_dbus,ts_omit_debug,ts_omit_desktop_sessions,ts_omit_doctor,ts_omit_drive,ts_omit_flashappliance,ts_omit_gro,ts_omit_iptables,ts_omit_kube,ts_omit_linuxdnsfight,ts_omit_logtail,ts_omit_netlog,ts_omit_networkmanager,ts_omit_osrouter,ts_omit_portlist,ts_omit_posture,ts_omit_qrcodes,ts_omit_relayserver,ts_omit_resolved,ts_omit_runtimemetrics,ts_omit_sdnotify,ts_omit_serve,ts_omit_ssh,ts_omit_synology,ts_omit_syslog,ts_omit_syspolicy,ts_omit_systray,ts_omit_taildrop,ts_omit_tailnetlock,ts_omit_tap,ts_omit_tpm,ts_omit_useexitnode,ts_omit_usermetrics,ts_omit_wakeonlan,ts_omit_webbrowser,ts_omit_webclient"

build_arch() {
  LABEL="$1"
  GOARCH_VAL="$2"
  GOARM_VAL="$3"
  OUT="$W/tailscale-combined-$LABEL"
  echo "=== Building slim tailscale-combined-$LABEL ($TS_VER) ==="
  (
    cd "$SRC"
    if [ -n "$GOARM_VAL" ]; then
      GOOS=linux GOARCH="$GOARCH_VAL" GOARM="$GOARM_VAL" CGO_ENABLED=0 \
        go build -trimpath -ldflags="-s -w" -tags "$TS_TAGS" -o "$OUT" ./cmd/tailscaled
    else
      GOOS=linux GOARCH="$GOARCH_VAL" CGO_ENABLED=0 \
        go build -trimpath -ldflags="-s -w" -tags "$TS_TAGS" -o "$OUT" ./cmd/tailscaled
    fi
  )
  ls -lh "$OUT"
  file "$OUT"
}

build_arch armv7 arm 7
build_arch arm64 arm64 ""
