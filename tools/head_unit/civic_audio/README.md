# 2019 Honda Civic Sport (MY16ADA / TBAA) Audio DSP Tooling

Tools, factory `.act` EQ files, and live test results for controlling the MY16ADA sub-CPU audio DSP on a 2019 Honda Civic Sport (internal amp, `IsExtAMP=0x00`, `ro.da.car_model=TBAA`).

## Files

- `act_files/` — Stock factory DSP EQ profiles pulled from the head unit:
  - `UH9CB85T.act`, `UH9CB87T.act` — 2019 Civic Sedan (`39101TBAA510M1`, identical audio data; differ only in 3 header bytes)
  - `UH9CB88T.act`, `UH9CB8AT.act` — 2019 Civic Coupe (`39101TBGA710M1`, identical audio data)
- `decode_act_eq.py` — Standalone Python 3 decoder & self-test for Honda MY16ADA `.act` files (`fs = 44,100 Hz`, 3 full 23-bit biquads + 4 parametric peaking bands per speaker pair).
- `ctl_apk/` — Headless Android service (`com.starpilot.civicaudioctl/.AudioCtlService`) that binds `AvApService` to query status, send DTS Neural Surround (Command 53), and trigger Diag Flat EQ (`startDiagAudioAdjustment(6)`).
  - `AndroidManifest.xml`
  - `src/com/starpilot/civicaudioctl/AudioCtlService.java`
  - `build.sh` — Builds and v1-signs `CivicAudioCtl.apk` for Android 4.2.2 (API 17).
  - `CivicAudioCtl.apk` — Prebuilt signed APK.

## Architecture & Live Test Findings (2026-12-23)

- **Permission boundary**: `CpuComService` requires `com.mitsubishielectric.ada.permission.VEHICLE_RW` (`signature|system`), so third-party APKs cannot bind it directly. `AvApService` holds `VEHICLE_RW` and is bindable by third-party APKs, exposing both `setAudioSetting()` (Command 53) and `startDiagAudioAdjustment(6)` (Flat EQ).
- **Flat EQ (`startDiagAudioAdjustment(6)` / `VALUE_AUDIOADJUSTMENTFLAT`) — CONFIRMED WORKING**:
  - Sends ASCII `"0006"` to `CpuComService.notifyExamAudioAdjustControl`.
  - Live HU returned `startDiagAudioAdjustment(mode=6) -> true` and `onDiagAudioAdjustmentResult: status=0 (OK)`.
  - Volatile: resets when ACC cycles or when the sub-CPU reloads the `.act` preset.
- **DTS Neural Surround (`Command 53` / `setMultiCh(1)`) — IGNORED BY INTERNAL-AMP SUB-CPU**:
  - `AvApService.setAudioSetting()` sends `[53, 1, 0, ...]` to the sub-CPU without an Android-side gate, but on `TBAA` (`IsExtAMP=0x00`) the sub-CPU reads back `mMultiCh=0` and `surroundInfo=0`.

## Sub-CPU Firmware Static Analysis (`H6M2F213.aud`)

Static disassembly of `2250/H6M2F213.aud` (`1,224,960 B`, Renesas V850/RH850, `syscomver.txt = *2.13.0F;H6*F00` from the Honda `MRC_EU_SW_v12_4.zip` package) confirmed:

- **`FIX-EQ` (`mode=6`) is RAM-only**: The `FIX-EQ` handler at `0x0a5d4c` calls `0x0a5620(r6=2, r7=6)`, updating the active DSP state in RAM (`gp+23596`) with **zero EEPROM writes** (`EEPROM` persistence is isolated in a separate handler at `0x0a5d38`). This makes `CivicAudioCtl`'s auto-apply on boot/ACC wake completely safe with zero flash/EEPROM wear.
- **DTS Neural Surround is gated to external-amp trims**: Command `53` (`0x35`) routes through the external-amp DSP path (`0x088326`–`0x088348`, `0x016ae4`–`0x016afc`). Across all `.act` profiles in the firmware archive, all 13 profiles with `DTS=0x00` (enabled) are `ModelYear=0x16`/`0x18` `TEAA` trims paired with `IsExtAMP=0x02` — zero trims pair `DTS=0x00` with internal amp (`IsExtAMP=0x00`).
- **Software DTS Neural Surround Mimic (`civic_dsp_rs`)**: Because hardware DTS Neural Surround is unavailable on internal-amp `TBAA`, `civic_dsp_rs` exposes `PARAM_NEURAL_SURROUND_PCT = 10` (`0..100`, default `0`) designed to run **strictly on top of Flat EQ (`startDiagAudioAdjustment(6)`) with all other DSP stages off**: adaptive 40 ms Mid/Side steering + 2-stage Schroeder all-pass decorrelation (`AP1=139`, `AP2=251`, `g=0.5`) on high-passed Side (`>120 Hz`), keeping sub-bass mono-locked and pure mono vocals at unity gain (`0.0 dB`, `L == R`).

## Usage

### Decode & verify `.act` EQ files
```bash
python3 decode_act_eq.py --self-test
python3 decode_act_eq.py act_files/UH9CB85T.act
```

### Build & install `CivicAudioCtl.apk`
```bash
./ctl_apk/build.sh
adb -s <HU_IP>:5555 install -r ctl_apk/CivicAudioCtl.apk
```

### Run on the head unit (Android 4.2.2 requires `su` + `--user 0`)
`CivicAudioCtl` auto-applies Flat EQ (`mode=6`) by default on cold boot (`BOOT_COMPLETED`), ACC wake (`ACTION_HMI_SERVICE_START` / `ACTION_HMI_SERVICE_RESTART`), and sub-CPU reset (`ACTION_SYSCOM_RESET`), retrying up to 4 times with 3s backoff until the sub-CPU acknowledges `status=0 (OK)`.

```bash
# Check current audio status (autoFlatEq, surroundInfo, loudness, SVC, mMultiCh, tone)
adb -s <HU_IP>:5555 shell "su -c 'am startservice --user 0 -n com.starpilot.civicaudioctl/.AudioCtlService -e cmd status --ei src 3'"

# Trigger Flat EQ manually (mode=6; status=0 means OK)
adb -s <HU_IP>:5555 shell "su -c 'am startservice --user 0 -n com.starpilot.civicaudioctl/.AudioCtlService -e cmd flateq --ei src 3 --ei mode 6'"

# Disable or re-enable auto Flat EQ on boot / ACC wake (default: 1 = enabled)
adb -s <HU_IP>:5555 shell "su -c 'am startservice --user 0 -n com.starpilot.civicaudioctl/.AudioCtlService -e cmd auto --ei val 0'"
adb -s <HU_IP>:5555 shell "su -c 'am startservice --user 0 -n com.starpilot.civicaudioctl/.AudioCtlService -e cmd auto --ei val 1'"

# Test DTS Neural Surround toggle (val=1 enable, val=0 disable)
adb -s <HU_IP>:5555 shell "su -c 'am startservice --user 0 -n com.starpilot.civicaudioctl/.AudioCtlService -e cmd dts --ei src 3 --ei val 1'"

# Inspect results
adb -s <HU_IP>:5555 logcat -d -s CivicAudioCtl
```

## Decoded 2019 Civic Sedan Stock EQ (`UH9CB85T.act`, `fs = 44,100 Hz`)

| Speaker Pair | Band 1 | Band 2 | Band 3 | Band 4 | Band 5 | Band 6 | Band 7 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **Front (Pair 1)** | 90.0 Hz (+5.20 dB) | 410.0 Hz (+7.50 dB) | 1000.0 Hz (+12.00 dB) | 1450.0 Hz (-10.00 dB) | 2000.0 Hz (+7.00 dB) | 7800.0 Hz (+8.00 dB) | 10500.0 Hz (-5.49 dB) |
| **Rear (Pair 2)** | 124.9 Hz (-9.00 dB) | 250.0 Hz (-12.00 dB) | 400.0 Hz (-6.50 dB) | 1600.0 Hz (-4.50 dB) | 3150.0 Hz (-1.99 dB) | 7000.0 Hz (+4.49 dB) | 10000.0 Hz (-5.99 dB) |

## Safety Guardrails

- **Never** send speaker test (`6B C1`).
- **Never** call `writeDspMem` or write sub-CPU EEPROM.
- **Never** flash edited `.act` files to `/vendor`.
- `AudioCtlService` restricts `flateq` modes to `{6, 8}` only.
