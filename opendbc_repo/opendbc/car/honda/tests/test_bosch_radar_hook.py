from opendbc.can import CANPacker, CANParser
from opendbc.car import Bus, DT_CTRL, gen_empty_fingerprint, structs
from opendbc.car.honda import bosch_longitudinal, bosch_radar_hook, hondacan, stock_aol
from opendbc.car.honda.angle_profiles import ANGLE_PROFILES, safety_param_bits
from opendbc.car.honda.hondacan import CanBus
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR, DBC, HondaFlags, HondaSafetyFlags
from openpilot.starpilot.car.honda.aol import native_profile_supported, policy_for
from openpilot.starpilot.longitudinal import bosch_a_toggles

Ecu = structs.CarParams.Ecu


def _fw(version=b'36802-TBA-A160\x00\x00', *, ecu=Ecu.fwdRadar, address=0x18DAB0F1, sub_address=0, logging=False):
  return structs.CarParams.CarFw(
    ecu=ecu,
    fwVersion=version,
    address=address,
    subAddress=sub_address,
    logging=logging,
  )


def _civic_params(*, car_fw=(), alpha_long=False):
  fp = gen_empty_fingerprint()
  fp[1][0x1A3] = 8
  return CarInterface.get_params(CAR.HONDA_CIVIC_BOSCH, fp, list(car_fw), alpha_long, False, False)


def _pack_cs_parsers(cp, *, cruise_speed=252.0, aeb_status=0, accel_cmd=0.0, standstill=0, hud_lead=1, op_hook_alive=1):
  dbc_name = DBC[cp.carFingerprint][Bus.pt]
  packer = CANPacker(dbc_name)
  sig_names = [
    ("SCM_BUTTONS", 25, {}),
    ("CAR_SPEED", 20, {"IMPERIAL_UNIT": 1}),
    ("WHEEL_SPEEDS", 50, {}),
    ("ENGINE_DATA", 100, {"XMISSION_SPEED": 0.0}),
    ("GEARBOX_AUTO", 25, {"GEAR_SHIFTER": 4}),
    ("DOORS_STATUS", 5, {}),
    ("SEATBELT_STATUS", 10, {"SEATBELT_DRIVER_LATCHED": 1}),
    ("STEER_STATUS", 100, {"STEER_STATUS": 0}),
    ("STANDSTILL", 50, {}),
    ("VSA_STATUS", 50, {}),
    ("STEERING_SENSORS", 100, {}),
    ("POWERTRAIN_DATA", 100, {"ACC_STATUS": 1}),
    ("SCM_FEEDBACK", 10, {"MAIN_ON": 1}),
    ("ACC_HUD", 10, {"CRUISE_SPEED": cruise_speed, "CRUISE_CONTROL_LABEL": 0, "HUD_LEAD": hud_lead, "OP_HOOK_ALIVE": op_hook_alive}),
    ("ACC_CONTROL", 50, {"AEB_STATUS": aeb_status, "ACCEL_COMMAND": accel_cmd, "STANDSTILL": standstill}),
  ]
  parser = CANParser(dbc_name, [(name, freq) for name, freq, _ in sig_names], CanBus(cp).pt)
  cam_parser = CANParser(dbc_name, [], CanBus(cp).camera)
  for tick in range(3):
    msgs = [packer.make_can_msg(name, 1, {**vals, "COUNTER": tick}) for name, _, vals in sig_names]
    ts = (tick + 1) * 20_000_000
    parser.update([(ts, msgs)])
    cam_parser.update([(ts, [])])
  return {Bus.pt: parser, Bus.cam: cam_parser}


def test_fw_detection_and_default_off():
  # Unmarked 36802-TBA-A160 and legacy ,A160 set HondaFlags.BOSCH_RADAR_HOOK while keeping long OFF by default
  for ver in (b'36802-TBA-A160\x00\x00', b'36802-TBA,A160\x00\x00'):
    cp = _civic_params(car_fw=[_fw(ver)])
    assert cp.flags & HondaFlags.BOSCH_RADAR_HOOK
    assert not cp.openpilotLongitudinalControl
    assert cp.pcmCruise
    assert cp.safetyConfigs[0].safetyParam == 0
    assert bosch_radar_hook.eligible(cp)
    assert not bosch_radar_hook.active(cp)

  # Logging-only radar queries are ignored alongside valid FW, and rejected on their own
  cp_logged = _civic_params(car_fw=[_fw(), _fw(b'SERIAL123', logging=True)])
  assert cp_logged.flags & HondaFlags.BOSCH_RADAR_HOOK
  cp_only_logged = _civic_params(car_fw=[_fw(logging=True)])
  assert not (cp_only_logged.flags & HondaFlags.BOSCH_RADAR_HOOK)

  # A150 stock FW, wrong ECU, wrong address, or wrong candidate never qualify
  assert not (_civic_params(car_fw=[_fw(b'36802-TBA-A150\x00\x00')]).flags & HondaFlags.BOSCH_RADAR_HOOK)
  assert not (_civic_params(car_fw=[_fw(ecu=Ecu.fwdCamera)]).flags & HondaFlags.BOSCH_RADAR_HOOK)
  assert not (_civic_params(car_fw=[_fw(address=0x18DA30F1)]).flags & HondaFlags.BOSCH_RADAR_HOOK)

  accord_fp = gen_empty_fingerprint()
  accord_fp[1][0x1A3] = 8
  accord_cp = CarInterface.get_params(CAR.HONDA_ACCORD, accord_fp, [_fw()], False, False, False)
  assert not (accord_cp.flags & HondaFlags.BOSCH_RADAR_HOOK)


def test_prepare_gating_init_canbus_stock_aol_and_angle_coexistence():
  cp_a150 = _civic_params(car_fw=[_fw(b'36802-TBA-A150\x00\x00')])
  bosch_radar_hook.prepare(cp_a150, True)
  assert not cp_a150.openpilotLongitudinalControl
  assert cp_a150.safetyConfigs[0].safetyParam == 0

  # Alpha long stays unaffected even if modified radar FW is present
  cp_alpha = _civic_params(car_fw=[_fw()], alpha_long=True)
  assert cp_alpha.openpilotLongitudinalControl and not cp_alpha.pcmCruise
  assert not bosch_radar_hook.eligible(cp_alpha)
  assert bosch_a_toggles.vehicle_supported(cp_alpha)
  assert bosch_a_toggles.long_tuning_active(cp_alpha)
  bosch_radar_hook.prepare(cp_alpha, True)
  assert not bosch_radar_hook.active(cp_alpha)

  # Prepare On -> Off round-trip on A160 radar
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, True)
  assert bosch_radar_hook.active(cp)
  assert bosch_radar_hook.eligible(cp)
  assert not bosch_a_toggles.vehicle_supported(cp)
  assert not bosch_a_toggles.long_tuning_active(cp)
  assert cp.openpilotLongitudinalControl
  assert cp.pcmCruise
  assert cp.safetyConfigs[0].safetyParam == int(HondaSafetyFlags.BOSCH_RADAR_HOOK)
  assert CanBus(cp).lkas == 0  # Stays on radar bus (bus 0)
  assert not bosch_longitudinal.qualified(cp)

  # Init must NOT send UDS disable_ecu frames
  sent = []
  CarInterface.init(cp, lambda *a, **k: [], lambda frames: sent.extend(frames))
  assert sent == []

  # Stock AOL admits BOSCH_RADAR_HOOK without adding BOSCH_LONG/CLASSIC_LONG_AOL bits
  assert stock_aol.qualified(cp)
  policy = policy_for(cp)
  assert policy.intent_supported and policy.settings_supported and policy.runtime_supported
  assert policy.alternative_experience_addition == 32
  assert policy.safety_param_addition == 0
  cp.safetyConfigs[0].safetyParam |= policy.safety_param_addition
  cp.alternativeExperience |= policy.alternative_experience_addition
  assert stock_aol.qualified(cp, marked_only=True)
  assert native_profile_supported(int(cp.safetyConfigs[0].safetyModel.raw), int(cp.safetyConfigs[0].safetyParam))

  # Angle-mode coexistence: MEPS_ANGLE | profile bits preserved cleanly across prepare and stock_aol
  angle_bits = int(HondaSafetyFlags.MEPS_ANGLE) | safety_param_bits(ANGLE_PROFILES[CAR.HONDA_CIVIC_BOSCH])
  cp_angle = _civic_params(car_fw=[_fw()])
  cp_angle.flags |= int(HondaFlags.MEPS_ANGLE_MODE)
  cp_angle.safetyConfigs[0].safetyParam = angle_bits
  assert bosch_radar_hook.eligible(cp_angle)
  bosch_radar_hook.prepare(cp_angle, True)
  assert bosch_radar_hook.active(cp_angle)
  assert cp_angle.safetyConfigs[0].safetyParam == (angle_bits | int(HondaSafetyFlags.BOSCH_RADAR_HOOK))
  assert stock_aol.qualified(cp_angle)
  assert native_profile_supported(int(cp_angle.safetyConfigs[0].safetyModel.raw), int(cp_angle.safetyConfigs[0].safetyParam))

  # Packing v3 angle frame (0x4C) with radar hook sideband preserves bits 7:6,3:0 and sets 5:4 & B3
  packer = CANPacker(DBC[CAR.HONDA_CIVIC_BOSCH][Bus.pt])
  _, data_drive, _ = hondacan.create_steering_control(
    packer, CanBus(cp_angle), 42, True, False, v3_byte2=0x4C,
    bosch_radar_hook=True, op_long_active=True, op_long_resume_ok=False, op_long_accel=-1.5,
  )
  assert data_drive[2] == 0x6C and data_drive[3] == ((-48) & 0xFF)
  _, data_res, _ = hondacan.create_steering_control(
    packer, CanBus(cp_angle), 42, True, False, v3_byte2=0x4C,
    bosch_radar_hook=True, op_long_active=True, op_long_resume_ok=True, op_long_accel=0.0,
  )
  assert data_res[2] == 0x7C and data_res[3] == 0

  bosch_radar_hook.prepare(cp_angle, False)
  assert not bosch_radar_hook.active(cp_angle)
  assert cp_angle.safetyConfigs[0].safetyParam == angle_bits


def test_carcontroller_sideband_shaping_and_carstate():
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, True)
  ci = CarInterface(cp)
  ci.update([])
  parser = CANParser(DBC[CAR.HONDA_CIVIC_BOSCH][Bus.pt], [("STEERING_CONTROL", 100)], 0)

  def step(accel, *, long_active=True, enabled=True, brake=False, gas=False, aeb=False, hook_alive=True):
    state = structs.CarState(vEgo=15.0, brakePressed=brake, gasPressed=gas, stockAeb=aeb)
    state.cruiseState.available = True
    state.cruiseState.enabled = enabled
    ci.CS.out = state
    ci.CS.radar_hook_alive = hook_alive
    cc = structs.CarControl(enabled=enabled, longActive=long_active, latActive=True)
    cc.actuators.accel = accel
    actuators, frames = ci.apply(cc.as_reader(), ci.CC.frame * int(DT_CTRL * 1e9))
    addrs = {(addr, bus) for addr, _, bus in frames}
    assert (0xE4, 0) in addrs
    if (ci.CC.frame - 1) % 2 == 0:
      assert (0xE5, 0) in addrs
    for forbidden in (0x18DAB0F1, 0x1DF, 0x1EF, 0x30C, 0x39F):
      assert all(addr != forbidden for addr, _, _ in frames)
    parser.update([(ci.CC.frame * 10_000_000, [(a, d, b) for a, d, b in frames])])
    return actuators, dict(parser.vl["STEERING_CONTROL"])

  # Decel command ramps at -2.5 m/s^3 * DT_CTRL and clamps at -3.5 m/s^2
  act1, sc1 = step(-2.0)
  assert sc1["OP_LONG_ACTIVE"] == 1
  assert sc1["OP_LONG_RESUME_OK"] == 0
  assert -0.04 <= sc1["OP_LONG_ACCEL"] <= -0.02

  for _ in range(160):
    act_deep, sc_deep = step(-4.0)
  assert sc_deep["OP_LONG_ACTIVE"] == 1
  assert sc_deep["OP_LONG_RESUME_OK"] == 0
  assert abs(sc_deep["OP_LONG_ACCEL"] - (-3.5)) < 0.032
  assert act_deep.accel == bosch_radar_hook.ACCEL_MIN

  # Positive accel ramps smoothly back to 0.0 and then releases OP_LONG_ACTIVE so stock ACC accelerates freely
  seen_ramping = False
  for _ in range(160):
    _, sc_up = step(1.2)
    if sc_up["OP_LONG_ACTIVE"] == 1:
      seen_ramping = True
      assert -3.5 <= sc_up["OP_LONG_ACCEL"] <= 0.0
      assert sc_up["OP_LONG_RESUME_OK"] == 0
  assert seen_ramping
  assert sc_up["OP_LONG_ACTIVE"] == 0
  assert sc_up["OP_LONG_RESUME_OK"] == 0
  assert sc_up["OP_LONG_ACCEL"] == 0.0

  # Pedal override, disengage, and stockAeb immediately drop OP_LONG_ACTIVE to 0
  step(-1.0)
  _, sc_gas = step(-1.0, gas=True)
  assert sc_gas["OP_LONG_ACTIVE"] == 0 and sc_gas["OP_LONG_ACCEL"] == 0.0
  step(-1.0)
  _, sc_aeb = step(-1.0, aeb=True)
  assert sc_aeb["OP_LONG_ACTIVE"] == 0 and sc_aeb["OP_LONG_ACCEL"] == 0.0
  step(-1.0)
  _, sc_off = step(-1.0, long_active=False)
  assert sc_off["OP_LONG_ACTIVE"] == 0 and sc_off["OP_LONG_ACCEL"] == 0.0

  # CarState continues reading stock ACC_HUD (including HUD_LEAD == 2, OP_HOOK_ALIVE == 1), radar STANDSTILL, and stockAeb
  cs_parsers_s12 = _pack_cs_parsers(cp, cruise_speed=50.0, aeb_status=0, accel_cmd=-0.5, standstill=1, hud_lead=1, op_hook_alive=1)
  cs_out_s12 = ci.CS.update(cs_parsers_s12)
  assert not cs_out_s12.cruiseState.standstill
  assert ci.CS.radar_standstill
  assert not ci.CS.radar_hud_lead
  assert ci.CS.radar_hook_alive
  assert not cs_out_s12.accFaulted
  assert not cs_out_s12.radarHookMissing

  cs_parsers = _pack_cs_parsers(cp, cruise_speed=252.0, aeb_status=1, accel_cmd=-1.5, standstill=1, hud_lead=2, op_hook_alive=1)
  cs_out = ci.CS.update(cs_parsers)
  assert cs_out.cruiseState.standstill
  assert ci.CS.radar_standstill
  assert ci.CS.radar_hud_lead
  assert cs_out.stockAeb
  assert ci.CS.radar_hook_alive

  # Missing Hook 4 OP_HOOK_ALIVE handshake (stock A160 or mid-drive loss) sets radarHookMissing (never accFaulted) and zeroes 0x0E4 sideband
  cs_dead = ci.CS.update(_pack_cs_parsers(cp, op_hook_alive=0))
  assert not ci.CS.radar_hook_alive
  assert cs_dead.radarHookMissing
  assert not cs_dead.accFaulted
  assert not cs_dead.carFaultedNonCritical
  _, sc_dead = step(-2.0, hook_alive=False)
  assert sc_dead["OP_LONG_ACTIVE"] == 0 and sc_dead["OP_LONG_RESUME_OK"] == 0 and sc_dead["OP_LONG_ACCEL"] == 0.0


def test_standstill_hold_and_resume_ok_lead_gating():
  LongCtrlState = structs.CarControl.Actuators.LongControlState
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, True)
  ci = CarInterface(cp)
  ci.update([])
  parser = CANParser(DBC[CAR.HONDA_CIVIC_BOSCH][Bus.pt], [("STEERING_CONTROL", 100)], 0)

  def step(*, accel=0.0, v_ego=0.0, standstill=True, cruise_standstill=False, radar_standstill=False,
           radar_hud_lead=False, lead_visible=False, long_ctrl_state=LongCtrlState.pid, resume=False, aeb=False):
    state = structs.CarState(vEgo=v_ego, standstill=standstill, stockAeb=aeb)
    state.cruiseState.available = True
    state.cruiseState.enabled = True
    state.cruiseState.standstill = cruise_standstill
    ci.CS.out = state
    ci.CS.radar_standstill = radar_standstill
    ci.CS.radar_hud_lead = radar_hud_lead
    ci.CS.radar_hook_alive = True
    cc = structs.CarControl(enabled=True, longActive=True, latActive=True)
    cc.actuators.accel = accel
    cc.actuators.longControlState = long_ctrl_state
    cc.cruiseControl.resume = resume
    cc.hudControl.leadVisible = lead_visible
    _, frames = ci.apply(cc.as_reader(), ci.CC.frame * int(DT_CTRL * 1e9))
    parser.update([(ci.CC.frame * 10_000_000, [(a, d, b) for a, d, b in frames])])
    addrs = {(addr, bus) for addr, _, bus in frames}
    return dict(parser.vl["STEERING_CONTROL"]), addrs

  # 1. Decel -> stopping -> State 12/13 holds OP_LONG_ACTIVE=1, OP_LONG_RESUME_OK=0
  step(accel=-1.5, v_ego=1.0, standstill=False, long_ctrl_state=LongCtrlState.pid)
  sc_s12, _ = step(accel=0.0, v_ego=0.0, standstill=True, cruise_standstill=False,
                   radar_standstill=True, long_ctrl_state=LongCtrlState.stopping)
  assert sc_s12["OP_LONG_ACTIVE"] == 1
  assert sc_s12["OP_LONG_RESUME_OK"] == 0
  assert sc_s12["OP_LONG_ACCEL"] <= 0.0

  # 2. Lead visible to OP while stock radar is blind -> OP_LONG_RESUME_OK stays 0 AND 0x296 RES_ACCEL is suppressed
  for _ in range(10):
    sc_lead, addrs_lead = step(accel=1.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                               radar_standstill=True, lead_visible=True, radar_hud_lead=False,
                               long_ctrl_state=LongCtrlState.pid, resume=True)
    assert sc_lead["OP_LONG_ACTIVE"] == 1
    assert sc_lead["OP_LONG_RESUME_OK"] == 0
    assert (0x296, 1) not in addrs_lead

  # 3. Stock radar sees lead too -> OP_LONG_RESUME_OK stays 0 (stock bit 9 stays enforced) while 0x296 lets stock lead-follow handle it
  sc_radar_lead, addrs_rl = step(accel=1.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                                 radar_standstill=True, lead_visible=True, radar_hud_lead=True,
                                 long_ctrl_state=LongCtrlState.pid, resume=True)
  assert sc_radar_lead["OP_LONG_ACTIVE"] == 1
  assert sc_radar_lead["OP_LONG_RESUME_OK"] == 0
  assert (0x296, 1) in addrs_rl

  # 4. Path genuinely clear (leadVisible=False, radar_hud_lead=False, stopping=False, accel >= 0):
  #    OP_LONG_RESUME_OK=1 & OP_LONG_ACCEL=0.0, and 0x296 RES_ACCEL is emitted
  sc_res, addrs_res = step(accel=1.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                           radar_standstill=True, lead_visible=False, radar_hud_lead=False,
                           long_ctrl_state=LongCtrlState.pid, resume=True)
  assert sc_res["OP_LONG_ACTIVE"] == 1
  assert sc_res["OP_LONG_RESUME_OK"] == 1
  assert abs(sc_res["OP_LONG_ACCEL"]) < 0.032
  assert (0x296, 1) in addrs_res

  # 5. Once radar exits standstill, OP_LONG_ACTIVE & OP_LONG_RESUME_OK release cleanly and 0x296 stops
  sc_go, addrs_go = step(accel=1.0, v_ego=0.5, standstill=False, cruise_standstill=False,
                         radar_standstill=False, long_ctrl_state=LongCtrlState.pid, resume=False)
  assert sc_go["OP_LONG_ACTIVE"] == 0
  assert sc_go["OP_LONG_RESUME_OK"] == 0
  assert sc_go["OP_LONG_ACCEL"] == 0.0
  assert (0x296, 1) not in addrs_go

  # 6. stockAeb drops OP_LONG_ACTIVE & OP_LONG_RESUME_OK and suppresses 0x296 resume pulses immediately
  sc_aeb, addrs_aeb = step(accel=1.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                           radar_standstill=True, lead_visible=False, radar_hud_lead=False,
                           long_ctrl_state=LongCtrlState.pid, resume=True, aeb=True)
  assert sc_aeb["OP_LONG_ACTIVE"] == 0
  assert sc_aeb["OP_LONG_RESUME_OK"] == 0
  assert sc_aeb["OP_LONG_ACCEL"] == 0.0
  assert (0x296, 1) not in addrs_aeb



_SIM_BASE = [
  ("SCM_BUTTONS", 25, {}), ("CAR_SPEED", 20, {"IMPERIAL_UNIT": 1}), ("WHEEL_SPEEDS", 50, {}),
  ("ENGINE_DATA", 100, {"XMISSION_SPEED": 10.0}), ("GEARBOX_AUTO", 25, {"GEAR_SHIFTER": 4}), ("DOORS_STATUS", 5, {}),
  ("SEATBELT_STATUS", 10, {"SEATBELT_DRIVER_LATCHED": 1}), ("STEER_STATUS", 100, {"STEER_STATUS": 0}),
  ("STANDSTILL", 50, {}), ("VSA_STATUS", 50, {}), ("STEERING_SENSORS", 100, {}), ("POWERTRAIN_DATA", 100, {"ACC_STATUS": 1}),
  ("SCM_FEEDBACK", 10, {"MAIN_ON": 1}), ("ACC_CONTROL", 50, {"AEB_STATUS": 0, "ACCEL_COMMAND": 0.0, "STANDSTILL": 0}),
]
_SIM_HUD = ("ACC_HUD", {"CRUISE_SPEED": 50.0, "CRUISE_CONTROL_LABEL": 0, "HUD_LEAD": 1})


def _sim(hook_enabled=True, *, ms=300, phase_ms=10, hud_drop=(), alive=1, hud=True):
  """Production-like 100 Hz CarState cycles: parsers come from get_can_parsers (ACC_HUD NOT preregistered), 0x30C at 10 Hz.
  Returns [(t_ms, accFaulted, radarHookMissing, radar_hook_alive)] per 10 ms cycle."""
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, hook_enabled)
  packer = CANPacker(DBC[cp.carFingerprint][Bus.pt])
  ci = CarInterface(cp)
  parsers = ci.CS.get_can_parsers(cp)
  assert 0x30C not in parsers[Bus.pt].message_states  # same as production: ACC_HUD is only registered on first access
  cnt, hud_n, out = {}, 0, []
  for k in range(ms // 10):
    t_ms = (k + 1) * 10
    frames = []
    for name, hz, vals in _SIM_BASE + ([(_SIM_HUD[0], 10, _SIM_HUD[1])] if hud else []):
      is_hud = name == "ACC_HUD"
      if t_ms < (phase_ms if is_hud else 0) or (t_ms - (phase_ms if is_hud else 0)) % (1000 // hz):
        continue
      if is_hud:
        hud_n += 1
        if hud_n in hud_drop:
          continue
        vals = {**vals, "OP_HOOK_ALIVE": alive}
      cnt[name] = cnt.get(name, -1) + 1
      frames.append(packer.make_can_msg(name, 1, {**vals, "COUNTER": cnt[name] % 4}))
    parsers[Bus.pt].update([(t_ms * 1_000_000, frames)])
    parsers[Bus.cam].update([(t_ms * 1_000_000, [])])
    cs = ci.CS.update(parsers)
    out.append((t_ms, bool(cs.accFaulted), bool(cs.radarHookMissing), bool(ci.CS.radar_hook_alive)))
  return out


def test_hook_missing_production_startup_no_flag_no_fault():
  for phase_ms in (10, 50, 90):
    out = _sim(ms=400, phase_ms=phase_ms)
    assert not any(f or m for _, f, m, _ in out), phase_ms
    assert out[-1][3]  # alive once frames flow


def test_hook_missing_stock_radar_flags_but_never_faults():
  out = _sim(ms=3000, alive=0)
  assert not any(f for _, f, _, _ in out)
  assert not any(a for _, _, _, a in out)
  assert out[-1][2] and all(m for t, _, m, _ in out if t >= 200)


def test_hook_missing_no_0x30c_waits_two_seconds_of_can_time():
  out = _sim(ms=2500, hud=False)
  assert not any(f for _, f, _, _ in out)
  assert not any(m for t, _, m, _ in out if t <= 2010)
  assert next(t for t, _, m, _ in out if m) == 2020  # first update at 10 ms + more than 2.0 s
  assert all(m for t, _, m, _ in out if t >= 2020)


def test_hook_missing_mid_drive_loss_and_recovery():
  # 0x30C at 10, 110, 210 ... ms; freshness window 350 ms
  for drop in ((3,), (3, 4)):  # 1 or 2 dropped frames: gap 200 / 300 ms, no flag
    out = _sim(ms=1000, hud_drop=drop)
    assert not any(f or m for _, f, m, _ in out), drop
  out = _sim(ms=1000, hud_drop=(3, 4, 5))  # 3 dropped frames: gap 400 ms -> flagged, then recovers when frames return
  assert not any(f for _, f, _, _ in out)
  flagged = [t for t, _, m, _ in out if m]
  assert flagged and flagged[0] > 450 and flagged[-1] < 550
  assert not any(m for t, _, m, _ in out if t >= 550) and out[-1][3]


def test_hook_missing_disabled_hook_never_flags():
  for kw in (dict(alive=0), dict(hud=False)):
    out = _sim(hook_enabled=False, ms=3000, **kw)
    assert not any(f or m for _, f, m, _ in out), kw
    assert not any(a for _, _, _, a in out)


def _stub_missing_native_modules():
  """events.py needs msgq/libparams_c (aarch64 builds). Stub only what fails to import here; patch.dict restores sys.modules afterwards."""
  import importlib
  import sys
  from unittest import mock
  stubs = {}
  for name in ("msgq", "openpilot.common.params", "openpilot.common.git", "openpilot.common.hardware",
               "openpilot.selfdrive.locationd.calibrationd"):
    try:
      importlib.import_module(name)
    except (ImportError, OSError):
      stubs[name] = mock.MagicMock()
  return mock.patch.dict(sys.modules, stubs)


def test_hook_missing_event_table_and_plumbing():
  from pathlib import Path
  with _stub_missing_native_modules():
    from openpilot.selfdrive.selfdrived.events import ET, EVENTS, EventName
    from openpilot.starpilot.nostalgia import LONGITUDINAL_ONLY_EVENTS, aol_no_entry
    _check_event_table(ET, EVENTS, EventName, LONGITUDINAL_ONLY_EVENTS, aol_no_entry)
  root = Path(__file__).resolve().parents[5]
  car_events_src = (root / "openpilot/selfdrive/car/car_events.py").read_text()
  assert "if CS.radarHookMissing:\n      events.add(EventName.radarHookUnavailable)" in car_events_src
  # lateral lag-continuation must not be defeated by the hook-missing NO_ENTRY (source text only, no selfdrived run)
  avail_src = (root / "openpilot/starpilot/aol/source_availability.py").read_text()
  assert "name not in (EventName.selfdrivedLagging, EventName.radarHookUnavailable)" in avail_src
  carstate_src = (root / "opendbc_repo/opendbc/car/honda/carstate.py").read_text()
  assert "ret.accFaulted = True" not in carstate_src.split("if self.bosch_radar_hook:", 1)[1].split("else:", 1)[0]


def _check_event_table(ET, EVENTS, EventName, LONGITUDINAL_ONLY_EVENTS, aol_no_entry):
  rules = EVENTS[EventName.radarHookUnavailable]
  assert {ET.WARNING, ET.NO_ENTRY, ET.PERMANENT} <= set(rules)
  assert not {ET.IMMEDIATE_DISABLE, ET.SOFT_DISABLE, ET.USER_DISABLE} & set(rules)
  assert set(rules) == {ET.WARNING, ET.NO_ENTRY, ET.PERMANENT}
  # blocks ordinary engagement (NO_ENTRY) but not AOL lateral entry; accFaulted still blocks AOL
  assert not aol_no_entry([EventName.radarHookUnavailable], None, paddle_only_cancel=False)
  assert aol_no_entry([EventName.accFaulted], None, paddle_only_cancel=False)
  # kept out of LONGITUDINAL_ONLY_EVENTS on purpose: selfdrived.py ~2401 would then force the ordinary state to disabled
  assert EventName.radarHookUnavailable not in LONGITUDINAL_ONLY_EVENTS


def test_hook_missing_zero_ts_before_can_frames():
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, True)
  packer = CANPacker(DBC[cp.carFingerprint][Bus.pt])
  ci = CarInterface(cp)
  parsers = ci.CS.get_can_parsers(cp)

  # Pre-CAN init update with _last_update_nanos == 0 must not latch radar_hook_t0_ns or flag missing
  cs0 = ci.CS.update(parsers)
  assert ci.CS.radar_hook_t0_ns is None
  assert not cs0.radarHookMissing and not cs0.accFaulted

  # First positive CAN timestamp latches t0 cleanly without triggering false grace expiration
  t0 = 1_700_000_000_000_000_000
  from opendbc.car.honda.carstate import HOOK_STARTUP_GRACE_NS
  def feed_no_hud(ts_ns, cnt):
    msgs = [packer.make_can_msg(n, 1, {**v, **({} if n == "WHEEL_SPEEDS" else {"COUNTER": cnt % 4})}) for n, _, v in _SIM_BASE]
    parsers[Bus.pt].update([(ts_ns, msgs)])
    parsers[Bus.cam].update([(ts_ns, [])])
    return ci.CS.update(parsers)

  cs1 = feed_no_hud(t0, 0)
  assert ci.CS.radar_hook_t0_ns == t0
  assert not cs1.radarHookMissing and not cs1.accFaulted

  cs2 = feed_no_hud(t0 + HOOK_STARTUP_GRACE_NS, 1)
  assert not cs2.radarHookMissing and not cs2.accFaulted

  cs3 = feed_no_hud(t0 + HOOK_STARTUP_GRACE_NS + 10_000_000, 2)
  assert cs3.radarHookMissing and not cs3.accFaulted


def test_dbc_set_me_x00_2_shares_bits_with_op_long_accel_without_conflict():
  cp = _civic_params(car_fw=[_fw()])
  dbc_name = DBC[cp.carFingerprint][Bus.pt]
  packer = CANPacker(dbc_name)
  parser = CANParser(dbc_name, [("STEERING_CONTROL", 100)], 0)

  _, stock_dat, _ = hondacan.create_steering_control(packer, CanBus(cp), 0, True, False)
  assert stock_dat[3] == 0x00 and (stock_dat[2] & 0x30) == 0

  _, hook_dat, _ = hondacan.create_steering_control(
    packer, CanBus(cp), 0, True, False,
    bosch_radar_hook=True, op_long_active=True, op_long_resume_ok=False, op_long_accel=-2.0,
  )
  assert hook_dat[2] & 0x20 and not (hook_dat[2] & 0x10)
  parser.update([(10_000_000, [(0xE4, hook_dat, 0)])])
  vl = parser.vl["STEERING_CONTROL"]
  assert vl["OP_LONG_ACTIVE"] == 1
  assert vl["OP_LONG_RESUME_OK"] == 0
  assert abs(vl["OP_LONG_ACCEL"] - (-2.0)) < 0.032
