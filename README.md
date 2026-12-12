# Navara Diag (Android)

Native **Kotlin + Jetpack Compose** diagnostic suite for the **2017 Nissan Navara D23 (`YS23` / Renault `M9T` 2.3L dCi, Continental `SID309`, `X60A`/`X60B`/`U60`)**.

Built offline-first around a single generated vehicle profile (`app/src/main/assets/profiles/navara_d23_sid309.json`) compiled from verified DDT2000 (`V5ecu.zip`), `x60A`/`x60B` `addressing.xml`, and Renault CLIP v247 (`pyrendata_247` ECU `11594` `INJ_NISSAN_U60_M9T` + `11638`).

## Highlights
- **Transport-Level `SafetyGate` + Serialized `ElmWorker`:** Hard `READ_ONLY` boot, TTL arming, `REPLAY_ONLY` guard on unverified live writes, 2,000-event wire audit log, and standard ELM327 ISO-TP multi-frame reassembly (`ATFCSH`/`ATFCSD300000`/`ATFCSM1`).
- **Four Transports:** **Offline Replay** (seeded with real `2026-12-11` Navara D23 captures), **Bluetooth Classic SPP**, **Android BLE GATT** (Veepeak OBDCheck BLE+), and **TCP Bridge** (`<host>:35000`).
- **Live Motorsport Cockpit & 10-Regen DPF Forensics:** Tiered Fast/Slow polling (with live Slow-Tier `ATRV` alternator voltage), CSV driving recorder, and 23-byte multi-frame EEPROM history (`22255A`/`22255B`/`22255D`/`2225A2`/`22255C`) with verified `Code 2` (*Complete*) / `Code 5` (*Interrupted*) labels and `75%` emerald burn threshold.
- **Multi-Module Dealer Scanner & Factory DTC Table:** Fitted (10) / All X60B (17) sweep with `SID309` `1902AF` → `19023B` → `1902FF` fallback, 314 factory English DTC descriptions (including `1E:P181B` and `1B:P18CD`), and true CLIP `11594` command IDs (`RZ073`, `RZ012`, `SC017`, `SC051`, `SC075`, `RZ001`).
- **SID309 Injector Backup & DDT Browser:** Safe `READ_ONLY` 12-DID injector snapshot (`CKS + I2C + ICVA` per CLIP `ID009`–`ID012`), `V5ecu.zip` SAF importer (filtering `x60A`/`x60B`/`u60`), and snapshot diff/rollback.

## Repository Layout
```text
navara-diag/
├── app/                              # Kotlin + Jetpack Compose Android app
│   └── src/main/assets/profiles/
│       └── navara_d23_sid309.json    # Generated vehicle profile (do not hand-edit)
├── tools/
│   └── build_profile.py              # Compiles V5ecu.zip + pyrendata_247 -> profile JSON
├── fixtures/live_20261211/           # Real 2017 D23 drive CSV + deduplicated wire audits
├── docs/
│   ├── ARCHITECTURE.md               # Kotlin architecture, protocol hygiene, SafetyGate
│   ├── OPERATOR_MANUAL.md            # Cab checklist & troubleshooting
│   └── reference/                    # Verified DDT2000 & addressing.xml text extracts
├── AGENTS.md                         # Engineering invariants
└── .agents/rules/                    # ECU safety & protocol hygiene rules
```

## Build & Test
```bash
# 1. (Optional) Recompile profile JSON from local databases/
python3 tools/build_profile.py

# 2. Run unit test suite
JAVA_HOME=~/.jdks/temurin-21 ./gradlew :app:testDebugUnitTest --no-daemon

# 3. Build debug APK (app/build/outputs/apk/debug/app-debug.apk)
JAVA_HOME=~/.jdks/temurin-21 ./gradlew :app:assembleDebug --no-daemon
```
