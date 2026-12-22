#!/bin/bash
# Stages proprietary Dolby blobs (never committed to git) into ./blobs/
# from Reiryuki's Dolby-Atmos-Material-Design-Magisk-Module repository.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p blobs

if [ -f /tmp/dolby_inspect/dolby/system/vendor/lib/soundfx/libdlbatmos.so ] \
   && [ -f /tmp/dolby_inspect/dolby/system/priv-app/Atmos/Atmos.apk ]; then
  cp /tmp/dolby_inspect/dolby/system/vendor/lib/soundfx/libdlbatmos.so blobs/libdlbatmos.so
  cp /tmp/dolby_inspect/dolby/system/priv-app/Atmos/Atmos.apk blobs/Atmos.apk
else
  TMP=$(mktemp -d)
  trap 'rm -rf "$TMP"' EXIT
  git clone --depth 1 https://github.com/reiryuki/Dolby-Atmos-Material-Design-Magisk-Module.git "$TMP/dolby"
  cp "$TMP/dolby/system/vendor/lib/soundfx/libdlbatmos.so" blobs/libdlbatmos.so
  cp "$TMP/dolby/system/priv-app/Atmos/Atmos.apk" blobs/Atmos.apk
fi
ls -lh blobs/
