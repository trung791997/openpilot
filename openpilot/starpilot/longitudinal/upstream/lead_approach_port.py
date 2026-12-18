"""Approaching-lead following buffer for the OP ("upstream") planner.

The StarPilot planner (selfdrive/controls/lib/longitudinal_planner.py) runs LeadApproach (longitudinal/lead_approach.py) on a frame
projected from radarState leadOne and the car/model/control state, keyed by the drive-scoped saved opt-in that
LeadApproachPreferences samples about once a second (selfdrive/controls/plannerd.py lead_approach_for_frame), and hands the slightly
longer follow time to its MPC. This module hosts the same preferences and the same lead_approach_for_frame for the OP plannerd,
unchanged; the OP planner (upstream/planner.py update(lead_approach_key=)) runs the same LeadApproach (same rates, same trigger,
same freshness gates) and passes the result to the OP MPC (upstream/mpc.py update(follow_seconds=)).

Inputs are the same as the StarPilot path: radarState leadOne (present, dRel, vLead, aLeadK, radar, modelProb), which on this car
already carry the XCP-assisted values radard publishes, and the sources in lead_approach.SOURCES (all subscribed by the OP plannerd)
plus deviceState, which the key needs for the drive id. No lead is removed or ignored; only the MPC follow time moves.

Switch: the saved LeadApproachBuffer setting (default Off). create() returns None, and plannerd stays exactly as before, on the ICBM
planner (which the StarPilot planner always owns) and on a car without openpilot longitudinal.
"""

from openpilot.starpilot.longitudinal.lead_approach_runtime import LeadApproachPreferences, lead_approach_for_frame


class LeadApproachPort:
  def __init__(self, params, cp):
    self.cp = cp
    self.preferences = LeadApproachPreferences(params)

  def sample(self, sm, now_ns: int):
    """The drive-scoped LeadApproachKey for LongitudinalPlanner.update(lead_approach_key=), or None while Approaching lead buffer is
    off, unreadable, or deviceState is not current evidence of a started drive."""
    return lead_approach_for_frame(self.preferences, sm, self.cp, now_ns)


def create(params, cp, *, icbm: bool = False) -> LeadApproachPort | None:
  if icbm or not cp.openpilotLongitudinalControl:
    return None
  return LeadApproachPort(params, cp)
