import pytest


@pytest.fixture
def stock_pid_startup(monkeypatch):
  """Startup/publication tests assert the CarParams equal get_params(); a PID Honda now defaults to the converted stock
  torque controller (controller_selection._honda_pid_torque_default, covered by test_controller_types), so those tests pin PID."""
  from openpilot.starpilot.lateral import controller_selection
  monkeypatch.setattr(controller_selection, "_honda_pid_torque_default", lambda cp: False)


@pytest.fixture(autouse=True)
def isolated_gas_alpha(monkeypatch, tmp_path):
  """The gas offset is saved to /data; where that folder exists, one controller's saved value would load into the next one.
  The parent folder does not exist, so nothing is written. A test of the store sets its own path."""
  monkeypatch.setenv("HONDA_GAS_ALPHA_PATH", str(tmp_path / "missing" / "gas_alpha.json"))
