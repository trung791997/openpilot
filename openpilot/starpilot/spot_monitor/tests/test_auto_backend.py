"""V-ASM's automatic backend end to end through VASMRuntime.tick(), with a fake Jetson, a fake DSP model and a fake clock.

Needs the device's params/opendbc libraries like test_runtime.py (skipped where they are missing)."""

from pathlib import Path
import threading

import numpy as np
import pytest

try:
  from openpilot.common.params import Params
  from openpilot.starpilot.spot_monitor import runtime as runtime_module
  from openpilot.starpilot.spot_monitor.tests.test_runtime import Client, Messages, Model, State
except (OSError, ImportError) as error:  # no aarch64 params library / opendbc on this host
  pytest.skip(f"device libraries unavailable: {error}", allow_module_level=True)

from openpilot.starpilot.spot_monitor.policy import decode_annotation
from openpilot.starpilot.spot_monitor.preferences import Preferences, encode
from openpilot.starpilot.spot_monitor.run12 import inference as run12_inference
from openpilot.starpilot.spot_monitor.run12.tests.test_inference import FakeCV2, FakeLink

S = 1_000_000_000
LEFT_ONLY = b'{"version":1,"width":32,"height":32,"poly_left":[[0,0],[32,0],[32,32],[0,32]],"poly_right":[]}'
BOTH = b'{"version":1,"width":32,"height":32,"poly_left":[[0,0],[32,0],[32,32],[0,32]],"poly_right":[[0,0],[32,0],[32,32],[0,32]]}'
RUN12_SHA = run12_inference.FT_MODEL_SHA256


class FakeJetson:
  """The run12 Jetson scorer's surface: ready()/poll()/infer_nv12()/loaded_sha256, scores by camera side."""

  def __init__(self, ready=False, score=0.0):
    self.is_ready, self.score = ready, score
    self.answers = True  # False: ready() holds (fresh hellos) but no inference ever returns a score
    self.loaded_sha256 = RUN12_SHA
    self.last_error = ""
    self.polls = 0
    self.requests: list[str] = []

  def poll(self):
    self.polls += 1

  def ready(self):
    return self.is_ready

  def infer_nv12(self, frame, *, width, height, annotation, side):
    assert frame.shape == (width * 0 + height * 3 // 2, width) and frame.dtype == np.uint8
    self.requests.append(side)
    return self.score if self.is_ready and self.answers else None


class DspModel(Model):
  """The DSP model fake: scores every configured side, counts its inferences, can be made slow to load."""

  def __init__(self, score=0.0):
    super().__init__()
    self.score = score
    self.inferences = 0

  def infer_crops(self, crops, **kwargs):
    self.inferences += 1
    return dict.fromkeys(kwargs["annotation"].configured_sides, self.score)


class Messages2(Messages):
  """Messages plus the radar feeds the pass hold reads."""

  def __init__(self, clock):
    super().__init__(clock)
    for name in ("starpilotRadarState",):
      self.seen[name] = self.alive[name] = self.valid[name] = True
      self.logMonoTime[name], self.recv_time[name] = clock[0], clock[0] / 1e9
    self.values["carState"].vEgo = 25.0
    self.lead = State(status=False, dRel=0.0, vRel=0.0, radarTrackId=-1)
    self.values["starpilotRadarState"] = State(leadLeft=self.lead, leadRight=State(status=False, dRel=0.0, vRel=0.0,
                                                                                       radarTrackId=-1))

  def refresh(self):
    super().refresh()
    self.logMonoTime["starpilotRadarState"] = self.clock[0]
    self.recv_time["starpilotRadarState"] = self.clock[0] / 1e9


class Rig:
  def __init__(self, tmp_path, *, jetson=None, model=None, annotation=LEFT_ONLY, radar_assist=False, factory=None,
               threaded=False):
    self.clock = [1 * S]
    params = Params(str(tmp_path / "params"))
    Path(params.get_param_path("VASMPreferences")).write_bytes(
      encode(Preferences(True, decode_annotation(annotation), confidence=0.9, smooth_seconds=0.2)))
    self.messages = Messages2(self.clock)
    self.client = Client()
    self.events = []
    self.jetson = jetson
    self.model = model if model is not None else DspModel()
    self.runtime = runtime_module.VASMRuntime(
      params, self.messages, lambda: self.client, self.events.append, model_path=Path("/external/model.dlc"),
      mono_clock=lambda: self.clock[0], pair_clock=lambda: (self.clock[0], self.clock[0] + S),
      model_factory=factory or (lambda _: self.model), jetson_factory=lambda: self.jetson, dsp_threaded=threaded)
    if radar_assist:
      self.runtime.radar_pass_hold.refresh = lambda _params: None  # the toggle is a param; the fake params has none
      self.runtime.radar_pass_hold.enabled = True
    self.frame_id = 0

  def tick(self, advance_ms=100, frame=True):
    """Move the clock, deliver a fresh camera frame, tick once."""
    self.clock[0] += advance_ms * 1_000_000
    self.messages.refresh()
    if frame:
      self.client.frames.clear()  # the cabin client conflates: only the newest frame is ever delivered
      self.client.add(self.clock[0] + S, self.frame_id)
      self.frame_id += 1
    return self.runtime.tick()

  def valid(self):
    return [event for event in self.events if event.status == "valid"]


def sides_of(event):
  return (event.display_left, event.display_right)


def warmed_up(rig, ticks=12):
  """Tick until the active backend warns (display_right: the camera-left polygon)."""
  for _ in range(ticks):
    event = rig.tick()
    if event is not None and event.display_right:
      return event
  raise AssertionError("never warned")


# ---- R1: never a model on the comma CPU --------------------------------------------------------------------------

def test_no_cpu_model_is_constructed_and_run12_scoring_never_touches_opencv_dnn(tmp_path):
  assert not hasattr(run12_inference, "VASMInference")
  raw = b"small reviewed ONNX fixture"
  model_file = tmp_path / "run12.onnx"
  model_file.write_bytes(raw)
  import hashlib
  digest = hashlib.sha256(raw).hexdigest()
  links = []

  def link_factory(sha):
    links.append(FakeLink(sha))
    return links[-1]

  with pytest.MonkeyPatch.context() as patch:
    patch.setattr(run12_inference, "known_models", lambda: {digest: len(raw)})
    cv2 = FakeCV2()  # its .dnn raises if anything touches it
    scorer = run12_inference.Run12Jetson(model_file, cv2_module=cv2, link_factory=link_factory)
    assert scorer.load()
    rig = Rig(tmp_path, jetson=scorer)
    links[0].is_ready = True
    event = rig.tick()
  assert event is not None and event.model_sha256 == digest  # run12 scored through the Jetson link alone
  assert len(links[0].requests) == 1 and links[0].requests[0][1].shape == (352, 352, 3)
  assert rig.model.inferences == 0


def test_the_default_jetson_factory_builds_only_a_link_bound_scorer():
  scorer = runtime_module.default_jetson_factory()
  assert scorer is None or isinstance(scorer, run12_inference.Run12Jetson)  # the asset may be absent on a host


# ---- R2/R3: automatic backend, startup, switching ---------------------------------------------------------------

def test_startup_without_a_jetson_is_the_dsp_model(tmp_path):
  rig = Rig(tmp_path, jetson=None)
  event = rig.tick()
  assert event is not None and event.status == "valid"
  assert rig.runtime.backend == "dsp" and event.model_sha256 == rig.model.loaded_sha256 and rig.model.inferences == 1


def test_startup_with_a_jetson_that_is_not_ready_is_the_dsp_model_and_the_link_is_polled(tmp_path):
  jetson = FakeJetson(ready=False)
  rig = Rig(tmp_path, jetson=jetson)
  event = rig.tick()
  assert event is not None and rig.runtime.backend == "dsp" and jetson.requests == [] and jetson.polls == 1


def test_startup_with_a_ready_jetson_is_run12_on_the_first_tick(tmp_path):
  jetson = FakeJetson(ready=True)
  rig = Rig(tmp_path, jetson=jetson)
  event = rig.tick()
  assert event is not None and rig.runtime.backend == "run12" and event.model_sha256 == RUN12_SHA
  assert jetson.requests == ["left"] and rig.model.inferences == 0


def test_a_jetson_that_becomes_ready_takes_over_on_the_first_ready_tick(tmp_path):
  jetson = FakeJetson(ready=False)
  rig = Rig(tmp_path, jetson=jetson)
  for _ in range(3):
    rig.tick()
  assert rig.runtime.backend == "dsp" and rig.model.inferences == 3
  jetson.is_ready = True
  event = rig.tick()
  assert rig.runtime.backend == "run12" and jetson.requests == ["left"]
  assert event is not None and event.model_sha256 == RUN12_SHA
  assert rig.model.inferences == 3  # the DSP model is not run while run12 is active


def test_a_dropped_jetson_gives_no_decision_for_two_seconds_then_the_dsp_model(tmp_path):
  jetson = FakeJetson(ready=True)
  rig = Rig(tmp_path, jetson=jetson)
  assert rig.tick() is not None
  jetson.is_ready = False
  published = len(rig.events)
  results = []
  for _ in range(20):  # 0.1 s steps; the first of them is the first not-ready tick, the last is 1.9 s after it
    results.append(rig.tick(advance_ms=100))
  assert results == [None] * 20
  assert rig.model.inferences == 0 and jetson.requests == ["left"]  # no DSP run, no CPU run, no Jetson request
  assert [event.status for event in rig.events[published:]] == ["unavailable"]  # one explicit "no camera decision"
  event = rig.tick(advance_ms=100)  # 2.0 s of not ready
  assert rig.runtime.backend == "dsp" and event is not None and event.status == "valid"
  assert event.model_sha256 == rig.model.loaded_sha256 and rig.model.inferences == 1


def until_dsp(rig, seconds=5):
  for _ in range(seconds * 10):
    rig.tick(advance_ms=100)
    if rig.runtime.backend == "dsp":
      return
  raise AssertionError("never fell back to the DSP model")


def test_a_ready_but_silent_jetson_gives_no_decision_for_about_three_seconds_then_the_dsp_model(tmp_path):
  jetson = FakeJetson(ready=True)
  jetson.answers = False
  rig = Rig(tmp_path, jetson=jetson)
  start = rig.clock[0]
  rig.tick(advance_ms=0)  # run12 is selected here and asks the Jetson: no score
  assert rig.runtime.backend == "run12"
  published = len(rig.events)
  event = None
  for _ in range(40):  # no camera decision at all while it is silent or on hold; then the DSP model decides
    event = rig.tick(advance_ms=100)
    if event is not None:
      break
  assert event is not None
  waited = (rig.clock[0] - start) / S
  assert 2.9 <= waited <= 3.2 and rig.runtime.backend == "dsp"  # 1 s silent + the 2 s hold
  assert len(jetson.requests) <= 6 and rig.model.inferences == 1  # it stopped being asked when it was given up on
  assert event.status == "valid" and event.model_sha256 == rig.model.loaded_sha256
  assert [e.status for e in rig.events[published:]] == ["unavailable", "valid"]


def test_a_silent_jetson_is_not_run12_again_until_it_has_been_ready_for_five_seconds_and_then_scores(tmp_path):
  jetson = FakeJetson(ready=True, score=0.0)
  jetson.answers = False
  rig = Rig(tmp_path, jetson=jetson)
  until_dsp(rig)
  rig.tick(advance_ms=100)
  jetson.answers = True  # the Jetson recovers, but only ready() is visible to the selector
  jetson.is_ready = False
  rig.tick(advance_ms=100)
  jetson.is_ready = True
  begin = rig.clock[0]
  while rig.clock[0] - begin < 4_900_000_000:
    event = rig.tick(advance_ms=100)
    assert rig.runtime.backend == "dsp" and event is not None  # the DSP keeps deciding meanwhile
  inferences = rig.model.inferences
  event = None
  for _ in range(4):
    event = rig.tick(advance_ms=100)
    if rig.runtime.backend == "run12":
      break
  assert rig.runtime.backend == "run12" and event is not None and event.model_sha256 == RUN12_SHA
  assert 5.0 <= (rig.clock[0] - begin) / S <= 5.4 and rig.model.inferences >= inferences
  for _ in range(15):  # it scores now, so it is not silent again
    assert rig.tick(advance_ms=200) is not None and rig.runtime.backend == "run12"


def test_ready_flapping_on_the_dsp_after_a_silent_jetson_restarts_the_five_seconds(tmp_path):
  jetson = FakeJetson(ready=True)
  jetson.answers = False
  rig = Rig(tmp_path, jetson=jetson)
  until_dsp(rig)
  jetson.answers = True
  for _ in range(40):  # 4 s ready
    rig.tick(advance_ms=100)
  jetson.is_ready = False
  rig.tick(advance_ms=100)
  jetson.is_ready = True
  for _ in range(45):  # 4.5 s more: 4 + blip + 4.5 would pass 5 s if the blip did not restart the count
    rig.tick(advance_ms=100)
    assert rig.runtime.backend == "dsp"
  for _ in range(10):
    rig.tick(advance_ms=100)
  assert rig.runtime.backend == "run12"


def test_a_camera_that_sends_no_frames_does_not_make_a_ready_jetson_silent(tmp_path):
  jetson = FakeJetson(ready=True)
  rig = Rig(tmp_path, jetson=jetson)
  assert rig.tick() is not None
  for _ in range(40):  # 4 s without a frame: nothing was asked of the Jetson
    rig.tick(advance_ms=100, frame=False)
  assert rig.runtime.backend == "run12"
  assert rig.tick(advance_ms=100) is not None and rig.model.inferences == 0


def test_a_jetson_flap_shorter_than_the_hold_never_reaches_the_dsp_model(tmp_path):
  jetson = FakeJetson(ready=True)
  rig = Rig(tmp_path, jetson=jetson)
  rig.tick(advance_ms=200)
  jetson.is_ready = False
  for _ in range(10):  # 1.0 s
    assert rig.tick(advance_ms=100) is None
  jetson.is_ready = True
  event = rig.tick(advance_ms=200)
  assert event is not None and rig.runtime.backend == "run12" and rig.model.inferences == 0


def test_the_dsp_model_loads_in_the_background_and_a_slow_load_is_no_decision_not_a_crash(tmp_path):
  gate, started = threading.Event(), threading.Event()

  class SlowModel(DspModel):
    def load(self):
      started.set()
      assert gate.wait(10)
      return True

  slow = SlowModel()
  rig = Rig(tmp_path, jetson=None, model=slow, threaded=True)
  try:
    assert rig.tick() is None  # the load is in flight: nothing to decide with, and tick() did not wait for it
    assert started.wait(5) and slow.inferences == 0
    gate.set()
    event = None
    for _ in range(200):
      event = rig.tick(advance_ms=100)
      if event is not None:
        break
      threading.Event().wait(0.01)
    assert event is not None and event.status == "valid" and slow.inferences == 1
  finally:
    gate.set()
    rig.runtime.close()


def test_the_dsp_model_is_preloaded_while_run12_is_active_so_the_fallback_is_instant(tmp_path):
  jetson = FakeJetson(ready=True)
  rig = Rig(tmp_path, jetson=jetson)
  rig.tick()
  assert rig.runtime.model is rig.model  # taken while run12 is the active backend
  jetson.is_ready = False
  for _ in range(21):
    rig.tick()
  assert rig.runtime.backend == "dsp" and rig.model.inferences == 1  # first tick after the hold already ran it


def test_a_failed_dsp_load_is_no_decision_reaps_its_worker_and_retries_later(tmp_path):
  import subprocess
  attempts = []

  class Failing(DspModel):
    def load(self):
      self.worker = subprocess.Popen(["sleep", "60"])
      attempts.append(self)
      self.last_error = "no handshake"
      return False

    def close(self):
      worker = getattr(self, "worker", None)
      if worker is not None and worker.poll() is None:
        worker.terminate()
        worker.wait(timeout=5)

  good = DspModel()
  rig = Rig(tmp_path, factory=lambda _: Failing() if not attempts or len(attempts) < 2 else good)
  try:
    assert rig.tick() is None and len(attempts) == 1 and attempts[0].worker.poll() is not None  # reaped at once
    assert rig.tick(advance_ms=4000) is None and len(attempts) == 1  # backing off (5 s)
    assert rig.tick(advance_ms=1000) is None and len(attempts) == 2 and attempts[1].worker.poll() is not None
    assert rig.tick(advance_ms=9000) is None and len(attempts) == 2  # then 10 s
    event = rig.tick(advance_ms=1000)
    assert event is not None and event.status == "valid" and good.inferences == 1
  finally:
    for failed in attempts:
      failed.close()
    rig.runtime.close()


def test_close_while_the_dsp_load_is_in_flight_closes_the_model_that_finishes_after(tmp_path, monkeypatch):
  monkeypatch.setattr("openpilot.starpilot.spot_monitor.backend.LOADER_JOIN_S", 0.05)
  gate, started = threading.Event(), threading.Event()
  closed = []

  class Late(DspModel):
    def load(self):
      started.set()
      assert gate.wait(10)
      return True

    def close(self):
      closed.append(self)

  late = Late()
  rig = Rig(tmp_path, model=late, threaded=True)
  rig.tick()
  assert started.wait(5)
  rig.runtime.close()  # shutdown while the load is still running
  assert closed == [] and rig.runtime.model is None
  gate.set()
  deadline = threading.Event()
  for _ in range(500):
    if closed:
      break
    deadline.wait(0.01)
  assert closed == [late] and rig.runtime.model is None  # closed by the loader, never adopted


def test_close_closes_a_loaded_dsp_model(tmp_path):
  closed = []

  class Closing(DspModel):
    def close(self):
      closed.append(self)

  model = Closing()
  rig = Rig(tmp_path, model=model)
  rig.tick()
  rig.runtime.close()
  assert closed == [model] and rig.runtime.model is None


# ---- R4: policies per backend, reset and carry on a switch -------------------------------------------------------

def test_each_backend_keeps_its_own_policy_and_thresholds(tmp_path):
  jetson = FakeJetson(ready=False)
  rig = Rig(tmp_path, jetson=jetson)
  rig.tick()
  runtime = rig.runtime
  assert (runtime.policy.threshold, runtime.policy.smooth_seconds) == (0.85, 0.2)  # DSP: fixed trigger, saved delay
  jetson.is_ready = True
  rig.tick()
  assert (runtime.run12_policy.threshold, runtime.run12_policy.smooth_seconds) == (0.9, 0.2)  # run12: saved settings
  assert runtime.policy.threshold == 0.85


def test_a_switch_resets_only_the_new_backends_policy(tmp_path):
  from openpilot.starpilot.spot_monitor.run12.policy import WarningPolicy as Run12Policy

  jetson = FakeJetson(ready=False, score=0.0)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.99))
  warmed_up(rig)
  runtime = rig.runtime
  runtime.run12_policy = Run12Policy(threshold=0.9, smooth_seconds=0.2)  # as run12 would hold them (not rebuilt)
  runtime.run12_policy.score["left"], runtime.run12_policy.active["left"] = 0.97, True  # left over from an earlier stint
  resets = []
  for name, policy in (("run12", runtime.run12_policy), ("dsp", runtime.policy)):
    original = policy.reset
    policy.reset = lambda name=name, original=original: (resets.append(name), original())[1]
  jetson.is_ready = True
  rig.tick()  # DSP -> run12
  assert resets == ["run12"] and runtime.policy.active["left"]  # the DSP policy was left alone
  jetson.is_ready = False
  for _ in range(21):
    rig.tick()  # hold, then run12 -> DSP
  assert runtime.backend == "dsp" and resets.count("dsp") >= 1 and resets.count("run12") >= 1


def test_a_warning_active_at_the_switch_stays_up_until_run12_asserts_or_one_second(tmp_path):
  jetson = FakeJetson(ready=False, score=0.0)  # run12 sees nothing
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.99))
  warmed_up(rig)
  jetson.is_ready = True
  shown = []
  for _ in range(7):  # 0.2 s apart: run12 says "clear" every time; the first of these is the switch tick (offset 0)
    shown.append(rig.tick(advance_ms=200).display_right)
  assert rig.runtime.backend == "run12" and jetson.requests == ["left"] * 7
  assert shown == [True, True, True, True, True, False, False]  # held at offsets 0 ... 0.8 s, gone from 1.0 s
  assert rig.runtime.carry.sides == {}


def test_the_new_backend_asserting_the_side_ends_the_carry(tmp_path):
  jetson = FakeJetson(ready=False)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.99))
  warmed_up(rig)
  jetson.is_ready, jetson.score = True, 0.99
  assert rig.tick(advance_ms=200).display_right and rig.runtime.carry.sides == {}  # run12 itself warns: carry done
  jetson.score = 0.0
  for _ in range(3):
    rig.tick(advance_ms=200)
  assert not rig.valid()[-1].display_right  # and the warning is not held any longer than run12's own policy says


def test_a_warning_that_was_not_active_is_never_asserted_by_a_switch(tmp_path):
  jetson = FakeJetson(ready=False, score=0.0)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.0))
  for _ in range(5):
    assert not rig.tick().display_right
  jetson.is_ready = True
  assert rig.runtime.carry.sides == {}
  for _ in range(6):
    event = rig.tick(advance_ms=200)
    assert event is not None and not any(sides_of(event))
  assert rig.runtime.carry.sides == {}


def test_a_warning_from_before_a_jetson_drop_is_not_carried_to_the_dsp_fallback(tmp_path):
  jetson = FakeJetson(ready=True, score=0.99)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.0))
  warmed_up(rig)
  jetson.is_ready = False
  for _ in range(25):
    rig.tick()
  event = rig.valid()[-1]
  assert rig.runtime.backend == "dsp" and not any(sides_of(event))  # no camera decision for 2 s retracted it


def test_run12_checks_one_side_per_inference_every_200ms(tmp_path):
  jetson = FakeJetson(ready=True)
  rig = Rig(tmp_path, jetson=jetson, annotation=BOTH)
  published = [rig.tick(advance_ms=100) for _ in range(8)]
  assert jetson.requests == ["left", "right", "left", "right"]  # alternating, 200 ms apart
  assert [event is not None for event in published] == [True, False, True, False, True, False, True, False]
  last = published[-2]
  assert last.left_frame_id > 0 and last.right_frame_id > 0 and last.left_eof_boot_ns != last.right_eof_boot_ns


# ---- R5: radar pass hold on both backends ------------------------------------------------------------------------

def drive_pass(rig):
  """A car closing at 3 m/s at 5 m on the left, seen by radar then lost: the pass hold arms for ~5.7 s."""
  rig.messages.lead.status, rig.messages.lead.dRel, rig.messages.lead.vRel = True, 5.0, -3.0
  rig.tick(advance_ms=100)
  rig.messages.lead.status = False
  rig.messages.lead.dRel = 0.0


@pytest.mark.parametrize("backend", ["dsp", "run12"])
def test_radar_pass_hold_applies_on_both_backends(tmp_path, backend):
  jetson = FakeJetson(ready=backend == "run12", score=0.0)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.0), radar_assist=True)
  rig.tick()
  assert rig.runtime.backend == backend
  drive_pass(rig)
  event = rig.tick(advance_ms=200)
  assert event is not None and event.display_left and not event.display_right  # the radar's hold; camera says clear
  assert rig.runtime.radar_pass_hold.hold["left"]


@pytest.mark.parametrize("backend", ["dsp", "run12"])
def test_radar_pass_hold_steps_every_tick_including_the_gaps_between_inferences(tmp_path, backend):
  jetson = FakeJetson(ready=backend == "run12", score=0.0)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.0), radar_assist=True)
  rig.tick()
  steps = []
  real_step = rig.runtime.radar_pass_hold.step
  rig.runtime.radar_pass_hold.step = lambda *args: steps.append(args[1]) or real_step(*args)
  drive_pass(rig)
  for _ in range(4):
    rig.tick(advance_ms=20, frame=False)  # a gap: no frame, no inference due, nothing published
  assert len(steps) == 5 and rig.runtime.radar_pass_hold.hold["left"]  # advanced on every tick


def test_radar_pass_hold_keeps_running_through_the_jetson_hold_and_a_loading_dsp_model(tmp_path):
  jetson = FakeJetson(ready=True, score=0.0)
  rig = Rig(tmp_path, jetson=jetson, model=DspModel(0.0), radar_assist=True)
  rig.tick()
  drive_pass(rig)
  jetson.is_ready = False
  assert rig.tick(advance_ms=200) is None  # no camera decision...
  assert rig.runtime.radar_pass_hold.hold["left"]  # ...but the pass hold was neither reset nor stopped
  event = None
  for _ in range(25):
    event = rig.tick(advance_ms=100) or event
  assert rig.runtime.backend == "dsp"
  assert event is not None and event.display_left  # applied on the DSP backend after the switch (still within its 5.7 s)


def test_radar_pass_hold_is_inert_without_the_toggle(tmp_path):
  rig = Rig(tmp_path, jetson=None, model=DspModel(0.0), radar_assist=False)
  rig.tick()
  drive_pass(rig)
  event = rig.tick(advance_ms=200)
  assert event is not None and not any(sides_of(event))


def test_a_switch_keeps_each_sides_source_stamps(tmp_path):
  # observation.py rejects a side with a frame (eof > 0) but sourceObservedMonoTime == 0 and clears the whole event,
  # so a side the new backend has not inferred yet must keep the old backend's source stamps (only policy dt resets).
  rig = Rig(tmp_path, jetson=FakeJetson(ready=False, score=0.0), model=DspModel(0.99))
  warmed_up(rig)
  runtime = rig.runtime
  runtime.side_eof_boot_ns = {"left": 2_000_000_000, "right": 2_000_000_000}
  runtime.last_side_mono_ns = {"left": 1_000_000_000, "right": 1_000_000_000}
  runtime._switch("dsp", "run12", rig.clock[0], "test")
  assert runtime.last_side_mono_ns == {"left": 1_000_000_000, "right": 1_000_000_000}
  assert runtime.policy_side_ns == {"left": 0, "right": 0}
