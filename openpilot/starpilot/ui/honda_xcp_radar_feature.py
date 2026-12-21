from collections.abc import Callable

from openpilot.starpilot.car.honda.xcp_radar_assist import (
  ANCHOR_ONLY_KEY,
  ANCHOR_ONLY_LABEL,
  ANCHOR_ONLY_REASON,
  LEAD_POLICY_KEY,
  LEAD_POLICY_LABEL,
  LEAD_POLICY_REASON,
)
from openpilot.starpilot.car.honda.xcpd_toggle import KEY, LABEL, REASON, capability
from openpilot.starpilot.saved_document import commit_exact
from openpilot.starpilot.saved_source import read_saved
from openpilot.starpilot.ui.feature_settings_state import FeatureRow


class HondaXcpRadarFeature:
  def __init__(self, owner, *, galaxy: Callable[[], bool]):
    self.owner = owner
    self.galaxy = galaxy

  def capability(self):
    return capability(self.owner.vehicle_params(), self.owner.params) if self.galaxy() else None

  def rows(self):
    binding = self.capability()
    if binding is None:
      return ()
    return tuple(self._row(key, label, reason, binding) for key, label, reason in (
      (KEY, LABEL, REASON),
      (LEAD_POLICY_KEY, LEAD_POLICY_LABEL, LEAD_POLICY_REASON),
      (ANCHOR_ONLY_KEY, ANCHOR_ONLY_LABEL, ANCHOR_ONLY_REASON),
    ))

  def _row(self, key, label, reason, binding):
    raw, readable = read_saved(self.owner.params, key, 8)
    valid = readable and raw in (None, b"0", b"1")
    return (
      FeatureRow(
        key,
        label,
        ("On" if raw == b"1" else "Off") if valid else "Invalid saved choice",
        source=raw,
        choices=("Off", "On") if valid else (),
        default_value="Off",
        capability=binding,
        vehicle_fingerprint=self.owner.vehicle_fingerprint(),
        available=valid and self.owner.authority("preferences"),
        reason=reason,
      )
    )

  def apply(self, request):
    if (
      request.key not in (KEY, LEAD_POLICY_KEY, ANCHOR_ONLY_KEY)
      or request.value not in ("Off", "On")
      or request.expected not in (None, b"0", b"1")
      or request.dependencies
      or request.related_source is not None
      or request.display_unit
      or request.direction
    ):
      return False

    def authorized():
      return (
        self.owner.authority("preferences")
        and request.capability is not None
        and request.capability == self.capability()
        and bool(request.vehicle_fingerprint)
        and request.vehicle_fingerprint == self.owner.vehicle_fingerprint()
      )

    return commit_exact(
      self.owner.params,
      key=request.key,
      max_bytes=8,
      expected=request.expected,
      raw=b"1" if request.value == "On" else b"0",
      authorized=authorized,
      temp_prefix=(
        ".honda-xcp-radar-" if request.key == KEY
        else ".honda-xcp-lead-" if request.key == LEAD_POLICY_KEY
        else ".honda-xcp-anchor-"
      ),
    ).verified
