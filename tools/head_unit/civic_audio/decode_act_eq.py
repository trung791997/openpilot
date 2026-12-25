#!/usr/bin/env python3
"""Decode Honda MY16ADA (2016-2021 Civic) .act DSP factory EQ files.

Format (5,090 bytes, big-endian 16-bit words, fs = 44,100 Hz):
  - 4 identical-layout EQ sets of 480 bytes (0x1e0) at offsets:
      0x004f, 0x022f, 0x040f, 0x05ef
  - Each set stores 2 speaker pairs (Pair 1 = Front, Pair 2 = Rear),
    each with L and R channels and 7 peaking bands:
      * 3 full 23-bit biquads (20 B/band = 10 uint16 words, paired lo_11b + hi_s12):
          val = (hi_s12 * 2048 + lo_11b) / 2^21  for [b0, b1, b2, a1, a2]
          H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 - a1*z^-1 - a2*z^-2)
      * 4 parametric peaking bands (14 B/band = 7 uint16 words):
          [X_lo, X_hi, m_a2_lo, m_a2_hi, a1_lo, a1_hi, G_s12]
          H(z) = 1 + 2*G*X*(1 - z^-2) / (1 - a1*z^-1 - m_a2*z^-2)
"""

from __future__ import annotations

import argparse
import cmath
import math
import pathlib
import struct
import sys
from dataclasses import dataclass

FS = 44100.0
EXPECTED_SIZE = 5090
SET_OFFSETS = (0x004F, 0x022F, 0x040F, 0x05EF)


@dataclass(frozen=True)
class Band:
  kind: str  # "biquad" or "param"
  freq_hz: float
  gain_db: float
  q_factor: float
  b: tuple[float, float, float]
  a: tuple[float, float, float]  # (1.0, -a1, -a2) standard denominator


def _s12(word: int) -> int:
  v = word & 0xFFF
  return v - 4096 if v >= 2048 else v


def _q21(lo_word: int, hi_word: int) -> float:
  return (_s12(hi_word) * 2048 + (lo_word & 0x7FF)) / float(1 << 21)


def _eval_band(b: tuple[float, float, float], a: tuple[float, float, float], freq_hz: float) -> complex:
  w = 2.0 * math.pi * freq_hz / FS
  z1 = cmath.exp(-1j * w)
  z2 = z1 * z1
  num = b[0] + b[1] * z1 + b[2] * z2
  den = a[0] + a[1] * z1 + a[2] * z2
  return num / den


def _extract_peak_params(b: tuple[float, float, float], a: tuple[float, float, float]) -> tuple[float, float, float]:
  """Return (center_freq_hz, gain_db, Q_cookbook) from standard biquad (b0,b1,b2)/(1+a1*z^-1+a2*z^-2)."""
  a1, a2 = a[1], a[2]
  cos_w0 = max(-1.0, min(1.0, -a1 / (1.0 + a2))) if abs(1.0 + a2) > 1e-12 else 0.0
  w0 = math.acos(cos_w0)
  freq_hz = w0 * FS / (2.0 * math.pi)
  h_mag = abs(_eval_band(b, a, freq_hz))
  gain_db = 20.0 * math.log10(max(h_mag, 1e-12))
  # Audio EQ Cookbook peaking convention: a2 = (1 - alpha/A) / (1 + alpha/A), A = 10^(gain_db/40)
  a_lin = 10.0 ** (gain_db / 40.0)
  alpha_cookbook = a_lin * (1.0 - a2) / max(1.0 + a2, 1e-12)
  q_factor = math.sin(w0) / max(2.0 * alpha_cookbook, 1e-12)
  return freq_hz, gain_db, q_factor


def _decode_full_biquad(data: bytes, offset: int) -> Band:
  words = struct.unpack_from(">10H", data, offset)
  b0 = _q21(words[0], words[1])
  b1 = _q21(words[2], words[3])
  b2 = _q21(words[4], words[5])
  a1_neg = _q21(words[6], words[7])
  a2_neg = _q21(words[8], words[9])
  b = (b0, b1, b2)
  a = (1.0, -a1_neg, -a2_neg)
  freq_hz, gain_db, q_factor = _extract_peak_params(b, a)
  return Band("biquad", freq_hz, gain_db, q_factor, b, a)


def _decode_param_band(data: bytes, offset: int) -> Band:
  words = struct.unpack_from(">7H", data, offset)
  x = _q21(words[0], words[1])
  m_a2 = _q21(words[2], words[3])
  a1_neg = _q21(words[4], words[5])
  g = _s12(words[6]) / 1024.0
  # H(z) = 1 + 2*G*X*(1 - z^-2) / (1 - a1_neg*z^-1 - m_a2*z^-2)
  #      = ((1 + 2*G*X) - a1_neg*z^-1 + (-m_a2 - 2*G*X)*z^-2) / (1 - a1_neg*z^-1 - m_a2*z^-2)
  k = 2.0 * g * x
  b = (1.0 + k, -a1_neg, -m_a2 - k)
  a = (1.0, -a1_neg, -m_a2)
  freq_hz, gain_db, q_factor = _extract_peak_params(b, a)
  return Band("param", freq_hz, gain_db, q_factor, b, a)


def decode_act(path: pathlib.Path, set_index: int = 0) -> dict[str, object]:
  data = path.read_bytes()
  if len(data) != EXPECTED_SIZE:
    raise ValueError(f"{path.name}: expected {EXPECTED_SIZE} bytes, got {len(data)}")
  if not (0 <= set_index < len(SET_OFFSETS)):
    raise ValueError(f"set_index must be 0..{len(SET_OFFSETS) - 1}, got {set_index}")

  header_ascii = data[0x15:0x30].split(b"\x00", 1)[0].decode("ascii", errors="replace").strip()
  base = SET_OFFSETS[set_index]

  def decode_channel(full_off: int, param_off: int) -> list[Band]:
    bands = [_decode_full_biquad(data, base + full_off + i * 20) for i in range(3)]
    bands += [_decode_param_band(data, base + param_off + i * 14) for i in range(4)]
    bands.sort(key=lambda b: b.freq_hz)
    return bands

  pair1_l = decode_channel(0x000, 0x0F0)
  pair1_r = decode_channel(0x03C, 0x128)
  pair2_l = decode_channel(0x078, 0x160)
  pair2_r = decode_channel(0x0B4, 0x198)

  return {
      "file": path.name,
      "header": header_ascii,
      "set_index": set_index,
      "front_l": pair1_l,
      "front_r": pair1_r,
      "rear_l": pair2_l,
      "rear_r": pair2_r,
  }


def _print_decoded(info: dict[str, object]) -> None:
  print(f"=== {info['file']} ({info['header']}, set {info['set_index']}) ===")
  for label, key in (("Front (Pair 1)", "front_l"), ("Rear  (Pair 2)", "rear_l")):
    print(f"  {label}:")
    for b in info[key]:  # type: ignore[index]
      print(f"    {b.freq_hz:8.1f} Hz | {b.gain_db:+6.2f} dB | Q={b.q_factor:5.2f} | {b.kind}")


def _self_test(act_dir: pathlib.Path) -> int:
  act_files = sorted(act_dir.glob("*.act"))
  if not act_files:
    print(f"FAIL: no .act files found in {act_dir}", file=sys.stderr)
    return 1
  for p in act_files:
    info = decode_act(p, set_index=0)
    for pair in ("front", "rear"):
      left: list[Band] = info[f"{pair}_l"]  # type: ignore[assignment]
      right: list[Band] = info[f"{pair}_r"]  # type: ignore[assignment]
      assert len(left) == 7 and len(right) == 7, f"{p.name} {pair}: expected 7 bands"
      for bl, br in zip(left, right):
        assert abs(bl.freq_hz - br.freq_hz) < 1e-6, f"{p.name} {pair}: L/R freq mismatch"
        assert abs(bl.gain_db - br.gain_db) < 1e-6, f"{p.name} {pair}: L/R gain mismatch"
        # Stability check: poles inside unit circle (|a2| < 1 and |a1| < 1 + a2)
        a1, a2 = bl.a[1], bl.a[2]
        assert abs(a2) < 1.0 and abs(a1) < (1.0 + a2), f"{p.name} unstable pole a={bl.a}"
  print(f"PASS: decoded and verified {len(act_files)} .act files (7 bands x 2 pairs each, L/R symmetric, all poles stable).")
  return 0


def main() -> int:
  parser = argparse.ArgumentParser(description="Decode Honda MY16ADA .act EQ files")
  parser.add_argument("files", nargs="*", type=pathlib.Path, help=".act file(s) to decode")
  parser.add_argument("--set-index", type=int, default=0, help="EQ set index 0..3 (default: 0)")
  parser.add_argument("--self-test", action="store_true", help="Verify all .act files in act_files/")
  args = parser.parse_args()

  default_dir = pathlib.Path(__file__).resolve().parent / "act_files"
  if args.self_test:
    return _self_test(default_dir)

  targets = args.files or sorted(default_dir.glob("*.act"))
  if not targets:
    parser.error("No .act files specified or found in act_files/")

  for path in targets:
    _print_decoded(decode_act(path, set_index=args.set_index))
  return 0


if __name__ == "__main__":
  raise SystemExit(main())
