# Navara Diag — Cab Operator Manual

## 1. Connecting Safely (`READ_ONLY`)
1. Plug in the Veepeak OBDCheck BLE+ adapter with ignition **ON** (start engine for extended sessions so battery voltage stays around `13.8V–14.4V`).
2. Tap the transport bar at the top and choose **BT Classic (VEEPEAK)** (recommended — ~155 ms/PID) or **BLE+**.
3. Confirm the lock pill is emerald **READ-ONLY** before running any scans or reads.

## 2. Clean Baseline Capture Workflow
1. Pause Cockpit polling (**Stop Polling**) before running one-shot scans or backups so wire logs stay clean (wire ring buffer holds 2,000 events).
2. **Backup SID309 (`DDT` tab):** Tap **Backup SID309** in `READ_ONLY` mode to read all 12 injector calibration DIDs (`CKS + I2C + ICVA`), `2180`, `F187`, and `F190`. Tap the saved snapshot to inspect and export `.txt`/`.json`.
3. **Multi-Module Scan (`Modules` tab):** Keep **Fitted (10)** selected for fast everyday scans (or tap **All X60B (17)** for a full sweep) and tap **Auto-Scan**.
4. **DPF 10-Regen History (`Cockpit` tab):** Tap **Read** on **DPF 10-REGEN EEPROM FORENSICS** to inspect `H00` (newest) through `H09` (oldest):
   - **Code 2 (`Complete (Normal)`):** Normal SID309 completion (~75–80% burnt of the ~15 g trigger mass — shown in emerald).
   - **Code 5 (`Interrupted (Aborted)`):** Short-trip key-off or interrupted burn (shown in amber).

## 3. Armed DTC Clear Procedure (`14FFFFFF`)
1. Export your baseline wire log first (**Console → Export Wire Log (.txt)**).
2. Tap the **READ-ONLY** lock pill and arm for 60–120 seconds.
3. Select the specific module (e.g., `4WD 1E` for `P181B` or `DIFF_LOCK 1B` for `P18CD`), tap its `EXT_CLR_*` / `RZ001` button, verify the CAN header in the Dry-Run modal, and confirm.
4. Immediately tap the lock pill to **Disarm** back to **READ-ONLY**.
5. For `P181B` / `P18CD`: turn ignition completely **OFF** for at least 10 seconds so both transfer case and diff-lock controllers finish their self-shut cycle, then turn ignition **ON** and re-scan.
