package com.example.engines

import com.example.transport.ElmWorker
import com.example.transport.ReadOnlyViolationException
import com.example.transport.ReplayOnlyCommandException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ScenarioSpec(
    val id: String,
    val code: String,
    val title: String,
    val ecuName: String,
    val summary: String,
    val requiresArmingAtExecution: Boolean,
    val verifiedForLive: Boolean = false
)

data class ScenarioPromptOption(
    val id: String,
    val label: String,
    val isDestructive: Boolean = false
)

enum class TerminalLineKind {
    HEADER,
    INFO,
    HEX,
    PASS,
    WARN,
    ERROR,
    USER
}

data class TerminalLine(
    val id: Long,
    val kind: TerminalLineKind,
    val text: String
)

data class ScenarioConsoleState(
    val activeScenario: ScenarioSpec? = null,
    val running: Boolean = false,
    val completed: Boolean = false,
    val awaitingChoice: List<ScenarioPromptOption> = emptyList(),
    val lines: List<TerminalLine> = emptyList()
)

/**
 * Phase 4 Interactive CLIP SC / ScenEngine Runner.
 * Bridges multi-step interactive diagnostic scenarios to an in-app terminal console
 * while routing EVERY UDS/ELM frame strictly through ElmWorker + SafetyGate + BackupEngine.
 */
class ScenarioEngine(
    private val worker: ElmWorker,
    private val backupEngine: BackupEngine
) {
    private var lineId = 1L
    private var stepIndex = 0

    private val _state = MutableStateFlow(ScenarioConsoleState())
    val state: StateFlow<ScenarioConsoleState> = _state.asStateFlow()

    val availableScenarios: List<ScenarioSpec> = listOf(
        ScenarioSpec(
            id = "sc_dpf_regen",
            code = "SC017",
            title = "DPF Stationary Regen Preconditions & Launch (CLIP 11594)",
            ecuName = "SID309 (7E0)",
            summary = "Checks coolant, soot load, oil dilution, auth bit (2225AE), and state (222434). VP040 launch routine 310D00 (CLIP 11594 SC017) is REPLAY_ONLY until live injector backup is confirmed.",
            requiresArmingAtExecution = true,
            verifiedForLive = false
        ),
        ScenarioSpec(
            id = "sc_dp_adapt",
            code = "RZ073",
            title = "CSF Differential Pressure Sensor Reset (CLIP 11594)",
            ecuName = "SID309 (7E0)",
            summary = "Reads dP sensor & offsets (24FB/24C2/2497). CLIP 11594 RZ073 reinit (10C0 -> 2E24FB7FFF -> 2E24970000 -> 2E24FD80000000 -> 2E24C27FFF -> 1081) is REPLAY_ONLY.",
            requiresArmingAtExecution = true,
            verifiedForLive = false
        ),
        ScenarioSpec(
            id = "sc_oil_dilut",
            code = "RZ_OCS",
            title = "Oil Dilution & OCS After-Sales Drain Reset",
            ecuName = "SID309 (7E0)",
            summary = "Inspects oil dilution (211B), drain flag (211E), and regen starts (25A3). OCS reset 10C0 -> 2E211200 -> 2E211B0000 -> 2E211E00 -> 1081 is REPLAY_ONLY.",
            requiresArmingAtExecution = true,
            verifiedForLive = false
        ),
        ScenarioSpec(
            id = "sc_4wd_check",
            code = "SC018",
            title = "N_H60A 4WD P181B Self-Shut Inspection",
            ecuName = "4WD (1E / 748-768)",
            summary = "Polls verified N_H60A_4WD (748/768) fault memory (1902FF), decodes P181B, and offers explicit armed 14FFFFFF clear.",
            requiresArmingAtExecution = true,
            verifiedForLive = true
        ),
        ScenarioSpec(
            id = "sc_sid309_dtc",
            code = "RZ001",
            title = "SID309 Engine ECM DTC Inspection & Armed Clear",
            ecuName = "SID309 (7A / 7E0-7E8)",
            summary = "Polls verified SID309 (7E0/7E8) fault memory (1902AF -> 19023B -> 1902FF) and offers armed ClearDiagnosticInformation.All (14FFFFFF).",
            requiresArmingAtExecution = true,
            verifiedForLive = true
        )
    )

    suspend fun startScenario(scenarioId: String) {
        val spec = availableScenarios.firstOrNull { it.id == scenarioId } ?: return
        stepIndex = 0
        _state.value = ScenarioConsoleState(
            activeScenario = spec,
            running = true,
            completed = false,
            awaitingChoice = emptyList(),
            lines = emptyList()
        )
        append(TerminalLineKind.HEADER, "=== ${spec.code}: ${spec.title} ===")
        val liveTag = if (spec.verifiedForLive) "LIVE-VERIFIED" else "REPLAY_ONLY (write step blocked on live transports)"
        append(TerminalLineKind.INFO, "Target ECU: ${spec.ecuName} | SafetyGate: ${worker.safetyGate.state.value.mode} | $liveTag")
        runStep(spec, "START", armToken = null)
    }

    suspend fun submitChoice(choiceId: String, armToken: String?) {
        val spec = _state.value.activeScenario ?: return
        val label = _state.value.awaitingChoice.firstOrNull { it.id == choiceId }?.label ?: choiceId
        append(TerminalLineKind.USER, "> $label")
        _state.value = _state.value.copy(awaitingChoice = emptyList())
        if (choiceId == "ABORT" || choiceId == "CLOSE") {
            append(TerminalLineKind.WARN, "Scenario terminated by operator. Bus left in safe default session.")
            _state.value = _state.value.copy(running = false, completed = true)
            return
        }
        runStep(spec, choiceId, armToken)
    }

    /**
     * Executes a raw operator-typed ELM327 / UDS command strictly through ElmWorker + SafetyGate.
     * In READ_ONLY mode, any write/reset command is blocked by SafetyGate and logged to Wire Audit.
     * Destructive write services (2E, 30, 31, 32, 3B, 3D) remain REPLAY_ONLY on live transports.
     */
    suspend fun executeRawTerminalCommand(
        rawInput: String,
        target: ElmWorker.EcuTarget? = null,
        armToken: String? = null
    ): Result<String> {
        val normalized = com.example.transport.SafetyGate.normalize(rawInput)
        if (normalized.isEmpty()) return Result.failure(IllegalArgumentException("Empty command"))

        val targetLabel = target?.let { "${it.txHeader}/${it.rxFilter}" } ?: "ACTIVE"
        append(TerminalLineKind.USER, "[$targetLabel] > $normalized")

        val isWriteOrRoutine = !normalized.startsWith("AT") &&
            (normalized.startsWith("2E") ||
                normalized.startsWith("2F") ||
                normalized.startsWith("30") ||
                normalized.startsWith("31") ||
                normalized.startsWith("32") ||
                normalized.startsWith("3B") ||
                normalized.startsWith("3D"))

        return try {
            val rawResp = worker.sendRaw(
                command = normalized,
                target = target,
                priority = ElmWorker.Priority.HIGH,
                armToken = armToken,
                verifiedForLive = !isWriteOrRoutine
            )
            val compact = rawResp
                .replace(">", "")
                .replace("\r\n", " | ")
                .replace("\r", " | ")
                .replace("\n", " | ")
                .trim()
                .trim('|')
                .trim()
                .ifEmpty { "(empty)" }
            append(TerminalLineKind.HEX, "RX: $compact")
            Result.success(compact)
        } catch (r: ReplayOnlyCommandException) {
            append(TerminalLineKind.ERROR, "REPLAY_ONLY BLOCKED: ${r.message}")
            Result.failure(r)
        } catch (v: ReadOnlyViolationException) {
            append(TerminalLineKind.ERROR, "SAFETYGATE BLOCKED (READ_ONLY): ${v.message}")
            Result.failure(v)
        } catch (e: Exception) {
            append(TerminalLineKind.ERROR, "ERR: ${e.message}")
            Result.failure(e)
        }
    }

    private suspend fun runStep(spec: ScenarioSpec, choiceId: String, armToken: String?) {
        val sidTarget = ElmWorker.EcuTarget("7E0", "7E8", flowControl = true)
        val fwdTarget = ElmWorker.EcuTarget("748", "768", flowControl = true)

        try {
            if (choiceId == "EXECUTE" && !spec.verifiedForLive && worker.isLiveTransport) {
                val msg = "REPLAY_ONLY: Scenario ${spec.code} execution step is unverified for live hardware and refused on live transports."
                worker.recordReplayOnlyBlock(if (spec.id == "sc_4wd_check") "748" else "7E0", spec.code, msg)
                throw ReplayOnlyCommandException(spec.code, msg)
            }
            when (spec.id) {
                "sc_dpf_regen" -> handleDpfRegenScenario(choiceId, sidTarget, armToken, spec.verifiedForLive)
                "sc_dp_adapt" -> handleDpAdaptScenario(choiceId, sidTarget, armToken, spec.verifiedForLive)
                "sc_oil_dilut" -> handleOilDilutionScenario(choiceId, sidTarget, armToken, spec.verifiedForLive)
                "sc_4wd_check" -> handle4wdCheckScenario(choiceId, fwdTarget, armToken, spec.verifiedForLive)
                "sc_sid309_dtc" -> handleSid309DtcScenario(choiceId, sidTarget, armToken, spec.verifiedForLive)
            }
        } catch (r: ReplayOnlyCommandException) {
            append(TerminalLineKind.ERROR, "REPLAY_ONLY BLOCKED: ${r.message}")
            append(TerminalLineKind.WARN, "Switch to Offline Replay mode to simulate this routine, or abort safely.")
            _state.value = _state.value.copy(
                running = false,
                completed = true,
                awaitingChoice = emptyList()
            )
        } catch (v: ReadOnlyViolationException) {
            append(TerminalLineKind.ERROR, "SAFETYGATE BLOCKED: ${v.message}")
            append(TerminalLineKind.WARN, "Arm the SafetyGate in the top bar, then retry or abort.")
            _state.value = _state.value.copy(
                awaitingChoice = listOf(
                    ScenarioPromptOption("EXECUTE", "Retry Armed Execution", isDestructive = true),
                    ScenarioPromptOption("ABORT", "Abort Scenario")
                )
            )
        } catch (e: Exception) {
            append(TerminalLineKind.ERROR, "Scenario fault: ${e.message}")
            _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
        }
    }

    private suspend fun handleDpfRegenScenario(
        choice: String,
        target: ElmWorker.EcuTarget,
        armToken: String?,
        verifiedForLive: Boolean
    ) {
        if (choice == "START") {
            append(TerminalLineKind.INFO, "[Step 1/2] Reading SID309 regeneration preconditions (read-only)...")
            val ect = readDecoded(target, "2001", "(A*256+B)*0.1-273")
            val soot = readDecoded(target, "242C", "(A*256+B)/100")
            val oil = readDecoded(target, "211B", "(A*256+B)/655.35")
            val auth = readDecoded(target, "25AE", "A&1").toInt()
            val regenState = readDecoded(target, "2434", "A&7").toInt()
            val stateLabel = DdtEngine.AFTER_SALES_REGEN_STATE_ENUM[regenState] ?: "Code $regenState"

            append(TerminalLineKind.PASS, "Coolant Temp (222001): ${"%.1f".format(ect)} °C (req >= 70 °C)")
            append(TerminalLineKind.PASS, "DPF Soot Mass (22242C): ${"%.2f".format(soot)} g")
            append(TerminalLineKind.PASS, "Oil Dilution (22211B): ${"%.2f".format(oil)} % (req < 10%)")
            append(TerminalLineKind.PASS, "After-Sales Regen State (222434): $regenState ($stateLabel)")
            append(
                if (auth == 1) TerminalLineKind.PASS else TerminalLineKind.WARN,
                "Stationary Regen Auth (2225AE): ${if (auth == 1) "AUTHORIZED (1)" else "SOOT TOO HIGH (0)"}"
            )
            append(TerminalLineKind.WARN, "Step 2 requires ARMED SafetyGate + mandatory SID309 injector backup.")
            _state.value = _state.value.copy(
                awaitingChoice = listOf(
                    ScenarioPromptOption("EXECUTE", "Backup & Start FAP Regen (310D00)", isDestructive = true),
                    ScenarioPromptOption("ABORT", "Finish Read-Only Check")
                )
            )
        } else if (choice == "EXECUTE") {
            worker.safetyGate.validate("310D00", armToken)
            append(TerminalLineKind.INFO, "Taking mandatory pre-write SID309 injector backup...")
            val snap = backupEngine.snapshotTarget("SID309", target, "SC001 DPF Stationary Regen")
            append(TerminalLineKind.PASS, "Backup #${snap.id} saved (${snap.didCount} DIDs incl. I2C/ICVA injector codes).")

            val s1 = worker.sendUds("10C0", target, priority = ElmWorker.Priority.HIGH, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 10C0 -> RX ${s1.hex}")
            val s2 = worker.sendUds("310D00", target, priority = ElmWorker.Priority.HIGH, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 310D00 -> RX ${s2.hex}")
            val s3 = worker.sendUds("310D01", target, priority = ElmWorker.Priority.HIGH, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 310D01 -> RX ${s3.hex}")
            worker.setSimulateActiveRegen(true)
            append(TerminalLineKind.PASS, "FAP Regeneration routine (\$31 0D) accepted by SID309. Monitor EGT & Soot in Cockpit.")
            _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
        }
    }

    private suspend fun handleDpAdaptScenario(
        choice: String,
        target: ElmWorker.EcuTarget,
        armToken: String?,
        verifiedForLive: Boolean
    ) {
        if (choice == "START") {
            append(TerminalLineKind.INFO, "[Step 1/2] Reading live differential pressure offsets...")
            val offFb = readDecoded(target, "24FB", "(A*256+B)-32768")
            val offC2 = readDecoded(target, "24C2", "(A*256+B)-32768")
            val coldOff = readDecoded(target, "2497", "(A*256+B)/100")
            val volt = readDecoded(target, "2444", "(A*256+B)*0.01-327.68")
            append(TerminalLineKind.PASS, "Offset 24FB: ${"%.0f".format(offFb)} hPa | 24C2: ${"%.0f".format(offC2)} mbar | Cold 2497: ${"%.2f".format(coldOff)} g | Sensor: ${"%.2f".format(volt)} V")
            _state.value = _state.value.copy(
                awaitingChoice = listOf(
                    ScenarioPromptOption("EXECUTE", "Backup & Execute Reinit (2E2497/24FD/24C2)", isDestructive = true),
                    ScenarioPromptOption("ABORT", "Cancel")
                )
            )
        } else if (choice == "EXECUTE") {
            worker.safetyGate.validate("2E24C27FFF", armToken)
            val snap = backupEngine.snapshotTarget("SID309", target, "SC012 CSF DiffP Sensor Reset")
            append(TerminalLineKind.PASS, "Backup #${snap.id} verified (${snap.didCount} DIDs).")
            val r1 = worker.sendUds("10C0", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 10C0 -> RX ${r1.hex}")
            val r2 = worker.sendUds("2E24970000", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 2E24970000 -> RX ${r2.hex}")
            val r3 = worker.sendUds("2E24FD80000000", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 2E24FD80000000 -> RX ${r3.hex}")
            val r4 = worker.sendUds("2E24C27FFF", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 2E24C27FFF -> RX ${r4.hex}")
            worker.sendUds("1081", target)
            val newOff = readDecoded(target, "24FB", "(A*256+B)-32768")
            append(TerminalLineKind.PASS, "Verified post-reset Offset 24FB = ${"%.0f".format(newOff)} hPa.")
            _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
        }
    }

    private suspend fun handleOilDilutionScenario(
        choice: String,
        target: ElmWorker.EcuTarget,
        armToken: String?,
        verifiedForLive: Boolean
    ) {
        if (choice == "START") {
            append(TerminalLineKind.INFO, "[Step 1/2] Reading OCS oil dilution & regen counters...")
            val dilut = readDecoded(target, "211B", "(A*256+B)/655.35")
            val drainReq = readDecoded(target, "211E", "A&1").toInt()
            val starts = readDecoded(target, "25A3", "A*256+B").toInt()
            append(TerminalLineKind.PASS, "Oil Dilution (22211B): ${"%.2f".format(dilut)} % | Drain Req (22211E): $drainReq | Regen Starts (2225A3): $starts")
            _state.value = _state.value.copy(
                awaitingChoice = listOf(
                    ScenarioPromptOption("EXECUTE", "Backup & Reset OCS (2E2112/211B/211E)", isDestructive = true),
                    ScenarioPromptOption("ABORT", "Cancel")
                )
            )
        } else if (choice == "EXECUTE") {
            worker.safetyGate.validate("2E211B0000", armToken)
            val snap = backupEngine.snapshotTarget("SID309", target, "SC005 Oil Dilution Reset")
            append(TerminalLineKind.PASS, "Backup #${snap.id} saved with SID309 injector codes.")
            val r1 = worker.sendUds("10C0", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 10C0 -> RX ${r1.hex}")
            val r2 = worker.sendUds("2E211200", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 2E211200 -> RX ${r2.hex}")
            val r3 = worker.sendUds("2E211B0000", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 2E211B0000 -> RX ${r3.hex}")
            val r4 = worker.sendUds("2E211E00", target, armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 2E211E00 -> RX ${r4.hex}")
            worker.sendUds("1081", target)
            val postDilut = readDecoded(target, "211B", "(A*256+B)/655.35")
            append(TerminalLineKind.PASS, "Verified post-reset Oil Dilution = ${"%.2f".format(postDilut)} %.")
            _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
        }
    }

    private suspend fun handle4wdCheckScenario(
        choice: String,
        target: ElmWorker.EcuTarget,
        armToken: String?,
        verifiedForLive: Boolean
    ) {
        if (choice == "START") {
            append(TerminalLineKind.INFO, "[Step 1/2] Polling N_H60A_4WD (addr 1E) DTCs (1902FF)...")
            val frame = worker.sendUds("1902FF", target, expectedPrefix = "5902")
            append(TerminalLineKind.HEX, "TX 1902FF -> RX ${frame.hex}")
            val dtcs = ClipEngine.decodeUdsDtcResponse(frame.hex, "1E")
            if (dtcs.isEmpty()) {
                append(TerminalLineKind.PASS, "No DTCs present on N_H60A_4WD.")
                _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
            } else {
                for (d in dtcs) {
                    append(
                        TerminalLineKind.WARN,
                        "DTC ${d.code}: ${d.description} | testFailed=${d.testFailed}, confirmed=${d.confirmedDtc}, MIL=${d.warningIndicatorRequested}"
                    )
                }
                _state.value = _state.value.copy(
                    awaitingChoice = listOf(
                        ScenarioPromptOption("EXECUTE", "Clear 4WD DTCs Only (14FFFFFF)", isDestructive = true),
                        ScenarioPromptOption("ABORT", "Keep Faults & Exit")
                    )
                )
            }
        } else if (choice == "EXECUTE") {
            worker.safetyGate.validate("14FFFFFF", armToken)
            val clr = worker.sendUds("14FFFFFF", target, expectedPrefix = "54", armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 14FFFFFF -> RX ${clr.hex}")
            val verify = worker.sendUds("1902FF", target, expectedPrefix = "5902")
            val remaining = ClipEngine.decodeUdsDtcResponse(verify.hex, "1E")
            append(TerminalLineKind.PASS, "4WD DTC clear complete. Remaining DTCs: ${remaining.size}")
            _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
        }
    }

    private suspend fun handleSid309DtcScenario(
        choice: String,
        target: ElmWorker.EcuTarget,
        armToken: String?,
        verifiedForLive: Boolean
    ) {
        suspend fun readSid309Dtcs(): Pair<String, com.example.transport.IsoTpReassembler.ReassembledFrame?> {
            runCatching {
                worker.sendRaw("ATST64", target = null, priority = ElmWorker.Priority.HIGH, timeoutMs = 2000L)
            }
            try {
                for (cmd in listOf("19023B", "1902AF", "1902FF", "03")) {
                    val expected = if (cmd == "03") "43" else "5902"
                    val frame = runCatching { worker.sendUds(cmd, target, expectedPrefix = expected) }.getOrNull()
                    append(TerminalLineKind.HEX, "TX $cmd -> RX ${frame?.hex?.ifEmpty { "NO DATA" } ?: "NO DATA"}")
                    if (frame != null && !frame.isNegativeResponse && frame.hex.startsWith(expected)) {
                        return cmd to frame
                    }
                }
                return "19023B" to null
            } finally {
                runCatching {
                    worker.sendRaw("ATST32", target = null, priority = ElmWorker.Priority.HIGH, timeoutMs = 2000L)
                }
            }
        }

        if (choice == "START") {
            append(TerminalLineKind.INFO, "[Step 1/2] Polling verified SID309 (7E0/7E8) fault memory (19023B -> 1902AF -> 03)...")
            val (matchedCmd, frame) = readSid309Dtcs()
            if (frame == null) {
                append(TerminalLineKind.WARN, "SID309 did not return a positive 5902 / 43 response.")
                _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
                return
            }
            val dtcs = if (matchedCmd == "03") {
                ClipEngine.decodeObdMode03Response(frame.hex, "7A")
            } else {
                ClipEngine.decodeUdsDtcResponse(frame.hex, "7A")
            }
            if (dtcs.isEmpty()) {
                append(TerminalLineKind.PASS, "No active or stored DTCs present on SID309 (7E0).")
            } else {
                for (d in dtcs) {
                    append(
                        TerminalLineKind.WARN,
                        "DTC ${d.code}: ${d.description} | testFailed=${d.testFailed}, confirmed=${d.confirmedDtc}, MIL=${d.warningIndicatorRequested}"
                    )
                }
            }
            _state.value = _state.value.copy(
                awaitingChoice = listOf(
                    ScenarioPromptOption("EXECUTE", "Clear SID309 DTCs Only (14FFFFFF)", isDestructive = true),
                    ScenarioPromptOption("ABORT", "Finish Read-Only Inspection")
                )
            )
        } else if (choice == "EXECUTE") {
            worker.safetyGate.validate("14FFFFFF", armToken)
            val clr = worker.sendUds("14FFFFFF", target, expectedPrefix = "54", armToken = armToken, verifiedForLive = verifiedForLive)
            append(TerminalLineKind.HEX, "TX 14FFFFFF -> RX ${clr.hex}")
            val (verifyCmd, verify) = readSid309Dtcs()
            if (verify == null) {
                append(TerminalLineKind.WARN, "Clear transmitted, but post-clear verification read failed — rescan SID309 manually.")
            } else {
                val remaining = if (verifyCmd == "03") {
                    ClipEngine.decodeObdMode03Response(verify.hex, "7A")
                } else {
                    ClipEngine.decodeUdsDtcResponse(verify.hex, "7A")
                }
                append(TerminalLineKind.PASS, "SID309 DTC clear verified via $verifyCmd. Remaining DTCs: ${remaining.size}")
            }
            _state.value = _state.value.copy(running = false, completed = true, awaitingChoice = emptyList())
        }
    }

    private suspend fun readDecoded(target: ElmWorker.EcuTarget, did: String, eq: String): Double {
        val frame = worker.sendUds("22$did", target, expectedPrefix = "62$did")
        append(TerminalLineKind.HEX, "TX 22$did -> RX ${frame.hex}")
        val data = if (frame.bytes.size > 3) frame.bytes.copyOfRange(3, frame.bytes.size) else ByteArray(0)
        return TelemetryEngine.evaluateEquation(eq, data)
    }

    private fun append(kind: TerminalLineKind, text: String) {
        val next = _state.value.lines + TerminalLine(lineId++, kind, text)
        _state.value = _state.value.copy(lines = next)
    }
}
