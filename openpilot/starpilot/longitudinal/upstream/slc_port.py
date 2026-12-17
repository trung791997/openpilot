"""Speed Limit Controller (SLC) for the OP ("upstream") planner.

The StarPilot planner's plannerd (selfdrive/controls/plannerd.py) hosts the SLC lifecycle (SavedSlcLifecycle: saved
settings, sources, offsets, confirmation, advance, history), takes its cruise ceiling and publishes slcState. card reads
slcState for the engage-at-limit set speed ("SLCOnEngage"), the confirmation prompts and the dash. The OP planner's
plannerd had none of that, so on the OP planner nothing produced a ceiling or an slcState.

This module hosts the same lifecycle for the OP plannerd, unchanged: the same SavedSlcLifecycle, the same event and
action routing (queue_cruise_event, queue_ui_action; wheelAction goes to wheel_coast_port, switchbackMode stays with the
StarPilot-only mode owner), and the
same ceiling, which LongitudinalPlanner.update(cruise_ceiling=) qualifies with select_cruise_ceiling exactly as the
StarPilot planner does (the OP planner already had that parameter). The planner math is untouched.

Switch: the same saved SLC settings the StarPilot planner honours (feature_enabled 'slc' inside the lifecycle). create()
returns None, and plannerd stays exactly as before, unless the car can carry SLC transport (slc_transport_capable). With the
transport the lifecycle has a runtime while SpeedLimitController (control) or ShowSpeedLimits (display) is saved on, and
display-only is the default on a capable car: slcState is then published every model frame, with no ceiling unless control is
on. Only when both are saved off (or the settings are unreadable) is there no runtime: no ceiling and no slcState.
Not hosted here (StarPilot plannerd only): Curve, Traffic and mode owners. wheel_override_blocked is False: the StarPilot
plannerd derives it from the Enhanced Stop and Curve owners only, never from the wheel coast owner (see wheel_coast_port).
"""

from collections import deque

from openpilot.cereal import messaging
from openpilot.starpilot.feature_runtime import slc_transport_capable
from openpilot.starpilot.speed_limits.event_queue import queue_cruise_event, queue_ui_action
from openpilot.starpilot.speed_limits.planner_host import SavedSlcLifecycle, receive_slc_events

# optional inputs: never gate planning (deviceState carries the drive id the lifecycle resets on)
EXTRA_SERVICES = ('deviceState', 'starpilotNavigation')
IGNORED_CRUISE_KINDS = ('wheelAction', 'switchbackMode')  # wheelAction: wheel_coast_port owns it; switchbackMode: StarPilot-only mode owner


class SlcPort:
  def __init__(self, params, cp, environment, *, icbm: bool = False):
    self.lifecycle = SavedSlcLifecycle(params, cp, environment, icbm=icbm)
    self.lifecycle.refresh(0)
    self.action_sock = messaging.sub_sock('slcAction', conflate=False)
    self.cruise_sock = messaging.sub_sock('slcCruiseEvent', conflate=False)
    self.pending_actions = deque(maxlen=64)
    self.pending_cruise = deque(maxlen=64)
    self.drive_start_ns = 0

  def services(self) -> list[str]:
    """Inputs to add to the plannerd SubMaster, all optional."""
    return list(dict.fromkeys(self.lifecycle.source_services() + list(EXTRA_SERVICES)))

  def refresh(self, now_ns: int) -> None:
    """Re-read the saved settings (about once a second). Call outside the model frame, as the StarPilot plannerd does."""
    self.lifecycle.refresh(now_ns, pending_actions=self.pending_actions, pending_cruise=self.pending_cruise)

  def sample(self, sm, now_ns: int, drive_id: int = 0):
    """One model frame: (CruiseCeiling | None, slcState message | None) for LongitudinalPlanner.update(cruise_ceiling=)."""
    # same drive-change rule as plannerd: only a positive id on both sides is a change
    drive_changed = drive_id > 0 and self.drive_start_ns > 0 and drive_id != self.drive_start_ns
    self._receive(self.cruise_sock, self.action_sock)
    if drive_changed:  # after the receive, as plannerd does: events seen this frame belong to the old drive too
      self.pending_cruise.clear()
    output = self.lifecycle.step(sm, now_ns, self.pending_actions, self.pending_cruise, drive_changed=drive_changed,
                                 wheel_override_blocked=False)
    if drive_id > 0:
      self.drive_start_ns = drive_id
    if output is None:
      return None, None
    return output.result.ceiling, output.message

  def _receive(self, cruise_sock, action_sock) -> None:
    scratch = deque(maxlen=8)  # Curve/Conditional streams: not consumed by this host
    for event in receive_slc_events(cruise_sock):
      if str(event.slcCruiseEvent.kind) in IGNORED_CRUISE_KINDS and event.valid:
        continue
      queue_cruise_event(event, self.pending_cruise, scratch)
    for event in receive_slc_events(action_sock):
      queue_ui_action(event, self.pending_actions, scratch)


def create(params, cp, environment, *, icbm: bool = False) -> SlcPort | None:
  """None unless the car carries SLC transport; saved settings are then re-read live by the lifecycle."""
  return SlcPort(params, cp, environment, icbm=icbm) if slc_transport_capable(cp, environment) else None
