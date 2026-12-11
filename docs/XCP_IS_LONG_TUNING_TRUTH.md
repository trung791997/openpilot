# XCP radar is the reference for longitudinal tuning

**Decided 2026-12-11.** Evidence: replay only (no road validation yet).

## Rule

Tune and evaluate longitudinal behaviour against **XCP radar**. XCP is the only
independent ranging sensor on Bosch-A Hondas: the 0x280-0x2FF "radar" object list is
Honda's camera (see [BOSCH_A_OBJECT_LIST_IS_CAMERA.md](BOSCH_A_OBJECT_LIST_IS_CAMERA.md)),
so camera bank and comma vision agreeing with each other is not independent confirmation.

## Roles

| Source | Role |
|---|---|
| XCP radar | Owner of lead distance (dRel) and closing speed (vRel); the reference any long change is measured against |
| Camera bank (0x280-0x2FF) | Lead identity, in-lane / cut-in decisions (yRel agrees with XCP, corr 0.98), pairing XCP to a car, close-range (< 20 m) distance, fallback |
| comma vision | Corroboration for lead existence, fallback |

XCP never creates a lead on its own; a camera-bank or vision lead must exist. When XCP
drops out or is disabled, fall back to camera bank / vision with an eased handoff (no step,
no frozen value).

## Why (replay, route A = CR-V, route B = 2019 Civic; error = source minus XCP)

| XCP range | Camera bank, A | Camera bank, B |
|---|---|---|
| 20-40 m | -1.1 m | -2.1 m |
| 40-60 m | -3.1 m | -3.2 m |
| 60-80 m | -4.5 m | -13.0 m |

- Comma vision reads about +0.8 to +2.6 m long.
- Camera bank and XCP yRel agree in sign and correlate at 0.98, so the error is in range scale, not in which object is being tracked.
- Route B at 60-80 m is unexplained.

## XCP features not yet used (to evaluate in replay before any code)

- `ax_mps2` with `trust_accel`, as a measured lead acceleration in place of the KF-derived aLead
- `vyRel`, for earlier cut-in and cut-out detection (the camera bank must still agree on lane)
- Earlier far-lead distance (> 60 m), once vision corroborates the lead
- Behaviour on stopped and slow leads
