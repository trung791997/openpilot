from types import SimpleNamespace

import pytest

import openpilot.starpilot.car.honda.radar as radar_mod
from openpilot.starpilot.car.honda.tests.test_near_newborn_bound import Rig
from openpilot.starpilot.car.honda.xcp_cut_in import CutInDetector, Lead, Target, snapshot_targets

PATH_X, STRAIGHT = [0.0, 50.0, 100.0], [0.0, 0.0, 0.0]
V_EGO = 6.5


def drive(*, side=-2.0, speed=5.5, camera_moves=True, camera_error=0.0, sure=True, age=0.0, car_until=99.0, lead_until=99.0, gap=5.5, path_y=STRAIGHT):
  """A lead 13 m ahead. From 2 s a car is `gap` ahead and the camera's lead slides to it over 2 s. Returns [(time, the merging car)]."""
  detector, out = CutInDetector(), []
  for i in range(100):
    t = i * 0.05
    slide = min(max(t - 1.0, 0.0) / 2.0, 1.0) if camera_moves else 0.0
    camera = 13.0 - camera_error - slide * (13.0 - gap)
    targets = [Target(1, 13.0, -1.0, 0.0, age, 1)]
    if 2.0 <= t < car_until:
      targets.append(Target(2, gap, speed - V_EGO, side, age, 2))
    lead = Lead(13.0 if t < lead_until else gap, 5.5, 0.0)
    out.append((t, detector.step(100.0 + t, V_EGO, lead, targets, camera if sure else None, PATH_X, path_y)))
  return out


def first(out):
  return next((t for t, car in out if car is not None), None)


def test_a_merging_car_is_noticed_soon_and_is_not_the_lead():
  out = drive()
  assert 2.0 < first(out) < 2.4
  assert {car.track_id for _, car in out if car is not None} == {2}


def test_a_car_passing_in_the_next_lane_is_ignored():
  assert first(drive(side=3.5)) is None
  assert first(drive(side=-3.5)) is None


def test_the_lane_follows_the_road():
  assert first(drive(side=-3.5, path_y=[3.5, 3.5, 3.5])) is not None  # the model path is right positive
  assert first(drive(side=0.0, path_y=[3.5, 3.5, 3.5])) is None


def test_the_camera_has_to_agree():
  assert first(drive(camera_moves=False)) is None
  assert first(drive(sure=False)) is None


def test_a_constant_camera_error_is_not_a_merging_car():
  assert first(drive(camera_moves=False, camera_error=4.0)) is None


def test_things_that_stand_still_and_old_readings_are_ignored():
  assert first(drive(speed=0.5)) is None
  assert first(drive(age=0.4)) is None


def test_a_picked_car_that_brakes_to_a_stop_is_kept():
  detector = CutInDetector()
  for i in range(160):
    t = i * 0.05
    speed = min(5.5, max(0.0, 5.5 - 2.0 * (t - 3.0)))
    car = detector.step(t, V_EGO, Lead(13.0, 5.5, 0.0), [Target(2, 5.5, speed - V_EGO, -2.0, 0.0, 2)], 13.0 - min(2.5 * t, 7.5), PATH_X, STRAIGHT)
  assert car is not None and car.speed == 0.0


def test_it_ends_when_the_car_is_gone_or_has_become_the_lead():
  assert max(t for t, car in drive(car_until=3.0) if car is not None) < 3.6
  assert max(t for t, car in drive(lead_until=3.0) if car is not None) < 3.6


def test_a_jump_in_the_replay_starts_over():
  detector = CutInDetector()
  for i in range(60):
    t = i * 0.05
    detector.step(t, V_EGO, Lead(13.0, 5.5, 0.0), [Target(2, 5.5, -1.0, -2.0, 0.0, 2)], 13.0 - 2.5 * t, PATH_X, STRAIGHT)
  assert detector.car is not None
  assert detector.step(500.0, V_EGO, Lead(13.0, 5.5, 0.0), [Target(2, 5.5, -1.0, -2.0, 0.0, 2)], 8.0, PATH_X, STRAIGHT) is None


class Car:
  """The policy's second lead while the SUV of 0000003b merges in."""

  def __init__(self):
    self.policy = radar_mod.BoschALeadPolicy(xcp_assist=True)
    self.policy.v_ego = V_EGO

  def run(self, two=None, camera_moves=True, one_id=23, cycles=80, late_ns=0):
    one = {'present': True, 'dRel': 13.0, 'yRel': 0.0, 'vLead': 5.5, 'radar': True, 'radarTrackId': one_id}
    out = []
    for i in range(cycles):
      now = 10**12 + i * 50_000_000
      camera = 13.0 - (min(max(i * 0.05 - 1.0, 0.0) / 2.0, 1.0) * 7.5 if camera_moves else 0.0) + radar_mod.RADAR_TO_CAMERA
      model = SimpleNamespace(leadsV3=[SimpleNamespace(prob=0.99, x=[camera])], position=SimpleNamespace(x=PATH_X, y=STRAIGHT))
      self.policy._xcp_snapshot_now = {'mono_ns': now - late_ns, 'targets': [
        {'slot': 5, 'rtid': 3298, 'dRel_m': 5.5, 'yRel_m': -2.0, 'vRel_mps': -1.0, 'kin_age_ms': 50.0, 'ghost': False}]}
      before = dict(one)
      out.append(self.policy._xcp_cut_in_lead([one, two or {'present': False}], model, now))
      assert one == before  # leadOne is never changed
    return out


def test_radard_publishes_it_as_the_second_lead():
  out = Car().run()
  assert not out[0]['present']
  assert out[-1]['present'] and out[-1]['radarTrackId'] == 10005 and out[-1]['dRel'] == 5.5 and out[-1]['vLead'] == V_EGO - 1.0


def test_radard_keeps_a_nearer_second_lead_and_replaces_a_farther_one():
  near = {'present': True, 'dRel': 4.0, 'vLead': 5.5, 'radar': False, 'radarTrackId': -1}
  assert Car().run(two=near)[-1] is near
  assert Car().run(two=near | {'dRel': 30.0})[-1]['dRel'] == 5.5


def test_radard_keeps_a_stopped_car_farther_ahead():
  stopped = {'present': True, 'dRel': 10.0, 'vLead': 0.0, 'radar': True, 'radarTrackId': 10007}
  assert Car().run(two=stopped)[-1] is stopped


@pytest.mark.parametrize('kw', [{'camera_moves': False}, {'one_id': 10005}, {'late_ns': 400_000_000}])
def test_radard_leaves_the_second_lead_alone(kw):
  assert not any(two['present'] for two in Car().run(**kw))


@pytest.mark.parametrize('switch', [True, False])
def test_one_switch_runs_both_cut_in_rules(switch, monkeypatch):
  monkeypatch.setattr(radar_mod, 'XCP_CUT_IN', switch)
  rig = Rig()
  rig.policy = radar_mod.BoschALeadPolicy(xcp_assist=True)
  squeezing, merging = {'present': True, 'dRel': 6.0}, {'present': True, 'dRel': 9.0}
  monkeypatch.setattr(rig.policy, '_xcp_second_lead', lambda out, *_: out[1])
  monkeypatch.setattr(rig.policy, '_xcp_cut_in_lead', lambda *_: squeezing)
  monkeypatch.setattr(rig.policy, '_merging_second_lead', lambda out, *_: merging if out[1] is squeezing else out[1])
  rig.step()
  monkeypatch.setattr(radar_mod, 'XCP_LEAD_POLICY', True)
  monkeypatch.setattr(radar_mod, 'XCP_ANCHOR_ONLY', True)
  rig.sm.msgs['modelV2'].position = SimpleNamespace(x=PATH_X, y=STRAIGHT)
  assert (rig.policy.leads(rig.sm, rig.radar, V_EGO)[1] is merging) == switch


def test_no_snapshot_and_targets_without_an_id():
  assert snapshot_targets(None, 0) == []
  assert snapshot_targets({'mono_ns': 0, 'targets': [{'slot': 1, 'rtid': 0, 'kin_age_ms': 1.0}, {'slot': 1, 'rtid': 4, 'kin_age_ms': None}]}, 0) == []


def test_the_fields_a_lead_needs_are_there():
  from openpilot.cereal import log
  state = log.RadarState.new_message()
  state.leadTwo = Car().run()[-1]
  assert state.leadTwo.present and state.leadTwo.radar and state.leadTwo.vRel == pytest.approx(-1.0)
