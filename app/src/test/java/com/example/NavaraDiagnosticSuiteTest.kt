package com.example

import com.example.data.InMemoryBackupSnapshotStore
import com.example.engines.BackupEngine
import com.example.engines.ClipEngine
import com.example.engines.DdtEngine
import com.example.engines.DdtFieldSpec
import com.example.engines.ScenarioEngine
import com.example.engines.TelemetryEngine
import com.example.engines.TelemetrySample
import com.example.transport.ElmTransport
import com.example.transport.ElmWorker
import com.example.transport.IsoTpReassembler
import com.example.transport.ReadOnlyViolationException
import com.example.transport.ReplayOnlyCommandException
import com.example.transport.ReplayTransport
import com.example.transport.SafetyGate
import com.example.transport.SafetyMode
import com.example.transport.WireDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        // All allowed commands in READ_ONLY
        val allowed = listOf(
            "ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATH1", "ATRV",
            "ATSP6", "ATCAF1", "ATSH7E0", "ATCRA7E8", "ATFCSH7E0", "ATFCSD300000", "ATFCSM1",
            "010C", "0200", "03", "07", "0902", "0A",
            "1902FF", "2180", "22242C", "3E00", "1001"
        )
        allowed.forEach { cmd ->
            gate.validate(cmd)
        }

        // All explicitly blocked services in READ_ONLY
        val blocked = listOf(
            "10C0", "1003", "1101", "14FFFFFF", "2701",
            "2E243223AA", "2F041003FF", "3001", "31010402", "3201", "3B01AA", "3D0010"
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
        gate.validate("31010402", armed.armToken)

        try {
            gate.validate("31010402", "wrong_token")
            fail("Wrong arm_token must be rejected")
        } catch (_: ReadOnlyViolationException) {
            // expected
        }

        // Advance clock past 60s TTL -> auto-relocks
        nowMs += 61_000L
        try {
            gate.validate("31010402", armed.armToken)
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

    // ---- Phase 3: Multi-Module Scan, Verified N_H60A_4WD P181B, Block Audit & Injector Backup ----

    @Test
    fun clipEngine_decodesP181B_blocksUnarmedRz_andRequiresSid309InjectorBackup() = runBlocking {
        // Direct unit verification of exact N_H60A_4WD capture: 590209181B0009
        val decoded = ClipEngine.decodeUdsDtcResponse("590209181B0009", "1E")
        assertEquals(1, decoded.size)
        val dtc = decoded.first()
        assertEquals("P181B", dtc.code)
        assertTrue(dtc.description.contains("INCOMP SELF SHUT"))
        assertTrue(dtc.testFailed)
        assertTrue(dtc.confirmedDtc)
        assertFalse(dtc.warningIndicatorRequested)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = SafetyGate()
            val worker = ElmWorker(safetyGate = gate, scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)

            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val clipEngine = ClipEngine(worker, backupEngine)

            // Full X60B multi-module scan finds 10 modules and P181B on 4WD (1E)
            val scan = clipEngine.scanAllModules()
            assertEquals(10, scan.size)
            val mod4wd = scan.first { it.spec.addressHex == "1E" }
            assertEquals("P181B", mod4wd.dtcs.first().code)

            val sidModule = clipEngine.getModule("7A")!!
            val rz012 = clipEngine.getCommandsForModule("7A").first { it.id == "RZ012" }

            // Un-armed RZ012 MUST fail with ReadOnlyViolationException and log BLOCKED on wire audit
            try {
                clipEngine.executeCommand(sidModule, rz012, armToken = null)
                fail("Un-armed RZ012 must be blocked")
            } catch (_: ReadOnlyViolationException) {
                assertTrue(worker.wireLog.value.any { it.direction == WireDirection.BLOCKED })
            }

            // Armed RZ012 MUST capture SID309 injector codes (2701-2704) then reset 24FB -> 8000
            val armed = gate.arm(120)
            val exec = clipEngine.executeCommand(sidModule, rz012, armed.armToken)
            assertTrue(exec.success)
            assertNotNull(exec.backupSnapshot)
            val backupPayload = backupEngine.parsePayload(exec.backupSnapshot!!)
            assertEquals(4, backupPayload.injectorCodesAscii.size)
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

            // Verify automatic RO vs WRITE-ENABLED screen tagging
            val sidEcu = ddtEngine.listEcus("SID309").first()
            val fapRo = sidEcu.screens.first { it.name == "[FAP] Fap state" }
            val fapRw = sidEcu.screens.first { it.name == "[FAP] Regeneration FAP" }
            assertTrue(fapRo.readOnly)
            assertFalse(fapRw.readOnly)

            // Read screen, build dry-run write (640.0 °C -> 650.0 °C), execute armed, verify diff, then rollback
            val fields = ddtEngine.readScreen(sidEcu, fapRw)
            val setpointField = fields.first { it.spec.did == "2432" }
            assertEquals(640.0, setpointField.numericValue, 0.01)

            val dryRun = ddtEngine.buildWriteDryRun(sidEcu, fapRw, setpointField, 650.0)
            assertEquals("2E2432240E", dryRun.writeCommandHex) // (650*10 + 2730) = 9230 = 0x240E

            val armed = gate.arm(120)
            val writeRes = ddtEngine.executeArmedWrite(sidEcu, fapRw, dryRun, armed.armToken)
            assertEquals("240E", replay.readRawDidHex("2432"))
            assertEquals(1, writeRes.diffEntries.size)

            // Rollback restores original 640.0 °C (23AA)
            val rolledBack = ddtEngine.rollbackSnapshot(writeRes.snapshot, armed.armToken)
            assertTrue(rolledBack.isNotEmpty())
            assertEquals("23AA", replay.readRawDidHex("2432"))

            // ScenarioEngine blocks when disarmed and completes when armed
            gate.disarm()
            scenarioEngine.startScenario("sc_dp_adapt")
            assertTrue(scenarioEngine.state.value.awaitingChoice.isNotEmpty())
            scenarioEngine.submitChoice("EXECUTE", armToken = null)
            assertTrue(scenarioEngine.state.value.lines.any { it.text.contains("SAFETYGATE BLOCKED") })

            val rearmed = gate.arm(120)
            scenarioEngine.submitChoice("EXECUTE", armToken = rearmed.armToken)
            assertTrue(scenarioEngine.state.value.completed)
        } finally {
            scope.cancel()
        }
    }

    // ---- Hardening Pass: Verified SID309 Enums (222056 Combustion Mode & 2225A2 Start Reason) ----

    @Test
    fun verifiedSid309Enums_combustionMode_activeRegen_andRegenStartReason() = runBlocking {
        val expectedModes = mapOf(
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

        // Active regen triggers strictly on mode 2, mode 3, or postInjectionMg > 1.0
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

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = ElmWorker(scope = scope)
            val replay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
            worker.connect(replay)
            val telemetry = TelemetryEngine(worker = worker, scope = scope)

            // Replay regen simulation emits mode 3 (DPF Regen)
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
        } finally {
            scope.cancel()
        }
    }

    // ---- Hardening Pass: REPLAY_ONLY Guard on Live Transports ----

    @Test
    fun replayOnlyGuard_refusesUnverifiedWritesOnLiveTransport_whileAllowingReadsAndArmedDtcClears() = runBlocking {
        val backingReplay = ReplayTransport(enableDynamicDrift = false).apply { deterministicFixtureMode = true }
        val transmittedFrames = mutableListOf<String>()

        // Simulates a live TCP/BLE/Classic BT transport (isLiveTransport = true)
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
            assertTrue(worker.connectionState.value.isLiveTransport)

            val store = InMemoryBackupSnapshotStore()
            val backupEngine = BackupEngine(worker, store)
            val clipEngine = ClipEngine(worker, backupEngine)
            val ddtEngine = DdtEngine(worker, backupEngine)
            val scenarioEngine = ScenarioEngine(worker, backupEngine)

            // 1. Live 1902FF multi-module scan MUST still succeed
            val scanBefore = clipEngine.scanAllModules()
            val mod4wdBefore = scanBefore.first { it.spec.addressHex == "1E" }
            assertEquals("P181B", mod4wdBefore.dtcs.first().code)

            // Arm SafetyGate — REPLAY_ONLY commands must STILL be hard-blocked on live transport!
            val armed = gate.arm(180)
            transmittedFrames.clear()

            // 2. Direct ElmWorker guard rejects verifiedForLive = false
            try {
                worker.sendRaw(
                    command = "31010402",
                    target = ElmWorker.EcuTarget("7E0", "7E8"),
                    armToken = armed.armToken,
                    verifiedForLive = false
                )
                fail("Expected ReplayOnlyCommandException for unverified live command")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse("31010402 must never reach live transport", "31010402" in transmittedFrames)
                assertTrue(worker.wireLog.value.any { it.direction == WireDirection.BLOCKED && it.response == "BLOCKED_REPLAY_ONLY" })
            }

            // 3. ClipEngine refuses RZ012 (31010402), AC014 (2F041003FF), and VP010 (2701..2704) on live transport
            val sidModule = clipEngine.getModule("7A")!!
            val sidCommands = clipEngine.getCommandsForModule("7A")
            listOf("RZ012", "AC014", "VP010").forEach { cmdId ->
                val spec = sidCommands.first { it.id == cmdId }
                assertFalse("$cmdId must be tagged verifiedForLive=false", spec.verifiedForLive)
                try {
                    clipEngine.executeCommand(sidModule, spec, armed.armToken)
                    fail("$cmdId must be refused on live transport")
                } catch (_: ReplayOnlyCommandException) {
                    // expected
                }
            }
            assertFalse("31010402" in transmittedFrames)
            assertFalse("2F041003FF" in transmittedFrames)
            assertFalse("222701" in transmittedFrames)

            // 4. BackupEngine refuses unverified SID309 2701-2704 backup on live transport
            try {
                backupEngine.snapshotTarget("SID309", ElmWorker.EcuTarget("7E0", "7E8"), "Live backup test")
                fail("Unverified 2701-2704 injector backup must be refused on live transport")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse("222701" in transmittedFrames)
            }

            // 5. DdtEngine refuses built-in writable DID (2432) on live transport
            val sidEcu = ddtEngine.listEcus("SID309").first()
            val fapRw = sidEcu.screens.first { it.name == "[FAP] Regeneration FAP" }
            val fields = ddtEngine.readScreen(sidEcu, fapRw)
            val setpointField = fields.first { it.spec.did == "2432" }
            assertFalse(setpointField.spec.verifiedForLive)
            val dryRun = ddtEngine.buildWriteDryRun(sidEcu, fapRw, setpointField, 650.0)
            try {
                ddtEngine.executeArmedWrite(sidEcu, fapRw, dryRun, armed.armToken)
                fail("Built-in DDT write 2432 must be refused on live transport")
            } catch (_: ReplayOnlyCommandException) {
                assertFalse(transmittedFrames.any { it.startsWith("2E2432") })
            }

            // 6. ScenarioEngine refuses unverified SC012 (sc_dp_adapt) on live transport even when armed
            scenarioEngine.startScenario("sc_dp_adapt")
            scenarioEngine.submitChoice("EXECUTE", armToken = armed.armToken)
            assertTrue(scenarioEngine.state.value.lines.any { it.text.contains("REPLAY_ONLY BLOCKED") })
            assertFalse("31010205" in transmittedFrames)

            // 7. Armed per-module 14FFFFFF DTC clear (EXT_CLR_1E) MUST be allowed live!
            val mod4wd = clipEngine.getModule("1E")!!
            val clr4wd = clipEngine.getCommandsForModule("1E").first { it.id == "EXT_CLR_1E" }
            assertTrue(clr4wd.verifiedForLive)
            val clrRes = clipEngine.executeCommand(mod4wd, clr4wd, armed.armToken)
            assertTrue(clrRes.success)
            assertTrue("14FFFFFF" in transmittedFrames)

            // Verify P181B was cleared via 1902FF live read
            val scanAfter = clipEngine.scanAllModules()
            assertTrue(scanAfter.first { it.spec.addressHex == "1E" }.dtcs.isEmpty())

            // 8. Verified SC018 (sc_4wd_check) succeeds on live transport when armed
            scenarioEngine.startScenario("sc_4wd_check")
            scenarioEngine.submitChoice("EXECUTE", armToken = armed.armToken)
            assertTrue(scenarioEngine.state.value.completed)
        } finally {
            scope.cancel()
        }
    }
}

