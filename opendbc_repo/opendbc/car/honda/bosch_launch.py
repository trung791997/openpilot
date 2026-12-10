"""Smooth Launch window for the Bosch-A Civic (HondaBoschLaunch).

The window state machine is Edward's #179 (Biscuit-Labs/openpilot, Accord only there), ported to the Civic gas path:
it opens at a standstill under openpilot long with no pedal, starts a timer when the car first moves, and ends
LAUNCH_FREEZE_S after that (normal end), or at once on a cancel or pedal (abort). While it is open the gas lookup uses the
launch gain instead of the learned gas factor and the gas learner is frozen.
Differences from #179: the gain here is LAUNCH_FACTOR (1.1) in this file's first version; no hand-over of the gas factor at a
normal end (the gas learner keeps its own value).
"""
LAUNCH_FREEZE_S = 1.0   # window ends this long after vEgo first exceeds LAUNCH_MOVE_V
LAUNCH_MOVE_V = 0.3     # m/s
LAUNCH_STOPPED_V = 0.05  # m/s, "at a standstill" for opening the window
LAUNCH_FACTOR = 1.1     # gas factor used by the lookup while the window is open


class LaunchWindow:
  def __init__(self, dt: float):
    self.dt = dt
    self.reset()

  def reset(self):
    self.open = False
    self.move_s = None  # seconds since vEgo first exceeded LAUNCH_MOVE_V, None until it did
    self.completed = False  # True for exactly the tick the window ends normally

  def update(self, stopping: bool, long_active: bool, driver_pedal: bool, v_ego: float) -> bool:
    """One tick. Returns self.open. self.completed is set on the tick of a normal end only."""
    self.completed = False
    if not long_active or driver_pedal:
      self.reset()
      return False
    if not self.open:
      if stopping or v_ego < LAUNCH_STOPPED_V:
        self.open = True
        self.move_s = None
      return self.open
    if self.move_s is None:
      if v_ego > LAUNCH_MOVE_V and not stopping:
        self.move_s = 0.0
    else:
      self.move_s += self.dt
      if self.move_s >= LAUNCH_FREEZE_S:
        self.open = False
        self.move_s = None
        self.completed = True
    return self.open
