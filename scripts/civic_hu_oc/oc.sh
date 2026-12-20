#!/system/bin/sh
# Overclock steps on the car, in a fixed order. RAM only (/dev/rg); autostart.sh runs `start` when OC_KHZ is set.
#   oc.sh check            read-only: kernel words, regulator, temperature, RAM size; changes nothing
#   oc.sh start [khz]      start the watchdog daemon (default 1300000): on while the car is on,
#                          stock within 1 s of key-off, at 78 C, or on a regulator fault
#   oc.sh status           clock, state, log
#   oc.sh stop             back to stock 900 MHz, daemon exits
# Run as root. Log: /dev/rg/oc.log (small; printed whole)
R=/data/local/tmp/civic-oc; OC=$R/rg_oc; mkdir -p /dev/rg; C=/sys/devices/system/cpu/cpu0/cpufreq; PID=/dev/rg/oc.pid
running() { [ -f $PID ] && kill -0 $(cat $PID) 2>/dev/null; }
case "$1" in
check)
  grep -E "MemTotal|MemFree" /proc/meminfo
  echo "cpus online: $(cat /sys/devices/system/cpu/online)  speeds: $(cat $C/scaling_available_frequencies 2>/dev/null)"
  # chip speed grade: NVIDIA's tables put 1300 MHz at 1075-1150 mV and 1400 MHz at 1100-1150 mV on speedo 2/3 parts
  echo "speed grade: $(dmesg | grep -iE 'speedo|process id' | while read l; do echo -n "$l | "; done)"
  $OC check; echo "rg_oc check rc=$? (0 = everything matches stock, safe to start)" ;;
start)
  K=${2:-1300000}
  running && { echo "already running (pid $(cat $PID))"; exit 1; }
  $OC check >/dev/null 2>&1 || { echo "refusing: rg_oc check does not pass (run: oc.sh check)"; exit 1; }
  rm -f /dev/rg/oc.stop
  ( trap "" HUP; exec $OC watch $K ) </dev/null >/dev/null 2>&1 &
  echo $! > $PID
  echo "watch started for $K kHz (pid $!); it applies once the car has been on for 3 s" ;;
status)
  echo "cur=$(cat $C/scaling_cur_freq) max=$(cat $C/scaling_max_freq) daemon=$(running && echo running || echo stopped)"
  $OC check 2>&1 | grep -E "^state"
  cat /dev/rg/oc.log 2>/dev/null ;;
stop)
  touch /dev/rg/oc.stop
  n=0; while [ $n -lt 20 ] && running; do sleep 1; n=$((n+1)); done
  running && echo "daemon still running" || { echo "daemon stopped"; rm -f $PID; }
  $OC off; echo "cur=$(cat $C/scaling_cur_freq)" ;;
*) echo "usage: oc.sh check | start [khz] | status | stop"; exit 2 ;;
esac
