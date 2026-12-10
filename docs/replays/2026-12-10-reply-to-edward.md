# Reply to Edward: coast learner review

Thanks for the review. Here is what we did with each suggestion. Everything is on `bob-unify-car`.
Evidence is static tests, synthetic runs and Civic log analysis. **None of it has been driven yet.**

| # | Suggestion | Status | Commit |
|---|---|---|---|
| 1 | Fit the curve at anchor speeds instead of clamping c0/c2 on their own | Done | a11acb0a4f |
| 2 | Hold the fit to the speeds this drive has covered | Done | a11acb0a4f |
| 3 | Gate samples on pose-filter acceleration vs aEgo | Measured, not adopted | (none) |
| 4 | Longer settle time after pedal release | Done, `SETTLE_S` 1.5 s | a11acb0a4f |
| 5 | Learn engaged and driver coast separately | Not done | (none) |
| 6 | Brake soft start and gas hand-back guard | Ported | f3b1804bb1 (+ receipt 1e287c235b) |

## 1 and 2: anchor-speed fit, held to covered speeds

- **Anchor fit.** The fit now solves for the coast decel at 10 and 30 m/s and clamps those two values, rather than clamping
  c0 and c2 on their own.
- **Held to covered speeds.** Outside the speeds covered on this drive, the fit is held at the edge value. The table is
  used until the learner has 3 s of samples at one speed.
- **Your highway-only case.** We reproduced it synthetically: highway-only driving at 28 m/s. With the old clamps the bias
  was +0.055 (sd 0.091) against your +0.095. So we saw the same effect, a little smaller. With the anchor fit it is +0.003
  (sd 0.012).
- **Stored values.** The stored `HondaCoastC0/C2/Samples` keep their format.

## 4: settle time

We measured this on the Civic from qlogs: 20 routes, 12-03 to 12-10, driver coast at 12-25 m/s, 180 stretches.

| Time since release | Samples | Median | vs 3-6 s | 90 % CI |
|---|---|---|---|---|
| 0.3-0.8 s | 784 | 0.076 | −0.164 | −0.195 to −0.132 |
| 0.8-1.5 s | 746 | 0.139 | −0.101 | −0.130 to −0.069 |
| 1.5-3 s | 863 | 0.228 | −0.012 | −0.038 to +0.015 |
| 3-6 s | 376 | 0.239 | (ref) | |
| 6+ s | 113 | 0.240 | 0.000 | −0.034 to +0.067 |

- Samples from 0.8 to 1.5 s read about 0.10 low, the same shape as your Accord table.
- From 1.5 s on, the difference from the 3-6 s level is inside the confidence interval, so `SETTLE_S` is now 1.5 s.

## 6: brake soft start and gas hand-back guard

We ported 707bbcecae, fccd5862e0 and dba1efd593 with your values: 0.5 s ramp, skip at −1.0, guard 0.25 / 0.7 s / tau
0.3 / clear 0.25 / hold 10 s. Both features run only with the coast toggle on; with it off, behaviour is unchanged.
Three differences from your code:

1. **A request that turns hard mid-ramp ends the ramp.** In your version, the −1.0 skip is checked only when the brake
   first comes on. Once the ramp is running, a request that drops to −1.0 or below could still be softened for up to
   0.5 s. Ours ends the ramp on that frame and passes the request straight through. This is the safer direction; tell us
   if you see a reason not to.
2. **The guard acts on our gas-withhold.** We have no `coast_gas_closed`. The closest equivalent is `coast_withhold`, the
   state where the coast band holds the throttle closed, so the guard clears that and blocks it for the hold time. This
   mapping has not been tested on the Civic.
3. **Not ported.** Your 0.25 brake-on margin (ours stays 0.15) and the throttle hysteresis.

All values are your Accord numbers and have not been tuned for the Civic.

## 3: pose acceleration vs aEgo

We measured it before building anything. The data was 30 Civic routes from qlogs: 189 driver-coast stretches, 3,270
samples, with `d = lowpass_2s(pose forward accel − aEgo)`.

| | Civic |
|---|---|
| median d | −0.009 |
| \|d\| p90 / p95 / p99 | 0.11 / 0.15 / 0.22 |
| samples with \|d\| > 0.2 / > 0.3 | 1.6 % / 0 % |

- **Gate.** At 0.25 or 0.5 it never fires. At 0.15 it rejects 1.7 % of highway samples with no change in the
  stretch-to-stretch scatter.
- **Your correction from 156fb13084.** Adding d back cuts the 18-25 m/s scatter by about 14 % (IQR 0.087 → 0.075). But
  the corrected sample comes out as −(pose accel + g·sin pitch), which swaps aEgo for the pose acceleration. So we can't
  tell a real hill fix apart from simply dropping aEgo noise.
- **GPS check.** GPS is too noisy on these flat routes to settle it: the GPS hill std is 0.20 against 0.13 for the pose.
- **Result.** We did not reproduce the vision-overreads-speed failure. The worst Civic stretch has |d| ≈ 0.25, and the
  stretches where GPS disagrees most have d ≈ 0. We are leaving both the gate and the correction out for now.

**Something else we found that you may want to check on the Accord.** On our car, `orientationNED[1]` from controlsd
carries a near-constant offset of about +0.14 m/s² in hill terms.

- Mean hill term over 34 routes:

  | Source | Mean hill (m/s²) |
  |---|---|
  | calibrated pitch | +0.133 |
  | raw device pitch | −0.033 |
  | GPS | −0.025 |

- The offset is about g·sin of the calibration pitch.
- If it is constant, it should mostly cancel, because the learner and the brake edge use the same pitch.
- We have not found the cause. Is the Accord the same?

## 5: engaged vs driver coast

Not done. On the Civic, engaged coast that lasts 1.5 s or longer is close to absent: 23 samples (about 2.3 s) at 1.5 s or
more across the rlog set. Driver coast at 12-25 m/s alone gave 140 samples. A separate engaged learner would have almost
nothing to learn from. We'll revisit this if the soft start and
withhold produce more engaged coasting.
