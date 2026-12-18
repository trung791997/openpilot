# Wireless Android Auto into the HU emulator (findings, 2026-12-18)

Goal: get a real phone's Android Auto running into the API 17 head-unit emulator (`hu17`) on the Mac,
so wireless-AA changes can be tested off-car. Evidence labels: VERIFIED = seen in our own capture;
INFERRED = reasoning, not tested; UNRESOLVED = open.

The WAA hook code (`Waa.java`, `WaaBridge`) lives on branch `worker/waa-m1`, not on this branch.

## Bluetooth route (blocked)
- VERIFIED: the phone's log shows `WIRELESS_SETUP_FAILED_TO_START_NO_HFP_FROM_HU_PRESENCE`. Gearhead
  wants an HFP connection from the "head unit" before it opens the wireless projection (WPP) RFCOMM channel.
- The Mac Bluetooth helper was changed to advertise WPP (RFCOMM ch 22) plus an HFP hands-free record.
- VERIFIED: pairing the phone with the Mac failed every time (Mac-initiated `IOBluetoothDevicePair`, 4 tries,
  and via System Settings). The phone went BOND_BONDING -> BOND_NONE after ~30 s (auth failure), and the Mac
  returned err 31. The phone does not list the Mac in its scan.
- UNRESOLVED: HFP connect, WPP open, Wi-Fi start over this route were never reached.

## TCP route (reached onConnected)
No Bluetooth. Phone: Android Auto developer settings -> "Start head unit server" (the phone listens on
TCP 5277). A Mac script dials the phone's port 5277 and the emulator's redirected port 5288, and pumps bytes
between them. The emulator runs the stock AndroidAuto apk/odex; the Xposed `waa` hook listens on the
abstract socket `@waa_gal` and starts the TCP transport.

- VERIFIED (emulator `/dev/log/main`): bridge `TCP accept`, `bridged TCP client to localabstract:waa_gal`;
  HU `startConnectionEstablishing dispatched`, `TcpTransport created`, `AndroidAutoService.onConnected ... connected`.
- VERIFIED: the relay then carried 0 bytes each way, and ~6 s later the HU logged
  `finishGAL error=INTERNAL_ERROR`, `state=STOP`.
- INFERRED (untested): `AndroidAutoService.initializeServices` waits on 11 `ServiceConnectionBind` latches;
  some never complete in the emulator (count stuck), so the HU never sends `VERSION_REQUEST`.
- INFERRED: `ClockSyncServiceManager` NPEs are emulator noise.
- A smali patch adding an `ACTION_START_TCP` path segfaulted and was rolled back; the emulator is on stock apk/odex.

## Next
1. In the hook, log the component name of every `ServiceConnectionBind`, to find which binds never finish.
2. Stub the missing bind(s) in the emulator and retry the TCP route until `VERSION_REQUEST` goes out.
3. Bluetooth pairing stays parked until there is a new idea (try pairing started from the phone with the Mac discoverable).

After a run, take the phone out of Android Auto developer mode / head unit server if it is no longer needed.
