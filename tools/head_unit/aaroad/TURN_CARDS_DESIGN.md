# Android Auto turn cards on the cluster map: design (no code written)

Status: design only, 2026-12-16. Nothing installed, nothing run on the head unit (HU). Labels: VERIFIED = read in code (file:line), INFERRED = follows from code or logs but not proven, UNRESOLVED = unknown.

## Summary

The cluster map (MapView, running inside the externaldisplay process) already draws a turn card from `Feed.nav` (a `Feed.Nav` with type, modifier, text, road, distance, timestamp). That card is fed today only by the comma's JSON datagrams. The cheapest route is to make the Android Auto (AA) app build the same `Feed.Nav` from its own next-turn callbacks and send it to the map over the local socket that already links the two processes. No externaldisplay app code is needed for that.

## 1. Data source options, ranked

**(a) Hook inside the AA app (pid 1734), send to the map over the existing socket. RECOMMENDED.**
- Hook point: `NavigationFocusManager` (`com.mitsubishielectric.ada.app.androidauto.navigation.NavigationFocusManager`), which aaroad already hooks. VERIFIED: `onNextTurn(String,int,int,byte[],int,int)` at Hook.java:140ish (`findAndHookMethod(nfm, "onNextTurn", String.class, int.class, int.class, byte[].class, int.class, int.class ...)`); `onNextTurnDistance(int,int,float,int)` and `onStatus(int)` at Panel.java:50 and :65 (Panel is disabled but the signatures were hooked on the HU earlier; Hook.java:140 hooks onNextTurn live).
- Fields: road/instruction text (arg0, VERIFIED, already logged by Hook), event code and side (the NFM fields `mEvent` and `mTurnSide` are read at Panel.java:36-37, shown as enum names such as TURN, LEFT, RIGHT; VERIFIED they exist, VERIFIED the enum names Panel maps), image bytes (arg3, INFERRED to be the phone's PNG; format UNRESOLVED), turnNumber (arg4, roundabout exit number, Panel.java:36 uses it), turnAngle (arg5, Panel.java:36), distance metres (onNextTurnDistance arg0, Panel.java:52), time seconds (arg1, INFERRED from the GAL signature `navigationNextTurnDistanceCallback(int distanceMeters, int timeSeconds, int, int)`, NavigationStatusCallbacks.java:8), status ACTIVE/INACTIVE (`mStatus`, Panel.java:70; AndroidAutoServiceConst ACTIVE=1, INACTIVE=2, lines 5 and 11).
- Transport to pid 1605: VERIFIED the map process already connects to a local abstract socket served inside the AA process (`VendorTunnel.SOCKET_NAME = "aaroad.aa_feed"`, VendorTunnel.java:17; client side Feed.java:262; frames are `[u16 length][bytes]`, VendorTunnel.java:~91-94). The AA-side server and the map-side client are both live today. A new JSON message type (e.g. `{"t":"aanav",...}`) on that socket reaches `Feed.handleBytes` with no new IPC, no broadcast, no new permission. Whether handleBytes ignores unknown types cleanly is INFERRED (needs a read when coding).
- Risk: the 2026-11-07 hang was caused by Panel's *broadcasts* to Honda Hack (DASH_MAP_LOG.md:95), not by hooking these methods. This design sends nothing to Honda Hack.

**(b) Hook the AIDL listener in pid 1605.** The cluster app registers an `IAndroidAutoServiceListener` with the AA service (INFERRED from the 1605 log line `ANDROID_AUTO_NAVIGATION_NEXT_TURN_DISTANCE arg1:0`). The listener carries only `onNotifyNavigationNextTurn(int,int,int,String)`, `onNotifyNavigationNextTurnDistance(int)`, `onNotifyNavigationStatus(int)` (IAndroidAutoServiceListener.java:221-225, VERIFIED). Four fields only: no angle, no turn number, no image, no time. The int meanings of the first three args are UNRESOLVED (the Stub body did not decompile). Worse than (a) and needs the externaldisplay code to find the class. Keep only as a fallback.

**(c) Hook ContentsManager.execute in 1605.** VERIFIED to exist from logs (`ContentsManager.execute(1023):Const.HandlerId.ANDROID_AUTO_NAVIGATION_NEXT_TURN_DISTANCE arg1:0`). The full list of `ANDROID_AUTO_NAVIGATION_*` HandlerIds and their payloads is UNRESOLVED: no externaldisplay code is on this Mac, and a search of `~/hu-emulator-capture` for `ANDROID_AUTO_NAV` finds nothing beyond what Peter's live log showed. Only `..._NEXT_TURN_DISTANCE` (id 1023, arg1 observed as 0) is known. Presumably sibling ids exist for NEXT_TURN and STATUS (INFERRED by name only). Do not rely on this until the class is read.

**(d) Read the physical-cluster B-CAN TBT** (NavigationApService, `onBCanTBTReplyGuideInfo`). The cluster shows no arrow today and the replies are cluster acknowledgements, not data. Rejected.

## 2. Mapping GAL events to icons

Event codes VERIFIED, AndroidAutoServiceConst.java:5-28: 1 DEPART, 2 NAME_CHANGE, 3 SLIGHT_TURN, 4 TURN, 5 SHARP_TURN, 6 U_TURN, 7 ON_RAMP, 8 OFF_RAMP, 9 FORK, 10 MERGE, 11 ROUNDABOUT_ENTER, 12 ROUNDABOUT_EXIT, 13 ROUNDABOUT_ENTER_AND_EXIT, 14 STRAIGHT, 16 FERRY_BOAT, 17 FERRY_TRAIN, 19 DESTINATION; side 1 LEFT, 2 RIGHT, 3 UNSPECIFIED; 0 UNKNOWN. This matches the list in the brief. Code 15 and 18 are not defined there (UNRESOLVED; treat as straight).

Plan: translate (event, side, angle, turnNumber) into the Mapbox style `type` / `modifier` that `Turn.icon` / `Turn.nearest` (Turn.java:15, :35) and `NavArrow` (NavArrow.java) already turn into the car-screen PNGs, so the AA card is pixel-identical to the comma's. Proposed table (INFERRED, to be tested):

| GAL event | type | modifier |
|---|---|---|
| 1 depart | depart | side |
| 2 name change | new name | straight |
| 3 slight | turn | slightLeft / slightRight |
| 4 turn | turn | left / right |
| 5 sharp | turn | sharpLeft / sharpRight |
| 6 u-turn | turn | uturn |
| 7 on ramp | on ramp | side |
| 8 off ramp | off ramp | side |
| 9 fork | fork | side |
| 10 merge | merge | side |
| 11, 12, 13 | roundabout | side; `exit` = turnNumber, `degrees` = turnAngle (RoundaboutIcon already draws the ring from these, Turn.java:isRoundabout) |
| 14 straight | continue | straight |
| 16, 17 ferry | continue | straight (no ferry art; UNRESOLVED if wanted) |
| 19 destination | arrive | side |

Phone image bytes: not needed for v1. Reason: reusing the existing arrows keeps one look and avoids decoding a bitmap of unknown size and format (UNRESOLVED) on the map's UI thread. Optional later: log the length and first 8 bytes of arg3 once to learn whether it is PNG (89 50 4E 47) and its size.

## 3. Card layout and behaviour

- Reuse `MapView.cards()` (MapView.java:3355ff): it already draws arrow, distance, road, lanes and the "then" line from a `Feed.Nav`. No new drawing code, so no new fonts or paint objects.
- Distance: `Turn.distance(meters, metric)` (Turn.java:~62) gives ft in 10/50 ft steps below 1000 ft, then miles with one decimal under 10 mi. The brief asked for "ft under 0.1 mi, then mi with 1 decimal"; the existing function is slightly finer (ft up to 1000 ft, about 0.19 mi). Recommend keeping the existing one so both sources agree.
- Road name: use `Hook.street(raw)` (Hook.java:~178) to strip instruction text. Never log road names: the existing Hook log line prints them (Hook.java "aaroad: street ..."), so the new path must log only event code, side, distance bucket.
- Hide rules: `turnNav()` already drops the card 3 s after the last update (MapView.java:3522, NAV_STALE_MS = 3000); AA repeats the turn about once a second (Hook.java comment), so this is enough. Also clear `Feed.nav` immediately when status becomes INACTIVE (2).
- Conflict with the comma: both sources write `Feed.nav`. Rule: the comma wins when its state is fresh (it is the lateral/long truth for the route the car follows); AA nav is shown only when the comma sends none. UNRESOLVED: Peter may prefer AA to win while AA is navigating (see questions).

## 4. Lag mitigation

- The map already caps frames adaptively: `Perf.Pace` FAST_MS 33 (30 fps), SLOW_MS 42 (24 fps), switching on measured cost (Perf.java:13-16; used at GlRoads.java:326, 587-589). The "~44 fps" figure is a SurfaceView layer measurement and is INFERRED to be this map; it exceeds the 33 ms cap, so it may be a different layer (UNRESOLVED; measure before assuming the map is the cause).
- Option: while AA is the foreground video source and navigating, force `Pace` to a 66 ms cap (15 fps; MapView FRAME_MS is already 66, MapView.java:221) or switch to card-only (hide the GL layer via the existing `gpu.setShown(false)`, Meter.java). Needs only a static flag set by the new AA message.
- Detecting AA foreground: INFERRED options, in order of cheapness: (1) the AA nav status message itself (ACTIVE) plus the existing "AA channel feed active" state (`aaActive()`, Feed.java:~280); (2) `Feed.aaSeenAt` freshness. A true foreground check would need 1605 hooks that are UNRESOLVED without the externaldisplay code. Recommend (1) as a heuristic and a switch file (`/data/local/tmp/aaturn.txt`, same pattern as NavFake and Cast) for "off / card / card+slow".

## 5. Test plan

Static (desktop): pure-Java unit test for the event-to-(type,modifier) table and distance formatting, in `test/` beside TurnTest; every event code 0-19 times sides 1-3; assert `Turn.icon` finds an arrow file (not FALLBACK) for each. Replay: extend `desktop/replay` with a synthetic AA message sequence (status active, 6 turns, distance countdown, status inactive) and check the card against the stale rule at 3 s.
On the HU (needs Peter's OK; install requires an HU reboot):
1. `adb logcat | grep -E "aaroad: (aanav|meter map added|AA channel)"` after boot: map added, AA channel connected.
2. Start Google Maps on AA: expect `aaroad: aanav status 1` and `aaroad: aanav turn ev=<n> side=<n> dist=<bucket>` (no road names).
3. Look at the cluster: card shows the arrow and distance; photo it (CLAUDE.md 5C: presentation must be viewed, not only logged).
4. Stop guidance: card gone within 3 s, `aanav status 2`.
5. Regression: Panel stays off, no `map tick quiet` lines (DASH_MAP_LOG.md:95 failure signature).

## 6. Open questions for Peter

1. When both the comma and AA navigate, which card shows? (default proposed: comma first).
2. Is v1 allowed to ignore the phone's image and use the car-screen arrows?
3. Lag: want card-only mode during AA nav, or only a lower frame cap? Is the lag seen on the map or on the AA video?
4. Ferry events (16, 17): straight arrow acceptable?
5. May a debug log of event/side/distance (no road) be left on for the first drive?

## UNRESOLVED items and files to pull

- externaldisplay code: not on this Mac. Pull from the HU: `/vendor/app/ExternalDisplayOutService.apk` (package `com.mitsubishielectric.ada.app.externaldisplay`, from `~/hu-emulator-capture/fs/packages.txt`), plus its odex under `/vendor/app/oat/` if present, and `/vendor/app/ExternalDisplayApService.apk` (`...appservice.externaldisplay`) for the service side. Needed for: the full ANDROID_AUTO_NAVIGATION_* HandlerId list and payloads, `ContentsManager` class name, how 1605 registers the AIDL listener.
- NavigationFocusManager is not in the decompiled output in `/private/tmp/claude-501/s/hookfix/jfb/sources`; its field names come only from aaroad's own hooks. Pull/decompile `/vendor/app/AndroidAuto.apk` fully to confirm `mEvent`, `mTurnSide`, image handling.
- Image byte format of arg3 (PNG or other), meaning of AIDL ints (b), codes 15 and 18, whether the 44 fps layer is the map, and how `Feed.handleBytes` treats an unknown JSON type.
