"""Default-off onroad cabin observation; never starts cameras or controls a car."""

from collections.abc import Callable
from dataclasses import dataclass
from functools import lru_cache
import os
from pathlib import Path
import signal
import threading
import time
from typing import Any
import uuid

import numpy as np

from openpilot.common.params import Params
from openpilot.common.realtime import set_core_affinity
from openpilot.common.swaglog import cloudlog
from openpilot.starpilot.feature_runtime import requested as feature_requested
from openpilot.starpilot.speed_limits.vision.observation import clock_pair_ns
from openpilot.starpilot.spot_monitor.backend import BackendSelector, CarryOver, DspLoader, JetsonWatch
from openpilot.starpilot.spot_monitor.inference import DEFAULT_MODEL_PATH, VASMInference
from openpilot.starpilot.spot_monitor.jetson_link import JETSON_INTERVAL_NS
from openpilot.starpilot.spot_monitor.policy import Annotation, WarningPolicy, WarningState, crop_for_side
from openpilot.starpilot.spot_monitor.preferences import SavedPreferences, read_preferences
from openpilot.starpilot.spot_monitor.radar_pass_hold import RadarPassHold
from openpilot.starpilot.spot_monitor.run12 import inference as run12_inference
from openpilot.starpilot.spot_monitor.run12.policy import WarningPolicy as Run12Policy
from openpilot.starpilot.vision_cpu import LITTLE_CORES, VASM_WITH_VISION


TICK_SECONDS = 0.05
SETTINGS_REFRESH_NS = 2_000_000_000
SOURCE_TTL_NS = 500_000_000
DEVICE_TTL_NS = 1_500_000_000  # hardwared publishes at 2 Hz; allow one missed sample.
RESUME_SKEW_NS = 5_000_000
DSP_THRESHOLD = 0.85  # ATM's tune-selected trigger; release is half of it
BASE_INTERVAL_NS = 100_000_000  # 10 Hz
START_SLACK_NS = 10_000_000  # the loop's 50 ms tick lands a little early or late; still one inference per interval
FRAME_RETRY_SECONDS = 0.005  # due for a frame the camera has not delivered yet: look again soon, not a whole tick later
BACKOFF_START_NS = SOURCE_TTL_NS * 4 // 5
MAX_BACKOFF_FACTOR = 4
MODEL_RETRY_NS = 5_000_000_000
JETSON_RETRY_NS = 30_000_000_000  # run12's asset or OpenCV missing is not going to fix itself in seconds
DIAGNOSTIC_INTERVAL_NS = 30_000_000_000
HEALTH_INTERVAL_NS = 60_000_000_000
MAX_BUFFER_BYTES = 32 * 1024 * 1024


def _post_completion_interval_ns(base_interval_ns: int, inference_duration_ns: int) -> int:
  """Keep healthy cadence; increase the wait from 1x at 400 ms to 4x at 500 ms."""
  ramp_ns = SOURCE_TTL_NS - BACKOFF_START_NS
  slowdown_ns = min(max(inference_duration_ns - BACKOFF_START_NS, 0), ramp_ns)
  return base_interval_ns + base_interval_ns * (MAX_BACKOFF_FACTOR - 1) * slowdown_ns // ramp_ns


@dataclass(frozen=True)
class Observation:
  session: str
  sequence: int
  status: str
  settings_fingerprint: str
  model_sha256: str
  observed_mono_ns: int
  observed_boot_ns: int
  camera_eof_boot_ns: int
  frame_id: int
  side: str
  display_left: bool
  display_right: bool
  display_left_confidence: float
  display_right_confidence: float
  left_frame_id: int
  right_frame_id: int
  left_eof_boot_ns: int
  right_eof_boot_ns: int
  left_source_mono_ns: int
  right_source_mono_ns: int


@dataclass(frozen=True)
class CabinFrame:
  """A received cabin VisionBuf's validated layout; its pixels stay in the buffer until copied."""
  y: np.ndarray
  uv: np.ndarray
  eof_boot_ns: int
  frame_id: int

  @property
  def width(self) -> int:
    return self.y.shape[1]

  @property
  def height(self) -> int:
    return self.y.shape[0]


class InvalidCabinFrame(ValueError):
  """A received cabin buffer whose layout or timestamps cannot be used."""


def receive_cabin(client: Any) -> CabinFrame | None:
  """The next cabin frame's metadata and plane views, or None when there is no new one; nothing is copied yet.

  InvalidCabinFrame: a buffer arrived but cannot be used."""
  buffer = client.recv(0)
  if buffer is None:
    return None
  try:
    width, height = int(client.width), int(client.height)
    stride, uv_offset = int(client.stride), int(client.uv_offset)
    eof_boot_ns, frame_id = int(client.timestamp_eof), int(client.frame_id)
    if (width < 32 or height < 32 or width > 8192 or height > 8192 or width % 2 or height % 2 or
        stride < width or stride > 16384 or stride % 2 or uv_offset < stride * height or uv_offset % stride or
        uv_offset + stride * (height // 2) > MAX_BUFFER_BYTES or eof_boot_ns <= 0 or frame_id < 0):
      raise InvalidCabinFrame("cabin frame layout")
    raw = np.frombuffer(buffer.data, dtype=np.uint8)
    required = uv_offset + stride * (height // 2)
    if raw.size < required or raw.size > MAX_BUFFER_BYTES:
      raise InvalidCabinFrame("cabin frame size")
    y = raw[:stride * height].reshape((height, stride))[:, :width]
    uv = raw[uv_offset:required].reshape((height // 2, stride))[:, :width]
    return CabinFrame(y, uv, eof_boot_ns, frame_id)
  except InvalidCabinFrame:
    raise
  except (AttributeError, TypeError, ValueError, OverflowError) as error:
    raise InvalidCabinFrame(str(error)) from error
  finally:
    del buffer


def copy_cabin_nv12(client: Any) -> tuple[np.ndarray, int, int] | None:
  """Copy the complete visible NV12 planes before releasing the VisionBuf."""
  try:
    frame = receive_cabin(client)
  except InvalidCabinFrame:
    return None
  if frame is None:
    return None
  return np.concatenate((frame.y, frame.uv), axis=0), frame.eof_boot_ns, frame.frame_id


@lru_cache(maxsize=8)
def capture_regions(annotation: Annotation, width: int, height: int) -> tuple[tuple[str, int, int, int, int], ...]:
  """(side, x, y, width, height) of each configured side's crop: only changes with the annotation or the camera."""
  regions = []
  for side in annotation.configured_sides:
    if (crop := crop_for_side(annotation, side, width, height)) is not None:
      regions.append((side, crop.x, crop.y, crop.width, crop.height))
  return tuple(regions)


def copy_cabin_crops(frame: CabinFrame, regions, buffers: dict[str, np.ndarray]) -> dict[str, np.ndarray]:
  """Each crop straight into its own reused packed NV12 buffer (Y rows over UV rows), the layout inference reads."""
  crops = {}
  for side, x, y, w, h in regions:
    out = buffers.get(side)
    if out is None or out.shape != (h * 3 // 2, w):
      out = buffers[side] = np.empty((h * 3 // 2, w), dtype=np.uint8)
    out[:h] = frame.y[y:y + h, x:x + w]
    out[h:] = frame.uv[y // 2:(y + h) // 2, x:x + w]
    crops[side] = out
  return crops


def publish_observation(pm: Any, observation: Observation) -> None:
  """Send the historical slot-10 compatible observation; never curvature."""
  from openpilot.cereal import messaging

  valid = observation.status == "valid" and observation.sequence > 0
  event = messaging.new_message("spotMonitorState", valid=valid)
  event.logMonoTime = observation.observed_mono_ns
  wire = event.spotMonitorState.init("observation")
  wire.version = 1
  wire.producerSessionId = observation.session
  wire.sequence = observation.sequence
  wire.modelSha256 = observation.model_sha256
  wire.settingsFingerprint = observation.settings_fingerprint
  wire.observedMonoTime = observation.observed_mono_ns
  wire.observedBootTime = observation.observed_boot_ns
  wire.sourceFrameId = observation.frame_id
  wire.sourceFrameEofBootTime = observation.camera_eof_boot_ns
  wire.validUntilBootTime = observation.camera_eof_boot_ns + SOURCE_TTL_NS if valid else 0
  # Camera-left appears on display-right; opposite-side frames must not renew its expiry.
  for display, camera in (("left", "right"), ("right", "left")):
    side = getattr(wire, display)
    frame_id = getattr(observation, f"{camera}_frame_id")
    eof_ns = getattr(observation, f"{camera}_eof_boot_ns")
    source_mono_ns = getattr(observation, f"{camera}_source_mono_ns")
    warning = bool(getattr(observation, f"display_{display}")) if valid else False
    side.status = "warning" if warning else "clear" if valid and eof_ns > 0 and \
                  observation.observed_boot_ns - eof_ns <= 3_000_000_000 else "unknown"
    side.warning = warning
    side.confidence = float(getattr(observation, f"display_{display}_confidence")) if side.status != "unknown" else 0.0
    side.sourceFrameId = frame_id
    side.sourceFrameEofBootTime = eof_ns
    side.sourceObservedMonoTime = source_mono_ns
    side.validUntilBootTime = eof_ns + 3_000_000_000 if eof_ns > 0 else 0
  pm.send("spotMonitorState", event)


def cabin_client_factory(client_type: Any, stream_type: Any) -> Any:
  """Attach only to camerad's existing cabin stream; no camera startup."""
  return client_type("camerad", stream_type.VISION_STREAM_CABIN, True)


def default_jetson_factory() -> "run12_inference.Run12Jetson | None":
  """run12 on the Jetson: its asset's identity verified and the link bound to it, or None if that is not possible."""
  scorer = run12_inference.Run12Jetson(run12_inference.DEFAULT_MODEL_PATH)
  if scorer.load():
    return scorer
  cloudlog.warning("V-ASM run12 (Jetson) unavailable: %s", scorer.last_error)
  return None


class VASMRuntime:
  """One V-ASM producer with an automatic backend: run12 on the Jetson while its link is ready, else the DSP model.

  The comma CPU never runs a V-ASM model. Each backend has its own warning policy; one RadarPassHold serves both."""

  def __init__(self, params: Params, messages: Any, client_factory: Callable[[], Any], emit: Callable[[Observation], None],
               *, model_path: Path | None = None, mono_clock: Callable[[], int] = time.monotonic_ns,
               pair_clock: Callable[[], tuple[int, int] | None] = clock_pair_ns,
               model_factory: Callable[[Path], VASMInference] = VASMInference,
               jetson_factory: Callable[[], Any] = default_jetson_factory, dsp_threaded: bool = True):
    self.params, self.messages = params, messages
    self.client_factory, self.emit = client_factory, emit
    self.model_path = model_path  # the DSP model; run12's asset is the Jetson scorer's own
    self.mono_clock, self.pair_clock, self.model_factory = mono_clock, pair_clock, model_factory
    self.jetson_factory = jetson_factory
    self.jetson: Any = None  # run12 Jetson scorer (ready/poll/infer_nv12/loaded_sha256), once built
    self.jetson_retry_ns = 0
    self.loader = DspLoader(model_factory, model_path, clock=mono_clock, threaded=dsp_threaded)
    self._reported_load_failures = 0
    self.selector = BackendSelector()
    self.jetson_watch = JetsonWatch()  # ready-but-silent counts as not ready; return to run12 after a silent spell
    self.carry = CarryOver()
    self.camera_display: tuple[bool, bool, float, float] | None = None  # the last published camera-only verdict
    self.session = uuid.uuid4().hex
    self.sequence = 0
    self.saved = SavedPreferences(None, True, True)
    self.settings_read_ns = -SETTINGS_REFRESH_NS
    self.inference_cores = LITTLE_CORES
    self.model: VASMInference | None = None
    self.policy = WarningPolicy()  # DSP: ATM's trigger/release
    self.run12_policy = Run12Policy()  # run12: the saved confidence and delay
    self.radar_pass_hold = RadarPassHold()  # D-118/D-121, toggle VASMRadarAssist; both backends (see tick())
    self.next_side = "left"  # run12 checks one side per inference
    self.client = None
    self.last_pair_offset_ns: int | None = None
    self.last_frame_id = -1
    self.last_eof_boot_ns = 0
    self.camera_after_boot_ns = 0
    self.last_processed_ns = 0
    self.last_started_ns = 0
    self.last_inference_duration_ns = 0
    self.waiting_for_frame = False
    self.waiting_since_ns = 0
    self._health_sequence, self._health_ns = 0, 0  # results since the last minute summary
    self._crops: dict[str, np.ndarray] = {}
    self.last_side_mono_ns = {"left": 0, "right": 0}
    self.policy_side_ns = {"left": 0, "right": 0}  # per-backend policy timing (dt); reset at a switch
    self.side_frame_id = {"left": 0, "right": 0}
    self.side_eof_boot_ns = {"left": 0, "right": 0}
    self.status = "disabled"
    self.last_diagnostic_ns: int | None = None

  @property
  def backend(self) -> str | None:
    """"dsp" or "run12"; None until the first active tick has chosen."""
    return self.selector.backend

  def _diagnostic(self, now_ns: int, status: str, reason: str, **details) -> bool:
    # One shared budget also bounds noisy fail/recover cycles. Successful
    # inference gets only a minute summary; observations already carry scores.
    interval = HEALTH_INTERVAL_NS if status == "valid" else DIAGNOSTIC_INTERVAL_NS
    if self.last_diagnostic_ns is not None and 0 <= now_ns - self.last_diagnostic_ns < interval:
      return False
    self.last_diagnostic_ns = now_ns
    cloudlog.event("vasm.status", status=status, reason=reason,
                   settings_fingerprint=self.saved.fingerprint, cores=list(self.inference_cores), **details)
    return True

  def _reset(self, status: str, now_ns: int, *, reason: str = "", keep_pass_hold: bool = False, **details) -> None:
    if reason:
      self._diagnostic(now_ns, status, reason, **details)
    changed = status != self.status or self.last_frame_id >= 0
    if changed and (self.last_frame_id >= 0 or self.client is not None):
      pair = self.pair_clock()
      if pair is not None:
        self.camera_after_boot_ns = max(self.camera_after_boot_ns, pair[1])
    self.policy.reset()
    self.run12_policy.reset()
    self.carry.clear()
    self.camera_display = None
    # A dropped/duplicate frame keeps a running pass hold, and so does having no camera decision while the backend
    # is held or loading; losing drive authority or the settings does not.
    if status != "stale" and not keep_pass_hold:
      self.radar_pass_hold.reset()
    self.client = None
    self.session = uuid.uuid4().hex if changed else self.session
    if changed:
      self.sequence = 0
      self._health_sequence, self._health_ns = 0, 0
    self.last_pair_offset_ns = None
    self.last_frame_id = -1
    self.waiting_for_frame = False
    self.waiting_since_ns = 0
    self.last_eof_boot_ns = 0
    self.last_processed_ns = 0
    self.last_inference_duration_ns = 0
    self.last_side_mono_ns = {"left": 0, "right": 0}
    self.policy_side_ns = {"left": 0, "right": 0}  # per-backend policy timing (dt); reset at a switch
    self.side_frame_id = {"left": 0, "right": 0}
    self.side_eof_boot_ns = {"left": 0, "right": 0}
    self.status = status
    if changed:
      self.emit(self._observation(status, now_ns, 0, 0, 0, ""))

  def _observation(self, status: str, now_ns: int, boot_ns: int, eof_boot_ns: int, frame_id: int, side: str,
                   state: WarningState | None = None) -> Observation:
    source = self.jetson if self.backend == "run12" else self.model
    return Observation(self.session, self.sequence, status, self.saved.fingerprint,
                       getattr(source, "loaded_sha256", None) or "", now_ns, boot_ns, eof_boot_ns, frame_id, side,
                       bool(state.display_left) if state else False, bool(state.display_right) if state else False,
                       float(state.display_left_confidence) if state else 0.0,
                       float(state.display_right_confidence) if state else 0.0,
                       self.side_frame_id["left"], self.side_frame_id["right"],
                       self.side_eof_boot_ns["left"], self.side_eof_boot_ns["right"],
                       self.last_side_mono_ns["left"], self.last_side_mono_ns["right"])

  def _fresh_authority(self, now_ns: int) -> bool:
    from opendbc.car.structs import car

    sm = self.messages
    for name in ("deviceState", "carState"):
      ttl_ns = DEVICE_TTL_NS if name == "deviceState" else SOURCE_TTL_NS
      stamp = int(sm.logMonoTime[name])
      receipt = int(float(sm.recv_time[name]) * 1e9)
      if (not sm.seen[name] or not sm.alive[name] or not sm.valid[name] or
          not 0 < stamp <= now_ns or not 0 < receipt <= now_ns or
          now_ns - stamp > ttl_ns or now_ns - receipt > ttl_ns):
        return False
    return (bool(sm["deviceState"].started) and bool(sm["carState"].canValid) and
            sm["carState"].gearShifter == car.CarState.GearShifter.drive)

  def _settings_current(self) -> bool:
    current = read_preferences(self.params)
    return (current.readable and current.valid and current.raw is not None and
            current.raw == self.saved.raw and current.preferences.enabled)

  def _refresh_settings(self, now_ns: int) -> None:
    if now_ns - self.settings_read_ns < SETTINGS_REFRESH_NS:
      return
    self.settings_read_ns = now_ns
    self.inference_cores = VASM_WITH_VISION if (feature_requested(self.params, "vision") or feature_requested(self.params, "vision_stop")) else LITTLE_CORES
    try:
      set_core_affinity(list(self.inference_cores))
    except OSError:
      pass
    self.radar_pass_hold.refresh(self.params)
    saved = read_preferences(self.params)
    if saved != self.saved:
      self.saved = saved  # the loaded DSP model does not depend on the settings and stays loaded
      self._reset("disabled", now_ns)

  def tick(self) -> Observation | None:
    self.waiting_for_frame = False  # set again only when a due tick finds no new camera frame
    self.messages.update(0)
    now_ns = self.mono_clock()
    self._refresh_settings(now_ns)
    active = (self.saved.readable and self.saved.valid and
              self.saved.preferences.enabled and self.saved.preferences.annotation is not None and self.model_path is not None)
    if not active:
      self._reset("disabled", now_ns, reason="settings_or_model_path",
                  readable=self.saved.readable, valid=self.saved.valid, enabled=self.saved.preferences.enabled,
                  configured=self.saved.preferences.annotation is not None, model_path=str(self.model_path))
      return None
    try:
      self._prepare_backends(now_ns)
      if not self._fresh_authority(now_ns):
        self._reset("unavailable", now_ns, reason="vehicle_or_device_state",
                    started=bool(self.messages["deviceState"].started),
                    can_valid=bool(self.messages["carState"].canValid), gear=str(self.messages["carState"].gearShifter),
                    car_age_ms=(now_ns - self.messages.logMonoTime["carState"]) / 1e6,
                    device_age_ms=(now_ns - self.messages.logMonoTime["deviceState"]) / 1e6)
        return None
      # PASS HOLD hook 1/2 (radar_pass_hold.py): advance the radar hold every tick (also while no inference is due or no
      # camera decision exists), fed the camera's own car-frame verdict (camera-left is the car's right). Inert without
      # VASMRadarAssist or radar leadLeft/leadRight. The same hold serves both backends.
      policy = self.run12_policy if self.backend == "run12" else self.policy
      self.radar_pass_hold.step(self.messages, now_ns / 1e9,
                                {"left": policy.active["right"], "right": policy.active["left"]})
      backend = self._choose_backend(now_ns)
      if backend is None:  # the Jetson dropped out: no camera decision (and never a CPU inference) until the hold ends
        self._reset("unavailable", now_ns, keep_pass_hold=True)
        return None
      if backend == "dsp" and self.model is None:  # still loading, or backing off after a failed load
        self._reset("unavailable", now_ns, keep_pass_hold=True)
        return None
      if self.client is None:
        self.client = self.client_factory()
      if not self.client.is_connected():
        self._reset("unavailable", now_ns, reason="camera_disconnected")
        self.client = self.client_factory()
        self.client.connect(False)
        return None
      # One inference per camera frame, start to start; a slow one (past BACKOFF_START_NS) also waits after it ends.
      base_interval_ns = BASE_INTERVAL_NS if backend == "dsp" else JETSON_INTERVAL_NS
      interval_ns = _post_completion_interval_ns(base_interval_ns, self.last_inference_duration_ns)
      if self.last_started_ns and now_ns - self.last_started_ns < base_interval_ns - START_SLACK_NS:
        return None
      if interval_ns > base_interval_ns and self.last_processed_ns and now_ns - self.last_processed_ns < interval_ns:
        return None
      try:
        frame = receive_cabin(self.client)
      except InvalidCabinFrame:
        self._diagnostic(now_ns, "unavailable", "camera_frame_missing_or_invalid")
        return None
      if frame is None:
        # Due before the camera's next frame: look again soon. Only a camera silent past the TTL is reported, so
        # these routine waits do not use up the shared diagnostic budget.
        self.waiting_for_frame = True
        self.waiting_since_ns = self.waiting_since_ns or now_ns
        if now_ns - self.waiting_since_ns > SOURCE_TTL_NS:
          self._diagnostic(now_ns, "unavailable", "camera_frame_missing_or_invalid")
        return None
      self.waiting_since_ns = 0
      eof_boot_ns, frame_id = frame.eof_boot_ns, frame.frame_id
      pair = self.pair_clock()
      if pair is None:
        self._reset("stale", now_ns, reason="clock_pair")
        return None
      offset_ns = pair[1] - pair[0]
      if (self.last_pair_offset_ns is not None and abs(offset_ns - self.last_pair_offset_ns) > RESUME_SKEW_NS or
          eof_boot_ns <= max(self.last_eof_boot_ns, self.camera_after_boot_ns) or frame_id <= self.last_frame_id or
          not 0 <= pair[1] - eof_boot_ns <= SOURCE_TTL_NS):
        self._reset("stale", now_ns, reason="camera_timestamp",
                    frame_id=frame_id, previous_frame_id=self.last_frame_id,
                    frame_age_ms=(pair[1] - eof_boot_ns) / 1e6,
                    clock_offset_changed=self.last_pair_offset_ns is not None and
                    abs(offset_ns - self.last_pair_offset_ns) > RESUME_SKEW_NS)
        return None
      self.last_pair_offset_ns = offset_ns
      self.last_eof_boot_ns, self.last_frame_id = eof_boot_ns, frame_id
      self.last_started_ns = now_ns
      annotation = self.saved.preferences.annotation
      width, height = frame.width, frame.height
      sides = annotation.configured_sides
      source_mono_ns = eof_boot_ns - offset_ns
      if backend == "dsp":
        side = sides[0]  # Event discriminator; each side retains its own source fields.
        # Fresh and due: copy just the crops, then release the camera buffer before the DSP runs.
        crops = copy_cabin_crops(frame, capture_regions(annotation, width, height), self._crops)
        del frame
        inference_started_ns = self.mono_clock()
        scores = self.model.infer_crops(crops, width=width, height=height, annotation=annotation)
        failed = scores is None
      else:
        side = self.next_side if self.next_side in sides else sides[0]  # run12 checks one side per inference
        image = np.concatenate((frame.y, frame.uv), axis=0)
        del frame
        previous_side_ns = self.policy_side_ns[side]
        dt = (source_mono_ns - previous_side_ns) / 1e9 if previous_side_ns else interval_ns / 1e9
        inference_started_ns = self.mono_clock()
        score = self.jetson.infer_nv12(image, width=width, height=height, annotation=annotation, side=side)
        failed = score is None
      inference_duration_ns = self.mono_clock() - inference_started_ns
      if failed and backend == "dsp":
        self._diagnostic(self.mono_clock(), "stale", "inference", detail=self.model.last_error, side=side)
        self.model.close()
        self.model = None
        self.loader.dropped()
        self._reset("stale", now_ns)
        return None
      if failed:
        self.jetson_watch.note_failure()
        # The Jetson did not answer (timeout, busy, yielding): no decision from this frame. Never a local inference;
        # the hold/switch rule in _choose_backend decides what a Jetson that stays away means.
        self._diagnostic(self.mono_clock(), "stale", "jetson_no_answer", detail=getattr(self.jetson, "last_error", ""),
                         side=side)
        return None
      if backend == "run12":
        self.jetson_watch.note_score(now_ns)
      self.messages.update(0)
      saved_current = self._settings_current()
      after = self.pair_clock()
      if (after is None or inference_duration_ns < 0 or abs((after[1] - after[0]) - offset_ns) > RESUME_SKEW_NS or
          after[1] < eof_boot_ns):
        self._reset("stale", self.mono_clock(), reason="clock_changed_after_inference")
        return None
      if not saved_current or not self._fresh_authority(after[0]):
        self._reset("unavailable", after[0], reason="state_or_settings_after_inference", settings_current=saved_current)
        return None
      self.last_processed_ns = after[0]
      self.last_inference_duration_ns = inference_duration_ns
      if backend == "run12":
        self.next_side = sides[(sides.index(side) + 1) % len(sides)]
      if after[1] - eof_boot_ns > SOURCE_TTL_NS:
        self._diagnostic(after[0], "stale", "camera_expired_after_inference",
                         frame_age_ms=(after[1] - eof_boot_ns) / 1e6,
                         inference_ms=(after[0] - pair[0]) / 1e6)
        self.status = "stale"
        self.sequence += 1
        self.emit(self._observation("stale", after[0], after[1], eof_boot_ns, frame_id, side))
        return None
      if backend == "dsp":
        # The saved warning delay (smooth_seconds) is honored; the saved confidence is run12's (0.90, tuned on its
        # scores) and is ignored: the DSP model's probabilities are not on that scale, so the trigger stays at ATM's
        # 0.85 (released below 0.425). Rebuilt only when the delay changes.
        delay = self.saved.preferences.smooth_seconds
        if self.policy.smooth_seconds != delay:
          self.policy = WarningPolicy(threshold=DSP_THRESHOLD, smooth_seconds=delay)
        if set(scores) != set(sides):
          raise ValueError("Incomplete DSP side scores")
        for camera_side in sides:
          camera_score = scores[camera_side]
          previous_side_ns = self.policy_side_ns[camera_side]
          dt = (source_mono_ns - previous_side_ns) / 1e9 if previous_side_ns else 0.05
          self.policy.update(camera_side, [1.0 - camera_score, camera_score], now=source_mono_ns / 1e9, dt=dt)
          self.last_side_mono_ns[camera_side] = self.policy_side_ns[camera_side] = source_mono_ns
          self.side_frame_id[camera_side], self.side_eof_boot_ns[camera_side] = frame_id, eof_boot_ns
        state = self.policy.state(source_mono_ns / 1e9)
      else:
        if self.run12_policy.threshold != self.saved.preferences.confidence or \
           self.run12_policy.smooth_seconds != self.saved.preferences.smooth_seconds:
          self.run12_policy = Run12Policy(threshold=self.saved.preferences.confidence,
                                          smooth_seconds=self.saved.preferences.smooth_seconds)
        self.run12_policy.update(side, [1.0 - score, score, 0.0], now=source_mono_ns / 1e9, dt=dt)
        self.last_side_mono_ns[side] = self.policy_side_ns[side] = source_mono_ns
        self.side_frame_id[side], self.side_eof_boot_ns[side] = frame_id, eof_boot_ns
        state = self.run12_policy.state(source_mono_ns / 1e9)
      self.camera_display = (bool(state.display_left), bool(state.display_right),
                             float(state.display_left_confidence), float(state.display_right_confidence))
      state = self.carry.apply(state, after[0])
      # PASS HOLD hook 2/2: OR the radar holds into the published sides (adds "occupied" only; cadence stays camera's).
      state = self.radar_pass_hold.apply(state)
      self.status = "valid"
      self.sequence += 1
      observation = self._observation("valid", after[0], after[1], eof_boot_ns, frame_id, side, state)
      self.emit(observation)
      results_per_s = ((self.sequence - self._health_sequence) / ((after[0] - self._health_ns) / 1e9)
                       if self._health_ns and after[0] > self._health_ns else None)
      if self._diagnostic(after[0], "valid", "inference_ok", frame_id=frame_id, results_per_s=results_per_s,
                          frame_age_ms=(after[1] - eof_boot_ns) / 1e6, inference_ms=(after[0] - pair[0]) / 1e6,
                          interval_ms=interval_ns / 1e6, left_confidence=state.display_left_confidence,
                          right_confidence=state.display_right_confidence,
                          backend="snpe_dsp" if backend == "dsp" else "jetson_run12",
                          batch=2 if backend == "dsp" else 1):
        self._health_sequence, self._health_ns = self.sequence, after[0]
      return observation
    except Exception as error:
      self._reset("unavailable", now_ns, reason="exception", detail=str(error), error=True)
      return None

  def _prepare_backends(self, now_ns: int) -> None:
    """Keep both backends coming up in the background whichever one is active, so a switch is instant."""
    if self.model is None:
      self.loader.want()
      self.model = self.loader.take()
      if self.model is None and self.loader.failures != self._reported_load_failures:
        self._reported_load_failures = self.loader.failures
        self._diagnostic(now_ns, "unavailable", "model_load", detail=self.loader.last_error)
    if self.jetson is None and now_ns >= self.jetson_retry_ns:
      self.jetson_retry_ns = now_ns + JETSON_RETRY_NS
      self.jetson = self.jetson_factory()
    if self.jetson is not None:
      self.jetson.poll()  # the link only opens (and learns the Jetson's hello) when something polls or asks it

  def _choose_backend(self, now_ns: int) -> str | None:
    previous = self.selector.backend
    up = self.jetson is not None and self.jetson_watch.usable(now_ns, bool(self.jetson.ready()), previous)
    backend, changed = self.selector.choose(now_ns, up)
    if changed is not None:
      self._switch(previous, backend, now_ns, changed)
    return backend

  def _switch(self, previous: str | None, backend: str, now_ns: int, reason: str) -> None:
    """Make backend the active one: its policy starts clean, and a warning that was active at this instant stays
    asserted (carry) until the new backend asserts that side itself or CARRY_NS passes. Nothing else is asserted."""
    if backend == "run12":
      self.jetson_watch.note_selected(now_ns)
    shown = self.camera_display
    self.carry.clear()
    if previous is not None and self.status == "valid" and shown is not None:
      self.carry.start(now_ns, {"left": (shown[0], shown[2]), "right": (shown[1], shown[3])})
    if previous is not None:  # the first choice is not a switch: its policy is already clean
      (self.run12_policy if backend == "run12" else self.policy).reset()
    self.camera_display = None
    # The new backend's own cadence and per-side policy timing; the session, sequence, last frame and per-side source
    # stamps (frame id, EOF, observed time) carry on, so readers see one continuous stream and a side the new backend
    # has not inferred yet still publishes a valid source (observation.py rejects observed=0 with eof>0).
    self.last_started_ns = self.last_processed_ns = self.last_inference_duration_ns = 0
    self.policy_side_ns = {"left": 0, "right": 0}
    cloudlog.event("vasm.backend", backend=backend, previous=previous, reason=reason, carried=sorted(self.carry.sides))

  def close(self) -> None:
    self._reset("disabled", self.mono_clock())
    self.loader.close()  # also closes a load that finishes after this
    if self.model is not None:
      self.model.close()
      self.model = None
    for socket in getattr(self.messages, "sock", {}).values():
      close = getattr(socket, "close", None)
      if close is not None:
        close()


def _vision_slc(stop: threading.Event) -> None:
  """The speed-limit sign reader shares this process (and its numpy/cv2) instead of running its own.
  If it dies, V-ASM keeps going; the reader stays off until the next drive, as when it was its own process."""
  try:
    from openpilot.starpilot.speed_limits.vision import producer
    if not (hasattr(producer, "run") and hasattr(producer, "saved_car_wanted")):
      # ATM's speed_limits/vision runs the sign reader on its own; the in-process reader stays dormant (Jetson path).
      cloudlog.info("vision SLC in-process reader dormant: producer has no run/saved_car_wanted")
      return
    producer.run(stop, producer.saved_car_wanted(Params()))
  except Exception:
    cloudlog.exception("vision SLC thread stopped")


def main() -> None:
  # The backend is automatic (SpotMonitorRun12 is ignored): run12 on the Jetson while its link is ready, else ATM's DSP
  # model (vasm.dlc via SNPE); never a model on the comma CPU. See VASMRuntime.
  os.nice(max(0, 10 - os.getpriority(os.PRIO_PROCESS, 0)))
  from openpilot.cereal import messaging
  from openpilot.cereal.visionipc import VisionStreamType
  from msgq.visionipc import VisionIpcClient

  stop = threading.Event()
  previous = {number: signal.getsignal(number) for number in (signal.SIGINT, signal.SIGTERM)}
  for number in previous:
    signal.signal(number, lambda _signal, _frame: stop.set())
  path = os.getenv("STARPILOT_VASM_MODEL_PATH", str(DEFAULT_MODEL_PATH))
  model_path = Path(path) if path and Path(path).is_absolute() else None
  messages = messaging.SubMaster(
    ["deviceState", "carState", "starpilotRadarState", "xcpRadar"],  # the last two feed the radar pass hold
    ignore_alive=["xcpRadar"],
    ignore_avg_freq=["xcpRadar"],
    ignore_valid=["xcpRadar"],
  )
  pm = messaging.PubMaster(["spotMonitorState"])
  runtime = VASMRuntime(Params(), messages,
                        lambda: cabin_client_factory(VisionIpcClient, VisionStreamType),
                        lambda observation: publish_observation(pm, observation), model_path=model_path)
  threading.Thread(target=_vision_slc, args=(stop,), name="vision_slc", daemon=True).start()
  try:
    while not stop.is_set():
      started = time.monotonic()
      runtime.tick()
      wait = FRAME_RETRY_SECONDS if runtime.waiting_for_frame else TICK_SECONDS - (time.monotonic() - started)
      stop.wait(max(0.0, wait))
  finally:
    runtime.close()
    for number, handler in previous.items():
      signal.signal(number, handler)


if __name__ == "__main__":
  main()
