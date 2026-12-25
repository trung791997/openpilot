#!/system/bin/sh
# Persistent /system/build.prop Dalvik GC + verified libhwui.so cache + resampler tuner
# for 2019 Honda Civic HU (MY16ADA, Android 4.2.2, Tegra 3).
# Pure Android 4.2.2 mksh (no awk/sed/printf/head/tail/which/grep -q).
set -e

CFG="/system/build.prop"
BAK="${CFG}.uiboost_bak"
TMP="/data/local/tmp/build.prop.new"
MARKER="# --- Civic UI Boost ---"

cleanup() {
  rm -f "$TMP" 2>/dev/null || true
  sync
  mount -o remount,ro /system 2>/dev/null || true
}
trap cleanup EXIT

[ -f "$CFG" ] || { echo "ERROR: missing $CFG"; exit 1; }

mount -o remount,rw /system
[ -f "$BAK" ] || cp "$CFG" "$BAK"

: > "$TMP"
IN_BLOCK=0
while IFS= read -r line || [ -n "$line" ]; do
  case "$line" in
    "$MARKER")
      IN_BLOCK=1
      continue
      ;;
    "# --- End Civic UI Boost ---")
      IN_BLOCK=0
      continue
      ;;
  esac
  [ "$IN_BLOCK" = "1" ] && continue
  case "$line" in
    dalvik.vm.heapstartsize=*|\
    dalvik.vm.heapgrowthlimit=*|\
    dalvik.vm.heapminfree=*|\
    dalvik.vm.heapmaxfree=*|\
    ro.hwui.texture_cache_size=*|\
    ro.hwui.layer_cache_size=*|\
    ro.hwui.path_cache_size=*|\
    ro.hwui.shape_cache_size=*|\
    ro.hwui.drop_shadow_cache_size=*|\
    ro.hwui.gradient_cache_size=*|\
    ro.hwui.text_small_cache_width=*|\
    ro.hwui.text_small_cache_height=*|\
    ro.hwui.text_large_cache_width=*|\
    ro.hwui.text_large_cache_height=*|\
    ro.hwui.texture_cache_flush_rate=*|\
    af.resampler.quality=*)
      continue
      ;;
  esac
  print -r -- "$line" >> "$TMP"
done < "$CFG"

print -r -- "" >> "$TMP"
print -r -- "$MARKER" >> "$TMP"
print -r -- "dalvik.vm.heapstartsize=12m" >> "$TMP"
print -r -- "dalvik.vm.heapgrowthlimit=96m" >> "$TMP"
print -r -- "dalvik.vm.heapminfree=2m" >> "$TMP"
print -r -- "dalvik.vm.heapmaxfree=8m" >> "$TMP"
print -r -- "ro.hwui.texture_cache_size=48" >> "$TMP"
print -r -- "ro.hwui.layer_cache_size=32" >> "$TMP"
print -r -- "ro.hwui.path_cache_size=8" >> "$TMP"
print -r -- "ro.hwui.shape_cache_size=2" >> "$TMP"
print -r -- "ro.hwui.drop_shadow_cache_size=4" >> "$TMP"
print -r -- "ro.hwui.gradient_cache_size=1" >> "$TMP"
print -r -- "ro.hwui.text_small_cache_width=1024" >> "$TMP"
print -r -- "ro.hwui.text_small_cache_height=1024" >> "$TMP"
print -r -- "ro.hwui.text_large_cache_width=2048" >> "$TMP"
print -r -- "ro.hwui.text_large_cache_height=1024" >> "$TMP"
print -r -- "ro.hwui.texture_cache_flush_rate=0.4" >> "$TMP"
print -r -- "af.resampler.quality=4" >> "$TMP"
print -r -- "# --- End Civic UI Boost ---" >> "$TMP"

# Validate generated build.prop before replacing live file
[ -s "$TMP" ] || { echo "ERROR: generated $TMP is empty"; exit 2; }
grep "ro.build.fingerprint=" "$TMP" >/dev/null 2>&1 || { echo "ERROR: missing ro.build.fingerprint in $TMP"; exit 2; }
grep "dalvik.vm.heapmaxfree=8m" "$TMP" >/dev/null 2>&1 || { echo "ERROR: missing dalvik.vm.heapmaxfree=8m in $TMP"; exit 2; }
grep "ro.hwui.text_small_cache_height=1024" "$TMP" >/dev/null 2>&1 || { echo "ERROR: missing ro.hwui.text_small_cache_height=1024 in $TMP"; exit 2; }

cp "$TMP" "${CFG}.new"
chown 0:0 "${CFG}.new" 2>/dev/null || true
chmod 644 "${CFG}.new"
mv "${CFG}.new" "$CFG"
rm -f "$TMP"

echo "BUILDPROP_UI_BOOST_OK (reboot HU to apply Dalvik/HWUI/resampler props)"
