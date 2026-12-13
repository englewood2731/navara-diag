package com.example

import com.example.data.InMemoryBackupSnapshotStore
import com.example.engines.BackupEngine
import com.example.engines.BackupPayload
import com.example.engines.BackupRequiredException
import com.example.engines.ClipEngine
import com.example.engines.DdtEngine
import com.example.engines.DdtFieldSpec
import com.example.engines.ScenarioEngine
import com.example.engines.TelemetryEngine
import com.example.engines.TelemetrySample
import com.example.engines.VehicleProfileLoader
import com.example.transport.BleTransport
import com.example.transport.BluetoothClassicTransport
import com.example.transport.ElmCommandTimeoutException
import com.example.transport.ElmTransport
import com.example.transport.ElmTransportException
import com.example.transport.ElmWorker
import com.example.transport.IsoTpReassembler
import com.example.transport.ReadOnlyViolationException
import com.example.transport.ReplayOnlyCommandException
import com.example.transport.ReplayTransport
import com.example.transport.SafetyGate
import com.example.transport.SafetyMode
import com.example.transport.WireDirection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NavaraDiagnosticSuiteTest {

    // ---- Phase 1: SafetyGate Allowlist / Block Matrix + TTL + Disconnect Relock ----

    @Test
    fun safetyGate_bootsReadOnly_andEnforcesAllowBlockMatrix() {
        var nowMs = 1_000_000L
        val gate = SafetyGate(clockMs = { nowMs }, defaultTtlSec = 120, maxTtlSec = 300)

        assertEquals(SafetyMode.READ_ONLY, gate.state.value.mode)

        // All allowed commands in READ_ONLY (including verified SID309 default session 1081)
        val allowed = listOf(
            "ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATH1", "ATRV",
            "ATSP6", "ATCAF1", "ATSH7E0", "ATCRA7E8", "ATFCSH7E0", "ATFCSD300000", "ATFCSM1",
            "010C", "0200", "03", "07", "0902", "0A",
            "1902FF", "2180", "22242C", "22FD0D", "3E00", "3E01", "1001", "1081"
        )
        allowed.forEach { cmd ->
            gate.validate(cmd)
        }

        // All explicitly blocked services in READ_ONLY
        val blocked = listOf(
            "10C0", "1085", "1003", "1101", "14FFFFFF", "2701",
            "2E24C27FFF", "2F0410", "305100", "310D00", "320D00", "3BAD01", "3D0010"
        )
        blocked.forEach { cmd ->
            try {
                gate.validate(cmd)
                fail("Expected ReadOnlyViolationException for $cmd")
            } catch (_: ReadOnlyViolationException) {
                // expected
            }
        }

        // Arming unlocks with exact token, rejects wrong token, and auto-relocks on TTL expiry
        val armed = gate.arm(60)
        assertTrue(armed.isArmed)
        gate.validate("310D00", armed.armToken)

        try {
            gate.validate("310D00", "wrong_token")
            fail("Wrong arm_token must be rejected")
        } catch (_: ReadOnlyViolationException) {
            // expected
        }

        // Advance clock past 60s TTL -> auto-relocks
        nowMs += 61_000L
        try {
            gate.validate("310D00", armed.armToken)
            fail("Expired arm_token must auto-relock and reject")
        } catch (_: ReadOnlyViolationException) {
            assertEquals(SafetyMode.READ_ONLY, gate.state.value.mode)
        }
    }

    // ---- Phase 1: Verified Real-Vehicle SID309 Hex Captures ----

    @Test
    fun ddtDecoder_matchesAllVerifiedNavaraD23Captures() {
        val csfSetpoint = DdtEngine.decodeField(
            "62243223AA",
            DdtFieldSpec("CSF upstream temperature setpoint", "2432", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C")
        )
        assertEquals(640.0, csfSetpoint.numericValue, 0.01)
        assertEquals("640.0 °C", csfSetpoint.formattedValue)

        val preTurbo = DdtEngine.decodeField(
            "6224390FA2",
            DdtFieldSpec("Temperature before turbine", "2439", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C")
        )
        assertEquals(127.2, preTurbo.numericValue, 0.01)
        assertEquals("127.2 °C", preTurbo.formattedValue)

        val sootMass = DdtEngine.decodeField(
            "62242C0220",
            DdtFieldSpec("Soot mass in CSF", "242C", firstByte = 4, bitsCount = 16, divideBy = 100.0, unit = "g")
        )
        assertEquals(5.44, sootMass.numericValue, 0.001)
        assertEquals("5.44 g", sootMass.formattedValue)

        val oilDilution = DdtEngine.decodeField(
            "62211B0704",
            DdtFieldSpec("Current oil dilution rate", "211B", firstByte = 4, bitsCount = 16, divideBy = 655.35, unit = "%")
        )
        assertEquals(2.74, oilDilution.numericValue, 0.01)
        assertEquals("2.74 %", oilDilution.formattedValue)

        val combustionMode = DdtEngine.decodeField(
            "62205601",
            DdtFieldSpec("Combustion mode", "2056", firstByte = 4, bitOffset = 4, bitsCount = 4, enumValues = DdtEngine.COMBUSTION_MODE_ENUM)
        )
        assertEquals(1L, combustionMode.rawInt)
        assertEquals("1 (Regular)", combustionMode.formattedValue)
    }

    // ---- Phase 1 & 2: Multi-Frame 23-Byte ISO-TP Reassembly & 10-Regen History ----

    @Test
    fun isoTpReassembler_andTelemetryEngine_decode10RegenHistory() = runBlocking {
        val rawMultiFrame = "017\r0:62255A019A01\r1:8101BA01680200\r2:018E01A9017801\r3:D4015600000000\r\r>"
        val frame = IsoTpReassembler.reassemble(rawMultiFrame, expectedPrefix = "62255A")
        assertEquals(23, frame.bytes.size)
        assertTrue(frame.hex.startsWith("62255A"))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)

            val telemetry = TelemetryEngine(worker = worker, scope = scope)
            val probedDp = telemetry.probeDifferentialPressureDid()
            assertEquals("222542", probedDp)

            val sample = telemetry.pollSingleSample()
            assertEquals(5.44, sample.sootMassG, 0.01)
            assertEquals(127.2, sample.egtPreTurboC, 0.05)
            assertEquals(2.74, sample.oilDilutionPct, 0.02)
            assertEquals(1, sample.combustionModeCode)

            val forensics = telemetry.readDpfForensicsSnapshot()
            assertEquals(10, forensics.historySlots.size)
            assertEquals(342, forensics.historySlots[0].distanceBetweenRegensKm) // Hist[00] (S*256+T)
            assertEquals(410, forensics.historySlots[9].distanceBetweenRegensKm) // Hist[09] (A*256+B)
        } finally {
            scope.cancel()
        }
    }

    // ---- Phase 3: Verified 17-Module x60A/x60B CAN Headers, P181B, & Confirmed SID309 Injector Backup ----

    @Test
    fun clipEngine_usesVerified17ModuleHeaders_decodesP181B_andCapturesConfirmedInjectorBackup() = runBlocking {
        // Direct unit verification of exact N_H60A_4WD capture: 590209181B0009
        val decoded = ClipEngine.decodeUdsDtcResponse("590209181B0009", "1E")
        assertEquals(1, decoded.size)
        val dtc = decoded.first()
        assertEquals("P181B", dtc.code)
        assertTrue(dtc.description.contains("INCOMP SELF SHUT"))
        assertTrue(dtc.testFailed)
        assertTrue(dtc.confirmedDtc)
        assertFalse(dtc.warningIndicatorRequested)

        // Verify exact x60A/x60B addressing.xml 11-bit CAN TX/RX headers
        val expectedHeaders = mapOf(
            "7A" to ("7E0" to "7E8"),
            "01" to ("740" to "760"),
            "1E" to ("748" to "768"), // Fixed from old guessed 746/766
            "1B" to ("7A4" to "7AC"), // Fixed from old guessed 75B/77B
            "26" to ("745" to "765"),
            "27" to ("74D" to "76D"),
            "29" to ("744" to "764"),
            "2C" to ("752" to "772"),
            "51" to ("743" to "763"),
            "6E" to ("7E1" to "7E9"),
            "0E" to ("74E" to "76E"),
            "08" to ("758" to "778"),
            "2B" to ("723" to "735"),
            "58" to ("747" to "767"),
            "61" to ("7B7" to "7BA"),
            "77" to ("7CA" to "7DA"),
            "D3" to ("7E6" to "7EE")
        )
        assertEquals(17, ClipEngine.X60B_MODULES.size)
        expectedHeaders.forEach { (addr, pair) ->
            val mod = ClipEngine.X60B_MODULES.first { it.addressHex == addr }
            assertEquals("TX header mismatch for $addr", pair.first, mod.txHeader)
            assertEquals("RX filter mismatch for $addr", pair.second, mod.rxFilter)
            assertTrue("Verified module $addr must have verifiedForLive=true", mod.verifiedForLive)
        }

        // Strict audit: zero purged guessed hex anywhere in CLIP catalog or BackupEngine
        val purgedHex = setOf("31010402", "31010205", "31010301", "31010310", "2F041003FF", "31010101", "222701", "2701", "2702", "2703", "2704")
        ClipEngine.COMMAND_CATALOG.forEach { cmd ->
            cmd.hexSequence.forEach { frame ->
                assertFalse("Purged guessed frame $frame found in ${cmd.id}", frame in purgedHex)
            }
        }
        BackupEngine.SID309_CRITICAL_DIDS.forEach { did ->
            assertFalse("Purged guessed backup DID $did found", did in purgedHex)
        }
        assertTrue(BackupEngine.INJECTOR_DIDS_VERIFIED_FOR_LIVE)
        assertEquals(listOf("FD0D", "FD0E", "FD0F", "FD10"), BackupEngine.INJECTOR_I2C_DATA_DIDS)
        assertEquals(listOf("FD1D", "FD3C", "FD3D", "FD3E"), BackupEngine.INJECTOR_I2C_CKS_DIDS)
        assertEquals(listOf("FE61", "FE62", "FE63", "FE64"), BackupEngine.INJECTOR_ICVA_ASCII_DIDS)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)

            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val clipEngine = ClipEngine(worker, backupEngine)

            // Full X60A/X60B multi-module scan finds all 17 verified modules and P181B on 4WD (1E @ 748/768)
            val scan = clipEngine.scanAllModules()
            assertEquals(17, scan.size)
            val mod4wd = scan.first { it.spec.addressHex == "1E" }
            assertEquals("748", mod4wd.spec.txHeader)
            assertEquals("768", mod4wd.spec.rxFilter)
            assertEquals("P181B", mod4wd.dtcs.first().code)

            val sidModule = clipEngine.getModule("7A")!!
            val rz073 = clipEngine.getCommandsForModule("7A").first { it.id == "RZ073" }
            assertEquals(
                listOf("10C0", "2E24FB7FFF", "2E24970000", "2E24FD80000000", "2E24C27FFF", "1081"),
                rz073.hexSequence
            )

            // Un-armed RZ073 MUST fail with ReadOnlyViolationException and log BLOCKED on wire audit
            try {
                clipEngine.executeCommand(sidModule, rz073, armToken = null)
                fail("Un-armed RZ073 must be blocked")
            } catch (_: ReadOnlyViolationException) {
                assertTrue(worker.wireLog.value.any { it.direction == WireDirection.BLOCKED })
            }

            // Armed RZ073 in Replay mode captures all 12 injector DIDs (I2C + CKS + ICVA) + 2180/F187/F190
            val armed = gate.arm(120)
            val exec = clipEngine.executeCommand(sidModule, rz073, armed.armToken)
            assertTrue(exec.success)
            assertNotNull(exec.backupSnapshot)
            val backupPayload = backupEngine.parsePayload(exec.backupSnapshot!!)
            assertEquals(12, backupPayload.injectorCodesAscii.size)
            assertTrue("I2C_CYL_1 (FD0D)" in backupPayload.injectorCodesAscii)
            assertTrue("I2C_CKS_1 (FD1D)" in backupPayload.injectorCodesAscii)
            assertTrue("I2C_CKS_4 (FD3E)" in backupPayload.injectorCodesAscii)
            assertTrue("ICVA_CYL_1 (FE61)" in backupPayload.injectorCodesAscii)
            assertTrue("2180" in backupPayload.didValues)
            assertTrue("F187" in backupPayload.didValues)
            assertTrue("F190" in backupPayload.didValues)
            assertEquals("0000", replay.readRawDidHex("2497"))
            assertEquals("80000000", replay.readRawDidHex("24FD"))
            assertEquals("7FFF", replay.readRawDidHex("24C2"))
            assertEquals("8000", replay.readRawDidHex("24FB"))

            // Disconnect auto-relocks SafetyGate
            worker.disconnect("test")
            assertEquals(SafetyMode.READ_ONLY, gate.state.value.mode)
        } finally {
            scope.cancel()
        }
    }

    // ---- Phase 4: DDT Write + Diff + Rollback & Interactive Scenario Engine ----

    @Test
    fun phase4_ddtWriteRollback_andScenarioSafetyGate() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)

            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val ddtEngine = DdtEngine(worker, backupEngine)
            val scenarioEngine = ScenarioEngine(worker, backupEngine)

            // Verify read-only DIDs (F187, 242C, 2432) are NEVER marked writable on built-in ECUs
            val allBuiltInFields = ddtEngine.listEcus().flatMap { it.screens }.flatMap { it.fields }
            listOf("F187", "242C", "2432").forEach { roDid ->
                val matches = allBuiltInFields.filter { it.did == roDid }
                assertTrue("Expected $roDid to exist in built-in DDT screens", matches.isNotEmpty())
                assertTrue("DID $roDid must strictly be read-only (writable=false)", matches.none { it.writable })
            }

            // N_H60A_4WD now has verified 748/768 headers (verifiedForLive=true) with read-only screens
            val ecu4wd = ddtEngine.listEcus("4WD").first()
            assertEquals("748", ecu4wd.txHeader)
            assertEquals("768", ecu4wd.rxFilter)
            assertTrue(ecu4wd.verifiedForLive)
            assertTrue(ecu4wd.screens.all { it.readOnly })

            // Verify automatic RO vs WRITE-ENABLED screen tagging on SID309
            val sidEcu = ddtEngine.listEcus("SID309").first()
            assertTrue(sidEcu.verifiedForLive)
            val fapRo = sidEcu.screens.first { it.name == "[FAP] Fap state" }
            val dpReinit = sidEcu.screens.first { it.name == "[Reinit] CSF differential pressure sensor" }
            assertTrue(fapRo.readOnly)
            assertFalse(dpReinit.readOnly)

            // Read screen, build dry-run write on verified writable DID 2497 (1.20 g -> 0.50 g), execute armed, verify diff, then rollback
            val fields = ddtEngine.readScreen(sidEcu, dpReinit)
            val sootMass2497 = fields.first { it.spec.did == "2497" }
            assertEquals(1.20, sootMass2497.numericValue, 0.01)

            val dryRun = ddtEngine.buildWriteDryRun(sidEcu, dpReinit, sootMass2497, 0.50)
            assertEquals("2E24970032", dryRun.writeCommandHex) // 0.50 * 100 = 50 = 0x0032

            val armed = gate.arm(120)
            val writeRes = ddtEngine.executeArmedWrite(sidEcu, dpReinit, dryRun, armed.armToken)
            assertEquals("0032", replay.readRawDidHex("2497"))
            assertEquals(1, writeRes.diffEntries.size)

            // Rollback restores original 1.20 g (0078)
            val rolledBack = ddtEngine.rollbackSnapshot(writeRes.snapshot, armed.armToken)
            assertTrue(rolledBack.isNotEmpty())
            assertEquals("0078", replay.readRawDidHex("2497"))

            // ScenarioEngine blocks when disarmed and completes when armed (sending verified SID309 DP reset writes)
            gate.disarm()
            scenarioEngine.startScenario("sc_dp_adapt")
            assertTrue(scenarioEngine.state.value.awaitingChoice.isNotEmpty())
            scenarioEngine.submitChoice("EXECUTE", armToken = null)
            assertTrue(scenarioEngine.state.value.lines.any { it.text.contains("SAFETYGATE BLOCKED") })

            val rearmed = gate.arm(120)
            scenarioEngine.submitChoice("EXECUTE", armToken = rearmed.armToken)
            assertTrue(scenarioEngine.state.value.completed)
            assertEquals("0000", replay.readRawDidHex("2497"))
            assertEquals("7FFF", replay.readRawDidHex("24C2"))
            assertEquals("8000", replay.readRawDidHex("24FB"))
        } finally {
            scope.cancel()
        }
    }

    // ---- Verification Pass: SID309 Enums (222056, 2225A2, 222434) & Raw 22255C Stop Reason ----

    @Test
    fun verifiedSid309Enums_combustionMode_activeRegen_andRegenStartReason() = runBlocking {
        val expectedModes = mapOf(
            0 to "Reserved",
            1 to "Regular",
            2 to "Start Regen",
            3 to "DPF Regen",
            4 to "DPF Protect",
            5 to "NOx Purge",
            6 to "SOx Purge",
            7 to "Starting",
            8 to "Cat Diag"
        )
        assertEquals(expectedModes, DdtEngine.COMBUSTION_MODE_ENUM)

        val fieldSpec = DdtFieldSpec(
            name = "Combustion mode",
            did = "2056",
            firstByte = 4,
            bitOffset = 4,
            bitsCount = 4,
            enumValues = DdtEngine.COMBUSTION_MODE_ENUM
        )
        expectedModes.forEach { (code, label) ->
            val decoded = DdtEngine.decodeField("622056%02X".format(code), fieldSpec)
            assertEquals(code.toLong(), decoded.rawInt)
            assertEquals("$code ($label)", decoded.formattedValue)
        }

        // Verified 222434 After-Sales Regen State (from sid309_full_spec.txt)
        val expectedAfterSales = mapOf(
            0 to "Wait",
            1 to "Heating",
            2 to "Regeneration",
            3 to "Cooling",
            4 to "Success",
            5 to "Failure"
        )
        assertEquals(expectedAfterSales, DdtEngine.AFTER_SALES_REGEN_STATE_ENUM)

        // Active regen triggers strictly on mode 2, mode 3, or postInjectionMg > 1.0
        assertFalse(TelemetrySample(combustionModeCode = 0, postInjectionMg = 0.0).isActiveRegen)
        assertFalse(TelemetrySample(combustionModeCode = 1, postInjectionMg = 0.0).isActiveRegen)
        assertTrue(TelemetrySample(combustionModeCode = 2, postInjectionMg = 0.0).isActiveRegen)
        assertTrue(TelemetrySample(combustionModeCode = 3, postInjectionMg = 0.0).isActiveRegen)
        assertFalse(TelemetrySample(combustionModeCode = 4, postInjectionMg = 0.0).isActiveRegen)
        assertFalse(TelemetrySample(combustionModeCode = 5, postInjectionMg = 0.0).isActiveRegen)
        assertFalse(TelemetrySample(combustionModeCode = 6, postInjectionMg = 0.0).isActiveRegen)
        assertFalse(TelemetrySample(combustionModeCode = 7, postInjectionMg = 0.0).isActiveRegen)
        assertFalse(TelemetrySample(combustionModeCode = 8, postInjectionMg = 0.0).isActiveRegen)
        assertTrue(TelemetrySample(combustionModeCode = 1, postInjectionMg = 1.5).isActiveRegen)

        // Verified 2225A2 Regen Start Reason (byte & 7)
        val expectedReasons = mapOf(
            0 to "None",
            1 to "High Soot",
            2 to "Regen Restart",
            3 to "Speed Req",
            4 to "DeSOx Need"
        )
        assertEquals(expectedReasons, TelemetryEngine.START_REASONS)
        assertEquals(
            mapOf(0 to "None", 2 to "Complete (Normal)", 5 to "Interrupted (Aborted)"),
            TelemetryEngine.STOP_REASONS
        )
        assertEquals(75.0, TelemetryEngine.REGEN_COMPLETE_BURN_THRESHOLD_PCT, 0.001)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)
            val telemetry = TelemetryEngine(worker = worker, scope = scope)

            worker.setSimulateActiveRegen(true)
            val regenSample = telemetry.pollSingleSample()
            assertEquals(3, regenSample.combustionModeCode)
            assertEquals("DPF Regen", regenSample.combustionModeLabel)
            assertTrue(regenSample.isActiveRegen)

            val forensics = telemetry.readDpfForensicsSnapshot()
            assertEquals("High Soot", forensics.historySlots[0].startReasonLabel)
            assertTrue(forensics.historySlots.any { it.startReasonLabel == "Regen Restart" })
            assertTrue(forensics.historySlots.any { it.startReasonLabel == "Speed Req" })
            assertTrue(forensics.historySlots.any { it.startReasonLabel == "DeSOx Need" })
            assertEquals("Complete (Normal)", forensics.historySlots[0].stopReasonLabel)
            assertEquals("Interrupted (Aborted)", forensics.historySlots[1].stopReasonLabel)
        } finally {
            scope.cancel()
        }
    }

    // ---- Verification Pass: Live READ_ONLY SID309 Injector Backup, Verified 17-Module Clears, & REPLAY_ONLY Guard ----

    @Test
    fun liveTransport_allowsReadOnlyInjectorBackupAndVerifiedClears_whileBlockingDestructiveWrites() = runBlocking {
        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
        val transmittedFrames = mutableListOf<String>()

        val fakeLiveTransport = object : ElmTransport {
            override val uri: String = "tcp://192.168.50.10:35000"
            override val label: String = "TCP 192.168.50.10:35000"
            override val isConnected: Boolean get() = backingReplay.isConnected
            override suspend fun connect() = backingReplay.connect()
            override suspend fun disconnect() = backingReplay.disconnect()
            override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                transmittedFrames.add(command.trim().uppercase())
                return backingReplay.sendCommand(command, timeoutMs)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            worker.connect(fakeLiveTransport)
            assertTrue(worker.isLiveTransport)
            assertEquals(SafetyMode.READ_ONLY, gate.state.value.mode)

            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val clipEngine = ClipEngine(worker, backupEngine)
            val ddtEngine = DdtEngine(worker, backupEngine)
            val scenarioEngine = ScenarioEngine(worker, backupEngine)

            // 1. Live multi-module DTC read sweep across all 17 verified modules succeeds in READ_ONLY
            val scanBefore = clipEngine.scanAllModules()
            assertEquals(17, scanBefore.size)
            val mod4wdBefore = scanBefore.first { it.spec.addressHex == "1E" }
            assertEquals("P181B", mod4wdBefore.dtcs.first().code)
            assertTrue("ATSH748" in transmittedFrames)
            assertTrue("ATCRA768" in transmittedFrames)
            assertTrue("ATSH7A4" in transmittedFrames)
            assertTrue("ATCRA7AC" in transmittedFrames)

            // 2. Confirmed SID309 injector backup (22FD0D..FD10, FD1D/FD3C..FD3E, FE61..FE64, 2180, F187, F190)
            //    MUST SUCCEED on LIVE transport while STILL in READ_ONLY mode (unarmed)!
            transmittedFrames.clear()
            val liveSnap = backupEngine.snapshotTarget(
                ecuName = "SID309",
                target = ElmWorker.EcuTarget("7E0", "7E8"),
                reason = "Live READ_ONLY Injector Backup"
            )
            val livePayload = backupEngine.parsePayload(liveSnap)
            assertEquals(12, livePayload.injectorCodesAscii.size)
            listOf("2180", "22F187", "22F190", "22FD0D", "22FD10", "22FD1D", "22FD3E", "22FE61", "22FE64").forEach { expectedCmd ->
                assertTrue("Expected $expectedCmd to transmit live in READ_ONLY", expectedCmd in transmittedFrames)
            }

            // 3. SC075 read-only injector backup command ALSO succeeds live while unarmed!
            val sidModule = clipEngine.getModule("7A")!!
            val sc075 = clipEngine.getCommandsForModule("7A").first { it.id == "SC075" }
            assertTrue(sc075.verifiedForLive)
            val vpRes = clipEngine.executeCommand(sidModule, sc075, armToken = null)
            assertTrue(vpRes.success)

            // 4. Arm SafetyGate — destructive 2E/30/31 commands remain REPLAY_ONLY on live transport
            val armed = gate.arm(180)
            transmittedFrames.clear()

            try {
                worker.sendRaw(
                    command = "310D00",
                    target = ElmWorker.EcuTarget("7E0", "7E8"),
                    armToken = armed.armToken,
                    verifiedForLive = false
                )
                fail("Expected ReplayOnlyCommandException for unverified live command")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse("310D00" in transmittedFrames)
                assertTrue(worker.wireLog.value.any { it.direction == WireDirection.BLOCKED && it.response == "BLOCKED_REPLAY_ONLY" })
            }

            val sidCommands = clipEngine.getCommandsForModule("7A")
            listOf("RZ073", "RZ012", "RZ_OCS", "SC051", "AC014").forEach { cmdId ->
                val spec = sidCommands.first { it.id == cmdId }
                assertFalse("$cmdId must stay verifiedForLive=false", spec.verifiedForLive)
                try {
                    clipEngine.executeCommand(sidModule, spec, armed.armToken)
                    fail("$cmdId must be refused on live transport")
                } catch (_: ReplayOnlyCommandException) {
                    // expected
                }
            }
            assertFalse("2E24970000" in transmittedFrames)
            assertFalse("305100" in transmittedFrames)

            // 5. Built-in DDT write (2497) stays REPLAY_ONLY on live transport
            val sidEcu = ddtEngine.listEcus("SID309").first()
            val dpReinit = sidEcu.screens.first { it.name == "[Reinit] CSF differential pressure sensor" }
            val soot2497 = ddtEngine.readScreen(sidEcu, dpReinit).first { it.spec.did == "2497" }
            val dryRun = ddtEngine.buildWriteDryRun(sidEcu, dpReinit, soot2497, 0.50)
            try {
                ddtEngine.executeArmedWrite(sidEcu, dpReinit, dryRun, armed.armToken)
                fail("Built-in DDT write 2497 must stay REPLAY_ONLY on live transport")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse(transmittedFrames.any { it.startsWith("2E2497") })
            }

            // 6. Verified armed per-module 14FFFFFF clears on 4WD (748/768), DIFF_LOCK (7A4/7AC), and SID309 (7E0/7E8) SUCCEED live
            val mod4wd = clipEngine.getModule("1E")!!
            val clr4wd = clipEngine.getCommandsForModule("1E").first { it.id == "EXT_CLR_1E" }
            assertTrue(clr4wd.verifiedForLive)
            val clr4wdRes = clipEngine.executeCommand(mod4wd, clr4wd, armed.armToken)
            assertTrue(clr4wdRes.success)
            assertTrue("ATSH748" in transmittedFrames)
            assertTrue("14FFFFFF" in transmittedFrames)

            val modDiff = clipEngine.getModule("1B")!!
            val clrDiff = clipEngine.getCommandsForModule("1B").first { it.id == "EXT_CLR_1B" }
            assertTrue(clrDiff.verifiedForLive)
            assertTrue(clipEngine.executeCommand(modDiff, clrDiff, armed.armToken).success)
            assertTrue("ATSH7A4" in transmittedFrames)

            // 7. Verified SC018 (4WD 748/768) & SC019 (SID309 7E0/7E8) succeed armed live, while SC012 stays REPLAY_ONLY
            scenarioEngine.startScenario("sc_dp_adapt")
            scenarioEngine.submitChoice("EXECUTE", armToken = armed.armToken)
            assertTrue(scenarioEngine.state.value.lines.any { it.text.contains("REPLAY_ONLY BLOCKED") })

            scenarioEngine.startScenario("sc_4wd_check")
            scenarioEngine.submitChoice("EXECUTE", armToken = armed.armToken)
            assertTrue(scenarioEngine.state.value.completed)

            scenarioEngine.startScenario("sc_sid309_dtc")
            scenarioEngine.submitChoice("EXECUTE", armToken = armed.armToken)
            assertTrue(scenarioEngine.state.value.completed)
        } finally {
            scope.cancel()
        }
    }

    // ---- Final Pass: V5ecu.zip db.json Filtering (x60A/x60B/u60, exclude *470*) & Persistent Disk Cache ----

    @Test
    fun ddtEngine_importsByDbJsonProjects_excludesW470_mapsVerifiedHeaders_andPersistsCache() {
        val tempDir = Files.createTempDirectory("ddt_cache_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            val backupEngine = BackupEngine(worker, InMemoryBackupSnapshotStore())
            val ddtEngine = DdtEngine(worker, backupEngine, cacheDir = tempDir)

            val dbJson = """
                {
                  "N_H60A_4WD_v2.json": { "address": "1E", "protocol": "CAN", "projects": ["x60A", "x60B"] },
                  "N_H60A_DIFF_v1.json": { "address": "1B", "protocol": "CAN", "projects": ["x60A"] },
                  "DCU17PC42_u60.json": { "address": "D3", "protocol": "CAN", "projects": ["u60"] },
                  "MB_W470_CLUSTER_470.json": { "address": "51", "protocol": "CAN", "projects": ["x60B"] },
                  "CLIO_X98_BCM.json": { "address": "26", "protocol": "CAN", "projects": ["x98"] },
                  "BUS_CAN_00.json": { "address": "00", "protocol": "CAN", "projects": ["x60A"] }
                }
            """.trimIndent()

            val minimalEcuJson = """
                {
                  "ecuname": "Imported Test ECU",
                  "requests": [
                    { "name": "DataRead.TestParam", "sentbytes": "221234", "receivebyte_dataitems": { "TestParam": { "firstbyte": 4 } } }
                  ],
                  "data": {
                    "TestParam": { "bitscount": 16, "scaled": true, "divideby": 10.0, "unit": "km/h" }
                  }
                }
            """.trimIndent()

            val zipBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    fun addEntry(name: String, content: String) {
                        zos.putNextEntry(ZipEntry(name))
                        zos.write(content.toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                    }
                    addEntry("db.json", dbJson)
                    addEntry("ecus/N_H60A_4WD_v2.json", minimalEcuJson)
                    addEntry("ecus/N_H60A_DIFF_v1.json", minimalEcuJson)
                    addEntry("ecus/DCU17PC42_u60.json", minimalEcuJson)
                    addEntry("ecus/MB_W470_CLUSTER_470.json", minimalEcuJson)
                    addEntry("ecus/CLIO_X98_BCM.json", minimalEcuJson)
                    addEntry("ecus/BUS_CAN_00.json", minimalEcuJson)
                }
                baos.toByteArray()
            }

            val progressLogs = mutableListOf<String>()
            val importedCount = ddtEngine.importV5EcuZip(
                openStream = { ByteArrayInputStream(zipBytes) },
                onProgress = { _, _, status -> progressLogs.add(status) }
            )

            // Only the 3 Navara/Alaskan x60A/x60B/u60 non-W470 non-00 ECUs are extracted
            assertEquals(3, importedCount)
            assertTrue(progressLogs.isNotEmpty())

            val fwd = ddtEngine.getEcu("N_H60A_4WD_v2.json")!!
            assertEquals("748", fwd.txHeader)
            assertEquals("768", fwd.rxFilter)
            assertTrue(fwd.verifiedForLive)

            val diff = ddtEngine.getEcu("N_H60A_DIFF_v1.json")!!
            assertEquals("7A4", diff.txHeader)
            assertEquals("7AC", diff.rxFilter)
            assertTrue(diff.verifiedForLive)

            val dcu = ddtEngine.getEcu("DCU17PC42_u60.json")!!
            assertEquals("7E6", dcu.txHeader)
            assertEquals("7EE", dcu.rxFilter)
            assertTrue(dcu.verifiedForLive)

            // Excluded ECUs must NOT be loaded or cached
            assertEquals(null, ddtEngine.getEcu("MB_W470_CLUSTER_470.json"))
            assertEquals(null, ddtEngine.getEcu("CLIO_X98_BCM.json"))
            assertEquals(null, ddtEngine.getEcu("BUS_CAN_00.json"))

            // Simulate app restart: fresh DdtEngine loads all 3 cached ECUs directly from disk
            val restartedEngine = DdtEngine(worker, backupEngine, cacheDir = tempDir)
            val loadedFromDisk = restartedEngine.loadCachedEcus()
            assertEquals(3, loadedFromDisk)
            val cachedDiff = restartedEngine.getEcu("N_H60A_DIFF_v1.json")!!
            assertEquals("7A4", cachedDiff.txHeader)
            assertEquals("7AC", cachedDiff.rxFilter)
            assertEquals("Cached V5ecu.zip", cachedDiff.source)
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // ---- Final Pass: Raw ELM327 Terminal Enforces SafetyGate & Live REPLAY_ONLY Guard ----

    @Test
    fun rawTerminal_routesThroughElmWorkerAndSafetyGate() = runBlocking {
        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
        val fakeLiveTransport = object : ElmTransport {
            override val uri: String = "tcp://192.168.50.10:35000"
            override val label: String = "TCP Live"
            override val isConnected: Boolean get() = backingReplay.isConnected
            override suspend fun connect() = backingReplay.connect()
            override suspend fun disconnect() = backingReplay.disconnect()
            override suspend fun sendCommand(command: String, timeoutMs: Long): String =
                backingReplay.sendCommand(command, timeoutMs)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            worker.connect(fakeLiveTransport)
            val backupEngine = BackupEngine(worker, InMemoryBackupSnapshotStore())
            val scenarioEngine = ScenarioEngine(worker, backupEngine)
            val sidTarget = ElmWorker.EcuTarget("7E0", "7E8")

            // READ_ONLY allows ATRV and 22FD0D live
            val atrv = scenarioEngine.executeRawTerminalCommand("ATRV", target = null, armToken = null)
            assertTrue(atrv.isSuccess)
            val injRead = scenarioEngine.executeRawTerminalCommand("22FD0D", target = sidTarget, armToken = null)
            assertTrue(injRead.isSuccess)
            assertTrue(injRead.getOrThrow().contains("62FD0D"))

            // READ_ONLY blocks 10C0 and 14FFFFFF with ReadOnlyViolationException + wire audit entry
            val blockedSess = scenarioEngine.executeRawTerminalCommand("10C0", target = sidTarget, armToken = null)
            assertTrue(blockedSess.isFailure)
            assertTrue(blockedSess.exceptionOrNull() is ReadOnlyViolationException)
            assertTrue(worker.wireLog.value.any { it.direction == WireDirection.BLOCKED && it.command == "10C0" })

            val blockedClear = scenarioEngine.executeRawTerminalCommand("14FFFFFF", target = sidTarget, armToken = null)
            assertTrue(blockedClear.isFailure)
            assertTrue(blockedClear.exceptionOrNull() is ReadOnlyViolationException)

            // Even when ARMED on live transport, destructive raw 2E/31 commands are blocked as REPLAY_ONLY
            val armed = gate.arm(120)
            val blockedWrite = scenarioEngine.executeRawTerminalCommand("2E24970000", target = sidTarget, armToken = armed.armToken)
            assertTrue(blockedWrite.isFailure)
            assertTrue(blockedWrite.exceptionOrNull() is ReplayOnlyCommandException)

            // Armed 14FFFFFF on live transport succeeds
            val allowedClear = scenarioEngine.executeRawTerminalCommand("14FFFFFF", target = sidTarget, armToken = armed.armToken)
            assertTrue(allowedClear.isSuccess)
        } finally {
            scope.cancel()
        }
    }

    // ---- Hardening Pass: Bluetooth Classic SPP & BLE 18F0/2AF0/2AF1 + MTU-3 Chunking ----

    @Test
    fun bluetoothTransports_exposeExpectedUuids_andChunkPayloadsToMtuMinus3() {
        assertEquals(
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"),
            BluetoothClassicTransport.SPP_UUID
        )

        // Verify alternate 18F0/2AF0/2AF1 UUIDs alongside FFF0/FFE0/Vgate
        assertTrue(UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb") in BleTransport.KNOWN_SERVICE_UUIDS)
        assertTrue(UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb") in BleTransport.KNOWN_SERVICE_UUIDS)
        assertTrue(UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb") in BleTransport.KNOWN_SERVICE_UUIDS)
        assertTrue(UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb") in BleTransport.KNOWN_NOTIFY_UUIDS)
        assertTrue(UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb") in BleTransport.KNOWN_WRITE_UUIDS)
        assertEquals(247, BleTransport.TARGET_MTU)
        assertEquals(1500L, BleTransport.MTU_FALLBACK_TIMEOUT_MS)

        // Default MTU 23 -> 20-byte chunks
        val payload = "2E24FD80000000112233445566\r".toByteArray(Charsets.US_ASCII)
        val fallbackChunks = BleTransport.chunkPayloadForMtu(payload, mtu = 23)
        assertEquals(2, fallbackChunks.size)
        assertEquals(20, fallbackChunks[0].size)
        assertEquals(payload.size - 20, fallbackChunks[1].size)
        assertEquals(payload.toList(), fallbackChunks.flatMap { it.toList() })

        // Negotiated MTU 247 -> single chunk up to 244 bytes
        val negotiatedChunks = BleTransport.chunkPayloadForMtu(payload, mtu = 247)
        assertEquals(1, negotiatedChunks.size)
        assertEquals(payload.toList(), negotiatedChunks[0].toList())
    }

    // ---- Road-Readiness Pass: Tiered Fast/Slow Telemetry Polling ----

    @Test
    fun telemetryEngine_tieredPolling_pollsSlowTierEvery5thTick_andRetainsLastKnownValues() = runBlocking {
        assertEquals(5, TelemetryEngine.SLOW_TIER_INTERVAL_TICKS)
        assertEquals(150L, TelemetryEngine.LIVE_POLL_DELAY_MS)
        assertEquals(900L, TelemetryEngine.REPLAY_POLL_DELAY_MS)

        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
        val sentCmds = mutableListOf<String>()
        val spyLiveTransport = object : ElmTransport {
            override val uri: String = "ble://AA:BB:CC:DD:EE:FF"
            override val label: String = "BLE Veepeak"
            override val isConnected: Boolean get() = backingReplay.isConnected
            override suspend fun connect() = backingReplay.connect()
            override suspend fun disconnect() = backingReplay.disconnect()
            override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                sentCmds.add(command.trim().uppercase())
                return backingReplay.sendCommand(command, timeoutMs)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            worker.connect(spyLiveTransport)
            val telemetry = TelemetryEngine(worker = worker, scope = scope)

            val fastCmds = setOf("22242C", "222542", "222442", "222441", "222056", "22280D", "010C", "222401")
            val slowCmds = setOf("222439", "2224F3", "222432", "222001", "22211B", "222558", "010D", "ATRV")

            // Tick 0: polls BOTH Fast Tier and Slow Tier
            sentCmds.clear()
            val tick0 = telemetry.pollNextTieredSample()
            assertTrue("Tick 0 must poll all fast commands", sentCmds.containsAll(fastCmds))
            assertTrue("Tick 0 must poll all slow commands", sentCmds.containsAll(slowCmds))
            assertEquals(127.2, tick0.egtPreTurboC, 0.05)
            assertEquals(2.74, tick0.oilDilutionPct, 0.02)
            assertEquals(342, tick0.distanceSinceRegenKm)

            // Ticks 1..4: poll ONLY Fast Tier and retain last-known Slow Tier values
            for (tick in 1..4) {
                sentCmds.clear()
                val s = telemetry.pollNextTieredSample()
                assertTrue("Tick $tick must poll all fast commands", sentCmds.containsAll(fastCmds))
                slowCmds.forEach { slowCmd ->
                    assertFalse("Tick $tick must skip slow command $slowCmd", slowCmd in sentCmds)
                }
                assertEquals(tick0.egtPreTurboC, s.egtPreTurboC, 0.01)
                assertEquals(tick0.egtPreCatC, s.egtPreCatC, 0.01)
                assertEquals(tick0.egtSetpointC, s.egtSetpointC, 0.01)
                assertEquals(tick0.coolantTempC, s.coolantTempC, 0.01)
                assertEquals(tick0.oilDilutionPct, s.oilDilutionPct, 0.01)
                assertEquals(tick0.distanceSinceRegenKm, s.distanceSinceRegenKm)
                assertEquals(tick0.speedKmh, s.speedKmh)
            }

            // Tick 5: polls Slow Tier again!
            sentCmds.clear()
            telemetry.pollNextTieredSample()
            assertTrue("Tick 5 must poll all fast commands", sentCmds.containsAll(fastCmds))
            assertTrue("Tick 5 must poll all slow commands again", sentCmds.containsAll(slowCmds))
        } finally {
            scope.cancel()
        }
    }

    // ---- Road-Readiness Pass: Partial Manual Backup vs Strict Pre-Write Backup ----

    @Test
    fun backupEngine_partialManualSnapshotSavesPartial_whilePreWriteStrictlyRefuses() = runBlocking {
        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
        // Simulate a live SID309 ECU returning NRC 0x31 (Request Out Of Range) on FE63 & FE64
        val partialSidTransport = object : ElmTransport {
            override val uri: String = "bt://00:11:22:33:44:55"
            override val label: String = "BT Classic VEEPEAK"
            override val isConnected: Boolean get() = backingReplay.isConnected
            override suspend fun connect() = backingReplay.connect()
            override suspend fun disconnect() = backingReplay.disconnect()
            override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                val cmd = command.trim().uppercase()
                if (cmd == "22FE63" || cmd == "22FE64") {
                    return "7F2231\r\r>" // NRC 0x31 RequestOutOfRange
                }
                return backingReplay.sendCommand(command, timeoutMs)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            worker.connect(partialSidTransport)
            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val sidTarget = ElmWorker.EcuTarget("7E0", "7E8")

            // 1. Strict pre-write backup (allowPartial = false) MUST refuse with BackupRequiredException
            try {
                backupEngine.snapshotTarget("SID309", sidTarget, "Pre-write strict check", allowPartial = false)
                fail("Strict pre-write backup must refuse when FE63/FE64 return NRC 0x31")
            } catch (e: BackupRequiredException) {
                assertTrue(e.message!!.contains("FE63"))
                assertTrue(e.message!!.contains("FE64"))
            }

            // 2. Manual READ_ONLY backup (allowPartial = true) saves captured codes flagged PARTIAL
            val partialSnap = backupEngine.snapshotTarget(
                ecuName = "SID309",
                target = sidTarget,
                reason = "Manual READ_ONLY SID309 Injector Backup",
                allowPartial = true
            )
            assertEquals(BackupEngine.SNAPSHOT_TYPE_INJECTOR_PARTIAL, partialSnap.snapshotType)
            val payload = backupEngine.parsePayload(partialSnap)
            assertTrue(payload.isPartial)
            assertEquals(listOf("FE63", "FE64"), payload.missingDids)
            assertEquals(10, payload.injectorCodesAscii.size) // 4 I2C + 4 CKS + 2 ICVA preserved
            assertTrue("FD0D" in payload.didValues)
            assertTrue("FE61" in payload.didValues)
            assertTrue("F187" in payload.didValues)
            assertTrue("F190" in payload.didValues)
            assertTrue("2180" in payload.didValues)

            // 3. Plain-text and JSON formatters include decoded VIN, Part Number, Cyl 1-4, and PARTIAL status
            val txt = backupEngine.formatSnapshotPlainText(partialSnap)
            assertTrue(txt.contains("PARTIAL"))
            assertTrue(txt.contains("237104JM0A"))
            assertTrue(txt.contains("MNTCBND23A0012345"))
            assertTrue(txt.contains("A10"))
            assertTrue(txt.contains("FE63"))
            assertTrue(txt.contains("FE64"))

            val jsonOut = backupEngine.formatSnapshotJson(partialSnap)
            assertTrue(jsonOut.contains("\"isPartial\": true"))
            assertTrue(jsonOut.contains("FE63"))
        } finally {
            scope.cancel()
        }
    }

    // ---- Road-Readiness Pass: Single-Timeout Survival vs 5-Strike Watchdog Disconnect ----

    @Test
    fun elmWorker_survivesSingleCommandTimeout_andDisconnectsOn5StrikesOrFatalError() = runBlocking {
        var forceTimeout = false
        var forceFatal = false
        var connectedFlag = false
        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }

        val flakyLiveTransport = object : ElmTransport {
            override val uri: String = "ble://11:22:33:44:55:66"
            override val label: String = "BLE Veepeak Flaky"
            override val isConnected: Boolean get() = connectedFlag
            override suspend fun connect() {
                backingReplay.connect()
                connectedFlag = true
            }
            override suspend fun disconnect() {
                connectedFlag = false
                backingReplay.disconnect()
            }
            override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                if (forceFatal) throw ElmTransportException("Bluetooth GATT socket dropped")
                if (forceTimeout) throw ElmCommandTimeoutException("Timeout waiting for '>' on $command")
                return backingReplay.sendCommand(command, timeoutMs)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            worker.connect(flakyLiveTransport)
            assertTrue(worker.connectionState.value.connected)

            // Arm gate so we can verify single timeouts don't drop link, while 5-strike watchdog DOES relock
            gate.arm(120)
            assertEquals(SafetyMode.ARMED, gate.state.value.mode)

            // Strikes 1..4 of ElmCommandTimeoutException MUST keep link alive
            forceTimeout = true
            repeat(4) { strike ->
                try {
                    worker.sendRaw("22242C", ElmWorker.EcuTarget("7E0", "7E8"))
                    fail("Expected ElmCommandTimeoutException on strike ${strike + 1}")
                } catch (_: ElmCommandTimeoutException) {
                    assertTrue("Link must stay connected after timeout strike ${strike + 1}", worker.connectionState.value.connected)
                    assertTrue("Transport must remain open after strike ${strike + 1}", flakyLiveTransport.isConnected)
                }
            }

            // A single good response resets consecutiveErrors back to 0!
            forceTimeout = false
            val okResp = worker.sendRaw("22242C", ElmWorker.EcuTarget("7E0", "7E8"))
            assertTrue(okResp.contains("62242C"))
            assertTrue(worker.connectionState.value.connected)

            // Now 5 consecutive timeouts MUST trigger watchdog disconnect & SafetyGate relock to READ_ONLY
            forceTimeout = true
            repeat(5) { strike ->
                try {
                    worker.sendRaw("22242C", ElmWorker.EcuTarget("7E0", "7E8"))
                    fail("Expected ElmCommandTimeoutException on watchdog strike ${strike + 1}")
                } catch (_: ElmCommandTimeoutException) {
                    if (strike < 4) {
                        assertTrue("Link stays connected on strike ${strike + 1}", worker.connectionState.value.connected)
                    } else {
                        assertFalse("5th consecutive timeout must disconnect transport", worker.connectionState.value.connected)
                        assertFalse("Underlying transport must be closed on 5th timeout", flakyLiveTransport.isConnected)
                        assertEquals(SafetyMode.READ_ONLY, gate.state.value.mode)
                    }
                }
            }

            // Reconnect and verify a single fatal ElmTransportException disconnects & relocks immediately on strike 1
            forceTimeout = false
            forceFatal = false
            worker.connect(flakyLiveTransport)
            gate.arm(120)
            assertTrue(worker.connectionState.value.connected)

            forceFatal = true
            try {
                worker.sendRaw("22242C", ElmWorker.EcuTarget("7E0", "7E8"))
                fail("Expected fatal ElmTransportException")
            } catch (_: ElmTransportException) {
                assertFalse("Fatal transport exception must disconnect immediately on strike 1", worker.connectionState.value.connected)
                assertFalse(flakyLiveTransport.isConnected)
                assertEquals(SafetyMode.READ_ONLY, gate.state.value.mode)
            }
        } finally {
            scope.cancel()
        }
    }

    // ---- Clean v2: Generated Profile Loader, SID309 1902AF/19023B Fallback, P18CD, & Live Fixes ----

    @Test
    fun vehicleProfileLoader_parsesGeneratedNavaraD23Profile_andFeedsClipEngine() {
        val candidates = listOf(
            java.io.File("src/main/assets/profiles/navara_d23_sid309.json"),
            java.io.File("app/src/main/assets/profiles/navara_d23_sid309.json")
        )
        val profileFile = candidates.firstOrNull { it.exists() }
            ?: fail("Generated navara_d23_sid309.json asset missing") as Nothing
        val bundle = VehicleProfileLoader.parseJson(profileFile.readText(Charsets.UTF_8))

        assertEquals(2, bundle.schemaVersion)
        assertEquals(17, bundle.modules.size)
        assertEquals(10, bundle.modules.count { it.fittedOnTargetTrim })
        assertEquals(7, bundle.modules.count { !it.fittedOnTargetTrim })
        assertTrue("Factory CLIP 11594+11638 DTC table must contain >= 300 entries", bundle.dtcDescriptions.size >= 300)

        val sid = bundle.modules.first { it.addressHex == "7A" }
        assertEquals("19023B", sid.dtcReadCmd)
        assertTrue("1902AF" in sid.dtcReadFallbacks)
        assertTrue("03" in sid.dtcReadFallbacks)

        // Verify factory CLIP English DTC decoding & 1B:P18CD chassis DTC
        val dtcP0115 = ClipEngine.decodeUdsDtcResponse("59020901150008", "7A", bundle).first()
        assertEquals("P0115", dtcP0115.code)
        assertTrue(dtcP0115.description.contains("WATER TEMPERATURE", ignoreCase = true))

        val dtcP18cd = ClipEngine.decodeUdsDtcResponse("59020918CD0008", "1B", bundle).first()
        assertEquals("P18CD", dtcP18cd.code)
        assertTrue(dtcP18cd.description.contains("Rear Differential Lock", ignoreCase = true))
    }

    @Test
    fun clipEngine_handlesSid309MaskFallback_p18cdOnDiffLock_andFittedOnlyScan() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)

            // Confirm ReplayTransport mirrors real 2017 SID309 rejecting 1902FF with NRC 0x12
            val rawFf = worker.sendUds("1902FF", ElmWorker.EcuTarget("7E0", "7E8"), expectedPrefix = "5902")
            assertTrue("SID309 must reject 1902FF with 7F1912", rawFf.isNegativeResponse)

            val clipEngine = ClipEngine(worker, BackupEngine(worker, InMemoryBackupSnapshotStore()))

            // Fitted-only scan hits 10 modules (skips 7 optional NO DATA trims), with SID309 online via 1902AF
            val fittedScan = clipEngine.scanAllModules(fittedOnly = true)
            assertEquals(10, fittedScan.size)
            val sidRes = fittedScan.first { it.spec.addressHex == "7A" }
            assertTrue("SID309 must come back online via 1902AF/19023B", sidRes.responded)

            // Verify DIFF_LOCK (1B @ 7A4/7AC) decodes live-observed P18CD stored DTC
            val diffRes = fittedScan.first { it.spec.addressHex == "1B" }
            assertTrue(diffRes.responded)
            assertEquals("P18CD", diffRes.dtcs.first().code)
            assertTrue(diffRes.dtcs.first().description.contains("INCOMP SELF SHUT"))

            // Full scan covers all 17 modules
            val fullScan = clipEngine.scanAllModules(fittedOnly = false)
            assertEquals(17, fullScan.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun liveFixes_wireBuffer2000_slowTierVoltageRefresh_andClipInjectorAssembly() = runBlocking {
        assertEquals(2000, ElmWorker.DEFAULT_MAX_WIRE_EVENTS)

        // Verify BackupEngine assembles exact 8-char CLIP ID009-ID012 order:
        // CKS (2B) + I2C (4B) + first 2B of ICVA (_22FE61_OCTETS_4_TO_5),
        // while preserving all 3 raw bytes of 22FE61..FE64 verbatim in didValues.
        val payload = BackupPayload(
            ecuName = "SID309",
            txHeader = "7E0",
            rxFilter = "7E8",
            screenName = "Test",
            reason = "Unit test",
            timestampMs = 0L,
            didValues = mapOf(
                "FD1D" to "3132",         // ASCII "12" (2 bytes)
                "FD0D" to "41424344",     // ASCII "ABCD" (4 bytes)
                "FE61" to "413130"        // ASCII "A10" (3 raw bytes preserved; CLIP uses first 2 bytes "A1")
            )
        )
        assertEquals("413130", payload.didValues["FE61"])
        assertEquals("12ABCDA1", BackupEngine.assembleClipInjectorCode(payload, 1))
        assertEquals(8, BackupEngine.assembleClipInjectorCode(payload, 1)!!.length)
        assertNull(BackupEngine.assembleClipInjectorCode(payload, 2))

        // Non-ASCII raw bytes must return null instead of a bogus >8-char raw hex mashup
        val nonAsciiPayload = payload.copy(
            didValues = mapOf("FD1D" to "A1B2", "FD0D" to "11223344", "FE61" to "413130")
        )
        assertNull(BackupEngine.assembleClipInjectorCode(nonAsciiPayload, 1))

        // Verify Slow-Tier telemetry refreshes battery voltage from ATRV
        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
        var voltageReply = "11.8V\r\r>"
        val voltageTransport = object : ElmTransport {
            override val uri: String = "replay://voltage-test"
            override val label: String = "Voltage Test"
            override val isConnected: Boolean get() = backingReplay.isConnected
            override suspend fun connect() = backingReplay.connect()
            override suspend fun disconnect() = backingReplay.disconnect()
            override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                return if (command.trim().equals("ATRV", ignoreCase = true)) voltageReply
                else backingReplay.sendCommand(command, timeoutMs)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            worker.connect(voltageTransport)
            assertEquals("11.8V", worker.connectionState.value.batteryVoltage)

            // Engine starts -> alternator rises to 14.2V -> Slow Tier updates connectionState
            voltageReply = "14.2V\r\r>"
            val telemetry = TelemetryEngine(worker = worker, scope = scope)
            telemetry.pollSingleSample(includeSlowTier = true)
            assertEquals("14.2V", worker.connectionState.value.batteryVoltage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun securityBackports_failClosedElmWorker_replayToLiveWipe_8CharReplayBackup_andProfileRegex() = runBlocking {
        // 1. Verify regenerated profile parsed all 23 CAN headers from addressing.xml reference & excludes 222541
        val profileFile = listOf(
            java.io.File("src/main/assets/profiles/navara_d23_sid309.json"),
            java.io.File("app/src/main/assets/profiles/navara_d23_sid309.json")
        ).first { it.exists() }
        val rawProfile = profileFile.readText(Charsets.UTF_8)
        assertTrue(
            "build_profile.py must parse 23 CAN headers directly from reference doc",
            rawProfile.contains("\"parsedCanHeadersCount\": 23")
        )
        val bundle = VehicleProfileLoader.parseJson(rawProfile)
        assertEquals(listOf("222542", "222443"), bundle.sid309Telemetry.dpProbeOrder)
        assertEquals(23, bundle.verifiedCanHeaders.size)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)

            // 2. Replay SID309 backup preserves all 3 raw bytes on FE61..FE64 AND assembles exact 8-char CLIP codes
            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val replaySnap = backupEngine.snapshotTarget("SID309", ElmWorker.EcuTarget("7E0", "7E8"), "Backport test")
            val replayPayload = backupEngine.parsePayload(replaySnap)
            listOf("FE61", "FE62", "FE63", "FE64").forEach { icvaDid ->
                assertEquals("3 raw bytes (6 hex chars) must be preserved for $icvaDid", 6, replayPayload.didValues[icvaDid]?.length)
            }
            for (cyl in 1..4) {
                val clip8 = BackupEngine.assembleClipInjectorCode(replayPayload, cyl)
                assertNotNull("Cyl $cyl CLIP8 code must assemble", clip8)
                assertEquals("Cyl $cyl CLIP code must be exactly 8 chars", 8, clip8!!.length)
            }

            // 3. Replay-to-Live state wipe clears cached 10-slot DPF forensics & telemetry
            val telemetry = TelemetryEngine(worker = worker, scope = scope)
            val forensics = telemetry.readDpfForensicsSnapshot()
            assertEquals(10, forensics.historySlots.size)
            assertNotNull(telemetry.state.value.dpfForensics)

            telemetry.resetSessionState()
            assertNull("DPF forensics must be wiped on transport reset", telemetry.state.value.dpfForensics)
            assertTrue("Chart history must be wiped on transport reset", telemetry.state.value.chartHistory.isEmpty())
            assertEquals(0.0, telemetry.state.value.latest.sootMassG, 0.001)
            assertFalse(telemetry.state.value.isPolling)

            // 4. Fail-closed ElmWorker default (verifiedForLive = false) blocks non-read live calls if caller omits flag
            val transmittedLive = mutableListOf<String>()
            val backing = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            val liveTransport = object : ElmTransport {
                override val uri: String = "bt://8C:DE:52:DB:8B:28"
                override val label: String = "VEEPEAK Live"
                override val isConnected: Boolean get() = backing.isConnected
                override suspend fun connect() = backing.connect()
                override suspend fun disconnect() = backing.disconnect()
                override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                    transmittedLive.add(command.trim().uppercase())
                    return backing.sendCommand(command, timeoutMs)
                }
            }
            worker.connect(liveTransport)
            val armed = gate.arm(120)
            transmittedLive.clear()

            // Read-only allowlisted frames still work seamlessly live without explicit verifiedForLive=true
            val liveRead = worker.sendUds("22242C", ElmWorker.EcuTarget("7E0", "7E8"))
            assertTrue(liveRead.hex.startsWith("62242C"))

            // Non-read frames WITHOUT explicit verifiedForLive=true MUST fail closed on live transport
            try {
                worker.sendRaw("310D00", ElmWorker.EcuTarget("7E0", "7E8"), armToken = armed.armToken)
                fail("ElmWorker must fail closed on live transport when verifiedForLive is omitted")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse("310D00" in transmittedLive)
            }

            try {
                worker.sendUds("2E24970000", ElmWorker.EcuTarget("7E0", "7E8"), armToken = armed.armToken)
                fail("ElmWorker.sendUds must fail closed on live transport when verifiedForLive is omitted")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse("2E24970000" in transmittedLive)
            }

            // DDT rollback on live transport also fails closed even for an unknown/unlisted DID
            val ddtEngine = DdtEngine(worker, backupEngine)
            val customSnap = com.example.data.BackupSnapshotEntity(
                id = 99L,
                timestampMs = 0L,
                ecuName = "SID309",
                ecuHeader = "7E0",
                snapshotType = BackupEngine.SNAPSHOT_TYPE_DDT_ROLLBACK,
                screenName = "Unknown",
                reason = "Fail-closed test",
                payloadJson = """{"ecuName":"SID309","txHeader":"7E0","rxFilter":"7E8","screenName":"Unknown","reason":"test","timestampMs":0,"didValues":{"9999":"1234"}}""",
                didCount = 1
            )
            try {
                ddtEngine.rollbackSnapshot(customSnap, armed.armToken)
                fail("DdtEngine.rollbackSnapshot must fail closed on live transport for unlisted DIDs")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse(transmittedLive.any { it.startsWith("2E9999") })
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ecu11594LiveHardware_19023bAndMode03Fallback_atst64_and0x00IcvaGoldenBackup() = runBlocking {
        // 1. Verify real 2026-12-13 ECU 11594 live snapshot (2180 present, F187 unsupported 7F2212,
        //    F190 all zeros, FE61..FE64 trailing 0x00 NUL pad byte) validates as COMPLETE golden backup
        //    and produces exact 8-character CLIP codes.
        val realLivePayload = BackupPayload(
            ecuName = "SID309",
            txHeader = "7E0",
            rxFilter = "7E8",
            screenName = "SID309 Injector & Ident Snapshot",
            reason = "Manual READ_ONLY SID309 Injector Backup",
            timestampMs = 1797107888171L,
            didValues = mapOf(
                "2180" to "344B453944E0315539344A41303000886100041001010188",
                "F190" to "00000000000000000000000000000000000000",
                "FD1D" to "3848",
                "FD0D" to "37433642",
                "FE61" to "4A4600",
                "FD3C" to "3855",
                "FD0E" to "524C4646",
                "FE62" to "433900",
                "FD3D" to "4130",
                "FD0F" to "47444345",
                "FE63" to "4A4700",
                "FD3E" to "3843",
                "FD10" to "47474547",
                "FE64" to "433900"
            ),
            isPartial = false,
            captureSource = BackupEngine.SOURCE_LIVE
        )

        assertEquals("8H7C6BJF", BackupEngine.assembleClipInjectorCode(realLivePayload, 1))
        assertEquals("8URLFFC9", BackupEngine.assembleClipInjectorCode(realLivePayload, 2))
        assertEquals("A0GDCEJG", BackupEngine.assembleClipInjectorCode(realLivePayload, 3))
        assertEquals("8CGGEGC9", BackupEngine.assembleClipInjectorCode(realLivePayload, 4))
        assertTrue(BackupEngine.isCompleteGoldenInjectorBackup(realLivePayload, requireLiveSource = true))
        assertFalse(BackupEngine.isCompleteGoldenInjectorBackup(realLivePayload.copy(captureSource = BackupEngine.SOURCE_REPLAY), requireLiveSource = true))
        assertTrue(BackupEngine.decodeIdentSummary(realLivePayload).contains("Part 4KE9D"))
        assertTrue(BackupEngine.decodeIdentSummary(realLivePayload).contains("HW 4JA00"))
        assertTrue(BackupEngine.decodeVinAscii(realLivePayload).contains("Unprogrammed"))

        // 2. Verify ClipEngine raises ATST64 during scan, restores ATST32 afterward, does NOT break
        //    on SID309 NO DATA, and falls back all the way to OBD-II Mode 03 when 1902xx return NO DATA.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            val txLog = mutableListOf<String>()
            val backing = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            var activeHeader = "7E0"
            val mode03OnlySid309 = object : ElmTransport {
                override val uri: String = "bt://8C:DE:52:DB:8B:28"
                override val label: String = "VEEPEAK Live Sim"
                override val isConnected: Boolean get() = backing.isConnected
                override suspend fun connect() = backing.connect()
                override suspend fun disconnect() = backing.disconnect()
                override suspend fun sendCommand(command: String, timeoutMs: Long): String {
                    val norm = command.trim().uppercase()
                    txLog += norm
                    if (norm.startsWith("ATSH")) activeHeader = norm.removePrefix("ATSH")
                    if (activeHeader == "7E0" && norm.startsWith("1902")) {
                        return "NO DATA\r\r>"
                    }
                    if (activeHeader == "7E0" && norm == "03") {
                        return "43012002\r\r>"
                    }
                    return backing.sendCommand(command, timeoutMs)
                }
            }
            worker.connect(mode03OnlySid309)
            txLog.clear()

            val clipEngine = ClipEngine(worker, BackupEngine(worker, InMemoryBackupSnapshotStore()))
            val scan = clipEngine.scanAllModules(fittedOnly = true)
            val sid = scan.first { it.spec.addressHex == "7A" }
            assertTrue("SID309 must recover online via Mode 03 when 1902xx return NO DATA", sid.responded)
            assertEquals("P2002", sid.dtcs.first().code)
            assertTrue("ATST64" in txLog)
            assertTrue("ATST32" in txLog)
            assertTrue("19023B" in txLog)
            assertTrue("1902AF" in txLog)
            assertTrue("03" in txLog)
        } finally {
            scope.cancel()
        }
    }
}
