"""C-024: the learned Civic gas factor sets how much gas holds speed, not how strongly gas follows the request."""
import pytest

from opendbc.car.honda import bosch_longitudinal as BL
from opendbc.car.honda.tests.test_bosch_econ_profile import cc_cs, make


def steady_gas(accel, v, gf, econ=True, pitch=0.013):
  c = make(BL)
  c.civic_learner.load(gf, 0.9, gf)
  gas = brake = None
  for _ in range(150):
    c.observe_orientation((0.0, pitch, 0.0))
    _, gas, _, brake = c.update(*cc_cs("pid", v, accel, False, False, True, econ), accel)
  return gas, brake


@pytest.mark.parametrize("v", [12.0, 18.0, 25.0, 32.0])
def test_gas_follows_the_request_at_the_table_slope(v):
  lo, hi = steady_gas(0.0, v, 0.65, pitch=0.04)[0], steady_gas(-0.1, v, 0.65, pitch=0.04)[0]
  assert (lo - hi) / 0.1 == pytest.approx(1200 / 2.2, rel=0.1)


@pytest.mark.parametrize("v", [12.0, 18.0, 25.0])
def test_uphill_slowing_gets_less_gas(v, monkeypatch):
  new, brake = steady_gas(-0.3, v, 0.65, pitch=0.05)
  monkeypatch.setattr(BL, "civic_request_slope", lambda *_: 0.0)
  old, old_brake = steady_gas(-0.3, v, 0.65, pitch=0.05)
  assert new < old - 80
  assert brake == old_brake


@pytest.mark.parametrize("v", [12.0, 25.0, 32.0])
def test_strong_request_gets_more_gas(v, monkeypatch):
  new = steady_gas(0.9, v, 0.65)[0]
  monkeypatch.setattr(BL, "civic_request_slope", lambda *_: 0.0)
  assert new > steady_gas(0.9, v, 0.65)[0] + 30


@pytest.mark.parametrize("v,accel,gf", [(5.0, -0.3, 0.65), (7.0, 0.9, 0.65), (25.0, -0.3, 1.0), (25.0, -0.3, 1.3)])
def test_no_change_at_low_speed_or_with_a_factor_of_one_or_more(v, accel, gf):
  assert BL.civic_request_slope(v, accel, gf) == 0.0


def test_gas_that_was_on_never_drops_to_zero(monkeypatch):
  new = steady_gas(-0.2, 12.0, 0.65)[0]
  monkeypatch.setattr(BL, "civic_request_slope", lambda *_: 0.0)
  assert steady_gas(-0.2, 12.0, 0.65)[0] > 0.0
  assert new > 0.0
