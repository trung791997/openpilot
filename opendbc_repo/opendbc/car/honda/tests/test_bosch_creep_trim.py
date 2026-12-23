"""Civic creep gas trim (civic_creep_trim). Unit-test evidence only; nothing here is road evidence."""
import numpy as np

from opendbc.car.honda import bosch_longitudinal as BL
from opendbc.car.honda.tests.test_bosch_econ_profile import cc_cs, make
from opendbc.car.honda.values import CAR


def held(monkeypatch, v, accel, trim, identity=CAR.HONDA_CIVIC_BOSCH, pitch=0.013):
  with monkeypatch.context() as m:
    if not trim:
      m.setattr(BL, "CIVIC_CREEP_TRIM_V", [0.0] * 4)
    c = make(BL, identity)
    c.gas_alpha = 0.0  # other tests in the run may have saved one
    for _ in range(100):
      c.observe_orientation((0.0, pitch, 0.0))
      out = c.update(*cc_cs("pid", v, accel, econ=True), accel)
    return out


def test_small_creep_request_gets_less_gas_and_the_rest_is_unchanged(monkeypatch):
  for v in (3.0, 5.0, 7.0):
    new, old = held(monkeypatch, v, 0.15, True), held(monkeypatch, v, 0.15, False)
    assert 0.0 <= new[1] < old[1] and abs(old[1] - new[1] - 0.25 * 1200 / 2.2) < 1e-6
    assert (new[0], new[2], new[3]) == (old[0], old[2], old[3])  # request, force and brake decision
  new, old = held(monkeypatch, 5.0, -0.12, True), held(monkeypatch, 5.0, -0.12, False)
  assert 0.0 < new[1] < 30.0 < old[1] and new[3] == old[3]  # gas that was on stays on
  for v, accel in ((1.0, 0.15), (9.5, 0.15), (25.0, 0.15), (4.0, 0.7), (4.0, 1.5), (4.0, -0.6)):
    assert held(monkeypatch, v, accel, True) == held(monkeypatch, v, accel, False)


def test_gas_never_falls_with_a_bigger_request():
  xs = np.linspace(-0.4, 1.2, 400)
  for v in (1.5, 2.0, 3.0, 5.0, 8.0):
    assert np.all(np.diff([0.6 * x - BL.civic_creep_trim(v, x) for x in xs]) > 0)  # 0.6 = the learner's lowest gas factor


def test_non_civic_is_untouched(monkeypatch):
  assert held(monkeypatch, 4.0, 0.15, True, CAR.HONDA_CRV_5G) == held(monkeypatch, 4.0, 0.15, False, CAR.HONDA_CRV_5G)


def test_launch_window_keeps_its_gas(monkeypatch):
  def launch(trim):
    with monkeypatch.context() as m:
      if not trim:
        m.setattr(BL, "CIVIC_CREEP_TRIM_V", [0.0] * 4)
      c = make(BL)
      c.gas_alpha = 0.0
      gas = []
      for v in [0.0] * 50 + [2.0] * 100:  # a stop, then 2 m/s with the window still open at first
        c.observe_orientation((0.0, 0.013, 0.0))
        out = c.update(*cc_cs("pid", v, 0.15, econ=True), 0.15)
        gas.append((c.launch_open, out[1]))
      return gas
  new, old = launch(True), launch(False)
  moving = list(zip(new, old))[50:]
  assert sum(n[0] for n, _ in moving) > 20 and all(n == o for n, o in moving if n[0])
  assert moving[-1][0][1] < moving[-1][1][1]  # and the trim is on once the window has closed
