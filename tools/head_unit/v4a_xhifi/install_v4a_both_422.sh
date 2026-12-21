#!/system/bin/sh
# Combined Android 4.2.2 (API 17, Tegra 3 ARMv7 NEON) installer for:
#   1) ViPER4Android XHiFi 2.1.0.2 (api_ver=0x00020000 NEON)
#   2) ViPER4Android FX 2.5.0.5    (api_ver=0x00020000 NEON + libV4AJniUtils.so)
#   3) CivicSport_2019_Stock preset profiles (non-destructive copy to /sdcard/ViPER4Android)
# Pure Android 4.2.2 mksh (no awk/sed/printf/grep -q). Expects files in /data/local/tmp/v4a/
set -e
SRC="/data/local/tmp/v4a"
for f in libv4a_xhifi_ics.so ViPER4AndroidXHiFi.apk libv4a_fx_ics.so ViPER4Android_FX_v2505.apk libV4AJniUtils.so; do
  [ -f "$SRC/$f" ] || { echo "Missing $SRC/$f"; exit 1; }
done

cleanup() {
  sync
  mount -o remount,ro /system 2>/dev/null || true
}
trap cleanup EXIT

mount -o remount,rw /system
mkdir -p /system/lib/soundfx

# 1. Install both API 2.0 (0x00020000) NEON soundfx drivers + FX JNI helper
cp "$SRC/libv4a_xhifi_ics.so" /system/lib/soundfx/libv4a_xhifi_ics.so
cp "$SRC/libv4a_fx_ics.so"    /system/lib/soundfx/libv4a_fx_ics.so
cp "$SRC/libV4AJniUtils.so"   /system/lib/libV4AJniUtils.so
chown 0:0 /system/lib/soundfx/libv4a_xhifi_ics.so /system/lib/soundfx/libv4a_fx_ics.so /system/lib/libV4AJniUtils.so 2>/dev/null || true
chmod 644 /system/lib/soundfx/libv4a_xhifi_ics.so /system/lib/soundfx/libv4a_fx_ics.so /system/lib/libV4AJniUtils.so

# 2. Install both APKs into flat /system/app/ (Android 4.2.2)
cp "$SRC/ViPER4AndroidXHiFi.apk"     /system/app/ViPER4AndroidXHiFi.apk
cp "$SRC/ViPER4Android_FX_v2505.apk" /system/app/ViPER4Android_FX_v2505.apk
chown 0:0 /system/app/ViPER4AndroidXHiFi.apk /system/app/ViPER4Android_FX_v2505.apk 2>/dev/null || true
chmod 644 /system/app/ViPER4AndroidXHiFi.apk /system/app/ViPER4Android_FX_v2505.apk

# 3. Patch audio_effects.conf cleanly using mksh print -r (with one-time .v4a_bak backup + validation)
for CFG in /system/etc/audio_effects.conf /vendor/etc/audio_effects.conf; do
  [ -f "$CFG" ] || continue
  [ -f "${CFG}.v4a_bak" ] || cp "$CFG" "${CFG}.v4a_bak"
  NEED_XHIFI=1; grep "v4a_standard_xhifi" "$CFG" >/dev/null 2>&1 && NEED_XHIFI=0
  NEED_FX=1;    grep "v4a_standard_fx"    "$CFG" >/dev/null 2>&1 && NEED_FX=0
  if [ "$NEED_XHIFI" = "1" ] || [ "$NEED_FX" = "1" ]; then
    TMP="/data/local/tmp/ae_patch.conf"
    : > "$TMP"
    while IFS= read -r line || [ -n "$line" ]; do
      print -r -- "$line" >> "$TMP"
      case "$line" in
        \#*|" "#"*"*)
          ;;
        *"libraries {"*)
          if [ "$NEED_XHIFI" = "1" ]; then
            print -r -- "  v4a_xhifi {" >> "$TMP"
            print -r -- "    path /system/lib/soundfx/libv4a_xhifi_ics.so" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          if [ "$NEED_FX" = "1" ]; then
            print -r -- "  v4a_fx {" >> "$TMP"
            print -r -- "    path /system/lib/soundfx/libv4a_fx_ics.so" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          ;;
        *"effects {"*)
          if [ "$NEED_XHIFI" = "1" ]; then
            print -r -- "  v4a_standard_xhifi {" >> "$TMP"
            print -r -- "    library v4a_xhifi" >> "$TMP"
            print -r -- "    uuid d92c3a90-3e26-11e2-a25f-0800200c9a66" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          if [ "$NEED_FX" = "1" ]; then
            print -r -- "  v4a_standard_fx {" >> "$TMP"
            print -r -- "    library v4a_fx" >> "$TMP"
            print -r -- "    uuid 41d3c987-e6cf-11e3-a88a-11aba5d5c51b" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          ;;
      esac
    done < "$CFG"
    # Validate both library & effect entries exist before atomic swap
    grep "v4a_xhifi" "$TMP" >/dev/null 2>&1 && grep "v4a_standard_xhifi" "$TMP" >/dev/null 2>&1 \
      && grep "v4a_fx" "$TMP" >/dev/null 2>&1 && grep "v4a_standard_fx" "$TMP" >/dev/null 2>&1 \
      || { echo "ERROR: Validation failed for $CFG, keeping original"; rm -f "$TMP"; exit 1; }
    cp "$TMP" "${CFG}.new"
    chown 0:0 "${CFG}.new" 2>/dev/null || true
    chmod 644 "${CFG}.new"
    mv "${CFG}.new" "$CFG"
    rm -f "$TMP"
    echo "Patched $CFG"
  else
    echo "Already patched: $CFG"
  fi
done

# Remount /system read-only BEFORE optional /sdcard profile staging
sync
mount -o remount,ro /system 2>/dev/null || true

# 4. Stage CivicSport_2019_Stock presets (non-fatal if /sdcard not ready)
if [ -d "$SRC/profiles/CivicSport_2019_Stock" ]; then
  (
    mkdir -p /sdcard/ViPER4Android/Profile/CivicSport_2019_Stock
    mkdir -p /sdcard/ViPER4Android/ProfileXHiFi/CivicSport_2019_Stock
    cp "$SRC/profiles/CivicSport_2019_Stock/com.audlabs.viperfx.headset.xml" /sdcard/ViPER4Android/Profile/CivicSport_2019_Stock/
    cp "$SRC/profiles/CivicSport_2019_Stock/com.audlabs.viperfx.speaker.xml" /sdcard/ViPER4Android/Profile/CivicSport_2019_Stock/
    cp "$SRC/profiles/CivicSport_2019_Stock/com.audlabs.viperfx.bluetooth.xml" /sdcard/ViPER4Android/Profile/CivicSport_2019_Stock/
    cp "$SRC/profiles/CivicSport_2019_Stock/com.vipercn.viper4android.xhifi.headset.xml" /sdcard/ViPER4Android/ProfileXHiFi/CivicSport_2019_Stock/
    cp "$SRC/profiles/CivicSport_2019_Stock/com.vipercn.viper4android.xhifi.speaker.xml" /sdcard/ViPER4Android/ProfileXHiFi/CivicSport_2019_Stock/
    cp "$SRC/profiles/CivicSport_2019_Stock/com.vipercn.viper4android.xhifi.bluetooth.xml" /sdcard/ViPER4Android/ProfileXHiFi/CivicSport_2019_Stock/
    echo "Staged CivicSport_2019_Stock presets"
  ) || echo "WARN: /sdcard not ready; presets skipped (system install succeeded)"
fi

echo "V4A_BOTH_INSTALLED_OK"
