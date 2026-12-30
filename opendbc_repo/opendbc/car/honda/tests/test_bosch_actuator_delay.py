import pytest

from opendbc.car import gen_empty_fingerprint
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR


@pytest.mark.parametrize("car", (CAR.HONDA_CIVIC_BOSCH, CAR.HONDA_CRV_5G, CAR.ACURA_RDX_3G))
def test_bosch_longitudinal_delay(car):
  cp = CarInterface.get_params(car, gen_empty_fingerprint(), [], True, False, False)
  assert cp.longitudinalActuatorDelay == pytest.approx(0.25)
