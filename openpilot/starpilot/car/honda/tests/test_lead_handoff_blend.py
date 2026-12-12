from openpilot.starpilot.car.honda import lead_handoff_blend as mod


class FakeParams:
  def __init__(self, d):
    self.d = d

  def get(self, key, *a, **k):
    return self.d.get(key)

  def get_bool(self, key, *a, **k):
    return self.d.get(key) == b"1"


def test_enabled_needs_xcp_assist_and_exact_one(monkeypatch):
  monkeypatch.setattr(mod, "_assist_enabled", lambda params, cp: True)
  monkeypatch.setattr(mod, "read_saved", lambda params, key, n: (params.d.get(key), True))
  assert mod.enabled(FakeParams({mod.KEY: b"1"}), None) is True
  assert mod.enabled(FakeParams({mod.KEY: b"0"}), None) is False
  assert mod.enabled(FakeParams({}), None) is False
  assert mod.enabled(FakeParams({mod.KEY: b"true"}), None) is False
  monkeypatch.setattr(mod, "_assist_enabled", lambda params, cp: False)
  assert mod.enabled(FakeParams({mod.KEY: b"1"}), None) is False
  assert mod.enabled(None, None) is False


def test_key_label():
  assert mod.KEY == "LeadHandoffBlend" and mod.LABEL == "Lead handoff blend (experimental)"
