#!/usr/bin/env python3
"""The cars merging in ahead of us on a recorded Honda Bosch-A drive, found by the detector radard uses (`xcp_cut_in.py`), and the braking they
add as the planner's second lead. For drives recorded without it. Needs rlogs with `xcpRadar`.

  ./dev python openpilot/tools/replay/cut_in_sim.py "<dongle>/<route>"

It needs the upstream planner's solver, which ./dev does not build by itself. Once, and again after ./dev has updated its copy of the MPC:

  ./dev python -m SCons openpilot/starpilot/longitudinal/upstream/c_generated_code/acados_ocp_solver_pyx.so

Runs this branch's upstream-planner lead MPC over the recording, with and without the merging car.
Limits: radard's second cut-in rule (`_merging_second_lead`) is not run here. Other cars and the driving model's own braking stay as recorded,
brakes follow commands after a fixed lag, and Stock Brake Feel and the early stop floor are left out. After the driver brakes, the driving
model's braking is left out too.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass, replace
from functools import partial
from types import SimpleNamespace

import numpy as np

from openpilot.starpilot.car.honda.xcp_cut_in import CAMERA_PROB, CutIn, CutInDetector, Lead, usable_targets

DT = 0.05
BEFORE, AFTER = 30.0, 12.0  # s simulated around a merging car, less if openpilot was not driving yet
RADAR_TO_CAMERA = 1.52  # m
LEAD_FIELDS = ("present", "dRel", "yRel", "vRel", "vLead", "vLeadK", "aLeadK", "aLeadTau", "modelProb", "radar", "radarTrackId")


@dataclass
class Frame:
  t: float
  v: float
  pedal: bool
  gas: bool
  enabled: bool
  personality: str
  plan: float
  leads: tuple
  model: SimpleNamespace
  xcp: tuple | None  # (stamp, targets) when new since the last frame
  delay: float | None


def copy_model(m) -> SimpleNamespace:
  leads = [SimpleNamespace(prob=x.prob, x=list(x.x), y=list(x.y), v=list(x.v), a=list(x.a), t=list(x.t)) for x in m.leadsV3]
  return SimpleNamespace(leadsV3=leads, velocity=SimpleNamespace(x=list(m.velocity.x)), e2e=m.action.desiredAcceleration,
                         px=np.array(m.position.x), py=np.array(m.position.y))


def read_segment(route: str, segment: int) -> tuple[float, list[Frame]]:
  from openpilot.tools.lib.logreader import LogReader
  frames: list[Frame] = []
  car = model = xcp = delay = None
  enabled, personality, plan, start = False, "standard", 0.0, 0.0
  for m in LogReader(f"{route}/{segment}/r", sort_by_time=True):
    which, t = m.which(), m.logMonoTime * 1e-9
    start = start or t
    if which == "carParams":
      delay = m.carParams.longitudinalActuatorDelay
    elif which == "carState":
      car = m.carState
    elif which == "modelV2":
      model = copy_model(m.modelV2)
    elif which == "selfdriveState":
      enabled, personality = m.selfdriveState.enabled, str(m.selfdriveState.personality)
    elif which == "longitudinalPlan":
      plan = m.longitudinalPlan.aTarget
    elif which == "xcpRadar":
      xcp = (t, usable_targets(m.xcpRadar.targets))
    elif which == "radarState" and car is not None and model is not None:
      leads = tuple(SimpleNamespace(**{k: getattr(lead, k) for k in LEAD_FIELDS}) for lead in (m.radarState.leadOne, m.radarState.leadTwo))
      frames.append(Frame(t, car.vEgo, car.brakePressed, car.gasPressed, enabled, personality, plan, leads, model, xcp, delay))
      xcp = None
  return start, frames


def find_cut_ins(frames: list[Frame]) -> list[CutIn | None]:
  """The merging car in each frame, from the recording alone."""
  detector, out, stamp, targets = CutInDetector(), [], 0.0, []
  for f in frames:
    if f.xcp is not None:
      stamp, targets = f.xcp
    camera, one = f.model.leadsV3[0] if f.model.leadsV3 else None, f.leads[0]
    distance = camera.x[0] - RADAR_TO_CAMERA if camera is not None and camera.prob > CAMERA_PROB else None
    out.append(detector.step(f.t, f.v, Lead(one.dRel, one.vLead, one.yRel) if one.present else None,
                             [replace(t, age=t.age + f.t - stamp) for t in targets], distance, f.model.px, f.model.py))
  return out


def cut_in_spans(cut_ins: list[CutIn | None]) -> list[tuple[int, int]]:
  """(first, end) of every merging car."""
  out = []
  for i, (before, car) in enumerate(zip([None, *cut_ins], cut_ins, strict=False)):
    if car is not None:
      if before is not None and before.track_id == car.track_id:
        out[-1] = out[-1][0], i + 1
      else:
        out.append((i, i + 1))
  return out


def became_lead(frames: list[Frame], first: int, car: CutIn) -> float | None:
  """Seconds until openpilot's own lead was at the merging car, None if that did not happen within 6 s."""
  for f in frames[first:first + round(6.0 / DT)]:
    seen = next((t for t in f.xcp[1] if t.track_id == car.track_id), None) if f.xcp is not None else None
    if seen is not None and f.leads[0].present and abs(f.leads[0].dRel - seen.distance) < 2.5:
      return f.t - frames[first].t
  return None


def cut_in_lead(car: CutIn, v_ego: float) -> SimpleNamespace:
  return SimpleNamespace(present=True, dRel=car.distance, yRel=car.y, vRel=car.speed - v_ego, vLead=car.speed, vLeadK=car.speed, aLeadK=0.0,
                         aLeadTau=0.3, modelProb=0.0, radar=True, radarTrackId=10000 + car.slot)


class Simulation:
  """The recorded car, moved by the lagged difference between simulated and recorded commands."""

  def __init__(self, frames: list[Frame], delay: float, lag: float):
    self.frames, self.delay, self.lag = frames, delay, round(lag / DT)
    self.pedal = next((i for i, f in enumerate(frames) if f.pedal), len(frames))  # from here on, the car without the driver's braking
    self._reference = None
    self._reference = self.run(None)[0]

  def run(self, cut_ins: list[CutIn | None] | None) -> tuple[np.ndarray, np.ndarray]:
    """(commanded accelerations, speeds)"""
    from openpilot.cereal import log
    from openpilot.selfdrive.controls.lib.drive_helpers import CONTROL_N, get_accel_from_plan
    from openpilot.selfdrive.modeld.constants import ModelConstants
    from openpilot.starpilot.longitudinal.human_following import upstream_lead_paths
    from openpilot.starpilot.longitudinal.upstream.mpc import T_IDXS, LongitudinalMpc
    times = ModelConstants.T_IDXS[:CONTROL_N]
    mpc, fr, reference = LongitudinalMpc(), self.frames, self._reference
    x = recorded_x = 0.0
    v, out, commands, speeds = fr[0].v, fr[0].plan, [], []
    for i, f in enumerate(fr):
      after = i >= self.pedal
      if reference is None:
        v, x = f.v, recorded_x
      moved = recorded_x - x
      leads = [SimpleNamespace(**vars(lead)) for lead in f.leads]
      car = cut_ins[i] if cut_ins is not None else None
      if car is not None and not (leads[1].present and leads[1].dRel < car.distance):
        leads[1] = cut_in_lead(car, f.v)
      for lead in leads:
        lead.dRel = max(0.3, lead.dRel + moved)
        lead.vRel = lead.vLead - v
      personality = getattr(log.LongitudinalPersonality, f.personality)
      mpc.set_weights(v > 0.1, personality=personality)
      mpc.set_cur_state(v, out)
      radar = SimpleNamespace(leadOne=leads[0], leadTwo=leads[1])
      mpc.update(f.model, radar, personality=personality, lead_paths=upstream_lead_paths(f.model, radar, mpc.x0[1]))
      planned = get_accel_from_plan(np.interp(times, T_IDXS, mpc.v_solution), np.interp(times, T_IDXS, mpc.a_solution), times, action_t=self.delay + DT)
      planned = float(planned[0] if isinstance(planned, tuple) else planned)
      new = planned if after else min(planned, f.model.e2e)
      if reference is None:
        commands.append(new)
        out = f.plan
      else:
        out = float(np.clip(new if after else f.plan + new - reference[i], -3.5, 2.0))
        commands.append(out)
        j = max(0, i - self.lag)
        recorded_change = 0.0 if after else fr[min(i + 1, len(fr) - 1)].v - f.v
        change = commands[j] if after else 0.0 if f.gas else commands[j] - fr[j].plan  # the driver's gas overrides openpilot
        v = max(0.0, v + recorded_change + change * DT)
      speeds.append(v)
      x += v * DT
      recorded_x += f.v * DT
    return np.array(commands), np.array(speeds)


def window(frames: list[Frame], i: int) -> tuple[int, int] | None:
  """Up to BEFORE seconds with openpilot driving before frame i and AFTER seconds after it. None if it was not driving for the last 2 s."""
  if not frames[i].enabled or frames[i].pedal or frames[i].gas:
    return None
  first = last = i
  while first > 0:
    f = frames[first - 1]
    if not f.enabled or f.pedal or frames[first].t - f.t >= 0.3 or frames[i].t - f.t >= BEFORE:
      break
    first -= 1
  while last + 1 < len(frames) and frames[last + 1].t - frames[last].t < 0.3 and frames[last + 1].t - frames[i].t < AFTER:
    last += 1
  return (first, last + 1) if frames[i].t - frames[first].t > 2.0 else None


def simulate(job: tuple[list[Frame], int], delay: float, lag: float) -> dict:
  """`job`: frames, and where in them the merging car is noticed. Braking and distance driven in the 4 s after it."""
  frames, at = job
  sim, out = Simulation(frames, delay, lag), {}
  for name, cut_ins in (("as it is", None), ("merging car", find_cut_ins(frames))):
    command, speed = (part[at:at + round(4.0 / DT)] for part in sim.run(cut_ins))
    firm = np.flatnonzero(command < -1.0)
    out[name] = {"hardest": float(command.min()), "firm_after": float(firm[0] * DT) if len(firm) else None, "distance": float(speed.sum() * DT)}
  return out


def main() -> None:
  parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
  parser.add_argument("route")
  parser.add_argument("--lag", type=float, default=0.4, help="seconds from a brake command to the car slowing")
  parser.add_argument("--jobs", type=int, default=6)
  args = parser.parse_args()

  from openpilot.tools.lib.route import Route
  segments = [i for i, path in enumerate(Route(args.route).log_paths()) if path]
  with ProcessPoolExecutor(args.jobs) as pool:
    parts = list(pool.map(partial(read_segment, args.route), segments))
    frames = [f for _, part in parts for f in part]
    if not frames:
      raise SystemExit("nothing to read: the drive needs rlogs")
    route_start = parts[0][0]  # every minute's log begins with the route's own start time
    delay = next((f.delay for f in frames if f.delay is not None), 0.5)
    found = find_cut_ins(frames)
    events = [(first, end, window(frames, first)) for first, end in cut_in_spans(found)]
    jobs = [(frames[slice(*w)], first - w[0]) for first, _, w in events if w is not None]
    results = iter(list(pool.map(partial(simulate, delay=delay, lag=args.lag), jobs)))

  print(f"merging cars: {len(events)} in {len(frames) * DT / 60:.0f} min")
  for first, end, w in events:
    f, car = frames[first], found[first]
    assert car is not None
    after = became_lead(frames, first, car)
    pedal = next((g.t - f.t for g in frames[first:first + round(4.0 / DT)] if g.pedal), None)
    seconds = f.t - route_start
    print(f"  {int(seconds // 60)}:{seconds % 60:04.1f} {f.v * 2.237:3.0f} mph |",
          f"car {car.distance:4.1f} m, {car.speed * 2.237:2.0f} mph, {car.y:+.1f} m aside;",
          f"lead {f.leads[0].dRel:4.1f} m | for {frames[end - 1].t - f.t:.1f} s |",
          "never became the lead" if after is None else f"became the lead {after:.1f} s later",
          "" if pedal is None else f"| driver braked {pedal:.1f} s later")
    if w is None:
      print("      openpilot was not driving")
      continue
    result = next(results)
    for name, r in result.items():
      firm = "never over 1.0" if r["firm_after"] is None else f"over 1.0 after {r['firm_after']:.2f} s"
      print(f"      {name:12s} hardest {r['hardest']:5.1f} m/s2, {firm}")
    print(f"      room gained in 4 s: {result['as it is']['distance'] - result['merging car']['distance']:.1f} m")


if __name__ == "__main__":
  main()
