"""XCP_AHEAD_LEAD: the car ahead of leadOne, seen only by XCP, published as leadTwo. Static unit tests only, not road tested.
From a drive (CR-V): behind a car turning left, XCP tracked the slowing truck beyond it for 7 s before it became leadOne."""
from types import SimpleNamespace

import pytest

from openpilot.cereal import log
from openpilot.common.realtime import DT_MDL
from openpilot.selfdrive.controls.radard import KalmanParams
import openpilot.starpilot.car.honda.radar as radar_mod
from openpilot.starpilot.car.honda.radar_lead_policy import XCP_NATIVE_TRACK_ID_BASE

V_EGO = 15.0
STRAIGHT = SimpleNamespace(x=[0.0, 200.0], y=[0.0, 0.0])
TURNED = SimpleNamespace(x=[0.0, 200.0], y=[0.0, -12.0])  # the model path follows leadOne left
KEY = (32, 5311)
CYCLE_NS = 50_000_000


def lead_one(d=50.0):
  return {'present': True, 'dRel': d, 'yRel': 0.0, 'vLead': V_EGO, 'aLeadK': 0.0}


def target(d=80.0, v=8.0, y=0.0, stage='measured', key=KEY):
  return {'slot': key[0], 'rtid': key[1], 'stage': stage, 'dRel_m': d, 'yRel_m': y, 'vRel_mps': v - V_EGO}


class Car:
  def __init__(self):
    self.policy = radar_mod.BoschALeadPolicy(xcp_assist=True)
    self.policy.v_ego = V_EGO
    self.policy.tracks = {}
    self.now_ns = 10**12

  def track(self, d=80.0, v=8.0, y=0.0, key=KEY, ident=XCP_NATIVE_TRACK_ID_BASE + KEY[0]):
    t = radar_mod.Track(ident, v, KalmanParams(DT_MDL))
    t.update(d, y, v - V_EGO, v, True, True)
    t.xcp_active, t.xcp_slot_key = True, key
    self.policy.tracks[ident] = t
    return t

  def run(self, cycles=1, one=None, path=STRAIGHT, targets=()):
    self.policy._xcp_snapshot_now = {'targets': list(targets)}
    for _ in range(cycles):
      self.now_ns += CYCLE_NS
      out = self.policy._xcp_lead_ahead(one or lead_one(), path, self.now_ns)
    return out

  def picked(self):
    self.track()
    assert self.run(radar_mod.XCP_AHEAD_MIN_FRAMES + 1) is not None
    self.policy.tracks.clear()  # leadOne hides it
    return self


def test_needs_a_second_in_the_path():
  car = Car()
  car.track()
  assert car.run(radar_mod.XCP_AHEAD_MIN_FRAMES) is None
  out = car.run()
  assert out['dRel'] == 80.0 and out['vLead'] == 8.0 and out['radar']


@pytest.mark.parametrize('kw,one', [
  ({'y': 1.3}, None),                                  # beside the path
  ({'v': 2.0}, None),                                  # never seen moving: a sign, a bridge
  ({'d': 55.0}, None),                                 # leadOne's own far reflection
  ({'ident': 47}, None),                               # camera list
  ({}, {'present': False}),                            # no car to be ahead of
])
def test_not_picked(kw, one):
  car = Car()
  car.track(**kw)
  assert car.run(60, one=one) is None


def test_it_may_stop_once_seen_moving():
  car = Car()
  t = car.track()
  car.run(30)
  for v in (4.0, 0.0):
    t.update(60.0, 0.0, v - V_EGO, v, True, True)
    out = car.run()
  assert out['vLead'] == 0.0


def test_a_slot_reused_for_a_parked_object_is_not_the_same_car():
  car = Car()
  t = car.track()
  car.run(30)
  t.update(65.0, 0.0, -V_EGO, 0.0, True, True)
  assert car.run(60, targets=[target(d=65.0, v=0.0)]) is None
  assert Car().picked().run(targets=[target(d=65.0, v=0.0, stage='coasting')]) is None


def test_a_new_radar_target_in_the_slot_starts_over():
  car = Car()
  t = car.track()
  car.run(30)
  t.xcp_slot_key = (KEY[0], 9)
  car.policy.xcp_ahead = None
  assert car.run() is None


def test_nearest_of_two():
  car = Car()
  car.track()
  car.track(d=95.0, key=(33, 1), ident=XCP_NATIVE_TRACK_ID_BASE + 33)
  assert car.run(30)['dRel'] == 80.0


def test_hidden_target_is_followed_off_the_path():
  car = Car().picked()
  out = car.run(20, path=TURNED, targets=[target(d=70.0, v=5.0, y=-3.9, stage='coasting')])
  assert out['dRel'] == 70.0 and out['vLead'] == 5.0 and out['aLeadK'] == 0.0


def test_ghost_is_not_followed_and_the_older_id_name_works():
  hidden = target(d=70.0, stage='coasting')
  hidden['radar_track_id'] = hidden.pop('rtid')
  assert Car().picked().run(targets=[hidden])['dRel'] == 70.0
  assert Car().picked().run(targets=[{**hidden, 'ghost': True}]) is None


def test_hold_ends():
  car = Car().picked()
  hidden = [target(d=70.0, stage='coasting')]
  cycles = int(radar_mod.XCP_AHEAD_HOLD_S * 1e9 / CYCLE_NS)
  assert car.run(cycles, targets=hidden) is not None
  assert car.run(1, targets=hidden) is None


def test_a_missed_reading_does_not_drop_it():
  car = Car().picked()
  assert car.run(1) is None  # nothing is invented
  assert car.run(1, targets=[target(d=79.0, stage='coasting')])['dRel'] == 79.0


def test_measured_beside_the_car_is_released():
  assert Car().picked().run(targets=[target(y=2.5)]) is None


def test_leadone_past_it_is_released():
  assert Car().picked().run(one=lead_one(85.0), targets=[target(stage='coasting')]) is None


@pytest.mark.parametrize('kw,found', [({'d': 86.0}, True), ({'d': 95.0}, False), ({'v': 11.0}, False), ({'stage': 'coasting'}, False)])
def test_refound_under_a_new_number(kw, found):
  out = Car().picked().run(targets=[target(**{'d': 80.0, 'v': 8.0, 'key': (2, 5534), **kw})])
  assert (out is not None) == found


def test_leadone_lost_keeps_the_held_truck():
  out = Car().picked().run(one={'present': False}, targets=[target(d=70.0, stage='coasting')])
  assert out['dRel'] == 70.0


@pytest.mark.parametrize('two,replaced', [
  ({'present': False}, True),
  ({'present': True, 'radar': True, 'radarTrackId': 41, 'dRel': 50.0, 'vLead': 0.0}, True),    # leadOne's track: radard drops it
  ({'present': True, 'radar': False, 'radarTrackId': -1, 'dRel': 52.0, 'vLead': 14.0}, True),  # 91 m to stop, the truck 83
  ({'present': True, 'radar': False, 'radarTrackId': -1, 'dRel': 52.0, 'vLead': 7.0}, False),  # 62 m: brakes first, stays
])
def test_second_lead_keeps_the_one_that_needs_braking_first(two, replaced):
  car = Car().picked()
  car.policy._xcp_snapshot_now = {'targets': [target(d=70.0, stage='coasting')]}
  one = {**lead_one(), 'radar': True, 'radarTrackId': 41}
  assert (car.policy._xcp_second_lead([one, two], STRAIGHT, car.now_ns + CYCLE_NS) is not two) == replaced


@pytest.mark.parametrize('one,two,replaced', [
  ({**lead_one(), 'radar': True, 'radarTrackId': 41}, {'present': True, 'radar': False, 'radarTrackId': -1, 'dRel': 20.0, 'vLead': 26.0}, False),
  ({**lead_one(), 'radar': True, 'radarTrackId': 41}, {'present': True, 'radar': True, 'radarTrackId': 7, 'dRel': 20.0, 'vLead': 26.0}, False),
  ({**lead_one(), 'radar': True, 'radarTrackId': 41}, {'present': True, 'radar': False, 'radarTrackId': -1, 'dRel': 49.0, 'vLead': 14.0}, True),
  ({**lead_one(), 'radar': True, 'radarTrackId': 41}, {'present': True, 'radar': True, 'radarTrackId': 41, 'dRel': 20.0, 'vLead': 26.0}, True),
  ({'present': False}, {'present': True, 'radar': False, 'radarTrackId': -1, 'dRel': 20.0, 'vLead': 26.0}, True),
])
def test_second_lead_keeps_a_cut_in(one, two, replaced):
  car = Car().picked()
  car.policy._xcp_snapshot_now = {'targets': [target(d=70.0, stage='coasting')]}
  assert (car.policy._xcp_second_lead([one, two], STRAIGHT, car.now_ns + CYCLE_NS) is not two) == replaced


def test_second_lead_still_calls_lead_ahead_for_a_cut_in(monkeypatch):
  car = Car().picked()
  calls = []
  ahead = {'present': True, 'radar': True, 'radarTrackId': 10025, 'dRel': 70.0, 'yRel': 0.0, 'vLead': 8.0}
  monkeypatch.setattr(car.policy, '_xcp_lead_ahead', lambda *args: calls.append(args) or ahead)
  one = {**lead_one(), 'radar': True, 'radarTrackId': 41}
  two = {'present': True, 'radar': False, 'radarTrackId': -1, 'dRel': 20.0, 'vLead': 26.0}
  now_ns = car.now_ns + CYCLE_NS
  assert car.policy._xcp_second_lead([one, two], STRAIGHT, now_ns) is two
  assert calls == [(one, STRAIGHT, now_ns)]


def test_nothing_ahead_leaves_leadtwo_alone():
  two = {'present': True, 'radar': False, 'dRel': 52.0, 'vLead': 14.0}
  assert Car().policy._xcp_second_lead([lead_one(), two], STRAIGHT, 10**12) is two


def test_refound_skips_a_nearer_match_in_the_next_lane():
  car = Car().picked()
  out = car.run(targets=[target(d=81.0, y=3.5, key=(7, 1)), target(d=84.0, key=(9, 2))])
  assert out is not None and out['dRel'] == 84.0


def curve(radius=300.0):  # a left bend, seen from any point of it
  return SimpleNamespace(x=[2.0 * i for i in range(100)], y=[-(2.0 * i) ** 2 / (2.0 * radius) for i in range(100)])


def revealed(before, y, cycles=radar_mod.XCP_AHEAD_OLD_PATH_FRAMES + 1, gap=0, seconds=radar_mod.XCP_AHEAD_OLD_PATH_S, v_ego=V_EGO):
  """The path follows leadOne left, and only then does XCP see a car at `y`."""
  car = Car()
  car.policy.v_ego = v_ego
  car.run(int(seconds * 1e9 / CYCLE_NS) + 1, path=before)
  car.now_ns += gap
  car.track(d=70.0, y=y)
  return car.run(cycles, path=SimpleNamespace(x=[0.0, 200.0], y=[0.0, -60.0]))


def test_a_car_leadone_hid_is_picked_on_the_old_path():
  assert revealed(STRAIGHT, 0.0)['dRel'] == 70.0
  assert revealed(STRAIGHT, 0.0, cycles=radar_mod.XCP_AHEAD_OLD_PATH_FRAMES) is None


def test_the_old_path_follows_a_curve():
  on_curve = 71.5 ** 2 / 600.0
  assert revealed(curve(), on_curve)['dRel'] == 70.0
  assert revealed(curve(), on_curve - 3.5, cycles=30) is None  # the next lane
  assert revealed(curve(), 0.0, cycles=30) is None             # straight ahead is not our lane


def test_no_old_path_after_a_gap_too_soon_or_at_a_crawl():
  assert revealed(STRAIGHT, 0.0, gap=10**9) is None
  assert revealed(STRAIGHT, 0.0, seconds=1.0) is None
  assert revealed(STRAIGHT, 0.0, v_ego=1.0) is None  # its direction at our own place can't be read


def test_the_quick_pick_is_for_the_old_path_only():
  car = Car()
  car.run(int(radar_mod.XCP_AHEAD_OLD_PATH_S * 1e9 / CYCLE_NS) + 1)
  car.track()
  assert car.run(radar_mod.XCP_AHEAD_MIN_FRAMES) is None


def test_the_old_path_is_moved_by_the_distance_driven():
  start = V_EGO * radar_mod.XCP_AHEAD_OLD_PATH_S + 15.0  # the bend is still 15 m ahead now
  bend = SimpleNamespace(x=[2.0 * i for i in range(100)], y=[-max(0.0, 2.0 * i - start) ** 2 / 600.0 for i in range(100)])
  assert revealed(bend, (71.5 - 15.0) ** 2 / 600.0)['dRel'] == 70.0
  assert revealed(bend, (71.5 - start) ** 2 / 600.0) is None


@pytest.mark.parametrize('one,y,path,dropped', [
  ({}, 0.7, STRAIGHT, True),                    # leadOne drives past a car that is moving over
  ({}, 0.2, STRAIGHT, False),                   # still in our lane: leadOne may not have seen it
  ({}, 3.7, TURNED, False),                     # on the path in a curve
  ({}, 0.7, SimpleNamespace(x=[0.0, 30.0], y=[0.0, 0.0]), False),  # the path ends before the car
  ({'yRel': 0.6}, 0.7, STRAIGHT, False),        # leadOne moves over, the car may be in our lane
  ({'aLeadK': -0.6}, 0.7, STRAIGHT, False),     # leadOne brakes for it
  ({'vLead': 11.0}, 0.7, STRAIGHT, False),      # not within 3.5 s yet
  ({'radar': False}, 0.7, STRAIGHT, False),     # camera only: its speed lags
])
def test_a_car_leadone_drives_past_is_dropped(one, y, path, dropped, monkeypatch):
  policy = Car().policy
  ahead = {'present': True, 'radar': True, 'radarTrackId': 10025, 'dRel': 62.0, 'yRel': y, 'vLead': 8.0}
  monkeypatch.setattr(policy, '_xcp_lead_ahead', lambda *_: ahead)
  empty = {'present': False}
  out = policy._xcp_second_lead([{'radar': True, 'radarTrackId': 1} | lead_one() | one, empty], path, 0)
  assert out is (empty if dropped else ahead)


def lane_model(prob=0.9, lines=4):
  lane = [SimpleNamespace(x=[0.0, 200.0], y=[y, y]) for y in (-5.4, -1.8, 1.8, 5.4)]
  return SimpleNamespace(position=STRAIGHT, laneLines=lane[:lines], laneLineProbs=[prob] * lines)


def drift(car, ident=47, d=20.0, v=V_EGO - 1.0, start=3.2, rate=0.8, cycles=50, side=1.0, model=None, one=None, two=None,
          active=lambda i: True, key=lambda i: KEY, speed=None, closest=0.0):
  """Cycles until a car drifting in from the side lane is leadTwo, else None."""
  car.policy.v_ego = V_EGO
  t = car.track(d=d, v=v, y=side * start, ident=ident)
  for i in range(cycles):
    car.now_ns += CYCLE_NS
    vi = speed(i) if speed else v
    t.update(d, side * max(start - rate * i * DT_MDL, closest), vi - V_EGO, vi, True, True)
    t.xcp_active, t.xcp_slot_key = active(i), key(i)
    out = car.policy._merging_second_lead([one or lead_one(), two or {'present': False}], model or lane_model(), car.now_ns)
    if out.get('radarTrackId') == ident:
      return i
  return None


@pytest.mark.parametrize('side', [1.0, -1.0])
@pytest.mark.parametrize('ident', [47, XCP_NATIVE_TRACK_ID_BASE + KEY[0]])
def test_a_car_moving_into_our_lane_is_lead_two(side, ident):
  cycles = drift(Car(), side=side, ident=ident)
  assert cycles is not None and 3.2 - 0.8 * cycles * DT_MDL > 1.8  # still in its own lane
  assert drift(Car(), one={'present': False}) is not None


@pytest.mark.parametrize('kw', [
  {'rate': 0.0},                                    # stays in its lane
  {'rate': 0.2},                                    # wanders
  {'v': V_EGO + 4.0},                               # pulls away
  {'v': 0.0},                                       # parked: only our path bends toward it
  {'d': 60.0},                                      # too far to matter yet
  {'d': 48.0, 'one': lead_one(50.0), 'cycles': 40},  # leadOne read twice
  {'active': lambda i: False},                      # camera list only
  {'model': lane_model(prob=0.3)},
  {'model': lane_model(lines=2)},
  {'key': lambda i: (32, 5311 + i // 8)},           # the slot goes to another car
  {'speed': lambda i: V_EGO - 1.0 - 6.0 * (i // 8 % 2)},
])
def test_not_merging(kw):
  assert drift(Car(), **kw) is None


@pytest.mark.parametrize('side', [1.0, -1.0])
def test_a_car_that_stops_beside_our_lane_line_is_not_lead_two(side):
  assert drift(Car(), side=side, closest=2.35) is None
  assert drift(Car(), side=side, closest=2.25) is not None


def test_the_lane_line_is_read_at_the_cars_distance():
  model = log.ModelDataV2.new_message()
  for line, y in zip(model.init('laneLines', 4), (-5.4, -1.8, 1.8, 5.4), strict=True):
    line.x, line.y = [0.0, 200.0], [y, y - 30.0]
  assert Car().policy._outside_our_lane(SimpleNamespace(dRel=20.0, yRel=5.3), model) == pytest.approx(0.5)
  assert Car().policy._outside_our_lane(SimpleNamespace(dRel=20.0, yRel=0.7), model) == pytest.approx(0.5)


def test_a_dropped_xcp_match_does_not_restart_the_merge():
  assert drift(Car(), active=lambda i: i % 3 == 0) == drift(Car())


def test_a_wobble_inside_the_side_lane_is_not_a_merge():
  car = Car()
  assert all(drift(car, start=3.2 - 0.3 * (n % 2), rate=0.6 * (-1) ** n, cycles=10) is None for n in range(8))


def test_a_lead_two_that_needs_braking_first_stays():
  stopped = {'present': True, 'radar': False, 'dRel': 40.0, 'vLead': 0.0}
  assert drift(Car(), two=stopped) is None
  assert drift(Car(), two=stopped | {'vLead': V_EGO}) is not None


def test_a_merge_that_is_called_off_is_dropped_after_a_second():
  car = Car()
  assert drift(car, cycles=40) is not None
  t = car.policy.tracks[47]
  held = []
  for _ in range(40):
    car.now_ns += CYCLE_NS
    t.update(20.0, 2.4, -1.0, V_EGO - 1.0, True, True)
    held.append(car.policy._merging(t, lane_model(), car.now_ns))
  assert held[5] and not held[-1]
