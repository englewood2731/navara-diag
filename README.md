# navara-diag

Self-hosted FastAPI + WebSocket unified diagnostic web app for a **2017 Nissan Navara D23 (`YS23` / Renault `M9T` 2.3L dCi, Continental `SID309`, `X60A`/`X60B`)**.

Unifies three diagnostic workflows behind one serialized ELM327 transport and a hard transport-level **Read-Only Lock**:
1. **Live Telemetry & CSV Logging** (Car Scanner replacement: DPF soot, live differential pressure, EGTs, combustion mode, oil dilution, 10-regen EEPROM history).
2. **Dealer Multi-Module Scan & Guided Resets** (`PyREN3` / CLIP XML wrapper: `X60B` scan, decoded DTCs across `SID309`, `4WD`, `ABS-VDC`, `BCM`, `TCM`, categorized `RZ`/`AC`/`VP`/`SC`/`Extended` operations, mandatory pre-write backups).
3. **Raw DDT Parameter Browser & Rollback** (native `V5ecu.zip` reader with automatic `READ-ONLY` vs `WRITE-ENABLED` screen tagging, before/after diffs, and rollback snapshots).

## Local Assets Setup (Not Committed to Git)

Place your local databases in `data/` before starting:
- `data/ddt/V5ecu.zip` — DDT2000 JSON/layout archive
- `data/clip/` — Extracted Renault CLIP DB (`EcuRenault/`, `Vehicles/`, `Location/`) for Phase 3
- `vendor/pyren3/` — Cloned `pyren3` branch of `gitlab.com/py_ren/pyren` for Phase 3

Copy the example config:
```bash
cp config.example.toml config.toml
```

## Quick Start (Antigravity)

1. Open this repository folder in **Google Antigravity**.
2. Verify `.agents/rules/ecu-safety.md`, `.agents/rules/protocol-hygiene.md`, and `AGENTS.md` are active.
3. Paste the **Phase 1 Kickoff Prompt** from `HANDOFF_PROMPT.md` into Antigravity (`/plan` mode) and review the plan before approving implementation.

## Dev Commands (Once Phase 1 Is Scaffolded)

```bash
python3 -m venv .venv
.venv/bin/pip install -e ".[dev]"
.venv/bin/pytest -q
.venv/bin/uvicorn backend.main:app --workers 1 --host 0.0.0.0 --port 8000
```
