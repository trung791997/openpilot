"""Easing from the launch gain to the learned gas factor after the launch window. Static tests only; not road evidence."""
import pytest

from opendbc.car.honda import bosch_longitudinal as BL
from opendbc.car.honda.bosch_launch import LAUNCH_BLEND_S, LaunchWindow
from opendbc.car.honda.tests.test_bosch_econ_profile import cc_cs, make

DT = 0.02


def launch(econ, blend=True, ticks=150):
  """Stand, then drive off at a steady request. Returns (controller, [(gas, window open, blend, learning)])."""
  c = make(BL)
  c.gas_alpha = 0.0
  c.launch_learner.load(1.4)
  c.civic_learner.load(0.884, 0.891, 0.712)
  c.observe_orientation((0.0, 0.0, 0.0))
  rows = []
  for i in range(50 + ticks):
    v = max(0.0, (i - 50) * DT * 0.8)
    out = c.update(*cc_cs("pid", v, 0.5, econ=econ), 0.8)
    if not blend and not c.launch_open:
      c.launch_window.blend = 0.0
    rows.append((out[1], c.launch_open, c.launch_window.blend, c.civic_learner.learning))
  return c, rows


def close_index(rows):
  return next(i for i in range(1, len(rows)) if rows[i - 1][1] and not rows[i][1])


@pytest.mark.parametrize("econ", [True, False])
def test_gas_does_not_step_down_when_the_window_closes(econ):
  c, rows = launch(econ)
  k = close_index(rows)
  drops = [rows[i][0] - rows[i + 1][0] for i in range(k - 1, k + 40)]
  assert rows[k - 1][0] > rows[k + 40][0] > 0.0  # the gas does come down
  assert max(drops) < 0.35 * (rows[k - 1][0] - rows[k + 40][0])  # but never most of the way in one tick
  assert rows[-1][2] == 0.0


def test_gas_learner_stays_frozen_until_the_blend_is_over():
  _, rows = launch(True)
  assert not any(learning for _, _, blend, learning in rows if blend > 0.0)
  assert any(learning for _, _, blend, learning in rows if blend == 0.0)


def test_in_window_gas_is_unchanged():
  with_blend, without = launch(True)[1], launch(True, blend=False)[1]
  k = close_index(with_blend)
  assert with_blend[:k] == without[:k]


@pytest.mark.parametrize("abort", ["cancel", "pedal"])
@pytest.mark.parametrize("during", ["window", "blend"])
def test_abort_drops_the_launch_gain_at_once(abort, during):
  w = LaunchWindow(DT)
  w.update(True, True, False, 0.0)
  for _ in range(20):
    w.update(False, True, False, 1.0)
  while during == "blend" and w.blend == 1.0:
    w.update(False, True, False, 1.0)
  assert w.open == (during == "window") and w.blend > 0.0
  w.update(False, abort != "cancel", abort == "pedal", 1.0)
  assert w.blend == 0.0 and not w.open


def test_blend_lasts_as_long_as_configured():
  w = LaunchWindow(DT)
  w.update(True, True, False, 0.0)
  while w.open:
    w.update(False, True, False, 1.0)
  ticks = 0
  while w.blend > 0.0:
    w.update(False, True, False, 1.0)
    ticks += 1
  assert abs(ticks * DT - LAUNCH_BLEND_S) <= 2 * DT
