#!/system/bin/sh
# RAM-only UI responsiveness tuner for 2019 Honda Civic HU (MY16ADA, Android 4.2.2, Tegra 3).
# Zero /system writes. Pure Android 4.2.2 mksh (no awk/sed/printf/head/tail/which/grep -q).
# Kill switch: touch /data/local/tmp/waa_no_uiboost

[ -f /data/local/tmp/waa_no_uiboost ] && { echo "UI_BOOST_DISABLED (waa_no_uiboost)"; exit 0; }

# 1. Disable KSM (stops ksmd continuous scanning & CoW page-fault storms)
[ -w /sys/kernel/mm/ksm/run ] && echo 0 > /sys/kernel/mm/ksm/run 2>/dev/null || true

# 2. Tune VM & zRAM (reduce premature swapping; single-page zRAM decompression)
[ -w /proc/sys/vm/swappiness ] && echo 20 > /proc/sys/vm/swappiness 2>/dev/null || true
[ -w /proc/sys/vm/page-cluster ] && echo 0 > /proc/sys/vm/page-cluster 2>/dev/null || true
[ -w /proc/sys/vm/vfs_cache_pressure ] && echo 60 > /proc/sys/vm/vfs_cache_pressure 2>/dev/null || true
[ -w /proc/sys/vm/dirty_ratio ] && echo 15 > /proc/sys/vm/dirty_ratio 2>/dev/null || true
[ -w /proc/sys/vm/dirty_background_ratio ] && echo 5 > /proc/sys/vm/dirty_background_ratio 2>/dev/null || true

# 3. eMMC random-read readahead (2048 KB -> 256 KB cuts UI asset stall)
[ -w /sys/block/mmcblk0/queue/read_ahead_kb ] && echo 256 > /sys/block/mmcblk0/queue/read_ahead_kb 2>/dev/null || true

# 4. Tighten CFS scheduler latency for faster touch/UI wakeup
[ -w /proc/sys/kernel/sched_latency_ns ] && echo 6000000 > /proc/sys/kernel/sched_latency_ns 2>/dev/null || true
[ -w /proc/sys/kernel/sched_min_granularity_ns ] && echo 1500000 > /proc/sys/kernel/sched_min_granularity_ns 2>/dev/null || true
[ -w /proc/sys/kernel/sched_wakeup_granularity_ns ] && echo 1000000 > /proc/sys/kernel/sched_wakeup_granularity_ns 2>/dev/null || true

# 4b. Low-latency TCP & larger socket buffers for Wireless AA video relay
[ -w /proc/sys/net/ipv4/tcp_low_latency ] && echo 1 > /proc/sys/net/ipv4/tcp_low_latency 2>/dev/null || true
[ -w /proc/sys/net/ipv4/tcp_slow_start_after_idle ] && echo 0 > /proc/sys/net/ipv4/tcp_slow_start_after_idle 2>/dev/null || true
[ -w /proc/sys/net/core/rmem_max ] && echo 1048576 > /proc/sys/net/core/rmem_max 2>/dev/null || true
[ -w /proc/sys/net/core/wmem_max ] && echo 1048576 > /proc/sys/net/core/wmem_max 2>/dev/null || true

# 4c. Fallback default route via Comma 4 LTE (ap0 -> 192.168.77.11, metric 50)
# Keeps HU internet + Tailscale + SSH alive in Driving Mode when wlan0 is disconnected.
if [ -d /sys/class/net/ap0 ]; then
  BB=/system/xbin/busybox
  [ -x "$BB" ] || BB=busybox
  if ! $BB ip route 2>/dev/null | grep "192.168.77.11" >/dev/null 2>&1; then
    $BB ip route add default via 192.168.77.11 dev ap0 metric 50 >/dev/null 2>&1 \
      || $BB route add default gw 192.168.77.11 metric 50 dev ap0 >/dev/null 2>&1 || true
  fi
  [ -x /system/bin/setprop ] && /system/bin/setprop net.dns2 1.1.1.1 2>/dev/null || true
fi

# 5. Faster animation scales (both global and system namespaces)
if [ -x /system/bin/settings ]; then
  /system/bin/settings put global window_animation_scale 0.25 2>/dev/null || true
  /system/bin/settings put global transition_animation_scale 0.25 2>/dev/null || true
  /system/bin/settings put global animator_duration_scale 0.25 2>/dev/null || true
  /system/bin/settings put system window_animation_scale 0.25 2>/dev/null || true
  /system/bin/settings put system transition_animation_scale 0.25 2>/dev/null || true
fi

# 6. Fix foreground priority inversion & cgroups via /proc/[0-9]*/cmdline
# Note: mksh read strips NUL bytes in cmdline so args concatenate; use trailing * wildcards.
# Single scan over /proc avoids spawning multiple full directory walks.
if [ -x /system/bin/renice ]; then
  for d in /proc/[0-9]*; do
    [ -r "$d/cmdline" ] || continue
    cmd=""
    IFS= read -r cmd < "$d/cmdline" 2>/dev/null || true
    [ -n "$cmd" ] || continue
    pid="${d#/proc/}"
    prio=""
    promote_fg=""
    boost_aa_decode=""
    case "$cmd" in
      crmtouchserver*|*/crmtouchserver*) prio="-12" ;;
      /system/bin/surfaceflinger*|surfaceflinger*) prio="-10" ;;
      com.starpilot.waabridge*) prio="-8"; promote_fg="1" ;;
      /system/bin/hostapd*|hostapd*) prio="-8"; promote_fg="1" ;;
      com.mitsubishielectric.ada.app.androidauto) boost_aa_decode="1" ;;
      com.mitsubishielectric.ada.app.dalauncher*) prio="-8" ;;
      com.mitsubishielectric.ada.app.dasettings*) prio="-5" ;;
      com.android.settings*) prio="-5" ;;
      com.android.systemui*) prio="-5" ;;
      /system/bin/logcat*|logcat*) prio="15" ;;
      */tailscaled*|tailscaled*) prio="10" ;;
      cn.autohack.hondahack*) prio="6" ;;
      com.mitsubishielectric.ada.appservice.phonecoordination*) prio="5" ;;
      com.mitsubishielectric.ada.appservice.vehicleinfomanager*) prio="5" ;;
      com.mitsubishielectric.ada.appservice.navigation*) prio="5" ;;
    esac
    if [ "$boost_aa_decode" = "1" ]; then
      for td in "$d"/task/[0-9]*; do
        [ -r "$td/comm" ] || continue
        tcomm=""
        IFS= read -r tcomm < "$td/comm" 2>/dev/null || true
        case "$tcomm" in
          MediaCodec_loop*|odeOutputThread*|codeInputThread*)
            tid="${td##*/}"
            [ -w /dev/cpuctl/apps/tasks ] && echo "$tid" > /dev/cpuctl/apps/tasks 2>/dev/null || true
            /system/bin/renice -8 "$tid" >/dev/null 2>&1 || true
            ;;
        esac
      done
    elif [ "$promote_fg" = "1" ]; then
      for td in "$d"/task/[0-9]*; do
        [ -d "$td" ] || continue
        tid="${td##*/}"
        [ -w /dev/cpuctl/apps/tasks ] && echo "$tid" > /dev/cpuctl/apps/tasks 2>/dev/null || true
        /system/bin/renice "$prio" "$tid" >/dev/null 2>&1 || true
      done
    elif [ -n "$prio" ]; then
      /system/bin/renice "$prio" "$pid" >/dev/null 2>&1 || true
    fi
  done
fi

KSM="$(cat /sys/kernel/mm/ksm/run 2>/dev/null)"
SWAP="$(cat /proc/sys/vm/swappiness 2>/dev/null)"
RA="$(cat /sys/block/mmcblk0/queue/read_ahead_kb 2>/dev/null)"
TCPLL="$(cat /proc/sys/net/ipv4/tcp_low_latency 2>/dev/null)"
RMEM="$(cat /proc/sys/net/core/rmem_max 2>/dev/null)"
echo "UI_BOOST_OK ksm=${KSM:-?} swap=${SWAP:-?} ra=${RA:-?} tcp_ll=${TCPLL:-?} rmem=${RMEM:-?}"
