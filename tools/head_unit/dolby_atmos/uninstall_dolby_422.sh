#!/system/bin/sh
# Clean uninstaller for Dolby Atmos + Rust API 2.0 bridge + Dolby Cielo UI (Android 4.2.2 mksh).
set -e
cleanup() {
  sync
  mount -o remount,ro /system 2>/dev/null || true
}
trap cleanup EXIT

mount -o remount,rw /system

for CFG in /system/etc/audio_effects.conf /vendor/etc/audio_effects.conf; do
  if [ -f "${CFG}.dolby_bak" ]; then
    cp "${CFG}.dolby_bak" "${CFG}.new"
    chown 0:0 "${CFG}.new" 2>/dev/null || true
    chmod 644 "${CFG}.new"
    mv "${CFG}.new" "$CFG"
    rm -f "${CFG}.dolby_bak"
    echo "Restored $CFG from .dolby_bak"
  fi
done

rm -f /system/lib/libstdcda.so
rm -f /system/lib/soundfx/libdlbatmos.so
rm -f /system/lib/soundfx/libdlbatmos_v2.so
rm -f /system/etc/dlb-default.xml
rm -f /system/app/Atmos.apk
rm -f /system/app/DolbyCielo.apk

echo "DOLBY_CIELO_UNINSTALLED_OK (reboot HU to reload mediaserver)"
