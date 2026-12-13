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
    val ecuFamily: String,
    val dtcReadCmd: String = "1902FF",
    val dtcReadFallbacks: List<String> = emptyList(),
    val fittedOnTargetTrim: Boolean = true,
    val verifiedForLive: Boolean = false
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
 * write/reset enforces dry-run preview, valid armToken, verified CAN header /
 * command live-safety check, and mandatory pre-write backup.
 */
class ClipEngine(
    private val worker: ElmWorker,
    private val backupEngine: BackupEngine,
    private val profileProvider: () -> VehicleProfileBundle? = { VehicleProfileLoader.current() }
) {
    fun listModules(fittedOnly: Boolean = false): List<VehicleModuleSpec> {
        val base = profileProvider()?.modules
            ?.takeIf { it.isNotEmpty() }
            ?.map { it.toVehicleModuleSpec() }
            ?: X60B_MODULES
        return if (fittedOnly) base.filter { it.fittedOnTargetTrim } else base
    }

    fun getModule(addrHex: String): VehicleModuleSpec? =
        listModules(fittedOnly = false).firstOrNull { it.addressHex.equals(addrHex, ignoreCase = true) }

    fun getCommandsForModule(addrHex: String): List<ClipCommandSpec> =
        COMMAND_CATALOG.filter { it.moduleAddrHex.equals(addrHex, ignoreCase = true) }

    /**
     * Sweeps verified x60A / x60B vehicle modules with read-only UDS ReadDTCInformation (19 02 xx)
     * and OBD-II Mode 03 fallback on SID309.
     *
     * Raises ELM327 response timeout (`ATST64` ~400 ms) for the sweep and restores `ATST32` in
     * `finally` so slow SID309 (ECU 11594) DTC responses are not clipped at ~250 ms. On SID309 (7A),
     * always tries every configured fallback (`19023B` -> `1902AF` -> `1902FF` -> `03`) even if an
     * earlier mask returns `NO DATA`.
     */
    suspend fun scanAllModules(
        fittedOnly: Boolean = false,
        onProgress: (ScannedModuleResult) -> Unit = {}
    ): List<ScannedModuleResult> {
        val activeProfile = profileProvider()
        val modulesToScan = listModules(fittedOnly = fittedOnly)
        val results = mutableListOf<ScannedModuleResult>()

        runCatching {
            worker.sendRaw("ATST64", target = null, priority = ElmWorker.Priority.HIGH, timeoutMs = 2000L)
        }
        try {
            for (mod in modulesToScan) {
                val start = System.currentTimeMillis()
                val target = ElmWorker.EcuTarget(mod.txHeader, mod.rxFilter, flowControl = true)
                val probes = (listOf(mod.dtcReadCmd) + mod.dtcReadFallbacks).distinct()
                val isPrimaryEcm = mod.addressHex.equals("7A", ignoreCase = true)
                var matchedFrame: com.example.transport.IsoTpReassembler.ReassembledFrame? = null
                var matchedProbeCmd: String? = null

                for (probeCmd in probes) {
                    val isObdMode03 = probeCmd.equals("03", ignoreCase = true)
                    val expectedPrefix = if (isObdMode03) "43" else "5902"
                    val frame = runCatching {
                        worker.sendUds(
                            command = probeCmd,
                            target = target,
                            expectedPrefix = expectedPrefix,
                            priority = ElmWorker.Priority.HIGH
                        )
                    }.getOrNull()
                    if (frame != null && !frame.isNegativeResponse && frame.hex.startsWith(expectedPrefix)) {
                        matchedFrame = frame
                        matchedProbeCmd = probeCmd
                        break
                    }
                    // For non-ECM modules, stop retrying alternate masks if the module did not reply at all (NO DATA / timeout)
                    // so unfitted optional trims don't slow down full scans. For SID309 (7A), keep trying fallbacks.
                    val noReply = frame == null || (!frame.isNegativeResponse && !frame.hex.startsWith(expectedPrefix))
                    if (noReply && !isPrimaryEcm) {
                        break
                    }
                }

                val elapsed = System.currentTimeMillis() - start
                val responded = matchedFrame != null
                val dtcs = if (matchedFrame != null) {
                    if (matchedProbeCmd.equals("03", ignoreCase = true)) {
                        decodeObdMode03Response(matchedFrame.hex, mod.addressHex, activeProfile)
                    } else {
                        decodeUdsDtcResponse(matchedFrame.hex, mod.addressHex, activeProfile)
                    }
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
        } finally {
            runCatching {
                worker.sendRaw("ATST32", target = null, priority = ElmWorker.Priority.HIGH, timeoutMs = 2000L)
            }
        }
        return results
    }

    /**
     * Dry-run preview returning exact CAN TX/RX headers, hex sequence, risk tier,
     * and backup policy WITHOUT transmitting anything on the bus.
     */
    fun buildDryRunPreview(module: VehicleModuleSpec, command: ClipCommandSpec): ClipDryRunPreview {
        val effectiveLiveVerified = module.verifiedForLive && command.verifiedForLive
        val baseWarning = when (command.riskTier) {
            RiskTier.DANGEROUS_CODING -> "HIGH RISK: Modifies ECU non-volatile coding. Mandatory pre-write backup will run first."
            RiskTier.DTC_CLEAR -> "Clears module fault memory (14FFFFFF) on ${module.code} only. Never clears all modules silently."
            RiskTier.ACTUATOR -> "Activates hardware component on ${module.code}. Ensure vehicle is stationary with parking brake applied."
            RiskTier.SAFE_RESET -> "Resets learned adaptation values on ${module.code}. Mandatory SID309 injector backup runs first."
        }
        val warning = if (!module.verifiedForLive) {
            "$baseWarning NOTE: CAN TX/RX header ${module.txHeader}/${module.rxFilter} for ${module.code} is not confirmed in the reference ECU dumps — excluded from live bus writes (REPLAY_ONLY)."
        } else {
            baseWarning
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
            verifiedForLive = effectiveLiveVerified
        )
    }

    /**
     * Executes an armed CLIP command with hard REPLAY_ONLY live guard (checking both module
     * CAN header verification and command verification), strict SafetyGate validation,
     * and mandatory pre-write backup.
     */
    suspend fun executeCommand(
        module: VehicleModuleSpec,
        command: ClipCommandSpec,
        armToken: String?
    ): ClipExecutionResult {
        val target = ElmWorker.EcuTarget(module.txHeader, module.rxFilter, flowControl = true)
        val effectiveLiveVerified = module.verifiedForLive && command.verifiedForLive

        // 0. Hard REPLAY_ONLY guard: refuse unverified commands OR unverified-header module writes on live transports
        if (!effectiveLiveVerified && worker.isLiveTransport) {
            val seqStr = command.hexSequence.joinToString(";")
            val reason = if (!module.verifiedForLive) {
                "REPLAY_ONLY: Module ${module.code} (addr ${module.addressHex}) CAN header ${module.txHeader}/${module.rxFilter} is unverified in reference dumps; live bus write ${command.id} refused."
            } else {
                "REPLAY_ONLY: Command ${command.id} ($seqStr) is blocked on live transports until SID309 pre-write injector read DIDs are confirmed."
            }
            worker.recordReplayOnlyBlock(module.txHeader, seqStr, reason)
            throw com.example.transport.ReplayOnlyCommandException(seqStr, reason)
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
                        verifiedForLive = effectiveLiveVerified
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
                verifiedForLive = effectiveLiveVerified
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
        fun decodeUdsDtcResponse(
            hex: String,
            moduleAddrHex: String = "",
            profile: VehicleProfileBundle? = VehicleProfileLoader.current()
        ): List<DecodedDtc> {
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
                    description = lookupDtcDescription(code, moduleAddrHex, profile),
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

        /**
         * Decodes ISO 15031 / SAE J1979 OBD-II Mode 03 response over CAN (ISO 15765-4):
         * `43 <count> [<DTC_HI> <DTC_LO>]...` (e.g. `4300` = 0 DTCs, `43012002` = `P2002`).
         */
        fun decodeObdMode03Response(
            hex: String,
            moduleAddrHex: String = "7A",
            profile: VehicleProfileBundle? = VehicleProfileLoader.current()
        ): List<DecodedDtc> {
            val clean = hex.trim().uppercase().replace(" ", "")
            if (!clean.startsWith("43") || clean.length < 4) return emptyList()

            val countByte = clean.substring(2, 4).toIntOrNull(16) ?: return emptyList()
            if (countByte == 0) return emptyList()

            val payload = clean.substring(4)
            val results = mutableListOf<DecodedDtc>()
            var idx = 0
            while (idx + 4 <= payload.length && results.size < countByte) {
                val chunk = payload.substring(idx, idx + 4)
                if (chunk == "0000") {
                    idx += 4
                    continue
                }
                val b0 = chunk.substring(0, 2).toInt(16)
                val b1 = chunk.substring(2, 4).toInt(16)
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
                    ftb = "00",
                    statusByte = 0x08,
                    description = lookupDtcDescription(code, moduleAddrHex, profile),
                    testFailed = false,
                    testFailedThisCycle = false,
                    pendingDtc = false,
                    confirmedDtc = true,
                    testNotCompletedSinceClear = false,
                    testFailedSinceClear = true,
                    warningIndicatorRequested = false
                )
                idx += 4
            }
            return results
        }

        private fun lookupDtcDescription(
            code: String,
            moduleAddrHex: String,
            profile: VehicleProfileBundle? = VehicleProfileLoader.current()
        ): String {
            val scopedKey = "${moduleAddrHex.uppercase()}:$code"
            return profile?.dtcDescriptions?.get(scopedKey)
                ?: profile?.dtcDescriptions?.get(code)
                ?: KNOWN_D23_DTCS[scopedKey]
                ?: KNOWN_D23_DTCS[code]
                ?: "Manufacturer Specific Fault ($code)"
        }

        private val KNOWN_D23_DTCS = mapOf(
            "1E:P181B" to "INCOMP SELF SHUT (Transfer Case Motor Self-Shut Incomplete)",
            "P181B" to "INCOMP SELF SHUT (Transfer Case Motor Self-Shut Incomplete)",
            "1B:P18CD" to "INCOMP SELF SHUT (Rear Differential Lock Self-Shut Incomplete)",
            "P18CD" to "INCOMP SELF SHUT (Rear Differential Lock Self-Shut Incomplete)",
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

        /**
         * Canonical 11-bit CAN TX/RX headers verified verbatim from
         * DDT2000data/vehicles/x60A/addressing.xml and x60B/addressing.xml
         * (d23_can_headers_and_alliance_ecus.txt Section 3).
         */
        val VERIFIED_X60_CAN_HEADERS: Map<String, Pair<String, String>> = mapOf(
            "01" to ("740" to "760"), // ABS-VDC
            "06" to ("790" to "791"), // Energy Management Control Unit
            "08" to ("758" to "778"), // Tyre Pressure Measurement System (TPMS)
            "09" to ("7E3" to "7EB"), // Motor Control (Hybrid)
            "0E" to ("74E" to "76E"), // Parking Sonar
            "1B" to ("7A4" to "7AC"), // Diff Lock Control System
            "1E" to ("748" to "768"), // 4 Wheels Drive (All-Mode 4x4)
            "24" to ("75D" to "77D"), // ACC
            "26" to ("745" to "765"), // Body Control Module (BCM)
            "27" to ("74D" to "76D"), // Underhood Switching Module (USM)
            "29" to ("744" to "764"), // Climate Control (HVAC)
            "2B" to ("723" to "735"), // Laser Radar ACC
            "2C" to ("752" to "772"), // Airbag-SRS
            "40" to ("707" to "727"), // Lane Keep System
            "51" to ("743" to "763"), // Meter Cluster
            "58" to ("747" to "767"), // Navigation-UCC-ITM
            "61" to ("7B7" to "7BA"), // Around View Monitoring System (AVM)
            "6E" to ("7E1" to "7E9"), // Automatic Transmission (TCM)
            "77" to ("7CA" to "7DA"), // Data Communication Module (TCU_AIVC)
            "78" to ("746" to "783"), // Data Communication Module Nissan
            "7A" to ("7E0" to "7E8"), // Engine Control Module (SID309)
            "91" to ("7E5" to "7ED"), // Lithium Battery Controller
            "D3" to ("7E6" to "7EE")  // Urea Dosing Control Module (DCU17PC42)
        )

        /**
         * All 17 verified x60A / x60B Nissan Navara D23 / Alliance modules with exact 11-bit CAN TX/RX headers
         * from addressing.xml. Marked verifiedForLive=true for read-only DTC sweeps and explicit armed
         * per-module 14FFFFFF DTC clears.
         */
        val X60B_MODULES = listOf(
            VehicleModuleSpec("7A", "SID309", "Engine ECM (M9T 2.3 dCi)", "7E0", "7E8", "SID309", dtcReadCmd = "19023B", dtcReadFallbacks = listOf("1902AF", "1902FF", "03"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("1E", "4WD", "All-Mode 4x4 Transfer Case", "748", "768", "N_H60A_4WD", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("01", "ABS-VDC", "ABS / Vehicle Dynamic Control", "740", "760", "N_H60A_ABS-VDC", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("1B", "DIFF_LOCK", "Rear Differential Lock", "7A4", "7AC", "N_H60A_DIFF_LOCK", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("26", "BCM", "Body Control Module", "745", "765", "N_H60B_BCM", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("27", "USM", "Underhood Switching Module", "74D", "76D", "N_H60B_USM", dtcReadCmd = "1902AF", dtcReadFallbacks = listOf("1902FF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("29", "HVAC", "Climate Control", "744", "764", "N_H60B_HVAC", dtcReadCmd = "1902AF", dtcReadFallbacks = listOf("1902FF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("2C", "AB-SRS", "Airbag / SRS Restraints", "752", "772", "N_H60B_AB-SRS", dtcReadCmd = "19020F", dtcReadFallbacks = listOf("1902FF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("51", "METER", "Instrument Cluster", "743", "763", "N_H60A_METER", dtcReadCmd = "1902AF", dtcReadFallbacks = listOf("1902FF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("6E", "TCM", "Automatic Transmission", "7E1", "7E9", "N_H60B_TCM", dtcReadCmd = "19020F", dtcReadFallbacks = listOf("1902FF"), fittedOnTargetTrim = true, verifiedForLive = true),
            VehicleModuleSpec("0E", "SONAR", "Parking Sonar", "74E", "76E", "N_H60A_SONAR", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = false, verifiedForLive = true),
            VehicleModuleSpec("08", "TPMS", "Tyre Pressure Monitoring", "758", "778", "N_H60B_TPMS", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = false, verifiedForLive = true),
            VehicleModuleSpec("2B", "RADAR", "Laser Radar (ACC)", "723", "735", "N_H60A_RADAR", dtcReadCmd = "19020F", dtcReadFallbacks = listOf("1902FF"), fittedOnTargetTrim = false, verifiedForLive = true),
            VehicleModuleSpec("58", "NAV", "Navigation / UCC / ITM", "747", "767", "N_H60A_NAV", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = false, verifiedForLive = true),
            VehicleModuleSpec("61", "AVM", "Around View Monitoring", "7B7", "7BA", "N_H60A_AVM", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = false, verifiedForLive = true),
            VehicleModuleSpec("77", "TCU_AIVC", "Data Communication Module", "7CA", "7DA", "TCU_AIVC", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = false, verifiedForLive = true),
            VehicleModuleSpec("D3", "DCU17PC42", "Urea Dosing Control Module", "7E6", "7EE", "DCU17PC42", dtcReadCmd = "1902FF", dtcReadFallbacks = listOf("1902AF"), fittedOnTargetTrim = false, verifiedForLive = true)
        )

        /**
         * Factory CLIP v247 (ECU 11594 INJ_NISSAN_U60_M9T) & SID309 DDT2000 command catalog.
         * All destructive 2E / 31 / 30 routines remain hard-gated as REPLAY_ONLY until live
         * READ_ONLY injector backup is verified on the vehicle.
         */
        val COMMAND_CATALOG: List<ClipCommandSpec> = listOf(
            ClipCommandSpec(
                id = "RZ073",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.RZ,
                name = "Particle Filter Diff. Pressure Sensor Reset",
                description = "CLIP 11594 RZ073 (2E24FB7FFF) + SID309 CSF diff-pressure & soot offset reinit (10C0 -> 2E24FB7FFF -> 2E24970000 -> 2E24FD80000000 -> 2E24C27FFF -> 1081). REPLAY_ONLY until live backup is confirmed.",
                hexSequence = listOf("10C0", "2E24FB7FFF", "2E24970000", "2E24FD80000000", "2E24C27FFF", "1081"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "RZ012",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.RZ,
                name = "EGR Valve Programming (CLIP 11594)",
                description = "Factory CLIP 11594 RZ012 EGR valve programming adaptives (10C0 -> 2E242A0214 -> 2E24290214 -> 2E247900 -> 1081). REPLAY_ONLY.",
                hexSequence = listOf("10C0", "2E242A0214", "2E24290214", "2E247900", "1081"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "RZ_OCS",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.RZ,
                name = "Reset OCS Oil Dilution & After-Sales Oil Drain",
                description = "SID309 OCS Writing 1/2 sequence (10C0 -> 2E211200 -> 2E211B0000 -> 2E211E00 -> 1081) after engine oil change. REPLAY_ONLY.",
                hexSequence = listOf("10C0", "2E211200", "2E211B0000", "2E211E00", "1081"),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "SC051",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.SC,
                name = "Adaptives After Replacing Particle Filter (CSF_component_5)",
                description = "CLIP 11594 SC051 / SID309 CSF_component_5 Reset macro reinitializing 2482/2483/2484/2488/2497/2499/24A5/24FD strictly after physical DPF replacement. REPLAY_ONLY.",
                hexSequence = listOf(
                    "10C0",
                    "2E24820000",
                    "2E24830000",
                    "2E24840000",
                    "2E24880000",
                    "2E24970000",
                    "2E249900",
                    "2E24A50000",
                    "2E24FD80000000",
                    "1081"
                ),
                riskTier = RiskTier.DANGEROUS_CODING,
                requiresPreWriteBackup = true,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "AC014",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.AC,
                name = "Actuate Low-Pressure EGR Valve (\$30 51)",
                description = "SID309 Output Control (\$30) for Output Temporary Control 0x51 (Low pressure EGR): Start (305100), Status (305101), Stop (305111). REPLAY_ONLY.",
                hexSequence = listOf("10C0", "305100", "305101", "305111", "1081"),
                riskTier = RiskTier.ACTUATOR,
                requiresPreWriteBackup = false,
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "SC075",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.VP,
                name = "Read SID309 Injector CKS + I2C + ICVA (RO)",
                description = "CLIP 11594 ID009-ID012 / SID309_87_700_88_820_V01 DataRead commands: 2180, F187, F190, CKS FD1D/3C/3D/3E, I2C FD0D-FD10, ICVA FE61-FE64. Safe READ_ONLY live dump.",
                hexSequence = listOf(
                    "2180", "22F187", "22F190",
                    "22FD1D", "22FD3C", "22FD3D", "22FD3E",
                    "22FD0D", "22FD0E", "22FD0F", "22FD10",
                    "22FE61", "22FE62", "22FE63", "22FE64"
                ),
                riskTier = RiskTier.SAFE_RESET,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            ),
            ClipCommandSpec(
                id = "SC017",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.SC,
                name = "Particle Filter Stationary Regeneration (CLIP 11594)",
                description = "CLIP 11594 SC017 interactive scenario checking coolant, soot load, auth bit (2225AE), and state (222434) before VP040 StartRoutine (310D00) / VP298 StopRoutine (320D00). REPLAY_ONLY.",
                hexSequence = listOf("222001", "22242C", "2225AE", "222434"),
                riskTier = RiskTier.ACTUATOR,
                requiresPreWriteBackup = true,
                linkedScenarioId = "sc_dpf_regen",
                verifiedForLive = false
            ),
            ClipCommandSpec(
                id = "RZ001",
                moduleAddrHex = "7A",
                category = ClipCommandCategory.EXTENDED,
                name = "Clear SID309 Fault Memory Only (CLIP RZ001)",
                description = "CLIP 11594 RZ001: sends verified ClearDiagnosticInformation.All (14FFFFFF) strictly to SID309 (7E0/7E8) after armed confirmation.",
                hexSequence = listOf("14FFFFFF"),
                riskTier = RiskTier.DTC_CLEAR,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            )
        ) + X60B_MODULES.filter { it.addressHex != "7A" }.map { mod ->
            ClipCommandSpec(
                id = "EXT_CLR_${mod.addressHex}",
                moduleAddrHex = mod.addressHex,
                category = ClipCommandCategory.EXTENDED,
                name = "Clear ${mod.code} (${mod.addressHex}) Fault Memory Only",
                description = "Sends explicit armed 14FFFFFF strictly to verified ${mod.code} CAN ${mod.txHeader}/${mod.rxFilter} (x60A/x60B addressing.xml).",
                hexSequence = listOf("14FFFFFF"),
                riskTier = RiskTier.DTC_CLEAR,
                requiresPreWriteBackup = false,
                verifiedForLive = true
            )
        }
    }
}
