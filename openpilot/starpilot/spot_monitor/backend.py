"""Pieces of V-ASM's automatic backend that need no camera, params or messaging: the DSP model's background loader,
the Jetson-ready/hold switching rule and the warning carried across a switch. runtime.VASMRuntime owns one of each."""

from collections.abc import Callable
from dataclasses import replace
from pathlib import Path
import threading
import time

from openpilot.common.swaglog import cloudlog
from openpilot.starpilot.spot_monitor.inference import VASMInference
from openpilot.starpilot.spot_monitor.policy import WarningState


DSP_BACKOFF_NS = tuple(seconds * 1_000_000_000 for seconds in (5, 10, 20, 40, 60))  # retries after a failed DSP load
LOADER_JOIN_S = 2.0
JETSON_HOLD_NS = 2_000_000_000  # the Jetson must stay not ready this long before V-ASM falls back to the DSP model
CARRY_NS = 1_000_000_000  # a warning active at a backend switch stays asserted at most this long


class DspLoader:
  """Loads the DSP model off the tick thread, retrying with backoff, and hands each loaded model over once.

  A failed attempt's model is always closed, so the dsp_runner processes it started do not outlive it. A load that
  finishes after close() is closed by the loader itself: nothing loaded here is ever left unowned."""

  def __init__(self, factory: Callable[[Path], VASMInference], path: Path | None, *,
               clock: Callable[[], int] = time.monotonic_ns, threaded: bool = True,
               backoff_ns: tuple[int, ...] = DSP_BACKOFF_NS, join_s: float | None = None):
    self.factory, self.path, self.clock, self.threaded = factory, path, clock, threaded
    self.backoff_ns = backoff_ns
    self.join_s = LOADER_JOIN_S if join_s is None else join_s
    self.failures = 0  # total failed attempts; the caller reports each new one
    self.last_error = ""
    self._streak = 0
    self._next_ns = 0
    self._lock = threading.Lock()
    self._wake = threading.Event()
    self._thread: threading.Thread | None = None
    self._wanted = False
    self._closed = False
    self._model: VASMInference | None = None

  def want(self) -> None:
    """Start (or keep) loading; a no-op while a loaded model is waiting to be taken."""
    with self._lock:
      if self._closed or self._model is not None or self._wanted:
        return
      self._wanted = True
      if self.threaded and self._thread is None:
        self._thread = threading.Thread(target=self._run, name="vasm_dsp_load", daemon=True)
        self._thread.start()
    self._wake.set()

  def take(self) -> VASMInference | None:
    if not self.threaded:
      self._attempt()
    with self._lock:
      model, self._model = self._model, None
      if model is not None:
        self._wanted = False
      return model

  def dropped(self) -> None:
    """The caller closed a model that failed in use: wait the first backoff before loading another."""
    with self._lock:
      self._next_ns = self.clock() + self.backoff_ns[0]

  def close(self) -> None:
    with self._lock:
      self._closed, self._wanted = True, False
      model, self._model = self._model, None
      thread = self._thread
    self._wake.set()
    self._discard(model)
    if thread is not None and thread is not threading.current_thread():
      thread.join(self.join_s)

  @staticmethod
  def _discard(model: VASMInference | None) -> None:
    if model is None:
      return
    try:
      model.close()
    except Exception:
      cloudlog.exception("V-ASM DSP model close failed")

  def _attempt(self) -> None:
    with self._lock:
      if self._closed or not self._wanted or self._model is not None or self.clock() < self._next_ns:
        return
    model, ok = None, False
    try:
      model = self.factory(self.path)
      ok = bool(model.load())
      if not ok:
        self.last_error = str(getattr(model, "last_error", "") or "model load failed")
    except Exception as error:
      self.last_error = f"V-ASM DSP load raised: {error}"
    if not ok:
      self._discard(model)  # reaps whatever worker the failed attempt started
      with self._lock:
        self.failures += 1
        self._next_ns = self.clock() + self.backoff_ns[min(self._streak, len(self.backoff_ns) - 1)]
        self._streak += 1
      return
    with self._lock:
      late = self._closed or not self._wanted
      if not late:
        self._model, self._streak = model, 0
    if late:  # closed (or no longer wanted) while loading
      self._discard(model)

  def _run(self) -> None:
    while True:
      self._wake.clear()
      with self._lock:
        if self._closed:
          return
        waiting = self._wanted and self._model is None
        delay = (self._next_ns - self.clock()) / 1e9
      if not waiting:
        self._wake.wait()
      elif delay > 0:
        self._wake.wait(min(delay, 0.5))  # re-read the clock often: it is the runtime's, not wall time
      else:
        self._attempt()


class BackendSelector:
  """"run12" while the Jetson link is ready, else "dsp"; None (no camera decision) while a dropped Jetson is on hold.

  Start on the DSP model unless the Jetson is ready right away. A ready Jetson takes over on the first ready check; a
  Jetson that stops being ready is only given up after hold_ns of not being ready (flap protection). The comma CPU is
  never a backend."""

  def __init__(self, hold_ns: int = JETSON_HOLD_NS):
    self.hold_ns = hold_ns
    self.backend: str | None = None
    self.down_since_ns: int | None = None

  def choose(self, now_ns: int, jetson_ready: bool) -> tuple[str | None, str | None]:
    """(backend to use now, reason if that is a change). A None backend is the hold: no camera decision."""
    if self.backend is None:
      return self._set("run12" if jetson_ready else "dsp", "startup")
    if self.backend == "dsp":
      return self._set("run12", "jetson_ready") if jetson_ready else ("dsp", None)
    if jetson_ready:
      self.down_since_ns = None
      return "run12", None
    if self.down_since_ns is None:
      self.down_since_ns = now_ns
    if now_ns - self.down_since_ns >= self.hold_ns:
      return self._set("dsp", "jetson_not_ready")
    return None, None

  def _set(self, backend: str, reason: str) -> tuple[str, str]:
    self.backend, self.down_since_ns = backend, None
    return backend, reason


class CarryOver:
  """A warning that was active at a backend switch stays asserted until the new backend asserts that side itself or
  CARRY_NS passes. Only sides active at the switch instant are ever carried; nothing else is asserted."""

  def __init__(self, duration_ns: int = CARRY_NS):
    self.duration_ns = duration_ns
    self.sides: dict[str, tuple[int, float]] = {}  # display side -> (assert until mono ns, confidence)

  def start(self, now_ns: int, active: dict[str, tuple[bool, float]]) -> None:
    self.sides = {side: (now_ns + self.duration_ns, confidence)
                  for side, (is_active, confidence) in active.items() if is_active}

  def clear(self) -> None:
    self.sides = {}

  def apply(self, state: WarningState, now_ns: int) -> WarningState:
    if not self.sides:
      return state
    left, right = bool(state.display_left), bool(state.display_right)
    left_confidence, right_confidence = float(state.display_left_confidence), float(state.display_right_confidence)
    for side, (until_ns, confidence) in list(self.sides.items()):
      asserted = left if side == "left" else right
      if asserted or now_ns >= until_ns:
        del self.sides[side]  # the new backend took the side over, or the carry ran out
      elif side == "left":
        left, left_confidence = True, max(left_confidence, confidence)
      else:
        right, right_confidence = True, max(right_confidence, confidence)
    return replace(state, display_left=left, display_right=right, display_left_confidence=left_confidence,
                   display_right_confidence=right_confidence)
