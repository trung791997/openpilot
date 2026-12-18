"""run12 V-ASM scoring, on the Jetson only.

The comma never runs a V-ASM network on its CPU: this module has no network, no OpenCV DNN and no ONNX runtime.
It verifies the exact run12 asset's identity (the Jetson serves the same bytes; its hello carries the sha256 prefix),
prepares the masked 352x352 RGB crop with plain OpenCV image ops, and asks the Jetson (jetson_link.JetsonLink) for the
scores. No answer means no score (None); the caller decides what that means, and it is never a local inference."""

import hashlib
import os
from pathlib import Path
import stat

import numpy as np

from openpilot.starpilot.spot_monitor.run12.policy import (
  Annotation, MODEL_INPUT_SIZE, class_one_confidence, crop_for_side, polygon_pixels,
)


# Frozen tri-class artifact. Embedded metadata names class 1 as 1_car and
# states AGPL-3.0/Ultralytics; the bundled bytes must match this identity.
MODEL_SIZE_BYTES = 6_166_229
MODEL_SHA256 = "5d20cdbb457ba18db51a537ee2e305bbe442264b1613956068d473e35d15900d"
# Owner fine-tune "run12" (3-seed soup, radar-timed labels, 2026-10-14; ported from iq-nav-on-pr10 6eaab47739).
# Same tri-class contract as the stock asset: input images [1,3,352,352] float32 RGB/255, output [1,3] with
# class 1 = car (checked with onnxruntime 2026-10-21). No metadata is embedded in this export.
FT_MODEL_SIZE_BYTES = 6_151_161
FT_MODEL_SHA256 = "cf2f2c83b12bae5672e94af8109051f9f03ea9a131157a407c00c332db0eeff1"
_ASSETS = Path(__file__).resolve().parents[4] / "starpilot/assets/vision_models"
STOCK_MODEL_PATH = _ASSETS / "v_asm_model.onnx"
FT_MODEL_PATH = _ASSETS / "v_asm_model_ft.onnx"


def known_models() -> dict[str, int]:
  """Exact sha256 -> size of every admitted V-ASM asset (read at call time so tests can pin a fixture)."""
  return {MODEL_SHA256: MODEL_SIZE_BYTES, FT_MODEL_SHA256: FT_MODEL_SIZE_BYTES}


def default_model_path() -> Path:
  """Prefer the run12 fine-tune when it is installed; otherwise the stock asset."""
  return FT_MODEL_PATH if FT_MODEL_PATH.is_file() else STOCK_MODEL_PATH


DEFAULT_MODEL_PATH = default_model_path()


def _verified_model_bytes(path: Path) -> tuple[bytes, str]:
  models = known_models()
  fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
  with os.fdopen(fd, "rb") as source:
    info = os.fstat(fd)
    if not stat.S_ISREG(info.st_mode) or info.st_size not in models.values():
      raise ValueError("Unsupported V-ASM model size or file type")
    raw = source.read(info.st_size + 1)
    digest = hashlib.sha256(raw).hexdigest()
    if models.get(digest) != len(raw) or len(raw) != info.st_size:
      raise ValueError("V-ASM model hash changed")
    return raw, digest


def prepare_nv12(frame: np.ndarray, *, width: int, height: int, annotation: Annotation, side: str, cv2_module) -> np.ndarray:
  """The side's masked, letterboxed 352x352x3 uint8 RGB crop: exactly what the Jetson's request carries."""
  crop = crop_for_side(annotation, side, width, height)
  if crop is None or type(frame) is not np.ndarray or frame.dtype != np.uint8 or frame.ndim != 2 or \
     frame.shape[0] != height * 3 // 2 or frame.shape[1] < width:
    raise ValueError("Unsupported NV12 frame or unconfigured polygon")
  x, y, w, h = crop.x, crop.y, crop.width, crop.height
  nv12 = np.vstack((frame[y:y + h, x:x + w],
                    frame[height + y // 2:height + (y + h) // 2, x:x + w]))
  rgb = cv2_module.cvtColor(nv12, cv2_module.COLOR_YUV2RGB_NV12)
  if rgb.shape != (h, w, 3) or rgb.dtype != np.uint8:
    raise ValueError("Invalid RGB crop")
  mask = np.zeros((h, w), dtype=np.uint8)
  points = np.array([(px - x, py - y) for px, py in polygon_pixels(annotation, side, width, height)], dtype=np.int32)
  cv2_module.fillPoly(mask, [points], 255)
  rgb = cv2_module.bitwise_and(rgb, rgb, mask=mask)
  resized = cv2_module.resize(rgb, (crop.model_width, crop.model_height), interpolation=cv2_module.INTER_LINEAR)
  if resized.shape != (crop.model_height, crop.model_width, 3) or resized.dtype != np.uint8:
    raise ValueError("Invalid resized crop")
  square = np.zeros((MODEL_INPUT_SIZE, MODEL_INPUT_SIZE, 3), dtype=np.uint8)
  square[crop.pad_top:crop.pad_top + crop.model_height, crop.pad_left:crop.pad_left + crop.model_width] = resized
  return square


class Run12Jetson:
  """run12 on the Jetson over jetson_link. Never builds or runs a network on this device."""

  def __init__(self, model_path: Path, *, cv2_module=None, link_factory=None):
    self.model_path = model_path
    self.cv2 = cv2_module
    self.link_factory = link_factory
    self.link = None
    self.loaded_sha256: str | None = None
    self.last_error = ""

  def load(self) -> bool:
    """Verify the run12 asset's identity and bind the link to it. Reads the bytes only to hash them."""
    self.link = None
    self.loaded_sha256 = None
    try:
      _, digest = _verified_model_bytes(self.model_path)
      if self.cv2 is None:
        import cv2  # image ops only (cvtColor, fillPoly, resize); the dnn module is never touched
        self.cv2 = cv2
      self.cv2.setNumThreads(1)
      factory = self.link_factory
      if factory is None:
        from openpilot.starpilot.spot_monitor.jetson_link import JetsonLink as factory
      self.link = factory(digest)
      self.loaded_sha256 = digest
      self.last_error = ""
      return True
    except Exception as error:
      self.last_error = f"V-ASM run12 unavailable: {error}"
      return False

  def poll(self) -> None:
    """Keep the link opening and reporting even while nothing is being asked of it."""
    if self.link is not None:
      self.link.poll()

  def ready(self) -> bool:
    return self.link is not None and bool(self.link.ready())

  def infer_nv12(self, frame: np.ndarray, *, width: int, height: int, annotation: Annotation, side: str) -> float | None:
    """The side's car confidence from the Jetson, or None (not ready, no answer in time, bad frame or bad scores)."""
    if self.link is None:
      return None
    try:
      crop = prepare_nv12(frame, width=width, height=height, annotation=annotation, side=side, cv2_module=self.cv2)
      remote = self.link.infer(1 if side == "right" else 0, crop)
      if remote is None:
        return None
      scores = np.asarray(remote, dtype=np.float32)
      if scores.shape != (3,) or not np.isfinite(scores).all() or ((scores < 0.0) | (scores > 1.0)).any():
        raise ValueError("Invalid V-ASM class scores")
      return class_one_confidence(scores.tolist())
    except Exception as error:
      self.last_error = f"V-ASM run12 inference unavailable: {error}"
      return None
