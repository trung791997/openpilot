# rlogscan and xcp_rlogscan: rules for reading this car's logs

Written 2026-12-21. `rlogscan` (0.1.0, a uv tool) reads openpilot rlogs through a C++ capnp reader, many times faster
than Python `LogReader`. `xcp_rlogscan.py` is our wrapper for the fields rlogscan's own `dump` command cannot read.
Both live on Peter's Mac only. Neither is installed on the comma; do not install them there without Peter.

## Where things are (Mac)

| What | Path |
|---|---|
| CLI | `~/.local/bin/rlogscan` (`rlogscan --help`, `rlogscan info`) |
| Its Python (use this one for scripts) | `~/.local/share/uv/tools/rlogscan/bin/python` (3.14; system `python3` is too old for parts of the repo, e.g. `zip(strict=)`) |
| XCP wrapper | `~/radar-build/aux/xcp_rlogscan.py` |
| Planner and brakes in a time window | `~/radar-build/aux/plan_brake_rlogscan.py` |
| Close-range vision-lead stretches plus planner response | `~/radar-build/aux/vision_handoff_rlogscan.py` |
| Konik streaming helper | `~/.local/lib/konik_stream.py` (token: `~/.comma/auth-konik.json`) |

## Rules

1. **Konik logs stay in memory.** Load Konik segments only through `xcp_rlogscan._load` / `_sources`
   (`konik:ROUTE[:segs]`, e.g. `konik:000001d0--51b2fb9345:6-7`): they are downloaded and decompressed into memory and
   handed to `Log(raw=...)`. Never write an rlog, qlog or any raw log bytes to disk on the Mac. Only derived CSVs or
   tables may be written.
2. **Never print the dongle ID or the Konik token.** Give the route without the dongle; `_sources` resolves the
   account's only device itself. Pipe output through `sed -E 's/[0-9a-f]{16}/****/g'` as a second guard.
3. **Check the reader matches the branch's cereal.** `rlogscan info` names the openpilot commit the reader was built
   against. After a cereal schema change (new `xcpRadar`, `starpilotRadarState` or other fields), rebuild with
   `rlogscan build` against this checkout before trusting results. A field the schema lacks is dropped silently by
   `xcp_rlogscan._get`, so a missing column means an out-of-date reader, not a missing signal.
4. **Use `xcp_rlogscan.py` for XCP and list fields.** `rlogscan dump` reads numbers only and one list element at a
   time, so it cannot read `xcpRadar.targets` or the Text fields (`stage`, `fwStage`, `confBand`). For those, and for
   `radarState.leadOne/leadTwo` with `starpilotRadarState.xcpLeadAccel`, use `xcp_rlogscan.py` or import its
   `_load`, `_get` and `_sources` (as the two scripts above do).
5. **rlogscan reads what was logged; it does not replay.** Questions about what radard *would* publish under
   different code (A/B anchor tests, gate changes) need a replay (`gate_replay.py` on the device, or the Konik
   replay in `~/radar-build/anchor-replay`). Use rlogscan for what the car actually did: published leads, planner,
   actuators, brakes and driver inputs.
6. **Times.** `Log.get` returns logMonoTime in seconds. To line up with a replay pickle, use the pickle's
   nanosecond `t` (logMonoTime) and compare in ns, not "seconds since the route started", which depends on which
   message was first.
7. **Long jobs.** On the Mac, run anything over ~50 s with the background-job tool (start_job / job_status), not a
   blocking command. Use `-j 4` for Konik routes; the limit is the network.
8. **Evidence wording.** rlogscan output is the car's own log, so it is road evidence of what happened on that
   drive. Say which route and code commit it came from (`initData.gitCommit`), and keep it apart from replay
   results.
