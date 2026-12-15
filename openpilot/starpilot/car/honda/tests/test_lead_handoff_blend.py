from openpilot.starpilot.car.honda import lead_handoff_blend as mod


class FakeParams:
  def __init__(self, d):
    self.d = d

  def get(self, key, *a, **k):
    return self.d.get(key)

  def get_bool(self, key, *a, **k):
    return self.d.get(key) == b"1"


def test_enabled_defaults_on_with_xcp_assist_and_respects_saved_zero(monkeypatch):
  monkeypatch.setattr(mod, "_assist_enabled", lambda params, cp: True)
  monkeypatch.setattr(mod, "read_saved", lambda params, key, n: (params.d.get(key), True))
  assert mod.enabled(FakeParams({}), None) is True
  assert mod.enabled(FakeParams({mod.KEY: b"1"}), None) is True
  assert mod.enabled(FakeParams({mod.KEY: b"0"}), None) is False
  assert mod.enabled(FakeParams({mod.KEY: b"true"}), None) is False
  monkeypatch.setattr(mod, "_assist_enabled", lambda params, cp: False)
  assert mod.enabled(FakeParams({}), None) is False
  assert mod.enabled(FakeParams({mod.KEY: b"1"}), None) is False
  assert mod.enabled(None, None) is False


def test_feature_row_defaults_on(tmp_path):
  from openpilot.starpilot.ui.honda_lead_handoff_feature import HondaLeadHandoffFeature

  class Owner:
    class P:
      def __init__(self, root): self.root = root
      def get_param_path(self, key): return str(self.root / key)
    def __init__(self, root): self.params = self.P(root)
    def vehicle_params(self): return "cp"
    def vehicle_fingerprint(self): return "HONDA_CIVIC_BOSCH"
    def authority(self, kind): return kind == "preferences"

  feat = HondaLeadHandoffFeature(Owner(tmp_path), galaxy=lambda: True)
  feat_cap = ("HONDA_CIVIC_BOSCH",)
  import openpilot.starpilot.ui.honda_lead_handoff_feature as ui_mod
  orig_cap = ui_mod.capability
  ui_mod.capability = lambda cp, params: feat_cap
  try:
    row_unset = feat.rows()[0]
    assert row_unset.value == "On" and row_unset.default_value == "On"
    (tmp_path / mod.KEY).write_bytes(b"1")
    assert feat.rows()[0].value == "On"
    (tmp_path / mod.KEY).write_bytes(b"0")
    assert feat.rows()[0].value == "Off"
  finally:
    ui_mod.capability = orig_cap


def test_key_label():
  assert mod.KEY == "LeadHandoffBlend" and mod.LABEL == "Lead handoff blend (experimental)"
