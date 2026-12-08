# Navara Diag (Android)

Native Kotlin + Jetpack Compose unified diagnostic suite for the **2017 Nissan Navara D23 (`YS23` / Renault `M9T` 2.3L dCi, Continental `SID309`, `X60A`/`X60B`)**.

## Capabilities

1. **Transport-Level SafetyGate & Serialized `ElmWorker`**
   - Boots in hard `READ_ONLY` mode; relocks automatically on disconnect or arm TTL expiry (default 120s, max 300s).
   - Supports **Offline Replay** (seeded with verified Navara D23 `SID309` & `N_H60A_4WD` `P181B` captures), **Android BLE** (direct GATT to Veepeak OBDCheck BLE+), and **TCP Bridge** (`<host>:35000`).
   - Standard ELM327 ISO-TP multi-frame reassembly (`ATFCSH`/`ATFCSD300000`/`ATFCSM1`) and live hex wire audit drawer (`TX` / `RX` / `BLOCKED` / ms).

2. **Live Motorsport Telemetry & 10-Regen DPF Forensics**
   - Real-time gauges & multi-channel chart for DPF soot mass (`22242C`), auto-probed differential pressure (`222542` / `222443` / `222541`), Pre-Turbo/Pre-DPF/Post-DPF EGTs, combustion mode (`222056`), post-injection (`22280D`), oil dilution (`22211B`), and active DPF regen alert banner.
   - Pre-bundled Torque CSV presets (`presets/*.csv`), custom CSV preset import, timestamped driving CSV logger, and one-tap 10-slot EEPROM regen history forensics (`22255A`–`2225A2`).

3. **X60B Multi-Module Scanner, DTCs & Guided CLIP Operations**
   - 10-module `X60B`/`N_H60A` auto-scan with ISO 14229 status-byte breakdown (`testFailed`, `confirmedDTC`, `pending`, `MIL`).
   - Categorized `RZ`/`AC`/`VP`/`SC`/`Extended` command catalog with mandatory dry-run hex preview modal, risk-tier badges, and mandatory pre-write `SID309` injector (`I2C`/`ICVA`) backup stored locally in Room.

4. **DDT Parameter Browser (`V5ecu.zip`), Diff/Rollback & Interactive Scenarios**
   - Built-in verified `SID309` & `N_H60A_4WD` screens plus zero-permission Storage Access Framework import for `V5ecu.zip` (parsed in-place without extraction) with automatic `READ-ONLY` vs `WRITE-ENABLED` tagging.
   - Armed DDT writes with pre-write rollback snapshots, before/after diff verification, one-tap rollback, and interactive CLIP `SC` scenario console.
