"""
Copyright (c) 2026-, Zeph Leggett.

This file is part of zoompilot and is licensed under the MIT License.
See the LICENSE.md file in the root directory for more details.

Ported from zoompilot (e2e_set_speed, commits e6baf0b50 and 2e9506a87) with the changes listed in NOTICE.md.
The candidate rise limit, lead_launch and the FADE_LAT_BP values follow zoompilot's later e2e_set_speed/controller.py.
This software is licensed under a custom license requiring permission for use.
This project uses software from Haibin Wen and SUNNYPILOT LLC and is licensed under a custom license requiring permission for use.

Set Speed Assist for experimental mode.

The driving model has no set-speed input and keeps its own following distance. With no lead it
cruises at its own pace, a median 5.5 mph under the set speed in our experimental-mode logs; behind
a lead it followed a median 57 m further back than long_mpc's gap on aggressive. The planner's
min() keeps the car at the model's pace either way.

This lifts the e2e candidate toward what chill mode would do and never lowers it:

  e2e = a_model + lift,  lift -> gain * fade * max(0, floor - a_model)

floor is chill mode's answer, the lower of the planner's own lead MPC and cruise candidates
(upstream's cruise law with SCC and SLA's targets), so with nothing to slow for experimental mode
drives and follows as chill does, closing on the target speed no harder than a production ACC
(approach.py, a step gentler on Relaxed and firmer on Aggressive). gain fades the lift out as
the model eases off, now or over its plan (a stop, a light, a closing lead), and below walking
pace unless a lead drives off (lead_launch), and fade as the road bends, now or ahead, at the
current speed. The lifted candidate (a_model + lift), not the lift, rises on a comfort jerk
(RISE_JERK, LAUNCH_RISE_JERK behind a lead driving off), from engaging on, and lets go for the
model at once. Every slowdown is the model's: the lift only lets go of it, and a lead that
brakes binds through the MPC candidate at once.

A lift that could go negative made the car pump on a straight road: the plan's far end flickers
by several mph from one frame to the next, and handing back added speed on each flicker
alternated throttle and brake every 15-20 s. The lift reads the plan's speeds only for a slowdown
well past that flicker, and only to let go, so it has no such input to chase. Design and data: zoompilot's
docs/zoompilot/e2e-set-speed.md.
"""
import math
from enum import IntEnum

import numpy as np

from openpilot.cereal import log
from openpilot.common.params import Params
from openpilot.common.realtime import DT_MDL
from openpilot.selfdrive.controls.lib.accel_boost import lead_slowing
from openpilot.selfdrive.modeld.constants import ModelConstants

LaneChangeState = log.LaneChangeState

PARAM = "SetSpeedAssist"
# Add Extra Boost (encouragement.KEY): the two never run together. If both read on (set by hand; the UI turns one off when the
# other is turned on), Set Speed Assist wins and Add Extra Boost is inert on both planners (encouragement.NudgePreferences).
EXTRA_BOOST_PARAM = "ConvergeToSetSpeed"
# How often the controller re-reads PARAM (zoompilot: 3 s).
PARAMS_UPDATE_PERIOD = 1.0  # s


def saved_on(params) -> bool:
  """True when Set Speed Assist is saved on (raw b'1'); fails closed. plannerd reads it once at start to subscribe
  starpilotRadarState, the XCP pairing lead_launch needs; a change applies from the next drive."""
  try:
    from openpilot.starpilot.saved_source import read_saved
    raw, readable = read_saved(params, PARAM, 8)
    return bool(readable and raw == b'1')
  except Exception:
    return False


class Inhibit(IntEnum):
  """Why the lift is not on (zoompilot's LongitudinalPlanZP.E2ESetSpeed.Inhibit, without the cereal struct)."""
  none = 0
  disabled = 1
  inactive = 2
  laneChange = 3
  invalid = 4


# The cruise candidate's jerk limit table: zoompilot's smart_cruise_control/limits.py _OP_LONG_J_BP/_VALS,
# equal to J_CRUISE_VALS in selfdrive/controls/lib/longitudinal_planner.py.
_OP_LONG_J_BP = [0., 10., 25., 40.]
_OP_LONG_J_VALS = [1.6, 1.2, 0.8, 0.6]


def op_long_cruise_jerk(v_ego: float) -> float:
  """The cruise candidate's jerk limit at this speed."""
  return float(np.interp(v_ego, _OP_LONG_J_BP, _OP_LONG_J_VALS))

# The lift fades in above walking pace: stop-and-go stays the model's.
MIN_SPEED = 5.0  # m/s
FULL_SPEED = 8.0  # m/s
# Except behind a lead that both the XCP radar and the model see driving off: the model starts seconds late
# there, so the lift comes in at any speed, up to the same floor. Not while the model asks for a
# stop or a blinker is on. zoompilot's docs/zoompilot/e2e-set-speed.md, "Launch".
LAUNCH_PROB = 0.5  # modelProb of the lead
LAUNCH_V_LEAD_BP = [1.0, 2.0]  # m/s, under way
LAUNCH_V_REL_BP = [0.3, 1.0]  # m/s, pulling away
LAUNCH_A_LEAD_BP = [-0.3, 0.]  # m/s^2, not slowing
LAUNCH_GAP_BP = [4., 5.]  # m to the lead beyond 1 s of travel, whatever the lead MPC says
# The candidate's rise there, stock ACC's limit: RISE_JERK would take 5 s to a floor of 1 m/s^2.
LAUNCH_RISE_JERK = 0.6  # m/s^3

# The model's acceleration wanders +-0.15 m/s^2 below 0.3 Hz in cruise and settles near -0.05..-0.1
# at the set speed, where it pushes back toward its own pace; the gain ramps below both.
GAIN_BP = [-0.3, -0.1]  # m/s^2
# No lift where the road ahead bends harder than this at the current speed (zoompilot's values).
FADE_LAT_BP = [0.6, 1.0]  # m/s^2
HORIZON = 10.0  # s
# The planned slowdown, read through GAIN_BP as its mean over HORIZON: the plan ending 1-3 m/s under
# the current speed (its far end flickers by about 1 m/s on a straight road), or a lead closing this
# fast. A lead counts in full under 15 s to contact and not at all past 25 s.
LEAD_TTC_BP = [15., 25.]  # s

# The lifted candidate (a_model + lift) rises at most this fast (LAUNCH_RISE_JERK behind a lead driving off),
# whatever raises it: engaging, the gain or the fade coming back, the floor (a lead pulling away, a higher set
# speed). Stock ACC builds at 0.08 m/s^3 (median rising jerk, the CX-5's MRCC) to 0.6 (its limit). Faster only as
# the model's own acceleration rises: that is never held back. zoompilot's docs/zoompilot/e2e-set-speed.md, "Rise".
RISE_JERK = 0.2  # m/s^3
# The slowest the lift eases off, e.g. on a lane change or a bend.
LIFT_FALL = 2.4  # m/s^3

# The fade is a comfort gate (curve speed is SCC's, through the floor) read from the path's bends over 10 s, which
# flicker: it moves at most FADE_JERK / gap a second (gap = floor - a_model), either way, so the flicker does not move
# the lift. Letting go for the model (the gain, a lane change) is still at once.
FADE_JERK = 0.3  # m/s^3
MIN_GAP = 0.05  # m/s^2, only to bound the step at a closed gap

# Lead gate (owner, 2026-11-20; replay only, not driven): the same rule as Accel Boost's lead gate
# (selfdrive/controls/lib/accel_boost.py lead_slowing: a lead within 4 s headway closing faster than
# 0.5 m/s or braking harder than 0.5 m/s^2), so no lift toward a lead the car is catching or that is
# slowing. Replay of f9 (a9d3ed8ef1): without it the lift was on in 817 such rows, up to +0.6 over the
# model, while the TTC gate (LEAD_TTC_BP) saw ~50 s. The lift's scale fades out over LEAD_GATE_FADE_OUT_S
# and back in over LEAD_GATE_FADE_IN_S (the old Accel Boost did the same, before it was replaced by upstream's). The planner passes its
# boost_lead_gate (Bosch-A Honda), so other cars keep the ported behaviour.
LEAD_GATE_FADE_OUT_S = 0.5
LEAD_GATE_FADE_IN_S = 2.0

T_IDXS = np.asarray(ModelConstants.T_IDXS)
HORIZON_MASK = T_IDXS <= HORIZON


def planned_slowdown(v_ego: float, plan_v: np.ndarray, lead) -> float:
  """m/s the car is set to shed over the horizon: down to the plan's lowest speed, or a closing
  lead's closing speed as it nears contact."""
  drop = v_ego - float(np.min(plan_v[HORIZON_MASK]))
  if lead.present and math.isfinite(lead.vRel) and math.isfinite(lead.dRel) and lead.vRel < 0.:
    ttc = max(lead.dRel, 0.) / -lead.vRel
    drop = max(drop, -lead.vRel * float(np.interp(ttc, LEAD_TTC_BP, [1., 0.])))
  return drop


def lateral_accel_ahead(vel: np.ndarray, yaw_rate: np.ndarray, v_ego: float, steer_lat_accel: float) -> float:
  """The road's bend ahead as a lateral acceleration at the current speed (m/s^2): the model path's largest curvature over
  HORIZON times v_ego^2, or the measured one if larger. Shared with follow_gate.py; vel and yaw_rate are the model's
  IDX_N arrays, already checked finite."""
  kappa_ahead = float(np.max((np.abs(yaw_rate) / np.maximum(vel, 1.))[HORIZON_MASK]))
  return max(abs(steer_lat_accel), kappa_ahead * v_ego ** 2)


def xcp_confirmed_a_lead(sm, lead) -> float | None:
  """Our "confirmed lead": the lead's acceleration (m/s^2, ground frame) when the Bosch-A XCP radar confirms leadOne
  this frame, else None.

  Why not zoompilot's bare `lead.radar` (their lead_launch trusts a Mazda radar through it): on this car `radar` does
  not mean a radar saw the lead. Bosch-A's 0x280-0x2FF "radar" object list is the windshield camera's
  (docs/BOSCH_A_OBJECT_LIST_IS_CAMERA.md), and `radar=True` is only "this lead came from that list" (Track.get_RadarState,
  starpilot/car/honda/radar.py:790) or from an XCP bridge over a list dropout (radar.py:1098); a vision-only lead is
  `radar=False` (radar.py:1305). The camera list and the model can be wrong together (dark, glare, a large vehicle), so
  "radar and model agree" proves nothing here. radarState does not say where vRel/vLead/aLeadK came from: with the XCP
  Radar Assist on and the lead's track paired to a fresh XCP target they are the radar's Doppler read (radar.py:1948-2000,
  radar_lead_policy.py:249-330, the target younger than XCP_R1_FRESH_MAX_S = 0.3 s), otherwise the camera's, or for 0.5 s
  after a pairing drops the last radar speed (R3 hold). Only the XCP radar is independent of the camera
  (docs/XCP_IS_LONG_TUNING_TRUTH.md).

  The one published flag for "this lead is paired to a fresh XCP target" is starpilotRadarState.xcpLeadAccel.leadOne.valid
  (cereal/custom.capnp:812; radard.py:565-577; radar.py:1549-1590). It is set while that very radar track is still the
  published leadOne, its XCP pairing is active (track.xcp_active), the target's kinematics are younger than
  XCP_ASSIST_MAX_KIN_AGE_MS (200 ms) and flagged trust_accel, and |aLeadXcp - aLeadK| has not disagreed for 1 s (a 0.5 m/s^2
  sustained bias also drops it). It also covers the lead's XCP-quality acceleration (XCP ax + aEgo, RMSE 0.17-0.25 vs
  0.22-0.29 for aLeadK on the replay routes in docs/XCP_IS_LONG_TUNING_TRUTH.md). Everything else in the slot is the
  radard side of the same cycle, so the id match below keeps it to this leadOne.

  Anything missing (no XCP assist or an older build so radard does not publish it, the service not subscribed by the
  planner, stale, another track) gives None and so no launch. The lead's own vRel/vLead are taken as is: when the slot is
  valid the track is XCP-paired, so they are the radar's.
  """
  try:
    alive = getattr(sm, 'alive', None)
    if alive is not None and not alive['starpilotRadarState']:
      return None
    xcp = sm['starpilotRadarState'].xcpLeadAccel
    slot = xcp.leadOne
    if (xcp.version < 1 or not slot.valid or not lead.present or not lead.radar or int(slot.radarTrackId) != int(lead.radarTrackId)
        or not math.isfinite(slot.aLeadXcp)):
      return None
    return float(slot.aLeadXcp)
  except (KeyError, AttributeError, TypeError, ValueError):
    return None


def lead_launch(lead, v_ego: float, a_xcp: float | None) -> float:
  """0..1: a lead the XCP radar and the model both see is driving off with room behind it.
  a_xcp: xcp_confirmed_a_lead(); None = not confirmed, so 0. Zoompilot's lead_launch, with `lead.radar` replaced by that
  confirmation and the lead's acceleration the lower of aLeadK and the radar's (the one that says "slowing" counts)."""
  if not (a_xcp is not None and lead.present and lead.modelProb >= LAUNCH_PROB and
          all(math.isfinite(x) for x in (lead.dRel, lead.vLead, lead.vRel, lead.aLeadK))):
    return 0.
  return float(min(np.interp(lead.vLead, LAUNCH_V_LEAD_BP, [0., 1.]),
                   np.interp(lead.vRel, LAUNCH_V_REL_BP, [0., 1.]),
                   np.interp(min(lead.aLeadK, a_xcp), LAUNCH_A_LEAD_BP, [0., 1.]),
                   np.interp(lead.dRel - v_ego, LAUNCH_GAP_BP, [0., 1.])))


class SetSpeedAssistController:
  def __init__(self, params=None, dt: float = DT_MDL):
    self.params = params  # made on the first read when not given: a missing params store reads as off
    self.dt = dt
    self.params_frames = max(1, int(PARAMS_UPDATE_PERIOD / dt))
    self.frame = -1
    self._polled = False
    self.enabled = False
    self.fade_jerk = FADE_JERK
    self._reset(Inhibit.disabled)

  def _reset(self, reason) -> None:
    self.gain = 0.
    self.fade = 0.
    self.plan_fade = 0.
    self.floor = 0.
    self.launch = 0.
    self.lift = 0.
    self.e2e = -math.inf  # nothing to rise from yet: the next frame starts at the model's
    self.lead_scale = 1.
    self.inhibit = reason
    self._fresh = True  # the fade starts from the road as it is, with nothing to smooth yet

  def _update_params(self) -> None:
    if self.frame % self.params_frames == 0:
      self.enabled = self._read_enabled()

  def _read_enabled(self) -> bool:
    """The setting, off when unset, unreadable or unknown to a params library built before the key existed. Add Extra Boost
    does not gate it: when both read on, this wins and Add Extra Boost is the one that stays off."""
    try:
      if self.params is None:
        self.params = Params()
      return bool(self.params.get_bool(PARAM))
    except Exception:
      return False

  def poll(self) -> bool:
    """Advance one frame and re-read the setting when due. Returns whether the assist is in control:
    on, or switched off with a lift still easing out. The planner hook calls this before choosing
    between this controller and Accel Boost; the next update() then uses the same frame."""
    self.frame += 1
    self._update_params()
    self._polled = True
    return self.engaged

  @property
  def engaged(self) -> bool:
    return self.enabled or self.lift != 0.

  def update(self, sm, a_model: float, a_chill: float, is_e2e: bool, reset_state: bool,
             steer_lat_accel: float = 0., lead_gate: bool = False) -> float:
    """Return the e2e candidate; a_model unchanged whenever the feature is off or idle.
    a_chill: the floor, the lower of the planner's lead MPC and cruise candidates and the approach pace.
    steer_lat_accel: lateral acceleration from the measured steering angle.
    lead_gate: fade the lift out toward a closing or braking lead (accel_boost.lead_slowing)."""
    if not self._polled:
      self.poll()
    self._polled = False

    # switched off with a lift on: it eases out below, then the controller idles
    if not self.enabled and self.lift == 0.:
      self._reset(Inhibit.disabled)
      return a_model
    if not is_e2e or reset_state:
      self._reset(Inhibit.inactive)
      return a_model

    md = sm['modelV2']
    cs = sm['carState']
    lead = sm['radarState'].leadOne
    v_ego = cs.vEgo
    vel = np.asarray(md.velocity.x, dtype=float)
    yaw_rate = np.asarray(md.orientationRate.z, dtype=float)
    if (len(vel) != ModelConstants.IDX_N or len(yaw_rate) != ModelConstants.IDX_N or
        not (np.isfinite(vel).all() and np.isfinite(yaw_rate).all()) or
        not all(math.isfinite(x) for x in (v_ego, a_model, a_chill, steer_lat_accel))):
      self._reset(Inhibit.invalid)
      return a_model

    # the road's geometry at the current speed, not the plan's speeds, which flicker. The path
    # reads a sustained bend 10-20% low, so the measured one counts too
    lat_ahead = lateral_accel_ahead(vel, yaw_rate, v_ego, steer_lat_accel)

    self.floor = a_chill
    # the model's decision, now and over its plan: a gentle coast toward a stop still lets go
    self.plan_fade = float(np.interp(-planned_slowdown(v_ego, vel, lead) / HORIZON, GAIN_BP, [0., 1.]))
    # Honda Bosch-A's lead gate, once per frame: the lift scales out below, and no launch comes on under it
    slowing = bool(lead_gate) and lead_slowing(sm, v_ego)
    # stop-and-go stays the model's: the gain fades in above walking pace, or behind a lead driving off,
    # unless the model asks for a stop or the car signals a turn. A launch only where lead_slowing is
    # evaluated (the Honda gate) and never while it holds: it comes on only for a lead the XCP radar confirms
    # (xcp_confirmed_a_lead), which exists only on Honda Bosch-A with the XCP Radar Assist on.
    at_speed = float(np.interp(v_ego, [MIN_SPEED, FULL_SPEED], [0., 1.]))
    held = (at_speed >= 1. or md.action.shouldStop or cs.leftBlinker or cs.rightBlinker or slowing or not lead_gate)
    self.launch = 0. if held else (1. - at_speed) * lead_launch(lead, v_ego, xcp_confirmed_a_lead(sm, lead))
    self.gain = min(float(np.interp(a_model, GAIN_BP, [0., 1.])), self.plan_fade) * (at_speed + self.launch)
    gap = max(0., self.floor - a_model)
    fade = float(np.interp(lat_ahead, FADE_LAT_BP, [1., 0.]))
    fade_step = self.fade_jerk * self.dt / max(gap, MIN_GAP)
    self.fade = fade if self._fresh else float(np.clip(fade, self.fade - fade_step, self.fade + fade_step))
    self._fresh = False

    if not self.enabled:
      self.inhibit = Inhibit.disabled
    elif md.meta.laneChangeState != LaneChangeState.off:
      self.inhibit = Inhibit.laneChange
    else:
      self.inhibit = Inhibit.none
    if lead_gate:
      if slowing:
        self.lead_scale = max(0., self.lead_scale - self.dt / LEAD_GATE_FADE_OUT_S)
      else:
        self.lead_scale = min(1., self.lead_scale + self.dt / LEAD_GATE_FADE_IN_S)
    else:
      self.lead_scale = 1.
    target = self.gain * self.fade * self.lead_scale * gap if self.inhibit == Inhibit.none else 0.
    # The candidate, not the lift, is what rises on the jerk: the lift is free to take up the model's wander under a
    # steady candidate, and gives way as the model's own acceleration rises. (zoompilot e2e_set_speed/controller.py;
    # we had rate-limited the lift's authority at REENGAGE_JERK / gap and the lift at the cruise jerk.)
    rise_jerk = float(np.interp(self.launch, [0., 1.], [RISE_JERK, LAUNCH_RISE_JERK]))
    rise = max(self.e2e + rise_jerk * self.dt - a_model, 0.)
    # Normally the lift eases off at LIFT_FALL. When the model starts to brake the gain drops, and
    # the lift may drop with it in one frame, so at gain 0 the model's braking is not delayed.
    fall = max(LIFT_FALL * self.dt, (1. - self.gain) * self.lift)
    self.lift = max(min(target, rise), self.lift - fall)
    self.e2e = a_model + self.lift
    return self.e2e
