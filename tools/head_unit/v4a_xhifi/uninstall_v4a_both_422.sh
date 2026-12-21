#!/system/bin/sh
set -e
cleanup() {
  sync
  mount -o remount,ro /system 2>/dev/null || true
}
trap cleanup EXIT
mount -o remount,rw /system
rm -f /system/lib/soundfx/libv4a_xhifi_ics.so /system/lib/soundfx/libv4a_fx_ics.so /system/lib/libV4AJniUtils.so
rm -f /system/app/ViPER4AndroidXHiFi.apk /system/app/ViPER4Android_FX_v2505.apk
for CFG in /system/etc/audio_effects.conf /vendor/etc/audio_effects.conf; do
  if [ -f "${CFG}.v4a_bak" ]; then
    cp "${CFG}.v4a_bak" "${CFG}.rest"
    chown 0:0 "${CFG}.rest" 2>/dev/null || true
    chmod 644 "${CFG}.rest"
    mv "${CFG}.rest" "$CFG"
    echo "Restored $CFG"
  fi
done
echo "V4A_BOTH_REMOVED_OK"
