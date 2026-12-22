#!/system/bin/sh
# Android 4.2.2 (API 17, Tegra 3 ARMv7) installer for Dolby Atmos + Rust API 2.0 bridge + Dolby Cielo UI.
# Pure Android 4.2.2 mksh (no awk/sed/printf/grep -q).
# Expects staged files in /data/local/tmp/dolby/:
#   libstdcda.so, libdlbatmos.so, libdlbatmos_v2.so, dolby_probe,
#   dlb-default.civic.xml, DolbyCielo.apk
# Optional: libcivic_dsp.so (updated API 2.0 36B AELI build).
set -e
SRC="/data/local/tmp/dolby"
for f in libstdcda.so libdlbatmos.so libdlbatmos_v2.so dolby_probe dlb-default.civic.xml DolbyCielo.apk; do
  [ -f "$SRC/$f" ] || { echo "Missing $SRC/$f"; exit 1; }
done

cleanup() {
  sync
  mount -o remount,ro /system 2>/dev/null || true
}
trap cleanup EXIT

mount -o remount,rw /system
mkdir -p /system/lib/soundfx

# 1. Install Rust libstdcda.so shim + Dolby v3 core + Rust API 2.0 bridge
cp "$SRC/libstdcda.so"      /system/lib/libstdcda.so
cp "$SRC/libdlbatmos.so"    /system/lib/soundfx/libdlbatmos.so
cp "$SRC/libdlbatmos_v2.so" /system/lib/soundfx/libdlbatmos_v2.so
chown 0:0 /system/lib/libstdcda.so /system/lib/soundfx/libdlbatmos.so /system/lib/soundfx/libdlbatmos_v2.so 2>/dev/null || true
chmod 644 /system/lib/libstdcda.so /system/lib/soundfx/libdlbatmos.so /system/lib/soundfx/libdlbatmos_v2.so

# Optional: update civic_dsp API 2.0 library alongside Dolby
if [ -f "$SRC/libcivic_dsp.so" ]; then
  cp "$SRC/libcivic_dsp.so" /system/lib/soundfx/libcivic_dsp.so
  chown 0:0 /system/lib/soundfx/libcivic_dsp.so 2>/dev/null || true
  chmod 644 /system/lib/soundfx/libcivic_dsp.so
  echo "Updated /system/lib/soundfx/libcivic_dsp.so (API 2.0)"
fi

# 2. Pre-flight safety gate: verify dlopen + API 2.0 AELI + v3 delegation BEFORE touching audio_effects.conf
chmod 755 "$SRC/dolby_probe"
if ! "$SRC/dolby_probe" /system/lib/soundfx/libdlbatmos_v2.so; then
  echo "ERROR: dolby_probe FAILED! Rolling back Dolby .so files; audio_effects.conf untouched."
  rm -f /system/lib/soundfx/libdlbatmos_v2.so /system/lib/soundfx/libdlbatmos.so /system/lib/libstdcda.so
  exit 2
fi

# 3. Install Civic 48 kHz tuning XML
cp "$SRC/dlb-default.civic.xml" /system/etc/dlb-default.xml
chown 0:0 /system/etc/dlb-default.xml 2>/dev/null || true
chmod 644 /system/etc/dlb-default.xml

# 4. Patch audio_effects.conf cleanly using mksh print -r (one-time .dolby_bak backup)
#    Leaves output_session_processing untouched so non-music streams incur zero CPU overhead.
for CFG in /system/etc/audio_effects.conf /vendor/etc/audio_effects.conf; do
  [ -f "$CFG" ] || continue
  [ -f "${CFG}.dolby_bak" ] || cp "$CFG" "${CFG}.dolby_bak"
  NEED_LIB=1; grep "dlb_atmos" "$CFG" >/dev/null 2>&1 && NEED_LIB=0
  NEED_FX=1;  grep "9d4921da-8225-4f29-aefa-39537a041337" "$CFG" >/dev/null 2>&1 && NEED_FX=0
  NEED_CDSP_LIB=0
  NEED_CDSP_FX=0
  if [ -f /system/lib/soundfx/libcivic_dsp.so ]; then
    grep "civic_dsp" "$CFG" >/dev/null 2>&1 || NEED_CDSP_LIB=1
    grep "9c4d10c0-4800-4a17-b100-00c171cd5001" "$CFG" >/dev/null 2>&1 || NEED_CDSP_FX=1
  fi
  if [ "$NEED_LIB" = "1" ] || [ "$NEED_FX" = "1" ] || [ "$NEED_CDSP_LIB" = "1" ] || [ "$NEED_CDSP_FX" = "1" ]; then
    TMP="/data/local/tmp/ae_dolby.conf"
    : > "$TMP"
    while IFS= read -r line || [ -n "$line" ]; do
      print -r -- "$line" >> "$TMP"
      case "$line" in
        \#*|" "#"*"*)
          ;;
        *"libraries {"*)
          if [ "$NEED_LIB" = "1" ]; then
            print -r -- "  dlb_atmos {" >> "$TMP"
            print -r -- "    path /system/lib/soundfx/libdlbatmos_v2.so" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          if [ "$NEED_CDSP_LIB" = "1" ]; then
            print -r -- "  civic_dsp {" >> "$TMP"
            print -r -- "    path /system/lib/soundfx/libcivic_dsp.so" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          ;;
        *"effects {"*)
          if [ "$NEED_FX" = "1" ]; then
            print -r -- "  dlb_atmos {" >> "$TMP"
            print -r -- "    library dlb_atmos" >> "$TMP"
            print -r -- "    uuid 9d4921da-8225-4f29-aefa-39537a041337" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          if [ "$NEED_CDSP_FX" = "1" ]; then
            print -r -- "  civic_dsp {" >> "$TMP"
            print -r -- "    library civic_dsp" >> "$TMP"
            print -r -- "    uuid 9c4d10c0-4800-4a17-b100-00c171cd5001" >> "$TMP"
            print -r -- "  }" >> "$TMP"
          fi
          ;;
      esac
    done < "$CFG"
    grep "dlb_atmos" "$TMP" >/dev/null 2>&1 && grep "9d4921da-8225-4f29-aefa-39537a041337" "$TMP" >/dev/null 2>&1 \
      || { echo "ERROR: Validation failed for $CFG, keeping original"; rm -f "$TMP"; exit 3; }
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

# 5. Install native Android 4.2.2 Dolby Cielo (direct Session 0 AudioEffect driver + Rust DSP UI)
#    Remove legacy Android 5.0+ Atmos.apk if present (incompatible with API 17).
rm -f /system/app/Atmos.apk
cp "$SRC/DolbyCielo.apk" /system/app/DolbyCielo.apk
chown 0:0 /system/app/DolbyCielo.apk 2>/dev/null || true
chmod 644 /system/app/DolbyCielo.apk

sync
mount -o remount,ro /system 2>/dev/null || true

# 7. Optional cleanup of retired ViPER4Android XHiFi (pass --remove-xhifi or REMOVE_XHIFI=1)
if [ "${1:-}" = "--remove-xhifi" ] || [ "${REMOVE_XHIFI:-0}" = "1" ]; then
  mount -o remount,rw /system
  rm -f /system/app/ViPER4AndroidXHiFi.apk /system/lib/soundfx/libv4a_xhifi_ics.so
  sync
  mount -o remount,ro /system 2>/dev/null || true
  echo "Removed retired ViPER4Android XHiFi (libv4a_fx_ics.so kept intact)"
fi

echo "DOLBY_CIELO_INSTALLED_OK (reboot HU to reload mediaserver + DsService)"
