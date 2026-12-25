#!/system/bin/sh
# Rollback script for Civic UI Boost (restores build.prop backup, KSM, anim scales, removes ui_boost.sh).
# Pure Android 4.2.2 mksh (no awk/sed/printf/head/tail/which/grep -q).
set -e

CFG="/system/build.prop"
BAK="${CFG}.uiboost_bak"

cleanup() {
  sync
  mount -o remount,ro /system 2>/dev/null || true
}
trap cleanup EXIT

if [ -f "$BAK" ]; then
  mount -o remount,rw /system
  cp "$BAK" "${CFG}.new"
  chown 0:0 "${CFG}.new" 2>/dev/null || true
  chmod 644 "${CFG}.new"
  mv "${CFG}.new" "$CFG"
  echo "Restored $CFG from $BAK"
else
  echo "No backup found at $BAK"
fi

rm -f /data/local/tmp/ui_boost.sh
[ -w /sys/kernel/mm/ksm/run ] && echo 1 > /sys/kernel/mm/ksm/run 2>/dev/null || true
[ -w /proc/sys/vm/swappiness ] && echo 60 > /proc/sys/vm/swappiness 2>/dev/null || true
[ -w /proc/sys/vm/page-cluster ] && echo 3 > /proc/sys/vm/page-cluster 2>/dev/null || true
[ -w /proc/sys/vm/vfs_cache_pressure ] && echo 100 > /proc/sys/vm/vfs_cache_pressure 2>/dev/null || true
[ -w /sys/block/mmcblk0/queue/read_ahead_kb ] && echo 2048 > /sys/block/mmcblk0/queue/read_ahead_kb 2>/dev/null || true
[ -w /proc/sys/kernel/sched_latency_ns ] && echo 10000000 > /proc/sys/kernel/sched_latency_ns 2>/dev/null || true
[ -w /proc/sys/kernel/sched_min_granularity_ns ] && echo 2250000 > /proc/sys/kernel/sched_min_granularity_ns 2>/dev/null || true
[ -w /proc/sys/kernel/sched_wakeup_granularity_ns ] && echo 2000000 > /proc/sys/kernel/sched_wakeup_granularity_ns 2>/dev/null || true

if [ -x /system/bin/settings ]; then
  /system/bin/settings put global window_animation_scale 0.5 2>/dev/null || true
  /system/bin/settings put global transition_animation_scale 0.5 2>/dev/null || true
  /system/bin/settings put global animator_duration_scale 0.5 2>/dev/null || true
  /system/bin/settings put system window_animation_scale 1.0 2>/dev/null || true
  /system/bin/settings put system transition_animation_scale 1.0 2>/dev/null || true
fi

echo "UI_BOOST_UNINSTALLED_OK (reboot HU to reload stock Dalvik/HWUI props)"
