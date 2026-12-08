---
trigger: always_on
description: Hard transport-level safety invariants preventing accidental ECU writes, DTC clears, or coding wipes
---

# ECU Transport Safety Invariants

1. **Default Read-Only Lock:** `SafetyGate` MUST boot in `READ_ONLY` mode on every server start and automatically relock on every disconnect or idle timeout (default 120s after unlock).
2. **Allowlist-Only Enforcement in `READ_ONLY`:** While locked, `SafetyGate.validate(raw_cmd)` MUST reject any frame that is not:
   - An ELM327 `AT` setup/info command (`ATZ`, `ATE0`, `ATL0`, `ATS0`, `ATH0`, `ATH1`, `ATSP*`, `ATCAF*`, `ATSH*`, `ATCRA*`, `ATFCSH*`, `ATFCSD*`, `ATFCSM*`, `ATAT*`, `ATST*`, `ATRV`), OR
   - Standard OBD-II read modes `01`, `02`, `03`, `07`, `09`, `0A`, OR
   - UDS read-only services `19` (ReadDTCInformation), `21` (ReadDataByLocalIdentifier), `22` (ReadDataByIdentifier), `3E` (TesterPresent).
3. **Explicitly Blocked While Locked:** Services `10` (non-default DiagnosticSessionControl such as `10C0` or `1003`), `11` (ECUReset), `14` (ClearDTC `14FFFFFF`), `27` (SecurityAccess), `2E` (WriteDataByIdentifier), `2F` / `30` (IOControl), `31` / `32` (RoutineControl), `3B` (WriteDataByLocalIdentifier), and `3D` (WriteMemoryByAddress) MUST raise `ReadOnlyViolationError` before touching the transport socket.
4. **Two-Step Armed Execution:** Unlocking writes requires an explicit `POST /api/connection/arm` call returning a short-lived `arm_token` (max 300s TTL). Every non-read endpoint MUST accept `dry_run=true` to return exact CAN TX/RX headers, raw hex payload, CLIP/DDT label, and risk tier (`SAFE_RESET`, `ACTUATOR`, `DTC_CLEAR`, `DANGEROUS_CODING`) before execution.
5. **Mandatory Pre-Write Backup:** Executing any `2E`, `3B`, `31`, or CLIP `RZ`/`VP` command MUST first trigger `BackupEngine.snapshot_target(ecu)` and refuse execution if the snapshot fails—specifically dumping `SID309` injector codes (`I2C`/`ICVA`) before any `SID309` write or reset.
6. **No Silent Global Clears:** Never expose a single-tap toolbar button that immediately fires `14FFFFFF`.
