# Navara Unified Diagnostic Suite — Master Engineering Specification

## 1. Architecture & Concurrency Model

FastAPI runs on a single async event loop, so blocking serial/TCP I/O inside route handlers stalls WebSockets and freezes the UI. All bus traffic funnels through a single dedicated worker thread initialized in FastAPI's `lifespan` context manager (`uvicorn backend.main:app --workers 1`):

```text
[iOS Safari / Android Tablet PWA]
      |  REST (control/queries) + WebSockets (/ws/telemetry, /ws/wire, /ws/scenario)
      v
[FastAPI App (--workers 1, lifespan-managed)]
      |-- TelemetryEngine (periodic scheduler, yields on priority requests)
      |-- ClipEngine      (wraps vendor/pyren3: mod_db_manager, mod_scan_ecus, mod_ecu)
      |-- DdtEngine       (reads data/ddt/V5ecu.zip directly, tags RO vs RW screens)
      |-- ScenarioPTY     (PTY subprocess bridge for PyREN3 SC / ScenEngine scripts)
      +-- BackupEngine    (pre-write JSON snapshots + diff/rollback store)
                  |
                  v  Priority Queue (Priority 0: Armed/On-Demand, Priority 1: Telemetry)
            [SafetyGate]  <-- Default READ_ONLY allowlist; blocks all writes/clears
                  |
                  v
            [ElmWorker]   <-- Single thread owning active ECU header + ISO-TP state
                  |
      +-----------+--------------+----------------+
      v           v              v                v
 TCP Bridge   RFCOMM/Serial   BLE (opt)    ReplayTransport
(IP:35000)    (/dev/rfcomm0)  (bleak)     (data/dumps/*.json)
```

## 2. Core Components

### 2.1 Transport & Offline Replay Simulator (`backend/transport/`)
- **Transports:**
  - `tcp://<host>:<port>` (Android Bluetooth TCP Bridge -> Veepeak OBDCheck BLE+)
  - `serial://<path>` (`/dev/rfcomm0` or USB serial)
  - `ble://<mac>` (optional future `bleak` backend)
  - `replay://default` or `replay://data/dumps/<snapshot>.json` (offline simulator)
- **Header/Bus State Caching:** `ElmWorker` caches `(tx_header, rx_filter, fc_enabled)` so consecutive polls to `SID309` (`7E0`/`7E8`) avoid redundant `ATSH`/`ATCRA` round-trips, while switching to `4WD` (`1E`), `ABS-VDC` (`01`), or `DIFF_LOCK` (`1B`) reconfigures headers atomically.
- **ISO-TP Reassembly:** Supports multi-frame UDS responses (`22255A` 23-byte 10-regen history, etc.) by explicitly configuring `ATFCSH7E0`, `ATFCSD300000`, `ATFCSM1`, stripping length headers (`017`) and frame prefixes (`0:`, `1:`), and extracting from `62<DID>`.
- **Watchdog & Relock:** On TCP drop or `NO DATA` burst, closes transport cleanly, relocks `SafetyGate` to `READ_ONLY`, and notifies WebSocket subscribers.

### 2.2 SafetyGate (`backend/transport/safety_gate.py`)
- Boots in `READ_ONLY` mode; relocks on disconnect or TTL expiry (default 120s, max 300s).
- Enforces strict allowlist in `READ_ONLY` mode (`AT` setup commands, OBD modes `01/02/03/07/09/0A`, UDS `19/21/22/3E`).
- Raises `ReadOnlyViolationError` and emits a `BLOCKED` event to `/ws/wire` for any disallowed frame (`10C0`, `11`, `14`, `27`, `2E`, `2F`, `30`, `31`, `32`, `3B`, `3D`).

### 2.3 Native `V5ecu.zip` DDT Engine (`backend/engines/ddt_engine.py`)
- Reads `db.json`, `<ecu>.json`, and `<ecu>.json.layout` directly via Python `zipfile` (no disk extraction).
- Lists ECUs (filtering `SID309` and `N_H60A_*` / `N_H60B_*`) and screens per ECU.
- Automatically computes `read_only = (len(buttons) == 0)` for every screen:
  - Verified `SID309` 0-button read-only examples: `[FAP] Fap state`, `[IUPR] IUPR_DPF`, `[OCS] OCS - Reading`, `[Supplier Data] Sensors Voltage`.
  - Verified `SID309` write-enabled examples: `[Supplier Data] MFMA`, `[Supplier Data] Cylinder Balancing`, `[FAP] Regeneration FAP`, `[OCS] OCS - Writing 1`.
- Decodes `DataRead` (`22xxxx`) fields via 1-indexed `firstbyte`, `bitoffset`, `bitscount`, `signed`, `(raw * step + offset) / divideby`, and enum tables.
- Before any armed write (Phase 4), reads all `DataRead` DIDs on the target screen into `data/dumps/rollback_<ecu>_<ts>.json` for diff and rollback.

### 2.4 Live Telemetry & Driving Logger (`backend/engines/telemetry_engine.py`)
- Fast-poll `SID309` driving preset (8–10 PIDs):
  - Soot mass (`22242C`), live differential pressure (`222542` / `222443` / `222541`, auto-probed at connect), EGTs (`222439`, `222442`, `222441`), combustion mode (`222056`, low nibble enum), post-injection (`22280D`), distance since last regen (`222558`), oil dilution (`22211B`), plus RPM/speed/coolant.
- One-click DPF Forensics Snapshot reading scalar regen counters (`222482`–`222484`, `2225A3`–`2225A7`, `2225AD`) and the 10-slot rolling EEPROM arrays (`22255A`, `22255B`, `22255C`, `22255D`, `2225A2`).
- Imports standard 8-column Torque / Car Scanner CSVs (ready-to-use files included in `presets/`) and writes clean timestamped driving `.csv` logs to `data/logs/`.

### 2.5 PyREN3 / CLIP Dealer Engine (`backend/engines/clip_engine.py` & `scenario_pty.py`)
- Wraps `vendor/pyren3` (`mod_db_manager`, `mod_scan_ecus`, `mod_ecu`) via an ELM shim delegating every bus request through `ElmWorker` + `SafetyGate`.
- Full `X60B` Alaskan + `N_H60A` multi-module auto-scan (`SID309`, `4WD` `1E`, `ABS-VDC` `01`, `DIFF_LOCK` `1B`, `BCM` `26`, `USM` `27`, `HVAC` `29`, `AB-SRS` `2C`, `METER` `51`, `TCM` `6E`) with decoded DTCs and status-byte breakdowns.
- Categorized command browser (`RZ`, `AC`, `VP`, `SC`, `Extended`) with mandatory `dry_run=true` hex preview modal and automatic pre-write backup (`BackupEngine` dumping `SID309` injector `I2C`/`ICVA` codes).
- PTY-to-WebSocket bridge (`/ws/scenario` + xterm.js) for interactive CLIP `SC` / `ScenEngine` scripts while preserving `SafetyGate` enforcement.

## 3. API & WebSocket Contract

| Endpoint | Method / Proto | Purpose |
|---|---|---|
| `/api/connection/status` | `GET` | Active transport, ELM version, battery voltage (`ATRV`), `SafetyGate` lock state & countdown |
| `/api/connection/connect` | `POST` | Connect to `{uri, vehicle}` (always boots `READ_ONLY`) |
| `/api/connection/disconnect` | `POST` | Disconnect transport and relock `SafetyGate` |
| `/api/connection/arm` | `POST` | Unlock writes for `ttl_sec` (max 300s), returns `{arm_token, expires_at}` |
| `/api/connection/disarm` | `POST` | Immediately relock `SafetyGate` to `READ_ONLY` |
| `/api/ddt/ecus` | `GET` | List ECUs in `V5ecu.zip` (filterable by prefix/name) |
| `/api/ddt/ecus/{ecu_file}/screens` | `GET` | List screens with auto-computed `read_only` flag and button labels |
| `/api/ddt/ecus/{ecu_file}/screens/{screen}/read` | `POST` | Poll and decode all `DataRead` DIDs on a screen |
| `/api/ddt/ecus/{ecu_file}/screens/{screen}/write` | `POST` | Armed write with `dry_run` preview and pre-write rollback snapshot (Phase 4) |
| `/api/telemetry/start` & `/stop` | `POST` | Start/stop driving poll loop and CSV recording (Phase 2) |
| `/api/telemetry/dpf-history` | `GET` | One-shot read of `SID309` DPF scalars + 10 rolling regen history slots (Phase 2) |
| `/api/clip/scan` | `POST` | Multi-module ECU discovery + DTC sweep (Phase 3) |
| `/api/clip/ecu/{addr}/commands` | `GET` | Categorized `RZ`/`AC`/`VP`/`SC`/`Extended` command tree (Phase 3) |
| `/api/clip/ecu/{addr}/execute` | `POST` | `{cmd_id, dry_run, arm_token}` preview or armed execution with pre-backup (Phase 3) |
| `/ws/wire` | `WebSocket` | Real-time ELM327 audit stream (`{ts, dir, header, cmd, resp, ms}`) |
| `/ws/telemetry` | `WebSocket` | Real-time decoded driving gauges & regen indicator (Phase 2) |
| `/ws/scenario` | `WebSocket` | Bidirectional PTY stream for interactive CLIP scenarios (Phase 4) |

## 4. Phased Build & Acceptance Gates

### Phase 1: Core Bus, Safety Lock, DDT Engine & Minimal UI
- Implement `SafetyGate`, `ElmWorker`, `TcpTransport`, `SerialTransport`, `ReplayTransport` (seeded with verified `SID309` + `N_H60A_4WD` `P181B` fixtures), `DdtEngine`, FastAPI `lifespan`, `/ws/wire`, and a mobile-friendly dark-mode UI (`frontend/index.html`) showing connection status, Read-Only Lock badge, `V5ecu.zip` screen browser with `RO`/`WRITE-ENABLED` tags, and live wire hex drawer.
- **Gate:** `pytest` verifies 100% `SafetyGate` block/allow matrix, verified `SID309` hex fixture decoding, multi-frame `22255A` ISO-TP reassembly, and HTTP 403 + `BLOCKED` wire audit on unauthorized write attempts.

### Phase 2: Driving Telemetry, CSV Logger & 10-Regen Forensics
- Implement `TelemetryEngine`, live gauges/charts UI, regen banner, CSV recorder/exporter, Torque CSV preset loader (`presets/`), and 10-row DPF regen history table.
- **Gate:** End-to-end replay test streams live telemetry over `/ws/telemetry`, records clean CSV, and decodes all 10 history slots.

### Phase 3: PyREN3 / CLIP Multi-Module Scan, DTCs & Guided Resets
- Wrap `vendor/pyren3` via `ClipEngine` shim, add `X60B` scan, multi-module DTC viewer (verifying `P181B` on `4WD`), categorized `RZ`/`AC`/`VP`/`Extended` dry-run modal, and `BackupEngine` injector-code snapshots.
- **Gate:** Offline replay scan discovers modules, decodes `P181B`, blocks un-armed `RZ` commands with HTTP 403, and verifies dry-run hex preview without bus writes.

### Phase 4: Interactive Scenarios & DDT Diff/Rollback
- Add `ScenarioPTY` (`/ws/scenario` + xterm.js) for CLIP `SC`/`ScenEngine` scripts and armed DDT writes with automatic before/after diff and rollback.
- **Gate:** Simulated scenario runs cleanly over WebSocket and simulated DDT write cleanly rolls back via saved snapshot.
