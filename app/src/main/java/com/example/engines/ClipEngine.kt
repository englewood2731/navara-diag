package com.example.engines

import com.example.data.BackupSnapshotEntity
import com.example.transport.ElmWorker
import com.example.transport.RiskTier
import kotlinx.serialization.Serializable

@Serializable
data class DecodedDtc(
    val code: String,
    val rawHex: String,
    val ftb: String,
    val statusByte: Int,
    val description: String,
    val testFailed: Boolean,
    val testFailedThisCycle: Boolean,
    val pendingDtc: Boolean,
    val confirmedDtc: Boolean,
    val testNotCompletedSinceClear: Boolean,
    val testFailedSinceClear: Boolean,
    val warningIndicatorRequested: Boolean
) {
    val severityLabel: String
        get() = when {
            testFailed && confirmedDtc -> "ACTIVE / PRESENT"
            confirmedDtc -> "STORED / MEMORIZED"
            pendingDtc -> "PENDING"
            else -> "HISTORICAL"
        }
}

@Serializable
data class VehicleModuleSpec(
    val addressHex: String,
    val code: String,
    val name: String,
    val txHeader: String,
    val rxFilter: String,
    val ecuFamily: String
)

data class ScannedModuleResult(
    val spec: VehicleModuleSpec,
    val responded: Boolean,
    val dtcs: List<DecodedDtc>,
    val latencyMs: Long
)

enum class ClipCommandCategory(val label: String) {
    RZ("RZ Resets"),
    AC("AC Actuators"),
    VP("VP Parameters"),
    SC("SC Scenarios"),
    EXTENDED("Extended")
}

data class ClipCommandSpec(
    val id: String,
    val moduleAddrHex: String,
    val category: ClipCommandCategory,
    val name: String,
    val description: String,
    val hexSequence: List<String>,
    val riskTier: RiskTier,
    val requiresPreWriteBackup: Boolean = true,
    val linkedScenarioId: String? = null,
    val verifiedForLive: Boolean = false
)

data class ClipDryRunPreview(
    val command: ClipCommandSpec,
    val module: VehicleModuleSpec,
    val txHeader: String,
    val rxFilter: String,
    val rawFrames: List<String>,
    val riskTier: RiskTier,
    val requiresPreWriteBackup: Boolean,
    val warningNote: String,
    val verifiedForLive: Boolean = false
)

data class ClipExecutionResult(
    val command: ClipCommandSpec,
    val backupSnapshot: BackupSnapshotEntity?,
    val responses: List<Pair<String, String>>,
    val success: Boolean,
    val summary: String
)

/**
 * Phase 3 PyREN3 / CLIP Dealer Multi-Module Scanner, UDS DTC Decoder,
 * and Categorized Command Engine (RZ / AC / VP / SC / Extended).
 *
 * Every bus frame flows strictly through ElmWorker + SafetyGate, and any
 * write/reset enforces dry-run preview, valid armToken, and mandatory pre-write backup.
 */
class ClipEngine(
    private val worker: ElmWorker,
    private val backupEngine: BackupEngine
) {
    fun listModules(): List<VehicleModuleSpec> = X60B_MODULES

    fun getModule(addrHex: String): VehicleModuleSpec? =
        X60B_MODULES.firstOrNull { it.addressHex.equals(addrHex, ignoreCase = true) }

    fun getCommandsForModule(addrHex: String): List<ClipCommandSpec> =
        COMMAND_CATALOG.filter { it.moduleAddrHex.equals(addrHex, ignoreCase = true) }

    /**
     * Sweeps all 10 X60B / N_H60A vehicle modules with UDS ReadDTCInformation (19 02 FF).
     */
    suspend fun scanAllModules(
        onProgress: (ScannedModuleResult) -> Unit = {}
    ): List<ScannedModuleResult> {
        val results = mutableListOf<ScannedModuleResult>()
        for (mod in X60B_MODULES) {
            val start = System.currentTimeMillis()
            val target = ElmWorker.EcuTarget(mod.txHeader, mod.rxFilter, flowControl = true)
            val frame = runCatching {
                worker.sendUds(
                    command = "1902FF",
                    target = target,
                    expectedPrefix = "5902",
                    priority = ElmWorker.Priority.HIGH
                )
            }.getOrNull()
            val elapsed = System.currentTimeMillis() - start
            val responded = frame != null && !frame.isNegativeResponse && frame.hex.startsWith("5902")
            val dtcs = if (responded && frame != null) {
                decodeUdsDtcResponse(frame.hex, mod.addressHex)
            } else emptyList()

            val result = ScannedModuleResult(
                spec = mod,
                responded = responded,
                dtcs = dtcs,
                latencyMs = elapsed
            )
            results += result
            onProgress(result)
        }
        return results
    }

    /**
     * Dry-run preview returning exact CAN TX/RX headers, hex sequence, risk tier,
     * and backup policy WITHOUT transmitting anything on the bus.
     */
    fun buildDryRunPreview(module: VehicleModuleSpec, command: ClipCommandSpec): ClipDryRunPreview {
        val warning = when (command.riskTier) {
            RiskTier.DANGEROUS_CODING -> "HIGH RISK: Modifies ECU non-volatile coding. Mandatory pre-write backup will run first."
            RiskTier.DTC_CLEAR -> "Clears module fault memory (14FFFFFF) on ${module.code} only. Never clears all modules silently."
            RiskTier.ACTUATOR -> "Activates hardware component on ${module.code}. Ensure vehicle is stationary with parking brake applied."
            RiskTier.SAFE_RESET -> "Resets learned adaptation values on ${module.code}. Mandatory SID309 injector backup runs first."
        }
        return ClipDryRunPreview(
            command = command,
            module = module,
            txHeader = module.txHeader,
            rxFilter = module.rxFilter,
            rawFrames = command.hexSequence,
            riskTier = command.riskTier,
            requiresPreWriteBackup = command.requiresPreWriteBackup,
            warningNote = warning,
            verifiedForLive = command.verifiedForLive
        )
    }

    /**
     * Executes an armed CLIP command with hard REPLAY_ONLY live guard, strict SafetyGate
     * validation, and mandatory pre-write backup.
     */
    suspend fun executeCommand(
        module: VehicleModuleSpec,
        command: ClipCommandSpec,
        armToken: String?
    ): ClipExecutionResult {
        val target = ElmWorker.EcuTarget(module.txHeader, module.rxFilter, flowControl = true)

        // 0. Hard REPLAY_ONLY guard: refuse unverified write/reset/backup commands on live transports
        if (!command.verifiedForLive && worker.isLiveTransport) {
            val seqStr = command.hexSequence.joinToString(";")
            val msg = "REPLAY_ONLY: Command ${command.id} ($seqStr) is not verified for live hardware and is blocked on live transports."
            worker.recordReplayOnlyBlock(module.txHeader, seqStr, msg)
            throw com.example.transport.ReplayOnlyCommandException(seqStr, msg)
        }

        // 1. Pre-validate every frame in the sequence via SafetyGate BEFORE taking a backup
        // so an un-armed click immediately fails cleanly and logs BLOCKED on wire audit.
        for (frameHex in command.hexSequence) {
            if (!worker.safetyGate.isReadOnlyAllowed(frameHex)) {
                try {
                    worker.safetyGate.validate(frameHex, armToken)
                } catch (e: Exception) {
                    worker.sendRaw(
                        command = frameHex,
                        target = target,
                        priority = ElmWorker.Priority.HIGH,
                        armToken = armToken,
                        verifiedForLive = command.verifiedForLive
                    )
                    throw e
                }
            }
        }

        // 2. Mandatory pre-write backup per ECU Safety Invariant #5
        val backup = if (command.requiresPreWriteBackup) {
            backupEngine.snapshotTarget(
                ecuName = "${module.code} (${module.ecuFamily})",
                target = target,
                reason = "Pre-write backup before ${command.id}: ${command.name}"
            )
        } else null

        val responses = mutableListOf<Pair<String, String>>()
        for (frameHex in command.hexSequence) {
            val frame = worker.sendUds(
                command = frameHex,
                target = target,
                priority = ElmWorker.Priority.HIGH,
                armToken = armToken,
                verifiedForLive = command.verifiedForLive
            )
            responses += frameHex to frame.hex
            if (frame.isNegativeResponse) {
                return ClipExecutionResult(
                    command = command,
                    backupSnapshot = backup,
                    responses = responses,
                    success = false,
                    summary = "ECU rejected $frameHex: ${frame.nrcDescription}"
                )
            }
        }

        return ClipExecutionResult(
            command = command,
            backupSnapshot = backup,
            responses = responses,
            success = true,
            summary = "${command.id} (${command.name}) completed cleanly on ${module.code}."
        )
    }

    companion object {
        /**
         * Decodes ISO 14229 UDS 0x59 0x02 response:
         * `59 02 <availMask> [<DTC_HI> <DTC_LO> <FTB> <STATUS>]...`
         *
         * Verified against real Navara D23 N_H60A_4WD capture:
         * `590209181B0009` -> `P181B` (`INCOMP SELF SHUT`, testFailed=true, confirmedDTC=true, warningIndicatorRequested=false)
         */
        fun decodeUdsDtcResponse(hex: String, moduleAddrHex: String = ""): List<DecodedDtc> {
            val clean = hex.trim().uppercase().replace(" ", "")
            if (!clean.startsWith("5902") || clean.length < 6) return emptyList()

            val dtcPayload = clean.substring(6) // skip 59 02 <availMask>
            val results = mutableListOf<DecodedDtc>()

            var idx = 0
            while (idx + 8 <= dtcPayload.length) {
                val chunk = dtcPayload.substring(idx, idx + 8)
                val b0 = chunk.substring(0, 2).toInt(16)
                val b1 = chunk.substring(2, 4).toInt(16)
                val ftb = chunk.substring(4, 6)
                val status = chunk.substring(6, 8).toInt(16)

                val prefixChar = when ((b0 ushr 6) and 0x03) {
                    0 -> 'P'
                    1 -> 'C'
                    2 -> 'B'
                    else -> 'U'
                }
                val d1 = (b0 ushr 4) and 0x03
                val d2 = b0 and 0x0F
                val d3 = (b1 ushr 4) and 0x0F
                val d4 = b1 and 0x0F
                val code = "%c%X%X%X%X".format(prefixChar, d1, d2, d3, d4)

                results += DecodedDtc(
                    code = code,
                    rawHex = chunk,
                    ftb = ftb,
                    statusByte = status,
                    description = lookupDtcDescription(code, moduleAddrHex),
                    testFailed = (status and 0x01) != 0,
                    testFailedThisCycle = (status and 0x02) != 0,
                    pendingDtc = (status and 0x04) != 0,
                    confirmedDtc = (status and 0x08) != 0,
                    testNotCompletedSinceClear = (status and 0x10) != 0,
                    testFailedSinceClear = (status and 0x20) != 0,
                    warningIndicatorRequested = (status and 0x80) != 0
                )
                idx += 8
            }
            return results
        }

        private fun lookupDtcDescription(code: String, moduleAddrHex: String): String {
            return KNOWN_D23_DTCS["${moduleAddrHex.uppercase()}:$code"]
                ?: KNOWN_D23_DTCS[code]
                ?: "Manufacturer Specific Fault ($code)"
        }

        private val KNOWN_D23_DTCS = mapOf(
            "1E:P181B" to "INCOMP SELF SHUT (Transfer Case Motor Self-Shut Incomplete)",
            "P181B" to "INCOMP SELF SHUT (Transfer Case Motor Self-Shut Incomplete)",
            "01:C1035" to "Steering Angle Sensor Signal Plausibility",
            "C1035" to "Steering Angle Sensor Signal Plausibility",
            "26:B1560" to "BCM Battery Saver / Cabin Lighting Circuit Open",
            "B1560" to "BCM Battery Saver / Cabin Lighting Circuit Open",
            "P2002" to "DPF Particulate Filter Efficiency Below Threshold",
            "P242F" to "DPF Particulate Filter Restriction — Ash Accumulation",
            "P2453" to "DPF Differential Pressure Sensor Circuit Range/Performance",
            "P2463" to "DPF Particulate Filter Soot Accumulation Too High",
            "P0544" to "Exhaust Gas Temperature Sensor Bank 1 Sensor 1"
        )

        val X60B_MODULES = listOf(
            VehicleModuleSpec("7A", "SID309", "Engine ECM (M9T 2.3 dCi)", "7E0", "7E8", "SID309"),
            VehicleModuleSpec("1E", "4WD", "All-Mode 4x4 Transfer Case", "746", "766", "N_H60A_4WD"),
            VehicleModuleSpec("01", "ABS-VDC", "ABS / Vehicle Dynamic Control", "740", "760", "N_H60A_ABS"),
            VehicleModuleSpec("1B", "DIFF_LOCK", "Rear Differential Lock", "75B", "77B", "N_H60A_DIFF"),
            VehicleModuleSpec("26", "BCM", "Body Control Module", "745", "765", "N_H60B_BCM"),
            VehicleModuleSpec("27", "USM", "Underhood Switching Module", "74D", "76D", "N_H60B_USM"),
            VehicleModuleSpec("29", "HVAC", "Climate Control", "744", "764", "N_H60B_HVAC"),
            VehicleModuleSpec("2C", "AB-SRS", "Airbag / SRS Restraints", "752", "772", "N_H60B_SRS"),
            VehicleModuleSpec("51", "METER", "Instrument Cluster", "743", "763", "N_H60B_METER"),
            VehicleModuleSpec("6E", "TCM", "Transmission Control Module", "7E1", "7E9", "N_H60B_TCM")
        )

        val COMMAND_CATALOG = listOf(
            // SID309 (7A)
            ClipCommandSpec(
                id = "RZ012",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.RZ,
                name = "Reset DPF Differential Pressure Adaptation",
                description = "Resets learned zero-offset adaptation (24FB / 24C2) after replacing DPF pressure sensor or hoses.",
                hexSequence = listOf("10C0", "31010402", "1001"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "RZ005",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.RZ,
                name = "Reset Oil Dilution Counter (OCS)",
                description = "Clears oil dilution percentage (211B) and oil-drain request flag after fresh engine oil change.",
                hexSequence = listOf("10C0", "31010205", "1001"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "RZ007",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.RZ,
                name = "Reset DPF Soot Mass (New Filter Only)",
                description = "Resets soot mass counter (242C) strictly after physical DPF replacement or professional kiln clean.",
                hexSequence = listOf("10C0", "31010301", "1001"),
                riskTier = RiskTier.DANGEROUS_CODING,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "AC014",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.AC,
                name = "Actuate Low-Pressure EGR Valve Sweep",
                description = "Commands LP-EGR actuator open/close sweep to verify valve travel and feedback voltage.",
                hexSequence = listOf("10C0", "2F041003FF", "1001"),
                riskTier = RiskTier.ACTUATOR,
                requiresPreWriteBackup = false,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "VP010",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.VP,
                name = "Verify / Re-Snapshot Injector IMA Codes",
                description = "Reads and archives replay fixture injector calibration DIDs (2701-2704 — REPLAY_ONLY until verified against ECU XML).",
                hexSequence = listOf("222701", "222702", "222703", "222704"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = false,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "SC001",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.SC,
                name = "Guided DPF Stationary Regeneration",
                description = "Interactive scenario checking coolant, soot load, and authorization flags before optional regen routine.",
                hexSequence = listOf("222001", "22242C", "2225AE"),
                riskTier = RiskTier.ACTUATOR,
                requiresPreWriteBackup = true,
                linkedScenarioId = "sc_dpf_regen",
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "EXT_CLR_7E0",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.EXTENDED,
                name = "Clear SID309 Fault Memory Only",
                description = "Sends UDS ClearDiagnosticInformation (14FFFFFF) strictly to SID309 (7E0) after armed confirmation.",
                hexSequence = listOf("14FFFFFF"),
                riskTier = RiskTier.DTC_CLEAR,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            ),
            // 4WD (1E)
            ClipCommandSpec(
                id = "RZ_4WD_01",
                moduleAddrHex = "1E",
                category = ClipCommandCategory.RZ,
                name = "Reset 4WD Transfer Case Self-Shut Counter",
                description = "Clears shift actuator self-shut fault state after verifying transfer case motor harness.",
                hexSequence = listOf("10C0", "31010101", "1001"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "EXT_CLR_1E",
                moduleAddrHex = "1E",
                category = ClipCommandCategory.EXTENDED,
                name = "Clear 4WD (1E) Fault Memory Only",
                description = "Clears DTCs (including P181B) strictly on N_H60A_4WD (746) after armed confirmation.",
                hexSequence = listOf("14FFFFFF"),
                riskTier = RiskTier.DTC_CLEAR,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            ),
            // ABS-VDC (01)
            ClipCommandSpec(
                id = "EXT_CLR_01",
                moduleAddrHex = "01",
                category = ClipCommandCategory.EXTENDED,
                name = "Clear ABS-VDC (01) Fault Memory Only",
                description = "Clears stored faults on ABS-VDC (740) after armed confirmation.",
                hexSequence = listOf("14FFFFFF"),
                riskTier = RiskTier.DTC_CLEAR,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            ),
            // BCM (26)
            ClipCommandSpec(
                id = "EXT_CLR_26",
                moduleAddrHex = "26",
                category = ClipCommandCategory.EXTENDED,
                name = "Clear BCM (26) Fault Memory Only",
                description = "Clears stored faults on BCM (745) after armed confirmation.",
                hexSequence = listOf("14FFFFFF"),
                riskTier = RiskTier.DTC_CLEAR,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            )
        )
    }
}
