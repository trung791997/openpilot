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

- Behaviour on stopped and slow leads

## XCP features tested and not useful (replay, routes A and B, 2026-12-11)

- `vyRel` for cut-in/cut-out: too noisy and laggy. Correlation with the 1 s yRel slope is
  0.32 (A) / 0.46 (B), it carries 15-34% of the real lateral speed and lags ~0.4-0.5 s.
  Steady-following |vy| p90 is 0.09 (A) / 0.38 (B) m/s. A vyRel detector caught 13-21% of
  cut-ins at 100-700 false alarms/h, no better than the trailing yRel slope. Keep cut-in on
  yRel position.
- Earlier far-lead pickup: none. XCP lead range tops out at ~85 m (raw targets <= 100 m), and
  XCP acquired far leads 5-6 s after the published lead (median). It never held a > 50 m lead
  for 1 s without vision. The far-range gain is distance correction at 50-85 m, where the
  published lead reads 4-15 m short of XCP (vision is within ~2.5 m).

## Lead acceleration from XCP `ax_mps2` (replay, routes A and B, 2026-12-11)

- `ax_mps2` is RELATIVE acceleration (lead minus ego), not the lead's own. Never feed raw `ax`
  to the planner as aLead.
- Lead acceleration = `ax + aEgo`. RMSE against the differentiated XCP lead speed, m/s^2:

  | Signal     | A (CR-V) | B (Civic) |
  |------------|----------|-----------|
  | `ax + aEgo`| 0.17     | 0.25      |
  | aLeadK     | 0.215    | 0.29      |
  | raw `ax`   | 0.41     | 0.56      |

- In hard lead braking `ax + aEgo` is better than aLeadK: 0.51 vs 0.62 (A), 0.23 vs 0.32 (B).
- `trust_accel` does not separate good samples from bad; do not use it as a selector.
- Held spikes with |ax| > 4 m/s^2 occur at ~7-10 m range.
- Verdict: a modest gain, not a clear win. Any use needs a clamp plus a persistence check on
  the spikes, and must not reintroduce a fixed aLeadK pin (C-015). Not used in code.
