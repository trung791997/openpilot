"""Tests for the Bosch-A radar receive re-enable (listen_rx) state machine in the XCP radar logger (read-verify form)."""
from __future__ import annotations

import dataclasses
from types import SimpleNamespace
import zlib

from opendbc.car.honda.values import HondaFlags
import openpilot.starpilot.car.honda.xcp_radar_logger as xcp_mod
from openpilot.starpilot.car.honda.xcp_radar_logger import (
  XCP_BUS,
  XCP_DTO,
  XcpRadarLogger,
  _radar_fw_part,
)

MASK_ADDR = 0x4001E81C
SILENCED = 0x00000102
LISTENING = 0x00000182
TGV = b"36802-TGV-A060"
TBA = b"36802-TBA-A150"
TLA = b"36802-TLA-A070"
A150_MASK_ADDR = 0x40017764
A150_AUX_ADDR = 0x4001B19E
A150_STATE_ADDR = 0x4001B172  # channel-0 state word; RX-enable is bit RX_LISTEN_STATE_RX_BIT (0x0400)
FLASH_A = (0x00001000, bytes(range(10)))   # fake regions: (address, content); read in 7-byte chunks
FLASH_B = (0x00002000, bytes(range(100, 107)))


def _cp(fw: bytes | None):
  car_fw = [] if fw is None else [SimpleNamespace(ecu="fwdRadar", fwVersion=fw + b"\x00\x00")]
  return SimpleNamespace(brand="honda", flags=int(HondaFlags.BOSCH), passive=False, carFw=car_fw)


def _fake_layout(monkeypatch, bad_crc: bool = False) -> None:
  real = xcp_mod._RX_LISTEN_LAYOUT_BY_FW[TGV]
  checks = tuple((a, len(d), zlib.crc32(d) ^ (1 if bad_crc and i == 1 else 0))
                 for i, (a, d) in enumerate((FLASH_A, FLASH_B)))
  monkeypatch.setattr(xcp_mod, "_RX_LISTEN_LAYOUT_BY_FW", {TGV: dataclasses.replace(real, flash_checks=checks)})


class FakeRadar:
  """Answers the logger's CTOs like the radar: mask, fake flash and zeroed Array B RAM. Records every frame sent."""

  def __init__(self, mask: int, answer_flash: bool = True, extra_mem: dict[int, bytes] | None = None):
    self.mem = {MASK_ADDR: bytearray(mask.to_bytes(4, "big"))}
    for base, data in (extra_mem or {}).items():
      self.mem[base] = bytearray(data)
    self.flash = {FLASH_A[0]: FLASH_A[1], FLASH_B[0]: FLASH_B[1]}
    self.answer_flash = answer_flash
    self.mta = 0
    self.sent: list[bytes] = []

  def _read(self, addr: int, size: int) -> bytes | None:
    for base, data in self.flash.items():
      if base <= addr < base + len(data):
        return None if not self.answer_flash else data[addr - base: addr - base + size]
    for base, buf in self.mem.items():
      if base <= addr < base + len(buf):
        return bytes(buf[addr - base: addr - base + size])
    return bytes(size)

  def reply(self, pkt: bytes) -> bytes | None:
    self.sent.append(pkt)
    pid = pkt[0]
    if pid == 0xFF:
      return b"\xFF\x05\x01\x08\x00\x08\x01\x01"
    if pid == 0xFD:
      return b"\xFF\x00\x05\x00\x00\x00"
    if pid == 0xF8:
      return b"\xFF\x00\x12\x34\x56\x78" if pkt[2] == 0x04 else b"\xFF\x04\x12\x34\x56\x78"
    if pid == 0xF7:
      return b"\xFF\x00"
    if pid == 0xF6:
      self.mta = int.from_bytes(pkt[4:8], "big")
      return b"\xFF"
    if pid == 0xF0:
      self.mem[MASK_ADDR][self.mta - MASK_ADDR] = pkt[2]
      return b"\xFF"
    if pid == 0xF4:
      data = self._read(int.from_bytes(pkt[4:8], "big"), pkt[1])
      return None if data is None else b"\xFF" + data
    raise AssertionError(f"unexpected pid {pid:#x}")

  def f4_addrs(self) -> list[int]:
    return [int.from_bytes(p[4:8], "big") for p in self.sent if p[0] == 0xF4]


def _run(logger: XcpRadarLogger, radar: FakeRadar, steps: int, t: int | None = None) -> int:
  if t is None:
    logger.next_can_sends(1_000_000_000)
    t = logger._tx_armed_ns + 600_000_000
  for _ in range(steps):
    for c in logger.next_can_sends(t):
      rep = radar.reply(bytes(c.dat))
      if rep is not None:
        logger.observe_can([(t, [(XCP_DTO, rep, XCP_BUS)])], t + 2_000_000, v_ego=15.0)
    t += 10_000_000
  return t


def _setup(monkeypatch, fw: bytes | None, mask: int, **kw):
  monkeypatch.setattr(xcp_mod.cloudlog, "event", lambda name, **k: None)
  warnings: list[str] = []
  monkeypatch.setattr(xcp_mod.cloudlog, "warning", lambda msg, *a, **k: warnings.append(str(msg)))
  answer_flash = kw.pop("answer_flash", True)
  extra_mem = kw.pop("extra_mem", None)
  return XcpRadarLogger(_cp(fw), **kw), FakeRadar(mask, answer_flash=answer_flash, extra_mem=extra_mem), warnings


def _no_write_frames(radar: FakeRadar) -> None:
  assert not [p for p in radar.sent if p[0] in (0xF6, 0xF0)]
  # F8 resource 0x04 is the normal handshake (and its F7 unlock); resource 0x01 is the write resource
  assert not [p for p in radar.sent if p[0] == 0xF8 and p[2] == 0x01]
  assert len([p for p in radar.sent if p[0] == 0xF7]) == 1


def test_fw_part_rules():
  assert _radar_fw_part(_cp(TGV)) == TGV
  assert _radar_fw_part(_cp(None)) is None
  two = _cp(TGV)
  two.carFw.append(SimpleNamespace(ecu="fwdRadar", fwVersion=TBA))
  assert _radar_fw_part(two) is None
  two.carFw = [SimpleNamespace(ecu="fwdRadar", fwVersion=TGV), SimpleNamespace(ecu="fwdRadar", fwVersion=b"\x0e0438"),
               SimpleNamespace(ecu="engine", fwVersion=TBA)]
  assert _radar_fw_part(two) == TGV
  assert _radar_fw_part(SimpleNamespace(carFw=[SimpleNamespace()])) is None


def test_a_no_layout_fw_is_off_and_sends_nothing_extra(monkeypatch):
  logger, radar, _ = _setup(monkeypatch, TLA, SILENCED)
  _run(logger, radar, 800)
  assert logger.state == "READY"
  assert logger._rxl_state["state"] == "off"
  assert MASK_ADDR not in radar.f4_addrs()
  assert A150_MASK_ADDR not in radar.f4_addrs()
  assert not [p for p in radar.sent if p[0] in (0xF6, 0xF0)]
  assert len(radar.f4_addrs()) > 50


def test_a150_poll_only_reads_mask_and_aux_never_writes(monkeypatch):
  monkeypatch.setattr(xcp_mod, "RX_LISTEN_WRITES_ALLOWED", True)
  rows = []
  logger, radar, _ = _setup(
    monkeypatch, TBA, SILENCED,
    extra_mem={A150_MASK_ADDR: (0x80000000).to_bytes(4, "big"), A150_AUX_ADDR: (0x0001).to_bytes(2, "big")},
  )
  monkeypatch.setattr(xcp_mod.cloudlog, "event", lambda name, **k: rows.append((name, k)))
  _run(logger, radar, 400)
  assert logger._rxl_state["state"] == "poll_only"
  assert logger._rxl_state["mask"] == "0x80000000"
  assert logger._rxl_state["aux"] == "0x0001"
  assert not logger._rxl_active
  addrs = radar.f4_addrs()
  assert A150_MASK_ADDR in addrs
  assert A150_AUX_ADDR in addrs
  _no_write_frames(radar)
  last = [k for n, k in rows if n == "xcp_array_b_20hz" and "rx_listen" in k][-1]
  assert last["rx_listen"]["state"] == "poll_only"
  assert last["rx_listen"]["mask"] == "0x80000000"
  assert last["rx_listen"]["aux"] == "0x0001"


def _a150_state_mem(state_word: int) -> dict[int, bytes]:
  return {
    A150_MASK_ADDR: (0x80000000).to_bytes(4, "big"),
    A150_AUX_ADDR: (0x0001).to_bytes(2, "big"),
    A150_STATE_ADDR: state_word.to_bytes(2, "big"),
  }


def test_a150_state_word_read_only_rx_enable_set(monkeypatch):
  # 0x4001B172 carries bit RX_LISTEN_STATE_RX_BIT (0x0400) set -> rx_enable True. Must be a read-only SHORT_UPLOAD.
  monkeypatch.setattr(xcp_mod, "RX_LISTEN_WRITES_ALLOWED", True)  # even with writes allowed, poll-only must not write
  rows = []
  logger, radar, _ = _setup(monkeypatch, TBA, SILENCED, extra_mem=_a150_state_mem(0x0C00))
  monkeypatch.setattr(xcp_mod.cloudlog, "event", lambda name, **k: rows.append((name, k)))
  _run(logger, radar, 400)
  assert logger._rxl_state["state"] == "poll_only"
  assert logger._rxl_state["state_word"] == "0x0c00"
  assert logger._rxl_state["rx_enable"] is True
  reads = [(int.from_bytes(p[4:8], "big"), p[1]) for p in radar.sent if p[0] == 0xF4]
  assert (A150_STATE_ADDR, 2) in reads
  # the state word is read with SHORT_UPLOAD only; no DOWNLOAD/SET_MTA ever touches that address
  _no_write_frames(radar)
  last = [k for n, k in rows if n == "xcp_array_b_20hz" and "rx_listen" in k][-1]
  assert last["rx_listen"]["state_word"] == "0x0c00"
  assert last["rx_listen"]["rx_enable"] is True


def test_a150_state_word_rx_disabled_when_bit_clear(monkeypatch):
  # bit 0x0400 clear -> rx_enable False; still read-only.
  rows = []
  logger, radar, _ = _setup(monkeypatch, TBA, SILENCED, extra_mem=_a150_state_mem(0x0001))
  monkeypatch.setattr(xcp_mod.cloudlog, "event", lambda name, **k: rows.append((name, k)))
  _run(logger, radar, 400)
  assert logger._rxl_state["state_word"] == "0x0001"
  assert logger._rxl_state["rx_enable"] is False
  assert (A150_STATE_ADDR, 2) in [(int.from_bytes(p[4:8], "big"), p[1]) for p in radar.sent if p[0] == 0xF4]
  _no_write_frames(radar)
  last = [k for n, k in rows if n == "xcp_array_b_20hz" and "rx_listen" in k][-1]
  assert last["rx_listen"]["rx_enable"] is False


def test_tgv_never_reads_state_word(monkeypatch):
  # the TGV layout has no state_addr, so 0x4001B172 is never polled on a non-A150 radar.
  logger, radar, _ = _setup(monkeypatch, TGV, SILENCED)
  _run(logger, radar, 400)
  assert A150_STATE_ADDR not in radar.f4_addrs()


A150_TBL = 0x40017730
A150_TBL_ADDRS = [A150_TBL + 4 * i for i in range(17)]


def _a150_table_mem() -> dict[int, bytes]:
  tbl = bytearray(b"".join((0x11110000 + i).to_bytes(4, "big") for i in range(17)))
  tbl[A150_MASK_ADDR - A150_TBL:A150_MASK_ADDR - A150_TBL + 4] = (0x80000000).to_bytes(4, "big")
  return {A150_TBL: bytes(tbl), A150_AUX_ADDR: (0x0001).to_bytes(2, "big")}


def test_a150_table_sweep_reads_all_words_read_only(monkeypatch):
  monkeypatch.setattr(xcp_mod, "RX_LISTEN_WRITES_ALLOWED", True)
  logger, radar, _ = _setup(monkeypatch, TBA, SILENCED, extra_mem=_a150_table_mem())
  _run(logger, radar, 1500)
  st = logger._rxl_state
  assert st["state"] == "poll_only"
  assert st["table_sweeps"] >= 2
  reads = [(int.from_bytes(p[4:8], "big"), p[1]) for p in radar.sent if p[0] == 0xF4]
  for a in A150_TBL_ADDRS:
    assert (a, 4) in reads
  addrs = [a for a, _ in reads]
  n_mask, n_aux = addrs.count(A150_MASK_ADDR), addrs.count(A150_AUX_ADDR)
  n_tbl = len([a for a in addrs if a in A150_TBL_ADDRS and a != A150_MASK_ADDR]) + n_mask
  assert n_aux <= n_mask + 1
  assert n_tbl <= 5 * n_mask  # mask read + up to 4 table words per cycle; the mask word is also in the table
  assert len(st["table"]) == 17
  for i, a in enumerate(A150_TBL_ADDRS):
    want = 0x80000000 if a == A150_MASK_ADDR else 0x11110000 + i
    assert st["table"][f"0x{a:08x}"] == f"0x{want:08x}"
  assert not logger._rxl_active
  _no_write_frames(radar)


def test_a150_table_value_change_shows_after_next_sweep(monkeypatch):
  logger, radar, _ = _setup(monkeypatch, TBA, SILENCED, extra_mem=_a150_table_mem())
  t = _run(logger, radar, 1000)
  assert logger._rxl_state["table"]["0x40017764"] == "0x80000000"
  radar.mem[A150_TBL][A150_MASK_ADDR - A150_TBL:A150_MASK_ADDR - A150_TBL + 4] = bytes(4)
  _run(logger, radar, 800, t)
  assert logger._rxl_state["table"]["0x40017764"] == "0x00000000"
  assert logger._rxl_state["mask"] == "0x00000000"
  _no_write_frames(radar)


def test_a150_table_refused_counts_error_never_writes(monkeypatch):
  monkeypatch.setattr(xcp_mod, "RX_LISTEN_WRITES_ALLOWED", True)
  logger, radar, _ = _setup(monkeypatch, TBA, SILENCED, extra_mem=_a150_table_mem())
  real = radar.reply

  def reply(pkt):
    if pkt[0] == 0xF4 and int.from_bytes(pkt[4:8], "big") == A150_TBL:
      radar.sent.append(pkt)
      return b"\xFE\x25"
    return real(pkt)
  radar.reply = reply
  _run(logger, radar, 300)
  assert logger._rxl_state["errors"] >= 1
  assert not logger._rxl_active
  _no_write_frames(radar)


def test_tgv_never_reads_table(monkeypatch):
  logger, radar, _ = _setup(monkeypatch, TGV, SILENCED)
  _run(logger, radar, 800)
  assert logger._rxl_state["table"] == {}
  assert logger._rxl_state["table_sweeps"] == 0
  assert not [a for a in radar.f4_addrs() if A150_TBL <= a <= A150_TBL + 0x40]


def test_a150_table_in_20hz_event(monkeypatch):
  rows = []
  logger, radar, _ = _setup(monkeypatch, TBA, SILENCED, extra_mem=_a150_table_mem())
  monkeypatch.setattr(xcp_mod.cloudlog, "event", lambda name, **k: rows.append((name, k)))
  _run(logger, radar, 1000)
  last = [k for n, k in rows if n == "xcp_array_b_20hz" and "rx_listen" in k][-1]
  assert len(last["rx_listen"]["table"]) == 17
  assert last["rx_listen"]["table"] is not logger._rxl_state["table"]
  assert last["rx_listen"]["table_sweeps"] >= 1


def test_listen_rx_false_is_off_even_with_layout(monkeypatch):
  logger, radar, _ = _setup(monkeypatch, TGV, SILENCED, listen_rx=False)
  _run(logger, radar, 400)
  assert logger._rxl_state["state"] == "off"
  assert MASK_ADDR not in radar.f4_addrs()


def test_b_silenced_checks_flash_then_deaf_without_writes(monkeypatch):
  _fake_layout(monkeypatch)
  assert xcp_mod.RX_LISTEN_WRITES_ALLOWED is False
  logger, radar, warnings = _setup(monkeypatch, TGV, SILENCED)
  t = _run(logger, radar, 400)
  assert logger._rxl_state["state"] == "deaf"
  assert logger._rxl_state["mask"] == "0x00000102"
  assert not logger._rxl_active
  addrs = radar.f4_addrs()
  assert addrs.count(MASK_ADDR) >= 2  # the poll and the re-read
  assert [a for a in addrs if a in (0x1000, 0x1007, 0x2000)] == [0x1000, 0x1007, 0x2000]
  _no_write_frames(radar)
  assert len([w for w in warnings if "receive group is off" in w and "not enabled" in w]) == 1
  # later silenced polls: no flash re-check, state stays deaf, polling continues, warning not repeated
  n_flash, n_mask = len([a for a in addrs if a < 0x4000_0000]), addrs.count(MASK_ADDR)
  _run(logger, radar, 500, t)
  addrs = radar.f4_addrs()
  assert len([a for a in addrs if a < 0x4000_0000]) == n_flash
  assert addrs.count(MASK_ADDR) > n_mask + 2
  assert logger._rxl_state["state"] == "deaf"
  _no_write_frames(radar)
  assert len([w for w in warnings if "receive group is off" in w]) == 1
  # the radar starts listening: state follows
  radar.mem[MASK_ADDR][:] = LISTENING.to_bytes(4, "big")
  _run(logger, radar, 300, t + 5_000_000_000)
  assert logger._rxl_state["state"] == "listening"


def test_b_state_in_20hz_event(monkeypatch):
  _fake_layout(monkeypatch)
  rows = []
  logger, radar, _ = _setup(monkeypatch, TGV, SILENCED)
  monkeypatch.setattr(xcp_mod.cloudlog, "event", lambda name, **k: rows.append((name, k)))
  _run(logger, radar, 400)
  last = [k for n, k in rows if n == "xcp_array_b_20hz" and "rx_listen" in k][-1]
  assert last["rx_listen"]["state"] == "deaf"


def test_c_crc_mismatch_never_writes(monkeypatch):
  _fake_layout(monkeypatch, bad_crc=True)
  monkeypatch.setattr(xcp_mod, "RX_LISTEN_WRITES_ALLOWED", True)  # even with writes allowed, a mismatch must not write
  logger, radar, warnings = _setup(monkeypatch, TGV, SILENCED)
  t = _run(logger, radar, 400)
  assert logger._rxl_state["state"] == "fw_mismatch"
  assert not logger._rxl_enabled
  _no_write_frames(radar)
  n = radar.f4_addrs().count(MASK_ADDR)
  _run(logger, radar, 400, t)
  assert radar.f4_addrs().count(MASK_ADDR) == n  # feature off: no more polls
  _no_write_frames(radar)
  assert any("not the analyzed build" in w for w in warnings)


def test_d_writes_allowed_full_sequence_matches_panda_allowance(monkeypatch):
  _fake_layout(monkeypatch)
  monkeypatch.setattr(xcp_mod, "RX_LISTEN_WRITES_ALLOWED", True)
  logger, radar, _ = _setup(monkeypatch, TGV, SILENCED)
  _run(logger, radar, 500)
  assert [p for p in radar.sent if p[0] == 0xF6] == [bytes.fromhex("F600000040 01E81F".replace(" ", ""))]
  assert [p for p in radar.sent if p[0] == 0xF0] == [bytes.fromhex("F001820000000000")]
  assert len([p for p in radar.sent if p[0] == 0xF8 and p[2] == 0x01]) == 1
  assert len([p for p in radar.sent if p[0] == 0xF7]) == 2  # handshake unlock and the write-resource unlock
  assert logger._rxl_state["state"] == "listening"
  assert logger._rxl_state["writes"] == 1
  assert logger._rxl_state["mask"] == "0x00000182"
  assert bytes(radar.mem[MASK_ADDR]) == LISTENING.to_bytes(4, "big")


def test_e_listening_poll_runs_no_sequence(monkeypatch):
  _fake_layout(monkeypatch)
  logger, radar, _ = _setup(monkeypatch, TGV, LISTENING)
  _run(logger, radar, 400)
  assert logger._rxl_state["state"] == "listening"
  assert MASK_ADDR in radar.f4_addrs()
  assert not [a for a in radar.f4_addrs() if a < 0x4000_0000]
  _no_write_frames(radar)


def test_f_three_step_timeouts_disable(monkeypatch):
  _fake_layout(monkeypatch)
  logger, radar, warnings = _setup(monkeypatch, TGV, SILENCED, answer_flash=False)
  _run(logger, radar, 1000)
  assert logger._rxl_state["state"] == "disabled"
  assert logger._rxl_state["errors"] == 3
  assert not logger._rxl_enabled
  assert logger.handshake_timeout_count == 0  # RXL timeouts are not handshake timeouts, session stays up
  assert logger.state == "READY"
  _no_write_frames(radar)
  assert any("turned off for this drive" in w for w in warnings)


def test_reset_clears_sequence_and_poll_clock(monkeypatch):
  _fake_layout(monkeypatch)
  logger, radar, _ = _setup(monkeypatch, TGV, SILENCED)
  _run(logger, radar, 150)
  with logger._lock:
    logger._rxl_active, logger._rxl_stage = True, "flash"
    logger._rxl_state["state"] = "checking"
    logger._clear_session_locked("NEED_CONNECT")
  assert not logger._rxl_active and logger._rxl_stage is None and logger._rxl_last_poll_ns == 0
  assert logger._rxl_state["state"] == "polling"
