import re
from pathlib import Path

from opendbc.car.honda import stock_aol
from opendbc.car.structs import car
from openpilot.starpilot.car.honda.aol import native_profile_supported

BOSCH = int(car.CarParams.SafetyModel.hondaBosch)
NIDEC = int(car.CarParams.SafetyModel.hondaNidec)


def test_bosch_angle_words_are_native_profiles():
  # 11-24 CR-V A220/A040 testers: stock ACC 0x3001, alpha long 0x3823 (angle bit 4096 + profile 1 in bits 15:13). Unmasked,
  # the native receipt refused them, pandad never published aolSafetyWire and Set raised commIssue.
  for word in (0x3001, 0x3823):
    assert native_profile_supported(BOSCH, word)
  for base in (1, 0x100, 0x101, 0x823, 2211):
    for profile in range(8):
      assert native_profile_supported(BOSCH, base | 0x1000 | (profile << 13))


def test_unlisted_bosch_words_stay_refused_with_angle_bits():
  for base in (2, 3, 0x40, 0x80):
    assert not native_profile_supported(BOSCH, base)
    assert not native_profile_supported(BOSCH, base | 0x1000 | (1 << 13))


def test_nidec_unchanged():
  assert native_profile_supported(NIDEC, 544 | 4096) and not native_profile_supported(NIDEC, 2 | 4096)


def test_nidec_angle_profile_words_are_native_profiles():
  # 12-01 Fit tester (Biscuit-Labs#149): Nidec alt 4 | angle 4096 | profile 7 << 13 = 61444. Masking only the angle bit refused
  # pandad's receipt, AOL went critical and selfdrived raised controlsMismatch from boot.
  assert native_profile_supported(NIDEC, 61444)
  for base in (0, 4, 260, 544, 548, 804):
    for profile in range(8):
      assert native_profile_supported(NIDEC, base | 0x1000 | (profile << 13))
  for base in (2, 3, 0x40, 0x100):
    assert not native_profile_supported(NIDEC, base | 0x1000 | (7 << 13))


def test_aol_policy_cpp_and_panda_match_bosch_words():
  root = Path(__file__).resolve().parents[5]
  cpp_src = (root / "openpilot/starpilot/car/honda/aol_policy.h").read_text()
  cpp_fn = re.search(r"inline bool honda_stock_aol_param\(uint16_t param_raw\)\s*\{(?P<body>.*?)\}", cpp_src, re.S)
  assert cpp_fn is not None
  cpp_words = frozenset(int(x) for x in re.findall(r"param == (\d+)U", cpp_fn.group("body")))
  assert cpp_words == stock_aol.BOSCH_WORDS
  assert 256 in cpp_words and 257 in cpp_words
  assert 4 not in cpp_words and 5 not in cpp_words

  panda_src = (root / "opendbc_repo/opendbc/safety/modes/honda_stock_aol.h").read_text()
  panda_fn = re.search(r"static safety_config honda_stock_aol_configure\(.*?return ret;\s*\}", panda_src, re.S)
  assert panda_fn is not None
  bosch_block = panda_fn.group(0).split(":\n    ", 1)[1].split("honda_stock_aol_set_flag", 1)[0]
  panda_words = frozenset(int(x) for x in re.findall(r"param == (\d+)U", bosch_block))
  assert panda_words == stock_aol.BOSCH_WORDS
