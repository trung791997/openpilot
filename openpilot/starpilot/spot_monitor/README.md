# Visual adjacent-spot warnings

V-ASM uses the bundled **VASM QAT-trained ShuffleNetV2, 128×192, batch 2** on
Hexagon v65 through SNPE 1.61. All network layers execute on DSP with CPU
fallback explicitly disabled. There is no ONNX/OpenCV CPU network or CPU
confirmation pass. CPU work consists of frame copying, crop preparation, FP32
Softmax, temporal policy and publication. OpenCV uses one thread.

The model and required ARM64 runtime are in
`starpilot/assets/vision_models/vasm/`. `runtime.json` pins the worker and
libraries; the Python backend pins DLC size and SHA-256. Verified model bytes
are passed through a sealed Linux memfd and opened through SNPE's buffer API.
A persistent worker owns the network and a private FastRPC listener. Startup
and inference have bounded deadlines; failure closes both subprocesses and
publishes no evidence. Unsupported hardware or a missing/changed asset leaves
V-ASM unavailable. ARM binaries are shipped; a host build is unnecessary.

Input preparation matches training: project the saved polygon in float32,
extract an even NV12 region, convert to RGB, trim to the exact clipped polygon
bounding rectangle, mask black outside the polygon, mirror camera-left,
letterbox to 192×128 (AREA downsample, LINEAR upsample), divide by 255, then
normalize by `(0.485,0.456,0.406)` / `(0.229,0.224,0.225)`. Padding is black
before normalization. The runner consumes NHWC float32. Both configured sides
share a batch and source timestamp; a one-sided annotation duplicates its crop
but publishes only that side. Output is two binary logits per crop, with class
1 meaning car. Stable FP32 Softmax runs on CPU. No YOLO decoder is involved.

New/reset settings use VASM's tune-selected F0.5 policy: trigger 0.85, release
0.425, rising/falling EMA alpha 0.5/0.15 at 20 Hz, and 0.30 seconds above the
trigger to confirm. EMA uses source-time deltas. Inference starts every 100 ms
(10 Hz) and slows down after unusually long inference. Camera left still
maps to display right. The trigger stays at 0.85 (release 0.425) whatever
confidence is saved, because the saved confidence was tuned on run12's scores.
The saved warning delay (`smoothSeconds`, 0.01-0.5 s) does apply: the DSP
policy is rebuilt with it whenever it changes. At 10 Hz, 0.1 s is a 1-frame
confirmation and 0.3 s is 3 frames. The legacy JSON key `smoothSeconds`
now stores the warning-confirmation duration, shown as “Warning confirmation”
in settings. Existing saved bytes are not rewritten automatically.

The existing default-off feature settings and polygon editor control enablement.
The manager requires onroad state, an enabled valid `VASMPreferences` document,
and the model asset. An absolute `STARPILOT_VASM_MODEL_PATH` override must still
match the bundled model's exact identity. Valid CAN, Drive gear, fresh device
state and the existing cabin VisionIPC stream are required. The producer never
starts a camera or changes OEM blindspot signals, lane-change eligibility or
vehicle controls.

Frames must remain within **500 ms** of BOOTTIME end-of-frame before and after
inference. Paired clocks detect resume. Each side retains its original source
identity and three-second display expiry. Reconnect, stale authority, settings
changes and clock discontinuities clear policy state. Consumers validate the
model/settings identities, sessions, source times and expiry. Historical
curvature-only events cannot produce warnings.

## Building the worker

On AGNOS ARM64:

```
python -m openpilot.starpilot.spot_monitor.build_dsp_runner \
  --assets starpilot/assets/vision_models/vasm
```

The helper uses pinned SNPE 1.61 headers from Git, or an explicit `--headers`
include directory, and updates the runtime integrity manifest after building.

## Backend selection (automatic)
`runtime.py` picks the backend itself; no param decides it (`SpotMonitorRun12` is still registered but unused).

- **Jetson ready** (`jetson_link.JetsonLink.ready()`): run12 (`run12/`) runs on the Jetson. The comma only prepares the
  masked 352x352 crop (`run12/inference.py`, plain OpenCV image ops) and sends it; it never runs a V-ASM network on its
  CPU, and there is no OpenCV DNN / ONNX path anywhere.
- **Otherwise**: the DSP model above.
- **Switching**: start on the DSP model unless the Jetson is ready at startup. A ready Jetson takes over on the first
  ready tick. A Jetson that stops being ready is given up only after 2.0 s of not being ready; during that hold V-ASM
  publishes "no camera decision" (an invalid envelope), never a CPU inference. The DSP model is loaded in the
  background at startup (`backend.DspLoader`) and stays loaded, so the switch is instant; a failed load is retried with
  backoff (5, 10, 20, 40, 60 s) and its worker processes are terminated; `close()` also closes a load that finishes late.
- **Policies**: each backend keeps its own. run12 uses `run12/policy.py` with the saved confidence and delay; the DSP
  model keeps trigger 0.85 / release 0.425 with the saved delay. A switch resets the new backend's policy. A warning
  that was active at the switch instant stays asserted until the new backend asserts that side itself or 1.0 s passes
  (`backend.CarryOver`); nothing that was not active is asserted.
- **Radar pass hold** (`radar_pass_hold.py`, toggle `VASMRadarAssist`) applies on both backends: stepped every tick,
  including the gaps between inferences and the Jetson hold, and ORed into the published sides.
- `observation.py` accepts the DSP model's hash and each run12 asset's hash.
