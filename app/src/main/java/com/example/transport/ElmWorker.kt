package com.example.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicLong

/**
 * Single serialized ELM327 bus worker owning the active transport, CAN header/ISO-TP state cache,
 * two-tier priority queue (HIGH = interactive/armed/scans/DDT, LOW = periodic telemetry),
 * SafetyGate enforcement, watchdog relock, and real-time wire audit stream.
 */
class ElmWorker(
    val safetyGate: SafetyGate = SafetyGate(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxWireEvents: Int = DEFAULT_MAX_WIRE_EVENTS
) {
    companion object {
        const val DEFAULT_MAX_WIRE_EVENTS = 2000
    }
    enum class Priority {
        HIGH, // Priority 0: Armed writes, on-demand DDT reads, DTC scans, scenarios
        LOW   // Priority 1: Background telemetry loop
    }

    data class EcuTarget(
        val txHeader: String = "7E0",
        val rxFilter: String = "7E8",
        val flowControl: Boolean = true
    )

    private sealed interface WorkerJob {
        data class Connect(
            val transport: ElmTransport,
            val result: CompletableDeferred<ConnectionState>
        ) : WorkerJob

        data class Disconnect(
            val reason: String,
            val result: CompletableDeferred<Unit>
        ) : WorkerJob

        data class Execute(
            val command: String,
            val target: EcuTarget?,
            val armToken: String?,
            val timeoutMs: Long,
            val verifiedForLive: Boolean,
            val result: CompletableDeferred<String>
        ) : WorkerJob
    }

    private val highPriorityQueue = Channel<WorkerJob>(Channel.UNLIMITED)
    private val lowPriorityQueue = Channel<WorkerJob>(Channel.UNLIMITED)
    private val eventIdGen = AtomicLong(1L)

    @Volatile
    private var activeTransport: ElmTransport? = null
    private var cachedTxHeader: String? = null
    private var cachedRxFilter: String? = null
    private var cachedFlowControl: Boolean? = null
    private var consecutiveErrors: Int = 0

    val isLiveTransport: Boolean
        get() = activeTransport?.isLiveTransport == true

    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _wireLog = MutableStateFlow<List<WireEvent>>(emptyList())
    val wireLog: StateFlow<List<WireEvent>> = _wireLog.asStateFlow()

    init {
        startActorLoop()
    }

    private fun startActorLoop() {
        scope.launch {
            while (true) {
                // Always drain HIGH priority queue before accepting a LOW priority job
                val nextJob: WorkerJob = highPriorityQueue.tryReceive().getOrNull()
                    ?: select {
                        highPriorityQueue.onReceive { it }
                        lowPriorityQueue.onReceive { it }
                    }
                processJob(nextJob)
            }
        }
    }

    suspend fun connect(transport: ElmTransport): ConnectionState {
        val deferred = CompletableDeferred<ConnectionState>()
        highPriorityQueue.send(WorkerJob.Connect(transport, deferred))
        return deferred.await()
    }

    suspend fun disconnect(reason: String = "User disconnect") {
        val deferred = CompletableDeferred<Unit>()
        highPriorityQueue.send(WorkerJob.Disconnect(reason, deferred))
        deferred.await()
    }

    suspend fun sendRaw(
        command: String,
        target: EcuTarget? = null,
        priority: Priority = Priority.HIGH,
        armToken: String? = null,
        timeoutMs: Long = 3000L,
        verifiedForLive: Boolean = false
    ): String {
        val deferred = CompletableDeferred<String>()
        val job = WorkerJob.Execute(command, target, armToken, timeoutMs, verifiedForLive, deferred)
        if (priority == Priority.HIGH) {
            highPriorityQueue.send(job)
        } else {
            lowPriorityQueue.send(job)
        }
        return deferred.await()
    }

    suspend fun sendUds(
        command: String,
        target: EcuTarget = EcuTarget("7E0", "7E8", true),
        expectedPrefix: String? = null,
        priority: Priority = Priority.HIGH,
        armToken: String? = null,
        timeoutMs: Long = 3000L,
        verifiedForLive: Boolean = false
    ): IsoTpReassembler.ReassembledFrame {
        val raw = sendRaw(command, target, priority, armToken, timeoutMs, verifiedForLive)
        return IsoTpReassembler.reassemble(raw, expectedPrefix)
    }

    /**
     * Records a REPLAY_ONLY hard-block audit event when an engine refuses an unverified
     * write/reset/scenario on a live transport (TCP, BLE, Classic BT).
     */
    fun recordReplayOnlyBlock(header: String, command: String, reason: String) {
        recordWire(
            direction = WireDirection.BLOCKED,
            header = header,
            command = command,
            response = "BLOCKED_REPLAY_ONLY",
            latencyMs = 0L,
            note = reason
        )
    }

    fun setSimulateActiveRegen(enabled: Boolean) {
        val replay = activeTransport as? ReplayTransport ?: return
        replay.simulateActiveRegen = enabled
        _connectionState.value = _connectionState.value.copy(simulateActiveRegen = enabled)
        recordWire(
            WireDirection.SYS,
            cachedTxHeader ?: "7E0",
            "SIM_REGEN",
            if (enabled) "ACTIVE DPF REGEN SIMULATION ON" else "NORMAL DRIVING SIMULATION",
            0L,
            "ReplayTransport scenario updated"
        )
    }

    fun clearWireLog() {
        _wireLog.value = emptyList()
    }

    /**
     * Polls live ELM327 battery voltage via `ATRV` at LOW priority and updates [connectionState].
     * Called on the TelemetryEngine Slow Tier so voltage updates dynamically after engine start.
     */
    suspend fun refreshBatteryVoltage(): String? {
        val raw = runCatching {
            sendRaw("ATRV", target = null, priority = Priority.LOW, timeoutMs = 2000L)
        }.getOrNull() ?: return null
        val cleaned = raw
            .replace(">", "")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
        val match = Regex("""\d+(?:\.\d+)?V""", RegexOption.IGNORE_CASE).find(cleaned)
        val formatted = match?.value?.uppercase() ?: cleaned.takeIf { it.isNotEmpty() && !it.contains("ERR", true) }
        if (formatted != null) {
            _connectionState.value = _connectionState.value.copy(batteryVoltage = formatted)
        }
        return formatted
    }

    private suspend fun processJob(job: WorkerJob) {
        when (job) {
            is WorkerJob.Connect -> handleConnect(job)
            is WorkerJob.Disconnect -> handleDisconnect(job)
            is WorkerJob.Execute -> handleExecute(job)
        }
    }

    private suspend fun handleConnect(job: WorkerJob.Connect) {
        try {
            // Always relock SafetyGate on every connection lifecycle event
            safetyGate.disarm("Connection reset — READ_ONLY enforced")
            activeTransport?.disconnect()
            invalidateHeaderCache()

            job.transport.connect()
            activeTransport = job.transport
            consecutiveErrors = 0

            // Standard ELM327 initialization sequence
            val elmVersion = runDirectAt("ATZ")
                .replace(">", "")
                .replace("\r", " ")
                .trim()
                .ifEmpty { "ELM327 v1.5" }
            runDirectAt("ATE0")
            runDirectAt("ATL0")
            runDirectAt("ATS0")
            runDirectAt("ATH0")
            runDirectAt("ATSP6")
            runDirectAt("ATCAF1")
            val voltage = runDirectAt("ATRV")
                .replace(">", "")
                .replace("\r", "")
                .trim()
                .ifEmpty { "12.6V" }

            // Configure default SID309 headers + ISO-TP flow control
            ensureTarget(EcuTarget("7E0", "7E8", flowControl = true))

            val replayActive = (job.transport as? ReplayTransport)?.simulateActiveRegen == true
            val state = ConnectionState(
                connected = true,
                uri = job.transport.uri,
                transportLabel = job.transport.label,
                elmVersion = elmVersion,
                batteryVoltage = voltage,
                activeTxHeader = "7E0",
                activeRxFilter = "7E8",
                isLiveTransport = job.transport.isLiveTransport,
                simulateActiveRegen = replayActive,
                errorMessage = null
            )
            _connectionState.value = state
            recordWire(
                WireDirection.SYS,
                "7E0",
                "CONNECT",
                "${job.transport.uri} | $elmVersion | $voltage",
                0L,
                if (job.transport.isLiveTransport) "Connected LIVE in READ_ONLY mode (REPLAY_ONLY writes blocked)"
                else "Connected REPLAY in READ_ONLY mode"
            )
            job.result.complete(state)
        } catch (e: Exception) {
            safetyGate.disarm("Connect failure relock")
            activeTransport = null
            invalidateHeaderCache()
            val errState = _connectionState.value.copy(
                connected = false,
                isLiveTransport = false,
                errorMessage = e.message ?: "Connection failed"
            )
            _connectionState.value = errState
            recordWire(WireDirection.SYS, "---", "CONNECT_ERR", e.message ?: "Failed", 0L)
            job.result.completeExceptionally(e)
        }
    }

    private suspend fun handleDisconnect(job: WorkerJob.Disconnect) {
        runCatching { activeTransport?.disconnect() }
        activeTransport = null
        invalidateHeaderCache()
        safetyGate.disarm("Disconnected: ${job.reason}")
        _connectionState.value = _connectionState.value.copy(
            connected = false,
            isLiveTransport = false,
            errorMessage = if (job.reason.contains("watchdog", ignoreCase = true)) job.reason else null
        )
        recordWire(WireDirection.SYS, "---", "DISCONNECT", job.reason, 0L, "SafetyGate relocked")
        job.result.complete(Unit)
    }

    private suspend fun handleExecute(job: WorkerJob.Execute) {
        val normalized = SafetyGate.normalize(job.command)
        val headerLabel = job.target?.txHeader ?: cachedTxHeader ?: "7E0"
        val transport = activeTransport

        // 1. Hard SafetyGate validation BEFORE touching transport
        try {
            safetyGate.validate(normalized, job.armToken)
        } catch (violation: ReadOnlyViolationException) {
            recordWire(
                direction = WireDirection.BLOCKED,
                header = headerLabel,
                command = normalized,
                response = "BLOCKED_READ_ONLY",
                latencyMs = 0L,
                note = violation.message ?: "Blocked by SafetyGate"
            )
            job.result.completeExceptionally(violation)
            return
        }

        // 2. Fail-closed REPLAY_ONLY guard: on live transports, ANY non-read command requires
        //    an explicit verifiedForLive = true opt-in; read-only allowlisted frames are live-safe.
        val isReadOnlyCmd = safetyGate.isReadOnlyAllowed(normalized)
        if (!isReadOnlyCmd && !job.verifiedForLive && transport?.isLiveTransport == true) {
            val msg = "REPLAY_ONLY command '$normalized' refused on live transport (${transport.uri})"
            recordReplayOnlyBlock(headerLabel, normalized, msg)
            job.result.completeExceptionally(ReplayOnlyCommandException(normalized, msg))
            return
        }

        if (transport == null || !transport.isConnected) {
            val err = ElmTransportException("No active ELM327 transport connected")
            job.result.completeExceptionally(err)
            return
        }

        try {
            if (job.target != null) {
                ensureTarget(job.target)
            }
            val start = System.currentTimeMillis()
            recordWire(WireDirection.TX, headerLabel, normalized, "", 0L)
            val response = transport.sendCommand(normalized, job.timeoutMs)
            val elapsed = System.currentTimeMillis() - start

            val compactResp = response
                .replace(">", "")
                .replace("\r\n", " | ")
                .replace("\r", " | ")
                .replace("\n", " | ")
                .trim()
                .trim('|')
                .trim()

            recordWire(WireDirection.RX, headerLabel, normalized, compactResp, elapsed)
            consecutiveErrors = 0
            job.result.complete(response)
        } catch (e: Exception) {
            consecutiveErrors++
            val isTimeoutOnly = e is ElmCommandTimeoutException
            recordWire(
                direction = WireDirection.SYS,
                header = headerLabel,
                command = normalized,
                response = if (isTimeoutOnly) "TIMEOUT ($consecutiveErrors/5): ${e.message}" else "ERR: ${e.message}",
                latencyMs = 0L,
                note = if (isTimeoutOnly && consecutiveErrors < 5) "Non-fatal command timeout; link kept alive" else ""
            )
            // Watchdog: drop & relock immediately on fatal transport failure, or after 5 consecutive timeouts
            if (e is ElmTransportException || consecutiveErrors >= 5) {
                runCatching { activeTransport?.disconnect() }
                activeTransport = null
                invalidateHeaderCache()
                val relockReason = if (isTimeoutOnly) {
                    "Watchdog relock after $consecutiveErrors consecutive command timeouts"
                } else {
                    "Watchdog relock after transport error"
                }
                safetyGate.disarm(relockReason)
                _connectionState.value = _connectionState.value.copy(
                    connected = false,
                    isLiveTransport = false,
                    errorMessage = e.message ?: "Transport dropped — relocked READ_ONLY"
                )
            }
            job.result.completeExceptionally(e)
        }
    }

    private suspend fun ensureTarget(target: EcuTarget) {
        val tx = target.txHeader.uppercase()
        val rx = target.rxFilter.uppercase()
        if (cachedTxHeader == tx && cachedRxFilter == rx && cachedFlowControl == target.flowControl) {
            return
        }
        runDirectAt("ATSH$tx")
        runDirectAt("ATCRA$rx")
        if (target.flowControl) {
            // Explicit standard ELM327 ISO-TP flow control (no STN/MIC hacks)
            runDirectAt("ATFCSH$tx")
            runDirectAt("ATFCSD300000")
            runDirectAt("ATFCSM1")
        } else {
            runDirectAt("ATFCSM0")
        }
        cachedTxHeader = tx
        cachedRxFilter = rx
        cachedFlowControl = target.flowControl
        _connectionState.value = _connectionState.value.copy(
            activeTxHeader = tx,
            activeRxFilter = rx
        )
    }

    private suspend fun runDirectAt(cmd: String): String {
        safetyGate.validate(cmd)
        val transport = activeTransport ?: throw ElmTransportException("Transport disconnected")
        val start = System.currentTimeMillis()
        val resp = transport.sendCommand(cmd, 2500L)
        val elapsed = System.currentTimeMillis() - start
        val compact = resp.replace(">", "").replace("\r", " ").trim()
        recordWire(WireDirection.TX, cachedTxHeader ?: "ELM", cmd, compact, elapsed)
        return resp
    }

    private fun invalidateHeaderCache() {
        cachedTxHeader = null
        cachedRxFilter = null
        cachedFlowControl = null
    }

    private fun recordWire(
        direction: WireDirection,
        header: String,
        command: String,
        response: String,
        latencyMs: Long,
        note: String = ""
    ) {
        val event = WireEvent(
            id = eventIdGen.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            direction = direction,
            header = header,
            command = command,
            response = response,
            latencyMs = latencyMs,
            note = note
        )
        val current = _wireLog.value
        val next = if (current.size >= maxWireEvents) {
            current.drop(current.size - maxWireEvents + 1) + event
        } else {
            current + event
        }
        _wireLog.value = next
    }
}
