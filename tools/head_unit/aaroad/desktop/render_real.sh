#!/bin/bash
# Renders the dash map on REAL tiles fetched by desktop/fetch_real_tiles.py (software path), at each named point: driving under the
# deck and along it, cruise zoom and close-up zoom, 3 frames each. Writes ONLY under WORK and OUT, never into the repo.
#   desktop/render_real.sh TILES_DIR OUT_DIR WORK_DIR [point-name-filter] [crossings-per-point]
# Needs JDK 17, android-17 android.jar (ANDROID_JAR) and either the Xposed api-82.jar (XPOSED_JAR) or a folder of stub sources
# for the few Xposed classes the app names (XPOSED_STUB_SRC). WORK_DIR gets a patched copy of the shims: the repo's desktop/shim
# lacks PixelFormat.RGBX_8888 and View.onSizeChanged that GlRoads needs to compile, and it is not edited here.
set -e
T=$1; O=$2; W=$3; F=${4:-}; N=${5:-2}
[ -n "$T" ] && [ -n "$O" ] && [ -n "$W" ] || { sed -n 2,7p "$0"; exit 2; }
cd "$(dirname "$0")/.."
export PATH=/opt/homebrew/opt/openjdk@17/bin:$PATH
AJ=${ANDROID_JAR:-$HOME/Library/Android/sdk/platforms/android-17/android.jar}
rm -rf "$W"; mkdir -p "$W"/shim "$W"/app "$W"/render "$W"/xp "$W"/module "$O"
cp -r desktop/shim "$W"/shimsrc
sed -i.bak 's/RGBA_8888 = 1;/RGBA_8888 = 1, RGBX_8888 = 2;/' "$W"/shimsrc/android/graphics/PixelFormat.java
sed -i.bak 's/  public View(Context c) { context = c; }/  public View(Context c) { context = c; }\n  protected void onSizeChanged(int w, int h, int ow, int oh) {}/' "$W"/shimsrc/android/view/View.java
find "$W"/shimsrc -name '*.bak' -delete
javac -nowarn -cp "$AJ" -d "$W"/shim $(find "$W"/shimsrc -name '*.java')
if [ -n "$XPOSED_STUB_SRC" ]; then javac -nowarn -cp "$W/shim:$AJ" -d "$W"/xp $(find "$XPOSED_STUB_SRC" -name '*.java'); XP="$W/xp"; else XP=${XPOSED_JAR:?set XPOSED_JAR or XPOSED_STUB_SRC}; fi
javac -nowarn -source 8 -target 8 -cp "$W/shim:$XP:$AJ" -d "$W"/app $(find src -name '*.java') 2>&1 | grep -A3 error || true
javac -nowarn -cp "$W/app:$W/shim:$XP:$AJ" -d "$W"/render desktop/render/com/starpilot/aaroad/RealRender.java
mkdir -p "$W"/module/assets/nav; cp assets/civic_map.png "$W"/module/assets/; cp -r assets/fonts "$W"/module/assets/fonts
NAV=../../../openpilot/starpilot/ui
python3 -c 'import json,sys; print("\n".join(f["file"] for f in json.load(open(sys.argv[1]))["files"]))' $NAV/navigation-assets.json \
  | while read -r f; do cp "$NAV/assets/navigation/$f" "$W"/module/assets/nav/; done
(cd "$W"/module && jar cfM ../module.zip assets)
java -Djava.awt.headless=true -cp "$W/render:$W/app:$W/shim:$XP" com.starpilot.aaroad.RealRender "$T" "$W"/module.zip "$O" "$F" "$N" 2>&1 | grep -v '^\[xposed\]'
