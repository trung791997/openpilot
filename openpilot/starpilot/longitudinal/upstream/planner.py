#!/usr/bin/env python3
import math
import time
import numpy as np

import openpilot.cereal.messaging as messaging
from opendbc.car.interfaces import ACCEL_MIN, ACCEL_MAX
from openpilot.common.constants import CV
from openpilot.common.filter_simple import FirstOrderFilter
from openpilot.common.realtime import DT_MDL
from openpilot.selfdrive.modeld.constants import ModelConstants
from openpilot.selfdrive.controls.lib.accel_boost import AccelBoost
from openpilot.selfdrive.controls.lib.curve_speed import CurveSpeed
from openpilot.selfdrive.controls.lib.longcontrol import LongCtrlState
from openpilot.starpilot.longitudinal.upstream.mpc import LongitudinalMpc, LongitudinalPlanSource, get_T_FOLLOW
from openpilot.starpilot.longitudinal.lane_change_gap import LaneChangeGap, project as project_lane_gap
from openpilot.starpilot.longitudinal.lead_approach import LeadApproach, LeadApproachKey, project as project_approach
from openpilot.starpilot.longitudinal.upstream.mpc import T_IDXS as T_IDXS_MPC
from openpilot.selfdrive.controls.lib.drive_helpers import CONTROL_N, get_accel_from_plan, should_stop
from openpilot.selfdrive.car.cruise import V_CRUISE_MAX, V_CRUISE_UNSET
from openpilot.common.swaglog import cloudlog
from openpilot.starpilot.longitudinal.set_speed_assist.controller import SetSpeedAssistController
from openpilot.starpilot.longitudinal.follow_gate import FollowGate
from openpilot.starpilot.longitudinal.honda_coast import HondaCoastRules
from openpilot.starpilot.longitudinal.set_speed_assist.hook import e2e_candidate as set_speed_assist_candidate
from openpilot.starpilot.longitudinal.cruise_ceiling import select_cruise_ceiling
from openpilot.starpilot.longitudinal.downhill_coast import speed_error as downhill_speed_error
from openpilot.starpilot.longitudinal.upstream import extra_boost_port, force_stop_port
from openpilot.starpilot.longitudinal.lead_takeoff_op import (TAKEOFF_ACCEL_MAX, TAKEOFF_TOTAL_BP, TAKEOFF_TOTAL_MAX,
                                                              takeoff_cap)

J_CRUISE_VALS = [1.6, 1.2, 0.8, 0.6]
J_CRUISE_BP = [0., 10.0, 25., 40.]
A_CRUISE_MIN = -0.5
A_FORCE_DECEL_MIN = -1.2  # unresponsive driver, soft disable
CONTROL_N_T_IDX = ModelConstants.T_IDXS[:CONTROL_N]
# comma openpilot 1.0 Autospeed (RELEASES.md 1.0; selfdrive/controls/lib/longitudinal_planner.py): the model's e2e target is
# always one of the candidates in the min() with the MPC and cruise targets, so the set speed is a maximum. There is no chill/
# experimental split on this planner, so every place the stock planner used to ask experimentalMode "is e2e taken?" answers
# this constant. The StarPilot planner (selfdrive/controls/lib/longitudinal_planner.py) does not read it.
AUTOSPEED = True


def get_cruise_accel(v_cruise, v_ego, a_cruise_prev, a_target_prev, dt, a_min=A_CRUISE_MIN,
                     *, jerk_limit=True, downhill_error=None, takeoff=None):  # BOSCH-A: jerk_limit=False only for the engage init (hook 3/3)
  max_accel = ACCEL_MAX
  if takeoff is not None:  # Faster Lead Takeoff port (off: takeoff is None and this is the stock cap). takeoff = (e2e, v_actual, steer_deg, CP)
    e2e, v_actual, angle_steers, cp = takeoff
    max_accel = TAKEOFF_ACCEL_MAX if e2e else takeoff_cap(v_actual, ACCEL_MAX)
    if not e2e:  # the StarPilot planner's total-acceleration (longitudinal + lateral) limit, takeoff table
      a_y = v_actual ** 2 * angle_steers * CV.DEG_TO_RAD / (cp.steerRatio * cp.wheelbase)
      max_accel = min(max_accel, math.sqrt(max(float(np.interp(v_actual, TAKEOFF_TOTAL_BP, TAKEOFF_TOTAL_MAX)) ** 2 - a_y ** 2, 0.)))
  target_accel = np.clip(v_cruise - v_ego, a_min, max_accel)
  if downhill_error is not None:  # Coast Downhills: gravity may carry the car above set speed; never asks for gas
    target_accel = np.clip(downhill_error, a_min, 0.)
  if not jerk_limit:
    return float(target_accel)
  j_cruise = np.interp(v_ego, J_CRUISE_BP, J_CRUISE_VALS)
  target_accel = float(np.clip(target_accel, min(a_cruise_prev, a_target_prev) - j_cruise * dt, a_cruise_prev + j_cruise * dt))

  return min(target_accel, 0.) if downhill_error is not None else target_accel


class LongitudinalPlanner(HondaCoastRules):
  extra_boost_mps2 = 0.0  # EXTRA BOOST PORT: class default, so a planner built without __init__ (tests) publishes none

  def __init__(self, CP, init_v=0.0, init_a=0.0, dt=DT_MDL, *, developer_tuning=None, bosch_a=None, lead_takeoff=None):
    self.CP = CP
    tuning = developer_tuning or {}
    self.action_delay_override = tuning.get("delay")
    self.stop_speed = tuning.get("stop_speed", .3)
    self.tuning_accel_ceiling = tuning.get("max_accel")
    self.accel_ceiling = min(ACCEL_MAX, tuning.get("max_accel", ACCEL_MAX))
    self.lead_takeoff_port = lead_takeoff  # Faster Lead Takeoff port (lead_takeoff_op.py); None keeps the stock path
    self.mpc = LongitudinalMpc(dt=dt)
    self.lane_gap_logged_follow = None  # last follow time written to the cloudlog by log_lane_gap(); None = gap not active
    self.lane_change_gap = LaneChangeGap()  # LANE-CHANGE GAP PORT; steps only with a policy from lane_change_gap_port
    self.lead_approach = LeadApproach(dt, getattr(CP, 'longitudinalActuatorDelay', 0.0))  # LEAD-APPROACH PORT; steps only with a key from lead_approach_port
    # ---- BOSCH-A HOOK 1/3 (owner toggles; not in upstream 521db4c8) ----
    # Same two features, same car gates and same order relative to the MPC and the final clip as StarPilot's
    # selfdrive/controls/lib/longitudinal_planner.py. There are no toggles (owner 2026-11-13): on a verified Bosch-A Honda
    # with openpilot longitudinal HumanFollowing, HumanAcceleration and Stock Brake Feel (with the brake onset ramp inside
    # it) are always on (Stock Brake Feel only with the radar on; HumanFollowing/HumanAcceleration,
    # the release smoothing and the Accel Boost lead gate also vision-only); any other car gets upstream's planner. `bosch_a` is ignored (kept for
    # replay harnesses).
    self.bosch_a_model_leads = None  # HumanFollowing + HumanAcceleration
    self.bosch_a_long = None         # Stock Brake Feel
    import time
    from openpilot.starpilot.longitudinal import human_acceleration, human_following
    if human_following.enabled_for(CP):
      from openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.long_mpc import ModelLeadHistory, qualified_model_leads
      self.bosch_a_model_leads = ModelLeadHistory()
      self.bosch_a_human = (human_following, human_acceleration, qualified_model_leads, time.monotonic_ns)
    from openpilot.starpilot.longitudinal.honda_bosch_a_long import HondaBoschALongEnhancement
    enhancement = HondaBoschALongEnhancement(CP, dt)
    self.bosch_a_long = enhancement if enhancement.stock_feel else None
    # Bosch-A brake release smoothing + short plan read-ahead (always on for Bosch-A Hondas; bosch_a_release.py).
    from openpilot.starpilot.longitudinal.bosch_a_release import BoschARelease
    self.bosch_a_release = BoschARelease(CP, dt)
    # Bosch-A stop hold + no gas inside the stop gap (always on for Bosch-A Hondas with the radar; bosch_a_stop_gap.py).
    from openpilot.starpilot.longitudinal.bosch_a_stop_gap import BoschAStopGap
    self.bosch_a_stop_gap = BoschAStopGap(CP, dt)
    from openpilot.starpilot.longitudinal.bosch_a_toggles import vehicle_supported
    # lead gate on Bosch-A Hondas, radar on or vision-only (owner 2026-11-13); same as the StarPilot planner (commaai/openpilot#39015)
    self.accel_boost = AccelBoost()  # upstream per-personality boost (commaai 7e5662a4db, 8ca7fef60d)
    self.boost_lead_gate = vehicle_supported(CP)  # gates only the Set Speed Assist lift
    self.accel_boost_added = 0.0  # what the boost added to the e2e target this frame; published as accelBoost
    self.set_speed_assist = SetSpeedAssistController(dt=dt)
    self.set_speed_assist_active = False  # SetSpeedAssist owns the e2e candidate this frame; Accel Boost is off
    self.follow_gate = FollowGate(dt=dt)  # StockFollowMpcWins (default off): see follow_gate.py
    self.extra_boost_state = extra_boost_port.Encouragement()  # EXTRA BOOST PORT; steps only with extra_boost=True from extra_boost_port
    self.extra_boost_mps2 = 0.0  # what Add Extra Boost added to the final target this frame; published as extraBoostMps2
    # ---- end BOSCH-A HOOK ----
    self.fcw = False
    self.dt = dt
    self.init_honda_coast()  # HONDA COAST PORT (honda_coast.py); both rules stay off until plannerd calls set_coast_switches
    self.curve_speed = CurveSpeed(dt)
    # compat: upstream removed the throttle gate (#39097); nothing is gated now, so the constant keeps the field
    # longitudinalPlan.allowThrottle and planner_host's getattr(planner, 'allow_throttle') truthful (always True)
    self.allow_throttle = True
    self.downhill_surplus_mps = 0.  # Coast Downhills allowance above set speed; plannerd refreshes it from the saved settings

    self.v_desired_filter = FirstOrderFilter(init_v, 2.0, self.dt)
    self.a_cruise = init_a
    self.output_a_target = init_a
    self.output_should_stop = False
    self.force_stop_plan = None  # FORCE STOP PORT: the StopPlan acted on this frame, None when there is none
    self.planner_cruise_speed = None  # m/s: final cruise target of the last update(), published as plannerCruiseSpeed (ICBM reads it)

    self.v_desired_trajectory = np.zeros(CONTROL_N)
    self.a_desired_trajectory = np.zeros(CONTROL_N)
    self.j_desired_trajectory = np.zeros(CONTROL_N)

  def log_lane_gap(self, gap_follow, base_follow, v_ego):
    # Logging only (never feeds control): one cloudlog event when the close lane-change gap starts, when its follow time moves
    # by >= 0.05 s from the last logged value, and when it ends. swaglog reaches the rlog as logMessage.
    logged = self.lane_gap_logged_follow
    if gap_follow is None:
      state = 'end' if logged is not None else None
    elif logged is None:
      state = 'start'
    else:
      state = 'ramp' if abs(gap_follow - logged) >= 0.05 else None
    if state is None:
      return
    self.lane_gap_logged_follow = None if gap_follow is None else gap_follow
    cloudlog.event('lane_change_gap', state=state, follow_s=float(base_follow if gap_follow is None else gap_follow),
                   base_follow_s=float(base_follow), v_ego=float(v_ego))

  def update(self, sm, *, cruise_ceiling=None, stop_plan=None, stop_room=None, now_ns: int | None = None, drive_id: int = 0,
             wheel_coast=None, lane_change_policy=None,
             lead_approach_key: LeadApproachKey | None = None, extra_boost: bool = False):
    v_ego = sm['carState'].vEgo
    now_ns = time.monotonic_ns() if now_ns is None else now_ns
    faster_takeoffs = self.lead_takeoff_port.sample(self.CP, sm, now_ns) if self.lead_takeoff_port is not None else False
    steer_angle_without_offset = sm['carState'].steeringAngleDeg - sm['vehicleParameters'].angleOffsetDeg
    takeoff = (AUTOSPEED, v_ego, steer_angle_without_offset, self.CP) if faster_takeoffs else None
    personality = sm['selfdriveState'].personality
    v_cruise_kph = min(sm['carState'].vCruise, V_CRUISE_MAX)
    v_cruise = v_cruise_kph * CV.KPH_TO_MS
    a_cruise_min = A_CRUISE_MIN
    long_control_off = sm['controlsState'].longControlState == LongCtrlState.off
    ceiling = select_cruise_ceiling(
      cruise_ceiling, driver_v_cruise_kph=sm['carState'].vCruise, driver_cruise_mps=v_cruise,
      system_long_available=self.CP.openpilotLongitudinalControl, long_control_active=not long_control_off,
      selfdrive_enabled=sm['selfdriveState'].enabled, force_decel=sm['controlsState'].forceDecel,
    )
    if ceiling.effective_mps is not None:
      v_cruise = ceiling.effective_mps
    if sm['controlsState'].forceDecel:
      v_cruise = 0.0
      a_cruise_min = A_FORCE_DECEL_MIN

    # Reset current state when not engaged, or user is controlling the speed
    reset_state = long_control_off if self.CP.openpilotLongitudinalControl else not sm['selfdriveState'].enabled
    # PCM cruise speed may be updated a few cycles later, check if initialized
    v_cruise_initialized = sm['carState'].vCruise != V_CRUISE_UNSET
    reset_state = reset_state or not v_cruise_initialized
    # ---- FORCE STOP PORT 1/4 (alpha, force_stop_port.py): stop_plan is None unless Force Stop was on when plannerd started, and
    # then every line of the port below is skipped. Same rejects as the StarPilot planner. ----
    stop = None if stop_plan is None else force_stop_port.accepted(
      stop_plan, model_ns=sm.logMonoTime['modelV2'], reset_state=bool(reset_state), gas=bool(sm['carState'].gasPressed),
      brake=bool(sm['carState'].brakePressed), force_decel=bool(sm['controlsState'].forceDecel))
    self.force_stop_plan = stop
    stop_forcing = bool(stop is not None and stop.forcing)
    # ---- WHEEL COAST PORT (wheel_coast_port.py): wheel_coast is None unless the port is on, and then nothing below runs. The same
    # CoastPlan the StarPilot planner takes: a speed ceiling lowers v_cruise, force_decel zeroes it, brake_floor sets the cruise
    # acceleration floor (forceDecel's deeper floor still wins). ----
    coast_blocked = False  # EXTRA BOOST PORT: Add Extra Boost stays out of wheel coast's force decel, pulse and brake floor
    if wheel_coast is not None:
      owner, wheel_params = wheel_coast
      pulse_lead = any(lead.present and (v_ego - lead.vLead > 0.5 or lead.aLeadK < -0.4 or lead.dRel < max(18.0, 2.0 * v_ego))
                       for lead in (sm['radarState'].leadOne, sm['radarState'].leadTwo))
      coast_plan = owner.sample(wheel_params, self.CP, sm, now_ns=now_ns, target_mps=v_cruise, lead_relevant=bool(pulse_lead),
                                stop_context=bool(sm['carState'].standstill or sm['controlsState'].forceDecel or stop_forcing or
                                                  sm['modelV2'].action.shouldStop or not self.allow_throttle))
      if coast_plan.speed_ceiling_mps is not None:
        v_cruise = min(v_cruise, coast_plan.speed_ceiling_mps)
      if coast_plan.force_decel:
        v_cruise = 0.0
      coast_blocked = bool(coast_plan.force_decel or coast_plan.pulse_coasting or coast_plan.brake_floor is not None)
      if coast_plan.brake_floor is not None:
        a_cruise_min = coast_plan.brake_floor
        if sm['controlsState'].forceDecel:
          a_cruise_min = min(a_cruise_min, A_FORCE_DECEL_MIN)
    # plannerCruiseSpeed for ICBM: the minimum of every limiter that reaches v_cruise here: the driver set speed (vCruise),
    # the SLC/cruise ceiling (already folded in above), 0 on forceDecel, and Force Stop's profile speed while it forces a stop
    # (0 once it commits to should_stop). Limiters that only shape the MPC/e2e accel are NOT included: curve speed (e2e accel
    # offset), lead following, Coast Downhills allowance (raises, never lowers), takeoff floor, HumanAcceleration cap, Bosch-A shapers.
    planner_cruise = v_cruise
    if stop is not None and stop.should_stop:
      planner_cruise = 0.0
    elif stop_forcing and stop.speed_ceiling_mps is not None:
      planner_cruise = min(planner_cruise, max(0.0, float(stop.speed_ceiling_mps)))
    self.planner_cruise_speed = float(planner_cruise)

    if reset_state:
      self.v_desired_filter.x = v_ego
      self.output_a_target = np.clip(sm['carState'].aEgo, ACCEL_MIN, ACCEL_MAX)
      self.a_cruise = self.output_a_target
      self.curve_speed.reset()
      self.accel_boost.reset()

    # Prevent divergence, smooth in current v_ego
    self.v_desired_filter.x = max(0.0, self.v_desired_filter.update(v_ego))

    # No change cost when user is controlling the speed, or when standstill
    prev_accel_constraint = not (reset_state or sm['carState'].standstill)

    self.mpc.set_weights(prev_accel_constraint, personality=personality)
    # set_cur_state stays before hook 2/3: upstream_lead_paths reads self.mpc.x0[1] (same order as before the sync)
    if self.CP.openpilotLongitudinalControl:
      self.mpc.set_cur_state(self.v_desired_filter.x, self.output_a_target)
    else:
      self.mpc.set_cur_state(v_ego, sm['carState'].aEgo)
    # ---- BOSCH-A HOOK 2/3: HumanFollowing lead paths and the HumanAcceleration MPC cap (StarPilot planner: the
    # mpc.update call). Empty (stock call) unless the car passes human_following.enabled_for. When lead_paths are
    # supplied they replace upstream's model/radar fused lead trajectories (mpc.update, lead_paths kwarg). ----
    bosch_a_mpc = {}
    # ---- LEAD-APPROACH PORT (lead_approach_port.py): lead_approach_key is None unless the saved Approaching lead buffer is on and the
    # port is hosted; then the same LeadApproach the StarPilot planner runs (same rates and gates; blocked while reset_state) returns a
    # slightly longer follow time for the MPC, or None. Approach has priority over the lane-change gap, and while it is active the gap
    # is not long_active (so its ramp resets), exactly as in the StarPilot planner. ----
    base_follow = get_T_FOLLOW(personality)
    approach_follow = self.lead_approach.step(
      lead_approach_key, project_approach(sm, self.CP, now_ns, lead_approach_key) if lead_approach_key is not None else None,
      base_follow, blocked=bool(reset_state))
    # ---- end LEAD-APPROACH PORT ----
    # ---- LANE-CHANGE GAP PORT (lane_change_gap_port.py): lane_change_policy is None unless the saved Close lane-change gap is on and
    # the port is hosted; then the same LaneChangeGap the StarPilot planner runs (same ramp, abort and freshness gates) returns a
    # shorter follow time for the MPC, or None. radarState (XCP-assisted when radard pairs a target) is read by project(). ----
    gap_follow = self.lane_change_gap.step(
      lane_change_policy, project_lane_gap(sm, now_ns) if lane_change_policy is not None else None,
      base_follow=base_follow,
      long_active=bool(self.CP.openpilotLongitudinalControl and sm['carControl'].longActive and not reset_state and
                       sm['selfdriveState'].enabled and approach_follow is None))
    self.log_lane_gap(gap_follow, base_follow, v_ego)
    follow = approach_follow if approach_follow is not None else gap_follow
    if follow is not None:
      bosch_a_mpc['follow_seconds'] = follow
    if self.bosch_a_model_leads is not None:
      human_following, human_acceleration, qualified_model_leads, clock_ns = self.bosch_a_human
      # Not part of commaai 1.0 (fork-only): kept on its chill base under Autospeed, so the HumanAcceleration cap still applies.
      human_accel_base = human_acceleration.get_max_accel(v_ego)
      model = qualified_model_leads(sm, clock_ns(), self.bosch_a_model_leads)
      bosch_a_mpc['lead_paths'] = human_following.upstream_lead_paths(model, sm['radarState'], self.mpc.x0[1])
      if human_acceleration.applies(personality):
        bosch_a_mpc['acceleration_max'] = human_acceleration.cap(human_accel_base, v_cruise, v_ego)
    # ---- end BOSCH-A HOOK ----
    self.mpc.update(sm['modelV2'] if self.CP.openpilotLongitudinalControl else None, sm['radarState'],
                    personality=personality, **bosch_a_mpc)

    self.v_desired_trajectory = np.interp(CONTROL_N_T_IDX, T_IDXS_MPC, self.mpc.v_solution)
    self.a_desired_trajectory = np.interp(CONTROL_N_T_IDX, T_IDXS_MPC, self.mpc.a_solution)
    self.j_desired_trajectory = np.interp(CONTROL_N_T_IDX, T_IDXS_MPC[:-1], self.mpc.j_solution)

    # TODO counter is only needed because radar is glitchy, remove once radar is gone
    self.fcw = self.mpc.crash_cnt > 2 and not sm['carState'].standstill
    if self.fcw:
      cloudlog.info("FCW triggered")

    # Save starting point for next iteration
    a_prev = self.output_a_target

    action_delay = self.CP.longitudinalActuatorDelay if self.action_delay_override is None else self.action_delay_override
    action_t = self.bosch_a_release.action_t(action_delay)
    output_a_target_mpc = get_accel_from_plan(self.v_desired_trajectory, self.a_desired_trajectory, CONTROL_N_T_IDX,
                                              action_t=action_t)
    output_should_stop_mpc = should_stop(v_ego, output_a_target_mpc, self.stop_speed)
    curve_offset = self.curve_speed.update(sm['modelV2'], sm['vehicleParameters'].roll)
    output_a_target_e2e = sm['modelV2'].action.desiredAcceleration + curve_offset
    output_should_stop_e2e = sm['modelV2'].action.shouldStop
    if stop is not None:  # FORCE STOP PORT 2/4: after the driver's resume the stopped car may move off
      output_a_target_e2e = force_stop_port.resume_floor(
        stop, output_a_target_e2e, speed=v_ego, v_cruise=v_cruise, reset_state=bool(reset_state), fcw=bool(self.fcw),
        allow_throttle=bool(self.allow_throttle), solver_ok=self.mpc.solution_status == 0,
        lead_present=bool(sm['radarState'].leadOne.present or sm['radarState'].leadTwo.present))

    # Coast Downhills (same rule as the StarPilot planner, starpilot/longitudinal/downhill_coast.py): on a descent with nothing ahead,
    # the speed error is held at zero up to the saved allowance above set speed, so gravity carries the car instead of the brakes.
    downhill_error = None
    cs_dh = sm['carState']
    if (self.downhill_surplus_mps > 0. and self.CP.openpilotLongitudinalControl and sm['selfdriveState'].enabled and
        not long_control_off and sm['carControl'].longActive and not reset_state and ceiling.effective_mps is None and
        v_cruise == v_cruise_kph * CV.KPH_TO_MS and v_ego >= v_cruise >= 5. and not self.fcw and
        not sm['controlsState'].forceDecel and not (output_should_stop_mpc or output_should_stop_e2e) and
        getattr(self.mpc, 'solution_status', 0) == 0 and
        not any(lead.present for lead in (sm['radarState'].leadOne, sm['radarState'].leadTwo)) and
        not (cs_dh.standstill or cs_dh.gasPressed or cs_dh.brakePressed) and len(sm['carControl'].orientationNED) == 3 and
        all(getattr(sm, 'valid', {}).get(s, False) and getattr(sm, 'alive', {}).get(s, False)
            for s in ('carState', 'carControl', 'controlsState', 'radarState', 'modelV2'))):
      limit = min(v_cruise + self.downhill_surplus_mps, V_CRUISE_MAX * CV.KPH_TO_MS)
      downhill_error = downhill_speed_error(v_cruise, v_ego, cs_dh.aEgo, sm['carControl'].orientationNED[1], limit=limit, delay=action_t)

    # ---- HONDA COAST PORT 1/2 (honda_coast.py, HondaCoastToSetSpeed, default off): the same Coast to Set Speed rule as the StarPilot
    # planner. While it is active the cruise candidate brakes no harder than a coast; every other candidate is untouched. ----
    if self.coast_to_set:
      coast_floor = self._coast_to_set_step(v_ego, v_cruise, v_cruise_kph * CV.KPH_TO_MS, float(sm['carState'].aEgo),
                                            sm['radarState'], bool(reset_state))
      if coast_floor is not None:
        a_cruise_min = max(a_cruise_min, -coast_floor)

    a_cruise_prev = self.a_cruise  # Set Speed Assist's floor takes last frame's cruise candidate
    # a_cruise_min is A_FORCE_DECEL_MIN only on forceDecel; v_cruise here is already after select_cruise_ceiling and the forceDecel zeroing
    self.a_cruise = get_cruise_accel(v_cruise, self.v_desired_filter.x, self.a_cruise, self.output_a_target, self.dt, a_cruise_min,
                                   downhill_error=downhill_error, takeoff=takeoff)
    cruise_should_stop = should_stop(v_ego, self.a_cruise)

    # Accel Boost (commaai per-personality boost): adds a bias and a gain on the model's accel to the e2e target while the plan
    # ahead is clear; no gas override involved. curve_offset is the Curve Speed offset already inside the e2e target.
    # With the SetSpeedAssist param on (default off) Set Speed Assist replaces Accel Boost, which then does not run. Off, and
    # with no lift left to ease out, this is exactly the Accel Boost call.
    # is_e2e: the e2e candidate is always taken below (Autospeed, commaai 1.0), so the model is always followed;
    # a_mpc: the MPC candidate above at the planner's action time;
    # v_target: v_cruise after the ceiling.
    unboosted_e2e = output_a_target_e2e
    output_a_target_e2e, self.set_speed_assist_active = set_speed_assist_candidate(
      self.set_speed_assist, self.accel_boost, sm, a_model=output_a_target_e2e, a_mpc=output_a_target_mpc,
      a_cruise_prev=a_cruise_prev, a_cruise=self.a_cruise, v_target=v_cruise,
      is_e2e=AUTOSPEED, reset_state=bool(reset_state),
      lead_gate=self.boost_lead_gate, curve_offset=curve_offset)
    self.accel_boost_added = 0.0 if self.set_speed_assist_active else float(output_a_target_e2e - unboosted_e2e)

    # ---- EXTRA BOOST PORT (extra_boost_port.py): extra_boost is False unless the saved Add Extra Boost is on (and SetSpeedAssist is
    # off) and the port is hosted; then nothing below runs when it is False. Same Encouragement.update call as the StarPilot planner
    # (converge=True, default scale) on the model's own e2e accel (unboosted_e2e, which only equals the raw model while no curve
    # offset is applied, and the port is blocked while one is); its result joins the e2e candidate as max(candidate, encouraged),
    # exactly where the StarPilot planner takes max(manual_model, encouraged_model). Encouragement returns at most min(MPC, cruise)
    # while it boosts and the model's accel otherwise, so the e2e candidate is only ever raised, and the min() below still
    # applies every other candidate. Set Speed Assist on (or still easing its lift out) makes this inert: it wins. ----
    extra_active = bool(extra_boost) and not self.set_speed_assist_active
    extra_blocked, encouraged_model, without_extra_boost = True, None, output_a_target_e2e
    if extra_active:
      extra_blocked = extra_boost_port.blocked(
        sm, drive_id=drive_id, reset_state=bool(reset_state), fcw=bool(self.fcw), allow_throttle=bool(self.allow_throttle),
        should_stop=bool(output_should_stop_mpc or output_should_stop_e2e or cruise_should_stop),
        solution_ok=self.mpc.solution_status == 0, curve_offset=curve_offset, stop=stop,
        downhill=downhill_error is not None, coast_blocked=coast_blocked)
      encouraged_model = extra_boost_port.step(
        self.extra_boost_state, sm, self.CP, now_ns=now_ns, drive_id=drive_id, dt=self.dt, v_ego=v_ego, v_cruise=v_cruise,
        steer_angle=steer_angle_without_offset, model_accel=unboosted_e2e, mpc_accel=output_a_target_mpc,
        cruise_accel=self.a_cruise, follow_seconds=float(self.mpc.params[0, 4]),
        uncapped=ceiling.effective_mps is None, slc_limited=ceiling.effective_mps is not None, is_blocked=extra_blocked)
      output_a_target_e2e = max(output_a_target_e2e, encouraged_model)
    elif self.extra_boost_state.drive_id is not None:
      self.extra_boost_state = extra_boost_port.Encouragement()  # off, or Set Speed Assist took over: no boost carries over
    # ---- end EXTRA BOOST PORT ----

    # Stock Brake Feel depth cap on the lead MPC candidate only (no need floor here; the build rate is in step()); d2 t1297.6 red-light let-off, 2026-11-15
    lead_a = output_a_target_mpc
    if self.bosch_a_long is not None:
      lead_a = self.bosch_a_long.lead(
        lead_one=sm['radarState'].leadOne, lead_two=sm['radarState'].leadTwo, target=float(output_a_target_mpc),
        v_ego=v_ego, stopping=bool(output_should_stop_mpc or stop_forcing), standstill=bool(sm['carState'].standstill),
        reset_state=bool(reset_state), fcw=bool(self.fcw), floor=False,
        driver_override=bool(sm['carState'].gasPressed or sm['carState'].brakePressed), prev=float(a_prev),
        model_lead=next(iter(sm['modelV2'].leadsV3), None))
    # ---- HONDA COAST PORT 2/2 (honda_coast.py, HondaLeadCoast, default off): the same Coast Behind Far Cars rule as the StarPilot planner.
    # Only the lead candidate is raised to a coast. The follow gate below keeps the value from before, so the model's candidate
    # is never raised by a coast. ----
    lead_a_uncoasted = lead_a
    if self.lead_coast:
      coast_floor = self._lead_coast_step(v_ego, sm['radarState'], bool(reset_state), standstill=bool(sm['carState'].standstill),
                                          stopping=bool(output_should_stop_mpc or stop_forcing))
      if coast_floor is not None and lead_a >= float(output_a_target_mpc):  # not while Stock Brake Feel deepened it
        lead_a = max(lead_a, -coast_floor)
    candidates = [(lead_a, self.mpc.source, output_should_stop_mpc),
                  (self.a_cruise, LongitudinalPlanSource.cruise, cruise_should_stop)]
    # FOLLOW GATE (follow_gate.py, setting StockFollowMpcWins, default off): while steadily following an XCP-confirmed lead the e2e
    # candidate is raised to at most the lead MPC candidate above (never lowered, never over lead_a), so the min() below can only
    # come out lower or equal to min(lead_a, cruise, ...) as stock. Off, or any condition not met: floor is None and nothing changes.
    follow_floor = self.follow_gate.update(sm, a_model=unboosted_e2e, a_e2e=output_a_target_e2e, a_mpc=float(lead_a_uncoasted),
                                           a_cruise=float(self.a_cruise), reset_state=bool(reset_state), fcw=bool(self.fcw))
    if follow_floor is not None:
      output_a_target_e2e = max(output_a_target_e2e, follow_floor)
    # Autospeed (commaai 1.0): e2e is always in the min, whatever selfdriveState.experimentalMode says. This replaces the
    # chill gating kept from the owner decision of 2026-12-09.
    if AUTOSPEED:
      candidates.append((output_a_target_e2e, LongitudinalPlanSource.e2e, output_should_stop_e2e))
    # FORCE STOP PORT 3/4: the committed stop is one more candidate; should_stop at Force Stop's handoff point
    stop_a = force_stop_port.candidate(stop, stop_room, speed=v_ego, prev_accel=float(a_prev), dt=self.dt)
    if stop_a is not None:
      candidates.append((stop_a, LongitudinalPlanSource.cruise, False))

    output_a_target, self.mpc.source, _ = min(candidates, key=lambda c: c[0])
    extra_boost_ceiling = min(encouraged_model, output_a_target) if encouraged_model is not None else 0.0  # EXTRA BOOST PORT
    self.output_should_stop = bool(stop is not None and stop.should_stop) or any(should_stop for _, _, should_stop in candidates)
    if self.lead_takeoff_port is not None and self.lead_takeoff_port.enabled:
      # Faster Lead Takeoff (the StarPilot planner's takeoff site, longitudinal_planner.py:755-773): floor the final
      # target while a lead departs; the raised cap is the StarPilot planner's (TAKEOFF_ACCEL_MAX min the tuning).
      takeoff_ceiling = TAKEOFF_ACCEL_MAX if faster_takeoffs else self.accel_ceiling
      if self.tuning_accel_ceiling is not None:
        takeoff_ceiling = min(takeoff_ceiling, self.tuning_accel_ceiling)
      output_a_target, self.output_should_stop = self.lead_takeoff_port.step(
        sm, self.CP, now_ns=now_ns, drive_id=drive_id, target=output_a_target, should_stop=self.output_should_stop,
        faster_takeoffs=faster_takeoffs, v_ego=v_ego, v_cruise=v_cruise, steer_angle=steer_angle_without_offset,
        experimental=AUTOSPEED, ceiling=takeoff_ceiling,
        base_cap=ACCEL_MAX, mpc_accel=output_a_target_mpc, follow_seconds=float(self.mpc.params[0, 4]),
        reset_state=bool(reset_state), fcw=bool(self.fcw), allow_throttle=bool(self.allow_throttle),
        curve_offset=curve_offset, solution_status=self.mpc.solution_status)
    if stop_a is not None:
      # Force Stop is a safety stop: it overrides any takeoff floor, so re-apply its target and should_stop afterwards.
      output_a_target = min(output_a_target, stop_a)
      self.output_should_stop = bool(stop is not None and stop.should_stop) or self.output_should_stop
    # ---- BOSCH-A HOOK 3/3: last shapers before the final clip, in StarPilot's order (HumanAcceleration cap, then
    # the Stock Brake Feel step). Inert on any car that is not a verified Bosch-A Honda. ----
    if 'acceleration_max' in bosch_a_mpc:  # unset when HumanAcceleration skips this personality
      output_a_target = min(output_a_target, bosch_a_mpc['acceleration_max'])  # >= 0: braking passes through
    if self.bosch_a_long is not None and self.bosch_a_long.stock_feel and reset_state:
      # Engage init (Stock Brake Feel only): while long is off, a_cruise starts the first engaged frame at
      # min(aEgo, cruise target) instead of aEgo (jerk-limited around aEgo), so it does not ramp down from a positive
      # aEgo at j_cruise while already at/above the set speed. When target >= aEgo this is the stock value. Bounded:
      # lowers only, never below the cruise floor (a_cruise_min:
      # A_CRUISE_MIN, or A_FORCE_DECEL_MIN on forceDecel); output_a_target and the MPC state are unchanged;
      # after engage get_cruise_accel jerk-limits from here and step() still limits brake onset.
      self.a_cruise = min(self.a_cruise, get_cruise_accel(v_cruise, self.v_desired_filter.x, self.a_cruise,
                                                          self.output_a_target, self.dt, a_cruise_min, jerk_limit=False,
                                                          takeoff=takeoff))
    if self.bosch_a_long is not None:
      output_a_target = self.bosch_a_long.step(
        lead_one=sm['radarState'].leadOne, lead_two=sm['radarState'].leadTwo, prev=float(a_prev),
        target=float(output_a_target), v_ego=v_ego, stopping=bool(self.output_should_stop or stop_forcing),  # FORCE STOP PORT 4/4
        standstill=bool(sm['carState'].standstill), reset_state=bool(reset_state), fcw=bool(self.fcw))
    output_a_target = self.bosch_a_release.smooth(float(a_prev), float(output_a_target),
                                                 reset=bool(reset_state or sm['carState'].standstill))
    output_a_target, self.output_should_stop = self.bosch_a_stop_gap.step(
      lead_one=sm['radarState'].leadOne, lead_two=sm['radarState'].leadTwo, target=float(output_a_target),
      should_stop=bool(self.output_should_stop), v_ego=v_ego, standstill=bool(sm['carState'].standstill),
      reset_state=bool(reset_state))
    # ---- end BOSCH-A HOOK ----
    clip_ceiling = self.accel_ceiling
    if faster_takeoffs:  # the StarPilot planner's raised clip ceiling (longitudinal_planner.py:253-255)
      clip_ceiling = TAKEOFF_ACCEL_MAX
      if self.tuning_accel_ceiling is not None:
        clip_ceiling = min(clip_ceiling, self.tuning_accel_ceiling)
    self.output_a_target = np.clip(output_a_target, ACCEL_MIN, 0. if downhill_error is not None else clip_ceiling)
    self.extra_boost_mps2 = extra_boost_port.badge(
      active=extra_active, is_blocked=extra_blocked, should_stop=bool(self.output_should_stop), output=float(self.output_a_target),
      ceiling=float(extra_boost_ceiling), floor=float(without_extra_boost))

    self.v_desired_filter.x = self.v_desired_filter.x + self.dt * (self.output_a_target + a_prev) / 2.0

  def publish(self, sm, pm, *, starpilot_plan=None):
    plan_send = messaging.new_message('longitudinalPlan')

    plan_send.valid = sm.all_checks()

    longitudinalPlan = plan_send.longitudinalPlan
    longitudinalPlan.modelMonoTime = sm.logMonoTime['modelV2']
    longitudinalPlan.processingDelay = (plan_send.logMonoTime - sm.logMonoTime['modelV2']) / 1e9
    longitudinalPlan.solverExecutionTime = self.mpc.solve_time

    longitudinalPlan.speeds = self.v_desired_trajectory.tolist()
    longitudinalPlan.accels = self.a_desired_trajectory.tolist()
    longitudinalPlan.jerks = self.j_desired_trajectory.tolist()

    longitudinalPlan.hasLead = sm['radarState'].leadOne.present or sm['radarState'].leadTwo.present
    longitudinalPlan.longitudinalPlanSource = self.mpc.source
    longitudinalPlan.fcw = self.fcw

    longitudinalPlan.aTarget = float(self.output_a_target)
    longitudinalPlan.shouldStop = bool(self.output_should_stop)
    longitudinalPlan.allowBrake = True
    longitudinalPlan.allowThrottle = bool(self.allow_throttle)  # compat, constant True (see __init__)
    longitudinalPlan.accelBoost = 0.0 if self.set_speed_assist_active else float(self.accel_boost_added)

    pm.send('longitudinalPlan', plan_send)
    if starpilot_plan is not None:  # FORCE STOP PORT: the minimal companion, only while the port is active
      drive_id, distance_braking = starpilot_plan
      pm.send('starpilotLongitudinalPlan',
              force_stop_port.companion(plan_send, self.force_stop_plan, drive_id=drive_id, distance_braking=distance_braking,
                                        planner_cruise_speed=self.planner_cruise_speed,
                                        extra_boost_mps2=self.extra_boost_mps2))
