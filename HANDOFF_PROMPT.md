# Antigravity Kickoff Prompts

Open this repository in Google Antigravity, confirm `data/ddt/V5ecu.zip` is in place, and run one phase at a time starting in `/plan` mode.

---

## Phase 1 Prompt (Start Here)

```text
/plan Read AGENTS.md, .agents/rules/ecu-safety.md, .agents/rules/protocol-hygiene.md, and SPEC.md, then inspect data/ddt/V5ecu.zip.
Create an Implementation Plan strictly for Phase 1 only:
1. Set up the Python 3.12+ environment from pyproject.toml and create backend/config.py loading config.example.toml / config.toml.
2. Implement SafetyGate (default READ_ONLY allowlist + arm_token TTL state machine) and ElmWorker (serialized priority queue + header caching + ISO-TP multi-frame reassembler + /ws/wire audit publisher).
3. Implement TcpTransport, SerialTransport, and ReplayTransport (seeded with verified SID309 hex captures, a 23-byte multi-frame 22255A fixture, and N_H60A_4WD 1902FF -> 590209181B0009 P181B).
4. Implement DdtEngine reading data/ddt/V5ecu.zip directly with automatic READ-ONLY vs WRITE-ENABLED screen tagging and verified bit/scale decoding.
5. Implement backend/main.py (single-worker lifespan), connection + DDT API routes, WebSocket /ws/wire, and a clean mobile-ready dark-mode UI in frontend/index.html (served at /) with connection bar, Read-Only Lock pill, SID309 screen browser/reader, and collapsible live hex wire drawer.
6. Write pytest suites (test_safety_gate.py, test_ddt_decoder.py, test_replay_e2e.py) covering every Phase 1 acceptance gate and verify all tests pass.

Stop after presenting the Phase 1 Implementation Plan for my review before writing code.
```

---

## Phase 2 Prompt (After Phase 1 Tests Are Green)

```text
/plan Review SPEC.md (Phase 2) and presets/*.csv.
Create an Implementation Plan for Phase 2 only:
1. Implement backend/engines/telemetry_engine.py with the SID309 driving preset, live differential pressure auto-probe (222542/222443/222541), Torque/Car Scanner CSV preset loader, and timestamped CSV recorder in data/logs/.
2. Add /api/telemetry/start, /api/telemetry/stop, /api/telemetry/dpf-history, and WebSocket /ws/telemetry.
3. Add a mobile-first Dashboard view (gauges, live EGT/soot/dP charts, active regen banner, CSV download) and a 10-row DPF Regen History table in frontend/.
4. Add pytest coverage against ReplayTransport for streaming telemetry, CSV recording, and 10-slot ISO-TP history decoding.

Stop for review before editing files.
```

---

## Phase 3 Prompt (After Cloning `vendor/pyren3` and Placing `data/clip/`)

```text
/plan Review SPEC.md (Phase 3), vendor/pyren3/, and data/clip/.
Create an Implementation Plan for Phase 3 only:
1. Implement backend/engines/backup_engine.py (pre-write JSON snapshots including SID309 I2C/ICVA injector code backup).
2. Implement backend/engines/clip_engine.py wrapping vendor/pyren3 (mod_db_manager, mod_scan_ecus, mod_ecu) through an ELM shim routed strictly via ElmWorker + SafetyGate.
3. Add /api/clip/scan, /api/clip/ecu/{addr}/commands, and /api/clip/ecu/{addr}/execute with mandatory dry_run=true hex preview and arm_token enforcement.
4. Add Modules/DTCs and CLIP Operations views in frontend/ with dry-run preview modal and risk-tier badges.
5. Add pytest verification against ReplayTransport proving P181B decoding, HTTP 403 + BLOCKED audit on un-armed RZ execution, and mandatory pre-write backup.

Stop for review before editing files.
```

---

## Phase 4 Prompt (After Phase 3 Tests Are Green)

```text
/plan Review SPEC.md (Phase 4).
Create an Implementation Plan for Phase 4 only:
1. Implement backend/engines/scenario_pty.py and WebSocket /ws/scenario bridging interactive PyREN3 SC / ScenEngine scripts to an in-browser terminal while routing all ELM commands through SafetyGate.
2. Add armed DDT write support with mandatory pre-write screen snapshot, before/after diff viewer, and rollback endpoint.
3. Verify both flows end-to-end in pytest against ReplayTransport.

Stop for review before editing files.
```
