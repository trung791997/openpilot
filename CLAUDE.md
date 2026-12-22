# CLAUDE.md (car branch)

This is a **car branch**: `night-star7-longradar` and `night-star7-vasm-jetson` are what Peter's
car runs. Its working contract is in this branch: `BRANCH_CONTRACT.md`, `STATUS.md` and `DECISIONS.md`,
started fresh on 2026-11-06. Read them before editing control code here.
For past fixes and D-numbers Peter mentions, see `STATUS-archive.md` and `DECISIONS-archive.md`
(frozen copies from `ns-bosch-radar-testing` @ 84af40f039; read-only history, not this branch's status).

Short version, in priority order:

1. This is **longitudinal and lateral control on a car that gets driven.** Never call a change
   safe or working without the word *static*, *replay*, or *limited road evidence*.
2. **Deleting a radar point is more dangerous than publishing a degraded one.** When a gate is
   uncertain, publish a bound and coast nothing.
3. The constants in `opendbc_repo/opendbc/car/honda/radar_interface.py` each carry the evidence
   that set them. **Read the comment block before changing a number.**
4. **Nothing goes to the car without Peter.** Do not push to this branch unless Peter asked for it.
5. The checked-in `.so` files are **aarch64**; a test that "cannot run here" is usually that.
6. **"Radar" on this car means the Bosch-A camera's object list.** `0x280`–`0x2FF` is sent by the
   windshield camera; the radar's own detections never reach CAN. When Peter says radar, read it as the
   camera's object list. "Radar vs vision" checks are camera against camera. See
   `docs/BOSCH_A_OBJECT_LIST_IS_CAMERA.md`.
7. More than one agent works this repo. Run `git log --oneline -10` and `git status` before
   editing. Commit as `YYYY-MM-DD <what changed>`. Never commit `.claude/compact-state*.md`.
8. **Reading logs: use rlogscan (Mac) under the rules in `docs/RLOGSCAN.md`.** Konik logs stay in memory, the
   dongle ID and Konik token are never printed, and `rlogscan info` must match this branch's cereal.
9. **Run the `ponytail-review` skill on every change before it is pushed** (Peter, 2026-12-22). Fix every "Must fix" first,
   then re-test and re-review. Report the verdict with the push. No skill available: say so and do its checklist by hand.

# Opus-orchestrator workflow (when the session model is Opus)

If your session runs on Opus, Opus plans, splits the work and verifies it; the agents in
`.claude/agents/` do the implementation: `implementer` (Sonnet, bounded code and scripts),
`runner` (Haiku, commands, tests, inventories), `verifier` (Sonnet, read-only re-checks of a
worker's claims). One bounded question per brief; never accept a report without checking it.
Opus keeps architecture, safety judgment, final review, git, pushes, GitHub posts and any device
action. A worker costs a roughly fixed ~500k input tokens (measured 2026-12-16), while direct work re-reads the main context on every call: with the main context under ~80k do tasks up to ~10 calls directly; over ~80k (or for big files/logs) delegate anything over ~3 calls; never delegate a 1-2 call job. Do not start
Opus or Fable workers unless a Sonnet worker has already failed. Other models: ignore this section.
