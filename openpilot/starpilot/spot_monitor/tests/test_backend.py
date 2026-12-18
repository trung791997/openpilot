"""The automatic backend's parts that need no camera, params or messaging: the DSP loader, the switch rule, the carry."""

from pathlib import Path
import subprocess
import threading
import time

import pytest

from openpilot.starpilot.spot_monitor.backend import BackendSelector, CarryOver, DspLoader, JetsonWatch
from openpilot.starpilot.spot_monitor.policy import WarningState

S = 1_000_000_000


class Worker:
  """Stands in for DSPWorker: a real child process, so a leak is a real process left running."""

  def __init__(self):
    self.process = subprocess.Popen(["sleep", "60"])

  def close(self):
    if self.process.poll() is None:
      self.process.terminate()
      self.process.wait(timeout=5)


class FakeModel:
  """A VASMInference stand-in: load() starts a worker; close() reaps it. Behavior comes from the class attributes."""
  instances: list = []
  outcome = "ok"            # "ok" | "fail" | "raise"
  gate: threading.Event | None = None
  started: threading.Event | None = None

  def __init__(self, path):
    self.path = path
    self.net = None
    self.closed = 0
    self.last_error = ""
    self.loaded_sha256 = None
    FakeModel.instances.append(self)

  def load(self):
    self.net = Worker()  # the attempt has started its subprocess before it can fail
    if FakeModel.started is not None:
      FakeModel.started.set()
    if FakeModel.gate is not None:
      assert FakeModel.gate.wait(10)
    if FakeModel.outcome == "raise":
      raise RuntimeError("worker handshake")
    if FakeModel.outcome == "fail":
      self.last_error = "fixture refused"
      return False
    self.loaded_sha256 = "x"
    return True

  def close(self):
    self.closed += 1
    if self.net is not None:
      self.net.close()
      self.net = None


@pytest.fixture(autouse=True)
def fresh_fake_model():
  FakeModel.instances, FakeModel.outcome, FakeModel.gate, FakeModel.started = [], "ok", None, None
  yield
  for model in FakeModel.instances:
    model.close()  # never leave a sleep behind, whatever a test did


def loader(clock, **kwargs):
  return DspLoader(FakeModel, Path("/m.dlc"), clock=lambda: clock[0], **kwargs)


def wait_for(condition, seconds=5.0):
  deadline = time.monotonic() + seconds
  while not condition() and time.monotonic() < deadline:
    time.sleep(0.005)
  assert condition()


# ---- DspLoader -------------------------------------------------------------------------------------------------

def test_a_failed_load_reaps_the_worker_it_started_and_retries_with_growing_backoff():
  clock = [1 * S]
  dsp = loader(clock, threaded=False)
  FakeModel.outcome = "fail"
  dsp.want()
  assert dsp.take() is None and dsp.failures == 1 and dsp.last_error == "fixture refused"
  first = FakeModel.instances[0]
  assert first.closed == 1 and first.net is None
  clock[0] += 4 * S
  assert dsp.take() is None and len(FakeModel.instances) == 1  # still backing off (5 s)
  clock[0] += 1 * S
  assert dsp.take() is None and len(FakeModel.instances) == 2 and dsp.failures == 2
  clock[0] += 9 * S
  assert dsp.take() is None and len(FakeModel.instances) == 2  # the second wait is 10 s
  clock[0] += 1 * S
  FakeModel.outcome = "ok"
  model = dsp.take()
  assert model is FakeModel.instances[2] and model.loaded_sha256 == "x"
  assert all(m.closed == 1 and m.net is None for m in FakeModel.instances[:2])
  assert dsp.take() is None  # handed over once; nothing more is loaded
  assert len(FakeModel.instances) == 3
  dsp.close()


def test_a_load_that_raises_is_reaped_too_and_the_backoff_is_capped():
  clock = [1 * S]
  dsp = loader(clock, threaded=False, backoff_ns=(1 * S, 3 * S))
  FakeModel.outcome = "raise"
  dsp.want()
  seen = []
  for _ in range(5):
    dsp.take()
    seen.append(len(FakeModel.instances))
    clock[0] += 3 * S
  assert seen == [1, 2, 3, 4, 5]  # 1 s, then 3 s forever: every 3 s tick retries
  assert all(m.net is None and m.closed == 1 for m in FakeModel.instances)
  assert "worker handshake" in dsp.last_error
  dsp.close()


def test_the_threaded_loader_loads_in_the_background_and_hands_over_once():
  dsp = DspLoader(FakeModel, Path("/m.dlc"))
  try:
    assert dsp.take() is None  # nothing wanted yet
    dsp.want()
    wait_for(lambda: dsp._model is not None)
    model = dsp.take()
    assert model is FakeModel.instances[0] and model.net is not None
    assert dsp.take() is None
    time.sleep(0.05)
    assert len(FakeModel.instances) == 1  # the runtime holds a model: nothing more is loaded
    dsp.want()  # ...until it drops that one and wants another
    wait_for(lambda: dsp._model is not None)
    assert dsp.take() is FakeModel.instances[1]
  finally:
    dsp.close()


def test_the_threaded_loader_retries_after_a_failure_and_reaps_each_attempt():
  clock = [1 * S]
  dsp = loader(clock, backoff_ns=(1 * S,))
  FakeModel.outcome = "fail"
  try:
    dsp.want()
    wait_for(lambda: dsp.failures == 1)
    assert FakeModel.instances[0].net is None
    FakeModel.outcome = "ok"
    clock[0] += 1 * S
    wait_for(lambda: dsp._model is not None)
    assert dsp.take() is FakeModel.instances[1] and FakeModel.instances[0].closed == 1
  finally:
    dsp.close()


def test_close_while_a_load_is_in_flight_closes_the_model_when_it_finishes():
  FakeModel.gate, FakeModel.started = threading.Event(), threading.Event()
  dsp = DspLoader(FakeModel, Path("/m.dlc"), join_s=0.05)
  dsp.want()
  assert FakeModel.started.wait(5)
  model = FakeModel.instances[0]
  assert model.net is not None and model.net.process.poll() is None  # the worker is up, the load not finished
  dsp.close()  # returns after join_s although the load is still blocked
  assert model.closed == 0
  FakeModel.gate.set()  # the load now finishes, after close
  wait_for(lambda: model.closed == 1)
  assert model.net is None and dsp.take() is None  # never handed to anyone
  dsp.want()
  assert dsp.take() is None and len(FakeModel.instances) == 1  # and a closed loader loads nothing more


def test_close_closes_a_loaded_model_nobody_took():
  clock = [1 * S]
  dsp = loader(clock, threaded=False)
  dsp.want()
  dsp._attempt()
  model = FakeModel.instances[0]
  assert model.net is not None
  dsp.close()
  assert model.closed == 1 and model.net is None and dsp.take() is None


def test_dropped_model_waits_the_first_backoff_before_another_load():
  clock = [1 * S]
  dsp = loader(clock, threaded=False)
  dsp.want()
  model = dsp.take()
  assert model is not None
  model.close()
  dsp.dropped()
  dsp.want()
  assert dsp.take() is None and len(FakeModel.instances) == 1
  clock[0] += 5 * S
  assert dsp.take() is FakeModel.instances[1]
  dsp.close()


# ---- BackendSelector -------------------------------------------------------------------------------------------

def test_startup_without_a_ready_jetson_is_the_dsp_model():
  selector = BackendSelector()
  assert selector.choose(0, False) == ("dsp", "startup")
  assert selector.choose(1, False) == ("dsp", None)


def test_startup_with_a_ready_jetson_is_run12():
  assert BackendSelector().choose(0, True) == ("run12", "startup")


def test_a_ready_jetson_takes_over_on_the_first_ready_check():
  selector = BackendSelector()
  selector.choose(0, False)
  assert selector.choose(100, True) == ("run12", "jetson_ready")
  assert selector.choose(200, True) == ("run12", None)


def test_a_dropped_jetson_gives_no_decision_for_two_seconds_then_the_dsp_model():
  selector = BackendSelector()
  selector.choose(0, True)
  assert selector.choose(1 * S, False) == (None, None)  # not ready since 1 s
  assert selector.choose(2 * S, False) == (None, None)
  assert selector.choose(3 * S - 1, False) == (None, None)  # 1.999999999 s
  assert selector.choose(3 * S, False) == ("dsp", "jetson_not_ready")
  assert selector.choose(3 * S + 1, False) == ("dsp", None)


def test_a_flap_shorter_than_the_hold_keeps_run12_and_restarts_the_clock():
  selector = BackendSelector()
  selector.choose(0, True)
  assert selector.choose(1 * S, False) == (None, None)
  assert selector.choose(2 * S, True) == ("run12", None)  # back after 1 s
  assert selector.choose(3 * S, False) == (None, None)  # a new drop starts a new 2 s
  assert selector.choose(4 * S, False) == (None, None)
  assert selector.choose(5 * S, False) == ("dsp", "jetson_not_ready")


def test_the_selector_never_names_the_cpu():
  selector = BackendSelector()
  seen = {selector.choose(t * S // 4, bool(t // 3 % 2))[0] for t in range(60)}
  assert seen <= {"dsp", "run12", None}


# ---- CarryOver -------------------------------------------------------------------------------------------------

def state(left=False, right=False, lc=0.0, rc=0.0):
  return WarningState(left, right, lc, rc)


def test_an_active_side_is_held_until_the_new_backend_asserts_it_or_one_second_passes():
  carry = CarryOver()
  carry.start(10 * S, {"left": (False, 0.0), "right": (True, 0.97)})
  held = carry.apply(state(), 10 * S + 1)
  assert not held.display_left and held.display_right and held.display_right_confidence == 0.97
  assert carry.apply(state(), 11 * S - 1).display_right  # 0.999999999 s
  assert not carry.apply(state(), 11 * S).display_right  # one second: over
  assert carry.sides == {}

  carry.start(20 * S, {"right": (True, 0.97)})
  assert carry.apply(state(right=True, rc=0.99), 20 * S + 1).display_right_confidence == 0.99  # the new backend's own
  assert carry.sides == {}
  assert not carry.apply(state(), 20 * S + 2).display_right  # it took the side over: no carry left to hold it


def test_nothing_inactive_is_ever_carried():
  carry = CarryOver()
  carry.start(0, {"left": (False, 0.9), "right": (False, 0.9)})
  assert carry.sides == {}
  quiet = state()
  assert carry.apply(quiet, 1) == quiet


# ---- JetsonWatch: a ready Jetson that returns no score ---------------------------------------------------------

def silent_run12(watch, selector, start_ns=0, until_ns=10 * S, step_ns=S // 10):
  """Run12 selected at start_ns on a ready Jetson that never scores; (time the selector says dsp, or None)."""
  watch.note_selected(start_ns)
  selector.choose(start_ns, True)
  for now in range(start_ns, until_ns + 1, step_ns):
    watch.note_failure()
    backend, _ = selector.choose(now, watch.usable(now, True, "run12"))
    if backend == "dsp":
      return now
  return None


def test_a_ready_but_silent_jetson_is_given_up_after_one_second_plus_the_two_second_hold():
  watch, selector = JetsonWatch(), BackendSelector()
  assert silent_run12(watch, selector) == 3 * S


def test_the_silence_is_counted_from_the_last_score_not_from_the_selection():
  watch, selector = JetsonWatch(), BackendSelector()
  watch.note_selected(0)
  selector.choose(0, True)
  for now in range(0, 5 * S, S // 5):  # scoring every 200 ms for 5 s
    watch.note_score(now)
    assert watch.usable(now, True, "run12")
  last = 4_800_000_000
  watch.note_failure()
  assert watch.usable(last + S - 1, True, "run12")
  assert not watch.usable(last + S, True, "run12")


def test_one_missed_answer_or_a_silent_camera_is_not_a_silent_jetson():
  watch = JetsonWatch()
  watch.note_selected(0)
  watch.note_score(0)
  watch.note_failure()
  assert watch.usable(S // 2, True, "run12")  # a single timeout in a normal cadence
  watch.note_score(S // 2)
  assert watch.usable(5 * S, True, "run12")  # nothing was asked for 4.5 s (no camera frames): the Jetson is not blamed
  assert watch.usable(5 * S + 100, True, "run12")


def test_a_not_ready_spell_restarts_the_count_so_the_existing_hold_alone_decides():
  watch = JetsonWatch()
  watch.note_selected(0)
  watch.note_failure()
  assert not watch.usable(S // 2, False, "run12")
  assert watch.usable(S, True, "run12")  # back within the hold: not silent, the selector keeps run12


def test_a_silent_jetson_comes_back_only_after_five_seconds_of_continuous_ready():
  watch, selector = JetsonWatch(), BackendSelector()
  assert silent_run12(watch, selector) == 3 * S
  t = 3 * S
  assert selector.choose(t, watch.usable(t, True, "dsp")) == ("dsp", None)  # the 5 s count starts here
  assert selector.choose(t + 5 * S - 1, watch.usable(t + 5 * S - 1, True, "dsp")) == ("dsp", None)
  assert selector.choose(t + 5 * S, watch.usable(t + 5 * S, True, "dsp")) == ("run12", "jetson_ready")


def test_a_not_ready_blip_on_the_dsp_restarts_the_five_seconds():
  watch, selector = JetsonWatch(), BackendSelector()
  silent_run12(watch, selector)
  t = 3 * S
  watch.usable(t, True, "dsp")
  assert not watch.usable(t + 4 * S, False, "dsp")
  assert not watch.usable(t + 4 * S + 1, True, "dsp")
  assert not watch.usable(t + 9 * S, True, "dsp")
  assert watch.usable(t + 9 * S + 1, True, "dsp")


def test_a_jetson_that_was_merely_not_ready_still_returns_on_the_first_ready_check():
  watch, selector = JetsonWatch(), BackendSelector()
  selector.choose(0, False)
  assert selector.choose(S, watch.usable(S, True, "dsp")) == ("run12", "jetson_ready")
