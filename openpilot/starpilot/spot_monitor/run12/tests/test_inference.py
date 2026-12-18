"""run12 on the Jetson only: exact-asset identity, the masked crop, and the link's answers; no network anywhere."""

import hashlib
import os
from pathlib import Path

import numpy as np
import pytest

from openpilot.starpilot.spot_monitor.run12 import inference
from openpilot.starpilot.spot_monitor.run12.policy import decode_annotation


class FakeLink:
  def __init__(self, digest):
    self.digest = digest
    self.is_ready = True
    self.answer: list[float] | None = [0.05, 0.95, 0.0]
    self.requests: list[tuple[int, np.ndarray]] = []
    self.polls = 0

  def poll(self):
    self.polls += 1

  def ready(self):
    return self.is_ready

  def infer(self, side, crop):
    self.requests.append((side, crop))
    return self.answer


class FakeCV2:
  COLOR_YUV2RGB_NV12 = 1
  INTER_LINEAR = 2

  def __init__(self):
    self.mask: np.ndarray | None = None
    self.threads = None

  @property
  def dnn(self):
    raise AssertionError("run12 must never touch OpenCV's dnn: no network runs on the comma")

  def setNumThreads(self, count):
    self.threads = count

  def cvtColor(self, nv12, code):
    assert code == self.COLOR_YUV2RGB_NV12
    height = nv12.shape[0] * 2 // 3
    return np.repeat(nv12[:height, :, None], 3, axis=2)

  def fillPoly(self, mask, polygons, value):
    points = polygons[0]
    for y in range(mask.shape[0]):
      for x in range(mask.shape[1]):
        # A strict interior raster is enough to expose the wrapper's mask
        # application without requiring OpenCV in the host test environment.
        inside = False
        for a, b in zip(points, np.roll(points, -1, axis=0), strict=True):
          if (a[1] > y + 0.5) != (b[1] > y + 0.5):
            boundary = a[0] + (y + 0.5 - a[1]) * (b[0] - a[0]) / (b[1] - a[1])
            if x + 0.5 < boundary:
              inside = not inside
        if inside:
          mask[y, x] = value
    self.mask = mask.copy()

  def bitwise_and(self, left, right, *, mask):
    return np.where(mask[:, :, None] != 0, left, 0).astype(np.uint8)

  def resize(self, image, size, *, interpolation):
    assert interpolation == self.INTER_LINEAR
    width, height = size
    ys = (np.arange(height) * image.shape[0] // height).astype(int)
    xs = (np.arange(width) * image.shape[1] // width).astype(int)
    return image[np.ix_(ys, xs)]


@pytest.fixture
def tiny_model(tmp_path: Path, monkeypatch):
  raw = b"small reviewed ONNX fixture"
  monkeypatch.setattr(inference, "MODEL_SIZE_BYTES", len(raw))
  monkeypatch.setattr(inference, "MODEL_SHA256", hashlib.sha256(raw).hexdigest())
  path = tmp_path / "model.onnx"
  path.write_bytes(raw)
  return path


ANNOTATION = decode_annotation(b'{"version":1,"width":32,"height":32,"poly_left":[[4,4],[20,4],[4,20]],"poly_right":[]}')
BOTH = decode_annotation(b'{"version":1,"width":32,"height":32,"poly_left":[[4,4],[20,4],[4,20]],"poly_right":[[10,10],[28,10],[28,28]]}')


def scorer(path, cv2=None, links=None):
  links = [] if links is None else links

  def factory(digest):
    links.append(FakeLink(digest))
    return links[-1]

  return inference.Run12Jetson(path, cv2_module=cv2 or FakeCV2(), link_factory=factory), links


def test_exact_asset_identity_binds_the_link_and_the_crop_goes_to_the_jetson(tiny_model):
  cv2 = FakeCV2()
  model, links = scorer(tiny_model, cv2)
  assert model.load()
  assert cv2.threads == 1
  assert model.loaded_sha256 == inference.MODEL_SHA256 and links[0].digest == inference.MODEL_SHA256
  frame = np.full((48, 32), 128, dtype=np.uint8)
  frame[:32, :] = 255
  assert model.infer_nv12(frame, width=32, height=32, annotation=BOTH, side="left") == pytest.approx(0.95)
  assert model.infer_nv12(frame, width=32, height=32, annotation=BOTH, side="right") == pytest.approx(0.95)
  assert [side for side, _ in links[0].requests] == [0, 1]  # the Jetson's side index: 0 = camera-left
  crop = links[0].requests[0][1]
  assert crop.shape == (352, 352, 3) and crop.dtype == np.uint8  # exactly the request the Jetson expects
  assert cv2.mask is not None and cv2.mask.any()
  assert crop.max() == 255 and crop.min() == 0  # masked pixels are black, the polygon's are not


def test_not_ready_or_no_answer_or_bad_scores_is_no_score_never_a_local_run(tiny_model):
  model, links = scorer(tiny_model)
  assert model.load()
  frame = np.full((48, 32), 128, dtype=np.uint8)
  link = links[0]
  link.answer = None  # not ready, timed out or yielding: the link says so with None
  assert model.infer_nv12(frame, width=32, height=32, annotation=ANNOTATION, side="left") is None
  for bad in ([float("nan"), 0.5, 0.0], [0.1, 1.5, 0.0], [0.1, 0.5]):
    link.answer = bad
    assert model.infer_nv12(frame, width=32, height=32, annotation=ANNOTATION, side="left") is None
    assert "unavailable" in model.last_error
  link.answer = [0.0, 0.5, 0.0]
  assert model.infer_nv12(frame, width=32, height=32, annotation=ANNOTATION, side="left") == pytest.approx(0.5)  # recovers


def test_ready_and_poll_follow_the_link(tiny_model):
  model, links = scorer(tiny_model)
  assert not model.ready()
  model.poll()  # before load there is no link: nothing to poll
  assert model.load()
  links[0].is_ready = False
  assert not model.ready()
  links[0].is_ready = True
  model.poll()
  assert model.ready() and links[0].polls == 1


def test_changed_source_rejected_on_explicit_reload(tiny_model):
  model, _ = scorer(tiny_model)
  assert model.load()
  tiny_model.write_bytes(b"small tampered ONNX fixture")
  assert not model.load()
  assert model.link is None and model.loaded_sha256 is None and not model.ready()


def test_asset_missing_wrong_size_symlink_fail_unavailable(tiny_model, tmp_path):
  assert not scorer(tmp_path / "missing.onnx")[0].load()
  alias = tmp_path / "alias.onnx"
  alias.symlink_to(tiny_model)
  assert not scorer(alias)[0].load()
  tiny_model.write_bytes(b"wrong")
  assert not scorer(tiny_model)[0].load()


def test_fifo_asset_refused_without_waiting_for_writer(tmp_path):
  fifo = tmp_path / "model.fifo"
  os.mkfifo(fifo)
  assert not scorer(fifo)[0].load()


def test_wrong_frame_and_unconfigured_side_give_no_score_and_no_request(tiny_model):
  model, links = scorer(tiny_model)
  assert model.load()
  assert model.infer_nv12(np.zeros((32, 32), dtype=np.uint8), width=32, height=32,
                          annotation=ANNOTATION, side="left") is None
  assert model.infer_nv12(np.zeros((48, 32), dtype=np.uint8), width=32, height=32,
                          annotation=ANNOTATION, side="right") is None  # no right polygon
  assert links[0].requests == []


def test_nothing_is_asked_of_an_unloaded_scorer(tiny_model):
  model, _ = scorer(tiny_model)
  assert model.infer_nv12(np.zeros((48, 32), dtype=np.uint8), width=32, height=32, annotation=ANNOTATION, side="left") is None


def test_there_is_no_cpu_network_anywhere_in_spot_monitor():
  assert not hasattr(inference, "VASMInference")
  root = Path(inference.__file__).resolve().parents[1]
  for path in root.rglob("*.py"):
    if "tests" in path.parts:
      continue
    text = path.read_text()
    assert "readNetFromONNX" not in text and "DNN_TARGET_CPU" not in text, path
  assert not (root / "run12" / "runtime.py").exists()


def test_run12_asset_is_the_default_and_has_its_own_identity():
  ft = inference.FT_MODEL_PATH
  assert ft.is_file()
  raw = ft.read_bytes()
  assert len(raw) == inference.FT_MODEL_SIZE_BYTES
  assert hashlib.sha256(raw).hexdigest() == inference.FT_MODEL_SHA256
  assert inference.known_models()[inference.FT_MODEL_SHA256] == inference.FT_MODEL_SIZE_BYTES
  assert inference.default_model_path() == ft == inference.DEFAULT_MODEL_PATH
  model, links = scorer(ft)
  assert model.load()
  assert model.loaded_sha256 == inference.FT_MODEL_SHA256 == links[0].digest


def test_default_falls_back_to_stock_without_run12(tmp_path, monkeypatch):
  monkeypatch.setattr(inference, "FT_MODEL_PATH", tmp_path / "missing.onnx")
  assert inference.default_model_path() == inference.STOCK_MODEL_PATH


def test_run12_identity_does_not_admit_other_bytes_of_its_size(tmp_path):
  path = tmp_path / "model.onnx"
  path.write_bytes(b"x" * inference.FT_MODEL_SIZE_BYTES)
  assert not scorer(path)[0].load()
