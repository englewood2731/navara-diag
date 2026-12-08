# Project: Navara Unified Diagnostic Suite (D23 / SID309 / X60A-X60B)

## Mission
Build a single self-hosted FastAPI + WebSocket diagnostic web application uniting:
1. Car Scanner-grade live telemetry, charts, and CSV logging.
2. PyREN3 / PyClip dealer-level multi-module scanning, DTC decoding, RZ adaptation resets, Extended commands, and SC/ScenEngine scenarios.
3. EcuTweaker / DDT4All raw parameter screens from local `V5ecu.zip` with snapshot diffing and rollback.

## Target Hardware & Runtime
- Vehicle: 2017 Nissan Navara D23 (`YS23` / Renault `M9T` 2.3L dCi, Continental `SID309` ECU, `X60A`/`X60B` chassis).
- Adapter: Veepeak OBDCheck BLE+ (standard ELM327-class, single client at a time) reached via Android Bluetooth TCP Bridge (`<ip>:35000`), Linux RFCOMM/serial (`/dev/rfcomm0`), optional BLE (`bleak`), or offline dump replay (`ReplayTransport`).
- Host: Fedora workstation (or Kali NetHunter on Galaxy S10); clients are mobile Safari (iOS) and Android tablet browsers over LAN/hotspot.
- Process model: Strictly single Uvicorn worker (`--workers 1`) to preserve exclusive CAN/ELM bus ownership.

## Core Engineering Rules
- NEVER rewrite PyREN3 CLIP XML parsing or DDT math from scratch when `vendor/pyren3` or verified formulas exist.
- NEVER put blocking serial/TCP/ELM calls directly inside `async def` FastAPI routes; route all bus I/O through `ElmWorker`.
- Develop and verify every feature against `ReplayTransport` (offline ECU dumps/fixtures) and passing `pytest` suites before touching live hardware.
- Keep all proprietary databases (`V5ecu.zip`, CLIP XMLs, live ECU dumps) out of Git under `data/`.
- Follow the phased delivery order in `SPEC.md` and do not implement future phases early unless explicitly requested.
