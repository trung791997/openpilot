# DECISIONS.md (night-star7-vasm-jetson)

Settled decisions for this branch, started fresh on 2026-11-06. Numbering starts at C-001, so these
numbers never collide with the D-numbers on other branches.

## C-001: Brake-onset relief and stop-and-go fix follow the Bosch-A harness, not the Civic alone (2026-10-24)
Decision: `bosch_a_harness(cp)` gates both fixes onto every verified Bosch-A Honda (Civic, CR-V 5G) with its radar available, always on, no toggle. Job's patch gating both fixes behind the Stock Brake Feel toggle was rejected, because that toggle is off on the comma and would have turned both fixes off on the Civic.
Evidence: commit f361d7d4e; PROGRESS entry 2. CR-V behavior is static only, not replayed or driven.
Revisit if: a CR-V 5G route is replayed or driven and shows different brake-onset or stop-and-go behavior than the Civic.

## C-002: Weak-Lead Cap Ease (6.7.9 port) not ported into 7.0 (2026-10-24)
Decision: Do not port the 6.7.9 Weak-Lead Cap Ease into Stock Brake Feel. 7.0 has no weak-lead cap for it to attach to, and a scan of 72 low-speed launches found none of the held-low-then-jump shape it was built to fix.
Evidence: PROGRESS entry 3; Job's scan, dongle 11c8fa231c0499ed, routes 0d/0e/0f/10/13/1a/1f/20.
Revisit if: a 7.0 launch shows a held-low request followed by a step.

## C-003: Radar lead-acceleration smoothing not shipped (2026-10-25)
Decision: None of the screened variants (V1, V2, V2b, V2c, HO) for smoothing the radar lead's acceleration estimate are shipped. Planner-replay fidelity was too low (58-90 %) to trust, and every variant was a near no-op against baseline on the deltas that could be trusted.
Evidence: PROGRESS entry 4; planner replay on routes 23, 13, 0f.
Revisit if: a replay reaches about 80 % fidelity on radar-lead frames, or a drive shows rough braking that traces to aLeadK jitter or a radar-to-model handover.

## C-004: Route 34/37 brake taps get camera corroboration, not a radar-only rule (2026-10-27)
Decision: No radar-only rule (new-track range-rate mismatch, cut-out flag, combined rule, or far-lead onset-ramp variants) is built for the route 34/37 brake taps, because every one also softened real slowdowns. Instead, `WeakLeadBound` bounds a radar lead's authority only when the camera contradicts it (an unconfirmed track closing faster than the camera sees, or a camera lead that has already passed it), shipped default ON for Bosch-A.
Evidence: PROGRESS entries 6, 8, 9; commit 90826c671 (synced); replay on the 19 real brakes and the 747-brake census (all moves softer, none a real in-lane slowdown on stills or the driver's call).
Revisit if: more route-34/37-shaped taps appear that `WeakLeadBound` doesn't catch.

## C-005: CameraSlowBound's camera-match window tightened to max(8 m, 10 %) (2026-10-30)
Decision: `CAM_SLOW_RANGE_M` 10 -> 8 and `CAM_SLOW_RANGE_FRAC` 0.2 -> 0.1, so a camera lead only counts as the radar lead within max(8 m, 10 %). Peter approved after Job's census found 2 false triggers and 1 leaning-false move, all with leads 80-95 m out.
Evidence: PROGRESS entry 12; replay re-run of the 16 movers from the original census.
Revisit if: a new census shows false triggers inside the tightened window, or a real slowdown is missed because of it.

## C-006: Dash map work tracked separately and done in a worktree (2026-10-31)
Decision: The Civic cluster map (`tools/head_unit/`) is worked in the git worktree `/tmp/hu_feed` on this branch, not in the shared `~/openpilot` checkout, as an explicit exception to AGENTS.md §7 approved by Peter. State, open items and resume steps live in `tools/head_unit/aaroad/DASH_MAP_LOG.md`, not in this branch's STATUS/DECISIONS files.
Evidence: PROGRESS entry 13.
Revisit if: another agent needs to edit the same head-unit files from the shared checkout, or the exception is withdrawn.

## C-007: Stock Brake Feel's far cap set to -0.6, gated to a 5 s time gap (2026-11-06)
Decision: The far-lead brake cap (TTC >= 25 s) is raised from -0.35 to -0.6, but only while the nearest lead is within 5 s of time gap; otherwise it stays at -0.35. The owner drove the ungated -0.6 on route 99, found it fine, then asked for the gated version after replay showed it also adding far-lead brakes (-1.58 at an 8 s gap, -1.04 at about 4 mph with the car far ahead).
Evidence: PROGRESS entries 18-19; commits cd4b892e3, 0161545c8; replay, 2.46 h pooled.
Revisit if: a drive shows the gated cap still braking for a car with a 5 s+ time gap, or shows the old light-plateau problem returning inside 5 s.

## C-008: Set Speed Assist removed from the forks (2026-11-06)
Decision: Set Speed Assist is removed from this branch, with its module, tests and both planner hooks deleted. Owner's call after replay: cruise jerk RMS was 0.208 off vs 0.476 on, and the car's own logs on 14 SSA-on units read 0.466 (limited road evidence). The best smoothing attempt, arm R4, recovered only part of the catch-up gain (0.235, keeping 71 % of it) and still braked deeper on slow traffic after an open-road stretch (p78 c78_4: -3.09 vs -2.33 off).
Evidence: PROGRESS entry 15; commit eb9a7e584; sunnypilot #2083, still open upstream.
Revisit if: sunnypilot #2083 lands upstream with a smoothing approach that keeps more of the catch-up gain without the added jerk.

## C-009: Low-speed brake assist (K05N05R1) shipped default ON for Bosch-A (2026-11-06)
Decision: mvl-boston's Bosch low-speed brake integrator is added for Bosch-A harness cars, default ON, to stop the Civic's stop ending in a slow crawl (it delivers 0.2-0.4 m/s^2 less braking than asked below about 2 m/s). Unlike the mvl/replay version, this stopping guard deliberately never makes the output shallower than the planner's command — it rate-limits only the extra brake, not the whole command, because an existing brake-onset test caught the whole-command version cutting a -1.5 request down to -0.002.
Evidence: commit 9e3c9eaaa; replay only (arm K05N05R1): 9b_S0 crawl at 0.5-2 m/s, 12.7 -> 7.2 s; the replay plant does not reproduce the final crawl, so the on-road gain is unmeasured.
Revisit if: a road drive shows no improvement in the final-crawl stop, or shows the extra brake arriving too abruptly.

## C-010: Keep an in-path closing radar lead when the camera's lead jumps away (2026-11-07)
Decision: When both the strict and relaxed camera matches fail, the previous radar lead is kept, not swapped for the camera-only lead, while it has |yRel| < 1.2 m, is closer than the camera's lead, is closing (vRel < 0), and has vLead > -1 m/s. While it is kept, the gross-distance and challenger staleness checks do not retire it. Default ON. The first draft used 1.5 m and had no speed floor. Camera stills showed two next-lane false keeps at |y| 1.44-1.48 and two cross-traffic false keeps while stopped (vLead -6.6 and -9.0). The 1.2 m bound also drops four real leads back to the old behaviour.
Evidence: route 9e seg 24 bookmark (owner drive, build fd3b0ec99d); Job's radard replay; a 46-event census (32 survive) with stills; closed loop on 8 events, where real leads in 82, 84 and 9b are braked for 0.5-1.5 s longer. Replay only.
Revisit if: a road drive shows a brake for a car already out of our lane, at an intersection, or from a glitched radar speed on a kept track.

## C-010: Camera cap for far radar leads the camera contradicts, no position gate (2026-11-08)
Decision: Branch `bob-camera-cap` (not on the car branch yet) adds `CameraCap` after `CameraSlowBound`: a far (>= 50 m) radar lead's vLead/vLeadK/vRel may be raised, never lowered, toward a confident, self-consistent camera lead at the same range (within 30 %) when the camera closes more than 3 m/s slower. It only removes braking, never past the camera's read; dRel, aLeadK and the point are untouched (D-041: publish a bound, never delete; D-042: the 8 m/s^2 slew in and out, no step). A gate on where the camera lead sits against the radar's (at/past it, or <= 5 m past) was tried and dropped: 71 (gap/dRel 0.15-0.32) and b0 17:13 (up to 0.17) overlap, and either gate lost one of them. No radar-only tell separates b0 17:13 (its range slope matched its doppler), which is why the camera is the witness.
Evidence: commit f8b9f99509; replay on the 93b pool, probes 71/8a/b0 and routes a2/a3 (numbers in STATUS and the module docstring); Peter's stills for b0/8a/71; branch code reproduces the prototype exactly (max |X-C| = 0.0000 on 23 groups). Replay only. Cost accepted: 80 seg19 second pulse 0.12 harder.
Revisit if: a road drive shows a real far slowdown braked late because the camera read it slow, or variants A/B/C (aLeadK lift, gap hold < 1, 40 m/s^2 slew-in; branch `bob-camera-cap-variants`) change the residuals on 71, 8a and b0 without new harder brakes.

## C-011: Camera cap also lifts aLeadK toward the camera lead (2026-11-08)
Decision: While the C-010 cap is active, `CameraCap` also raises aLeadK toward the camera lead's a (floored at CAMERA_DECEL_MIN -0.5), never lowering it, slewed at CAP_DA_RATE 10 m/s^2 per second in and out and restarted at 0 on a new track (D-042: no step). dRel and the point stay untouched (D-041). Variants B (hold until gap < 1) and C (40 m/s^2 slew-in) were not taken: they soften four further events (9b seg10, 99 seg15, 84 seg8, a2 seg10) that are not yet judged on stills, and slow the onset of 84 seg4, a real hard stop.
Safer B variants were also tried and not taken (Peter, 2026-11-08): D (hold limited to 1.0 s per engagement) and E (held target tapered from the full gap at 3 m/s to 0 at 1 m/s), alone and combined. No logged feature or simple pair (camera/radar range offset, gap, cam vRel/a/prob, raw vRel, range slope minus vRel, aLeadK, track age, vEgo, dRel) separates the phantom rows (71 s12, 8a s2, b0 s17) from the real ones (a2 s10/s11, 99 s15, 84 s4), so a hold can only be bounded, not targeted. D+E never braked harder than VA, but still softened real far slowdowns by up to 0.5 for up to 2 s (99 s15 -0.60 -> -0.24 over 1.95 s, 84 s4 lead-in -2.79 -> -2.63, a2 s11 -0.62 -> -0.26); its gains were 8a s2 -0.72 -> -0.58 and two events not judged phantom (a2 s22 is a police car pulling off ahead, 9b s10 unseen).
Evidence: replay by Job, 93b pool plus routes a2/a3, default config: 71 seg12 -1.35 -> -0.93, 8a seg2 -0.82 -> -0.72, b0 seg17 t5.7 -0.59 -> -0.11; b0 t51.6 unchanged at -3.40. Nothing brakes harder than the cap alone except 80 seg19's second pulse (+0.20). Full-route fidelity moved <= 0.006 in correlation. Static tests 13/13. Replay only.
Revisit if: a road drive shows a real far slowdown braked late while the camera lead read a > -0.5, or the 80 seg19 second-pulse cost shows up on the road.

## C-012: Camera cap mode setting, VA (default) or D+E (2026-11-09)
Decision: New boolean param `BoschACameraCapHold` (default "0"), a row beside the other Bosch-A toggles on the Long Planner page. Off is VA (C-010 + C-011, unchanged and byte-identical). On is D+E: the VA cap plus a limited tapered hold. With the gap floor dropped, a gap above CAP_GAP_MIN (3 m/s) targets the gap as before; while dv > 0, the gap is above CAP_GAP_HOLD (1 m/s) and at most CAP_HOLD_T (1.0 s) of hold has been used, the target is gap * (gap - 1) / (3 - 1); otherwise 0. hold_t resets on a new track and whenever dv <= 0, and deliberately not when the gap re-crosses 3 while dv > 0. The dv/da slews and the aLeadK lift are unchanged. radard reads the param once at construction (only an exact saved "1" is on; missing or malformed is VA), so a change applies on the next drive.
Evidence: replay by Job (variants D+E, see C-011): never brakes harder than VA; softens real far slowdowns by up to about 0.4 m/s^2 for up to about 2 s (99 s15 -0.60 -> -0.24 over 1.95 s, a2 s11 -0.62 -> -0.26, 84 s4 -2.79 -> -2.63); cuts more residual phantoms (8a s2 -0.72 -> -0.58). Static tests only for the setting; not road-validated.
Revisit if: a road drive with D+E on shows a real far slowdown braked late, or D+E removes no phantom that VA leaves on the road.

## C-012 follow-up: camera cap hold is the only mode; toggle and VA branch removed (2026-11-11)
Decision: `CameraCap` always runs D+E (the 1 s tapered hold, CAP_HOLD_T 1.0 s, CAP_GAP_HOLD 1.0 m/s). The `BoschACameraCapHold` toggle, its radard read, the `BoschALeadPolicy` / `CameraCap` constructor argument, the settings row and descriptions, and the plain VA branch are removed, at Peter's request. The param key is also removed from `params_keys.h`: nothing reads it, an unknown stored file is ignored (`Params::clearAll` deletes files that are not in the key table), so a device with `BoschACameraCapHold` stored is unaffected. Every evidence comment on the constants is kept.
Evidence: same replay as C-011 / C-012 (D+E never brakes harder than VA; softens real far slowdowns by up to about 0.4 m/s^2 for up to about 2 s). Static tests only (the former hold-with-toggle-on tests now run on the default `CameraCap`); not road-validated.
Revisit if: a road drive shows a real far slowdown braked late by the hold.

## C-013: Held-vRel range-slope bound (2026-11-11)
Decision: While the parser holds a far point's vRel without measuring it (`direct` False), and dRel >= 50 m, vRel <= -4 m/s, the track's own range slope >= -1 m/s and the slope exceeds the held vRel by >= 8 m/s, continuously for >= 0.3 s, and the lead is not urgent (urgency_v_rel + reversal-bound `urgent()`: < 30 m or TTC < 4 s), the published vRel/vLead/vLeadK are raised to min(slope, 0) - 1 m/s. It only raises, never deletes the point, and leaves dRel, aLeadK and track.vRel raw (D-041). It runs before the weak-lead, reversal and camera bounds. The radar's own measurement wins the cycle `direct` returns. Switch: `HELD_VREL_SLOPE_BOUND_ENABLED` in radar.py. Ported from b7468b5c2c on the unify stack.
Evidence: scorecard ep26 (00000071--37216af48f seg 9, PHANTOM): track 58 at 82-85 m held vRel -9.51 for ~1.8 s while its range opened at about +2 m/s; the planner braked to -1.11. Job's scorecard on the unify stack vs replay_unify6 (36 routes, 1141 episodes): 0 harder, 0 later, 3 softer (ep26, ep909, ep922, all PHANTOM, each loses its brake); ep1133 (REAL_MILD) and every REAL row unchanged; the 280-episode second set is row-identical. Replay only (open-loop), and on the unify stack: this car-base port has static tests only (9/9) and has not been replayed.
Revisit if: a road drive shows a real far slowdown braked late while the radar point was unmeasured.

## C-014: ICBM ported back, stock-ACC button walking (2026-11-28)
Decision: On Honda Bosch stock ACC (`openpilotLongitudinalControl` False) with radar, `Icbm` presses SCM_BUTTONS 0x296 RES_ACCEL / DECEL_SET so the dash set speed follows a target (the old branch called this redneck cruise; the constants and their evidence comments are copied unchanged). Target reading is behind `planner_target()` in `icbm_caller.py` (lead path only, plan may only lower, no raise path above the driver ceiling). The ceiling is `VCruiseHelper.v_cruise_kph`, adopted from the stock set speed while disengaged (the Subaru software-cruise precedent) and raised only by a driver button or a gas release above it. Frames carry the car's SCM_BUTTONS counter + 1 for 2 car frames per press (D-065, route 25b); cancel and resume always win over ICBM. All inputs (plan, radar, model) must be fresh within 150 ms or nothing is sent. Gated by Param `ICBM` (default off, read once at card init). No panda safety param, no firmware or capnp change (0x296 bus 1 is already in the non-long Bosch TX allowlist). The old toggles `icbm_far_lead`, counter sync and set-speed-on-gas-release are always on.
Evidence: unit tests only, ported plus new (counter sync, gas override, target functions, caller freshness / driver-hold / closing lead / ceiling, carcontroller priority and counter, VCruiseHelper ceiling). No replay of the new caller and no road drive. Whether injected presses re-enter `CS.buttonEvents` (and so lower the ceiling) is not verified; the old design implies they do not.
Revisit if: a drive shows the set speed walked above the driver's, a press storm, or the ceiling creeping down on its own.

## C-015: Camera-bank glitch brake on route 0000011f seg 13 accepted, no fix (2026-11-30)
Decision: Peter accepted this one; no code change on this branch or on PTM testing. Event: route 0000011f--a7ccb2bd9c seg 13 (build a4f0b38435), lead0 aTarget -2.76, aEgo -3.07. Camera-bank track 12 (0x280-0x2FF on bus 2, the `radarTracks` source on this car, not the radar) ramped vLead 17.96 -> 12.53 m/s over 0.75 s. XCP slot 39 (the same object) and the model stayed smooth. In `starpilot/car/honda/radar.py` (a4f0):
- the XCP dv gate (:208-218, 3.0 m/s) dropped the assist;
- the bank-only `base_kf` went to about -4.8;
- the handoff reseed (:866) seeded -4.61;
- the publish clamp (:322, -3.0) pinned aLeadK for 0.55 s.
PTM testing (biscuit cadf09bad8: same `bosch_a_radar.py` and `radar_interface.py`, no XCP) gives -3.12 on the same input. XCP softened the car build.
Evidence: replay (harness monkeypatch, sim-vs-log aEgo corr 0.998) and static log statistics, in `~/longsim_frames/r11f_seg13/` on Bob's machine. None of these fixes worked:
- step bound on bank input, also on the published value: best -2.60 car, -2.92 PTM;
- range-slope check: failed;
- bounded :866 reseed: pin 0.55 -> 0.30 s, aTarget unchanged, fired 40 times in 3 segments;
- keeping locked XCP when it shows less closing: 2 XCP outliers in the softening direction in the log scan;
- model-witness bound: inert, because the same-object test rejects the glitch frames;
- bank-vs-model or bank-vs-XCP range gap: the model range runs 10-20 m long here before the glitch. The only threshold that flags 0 of 18 real brakes clears seg 13 by 0.28 m and fires on 5% of normal frames. The others flag 5-14 of the 18 real brakes.
The ramp (about -7 m/s²) is physically plausible, so physics bounds cannot separate it from a real brake. Rate: the latest 25 routes held 1.6 engaged radar-lead hours with 31 bank glitches at 2 m/s (41 raw entries in the JSON). Only seg 13 gave aTarget below -2. Unapplied fix diffs are in `fix/patches/` and `witness/patches/`.
Revisit if: another bookmark shows a bank glitch braking below -2 m/s², or the bank feed, the XCP pairing or the :866 reseed changes.

## C-016: V-ASM defaults to ATMv3's DSP model; run12 + Jetson offload kept behind SpotMonitorRun12 (2026-12-16)
Decision: `spot_monitor/runtime.py`, `inference.py`, `policy.py`, `observation.py`, `dsp.py` and the native prep are ATMv3's files (vasm.dlc via SNPE, ATM's EMA policy). The saved confidence (0.90, set for run12) is ignored on the DSP path, which keeps ATM's trigger 0.85, released below 0.425. Update 2026-12-17: the saved warning delay (smoothSeconds) now applies on DSP too; runtime rebuilds WarningPolicy(threshold=0.85, smooth_seconds=saved) when it changes (07250268a2). Default stays 0.3 s; a shorter delay is a weaker debounce (0.1 s = 1 frame at 10 Hz). Bob's run12 (tri-class ONNX, CPU, Jetson V-ASM offload, radar pass hold) lives in `spot_monitor/run12/`; BOOL param `SpotMonitorRun12` (default 0) routes `runtime.main()` to it, read once per process start. The Jetson V-ASM link is only created in `run12.inference`, so the DSP path never starts it; `jetson_link.py` stays for the sign reader's Jetson net.
Evidence: static only. Tests that run here pass (spot_monitor, 3 new selection tests); cv2 and Linux-only DSP tests could not run on this Mac. Not run on the comma 4 DSP.
Revisit if: the DSP model's trigger needs the Galaxy slider, the delay sweep on logged DSP scores (tools/vasm_dsp_replay) shows a different delay is better, or run12 is retired.

## C-017: V-ASM backend is automatic: Jetson ready -> run12 on the Jetson, else the DSP model; never the comma CPU; radar PassHold on both (2026-12-17)
Decision: Owner rules (2026-12-17). `SpotMonitorRun12` is ignored (key still registered; params_keys.h untouched; its Galaxy text now says the backend is automatic and the key unused). `spot_monitor/runtime.py` is the one producer: it starts on the DSP model (vasm.dlc via SNPE) unless the Jetson link is ready at startup, switches to run12-on-Jetson on the first ready tick, and goes back to the DSP model only after the Jetson has been not ready for 2.0 s; during that hold it publishes "no camera decision" (never a CPU inference). The DSP model loads in the background at startup and stays loaded (failed loads retry with backoff 5/10/20/40/60 s and their dsp_runner processes are terminated; close() also closes a load that finishes late). The run12 CPU path is removed: `run12/runtime.py` and the OpenCV `readNetFromONNX` model are deleted, `run12/inference.py` keeps the asset identity check, the crop preparation and a Jetson-only scorer. Each backend keeps its own policy (run12: `run12/policy.py` with the saved confidence/delay; DSP: trigger 0.85 / release 0.425 with the saved delay). A switch resets the new backend's policy and keeps a warning that was active at the switch instant asserted until the new backend asserts that side or 1.0 s passes; nothing inactive is asserted. Radar PassHold (VASMRadarAssist) now applies on both backends exactly as run12/runtime.py applied it: stepped every tick including gaps, applied to the published state. `observation.py` already admitted the DSP sha and both run12 shas; unchanged. Supersedes the SpotMonitorRun12 routing in C-016.
Evidence: static only. Tests with a fake Jetson link, fake DSP model and fake clock (tests/test_backend.py, test_auto_backend.py, run12/tests/test_inference.py); run on a Mac with stubbed params/messaging, not on the comma 4 DSP and not with a Jetson attached. A Jetson that stays "ready" but never answers gives no decision indefinitely (no timeout-based fallback yet).
Revisit if: a Jetson that is ready but silent is seen on the road (count failed answers toward the hold), the 2.0 s hold or 1.0 s carry feel wrong in a drive, or the DSP model's load time makes the first seconds after start decision-less.

## Entry format
```
## C-NNN: <title> (YYYY-MM-DD)
Decision: ...
Evidence: ...
Revisit if: ...
```

## C-018: A too-far XCP range is bounded by confident vision (2026-12-22)
Decision: while vision has prob >= 0.9, is within 30 m, is laterally on the lead and reads nearer than XCP by more than max(3 m, 15 %), publish min(XCP, max(vision, camera list)). The lead is never dropped or moved farther; vRel stays XCP. Requiring the camera list as a second witness was rejected: many bad stretches are native XCP tracks with no list point.
Evidence: replay of 000001db, 1d9, 1cb, 1d0, 1d8, 1cc. Radar-lead frames > 3 m and > 20 % past the camera: 7.0 % before, 4.8 % with the second witness, 0.5 % without it. 0 leads lost. The metric uses the same camera as the bound, so part of the drop is by construction. In the open-loop planner replay the extra braking stayed under 0.6 m/s^2, all of the > 0.3 cases being stop holds. A handoff to the camera can move by a few frames.
Revisit if: a drive shows early braking where vision under-reads a lead inside 30 m.

## C-019: The stop hold also covers a camera-only lead, in its own instance (2026-12-22)
Decision: a second `BoschAStopGap` instance also accepts a camera lead (prob >= 0.9, inside 8 m, not pulling away) and may start under 0.5 m/s inside 6 m of a stopped lead. The two are combined by min/or. Sharing one gap memory was rejected: a shorter camera range opened the gap-growth release up to 0.75 s early.
Evidence: 000001db 16:50, the lead was camera-only, the model's shouldStop flickered 7 times and the car crept to 1.9 m. Replay holds from 1010.7 s on. No earlier release than before on 6 routes; two launches 0.15 and 0.30 s later. Open-loop, so the real stopping gap is not known.
Revisit if: takeoffs feel late behind a close lead, or the car still creeps.

## C-020: The launch gain learns with ECON on, one gain for both modes (2026-12-22)
Decision: `LaunchGainLearner` no longer skips launches with the ECON profile active. It compares the achieved accel with the ECON-scaled command that was sent. There is one saved gain (`HondaLaunchGain`) for ECON on and off; a second ECON slot was not added, because Peter drives in ECON most of the time.
Evidence: route 000001ea seg 41-47, ECON on (sent accel was exactly 0.85 of the request in the launch window), gain stuck at its 1.4 maximum: 3 launches averaged 0.33-0.58 m/s^2 more than was sent, and gas halved in one step when the window closed. Learner replayed on those launches: 1.4 -> 1.1. Open-loop, not driven.
Revisit if: launches lurch or feel weak after switching ECON, or the gain sits at its 0.9 floor and still over-delivers (the ECON gas factor is 0.71, so some step at the window end remains).

## C-021: Less gas for small requests at 1.5-9 m/s, Civic only (2026-12-22)
Decision: `civic_creep_trim` takes up to 0.25 off the gas table input (136 gas, about 0.19 m/s^2) at 3-7 m/s for requests up to 0.3 m/s^2, fading out by 0.65 and outside 1.5-9 m/s. Launch window, brake decision and gas on/off timing are unchanged. A gas-factor change was not used: requests of 0.5 and up were about right, and the factor scales everything.
Evidence: route 000001ea seg 41-47, the car ran 0.20-0.28 m/s^2 over small held requests at 2-8 m/s. Open-loop replay: mean gas 184 -> 69 at 3-7 m/s for small requests, identical above 9 m/s, 0 brake ticks changed, 74 gas on/off edges both ways. Closed-loop model (assumed planner feedback, linear gas response): over-delivery 0.22 -> 0.13-0.14, brake time 110 -> 96-99 s, brake starts 39 -> 38-40, so no fewer brake taps predicted. Not driven.
Revisit if: the car feels lazy or leaves a growing gap in creeping traffic, or stalls on an uphill crawl.

## C-022: Coast to Set Speed and Coast Behind Far Cars, two switches, both off (2026-12-23)
Decision: port both rules from Biscuit-Labs PR 406 (EdwardApollo). `HondaCoastToSetSpeed` limits cruise braking to the learned coast decel after the set speed is lowered. `HondaLeadCoast` limits the lead plan the same way while a far lead still leaves enough gap. Stop, curve, e2e and FCW braking is never limited. The PR's `mpc.source == cruise` check was removed: `mpc.update()` sets the source to a lead first, so the rule never ran in normal driving.
Evidence: the 2026-12-23 replay (273 spots, about +0.2 mpg) used the StarPilot planner. Peter's car runs the stock planner (`UseStarPilotLongitudinalPlanner` off), so those numbers do not apply to it.
Ported to the stock planner 2026-12-24 (`honda_coast.py`, `upstream/planner.py`). Replay on that planner, routes 000001e3, 000001e9, 000001ea, 000001f6, 409 engaged miles; with both off it matched the logged target (median error 0.004-0.017 m/s^2, p95 up to 0.19). Modelled mpg with both on: 39.13 -> 39.17. Coast to Set Speed changed 1 spot. Coast Behind Far Cars changed 214 spots; in the modelled drive it braked more than 0.1 m/s^2 harder later in 26 spots, more than 0.3 in 1. Worst gap: 1ea segment 124, a lead slowing to about 16 mph, 0.96 -> 0.54 s (closest about 8 -> 4 m). The model reuses the recorded lead and e2e output, so e2e does not react to the smaller gap. Not driven.
Tuned 2026-12-25 (Peter): Coast Behind Far Cars now counts a slowing lead's own braking (`aLeadK`; a speeding-up lead gets no credit), and the predicted gap must stay at or above the chosen follow distance (follow time * lead speed + 6 m, never under 1 s or 20 m). Same replay, 486 engaged miles (1f6 had more segments uploaded), so the totals below are not the same miles as above: 147 spots, 0 braked more than 0.1 m/s^2 harder later, 0 time-to-collision flags (4 before). 1ea segment 124 is no longer among the worst cases. Lowest headway per route dropped 0.02 s at most (0.86 -> 0.84); the largest single drop in the listed worst spots was 0.11 s (1.95 -> 1.84). Coast to Set Speed: 1 spot. Modelled fuel saving about 0.04 %, so this is for smoothness, not mpg. Not driven.
Changed 2026-12-24 (Peter): both switches are on the longitudinal settings page and change while driving; plannerd reads them once a second. Static and unit tests only.
Revisit if: the car brakes late or harder behind a slower lead, or overshoots a lowered set speed.

## C-023: Ease from the launch gain to the learned gas factor over 0.5 s, Civic only (2026-12-23)
Decision: when the launch window ends normally, the gas factor moves from the launch gain to the learned factor over 0.5 s instead of in one tick. The gas learner stays frozen until then. A cancel or driver pedal still drops the launch gain at once. Gas inside the window and what the launch learner measures are unchanged.
Evidence: 12 launches from 2026-12-22 (routes 000001e4, 000001e9, 000001ea, 000001eb): logged gas fell by 200-530 counts in one step at the end of every window. Open-loop replay at gain 1.4 with ECON on: largest one-tick drop, median 350 -> 49; modelled peak jerk 1.04 -> 0.62 m/s^3; modelled extra speed 0.12 m/s median, 0.21 max; 0 brake ticks changed. A 1.0 s fade gave 44 counts and 0.25 m/s, so 0.5 s was kept. Not driven.
Revisit if: takeoffs feel like they run on too long, or a step is still felt about 1 s after moving off.

## C-024: Gas follows the request at the full table slope from 9 m/s up, Civic only (2026-12-23)
Decision: `civic_request_slope` adds (1 - learned factor) x (request - pivot) to the gas table input, so the learned factor sets how much gas holds speed but no longer weakens the response to the request. Fades in over 7-9 m/s, where C-021 fades out. Off when the factor is 1 or more, and during the launch window and its fade. Gas that was on never goes to zero. The brake decision is unchanged. Pivots 0.55/0.40/0.20/0.15 m/s^2 at 12/18/25/32 m/s are the requests where the learned gas was already right.
Evidence: routes 000001e3, 000001e4, 000001e9, 000001ea, 000001eb (ECON on, 26.5k half-second windows). The needed slope was 0.93-1.25 of the table in both the fit and the held-out drives; the learned factor sat at 0.61-0.97. Open-loop replay with a linear gas response, above 9 m/s: error when asked to slow uphill 0.23 -> 0.13 (1e9), 0.25 -> 0.10 (1ea), 0.32 -> 0.18 (1eb), 0.11 -> 0.03 (1e4), 0.14 -> 0.12 (1e3); requests above 0.6 on 1ea -0.16 -> -0.07; 0 brake ticks changed; gas on/off flips about the same. When the planner drops its request in one tick the gas step is larger (worst on 1ea 223 -> 302). Not driven. ECON-off slope not measured.
Second replay, C-023 and C-024 against 2d84429d85 on all seven engaged 2026-12-22 routes (5.2 h), modelled acceleration fed back to the learners, above 9 m/s: slowing uphill +0.18 -> +0.10, slowing on flat or downhill +0.06 -> +0.02, steady climb +0.07 -> +0.05, requests above 0.6 -0.08 -> -0.02; gas on/off flips 1753 -> 1549; 25 brake ticks changed, each run 1-3 ticks long. The gas offset learner answers the lower gas by learning higher and reaches its 0.2 cap on 1e9 and 1ea, which gives back part of the gain.
Not done: hill gain 1.1 -> 0.9. It removed only another 0.02-0.04 and would also cut launch gas uphill, which was not measured.
Revisit if: the car surges or feels jerky when the request changes at speed, or loses speed on a steady climb.

## C-026: The Bosch radar is silenced only after the engine has run for 11 s (2026-12-23)
Decision: selfdrived stays uninitialized ("System Initializing") on a Honda Bosch car with openpilot longitudinal while the engine is off (`ENGINE_RPM` < 400) and the car is below 1 m/s, and for 11 s after that ends. Card sends the radar disable, and its first ACC frame, only after selfdrived is initialized, so the radar keeps sending its own ACC until then and the two never overlap. A car whose engine is already on at the first valid carState waits no longer than before. Hybrids (can be ready with the engine off), radarless Bosch, stock longitudinal, replay and a selfdrived restart mid-drive are excluded. The 10 s safety-mode allowance starts at the end of the wait. Nothing is written to the radar.
Cost: with the ignition on and the engine off there is no openpilot steering or control. If the car moves with no engine rpm on CAN, the wait ends 11 s after it passes 1 m/s.
Evidence: limited road evidence, Civic radar 36802-TBA-A150, routes 000001b2 to 000001ed. Engine on when silenced: 44 of 44 had XCP targets in the first minute. Engine off: 13 of 13 had none, and 6 of those checked after a later start still had none (1e0 and 1bd while driving). Shortest engine-on time before silencing was 11.05 s; shorter is untested. In the logs checked the engine was already on at the first carState of normal starts. An Accord with radar 36802-TVA-A160 did the same, one drive each way: engine off when silenced, 0 of 52,737 `xcpRadar` messages had targets; engine on for 8.4 s, 28,823 of 28,829 did. The fix itself: static tests and log replay only, not driven. That the radar holds a stale engine state is an inference (unrealJune's openpilot fork reports the same on a TGV-A060 radar), not proven on A150.
Revisit if: a drive that waited for the engine still has an empty target list, or the wait shows up on a normal start.

## C-027: The lead hold and the early confirm respect the native gate (2026-12-25)
Decision: port Biscuit-Labs PR 416 (EdwardApollo). A radar-only XCP track that `_lead_policy_native_gate` rejected this frame can no longer become leadOne through the hold or the early confirm. The track stays in the published list. Camera tracks and moving radar-only tracks are unchanged.
Evidence: the PR reports one false 3.5 m/s^2 brake request on an Accord. Here, static: the new tests fail on the old code, 103 lead tests pass. Replay of routes 000001f6 to 000001f9 (382,150 frames, 4.8 h engaged): no lead changed, so this car's drives have not exercised the fix.
Cost: a real stopped car that only the radar sees can be picked up later (PR: 79 m instead of 113 m in one approach at 46 km/h with the camera list removed).
Revisit if: the car brakes late for a stopped car the camera list did not carry.

## C-028: The Civic wind factor and the gas offset learner stay as they are (2026-12-25)
Decision: change neither. The audit proposed a fixed wind factor of 1.0 on the Civic (it is learned below 8 m/s but also shapes highway braking), and pausing the gas offset learner while the C-024 request slope is active.
Evidence: replay of the 2026-12-22 to 12-24 routes with the modelled acceleration fed back (1.64M engaged ticks; 1e9, 1ea, 1ee-1fe). Fixed wind factor: brake on/off differs on 0.066% of ticks, brake request by at most 0.15 m/s^2. Paused offset, above 9 m/s: slowing uphill +0.135 -> +0.094 and steady climb +0.085 -> +0.037, but holding speed (70% of the time) gets worse, average error 0.065 -> 0.090 m/s^2. The car's own gas offset is not in the logs, so the replay does not track it on long drives.
Revisit if: the gas offset is logged on a drive, or a climb still overshoots the request.

## C-030: A braking lead bounds the HumanFollowing path (2026-12-26)
Decision: while aLeadK + 0.5 is negative, the lead path is the lower of the HumanFollowing path and the raw extrapolation of that value, limited to -1.5 m/s^2. It applies to both planners. The 2.0 s closing-TTC hand-back stays.
Evidence: closed-loop replay, not driven. A CR-V 5G (Honda-ATM-Testing, StarPilot planner, e2e) braked late for a car whose aLeadK read about -1.95 for 3 s, because the model had it speeding up by up to 1.9 m/s within 4 s. Smallest gap 3.9 -> 8.1 m, lowest TTC 1.7 -> 3.6 s, peak -3.16 -> -3.23 m/s^2. Stock planner with e2e on 51 stops (24f, 251, 1ea, 1ef, 1f5, 1f8, 1fb, 1fe; 1f2 and 1fd had none): two peaks more than 0.3 m/s^2 deeper, both on 1ea at about 10 mph (-0.67 -> -1.04 and -0.90 -> -1.22) with no useful gap gain. Median peak on 24f -2.09 -> -2.22, on the others within 0.02.
Rejected: raising the closing-TTC hand-back to 3 s (no frame changed on 24f and 251; the CR-V stop peaked at -3.50 for a 5.2 m gap), and dropping HumanFollowing whenever the lead brakes (brings back the -3.5 peaks of STATUS 62/63). No -1.5 limit: short aLeadK spikes of -3.5 to -4.4 brought back the same -3.5 peaks. A margin below 0.5: more gap, but harder braking in ordinary stops.
Revisit if: a drive shows firm braking in slow traffic that the gap did not need, or a late brake while aLeadK is already below -1.

## C-031: A fresh SET or RESUME renews the lateral grant after a rejected engagement (2026-12-29)
Decision: port the StarPilot fix (924303748, via Honda-ATM-Testing) for Biscuit-Labs issue 446 in the Honda panda safety code, and rebuild every panda image and libpanda from it.
Evidence: static safety tests only, not driven. RESUME without a set speed left controls_allowed on while its lateral grant expired; a later SET got no new grant, so CANCEL removed lateral and gave Controls Mismatch. The new test fails 14 configurations without the fix and passes with it.
Build: scons from the repo root, not from panda/ (file paths are embedded). The unmodified tree reproduced the committed images byte for byte first. The panda_paired images were still the StarPilot 7.1.3 build; they are now current too.
Revisit if: Controls Mismatch still appears after CANCEL.

## C-032: The AEB probe reads the A150 addresses (2026-12-31)
Decision: read demand and state at 0x4001871C (4 bytes: demand in bytes 0-1, state in byte 3), decel at 0x400396FC and flags at 0x40039700. The old addresses were 0x40019040, 0x4003971C and 0x40039720. Read-only, still 5 Hz.
Evidence: static, from this car's own A150 flash dump. Startup sets r13 to 0x4001F6EC, not 0x40020000. The code that stores demand and state matches the A160 code at one place only and uses r13-28624 and r13-28621. The 0x1DF struct base is 0x20 lower than on A160.
Effect on old logs: every aeb_probe value logged before this change came from unrelated memory (always F801FC, 0, 0) and says nothing about AEB. aeb_raw is now 10 bytes instead of 9.
Unknown: what state values 1, 2 and 3 mean, and whether the radar runs its AEB logic while it is silenced.
Revisit if: a drive shows the same constant values, or a real AEB event is logged.

## C-033: Bosch-A brakes earlier; the car ahead of the lead is published as leadTwo (2026-12-31)
Decision: take the 12 late-braking commits tuned on a CR-V 5G: brake build starts sooner for a hard-braking lead, 0.25 s actuator delay, softer final stop, gas eased off before the brake, second XCP lead with guards for reused slots and for cars leaving the lane, relaxed follow gap 1.75 s.
Evidence: closed-loop replay only, not driven. This Civic, 11 drives, 303 engaged minutes, 142 planned brakings: -1 m/s2 reached 0.34 s sooner, smallest gap +0.68 m on average, contacts 0 before and after, peaks past -3 went from 5 to 4.
Cost: brake steps over 3.2 m/s3 went from 78 to 108, median build jerk from -0.84 to -1.01 m/s3.
Revisit if: the brake onset feels abrupt on the road, or the car brakes for a car that is not in the lane.

## C-034: A cut-in keeps the second lead slot (2026-12-31)
Decision: a leadTwo more than 3 m nearer than leadOne stays leadTwo; the car ahead of leadOne no longer replaces it. The hidden car ahead is not published while the cut-in is there.
Evidence: synthetic cases at 35 and 60 mph lost the cut-in before and keep it now. 3 m: about 99% of vision leadTwos nearer than leadOne in 17 replayed drives are within 2 m of it, which is leadOne read twice. Radar replay of the same drives changes leadTwo in 2 cycles and leadOne in none, so no recorded drive exercises a real cut-in. Not driven.
Revisit if: a cut-in is still missed; the reported misses at very slow speed are not explained by this.

## C-035: A car moving into our path from the side lane becomes leadTwo (2026-12-31)
Decision: a side-lane XCP car (the existing adjacent-lead test) that moves toward our path at 0.4-3 m/s for 12 cycles and will be within 1 m of it in 2.5 s is published as leadTwo, unless leadTwo needs braking first or the car is less than 3 m nearer than leadOne. It keeps the slot through 1 s dropouts. leadOne is never changed. The track's measured distance is published unblended.
Evidence: radar replay of 17 drives: leadOne unchanged in every cycle, leadTwo changed in 455 cycles, about 20 events, none on 9 drives. The offline prototype fired 20 times: 17 looked like cut-ins in the logged data, 14 of which became leadOne, median 0.85 s later. 3 fires were false. Corrected 2027-01-01: that count came from data, not video; the video check is in C-037 and is much worse. The thresholds were tuned on these same drives, so expect worse on new ones. Not driven.
Limits: on the Civic drives the planner gains little (one cut-in brakes 0.1 s sooner), and one late cut-in is still missed.
Revisit if: the car brakes for a car that stays in its lane, or a cut-in is still picked up late.

## C-036: The brake build follows the need; gas eases off while no lead closes (2026-12-31)
Decision: outside the stock-feel law with time left, the build limit runs from 2 to 5 m/s3 with the decel needed (1.5-3 m/s2), or with the target (1-2.5 m/s2) when no lead closes. It is 5 at once for a lead braking at 1.94 or harder, and under the 2 s TTC floor. The early-stop build while the camera sees the lead not braking is 2 instead of 3. With no lead closing faster than 0.5 m/s, throttle comes off at 2 m/s3.
Why 1.94: BoschALeadPolicy holds a hard-braking lead at -1.95 for about 0.3 s, and hard stops are decided in that time. Terms that reached 5 only at harder lead braking added up to 11 contacts in 700 simulated hard stops.
Why a limit at all: without one the target stepped -0.6 to -1.65 in one frame; stock's own p98 is 2-3.4 m/s3 (STATUS 220).
Evidence: planner replay of 11 Civic drives, 303 engaged minutes, contacts 0 before and after. 50 ms cycles steeper than the limit:
| code | >2.5 | >2.8 | >3.2 | >4 |
|---|---|---|---|---|
| C-033 | 321 | 289 | 108 | 88 |
| this | 109 | 95 | 75 | 67 |
18 of the >3.2 cycles are at standstill in both. Moving only: 90 to 57. 700 simulated hard stops: 166 contacts before and after, impact speeds identical. CR-V, 6 drives: >3.2 from 82 to 79, contacts unchanged, smallest gap of one stop 2.0 to 1.9 m.
Cost: -1 m/s2 is reached 0.04 s later on average, smallest gap -0.07 m. In 1667 simulated variations of real events, contacts go from 98 to 99 (a 0.13 m near miss becomes a 0.2 m/s touch), and 3 impacts are more than 0.3 m/s faster, at most 0.73. The two of these that were traced lose it in the slower build at 1.6-2.3 s, not in the gas ease. Not driven.
Rejected: a gas ease that also holds while a lead closes (1 more contact in the hard stops), and slower builds for a hard-braking lead.
Revisit if: a stop feels late in its first half second, or the brake onset still feels abrupt.

## C-037: A side-lane car is published only once it is within 0.5 m of our lane line (2027-01-01)
Decision: the C-035 rule still counts a car moving toward our path, but publishes it only when its centre is at most 0.5 m outside our lane line, read at the car's distance. Before that it stays one cycle short.
Evidence: 46 picks by C-035 and C-038 together on 17 drives were checked on video: 10 real cut-ins, 35 not, 1 unclear. The pushed C-035 rule braked for two semis that stayed in their lane (+0.28 to -1.35 and +0.11 to -0.50 m/s2). Their gaps to the line were 0.86 and 0.74 m; the real cut-ins were at 0.01 to 0.59 m. With the limit both semis are gone and all 10 real cut-ins are still picked, the slowest 0.11 s later. leadOne is unchanged in every cycle. Planner replay of 11 Civic drives: sharp brake steps 75 before and after, contacts 0. Replay only, not driven.
Limits: the limit was tuned on these same drives, and 0.15 m separates the semis from the slowest real cut-in. Cars that are not cutting in are still picked; on the Civic drives those of this rule add at most 0.12 m/s2 of braking.
Revisit if: the car brakes for a car that stays in its lane, or a cut-in is picked up late.

## C-038: A car entering between us and leadOne while the camera switches to it becomes leadTwo (2027-01-01)
Decision: Jguytech's CutInDetector (Biscuit-Labs PR 451) runs before the C-035 rule. It picks an XCP target near our path when the camera lead is leaving leadOne, and keeps it until it leaves. leadOne is never changed.
Evidence: radar replay of the same 17 drives: four real cut-ins on the Civic are picked up 0.3 to 0.55 s sooner than with C-035 alone. Two of them brake 0.27 and 0.40 m/s2 harder. Contacts 0 and sharp brake steps 75, unchanged. Replay only, not driven.
Cost: on 000001d8 at 554 s it brakes to -2.0 instead of -0.45 m/s2 for a slower SUV 9 to 21 m ahead while this car changes lane. The SUV really moves into our path, so a movement check does not remove it.
Revisit if: the car brakes hard for a car in the lane it is leaving or passing.
