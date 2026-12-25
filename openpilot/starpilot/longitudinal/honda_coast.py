"""
Honda Bosch-A coast rules, shared by the StarPilot planner (selfdrive/controls/lib/longitudinal_planner.py) and the stock planner
(starpilot/longitudinal/upstream/planner.py): Coast to Set Speed and Coast Behind Far Cars. Both default off and are inert on
every car but a Honda Bosch-A with openpilot longitudinal. DECISIONS.md C-022.

Each rule only returns a coast decel; the planner uses it as the brake limit of one candidate (cruise or lead) in its min().
"""
import numpy as np

from opendbc.car.honda.bosch_coast_learner import CivicCoastLearner, coast_prior
from opendbc.car.honda.bosch_longitudinal import bosch_a_harness
from openpilot.cereal import log

LongitudinalPlanSource = log.LongitudinalPlan.LongitudinalPlanSource

# Coast to Set Speed (HondaCoastToSetSpeed, default off): after the driver lowers the set speed, the cruise plan
# coasts at the learned coast decel instead of braking, while nothing else (lead, stop, curve, ceiling, e2e, FCW)
# asks for the brakes. The lead/stop/e2e/FCW plans are never capped.
COAST_TO_SET_MARGIN_MPS = 0.3
COAST_TO_SET_LEAD_FOLLOW_S = 3.0
COAST_TO_SET_LEAD_MIN_GAP_M = 40.0
COAST_TO_SET_LEAD_OPENING_MPS = 0.5
COAST_TO_SET_NOT_SLOWING_ACCEL = -0.05
COAST_TO_SET_NOT_SLOWING_S = 2.0
COAST_TO_SET_DECEL_MIN = 0.15
COAST_TO_SET_DECEL_MAX = 0.5
COAST_TO_SET_DECEL_FALLBACK = 0.3

# Coast Behind Far Cars (HondaLeadCoast, default off): while a far lead limits the plan and coasting alone ends at or
# above the chosen follow distance, the lead candidate coasts at the learned coast decel instead of braking; the cruise
# (Coast to Set Speed owns it), e2e, stop, curve and FCW plans are never capped by it.
LEAD_COAST_MIN_SPEED_MPS = 5.0
LEAD_COAST_GAP_FLOOR_M = 20.0
LEAD_COAST_STANDING_GAP_M = 6.0  # both MPCs' STOP_DISTANCE: they follow at follow time * speed + 6 m


class HondaCoastRules:
  """Mixin for a planner with CP, dt, fcw, mpc.source and force_stop_plan (a StopPlan, or None on the stock planner)."""
  coast_to_set = False  # class defaults: a planner built without __init__ (tests) has both rules off
  lead_coast = False

  def init_honda_coast(self, coast_to_set_speed: bool = False, lead_coast: bool = False):
    self.coast_gate = False
    try:
      self.coast_gate = (self.CP is not None and self.CP.brand == "honda" and self.CP.openpilotLongitudinalControl
                         and bosch_a_harness(self.CP))
    except Exception:
      self.coast_gate = False
    self.coast_to_set_learner = None
    self.coast_to_set_not_slowing = False  # downhill deactivation: coasting is not slowing the car
    self.coast_to_set_not_slowing_s = 0.0
    self.set_coast_switches(coast_to_set_speed, lead_coast)

  def _force_stop_forcing(self) -> bool:
    return bool(self.force_stop_plan is not None and self.force_stop_plan.forcing)

  def _coast_decel(self, v_ego):
    """The shared coast decel (m/s^2, positive): the car's trusted learner fit clipped to [0.15, 0.5], else the
    0.3 fallback (the learner is not trusted, same trust rule as Coast Before Braking)."""
    decel = self.coast_to_set_learner.coast_decel(v_ego) if self.coast_to_set_learner is not None else None
    if decel is None:
      decel = COAST_TO_SET_DECEL_FALLBACK
    return float(np.clip(decel, COAST_TO_SET_DECEL_MIN, COAST_TO_SET_DECEL_MAX))

  def set_coast_switches(self, coast_to_set_speed: bool, lead_coast: bool):
    """Applies both coast switches; plannerd calls this once a second, so a change works while driving. The stored
    learner fit is read once, when a switch is first on."""
    self.coast_to_set = bool(coast_to_set_speed) and self.coast_gate
    self.lead_coast = bool(lead_coast) and self.coast_gate
    if not self.coast_to_set:
      self.coast_to_set_not_slowing = False
      self.coast_to_set_not_slowing_s = 0.0
    if self.coast_to_set_learner is None and (self.coast_to_set or self.lead_coast):
      from openpilot.common.params import Params
      try:
        params = Params()
        stored = (float(params.get("HondaCoastC0", return_default=True)),
                  float(params.get("HondaCoastC2", return_default=True)),
                  int(params.get("HondaCoastSamples", return_default=True)))
      except Exception:  # unreadable or malformed: the learner keeps its prior and stays untrusted (fallback decel)
        stored = (None, None, None)
      self.coast_to_set_learner = CivicCoastLearner(self.dt, coast_prior(self.CP.carFingerprint))
      self.coast_to_set_learner.load(*stored)

  def _coast_to_set_step(self, v_ego, v_cruise, selected_mps, a_ego, radar_state, reset_state):
    """Coast to Set Speed: returns the coast decel (m/s^2) while active, else None. The cruise plan's lower limit is
    capped at -decel for this cycle; the lead, stop, e2e and FCW plans are never capped (they win the candidate
    minimum whenever they ask for more). RELEASE is instant: a lead in the gate, any ceiling/stop/curve limit on
    v_cruise, FCW, or the not-slowing deactivation below."""
    if reset_state:
      self.coast_to_set_not_slowing = False
      self.coast_to_set_not_slowing_s = 0.0
      return None
    lead_in_gate = any(lead.present and lead.dRel < max(COAST_TO_SET_LEAD_FOLLOW_S * v_ego, COAST_TO_SET_LEAD_MIN_GAP_M) and
                       lead.vRel <= COAST_TO_SET_LEAD_OPENING_MPS
                       for lead in (radar_state.leadOne, radar_state.leadTwo))
    if (v_cruise != selected_mps or v_ego <= v_cruise + COAST_TO_SET_MARGIN_MPS or self.fcw or self._force_stop_forcing() or lead_in_gate):
      self.coast_to_set_not_slowing_s = 0.0
      if v_ego <= v_cruise + COAST_TO_SET_MARGIN_MPS:
        self.coast_to_set_not_slowing = False  # back at the set speed: normal braking resumes
      return None
    if self.coast_to_set_not_slowing:
      # downhill: a_ego stayed above -0.05 for 2 s, coasting does not slow the car; deactivated until v_ego <= v_cruise + margin
      return None
    if a_ego > COAST_TO_SET_NOT_SLOWING_ACCEL:
      self.coast_to_set_not_slowing_s += self.dt
      if self.coast_to_set_not_slowing_s >= COAST_TO_SET_NOT_SLOWING_S:
        self.coast_to_set_not_slowing = True
        return None
    else:
      self.coast_to_set_not_slowing_s = 0.0
    return self._coast_decel(v_ego)

  def _lead_coast_metrics(self, v_ego, radar_state, source=None):
    """The limiting lead of the plan source (lead0 -> leadOne, lead1 -> leadTwo): the coast decel c, the smallest gap a
    coast at -c would reach if the lead keeps slowing as it does now (a speeding-up lead gets no credit), and the floor
    for that gap: the chosen follow distance behind the lead's speed, never under 1 s or 20 m. None when the plan is not
    lead-limited or the lead is absent.
    source defaults to self.mpc.source (this cycle's nearer lead, before the candidate minimum updates it)."""
    source = self.mpc.source if source is None else source
    if source == LongitudinalPlanSource.lead0:
      lead = radar_state.leadOne
    elif source == LongitudinalPlanSource.lead1:
      lead = radar_state.leadTwo
    else:
      return None  # the lead candidate is not the limiting plan
    if not lead.present:
      return None
    c = self._coast_decel(v_ego)
    dRel, vRel = lead.dRel, lead.vRel
    closing_decel = c + min(lead.aLeadK, 0.0)
    if closing_decel <= 0.0:
      pred_min_gap = 0.0  # the lead slows at least as hard as a coast: the gap only shrinks
    elif vRel < 0.0:
      pred_min_gap = dRel - vRel ** 2 / (2.0 * closing_decel)
    else:
      pred_min_gap = dRel
    follow_gap = float(self.mpc.params[0, 4]) * max(v_ego + vRel, 0.0) + LEAD_COAST_STANDING_GAP_M
    return {'c': c, 'pmg': pred_min_gap, 'gfl': max(follow_gap, v_ego, LEAD_COAST_GAP_FLOOR_M)}

  def _lead_coast_step(self, v_ego, radar_state, reset_state, *, standstill: bool, stopping: bool, source=None):
    """Coast Behind Far Cars (HondaLeadCoast): returns the coast decel (m/s^2) while the lead rule is ACTIVE, else
    None. The lead candidate's accel is capped at -decel for this cycle; the cruise, e2e, stop, curve and FCW plans
    are never capped (Coast to Set Speed owns the cruise plan). RELEASE is instant: any condition failing this
    cycle releases it. Evaluated with this cycle's MPC source (the nearer lead) and the same bounded radar state the MPC sees."""
    if reset_state:
      return None
    m = self._lead_coast_metrics(v_ego, radar_state, source=source)
    if m is None:
      return None
    if v_ego <= LEAD_COAST_MIN_SPEED_MPS or standstill or stopping or self.fcw or self._force_stop_forcing():
      return None
    if m['pmg'] < m['gfl']:
      return None
    return m['c']
