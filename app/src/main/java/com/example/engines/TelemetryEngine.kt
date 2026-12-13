package com.example.engines

import com.example.transport.ElmWorker
import com.example.transport.IsoTpReassembler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class TorquePidPreset(
    val name: String,
    val shortName: String,
    val modeAndPid: String,
    val equation: String,
    val minValue: Double,
    val maxValue: Double,
    val units: String,
    val header: String
)

data class TelemetrySample(
    val timestampMs: Long = System.currentTimeMillis(),
    val sootMassG: Double = 0.0,
    val diffPressureHpa: Double = 0.0,
    val diffPressurePid: String = "222542",
    val egtPreTurboC: Double = 0.0,
    val egtPreCatC: Double = 0.0,
    val egtPreDpfC: Double = 0.0,
    val egtPostDpfC: Double = 0.0,
    val egtSetpointC: Double = 0.0,
    val combustionModeCode: Int = 1,
    val combustionModeLabel: String = "Regular",
    val postInjectionMg: Double = 0.0,
    val distanceSinceRegenKm: Int = 0,
    val oilDilutionPct: Double = 0.0,
    val coolantTempC: Double = 0.0,
    val boostMbar: Double = 0.0,
    val rpm: Int = 0,
    val speedKmh: Int = 0
) {
    /** Active DPF regeneration occurs on SID309 mode 2 (Start Regen), mode 3 (DPF Regen), or post-injection > 1.0 mg/strk. */
    val isActiveRegen: Boolean
        get() = combustionModeCode == 2 || combustionModeCode == 3 || postInjectionMg > 1.0
}

data class RegenHistorySlot(
    val slotIndex: Int, // 0 = most recent (Hist[00]), 9 = oldest (Hist[09])
    val distanceBetweenRegensKm: Int,
    val sootAtStartG: Double,
    val burntSootRatioPct: Double,
    val startReasonCode: Int,
    val startReasonLabel: String,
    val stopReasonCode: Int,
    val stopReasonLabel: String
)

data class DpfForensicsSnapshot(
    val capturedAtMs: Long = System.currentTimeMillis(),
    val odometerKm: Int = 0,
    val lastRegenStartOdoKm: Int = 0,
    val lastRegenDurationSec: Double = 0.0,
    val successTotal: Int = 0,
    val successCold: Int = 0,
    val successMedium: Int = 0,
    val successHot: Int = 0,
    val failsSinceLastSuccess: Int = 0,
    val lowBurnFails: Int = 0,
    val startsSinceOilDrain: Int = 0,
    val interruptsSinceOilDrain: Int = 0,
    val lowEffSinceOilDrain: Int = 0,
    val highEffSinceOilDrain: Int = 0,
    val sootLoadSpeedGPerKm: Double = 0.0,
    val historySlots: List<RegenHistorySlot> = emptyList()
)

data class TelemetryState(
    val isPolling: Boolean = false,
    val isRecordingCsv: Boolean = false,
    val recordedRowCount: Int = 0,
    val lastRecordedCsvPath: String? = null,
    val lastRecordedCsvContent: String = "",
    val activeDpDid: String = "222542",
    val activePresetName: String = "navara_d23_sid309_driving_v2.csv",
    val loadedPresets: List<TorquePidPreset> = emptyList(),
    val latest: TelemetrySample = TelemetrySample(),
    val chartHistory: List<TelemetrySample> = emptyList(),
    val dpfForensics: DpfForensicsSnapshot? = null,
    val isLoadingForensics: Boolean = false
)

/**
 * Phase 2 SID309 Live Telemetry, Auto-Probe Differential Pressure, Torque CSV Preset Loader,
 * Timestamped CSV Logger, and 10-Slot Multi-Frame ISO-TP DPF Forensics Engine.
 */
class TelemetryEngine(
    private val worker: ElmWorker,
    private val logsDir: File? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onSessionSaved: (suspend (Long, Long, String, Int, String, Double, Double, Boolean) -> Unit)? = null
) {
    private val _state = MutableStateFlow(TelemetryState())
    val state: StateFlow<TelemetryState> = _state.asStateFlow()

    private var pollJob: Job? = null
    private var pollTickCounter: Int = 0
    private var lastSlowSample: TelemetrySample? = null
    private val csvRows = mutableListOf<String>()
    private var recordingStartMs: Long = 0L
    private var recordingMaxSoot: Double = 0.0
    private var recordingMaxEgt: Double = 0.0
    private var recordingRegenSeen: Boolean = false

    fun loadTorquePresetsFromCsv(presetName: String, csvText: String): List<TorquePidPreset> {
        val parsed = parseTorqueCsv(csvText)
        _state.value = _state.value.copy(
            activePresetName = presetName,
            loadedPresets = parsed
        )
        return parsed
    }

    /**
     * Auto-probes live differential pressure DID in priority order: 222542 -> 222443.
     * Note: 222541 is upstream relative pressure in V5ecu.zip (not differential pressure) and is excluded.
     */
    suspend fun probeDifferentialPressureDid(): String {
        val target = ElmWorker.EcuTarget("7E0", "7E8", flowControl = true)
        val candidates = listOf("222542", "222443")
        for (cmd in candidates) {
            val did = cmd.substring(2)
            val resp = runCatching {
                worker.sendUds(cmd, target, expectedPrefix = "62$did", priority = ElmWorker.Priority.HIGH)
            }.getOrNull()
            if (resp != null && !resp.isNegativeResponse && resp.hex.startsWith("62$did") && resp.bytes.size >= 5) {
                _state.value = _state.value.copy(activeDpDid = cmd)
                return cmd
            }
        }
        return "222542"
    }

    fun startPolling(intervalMs: Long? = null) {
        if (pollJob?.isActive == true) return
        pollTickCounter = 0
        lastSlowSample = null
        _state.value = _state.value.copy(isPolling = true)
        pollJob = scope.launch {
            probeDifferentialPressureDid()
            while (isActive) {
                val includeSlow = (pollTickCounter % SLOW_TIER_INTERVAL_TICKS == 0) || lastSlowSample == null
                val sample = runCatching { pollSingleSample(includeSlowTier = includeSlow) }.getOrNull()
                if (sample != null) {
                    pollTickCounter++
                    val cur = _state.value
                    val history = (cur.chartHistory + sample).takeLast(90)
                    var rowCount = cur.recordedRowCount
                    if (cur.isRecordingCsv) {
                        appendCsvSample(sample)
                        rowCount = (csvRows.size - 1).coerceAtLeast(0)
                    }
                    _state.value = cur.copy(
                        latest = sample,
                        chartHistory = history,
                        recordedRowCount = rowCount
                    )
                }
                val cycleDelay = intervalMs
                    ?: if (worker.isLiveTransport) LIVE_POLL_DELAY_MS else REPLAY_POLL_DELAY_MS
                delay(cycleDelay)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        if (_state.value.isRecordingCsv) {
            stopCsvRecording()
        }
        _state.value = _state.value.copy(isPolling = false)
    }

    /**
     * Clears cached telemetry samples, chart history, slow-tier cache, and 10-slot DPF forensics
     * when switching transports (e.g. Replay -> Live) or disconnecting so simulated data can never
     * masquerade as live vehicle telemetry.
     */
    fun resetSessionState() {
        stopPolling()
        pollTickCounter = 0
        lastSlowSample = null
        _state.value = _state.value.copy(
            isPolling = false,
            activeDpDid = "222542",
            latest = TelemetrySample(),
            chartHistory = emptyList(),
            dpfForensics = null,
            isLoadingForensics = false
        )
    }

    fun startCsvRecording() {
        csvRows.clear()
        csvRows += CSV_HEADER
        recordingStartMs = System.currentTimeMillis()
        recordingMaxSoot = 0.0
        recordingMaxEgt = 0.0
        recordingRegenSeen = false
        _state.value = _state.value.copy(
            isRecordingCsv = true,
            recordedRowCount = 0
        )
    }

    fun stopCsvRecording(): String {
        val content = csvRows.joinToString("\n")
        val endMs = System.currentTimeMillis()
        val count = (csvRows.size - 1).coerceAtLeast(0)
        var savedPath = ""
        if (logsDir != null && count > 0) {
            logsDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(endMs))
            val outFile = File(logsDir, "navara_d23_sid309_$stamp.csv")
            outFile.writeText(content)
            savedPath = outFile.absolutePath
        }
        val presetName = _state.value.activePresetName
        _state.value = _state.value.copy(
            isRecordingCsv = false,
            lastRecordedCsvPath = savedPath.ifEmpty { null },
            lastRecordedCsvContent = content
        )
        if (count > 0 && onSessionSaved != null) {
            scope.launch {
                onSessionSaved.invoke(
                    recordingStartMs,
                    endMs,
                    presetName,
                    count,
                    savedPath,
                    recordingMaxSoot,
                    recordingMaxEgt,
                    recordingRegenSeen
                )
            }
        }
        return content
    }

    /**
     * Advances the tiered polling schedule by one tick: polls Slow Tier on tick 0, 5, 10, ...
     * and Fast Tier only on ticks 1..4, 6..9, ... (retaining last-known slow values).
     */
    suspend fun pollNextTieredSample(): TelemetrySample {
        val includeSlow = (pollTickCounter % SLOW_TIER_INTERVAL_TICKS == 0) || lastSlowSample == null
        val sample = pollSingleSample(includeSlowTier = includeSlow)
        pollTickCounter++
        return sample
    }

    /**
     * Polls one SID309 telemetry tick using two-tier scheduling:
     * - Fast Tier (every tick): soot (242C), active dP PID, pre-DPF EGT (2442), post-DPF EGT (2441),
     *   combustion mode (2056), post-injection (280D), RPM (010C), boost (2401).
     * - Slow Tier (every 5th tick or when [includeSlowTier] is true): pre-turbo EGT (2439),
     *   pre-cat EGT (24F3), setpoint (2432), coolant (2001), oil dilution (211B),
     *   distance since regen (2558), speed (010D). Retains last-known slow values between ticks.
     */
    suspend fun pollSingleSample(includeSlowTier: Boolean = true): TelemetrySample {
        val target = ElmWorker.EcuTarget("7E0", "7E8", flowControl = true)
        val dpCmd = _state.value.activeDpDid
        val dpDid = dpCmd.substring(2)

        suspend fun readDidBytes(did: String): ByteArray? {
            val frame = worker.sendUds(
                command = "22$did",
                target = target,
                expectedPrefix = "62$did",
                priority = ElmWorker.Priority.LOW
            )
            if (frame.isNegativeResponse || !frame.hex.startsWith("62$did") || frame.bytes.size <= 3) return null
            return frame.bytes.copyOfRange(3, frame.bytes.size)
        }

        // ---- FAST TIER (every tick) ----
        val soot = readDidBytes("242C")?.let { evaluateEquation("(A*256+B)/100", it) } ?: 0.0
        val dp = readDidBytes(dpDid)?.let { evaluateEquation("(A*256+B)-32768", it) } ?: 0.0
        val egtPreDpf = readDidBytes("2442")?.let { evaluateEquation("(A*256+B-2730)/10", it) } ?: 0.0
        val egtPostDpf = readDidBytes("2441")?.let { evaluateEquation("(A*256+B-2730)/10", it) } ?: 0.0
        val combModeCode = readDidBytes("2056")?.let { evaluateEquation("A&15", it).toInt() } ?: 1
        val postInj = readDidBytes("280D")?.let { evaluateEquation("(A*256+B)/100", it) } ?: 0.0
        val boost = readDidBytes("2401")?.let { evaluateEquation("A*256+B", it) } ?: 0.0

        val rpmFrame = runCatching {
            worker.sendUds("010C", target, expectedPrefix = "410C", priority = ElmWorker.Priority.LOW)
        }.getOrNull()
        val rpm = if (rpmFrame != null && rpmFrame.bytes.size >= 4) {
            (((rpmFrame.bytes[2].toInt() and 0xFF) * 256) + (rpmFrame.bytes[3].toInt() and 0xFF)) / 4
        } else 0

        // ---- SLOW TIER (every 5th tick; retain last-known values between ticks) ----
        val prevSlow = lastSlowSample
        val pollSlowNow = includeSlowTier || prevSlow == null
        val egtTurbo: Double
        val egtPreCat: Double
        val egtTarget: Double
        val coolant: Double
        val oilDilut: Double
        val distRegen: Int
        val speed: Int

        if (pollSlowNow) {
            egtTurbo = readDidBytes("2439")?.let { evaluateEquation("(A*256+B-2730)/10", it) } ?: (prevSlow?.egtPreTurboC ?: 0.0)
            egtPreCat = readDidBytes("24F3")?.let { evaluateEquation("(A*256+B-2730)/10", it) } ?: (prevSlow?.egtPreCatC ?: 0.0)
            egtTarget = readDidBytes("2432")?.let { evaluateEquation("(A*256+B-2730)/10", it) } ?: (prevSlow?.egtSetpointC ?: 0.0)
            coolant = readDidBytes("2001")?.let { evaluateEquation("(A*256+B)*0.1-273", it) } ?: (prevSlow?.coolantTempC ?: 0.0)
            oilDilut = readDidBytes("211B")?.let { evaluateEquation("(A*256+B)/655.35", it) } ?: (prevSlow?.oilDilutionPct ?: 0.0)
            distRegen = readDidBytes("2558")?.let { evaluateEquation("A*256+B", it).toInt() } ?: (prevSlow?.distanceSinceRegenKm ?: 0)

            val spdFrame = runCatching {
                worker.sendUds("010D", target, expectedPrefix = "410D", priority = ElmWorker.Priority.LOW)
            }.getOrNull()
            speed = if (spdFrame != null && spdFrame.bytes.size >= 3) {
                spdFrame.bytes[2].toInt() and 0xFF
            } else (prevSlow?.speedKmh ?: 0)

            // Refresh live ELM327 battery voltage (ATRV) on Slow Tier so header reflects alternator voltage
            runCatching { worker.refreshBatteryVoltage() }
        } else {
            egtTurbo = prevSlow!!.egtPreTurboC
            egtPreCat = prevSlow.egtPreCatC
            egtTarget = prevSlow.egtSetpointC
            coolant = prevSlow.coolantTempC
            oilDilut = prevSlow.oilDilutionPct
            distRegen = prevSlow.distanceSinceRegenKm
            speed = prevSlow.speedKmh
        }

        val sample = TelemetrySample(
            timestampMs = System.currentTimeMillis(),
            sootMassG = soot,
            diffPressureHpa = dp,
            diffPressurePid = dpCmd,
            egtPreTurboC = egtTurbo,
            egtPreCatC = egtPreCat,
            egtPreDpfC = egtPreDpf,
            egtPostDpfC = egtPostDpf,
            egtSetpointC = egtTarget,
            combustionModeCode = combModeCode,
            combustionModeLabel = DdtEngine.COMBUSTION_MODE_ENUM[combModeCode] ?: "mode $combModeCode",
            postInjectionMg = postInj,
            distanceSinceRegenKm = distRegen,
            oilDilutionPct = oilDilut,
            coolantTempC = coolant,
            boostMbar = boost,
            rpm = rpm,
            speedKmh = speed
        )
        if (pollSlowNow) {
            lastSlowSample = sample
        }
        return sample
    }

    /**
     * One-shot DPF Forensics snapshot reading SID309 scalar counters and multi-frame
     * 10-slot rolling EEPROM arrays (22255A, 22255B, 22255D, 2225A2, 22255C).
     */
    suspend fun readDpfForensicsSnapshot(): DpfForensicsSnapshot {
        _state.value = _state.value.copy(isLoadingForensics = true)
        val target = ElmWorker.EcuTarget("7E0", "7E8", flowControl = true)

        suspend fun readDid(did: String): ByteArray {
            val frame = worker.sendUds(
                command = "22$did",
                target = target,
                expectedPrefix = "62$did",
                priority = ElmWorker.Priority.HIGH
            )
            return if (!frame.isNegativeResponse && frame.hex.startsWith("62$did") && frame.bytes.size > 3) {
                frame.bytes.copyOfRange(3, frame.bytes.size)
            } else ByteArray(0)
        }

        val odo = readDid("2006").let { if (it.size >= 3) evaluateEquation("A*65536+B*256+C", it).toInt() else 0 }
        val lastRegOdo = readDid("25AD").let { if (it.size >= 3) evaluateEquation("A*65536+B*256+C", it).toInt() else 0 }
        val lastRegDur = readDid("2487").let { if (it.size >= 2) evaluateEquation("(A*256+B)/10", it) else 0.0 }
        val regOkTot = readDid("2481").let { if (it.isNotEmpty()) it[0].toInt() and 0xFF else 0 }
        val regOkCold = readDid("2482").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val regOkMed = readDid("2483").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val regOkHot = readDid("2484").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val regFails = readDid("2485").let { if (it.isNotEmpty()) it[0].toInt() and 0xFF else 0 }
        val lowBurn = readDid("255E").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val startsOil = readDid("25A3").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val intrOil = readDid("25A4").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val lowEffOil = readDid("25A5").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val hiEffOil = readDid("25A7").let { if (it.size >= 2) evaluateEquation("A*256+B", it).toInt() else 0 }
        val sootRate = readDid("24B2").let { if (it.isNotEmpty()) evaluateEquation("A*0.002-0.15", it) else 0.0 }

        // Multi-frame 23-byte arrays: 20 data bytes after 62<DID>
        // Per presets/navara_d23_sid309_history_v2.csv:
        // Hist[00] uses bytes S,T (indices 18,19) and J (index 9) ... Hist[09] uses bytes A,B (0,1) and A (0).
        val distBytes = readDid("255A")
        val sootBytes = readDid("255B")
        val burnBytes = readDid("255D")
        val startBytes = readDid("25A2")
        val stopBytes = readDid("255C")

        val profileTelemetry = VehicleProfileLoader.current()?.sid309Telemetry
        val slots = (0..9).map { slot ->
            val wordByteIdx = (9 - slot) * 2
            val singleByteIdx = 9 - slot

            val distKm = readU16(distBytes, wordByteIdx)
            val startSootG = readU16(sootBytes, wordByteIdx) * 0.1
            val burntRatio = readU16(burnBytes, wordByteIdx) * 0.1
            val startCode = if (singleByteIdx in startBytes.indices) (startBytes[singleByteIdx].toInt() and 0x07) else 0
            val stopCode = if (singleByteIdx in stopBytes.indices) (stopBytes[singleByteIdx].toInt() and 0x07) else 0

            val startLabel = profileTelemetry?.regenStartReasons?.get(startCode.toString())
                ?: START_REASONS[startCode]
                ?: "Code $startCode"
            val stopLabel = profileTelemetry?.regenStopReasons?.get(stopCode.toString())
                ?: STOP_REASONS[stopCode]
                ?: "Code $stopCode"

            RegenHistorySlot(
                slotIndex = slot,
                distanceBetweenRegensKm = distKm,
                sootAtStartG = startSootG,
                burntSootRatioPct = burntRatio,
                startReasonCode = startCode,
                startReasonLabel = startLabel,
                stopReasonCode = stopCode,
                stopReasonLabel = stopLabel
            )
        }

        val snapshot = DpfForensicsSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            odometerKm = odo,
            lastRegenStartOdoKm = lastRegOdo,
            lastRegenDurationSec = lastRegDur,
            successTotal = regOkTot,
            successCold = regOkCold,
            successMedium = regOkMed,
            successHot = regOkHot,
            failsSinceLastSuccess = regFails,
            lowBurnFails = lowBurn,
            startsSinceOilDrain = startsOil,
            interruptsSinceOilDrain = intrOil,
            lowEffSinceOilDrain = lowEffOil,
            highEffSinceOilDrain = hiEffOil,
            sootLoadSpeedGPerKm = sootRate,
            historySlots = slots
        )
        _state.value = _state.value.copy(
            dpfForensics = snapshot,
            isLoadingForensics = false
        )
        return snapshot
    }

    private fun readU16(bytes: ByteArray, idx: Int): Int {
        if (idx + 1 >= bytes.size || idx < 0) return 0
        return ((bytes[idx].toInt() and 0xFF) shl 8) or (bytes[idx + 1].toInt() and 0xFF)
    }

    private fun appendCsvSample(s: TelemetrySample) {
        if (s.sootMassG > recordingMaxSoot) recordingMaxSoot = s.sootMassG
        if (s.egtPreDpfC > recordingMaxEgt) recordingMaxEgt = s.egtPreDpfC
        if (s.isActiveRegen) recordingRegenSeen = true
        val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(Date(s.timestampMs))
        csvRows += listOf(
            ts,
            "%.2f".format(Locale.US, s.sootMassG),
            "%.1f".format(Locale.US, s.diffPressureHpa),
            "%.1f".format(Locale.US, s.egtPreTurboC),
            "%.1f".format(Locale.US, s.egtPreCatC),
            "%.1f".format(Locale.US, s.egtPreDpfC),
            "%.1f".format(Locale.US, s.egtPostDpfC),
            s.combustionModeCode.toString(),
            "%.2f".format(Locale.US, s.postInjectionMg),
            s.distanceSinceRegenKm.toString(),
            "%.2f".format(Locale.US, s.oilDilutionPct),
            "%.1f".format(Locale.US, s.coolantTempC),
            "%.0f".format(Locale.US, s.boostMbar),
            s.rpm.toString(),
            s.speedKmh.toString()
        ).joinToString(",")
    }

    companion object {
        const val SLOW_TIER_INTERVAL_TICKS = 5
        const val LIVE_POLL_DELAY_MS = 150L
        const val REPLAY_POLL_DELAY_MS = 900L

        const val CSV_HEADER =
            "timestamp,soot_g,dp_hpa,egt_turbo_c,egt_precat_c,egt_predpf_c,egt_postdpf_c,comb_mode,post_inj_mg,dist_regen_km,oil_dilut_pct,ect_c,boost_mbar,rpm,speed_kmh"

        /** Verified SID309 2225A2 Regen Start Reason (byte & 7, sid309_full_spec.txt). */
        val START_REASONS = mapOf(
            0 to "None",
            1 to "High Soot",
            2 to "Regen Restart",
            3 to "Speed Req",
            4 to "DeSOx Need"
        )

        /**
         * Empirical 2017 Navara D23 SID309 complete-burn threshold (normal Code 2 completions
         * burn 76.1%–80.1% of the 15.0 g trigger load).
         */
        const val REGEN_COMPLETE_BURN_THRESHOLD_PCT = 75.0

        /**
         * SID309 22255C Regen Stop Reason (byte & 7, 3-bit raw code).
         * Empirically verified from live 2017 Navara D23 10-slot EEPROM history (2026-12-11):
         * - Code 2: Normal complete burn (76.1% - 80.1% burnt across H00/H04/H07/H08)
         * - Code 5: Interrupted / aborted burn (0.1% - 60.7% burnt across H01/H02/H03/H05/H06/H09)
         */
        val STOP_REASONS = mapOf(
            0 to "None",
            2 to "Complete (Normal)",
            5 to "Interrupted (Aborted)"
        )

        fun parseTorqueCsv(csvText: String): List<TorquePidPreset> {
            val lines = csvText.lines().filter { it.isNotBlank() }
            if (lines.size <= 1) return emptyList()
            return lines.drop(1).mapNotNull { line ->
                val cols = line.split(",")
                if (cols.size < 8) return@mapNotNull null
                TorquePidPreset(
                    name = cols[0].trim(),
                    shortName = cols[1].trim(),
                    modeAndPid = cols[2].trim().uppercase(),
                    equation = cols[3].trim(),
                    minValue = cols[4].trim().toDoubleOrNull() ?: 0.0,
                    maxValue = cols[5].trim().toDoubleOrNull() ?: 100.0,
                    units = cols[6].trim(),
                    header = cols[7].trim().uppercase()
                )
            }
        }

        /**
         * Safe recursive-descent evaluator for Torque/Car Scanner PID formulas:
         * supports A..T byte variables, SIGNED(X), +, -, *, /, &, unary -, and parentheses.
         */
        fun evaluateEquation(equation: String, dataBytes: ByteArray): Double =
            EquationParser(equation.replace(" ", "").uppercase(), dataBytes).parseBitAnd()

        private class EquationParser(
            private val expr: String,
            private val dataBytes: ByteArray
        ) {
            private var pos = 0

            private fun peek(): Char? = if (pos < expr.length) expr[pos] else null

            fun parseBitAnd(): Double {
                var left = parseAddSub()
                while (peek() == '&') {
                    pos++
                    val right = parseAddSub()
                    left = (left.toLong() and right.toLong()).toDouble()
                }
                return left
            }

            private fun parseAddSub(): Double {
                var left = parseMulDiv()
                while (true) {
                    when (peek()) {
                        '+' -> { pos++; left += parseMulDiv() }
                        '-' -> { pos++; left -= parseMulDiv() }
                        else -> return left
                    }
                }
            }

            private fun parseMulDiv(): Double {
                var left = parseUnary()
                while (true) {
                    when (peek()) {
                        '*' -> { pos++; left *= parseUnary() }
                        '/' -> {
                            pos++
                            val r = parseUnary()
                            left = if (abs(r) < 1e-12) 0.0 else left / r
                        }
                        else -> return left
                    }
                }
            }

            private fun parseUnary(): Double = when (peek()) {
                '+' -> { pos++; parseUnary() }
                '-' -> { pos++; -parseUnary() }
                else -> parsePrimary()
            }

            private fun parsePrimary(): Double {
                if (peek() == '(') {
                    pos++
                    val v = parseBitAnd()
                    if (peek() == ')') pos++
                    return v
                }
                if (expr.startsWith("SIGNED(", pos)) {
                    pos += 7
                    val ch = peek()
                    if (ch != null && ch in 'A'..'T') {
                        pos++
                        if (peek() == ')') pos++
                        val idx = ch - 'A'
                        return if (idx in dataBytes.indices) dataBytes[idx].toDouble() else 0.0
                    }
                    val v = parseBitAnd()
                    if (peek() == ')') pos++
                    val b = v.toInt() and 0xFF
                    return if (b >= 128) (b - 256).toDouble() else b.toDouble()
                }
                val ch = peek()
                if (ch != null && ch in 'A'..'T') {
                    pos++
                    val idx = ch - 'A'
                    return if (idx in dataBytes.indices) (dataBytes[idx].toInt() and 0xFF).toDouble() else 0.0
                }
                val start = pos
                while (peek() != null && (peek()!!.isDigit() || peek() == '.')) {
                    pos++
                }
                return expr.substring(start, pos).toDoubleOrNull() ?: 0.0
            }
        }
    }
}
