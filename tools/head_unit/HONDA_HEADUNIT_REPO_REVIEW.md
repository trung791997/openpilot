# Review of JamesL787/honda_headunit (2026-12-15)

Method: shallow clone (46 commits, full history, all by JamesL787, 2026-12-13 to 2026-12-14) read statically. Nothing built or run.
Labels: VERIFIED = read in the repo (path:line). INFERRED = my reading. Line refs are to the cloned HEAD (b4a9b49).
Paths are relative to the repo root. `W` = `clarity/wcp/README.md`, `N` = `clarity/NOTES.md`, `P` = `clarity/wcp/headunitwireless-clarity.patch`.
The repo holds no IPs, MACs, passwords or keys. `local.conf` (hotspot password, phone BT address) is gitignored, and only `local.conf.example` with placeholders is committed. The MFi certificate is kept out of git (W:18-19).

## Summary

- The target is a Honda Clarity head unit (MY16ADA "Andromeda", Mitsubishi Electric ADA platform, Tegra 3, Android 4.2.2 / API 17, root via `/system/xbin/su`), N:2-5. Peter's Civic HU may be the same Mitsubishi family. That is INFERRED. The facts we already hold match: BlueZ 4, the Honda HFT service, wl18xx Wi-Fi, 5 GHz ch 149-165 only.
- James built wireless CarPlay on this platform and got it working on the car on 2026-12-14. Picture, touch, music, nav voice, Siri and steering keys all work (W:50-126). It uses the car's own MFi chip and a RAM-only root `app_process`. It is not a pairing-time SDP problem like ours, because for CarPlay the HU is the RFCOMM client (see Contradictions).
- AP+STA concurrency is proven on the same wl18xx chip. A virtual `ap0` interface is created beside `wlan0` with raw nl80211 (`clarity/wcp/native/nlif.c`). Stock `/system/bin/hostapd` v2.1 and `dnsmasq` run on `ap0`. A 2.4 GHz AP must use the STA's channel. A 5 GHz AP on ch 149 beside a 2.4 GHz STA also beaconed (W:50-66). This is the most directly reusable result.
- He found a stock Honda switch that frees the iPhone's iAP2 RFCOMM channel from Honda's own Bluetooth stack: `IAvApService.disableWiap()` (binder tx 0xd6) and `enableWiap()` (0xd7), in memory only (W:29-40). This is probably relevant to our flaky pairing while the bridge runs, and to the phone not reaching our RFCOMM service. It is INFERRED, because his case is the iPhone's iAP2 and ours is AA.
- Audio only comes out of the speakers if STREAM_MUSIC is used and Honda's source is switched to 43 "Third party" by taking audio focus (W:81-89, 90-99). This is directly relevant to our AA audio work.
- Honda's `PackageManager` refuses `pm install` on the emulator image (W:142-144), and James avoids installing anything. He uses `/dev/rg` tmpfs, `app_process` and a bind-mounted odex (N:189-203). He explicitly does not use Honda Hack or Xposed. This contradicts the assumption that an installed APK/Xposed approach is the only route.
- Jungo `jmcs` (native, `/system/bin/jmcs`) owns CarPlay and Android Auto on this unit, including AA navigation callbacks and AA Bluetooth pairing (N:119-141). It contains no wireless AA or wireless CarPlay code.
- The repo holds source, notes, a patch against a GPL upstream, and an emulator build. It holds no firmware images, APKs or `.so` files (`.gitignore` excludes them). The 7 GB dump lives outside the repo.

## Repo map

| Path | What | Lang |
|---|---|---|
| `README.md` | Layout, rules, emulator tooling | md |
| `clarity/NOTES.md` | Hardware, storage map, services, TBT/cluster findings | md |
| `clarity/dump/` | Read-only eMMC/NOR dump tools (`hud_device.sh`, `clarity_hu_dump.py`) | sh/py |
| `clarity/probes/` | One-off root probes | sh |
| `clarity/emu/` | Apple-Silicon emulator of the HU's `/system` (custom ranchu kernel, syscon FIFO stand-in, mocks) | sh/java/c |
| `clarity/hooks/` | `rg_hook` (LD_PRELOAD into jmcs for iAP2 route guidance) and `edos/` (RAM-only odex injection into ExternalDisplayOutService) | c/java |
| `clarity/re/` | RE notes: cluster feasibility, TBT mapping, RDX route guidance spec, plan | md/py |
| `clarity/wcp/` | `rg_wcp` wireless CarPlay: README, scripts, native helpers, `headunitwireless-clarity.patch` (89 KB) on NineThree/HeadUnitWireless-CarPlay at the commit in `UPSTREAM_COMMIT` | sh/c/kt (patch) |
| `rdx/` | Pointer to an Acura RDX project (Denso, Android 5.1.1). Not relevant to us | md |

Commit cadence: about 46 commits in 36 hours. The notes are dated and mark each step "emulator-proven" or "car". Most claims say which one they are.

## Findings by area

### 1. Platform identity (matches ours)
- MY16ADA, Mitsubishi ADA, Tegra 3 (4x A9), Android 4.2.2, kernel 3.1.10+, bootloader 1.10_20180405, root at `/system/xbin/su` (N:2-5). VERIFIED. This matches our Mitsubishi-built Android 4.2.2 rooted HU.
- Storage: 64 MiB SPI NOR (bootloader, recovery, boot) plus 7200 MiB eMMC: `/system` (p3), `/system/vendor` (p2), `/data` (p9), `/cache` (p1) (N:9-14). VERIFIED. `/system` is ro and James restores it only from raw partition images (README:19-20 style rules).
- Display 1 is the instrument cluster: "HDMI Screen" 800x480, FLAG_SECURE, owned by `app.externaldisplay` (N:20-26). Adds to our "display/dash/map UI" interest. Relevant to the Peter dash-map work.

### 2. Bluetooth / BlueZ / HFT
- Android framework is BlueZ-era (not Bluedroid). `BluetoothAdapter.getDefaultAdapter()` null caused NPEs in AvApService and `HftApServiceReceiver.setPairingList` in the emulator (N:84-89). VERIFIED. Matches our "BlueZ 4 + Honda HFT".
- On the real car: adapter enabled, name `HandsFreeLink`, usable as root from `app_process` (W:22-23). VERIFIED. The stack ships `bluetoothd`, `dbus-daemon`, `sdptool`, `rfcomm` (`clarity/re/native_wireless_carplay_plan.md:23-24`). VERIFIED (listing only, not exercised on the car).
- Honda's own code holds the iPhone's iAP2 RFCOMM channel: `MediaCoreService` (process `...mcservice`, `/vendor/app/MediaCoreService.odex`) is the only code with the UUID (`RFCOMM_WIAP_UUID`). `bluetoothConnect(transportType 0=WIAP / 1=Pandora, ...)` opens RFCOMM and bridges to jmcs over local sockets. The caller is `AV.odex` `DeviceManager.updateBluetoothConnection`, which calls `connectWiap(addr)` with retries whenever HFP or A2DP connects, unless `mEnableWiap` is false (W:29-39). VERIFIED (static RE, as the README states).
- Off switch: `IAvApService.disableWiap()` 0xd6 / `enableWiap()` 0xd7 on action/descriptor `com.mitsubishielectric.ada.appservice.avapservice.IAvApService`. In-memory only, reset on reboot or AV restart. No stock app calls it (W:35-39). The call is made from a root `app_process` via `ActivityManagerNative.peekService` (P:457-478). VERIFIED. The same `IAvApService` has a read-only tx 0x30 returning display mode (1 day, 2 night) (P:153, W:167-168).
- Cost of disabling: loses Honda's iAP-over-BT features (HondaLink, Pandora, Aha) while off (W:39-40). VERIFIED.
- Wired AA Bluetooth in jmcs is `ANDR_AUTO_BT_IFACE_*` (wired-AA pairing); no wireless AA (N:140). VERIFIED.
- Observed CarPlay discovery: the iPhone's SDP shows "Wireless iAP v2" UUID `00000000-deca-fade-deca-deafdecacafe` on RFCOMM channel 1 (W:23-24). The car (our receiver) connects out to the phone. VERIFIED (log-derived claim in README).
- Nothing in the repo shows the HU registering its own SDP record or accepting an inbound RFCOMM connection, and nothing on SDP caching at pairing time. VERIFIED by absence (grep for `listenUsingRfcomm`, `sdp`, `uuid` in the patch finds only the phone-side SDP note).
- Nothing on why pairing becomes flaky while a bridge runs. The only hint is the AvApService `connectWiap` retry behaviour above (INFERRED link).

### 3. Wi-Fi / hostapd / wl18xx concurrency
- Chip: WiLink 8 wl18xx, chip.id 0x6030111, fw Rev 8.9.0.0.39, driver ol_r8.a9.14, `enable_11a = 1`. 2.4 GHz ch 1-11; 5 GHz only 5745-5825 MHz (ch 149-165) enabled, ch 36-140 Disabled (debugfs `ht40allow_map`) (W:61-63). VERIFIED. This agrees with our "5 GHz ch 149-165 capable".
- `nlif add wlan0 ap0 ap` creates a second interface via nl80211 `NEW_INTERFACE` (type AP) without disturbing `wlan0` (`clarity/wcp/native/nlif.c:14-20,66-72`; W:53-57). VERIFIED. Raw netlink C, no libnl.
- Stock `/system/bin/hostapd` (v2.1, nl80211) with a config in tmpfs, plus `dnsmasq` for DHCP. `ctrl_interface` and the conf must be `chown 1010:1010` because Android's hostapd drops to uid wifi; mksh needs `TMPDIR` set for heredocs (`clarity/wcp/hotspot.sh:20-34`, W:55-56). VERIFIED. Subnet and DHCP range are in the script (private /24, not recorded here).
- The AP on 2.4 GHz must share the STA channel (home AP on ch 8, so AP ch 8) (W:55-56). VERIFIED.
- Dual-band: ap0 AP on ch 149 (5 GHz) beaconing while wlan0 STA stayed on ch 8 with its IP, 40 s test, undone after (W:61-66, `clarity/wcp/test5g.sh`). VERIFIED. README states an iPhone actually joining/streaming on 5 GHz was not yet shown (W:65-66).
- The trap: `hotspot.sh on ... wlan0` (default IFACE) stops `wpa_supplicant` and `dhcpcd_wlan0`, so it replaces client Wi-Fi (`hotspot.sh:5-6,35`). VERIFIED. Their scripts always pass `ap0` and, as a safety net, run `svc wifi disable; svc wifi enable` if wlan0 lost its IP afterwards (`stageC.sh:15`, `test5g.sh:18`). VERIFIED. This is the nearest hint to our "softAP knocks wlan0 off": either the AP was started on wlan0 itself, or Android's WifiService reacted. Not proven for us.
- Android's own hotspot config (`/data/misc/wifi/hostapd.conf`) is never touched (hotspot.sh:3-4). Mitsubishi `WifiApServiceLib` / `com.mitsubishielectric.ada.appservice.wifi` exist on the unit (`native_wireless_carplay_plan.md:25-26`). VERIFIED (listed only).
- Upload note: ADB over Wi-Fi to the HU is slow (Android 4.2 adb acks every 4 KB); he wrote `rgrx` (TCP receiver) for about 3x speed (W:124-126). VERIFIED.

### 4. Android Auto internals
- AA on this unit is native, in `jmcs` (Jungo MediaCore, Apple CarPlay plugin 210.81 for CarPlay). It exposes `MC_IPC_OP_ANDR_AUTO_NAV_IFACE_{NAV_STATUS,NEXT_TURN,NEXT_TURN_DISTANCE}_CB` (N:124-126). VERIFIED.
- Java-side AA pieces: `NavigationFocusManager`, `ResidentAndroidAutoTurnByTurn` in `Navigation.odex` and ExternalDisplayOutService; AA turn-by-turn drives the cluster and also sends B-CAN frames through `INavigationApService.setBCan*` (N:154-163, 31-33). VERIFIED (smali read).
- No video config, service discovery or AA touch details (no WPP/GAL/1920x1080/DPI info). VERIFIED by absence. There is no mention of `GalReceiver`-style classes and none of "aaroad" or Xposed hooks of the AA app.
- Possible mismatch with our model: we hook "the HU's AA app" in Java. His notes put AA protocol handling in native jmcs plus Java HMI services. INFERRED; worth checking which process actually holds our `waa_gal` hook target.

### 5. CarPlay receiver integration pieces (reusable patterns, not code)
- Picture: a full-screen `TYPE_SYSTEM_ERROR` window with a `SurfaceView` over Honda's HMI; the phone's stream 110 goes to `AndroidMediaSink.setSurface`; touches go back. 13-15 fps shown (W:67-79). VERIFIED. Window policy: hides when a Honda screen comes forward, small "CarPlay" button to return (W:117-119).
- Audio: only STREAM_MUSIC reaches speakers; "a bare AudioTrack plays silently otherwise"; the fix is taking STREAM_MUSIC audio focus so Honda switches its source to 43 "Third party" (W:81-89, 94-96). VERIFIED.
- Mic: native libopus via JNI (Concentus Java too slow on 900 MHz Tegra 3: ~40 ms per 20 ms frame; native 2.7 ms), and `CarPlayMediaEngine(microphoneEnabled=...)` was off by default (W:100-105). VERIFIED. Android 4.2 MediaCodec has no Opus decoder (W:92-93).
- Steering keys: Honda's `StrgSwApService` (`com.mitsubishielectric.ada.appservice.strgsw.IStrgSwApService`) offers keys to listeners by function id in a fixed order; a root `app_process` cannot bind it, so a tiny app (`rg.keys`) registers as function id 22 and relays over a local port (W:128-145; P:80-100). Proven only on the emulator at that point. VERIFIED.
- Honda's launcher shows a CarPlay tile only for a wired iPhone (PhoneCoordination type 1, state 7); accessibility-based tile click was tried and abandoned because it caused an emulator restart loop (W:152-166). VERIFIED.
- MFi chip (CarPlay only): `/dev/i2c-2` @ 0x10, only reachable with USB port in Host mode; NACK retry needed (W:17-21, 76-80). Not applicable to AA.

### 6. Root, mounts, persistence, install
- Root shell: ADB over USB with HU USB role set to Device, then per-boot ADB over Wi-Fi via `setprop service.adb.tcp.port 5555; stop adbd; start adbd`. "Open root shell to the LAN while on" (N:6-7). VERIFIED. This relates to our `hu-remote-adb` setup.
- No remount of `/system`, no flashing, no partition writes. README rule: "Never write to the eMMC or NOR" (README Rules). Everything runs from tmpfs `/dev/rg` (W:5-8). VERIFIED.
- Odex injection: deodex the unit's own odex, add a hook call, re-odex on the device with `ANDROID_DATA=/dev/rg/data dalvikvm`, `mount -o bind` over `/system/vendor/app/ExternalDisplayOutService.odex`, kill the service so Android restarts it. Works because Dalvik does not compare modtime/crc for a system app's partner odex, only boot-classpath dependency checksums (N:189-203; `clarity/hooks/edos/overlay.sh:1-22`). VERIFIED (emulator; "NOT run on car" at the time).
- Install gating: `pm install` is refused by Honda's WhitelistLib on the emulator (INSTALL_FAILED_INTERNAL_ERROR); workaround of copying to `/data/app` and restarting the framework is emulator-only and is flagged as not to be done on the car (W:142-144, 164-166). On the car, "install with plain `adb install` (works on the HOS project's unit); if Honda refuses, stop" (W:165-166). VERIFIED. README also says Honda's PackageManager gates installs via `isInstallAllowed` (W:7-8).
- Persistence: `/data/local/rg_wcp` holds jar, libs, scripts and pairing state; `restore.sh` copies back to tmpfs; `save.sh` updates. Auto-start not done (W:120-123; `restore.sh`, `save.sh`). VERIFIED.
- LD_PRELOAD into jmcs for route guidance, gated on byte checks of the jmcs build, `RG_HOOK=0` disables (N:144-152). Not run on the car at the time of writing. VERIFIED.

## Directly reusable for our wireless-AA blockers (ranked)

1. **Fix the softAP killing wlan0 (high confidence it applies).** Reuse the exact recipe: virtual `ap0` via nl80211 (`nlif.c`), hostapd on `ap0` only, conf/ctrl dir chowned to 1010, TMPDIR for mksh, AP channel equal to the STA channel for 2.4 GHz (or ch 149 for 5 GHz), and never pass `wlan0` to `hotspot.sh`. Add his post-check that re-enables Wi-Fi if wlan0 loses its IP. Compare against how our bridge creates `ap0` and which channel it picks. Ref: `wcp/hotspot.sh`, `wcp/native/nlif.c`, `wcp/test5g.sh`, W:50-66. INFERRED that our failure is one of: AP created on wlan0, wrong channel, or Android re-managing the interface.
2. **Pairing flakiness / phone never opening RFCOMM (medium).** Honda's AvApService calls `connectWiap` on every HFP/A2DP connect and MediaCoreService opens RFCOMM and holds it with retries (W:29-39). If our bridge is competing with Honda's BT activity, `disableWiap` (tx 0xd6) while testing, then `enableWiap` afterwards, gives a clean A/B. It is a stock, in-memory, reversible switch. Ref: P:457-478. INFERRED that this affects our case; his case is the iPhone's iAP2 UUID.
3. **Zero-install deployment to avoid Honda's install gate (medium).** If our APK install is refused or risky, his RAM-only `/dev/rg` + `app_process` root launcher (`wcp/run.sh`) is a working pattern. Ref: `wcp/run.sh`, `wcp/restore.sh`, W:5-8.
4. **Audio routing for AA (medium).** Use STREAM_MUSIC and take audio focus so Honda switches to source 43. May explain the "audio fixes" aaroad needs. Ref: W:81-99. INFERRED relevance; AA's audio goes through jmcs, not a normal Android stream, so this applies only to any audio we play ourselves.
5. **Taking over the screen and keys (lower).** The full-screen system window plus StrgSw listener id 22 pattern is relevant if our bridge ever renders AA itself rather than hooking jmcs/AA. Ref: W:67-79, 128-145.
6. **Debugging aids (lower).** The emulator (`clarity/emu/`) boots this unit's real `/system` on Apple Silicon with mock services; it would let us test Xposed/odex changes without the car. Ref: N:38-117, `clarity/emu/run.sh`. Needs the 7 GB dump he keeps outside the repo.

## Contradictions with our assumptions

- **RFCOMM direction.** For wireless CarPlay the HU opens RFCOMM to the phone (the phone's SDP lists the iAP2 UUID). For wireless AA (WPP) the phone connects to a service the HU registers, which is why our SDP registration and pairing-time caching matter. His repo gives no evidence either way for our direction, so it cannot confirm or refute the SDP-caching theory. INFERRED from protocol differences.
- **Stock AA receiver as an Android app.** His notes put AA/CarPlay protocol handling in native `jmcs`, with Java glue in `Navigation.odex` and AvApService. If that holds on our unit, hooks in a Java AA app may only cover the HMI side. Needs checking on our HU. INFERRED.
- **"Install is the way."** He observed Honda's WhitelistLib/`isInstallAllowed` refusing installs on the emulator image and avoids installs on the car (W:7-8, 142-144). If our bridge install works on the car, that is a difference to explain. Also his notes say a plain `adb install` worked on another user's unit (W:165).
- **Whole-unit assumptions.** Several of his findings (MFi chip at `/dev/i2c-2`, USB Host mode, cluster display, B-CAN IDs) are for the Clarity. Our Civic may differ. INFERRED.
- **hostapd on wlan0.** Our observation that the softAP knocks wlan0 off is consistent with his `hotspot.sh` default (wlan0 replaces client Wi-Fi). His working path adds a virtual interface instead. This is a contradiction only if we assumed AP+STA was impossible on wl18xx; it is possible (W:50-66).

## Risks

- Sub-CPU / syscon commands `61 74/75/76` reprogram the sub-CPU: "NEVER send" (N:110-111, `NEXT_CAR_TEST.md:33`). Never port `norctrld`, `emmc_repair`, `auto_install`, `sdrefresh`, `daupdater`, `setup_fs` (N:97-98). VERIFIED.
- B-CAN transmissions: Honda's factory TBT setters transmit on B-CAN (IDs listed at N:159-162); his rule is display-only, no `setBCan*` calls (N:164-165). Our aaroad/dash work should respect the same boundary.
- `rg_oc` overclock tool writes kernel/regulator state via `/dev/mem` (1400 MHz, 1170 mV). Gated and RAM-only, but a hardware risk. Not needed for us. Ref: W:146-151, `clarity/wcp/native/rg_oc.c`.
- Emulator-found crash loops: enabling accessibility restarted Android's core process; `screencap -d 1` when display 1 does not exist crashed surfaceflinger; a framework `stop; start` is banned on the car (W:161-166, `NEXT_CAR_TEST.md:32-33`). VERIFIED. Our Xposed/hook work should avoid the same triggers.
- Open ADB: per-boot Wi-Fi ADB gives an unauthenticated root shell to the LAN while on (N:7). Same exposure as our `hu-remote-adb` setup.
- The MFi chip naps and needs fast NACK retries; slow retries starve signature polling (W:76-80). CarPlay-only.
- `disableWiap` turns off HondaLink/Pandora/Aha over BT until re-enabled; in-memory, so reboot restores (W:39-40).
- GPL-3.0 upstream: anything derived from his patch or NineThree/HeadUnitWireless-CarPlay carries GPL obligations if shared (`native_wireless_carplay_plan.md:45-46`).
- Nothing in the repo mentions OTA updates, signature checks on boot, or bricking warnings other than the rules above. VERIFIED by absence (searched NOTES, README, wcp).

## Open questions

1. Is Peter's Civic HU the same platform and firmware family as the Clarity (Tegra 3, `/dev/i2c-2`, `IAvApService`, `MediaCoreService`)? Check `getprop`, `ls /system/vendor/app`, and whether `IAvApService` with tx 0xd6/0xd7 exists on our unit.
2. On our unit, which process owns the Bluetooth RFCOMM and SDP for HFP/AA, and does AvApService/`MediaCoreService` register competing records or reconnect on every HFP event?
3. How does our bridge create `ap0`, and on which channel? Does it start hostapd on `wlan0`, call Android's WifiApService, or add a virtual interface? Compare with his `nlif` + hostapd recipe.
4. Does the AA protocol endpoint on our HU live in native jmcs or in a Java app we can hook directly?
5. What is James's evidence for whether Honda's BlueZ allows a third-party RFCOMM server plus SDP record (BlueZ 4 `sdptool add` / `BluetoothAdapter.listenUsingRfcommWithServiceRecord`)? The repo does not test it. He may know more in Discord.
6. Is an iPhone joining a 5 GHz AP on ch 149 confirmed since the README was written (W:65-66)? The same question applies to an Android phone for AA on 5 GHz.
7. Does the HU's package whitelist (`WhitelistLib`/`isInstallAllowed`) block our bridge APK install on the car? How does the bridge currently get onto the unit?
