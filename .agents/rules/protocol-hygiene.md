---
trigger: always_on
description: ELM327 concurrency, ISO-TP flow control, and verified SID309 / N_H60A decoding rules
---

# Protocol & Parser Hygiene

1. **Single Serialized Bus Queue:** Exactly one `ElmWorker` owns the active transport. Background telemetry polling yields automatically to high-priority on-demand reads (DTC scan, DDT screen open, armed command) and resumes cleanly afterward.
2. **No STN/MIC Hardware Multiframe Hacks:** Target adapter is standard ELM327-class (Veepeak OBDCheck BLE+). Multi-frame UDS reads (e.g., `SID309` 10-regen history `22255A`–`2225A2`) MUST configure explicit ISO-TP flow control (`ATSH7E0`, `ATCRA7E8`, `ATFCSH7E0`, `ATFCSD300000`, `ATFCSM1`), strip ISO-TP total length lines (e.g., `017`) and frame prefixes (`0:`, `1:`), and reassemble starting at `62<DID>`.
3. **Verified DDT Bit/Scale Formula:** Decode `V5ecu.zip` fields strictly using 1-indexed `firstbyte`, `bitoffset`, `bitscount` (default 8 when `None`), `signed`, and `(raw * step + offset) / divideby`. Regression tests MUST assert against real verified captures from this vehicle:
   - `62243223AA` -> `640.0 °C` (CSF upstream temperature setpoint)
   - `6224390FA2` -> `127.2 °C` (Temperature before turbine)
   - `62242C0220` -> `5.44 g` (Soot mass in CSF)
   - `62211B0704` -> `2.74 %` (Current oil dilution rate, rounded to 2 dp)
   - `62205601` -> `1` / `regular injection` (Combustion mode, `firstbyte=4, bitoffset=4, bitscount=4`)
   - `590209181B0009` on `N_H60A_4WD` (`addr=1E`) -> DTC `P181B` (`INCOMP SELF SHUT`, `testFailed=True`, `confirmedDTC=True`, `warningIndicatorRequested=False`)
4. **Full Wire Audit:** Every wire frame (`TX`, `RX`, `BLOCKED`, latency in ms) MUST publish to `/ws/wire` and append to the rotating session wire log.
