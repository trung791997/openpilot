# aaroad off-car test rig (emulator)

Runs the real, unmodified `../src/` (MapView, GlRoads, GlClose, Feed ...) inside a small host app
(`com.starpilot.aaroad.emu`, activity `EmuActivity`) on an Android emulator, with GLES really executing,
fed over UDP 47312 by `feed_replay.py` using real Mapbox-derived tiles (the same `SPRT` tiles the comma sends).

## One command
    emu/run.sh <cruise|overpass|right-turn|left-turn|gps-stale-brake|all> <sw|gl|glfix|all> [OUTDIR]
Env: `TILES` (dir of real tiles + index.json), `SERIAL` (default `emulator-5570`, must be `emulator-NNNN`),
`SHOT` (seconds before the screenshot, default 20), `GPU_MODE` (default `swiftshader_indirect`).
It starts the AVD `aaroad_hu` headless if the serial is not up, builds + installs the host APK, replays the scenario,
and writes `OUTDIR/shots/<scenario>_<mode>.png` and `OUTDIR/logcat_<scenario>_<mode>.txt`.
Modes: `sw` software canvas only; `gl` the app exactly as in `../src`; `glfix` the same sources with the shader fix applied to a COPY (`shader_fix_try.sh`).
`sidebyside.py SHOTS_DIR SC...` stacks sw / gl / glfix crops (584x215 cluster area) into `<sc>_compare.png`.
Shut the emulator down afterwards: `adb -s emulator-5570 emu kill`.

## Pieces
- `build.sh`: javac -source 8 + d8 + aapt + apksigner of `../src` + `emu/src` + `emu/shim` -> `emu/out/aaroad-emu.apk`. Env `SDK`, `XPOSED_JAR`, `EMU_OUT`, `SRC`.
- `shim/.../XposedBridge.java`: logs to logcat tag `Xposed` (the app's own log lines look the same as on the car).
- `src/.../EmuActivity.java`: builds the screen like Meter does (MapView at index 0, GlRoads under it), logs GL strings/limits, and compiles/links every shader string of GlRoads/GlClose one by one (`audit ... link OK|FAILED` + driver info log).
- `feed_replay.py`: UDP feed (b, h, s, r, p, m, q) from real tiles. Scenarios: cruise (29 m/s), overpass (20 m/s, shot 70 m before a deck crossing), right-turn, left-turn, gps-stale-brake (12 s drive then standing, age 1.0, b=1). `--list`, `--dry`.
  The emulator reaches the host as 10.0.2.2; the host reaches the guest through `adb -s SERIAL emu redir add udp:47313:47312`, so the replayer binds host UDP 47312 (to see hellos) and sends to 127.0.0.1:47313.

## Finding (the reason this rig matters)
On a strict GLSL ES 1.00 driver the GPU path never links: uniforms shared by the vertex and fragment shader have different
default precision (vertex `highp`, fragment `mediump`). Seven programs: GlRoads LINE, FAST, GRID and GlClose VS/FS fail to link
(`Precisions of uniform 'uR' / 'uRot' / 'uCam' differ between VERTEX and FRAGMENT shaders`); GRID_LN, FADE, TEXT link.
The app then logs `gpu roads off: shader compile failed` and silently stays on the software roads.
Suggested fix (not applied to `src/`): declare those uniforms `mediump` in the vertex shaders: `GlRoads.java:67`, `:127`, `:189`, `GlClose.java:26`
(`uniform mediump vec4 uCam; uniform mediump float uR;`, `uniform mediump vec4 uRot;`). Tegra 3 has no fragment highp, so mediump on the vertex side is the right direction, not highp in the fragments.
`glfix` mode proves it links on this emulator; it proves nothing about Tegra's compiler.

## What this does NOT cover
- Xposed itself and the Honda Hack / meter-page hook chain (Hook.java, Meter attaching to the real meter view). The host app only imitates the view tree.
- The real runtime: the lowest image that boots on Apple Silicon is API 21 arm64 (ART), the car is Android 4.2.2 (Dalvik, API 17).
- The real GPU: here GLES is ANGLE over Vulkan over SwiftShader (ES 3.1, 31 varying vectors, 4096 uniform vectors), not Tegra 3 (ES 2.0, far smaller limits, no fragment highp). Shader link/precision/varying-count behaviour and all timings (fps, ms) on the car can differ completely.
- Performance: emulator ms/fps numbers say nothing about the head unit.
- The head-unit dump in `~/Downloads/hu-libs` has no GL driver strings or build.prop, so no device limits could be taken from it.
- Screenshots of different modes are taken at slightly different moments (about +-0.5 s), so moving-car frames are not pixel-comparable.
