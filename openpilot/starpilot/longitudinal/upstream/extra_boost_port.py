"""Add Extra Boost (param ConvergeToSetSpeed) for the OP ("upstream") planner.

The StarPilot planner (selfdrive/controls/lib/longitudinal_planner.py) runs Encouragement (longitudinal/encouragement.py) with
converge=True on the model's e2e acceleration, takes max(Accel Boost candidate, encouraged model) as its e2e candidate, and
publishes what the boost added as starpilotLongitudinalPlan.extraBoostMps2 (the onroad badge reads it). This module hosts the same
saved-setting reader (NudgePreferences, sampled about once a second, off while the SetSpeedAssist param reads on) and the same
Encouragement.update call for the OP plannerd; the OP planner (upstream/planner.py update(extra_boost=)) puts the result in
its e2e candidate, in the same place in the candidate chain, and publishes the same badge field in the starpilotLongitudinalPlan
companion (cereal already has the field).

What it does not carry over: the per-personality boost scales/strengths (RelaxedPersonalityBoost ... stay StarPilot-planner only; the
OP planner uses the 100 % default scale), Traffic mode, the StarPilot acceleration profiles, and the StarPilot-only curve controller.

Exclusivity: Set Speed Assist wins. step() is never run while the planner's Set Speed Assist is on or still easing its lift out, and the
saved setting reads off while the SetSpeedAssist param is on (NudgePreferences).

Switch: the saved ConvergeToSetSpeed setting (saved On; an unset key is off, as NudgePreferences reads it). create() returns None, and plannerd stays exactly as before, on the ICBM
planner (which the StarPilot planner always owns) and on a car without openpilot longitudinal. While the setting is off, nothing is
run and no companion message is published for it.
"""

import math

from openpilot.starpilot.longitudinal.encouragement import Encouragement, NudgePreferences, road_lateral_accel


class ExtraBoostPort:
  def __init__(self, params):
    self.preferences = NudgePreferences(params)

  def sample(self, now_ns: int) -> bool:
    """True while Add Extra Boost is on and readable and Set Speed Assist is off (for LongitudinalPlanner.update(extra_boost=))."""
    return bool(self.preferences.sample(now_ns))


def create(params, cp, *, icbm: bool = False) -> ExtraBoostPort | None:
  """An ExtraBoostPort when Add Extra Boost is saved on at plannerd start (as Force Stop's port), else None: the stock plannerd
  then registers nothing extra. plannerd starts with each drive, so a change applies from the next drive; while hosted, the
  setting (and Set Speed Assist, which wins) is still re-read live by sample()."""
  try:
    from openpilot.starpilot.longitudinal.encouragement import KEY
    from openpilot.starpilot.saved_source import read_saved
    if icbm or not cp.openpilotLongitudinalControl or params is None:
      return None
    raw, readable = read_saved(params, KEY, 16)  # the saved bytes, as sample() and Force Stop's feature_runtime read them
    if not readable or raw != b'1':
      return None  # unset, off, unreadable, or not a real Params (a mock's get_bool is truthy): stock plannerd
    return ExtraBoostPort(params)
  except Exception:
    return None  # fail closed: any trouble setting up leaves the planner stock


def blocked(sm, *, drive_id: int, reset_state: bool, fcw: bool, allow_throttle: bool, should_stop: bool, solution_ok: bool,
            curve_offset: float, stop, downhill: bool, coast_blocked: bool) -> bool:
  """The StarPilot planner's boost_blocked and convergence_blocked, for the facts the OP planner has (no profile, traffic mode,
  or StarPilot curve controller). stop is the Force Stop plan acted on this frame (or None)."""
  cs = sm['carState']
  return bool(
    drive_id <= 0 or reset_state or fcw or not allow_throttle or should_stop or not solution_ok or curve_offset < 0.0 or
    sm['controlsState'].forceDecel or not cs.canValid or cs.canTimeout or cs.gasPressed or cs.brakePressed or
    (stop is not None and (stop.forcing or stop.should_stop or stop.approach_distance_m > 0.0)) or downhill or coast_blocked or
    not all(getattr(sm, health, {}).get(service, False)
            for health in ('alive', 'valid', 'freq_ok') for service in ('modelV2', 'carState', 'radarState')))


def step(encouragement: Encouragement, sm, cp, *, now_ns: int, drive_id: int, dt: float, v_ego: float, v_cruise: float,
         steer_angle: float, model_accel: float, mpc_accel: float, cruise_accel: float, follow_seconds: float,
         uncapped: bool, slc_limited: bool, is_blocked: bool) -> float:
  """The encouraged e2e acceleration: the model's own when not boosting, else model + bonus, never above min(MPC, cruise).
  The same Encouragement.update call the StarPilot planner makes with converge=True and the default (100 %) scale."""
  return encouragement.update(
    sm, cp, now_ns=now_ns, drive_id=drive_id, dt=dt, target_speed=v_cruise,
    model_accel=model_accel, mpc_accel=mpc_accel, cruise_accel=cruise_accel,
    lateral_accel=road_lateral_accel(cp, v_ego, steer_angle), blocked=bool(is_blocked),
    scale=1.0, converge=True, follow_seconds=follow_seconds, uncapped=uncapped, slc_limited=slc_limited)


def badge(*, active: bool, is_blocked: bool, should_stop: bool, output: float, ceiling: float, floor: float) -> float:
  """extraBoostMps2: what the boost added to the final target this frame, as the StarPilot planner computes it: the final target
  (kept under the encouraged candidate and the minimum of the candidates) above the candidate the boost started from."""
  if not active or is_blocked or should_stop or not output > 0.0:
    return 0.0
  value = max(0.0, min(output, ceiling) - floor)
  return value if math.isfinite(value) else 0.0
