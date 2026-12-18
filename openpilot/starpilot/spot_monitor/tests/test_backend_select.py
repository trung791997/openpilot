"""The V-ASM backend is automatic (Jetson ready -> run12 on the Jetson, else the DSP model). SpotMonitorRun12 is unused."""

from pathlib import Path
import re

from openpilot.starpilot.spot_monitor import inference
from openpilot.starpilot.spot_monitor.run12 import inference as run12_inference

ROOT = Path(inference.__file__).resolve().parent


def sources():
  return [path for path in ROOT.rglob("*.py") if "tests" not in path.parts]


def test_no_spot_monitor_code_reads_the_run12_param_any_more():
  for path in sources():
    assert not re.search(r"""["']SpotMonitorRun12["']""", path.read_text()), path  # as a param key; a comment may name it
  assert "_run12_selected" not in (ROOT / "runtime.py").read_text()


def test_the_run12_cpu_runtime_is_gone():
  assert not (ROOT / "run12" / "runtime.py").exists()
  assert not hasattr(run12_inference, "VASMInference")


def test_the_observation_reader_accepts_both_models_and_nothing_else():
  from openpilot.starpilot.spot_monitor.observation import run12_models
  assert inference.MODEL_SHA256 not in run12_inference.known_models()
  assert set(run12_models()) == set(run12_inference.known_models())


def test_the_galaxy_description_says_the_backend_is_automatic_and_the_key_unused():
  text = (ROOT.parent / "galaxy" / "setting_descriptions.py").read_text()
  line = next(line for line in text.splitlines() if "'vasm:confidence'" in line)
  assert "automatic" in line and "SpotMonitorRun12" in line and "unused" in line
