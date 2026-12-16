"""SpotMonitorRun12 picks the V-ASM model: unset or unreadable is ATM's DSP model, set is bob's run12 (CPU, Jetson)."""

from unittest.mock import MagicMock, patch

from openpilot.starpilot.spot_monitor import inference, runtime
from openpilot.starpilot.spot_monitor.run12 import inference as run12_inference


def test_dsp_is_the_default_and_a_params_error_stays_on_it():
  params = MagicMock()
  params.get_bool.return_value = False
  with patch.object(runtime, "Params", return_value=params):
    assert runtime._run12_selected() is False
  params.get_bool.assert_called_once_with("SpotMonitorRun12")
  params.get_bool.side_effect = KeyError("SpotMonitorRun12")  # a params library built before the key existed
  with patch.object(runtime, "Params", return_value=params):
    assert runtime._run12_selected() is False


def test_the_run12_toggle_hands_main_to_the_run12_runtime():
  params = MagicMock()
  params.get_bool.return_value = True
  with patch.object(runtime, "Params", return_value=params), \
       patch("openpilot.starpilot.spot_monitor.run12.runtime.main") as run12_main:
    runtime.main()
  run12_main.assert_called_once_with()


def test_the_observation_reader_accepts_both_models_and_nothing_else():
  from openpilot.starpilot.spot_monitor.observation import run12_models
  assert inference.MODEL_SHA256 not in run12_inference.known_models()
  assert set(run12_models()) == set(run12_inference.known_models())
