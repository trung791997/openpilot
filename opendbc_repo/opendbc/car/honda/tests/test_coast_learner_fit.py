"""CivicCoastLearner fit quality in narrow and wide speed bands (review by Edward 2026-12-10, findings 1 and 2).

Synthetic only: truth T(v) = 0.21 + 5.6e-5 v^2, per-sample noise sd 0.10 plus a per-3-s-stretch offset sd 0.08 (what a
slope or a wind gust the pitch did not see looks like), 60 seeded runs of 100 s of accepted coasting each. Nothing here is road evidence.
"""
import numpy as np

from opendbc.car.honda.bosch_coast_learner import CivicCoastLearner

DT = 0.02
RUNS = 60
ACCEPT_S = 100.0
NOISE, STRETCH_SD = 0.10, 0.08
truth = lambda v: 0.21 + 5.6e-5 * v * v  # noqa: E731


def run(seed, vlo, vhi):
  rng = np.random.default_rng(seed)
  learner = CivicCoastLearner(DT)
  while learner.samples < int(ACCEPT_S * 10):
    v = float(rng.uniform(vlo, vhi))
    off = float(rng.normal(0.0, STRETCH_SD))
    for _ in range(int(3.0 / DT)):
      a = -(truth(v) + off + float(rng.normal(0.0, NOISE)))
      learner.update(v, a, 0.0, True, 0.0, True, True)
    learner.update(v, 0.0, 0.0, True, 0.0, False, True)  # a pedal tap ends the stretch
  return learner


def errors(vlo, vhi, speeds, base_seed):
  learners = [run(base_seed + i, vlo, vhi) for i in range(RUNS)]
  return learners, {v: np.array([ln.model_decel(v) - truth(v) for ln in learners]) for v in speeds}


def test_highway_only_is_unbiased_at_28():
  _, e = errors(26.0, 31.0, (28.0,), 1000)
  assert abs(e[28.0].mean()) < 0.02 and e[28.0].std() < 0.04


def test_town_only_is_unbiased_at_12():
  _, e = errors(9.0, 14.0, (12.0,), 2000)
  assert abs(e[12.0].mean()) < 0.02


def test_mixed_is_unbiased_at_28():
  _, e = errors(9.0, 31.0, (28.0,), 3000)
  assert abs(e[28.0].mean()) < 0.02


def test_town_only_holds_the_edge_value_outside_the_covered_range():
  learners, _ = errors(9.0, 14.0, (12.0,), 2000)
  for ln in learners[:10]:
    lo, hi = ln.covered_range()
    assert hi < 16.0 and ln.coast_decel(28.0) == ln.model_decel(hi) == ln.coast_decel(hi)
    assert ln.coast_decel(5.0) == ln.model_decel(lo)


def test_fresh_learner_has_no_coverage():
  ln = CivicCoastLearner(DT)
  assert ln.coast_decel(28.0) is None and ln.covered_range() is None
