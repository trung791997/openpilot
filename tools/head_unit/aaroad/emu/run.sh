#!/bin/bash
# One command: (start the emulator if needed) + build + install + replay a scenario + screenshot + logcat.
#   emu/run.sh SCENARIO MODE [OUTDIR]
#   SCENARIO: cruise | overpass | right-turn | left-turn | gps-stale-brake | all
#   MODE:     sw     software path only (MapView.GPU=false)
#             gl     the app as it is in ../src, GPU path on (falls back to software when GL fails; see README findings)
#             glfix  the same sources with the suggested shader precision fix applied to a COPY (shader_fix_try.sh), GPU path on
#             all    sw, gl and glfix
# Env: TILES (default real_tiles in the session scratchpad), SERIAL (default emulator-5570), SHOT seconds (default 20),
#      OUT (default scratchpad emu dir; shots/ and logcat_* go there). Talks ONLY to the emulator SERIAL, never to another device.
set -eo pipefail
cd "$(dirname "$0")"
EMU_DIR=$PWD
SC=${1:?scenario}; MODE=${2:?mode}
SCR=/private/tmp/claude-501/-Users-peternguyen-firmware-analysis-kit/e987e80a-b750-4258-b7fb-fcd259190fcc/scratchpad
OUT=${3:-${OUT:-$SCR/emu}}
TILES=${TILES:-$SCR/real_tiles}
SERIAL=${SERIAL:-emulator-5570}
PORT=${SERIAL#emulator-}
case "$SERIAL" in emulator-*) ;; *) echo "run.sh: SERIAL must be an emulator-NNNN, got $SERIAL" >&2; exit 2;; esac
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk} ANDROID_SDK_ROOT=${ANDROID_HOME}
export PATH=/opt/homebrew/opt/openjdk@17/bin:$ANDROID_HOME/platform-tools:$PATH
A() { adb -s "$SERIAL" "$@"; }
mkdir -p "$OUT/shots"

if [ "$SC" = all ] || [ "$MODE" = all ]; then
  for s in cruise overpass right-turn left-turn gps-stale-brake; do
    [ "$SC" != all ] && [ "$s" != "$SC" ] && continue
    for m in sw gl glfix; do [ "$MODE" != all ] && [ "$m" != "$MODE" ] && continue; SERIAL=$SERIAL "$0" "$s" "$m" "$OUT"; done
  done
  exit 0
fi

# 1. emulator: start headless if this serial is not up (the AVD aaroad_hu, README has how it was made)
if ! adb devices | grep -q "^$SERIAL.*device$"; then
  echo "starting emulator aaroad_hu on port $PORT (software GL: swiftshader_indirect)"
  nohup "$ANDROID_HOME/emulator/emulator" -avd aaroad_hu -no-window -no-audio -no-boot-anim -no-snapshot \
    -gpu "${GPU_MODE:-swiftshader_indirect}" -port "$PORT" > "$OUT/emulator.log" 2>&1 &
  until [ "$(A shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
fi

# 2. build and install the apk for this mode
case "$MODE" in
  sw|gl) if [ ! -f out/aaroad-emu.apk ] || [ -n "$(find ../src src -name '*.java' -newer out/aaroad-emu.apk 2>/dev/null | head -1)" ]; then ./build.sh; fi; APK=$EMU_DIR/out/aaroad-emu.apk;;
  glfix) [ -f "$OUT/fix/aaroad-emu-fix.apk" ] || ./shader_fix_try.sh "$OUT/fix"; APK=$OUT/fix/aaroad-emu-fix.apk;;
  *) echo "mode sw|gl|glfix|all" >&2; exit 2;;
esac
A install -r "$APK" | tail -1
A emu redir remove udp:47313 >/dev/null 2>&1 || true
A emu redir add udp:47313:47312 >/dev/null     # host 127.0.0.1:47313 -> the app's UDP 47312; its hellos go to 10.0.2.2:47312 = feed_replay's socket

# 3. scenario
GPU=true; [ "$MODE" = sw ] && GPU=false
SHOT=${SHOT:-20}; [ "$SC" = gps-stale-brake ] && SHOT=18
A shell am force-stop com.starpilot.aaroad.emu
A logcat -c || true
A shell log -t RUNMARK "start $SC $MODE"   # logcat -c is not reliable on API 21: cut the log after this line below
A shell am start -n com.starpilot.aaroad.emu/com.starpilot.aaroad.EmuActivity --ez gpu $GPU > /dev/null
sleep 3
python3 feed_replay.py --tiles "$TILES" --scenario "$SC" --shot-at "$SHOT" --seconds $((SHOT + 4)) > "$OUT/replay_${SC}_${MODE}.txt" 2>&1 &
RP=$!
# path planning on the decoded tiles can take a while (turn search); the shot clock starts when the feed starts
for _ in $(seq 1 600); do grep -q "^scenario" "$OUT/replay_${SC}_${MODE}.txt" && break; sleep 0.5; done
sleep "$SHOT"
TAG=$MODE; [ "$MODE" = glfix ] && TAG=glfix
A exec-out screencap -p > "$OUT/shots/${SC}_${TAG}.png"
wait $RP
A logcat -d -s RUNMARK:I Xposed:I AaroadEmu:I AndroidRuntime:E | awk '/RUNMARK/{n=0;buf=""} {buf=buf $0 "\n"} END{printf "%s", buf}' | tr -d '\r' > "$OUT/logcat_${SC}_${TAG}.txt"
echo "$SC/$MODE: shot $OUT/shots/${SC}_${TAG}.png  log $OUT/logcat_${SC}_${TAG}.txt"
grep -E "gpu roads|close-up program|shader|failed" "$OUT/logcat_${SC}_${TAG}.txt" | cut -c1-200 | head -5 || true
