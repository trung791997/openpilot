"""On-car learner for the zero-pedal (coast) deceleration used by Coast Before Braking (HondaBoschCoast).

Design: docs/replays/2026-12-09-coast-replay.md sections 8.2 and 8.3, with these frozen choices.

Convention (one of the two the design allowed): the learner fits the TOTAL measured level-road decel
  T(v) = c0 + c2 * v^2            [m/s^2, positive = slowing]
directly from  -(aEgo + g sin(pitch)).  The wind term is NOT subtracted from the samples and is never learned or written:
it is applied only at use, exactly as the fixed table is,  coast_force(v) = -T(v) + wind(v) * wind_factor
(get_honda_bosch_coast_force in bosch_longitudinal.py). So the learner has no coupling to the wind-factor learner.
The defaults c0 = 0.21, c2 = 5.6e-05 reproduce the commit-1 table to within 0.001 at 8..32 m/s (tested).

Estimator: recursive least squares on x = [1, (v/20)^2] with exponential forgetting; the forgetting is per accepted
sample (10 Hz), so a 180 s horizon is 1800 accepted samples of coasting time, not of driving time.

Safety: the table is used until TRUST_SAMPLES accepted samples; the total decel handed to the brake edge is clamped to
[DECEL_MIN, DECEL_MAX] at every speed whether it came from the table or the model (clamp_decel). The brake-on threshold is
min(stock ON, coast_force - margin) in BoschABrakeEdge, so it can never rise above stock; the clamp bounds how far it falls.
"""
import math

DEFAULT_C0 = 0.21
DEFAULT_C2 = 5.6e-05
C0_RANGE = (0.05, 0.40)
C2_MAX = 0.45 / 400.0  # decel added at 20 m/s, 0.0 to 0.45 m/s^2
DECEL_MIN = 0.10
DECEL_MAX = 0.35
TRUST_SAMPLES = 200
SAMPLES_CAP = 1_000_000

SAMPLE_PERIOD = 0.1  # s, 10 Hz
SETTLE_S = 0.8  # zero-pedal time before a stretch yields samples (response lag tau = 0.48 s)
MIN_V = 8.0
MAX_STEER_DEG = 45.0
OUTLIER = 0.5  # m/s^2 vs the current model
HORIZON_S = 180.0
G = 9.81

_V_SCALE = 20.0
_P_FRESH = 0.45  # prior covariance from defaults: ~0.1 m/s^2 of uncertainty against 0.15 m/s^2 sample noise
_P_LOADED = 0.05  # from a stored estimate that already passed the trust count
_P_MAX = 2.0  # forgetting inflates the covariance in directions the data does not excite; cap it


def clamp_decel(decel: float) -> float:
  return min(max(decel, DECEL_MIN), DECEL_MAX)


class CivicCoastLearner:
  def __init__(self, dt: float = 0.02):
    self.dt = dt
    self.lam = 1.0 - SAMPLE_PERIOD / HORIZON_S
    self.reset()

  def reset(self):
    self.c0 = DEFAULT_C0
    self.c2 = DEFAULT_C2
    self.samples = 0
    self._p = [[_P_FRESH, 0.0], [0.0, _P_FRESH]]
    self._zero_pedal_s = 0.0
    self._since_sample = 0.0

  def load(self, c0, c2, samples):
    """Stored estimate. Anything non-finite, out of range or not a count falls back to the defaults and zero samples."""
    try:
      c0, c2, samples = float(c0), float(c2), int(samples)
    except (TypeError, ValueError, OverflowError):
      self.reset()
      return
    if not (math.isfinite(c0) and math.isfinite(c2)) or not (C0_RANGE[0] <= c0 <= C0_RANGE[1]) \
       or not (0.0 <= c2 <= C2_MAX) or not (0 <= samples <= SAMPLES_CAP):
      self.reset()
      return
    self.reset()
    self.c0, self.c2, self.samples = c0, c2, samples
    if samples >= TRUST_SAMPLES:
      self._p = [[_P_LOADED, 0.0], [0.0, _P_LOADED]]

  @property
  def trusted(self) -> bool:
    return self.samples >= TRUST_SAMPLES

  def model_decel(self, v_ego: float) -> float:
    return self.c0 + self.c2 * v_ego * v_ego

  def state(self):
    return (self.c0, self.c2, self.samples)

  def update(self, v_ego, a_ego, pitch, pitch_valid, steer_deg, no_pedals, zero_cmd) -> bool:
    """One control tick. no_pedals: neither driver pedal. zero_cmd: openpilot is commanding zero gas and no brake, or it is
    not engaged at all (driver coast). Returns True when a sample was accepted this tick."""
    if not (no_pedals and zero_cmd):
      self._zero_pedal_s = 0.0
      self._since_sample = 0.0
      return False
    self._zero_pedal_s += self.dt
    if self._zero_pedal_s < SETTLE_S:
      return False
    self._since_sample += self.dt
    if self._since_sample < SAMPLE_PERIOD - 1e-9:
      return False
    self._since_sample = 0.0
    if not (pitch_valid and v_ego >= MIN_V and abs(steer_deg) < MAX_STEER_DEG
            and math.isfinite(v_ego) and math.isfinite(a_ego) and math.isfinite(pitch)):
      return False
    measured = -(a_ego + G * math.sin(pitch))
    if abs(measured - self.model_decel(v_ego)) >= OUTLIER:
      return False
    self._rls(v_ego, measured)
    return True

  def _rls(self, v_ego, measured):
    x0, x1 = 1.0, (v_ego / _V_SCALE) ** 2
    p = self._p
    px0 = p[0][0] * x0 + p[0][1] * x1
    px1 = p[1][0] * x0 + p[1][1] * x1
    denom = self.lam + x0 * px0 + x1 * px1
    k0, k1 = px0 / denom, px1 / denom
    err = measured - (self.c0 + self.c2 * v_ego * v_ego)
    theta0 = self.c0 + k0 * err
    theta1 = self.c2 * (_V_SCALE ** 2) + k1 * err
    # p = (p - k x^T p) / lam, kept symmetric and capped
    n00 = (p[0][0] - k0 * px0) / self.lam
    n01 = (p[0][1] - k0 * px1) / self.lam
    n11 = (p[1][1] - k1 * px1) / self.lam
    n00, n11 = min(max(n00, 0.0), _P_MAX), min(max(n11, 0.0), _P_MAX)
    n01 = min(max(n01, -_P_MAX), _P_MAX)
    self._p = [[n00, n01], [n01, n11]]
    self.c0 = min(max(theta0, C0_RANGE[0]), C0_RANGE[1])
    self.c2 = min(max(theta1 / (_V_SCALE ** 2), 0.0), C2_MAX)
    self.samples = min(self.samples + 1, SAMPLES_CAP)
