#!/usr/bin/env python3
import os
import time
from collections import deque

from opendbc.car.structs import car
from openpilot.common.params import Params
from openpilot.common.realtime import Priority, config_realtime_process
from openpilot.common.swaglog import cloudlog
from openpilot.selfdrive.controls.lib.ldw import LaneDepartureWarning
from openpilot.starpilot.conditional_mode.planner_host import ConditionalPlannerHost
from openpilot.starpilot.conditional_mode.projection import paired_clocks_ns
from openpilot.starpilot.feature_runtime import enabled as feature_enabled
from openpilot.starpilot.longitudinal.lead_takeoff_op import OpLeadTakeoff
from openpilot.starpilot.longitudinal.lead_takeoff_preferences import TakeoffPreferences
from openpilot.starpilot.longitudinal.upstream import extra_boost_port, force_stop_port, lane_change_gap_port, lead_approach_port, slc_port, wheel_coast_port
from openpilot.starpilot.longitudinal.upstream.mpc import get_T_FOLLOW
from openpilot.starpilot.longitudinal.upstream.planner import LongitudinalPlanner
from openpilot.starpilot.speed_limits.event_queue import current_manual_event, current_ui_manual_event
import openpilot.cereal.messaging as messaging


def main():
  config_realtime_process(6, Priority.CTRL_LOW)

  cloudlog.info("plannerd is waiting for CarParams")
  params = Params()
  CP = messaging.log_from_bytes(params.get("CarParams", block=True), car.CarParams)
  cloudlog.info("plannerd got CarParams: %s", CP.brand)
  from openpilot.starpilot.car.honda.icbm_planner import IcbmSubMaster, icbm_planner_active, planner_cp
  # shortcut: card and plannerd each read ICBM once at start, a moment apart; a flip inside that window at ignition can leave them
  # disagreeing until the next start. Upgrade if it is ever seen.
  icbm_planner = icbm_planner_active(CP, params)  # stock-ACC Honda: plan as if op-long, ICBM walks the set speed
  if icbm_planner:
    CP = planner_cp(CP)

  ldw = LaneDepartureWarning()
  from openpilot.starpilot.longitudinal.developer_tuning import read_tuning
  # Faster Lead Takeoff for the upstream planner (FasterLeadTakeoff, default off): the planner stays stock while the saved toggle is off.
  takeoff_preferences = TakeoffPreferences(params) if CP.openpilotLongitudinalControl else None
  longitudinal_planner = LongitudinalPlanner(CP, developer_tuning=read_tuning(params, CP),
                                             lead_takeoff=OpLeadTakeoff(takeoff_preferences) if takeoff_preferences is not None else None)
  # Coast Downhills: the saved toggle and allowance are re-read about once a second (a change applies while driving).
  from openpilot.starpilot.longitudinal.downhill_coast import read_surplus
  downhill_available = bool(CP.openpilotLongitudinalControl and not (getattr(CP, 'passive', False) or getattr(CP, 'dashcamOnly', False) or
                                                                    getattr(CP, 'notCar', False)))
  downhill_next_ns = 0
  conditional = ConditionalPlannerHost(params) if feature_enabled(params, CP, 'conditional', os.environ) else None
  native_inputs = ['carControl', 'carState', 'controlsState', 'vehicleParameters', 'radarState', 'modelV2', 'selfdriveState']
  optional = ['deviceState', 'longitudinalPlan', 'starpilotRadarState', 'starpilotNavigation'] if conditional is not None else []
  # Set Speed Assist lead launch (zoompilot port) reads the XCP pairing from starpilotRadarState; unchecked, like Conditional's.
  from openpilot.starpilot.longitudinal.set_speed_assist.controller import saved_on as set_speed_assist_saved_on
  from openpilot.starpilot.longitudinal.follow_gate import saved_on as follow_gate_saved_on  # Follow Distance From Planner: same XCP pairing
  if 'starpilotRadarState' not in optional and (set_speed_assist_saved_on(params) or follow_gate_saved_on(params)):
    optional = optional + ['starpilotRadarState']
  # FORCE STOP PORT (alpha): None, and the planner stock, unless the Force Stop setting is on at start.
  force_stop = force_stop_port.create(params, CP, icbm_planner=icbm_planner)
  cloudlog.info("plannerd force stop port: %s", "on" if force_stop is not None else "off")
  # The companion's braking bit carries the same car gate as the StarPilot planner's forceStopBraking.
  force_stop_distance_braking = False
  if force_stop is not None:
    from openpilot.starpilot.longitudinal.enhanced_stop_braking import eligible as distance_braking_eligible
    force_stop_distance_braking = distance_braking_eligible(CP)
  # SLC PORT: None, and the planner stock, unless the car carries SLC transport (the saved SLC settings then decide, live).
  slc = slc_port.create(params, CP, os.environ, icbm=icbm_planner)
  cloudlog.info("plannerd slc port: %s", "on" if slc is not None else "off")
  # WHEEL COAST PORT: None, and the planner stock, unless the car has openpilot long and wheel-button support (never on the ICBM planner).
  wheel = wheel_coast_port.create(params, CP, icbm=icbm_planner)
  cloudlog.info("plannerd wheel coast port: %s", "on" if wheel is not None else "off")
  # LANE-CHANGE GAP PORT: None, and the planner stock, unless openpilot long is on and the planner is not the ICBM one; the saved setting decides, live.
  lane_gap = lane_change_gap_port.create(params, CP, icbm=icbm_planner)
  cloudlog.info("plannerd lane change gap port: %s", "on" if lane_gap is not None else "off")
  # LEAD-APPROACH PORT: None, and the planner stock, unless openpilot long is on and the planner is not the ICBM one; the saved setting decides, live.
  lead_approach = lead_approach_port.create(params, CP, icbm=icbm_planner)
  cloudlog.info("plannerd lead approach port: %s", "on" if lead_approach is not None else "off")
  # EXTRA BOOST PORT: None, and the planner stock, unless openpilot long is on and the planner is not the ICBM one; the saved setting decides, live.
  extra_boost = extra_boost_port.create(params, CP, icbm=icbm_planner)
  cloudlog.info("plannerd extra boost port: %s", "on" if extra_boost is not None else "off")
  pm = messaging.PubMaster(['longitudinalPlan', 'driverAssistance'] + (['slcState'] if conditional is not None or slc is not None else [])
                           + (['starpilotLongitudinalPlan'] if force_stop is not None or icbm_planner or extra_boost is not None else []))  # ICBM reads plannerCruiseSpeed from it; the badge reads extraBoostMps2
  stop_inputs = [name for name in force_stop_port.SERVICES if name not in optional] if force_stop is not None else []
  # the takeoff port keys its state on the drive id, so it needs deviceState even with Conditional mode and Force Stop off; so does the
  # lead-approach port (its key is scoped to the started drive). Every lead_approach.SOURCES message is already in native_inputs.
  device_only = (['deviceState'] if (takeoff_preferences is not None or icbm_planner or slc is not None or wheel is not None or
                                     lead_approach is not None or extra_boost is not None) and
                 'deviceState' not in optional + stop_inputs else [])  # icbm_planner: the companion's validity needs the drive id
  slc_inputs = [name for name in slc.services() if name not in optional + stop_inputs + device_only] if slc is not None else []
  unchecked = optional + stop_inputs + device_only + slc_inputs
  sm = messaging.SubMaster(native_inputs + unchecked, poll='modelV2',
                           ignore_alive=unchecked, ignore_valid=unchecked, ignore_avg_freq=unchecked)
  if icbm_planner:
    sm = IcbmSubMaster(sm)
  cruise_sock = messaging.sub_sock('slcCruiseEvent', conflate=False) if conditional is not None else None
  action_sock = messaging.sub_sock('slcAction', conflate=False) if conditional is not None else None
  pending_manual, pending_ui = deque(maxlen=64), deque(maxlen=64)
  drive_start_ns = 0

  try:
    while True:
      if slc is not None and 'REPLAY' not in os.environ:
        slc.refresh(time.monotonic_ns())  # due saved-setting reads happen before the model frame, as in the StarPilot plannerd
      sm.update()
      if sm.updated['modelV2']:
        if downhill_available and time.monotonic_ns() >= downhill_next_ns:
          downhill_next_ns = time.monotonic_ns() + 1_000_000_000
          longitudinal_planner.downhill_surplus_mps = read_surplus(params)
        replay = 'REPLAY' in os.environ
        clocks = None if replay else paired_clocks_ns() if (conditional is not None or force_stop is not None) else None
        now_ns = int(sm.logMonoTime['modelV2']) if replay else clocks[0] if clocks is not None else time.monotonic_ns()
        port_drive_id = (int(sm['deviceState'].startedMonoTime) if unchecked and sm.valid['deviceState'] and sm.alive['deviceState'] and
                         0 < sm.logMonoTime['deviceState'] <= now_ns else 0)
        stop_plan = stop_room = None
        if force_stop is not None:
          stop_plan, stop_room = force_stop.sample(sm, clocks, port_drive_id, get_T_FOLLOW(sm['selfdriveState'].personality),
                                                   receive_clock=time.monotonic_ns, log=cloudlog.event)
        # ---- SLC PORT: the cruise ceiling (limit + offset) the StarPilot plannerd hands its planner; slc_status goes out as slcState ----
        cruise_ceiling = slc_status = None
        if slc is not None:
          if replay:
            slc.refresh(now_ns)
          cruise_ceiling, slc_status = slc.sample(sm, now_ns, port_drive_id)
        wheel_coast = wheel.sample(sm, now_ns, port_drive_id) if wheel is not None else None
        lane_change_policy = lane_gap.sample(now_ns) if lane_gap is not None else None
        lead_approach_key = lead_approach.sample(sm, now_ns) if lead_approach is not None else None
        extra_boost_on = extra_boost.sample(now_ns) if extra_boost is not None else False
        longitudinal_planner.update(sm, cruise_ceiling=cruise_ceiling, stop_plan=stop_plan, stop_room=stop_room, now_ns=now_ns,
                                    drive_id=port_drive_id, wheel_coast=wheel_coast, lane_change_policy=lane_change_policy,
                                    lead_approach_key=lead_approach_key, extra_boost=extra_boost_on)
        if conditional is not None and 'REPLAY' not in os.environ:
          clocks = paired_clocks_ns()
          if clocks is not None:
            now_ns, boot_ns, skew_ns = clocks
            drive_id = (int(sm['deviceState'].startedMonoTime) if sm.valid['deviceState'] and sm.alive['deviceState'] and
                        0 < sm.logMonoTime['deviceState'] <= now_ns else 0)
            if drive_id > 0 and drive_start_ns > 0 and drive_id != drive_start_ns:
              conditional.reset()
              pending_manual.clear()
              pending_ui.clear()
            for sock, service, kind, pending in ((cruise_sock, 'slcCruiseEvent', 'conditionalMode', pending_manual),
                                                  (action_sock, 'slcAction', 'conditionalModeCycle', pending_ui)):
              for _ in range(8):
                event = messaging.recv_one_or_none(sock)
                if event is None:
                  break
                if event.valid and str(getattr(event, service).kind) == kind:
                  pending.append(event)
            proposal, snapshot = conditional.sample(
              sm, CP, longitudinal_planner, now_mono_ns=now_ns, now_boot_ns=boot_ns, sample_skew_ns=skew_ns,
              drive_id=drive_id, native_plan_valid=bool(sm.all_checks(native_inputs)),
              manual_event=current_manual_event(pending_manual, now_ns, int(sm.logMonoTime['carState'])),
              ui_event=current_ui_manual_event(pending_ui, now_ns))
            slc_status = conditional.status.attach(slc_status, proposal, snapshot, now_ns=now_ns, drive_id=drive_id,
                                                   model_ns=int(sm.logMonoTime['modelV2']), car_state_ns=int(sm.logMonoTime['carState']))
            if drive_id > 0:
              drive_start_ns = drive_id
        if slc_status is not None:
          pm.send('slcState', slc_status)
        longitudinal_planner.publish(sm, pm, starpilot_plan=(port_drive_id, force_stop_distance_braking)
                                     if force_stop is not None or icbm_planner or extra_boost_on else None)

        ldw.update(sm.frame, sm['modelV2'], sm['carState'], sm['carControl'])
        msg = messaging.new_message('driverAssistance')
        msg.valid = sm.all_checks(native_inputs)
        msg.driverAssistance.leftLaneDeparture = ldw.left
        msg.driverAssistance.rightLaneDeparture = ldw.right
        pm.send('driverAssistance', msg)
  finally:
    if conditional is not None:
      conditional.close()


if __name__ == "__main__":
  main()
