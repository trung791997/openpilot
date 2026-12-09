#!/bin/bash
# Proves the suggested fix for the GL link failure WITHOUT touching ../src: copies src/ into $WORK, qualifies the uniforms both
# stages declare as mediump in the VERTEX shaders (the fragment shaders already say mediump; GLSL ES 1.00 wants one precision
# per uniform across stages), and builds $WORK/aaroad-emu-fix.apk with the patched copy.
#   emu/shader_fix_try.sh WORKDIR
set -eo pipefail
cd "$(dirname "$0")"
W=${1:?workdir}
rm -rf "$W/src"; mkdir -p "$W"
cp -r ../src "$W/src"
G="$W/src/com/starpilot/aaroad"
sed -i.bak 's/uniform vec4 uCam; uniform float uR;/uniform mediump vec4 uCam; uniform mediump float uR;/' "$G/GlRoads.java" "$G/GlClose.java"
sed -i.bak 's/"uniform mat4 uP; uniform vec4 uV; uniform vec4 uRot;/"uniform mat4 uP; uniform vec4 uV; uniform mediump vec4 uRot;/' "$G/GlRoads.java"
find "$W/src" -name '*.bak' -delete
diff -r ../src "$W/src" || true
SRC="$W/src" EMU_OUT="$W/out" ./build.sh
cp "$W/out/aaroad-emu.apk" "$W/aaroad-emu-fix.apk"
