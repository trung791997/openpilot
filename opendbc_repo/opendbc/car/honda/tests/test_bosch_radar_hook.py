from opendbc.can import CANPacker, CANParser
from opendbc.car import Bus, DT_CTRL, gen_empty_fingerprint, structs
from opendbc.car.honda import bosch_longitudinal, bosch_radar_hook, stock_aol
from opendbc.car.honda.hondacan import CanBus
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR, DBC, HondaFlags, HondaSafetyFlags
from openpilot.starpilot.car.honda.aol import policy_for
from openpilot.starpilot.longitudinal import bosch_a_toggles

Ecu = structs.CarParams.Ecu


def _fw(version=b'36802-TBA,A160\x00\x00', *, ecu=Ecu.fwdRadar, address=0x18DAB0F1, sub_address=0, logging=False):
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


def _pack_cs_parsers(cp, *, cruise_speed=252.0, aeb_status=0, accel_cmd=0.0, standstill=0):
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
    ("ACC_HUD", 10, {"CRUISE_SPEED": cruise_speed, "CRUISE_CONTROL_LABEL": 0}),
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
  # Exact modified radar FW sets HondaFlags.BOSCH_RADAR_HOOK while keeping long OFF by default
  cp = _civic_params(car_fw=[_fw()])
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

  # Stock FW, wrong ECU, wrong address, or wrong candidate never qualify
  assert not (_civic_params(car_fw=[_fw(b'36802-TBA-A160\x00\x00')]).flags & HondaFlags.BOSCH_RADAR_HOOK)
  assert not (_civic_params(car_fw=[_fw(ecu=Ecu.fwdCamera)]).flags & HondaFlags.BOSCH_RADAR_HOOK)
  assert not (_civic_params(car_fw=[_fw(address=0x18DA30F1)]).flags & HondaFlags.BOSCH_RADAR_HOOK)

  accord_fp = gen_empty_fingerprint()
  accord_fp[1][0x1A3] = 8
  accord_cp = CarInterface.get_params(CAR.HONDA_ACCORD, accord_fp, [_fw()], False, False, False)
  assert not (accord_cp.flags & HondaFlags.BOSCH_RADAR_HOOK)


def test_prepare_gating_init_canbus_and_stock_aol():
  cp_stock = _civic_params(car_fw=[_fw(b'36802-TBA-A160\x00\x00')])
  bosch_radar_hook.prepare(cp_stock, True)
  assert not cp_stock.openpilotLongitudinalControl
  assert cp_stock.safetyConfigs[0].safetyParam == 0

  # Alpha long stays unaffected even if modified radar FW is present
  cp_alpha = _civic_params(car_fw=[_fw()], alpha_long=True)
  assert cp_alpha.openpilotLongitudinalControl and not cp_alpha.pcmCruise
  assert not bosch_radar_hook.eligible(cp_alpha)
  assert bosch_a_toggles.vehicle_supported(cp_alpha)
  assert bosch_a_toggles.long_tuning_active(cp_alpha)
  bosch_radar_hook.prepare(cp_alpha, True)
  assert not bosch_radar_hook.active(cp_alpha)

  # Prepare On -> Off round-trip on modified radar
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

  bosch_radar_hook.prepare(cp, False)
  assert not bosch_radar_hook.active(cp)
  assert not cp.openpilotLongitudinalControl
  assert cp.pcmCruise
  assert cp.safetyConfigs[0].safetyParam == 0


def test_carcontroller_sideband_shaping_and_carstate():
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, True)
  ci = CarInterface(cp)
  ci.update([])
  parser = CANParser(DBC[CAR.HONDA_CIVIC_BOSCH][Bus.pt], [("STEERING_CONTROL", 100)], 0)

  def step(accel, *, long_active=True, enabled=True, brake=False, gas=False, aeb=False):
    state = structs.CarState(vEgo=15.0, brakePressed=brake, gasPressed=gas, stockAeb=aeb)
    state.cruiseState.available = True
    state.cruiseState.enabled = enabled
    ci.CS.out = state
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

  # Decel command ramps at -2.5 m/s^3 * DT_CTRL and clamps at -3.5 m/s^2 in Mode 0
  act1, sc1 = step(-2.0)
  assert sc1["OP_LONG_ACTIVE"] == 1
  assert sc1["OP_LONG_MODE"] == 0
  assert -0.04 <= sc1["OP_LONG_ACCEL"] <= -0.02

  for _ in range(160):
    act_deep, sc_deep = step(-4.0)
  assert sc_deep["OP_LONG_ACTIVE"] == 1
  assert sc_deep["OP_LONG_MODE"] == 0
  assert abs(sc_deep["OP_LONG_ACCEL"] - (-3.5)) < 0.032
  assert act_deep.accel == bosch_radar_hook.ACCEL_MIN

  # Positive accel ramps smoothly back to 0.0 and then releases OP_LONG_ACTIVE so stock ACC accelerates freely
  seen_ramping = False
  for _ in range(160):
    _, sc_up = step(1.2)
    if sc_up["OP_LONG_ACTIVE"] == 1:
      seen_ramping = True
      assert -3.5 <= sc_up["OP_LONG_ACCEL"] <= 0.0
  assert seen_ramping
  assert sc_up["OP_LONG_ACTIVE"] == 0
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

  # CarState continues reading stock ACC_HUD, radar STANDSTILL (State 12 vs 13), and stockAeb when BOSCH_RADAR_HOOK is active
  cs_parsers_s12 = _pack_cs_parsers(cp, cruise_speed=50.0, aeb_status=0, accel_cmd=-0.5, standstill=1)
  cs_out_s12 = ci.CS.update(cs_parsers_s12)
  assert not cs_out_s12.cruiseState.standstill
  assert ci.CS.radar_standstill

  cs_parsers = _pack_cs_parsers(cp, cruise_speed=252.0, aeb_status=1, accel_cmd=-1.5, standstill=1)
  cs_out = ci.CS.update(cs_parsers)
  assert cs_out.cruiseState.standstill
  assert ci.CS.radar_standstill
  assert cs_out.stockAeb


def test_standstill_hold_and_resume_lifecycle():
  LongCtrlState = structs.CarControl.Actuators.LongControlState
  cp = _civic_params(car_fw=[_fw()])
  bosch_radar_hook.prepare(cp, True)
  ci = CarInterface(cp)
  ci.update([])
  parser = CANParser(DBC[CAR.HONDA_CIVIC_BOSCH][Bus.pt], [("STEERING_CONTROL", 100)], 0)

  def step(*, accel=0.0, v_ego=0.0, standstill=True, cruise_standstill=False, radar_standstill=False,
           long_ctrl_state=LongCtrlState.pid, resume=False, aeb=False):
    state = structs.CarState(vEgo=v_ego, standstill=standstill, stockAeb=aeb)
    state.cruiseState.available = True
    state.cruiseState.enabled = True
    state.cruiseState.standstill = cruise_standstill
    ci.CS.out = state
    ci.CS.radar_standstill = radar_standstill
    cc = structs.CarControl(enabled=True, longActive=True, latActive=True)
    cc.actuators.accel = accel
    cc.actuators.longControlState = long_ctrl_state
    cc.cruiseControl.resume = resume
    _, frames = ci.apply(cc.as_reader(), ci.CC.frame * int(DT_CTRL * 1e9))
    parser.update([(ci.CC.frame * 10_000_000, [(a, d, b) for a, d, b in frames])])
    addrs = {(addr, bus) for addr, _, bus in frames}
    return dict(parser.vl["STEERING_CONTROL"]), addrs

  # 1. Decel -> stopping -> State 12 (ACC_CONTROL.STANDSTILL=1, ACC_HUD != 252) holds OP_LONG_ACTIVE=1
  step(accel=-1.5, v_ego=1.0, standstill=False, long_ctrl_state=LongCtrlState.pid)
  sc_s12, _ = step(accel=0.0, v_ego=0.0, standstill=True, cruise_standstill=False,
                   radar_standstill=True, long_ctrl_state=LongCtrlState.stopping)
  assert sc_s12["OP_LONG_ACTIVE"] == 1
  assert sc_s12["OP_LONG_MODE"] == 0
  assert sc_s12["OP_LONG_ACCEL"] <= 0.0

  # 2. State 13 (cruiseState.standstill=True) continues holding OP_LONG_ACTIVE=1 at 0 mph
  sc_s13, _ = step(accel=0.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                   radar_standstill=True, long_ctrl_state=LongCtrlState.stopping)
  assert sc_s13["OP_LONG_ACTIVE"] == 1
  assert sc_s13["OP_LONG_MODE"] == 0
  assert sc_s13["OP_LONG_ACCEL"] <= 0.0

  # 3. Green-light resume: emits 0x296 RES_ACCEL on CAN.pt (bus 1) while keeping OP_LONG_ACTIVE=1 and ramping accel to 0.0
  for _ in range(10):
    sc_res, addrs_res = step(accel=1.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                             radar_standstill=True, long_ctrl_state=LongCtrlState.stopping, resume=True)
    assert sc_res["OP_LONG_ACTIVE"] == 1
    assert sc_res["OP_LONG_MODE"] == 0
    assert (0x296, 1) in addrs_res
  assert abs(sc_res["OP_LONG_ACCEL"]) < 0.032

  # 4. Once radar exits standstill, OP_LONG_ACTIVE releases cleanly to 0 and 0x296 stops
  sc_go, addrs_go = step(accel=1.0, v_ego=0.5, standstill=False, cruise_standstill=False,
                         radar_standstill=False, long_ctrl_state=LongCtrlState.pid, resume=False)
  assert sc_go["OP_LONG_ACTIVE"] == 0
  assert sc_go["OP_LONG_ACCEL"] == 0.0
  assert (0x296, 1) not in addrs_go

  # 5. stockAeb drops OP_LONG_ACTIVE and suppresses 0x296 resume pulses immediately
  sc_aeb, addrs_aeb = step(accel=-1.0, v_ego=0.0, standstill=True, cruise_standstill=True,
                           radar_standstill=True, long_ctrl_state=LongCtrlState.stopping, resume=True, aeb=True)
  assert sc_aeb["OP_LONG_ACTIVE"] == 0
  assert sc_aeb["OP_LONG_ACCEL"] == 0.0
  assert (0x296, 1) not in addrs_aeb
