"""Smooth Launch: the launch window (Edward's #179), always on, on the Civic Bosch-A gas path.

Static tests only; nothing here is road evidence. The non-Civic identity test runs the current controller against a frozen copy
(bosch_longitudinal_frozen.py, the file as of f142d4a493, launch behind a toggle that was off) over a swept grid.
"""
from types import SimpleNamespace

import numpy as np
import pytest

from opendbc.car import DT_CTRL, gen_empty_fingerprint, structs
from opendbc.car.honda import bosch_longitudinal as BL
from opendbc.car.honda.bosch_launch import LAUNCH_FACTOR, LAUNCH_FREEZE_S, LAUNCH_MOVE_V, LaunchWindow
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.tests import bosch_longitudinal_frozen as FROZEN
from opendbc.car.honda.values import CAR, CarControllerParams

DT = 2 * DT_CTRL


def make(module, identity=CAR.HONDA_CIVIC_BOSCH):
  cp = CarInterface.get_params(identity, gen_empty_fingerprint(), [], True, False, False)
  return module.BoschLongitudinal(cp, CarControllerParams(cp))


def cc_cs(state, v, a=0.0, gas=False, brake=False, active=True):
  cc = structs.CarControl(longActive=active)
  cc.actuators.longControlState = state
  cs = SimpleNamespace(out=SimpleNamespace(vEgo=v, aEgo=a, gasPressed=gas, brakePressed=brake))
  return cc, cs


@pytest.mark.parametrize("identity", [CAR.HONDA_ACCORD])  # CR-V 5G moved to CivicGasLearner (CRV_CALIB)
@pytest.mark.parametrize("coast", [False, True])
def test_non_civic_cars_match_the_frozen_code_over_a_swept_grid(identity, coast):
  new, old = make(BL, identity), make(FROZEN, identity)
  if coast:
    new.set_coast(True)
    old.set_coast(True)
    new._update_soft_start = lambda *a: None  # the frozen copy predates the brake soft start; compare everything else
  rng = np.random.default_rng(3)
  states = ("pid", "stopping", "starting")
  v = 0.0
  for i in range(20000):
    if i % 700 == 0:
      v = float(rng.choice([0.0, 0.02, 0.5, 3.0, 12.0, 25.0]))
    v = max(0.0, v + float(rng.normal(0, 0.05)))
    state = states[int(rng.integers(0, 3))] if i % 50 == 0 else getattr(new, "_s", "pid")
    new._s = state
    accel = float(np.clip(rng.normal(0.2, 0.8), -3.5, 2.0))
    a = float(rng.normal(0, 0.4))
    gas, brake, active = bool(rng.random() < 0.01), bool(rng.random() < 0.01), bool(rng.random() > 0.01)
    pitch = 0.01 if i % 3000 < 1500 else -0.02
    for c in (new, old):
      c.observe_orientation((0.0, pitch, 0.0))
    cc, cs = cc_cs(state, v, a, gas, brake, active)
    out_new, out_old = new.update(cc, cs, accel), old.update(cc, cs, accel)
    assert out_new == out_old
    if new.civic_learner is not None:
      assert (new.civic_learner.raw_gasfactor, new.civic_learner.raw_windfactor) == \
             (old.civic_learner.raw_gasfactor, old.civic_learner.raw_windfactor)
    assert not new.launch_open and new.launch_window is None


def test_window_exists_and_is_active_by_default_on_civic_only():
  assert make(BL, CAR.HONDA_ACCORD).launch_window is None and make(BL, CAR.HONDA_ACCORD).launch_learner is None
  assert make(BL, CAR.HONDA_CRV_5G).launch_window is None
  c = make(BL)
  assert c.launch_window is not None and c.launch_learner is not None  # no toggle, nothing to enable
  c.observe_orientation((0.0, 0.0, 0.0))
  cc, cs = cc_cs("pid", 0.0)
  c.update(cc, cs, 0.5)
  assert c.launch_open


def test_window_opens_at_standstill_times_one_second_from_first_motion_and_ends_normally():
  w = LaunchWindow(DT)
  assert w.update(True, True, False, 0.0) and w.open
  # standing: stays open, timer not started
  for _ in range(100):
    assert w.update(False, True, False, 0.1)
  assert w.move_s is None
  assert w.update(False, True, False, LAUNCH_MOVE_V + 0.01)  # first tick above the move speed starts the timer
  assert w.move_s == 0.0
  ticks = 0
  while w.open:
    w.update(False, True, False, 2.0)
    ticks += 1
  assert w.completed
  assert abs(ticks * DT - LAUNCH_FREEZE_S) <= DT
  assert not w.update(False, True, False, 2.0) and not w.completed  # does not reopen while moving


@pytest.mark.parametrize("stop", ["cancel", "gas", "brake"])
def test_window_aborts_without_completing(stop):
  w = LaunchWindow(DT)
  w.update(True, True, False, 0.0)
  w.update(False, True, False, 1.0)
  w.update(False, True, False, 1.0)
  assert w.open
  w.update(False, stop != "cancel", stop in ("gas", "brake"), 1.0)
  assert not w.open and not w.completed and w.move_s is None


def test_window_does_not_open_when_moving_or_with_a_pedal_or_not_active():
  for args in ((False, True, False, 5.0), (True, True, True, 0.0), (True, False, False, 0.0)):
    w = LaunchWindow(DT)
    assert not w.update(*args)


def test_launch_freezes_the_gas_learner_then_hands_back():
  c = make(BL)
  c.observe_orientation((0.0, 0.0, 0.0))
  learner = c.civic_learner
  learner.load(1.4, 1.0)
  before = (learner.raw_gasfactor, learner.raw_windfactor)
  cc, cs = cc_cs("pid", 0.0)
  c.update(cc, cs, 0.5)
  assert c.launch_open
  seen = set()
  # launch: moving at 1 m/s, achieved accel far from the request so the learner would move if it were running
  for _ in range(120):
    cc, cs = cc_cs("pid", 1.0, a=0.0)
    c.update(cc, cs, 1.2)
    seen.add(c.launch_open)
    if c.launch_open:
      assert not learner.learning  # no learning step; the learner's own slow decay toward nominal still runs
      assert learner.raw_gasfactor <= before[0] and abs(learner.raw_gasfactor - before[0]) < 1e-3
      assert learner.raw_windfactor == before[1]
  assert seen == {True, False}
  assert not c.launch_open  # window over after 1 s of motion
  for _ in range(60):  # handed back: the gas learner runs again
    cc, cs = cc_cs("pid", 3.0, a=0.0)
    c.update(cc, cs, 1.2)
  assert learner.learning


def test_launch_lookup_uses_the_fixed_factor_not_the_learned_one(monkeypatch):
  seen = []
  real = BL.gas_lookup_accel
  monkeypatch.setattr(BL, "gas_lookup_accel", lambda f, h, factor, m, *a, **kw: (seen.append(factor), real(f, h, factor, m, *a, **kw))[1])
  c = make(BL)
  c.observe_orientation((0.0, 0.0, 0.0))
  c.civic_learner.load(1.4, 1.0)
  cc, cs = cc_cs("pid", 0.0)
  c.update(cc, cs, 0.5)
  assert c.launch_open and seen[-1] == LAUNCH_FACTOR
  for _ in range(80):
    cc, cs = cc_cs("pid", 2.0)
    c.update(cc, cs, 0.5)
  assert not c.launch_open and seen[-1] != LAUNCH_FACTOR and seen[-1] == pytest.approx(c.civic_learner.gasfactor)
