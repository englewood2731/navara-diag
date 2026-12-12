# Navara Diag — Architecture (`clean-v2`)

## 1. Data-Driven Single Source of Truth
Instead of scattering hardcoded hex tables across Kotlin files, `tools/build_profile.py` reads the local Renault-Nissan Alliance databases offline on Fedora and compiles one schema-validated asset:

`databases/V5ecu.zip` + `databases/pyrendata_247_and_Lada_and_OldRenault.zip` (`11594` `INJ_NISSAN_U60_M9T` + `11638`) + `docs/reference/d23_can_headers_and_alliance_ecus.txt`
→ `app/src/main/assets/profiles/navara_d23_sid309.json`
→ `VehicleProfileLoader.loadFromAssets(application)` at startup.

### Key Verified Facts Baked Into `navara_d23_sid309.json`
- **SID309 DTC Read Mask:** `V5ecu.zip` defines `1902AF`; CLIP `11594` defines `19023B`; live 2017 AU `SID309` rejects `1902FF`. `ClipEngine` probes `1902AF` → `19023B` → `1902FF`.
- **17 Verified `x60A`/`x60B` CAN Modules:** Split into **10 Fitted** (`SID309`, `4WD`, `ABS-VDC`, `DIFF_LOCK`, `BCM`, `USM`, `HVAC`, `AB-SRS`, `METER`, `TCM`) and **7 Optional/Unfitted** (`SONAR`, `TPMS`, `RADAR`, `NAV`, `AVM`, `TCU_AIVC`, `DCU17PC42`, confirmed `NO DATA` on `2026-12-11`).
- **314 Factory English DTC Descriptions:** Extracted directly from `SG0111594.p`/`FG0111594.xml` + `SG0111638.p`/`FG0111638.xml` + `Location/DiagOnCAN_GB.p`, plus verified chassis codes `1E:P181B` and `1B:P18CD`.
- **Piezo Injector Backup Formula (`ID009`–`ID012`):** `SG0111594.p` builds each cylinder's code as `CKS + I2C + ICVA`:
  - Cyl 1: `22FD1D` + `22FD0D` + `22FE61`
  - Cyl 2: `22FD3C` + `22FD0E` + `22FE62`
  - Cyl 3: `22FD3D` + `22FD0F` + `22FE63`
  - Cyl 4: `22FD3E` + `22FD10` + `22FE64`
- **True CLIP `11594` Command IDs:** `RZ073` (DPF diff-pressure sensor reset), `RZ012` (EGR valve programming), `SC017` (DPF stationary regen `VP040`/`310D00`), `SC051` (DPF replacement adaptives), `SC075` (injector backup read), `RZ001` (SID309 fault memory clear `14FFFFFF`).

## 2. Runtime Concurrency & Safety Model
```text
[Jetpack Compose UI: Cockpit | Modules | DDT | Console]
                        │ StateFlow
                        ▼
              [DiagnosticViewModel]
       ┌───────────┬────┴─────┬───────────┐
       ▼           ▼          ▼           ▼
TelemetryEngine  ClipEngine  DdtEngine  ScenarioEngine
                       │          │
                       └────┬─────┘
                            ▼
                      [BackupEngine] ──► Room (DiagnosticDatabase)
                            │
                            ▼
       [ElmWorker: Priority HIGH/LOW Actor + Header Cache + 2000-Event Wire Audit]
                            │
                            ▼
                [SafetyGate (READ_ONLY / ARMED TTL)]
                            │
                            ▼
     [ElmTransport: Replay | BT Classic SPP | BLE GATT | TCP Bridge]
```

## 3. Transport & Protocol Rules
- **Standard ELM327 Only:** `ATZ`, `ATE0`, `ATL0`, `ATS0`, `ATH0`, `ATSP6`, `ATCAF1`, `ATSH<TX>`, `ATCRA<RX>`, `ATFCSH<TX>`, `ATFCSD300000`, `ATFCSM1`. Zero STN/MIC proprietary hacks.
- **Tiered Telemetry Polling:** Fast Tier polls core DPF/engine PIDs every tick; Slow Tier polls secondary EGTs, coolant, oil dilution, distance since regen, speed, and live `ATRV` battery voltage every 5th tick.
- **Watchdog Relock:** Fatal transport errors disconnect and relock `SafetyGate` on strike 1; transient `ElmCommandTimeoutException` tolerates up to 4 strikes and relocks on strike 5.
