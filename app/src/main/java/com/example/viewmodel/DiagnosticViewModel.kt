package com.example.viewmodel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.BackupSnapshotEntity
import com.example.data.DiagnosticDatabase
import com.example.data.DiagnosticRepository
import com.example.data.DrivingLogSessionEntity
import com.example.data.DtcScanRecordEntity
import com.example.engines.BackupEngine
import com.example.engines.ClipCommandSpec
import com.example.engines.ClipDryRunPreview
import com.example.engines.ClipEngine
import com.example.engines.ClipExecutionResult
import com.example.engines.DdtDiffEntry
import com.example.engines.DdtEcuSpec
import com.example.engines.DdtEngine
import com.example.engines.DdtScreenSpec
import com.example.engines.DdtWriteDryRun
import com.example.engines.DecodedDdtField
import com.example.engines.ScenarioConsoleState
import com.example.engines.ScenarioEngine
import com.example.engines.ScenarioSpec
import com.example.engines.ScannedModuleResult
import com.example.engines.TelemetryEngine
import com.example.engines.TelemetryState
import com.example.engines.VehicleModuleSpec
import com.example.engines.BackupPayload
import com.example.transport.BleDeviceInfo
import com.example.transport.BleTransport
import com.example.transport.BluetoothClassicTransport
import com.example.transport.ConnectionState
import com.example.transport.ElmWorker
import com.example.transport.LastAdapterConfig
import com.example.transport.PairedBtDeviceInfo
import com.example.transport.ReadOnlyViolationException
import com.example.transport.ReplayOnlyCommandException
import com.example.transport.ReplayTransport
import com.example.transport.SafetyGate
import com.example.transport.SafetyState
import com.example.transport.TcpTransport
import com.example.transport.WireEvent
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ModulesUiState(
    val isScanning: Boolean = false,
    val scanFittedOnly: Boolean = true,
    val scannedModules: List<ScannedModuleResult> = emptyList(),
    val selectedModuleAddr: String = "7A",
    val activeDryRun: ClipDryRunPreview? = null,
    val isExecutingCommand: Boolean = false,
    val lastExecutionResult: ClipExecutionResult? = null
)

data class DdtUiState(
    val ecus: List<DdtEcuSpec> = emptyList(),
    val ecuFilter: String = "",
    val selectedEcuFile: String = "",
    val selectedScreenId: String = "",
    val isReadingScreen: Boolean = false,
    val decodedFields: List<DecodedDdtField> = emptyList(),
    val activeWriteDryRun: DdtWriteDryRun? = null,
    val lastDiffEntries: List<DdtDiffEntry> = emptyList(),
    val lastDiffTitle: String = "",
    val isWritingOrRollingBack: Boolean = false,
    val isImportingZip: Boolean = false,
    val importProgressText: String = "",
    val importProgressFraction: Float? = null,
    val isBackingUpSid309: Boolean = false
)

class DiagnosticViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val prefsJson = Json { ignoreUnknownKeys = true }

    private val database = DiagnosticDatabase.getInstance(application)
    private val repository = DiagnosticRepository(database)

    val safetyGate = SafetyGate()
    val worker = ElmWorker(safetyGate = safetyGate, scope = viewModelScope)
    val backupEngine = BackupEngine(worker = worker, store = repository.backupStore)
    private val vehicleProfile = com.example.engines.VehicleProfileLoader.loadFromAssets(application)
    private val ddtCacheDir = File(application.filesDir, "ddt_cache")
    val ddtEngine = DdtEngine(worker = worker, backupEngine = backupEngine, cacheDir = ddtCacheDir)
    val clipEngine = ClipEngine(worker = worker, backupEngine = backupEngine, profileProvider = { vehicleProfile })
    val scenarioEngine = ScenarioEngine(worker = worker, backupEngine = backupEngine)

    private val logsDir = File(application.filesDir, "driving_logs")
    val telemetryEngine = TelemetryEngine(
        worker = worker,
        logsDir = logsDir,
        scope = viewModelScope,
        onSessionSaved = { startMs, endMs, preset, rows, path, maxSoot, maxEgt, regen ->
            repository.saveDrivingSession(
                DrivingLogSessionEntity(
                    startedAtMs = startMs,
                    endedAtMs = endMs,
                    presetName = preset,
                    rowCount = rows,
                    filePath = path,
                    maxSootG = maxSoot,
                    maxEgtPreDpfC = maxEgt,
                    activeRegenDetected = regen
                )
            )
        }
    )

    val connectionState: StateFlow<ConnectionState> = worker.connectionState
    val safetyState: StateFlow<SafetyState> = safetyGate.state
    val wireLog: StateFlow<List<WireEvent>> = worker.wireLog
    val telemetryState: StateFlow<TelemetryState> = telemetryEngine.state
    val scenarioState: StateFlow<ScenarioConsoleState> = scenarioEngine.state

    val backups: StateFlow<List<BackupSnapshotEntity>> = repository.backups
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val drivingSessions: StateFlow<List<DrivingLogSessionEntity>> = repository.drivingSessions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val dtcHistory: StateFlow<List<DtcScanRecordEntity>> = repository.dtcHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _modulesState = MutableStateFlow(ModulesUiState())
    val modulesState: StateFlow<ModulesUiState> = _modulesState.asStateFlow()

    private val _ddtState = MutableStateFlow(DdtUiState())
    val ddtState: StateFlow<DdtUiState> = _ddtState.asStateFlow()

    private val _bleDevices = MutableStateFlow<List<BleDeviceInfo>>(emptyList())
    val bleDevices: StateFlow<List<BleDeviceInfo>> = _bleDevices.asStateFlow()

    private val _pairedBtDevices = MutableStateFlow<List<PairedBtDeviceInfo>>(emptyList())
    val pairedBtDevices: StateFlow<List<PairedBtDeviceInfo>> = _pairedBtDevices.asStateFlow()

    private val _isBleScanning = MutableStateFlow(false)
    val isBleScanning: StateFlow<Boolean> = _isBleScanning.asStateFlow()

    private val _keepScreenOn = MutableStateFlow(prefs.getBoolean(KEY_KEEP_SCREEN_ON, false))
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn.asStateFlow()

    private val _regenAlertMuted = MutableStateFlow(prefs.getBoolean(KEY_REGEN_ALERT_MUTED, false))
    val regenAlertMuted: StateFlow<Boolean> = _regenAlertMuted.asStateFlow()

    private val _lastAdapter = MutableStateFlow(loadSavedLastAdapter())
    val lastAdapter: StateFlow<LastAdapterConfig?> = _lastAdapter.asStateFlow()

    private val _selectedBackupForInspect = MutableStateFlow<BackupSnapshotEntity?>(null)
    val selectedBackupForInspect: StateFlow<BackupSnapshotEntity?> = _selectedBackupForInspect.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private var activeBleScanCallback: ScanCallback? = null

    init {
        // Initialize DDT screen list from verified built-in SID309 / N_H60A schemas
        val initialEcus = ddtEngine.listEcus()
        val firstEcu = initialEcus.firstOrNull()
        val firstScreen = firstEcu?.screens?.firstOrNull()
        _ddtState.value = DdtUiState(
            ecus = initialEcus,
            selectedEcuFile = firstEcu?.fileName.orEmpty(),
            selectedScreenId = firstScreen?.id.orEmpty()
        )

        // Load cached V5ecu.zip ECUs from context.filesDir/ddt_cache/ in background
        viewModelScope.launch(Dispatchers.IO) {
            val cached = runCatching { ddtEngine.loadCachedEcus() }.getOrDefault(0)
            if (cached > 0) {
                val refreshed = ddtEngine.listEcus(_ddtState.value.ecuFilter)
                _ddtState.value = _ddtState.value.copy(ecus = refreshed)
            }
        }

        // Load bundled Torque CSV driving preset from assets
        loadBundledPreset("navara_d23_sid309_driving_v2.csv")

        // 1 Hz SafetyGate TTL countdown ticker
        viewModelScope.launch {
            while (isActive) {
                safetyGate.tick()
                delay(1000L)
            }
        }

        // Boot straight into Offline Replay (READ_ONLY) and start live telemetry + initial reads
        viewModelScope.launch {
            runCatching {
                worker.connect(ReplayTransport("replay://default"))
                telemetryEngine.startPolling()
                telemetryEngine.readDpfForensicsSnapshot()
                if (firstEcu != null && firstScreen != null) {
                    readDdtScreen(firstEcu, firstScreen)
                }
            }
        }
    }

    private fun loadSavedLastAdapter(): LastAdapterConfig? {
        val raw = prefs.getString(KEY_LAST_ADAPTER, null) ?: return null
        return runCatching { prefsJson.decodeFromString<LastAdapterConfig>(raw) }.getOrNull()
    }

    private fun saveLastAdapter(config: LastAdapterConfig) {
        _lastAdapter.value = config
        runCatching {
            prefs.edit().putString(KEY_LAST_ADAPTER, prefsJson.encodeToString(config)).apply()
        }
    }

    fun toggleKeepScreenOn() {
        val next = !_keepScreenOn.value
        _keepScreenOn.value = next
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, next).apply()
        postMessage(if (next) "Keep Screen On enabled for driving logs" else "Keep Screen On disabled")
    }

    fun toggleRegenAlertMuted() {
        val next = !_regenAlertMuted.value
        _regenAlertMuted.value = next
        prefs.edit().putBoolean(KEY_REGEN_ALERT_MUTED, next).apply()
        postMessage(if (next) "Active DPF regen chime & vibration muted" else "Active DPF regen chime & vibration enabled")
    }

    fun reconnectLastAdapter() {
        val saved = _lastAdapter.value
        if (saved == null) {
            postMessage("No previous adapter saved yet.")
            return
        }
        when (saved.type) {
            "BT_CLASSIC" -> connectBluetoothClassic(saved.addressOrHost, saved.name)
            "BLE" -> connectBle(saved.addressOrHost, saved.name)
            "TCP" -> connectTcp(saved.addressOrHost, saved.port)
            else -> postMessage("Unsupported saved adapter type: ${saved.type}")
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    private fun postMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    // ---- Connection & SafetyGate ----

    /**
     * Clears transient Replay/live session state (telemetry, DPF 10-regen history, module scan
     * results, and decoded DDT fields) across transport switches or disconnects so simulated data
     * never leaks into a live session.
     */
    private fun resetTransientTransportState() {
        telemetryEngine.resetSessionState()
        _modulesState.value = _modulesState.value.copy(
            scannedModules = emptyList(),
            activeDryRun = null,
            lastExecutionResult = null
        )
        _ddtState.value = _ddtState.value.copy(
            decodedFields = emptyList(),
            activeWriteDryRun = null,
            lastDiffEntries = emptyList(),
            lastDiffTitle = ""
        )
    }

    fun connectReplay() {
        viewModelScope.launch {
            resetTransientTransportState()
            runCatching {
                worker.connect(ReplayTransport("replay://default"))
                telemetryEngine.startPolling()
                postMessage("Connected to Offline Replay (READ_ONLY locked)")
            }.onFailure { postMessage("Replay connect error: ${it.message}") }
        }
    }

    fun connectTcp(host: String, port: Int) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            postMessage("Enter a valid TCP bridge host IP")
            return
        }
        viewModelScope.launch {
            resetTransientTransportState()
            runCatching {
                worker.connect(TcpTransport(cleanHost, port))
                saveLastAdapter(LastAdapterConfig("TCP", "TCP $cleanHost:$port", cleanHost, port))
                telemetryEngine.startPolling()
                postMessage("Connected TCP Bridge $cleanHost:$port (READ_ONLY)")
            }.onFailure {
                postMessage("TCP Bridge failed: ${it.message}")
            }
        }
    }

    fun connectBle(address: String, name: String) {
        stopBleScan()
        viewModelScope.launch {
            resetTransientTransportState()
            runCatching {
                worker.connect(BleTransport(getApplication(), address, name))
                saveLastAdapter(LastAdapterConfig("BLE", name, address))
                telemetryEngine.startPolling()
                postMessage("Connected BLE $name (READ_ONLY)")
            }.onFailure {
                postMessage("BLE connect failed: ${it.message}")
            }
        }
    }

    fun connectBluetoothClassic(address: String, name: String) {
        stopBleScan()
        viewModelScope.launch {
            resetTransientTransportState()
            runCatching {
                worker.connect(BluetoothClassicTransport(getApplication(), address, name))
                saveLastAdapter(LastAdapterConfig("BT_CLASSIC", name, address))
                telemetryEngine.startPolling()
                postMessage("Connected BT Classic $name (READ_ONLY)")
            }.onFailure {
                postMessage("BT Classic connect failed: ${it.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshPairedBluetoothDevices() {
        val ctx = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                postMessage("Grant Bluetooth Connect permission to list paired adapters.")
                return
            }
        }
        val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _pairedBtDevices.value = emptyList()
            postMessage("Bluetooth adapter unavailable or disabled.")
            return
        }
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrElse {
            postMessage("Unable to read paired Bluetooth devices: ${it.message}")
            emptySet()
        }
        val sorted = bonded.map { dev ->
            PairedBtDeviceInfo(
                name = dev.name?.takeIf { it.isNotBlank() } ?: "Bluetooth Device",
                address = dev.address
            )
        }.sortedWith(
            compareByDescending<PairedBtDeviceInfo> {
                it.name.contains("VEEPEAK", ignoreCase = true) ||
                    it.name.contains("OBD", ignoreCase = true) ||
                    it.name.contains("ELM", ignoreCase = true)
            }.thenBy { it.name.lowercase() }
        )
        _pairedBtDevices.value = sorted
        if (sorted.isEmpty()) {
            postMessage("No paired Classic Bluetooth devices found. Pair VEEPEAK in Android Bluetooth settings first.")
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            resetTransientTransportState()
            worker.disconnect("Operator disconnected")
            postMessage("Disconnected — SafetyGate relocked READ_ONLY")
        }
    }

    fun toggleSimulateActiveRegen() {
        val next = !connectionState.value.simulateActiveRegen
        worker.setSimulateActiveRegen(next)
        postMessage(
            if (next) "Active DPF Regen simulation enabled"
            else "Returned to normal driving simulation"
        )
    }

    fun armSafetyGate(ttlSec: Int) {
        val armed = safetyGate.arm(ttlSec)
        postMessage("SafetyGate ARMED for ${armed.totalTtlSec}s — writes unlocked")
    }

    fun disarmSafetyGate() {
        safetyGate.disarm("Operator manual disarm")
        postMessage("SafetyGate relocked to READ_ONLY")
    }

    @SuppressLint("MissingPermission")
    fun startBleScan() {
        val manager = getApplication<Application>().getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = manager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            postMessage("Bluetooth LE scanner unavailable on this device/emulator")
            return
        }
        stopBleScan()
        _bleDevices.value = emptyList()
        _isBleScanning.value = true

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = dev.name?.takeIf { it.isNotBlank() } ?: "BLE Device"
                val info = BleDeviceInfo(name = name, address = dev.address, rssi = result.rssi)
                val cur = _bleDevices.value
                if (cur.none { it.address == info.address }) {
                    _bleDevices.value = (cur + info).sortedByDescending {
                        it.name.contains("OBD", ignoreCase = true) ||
                            it.name.contains("VEEPEAK", ignoreCase = true) ||
                            it.name.contains("ELM", ignoreCase = true)
                    }
                }
            }
        }
        activeBleScanCallback = callback
        runCatching {
            scanner.startScan(callback)
            viewModelScope.launch {
                delay(10_000L)
                stopBleScan()
            }
        }.onFailure {
            _isBleScanning.value = false
            postMessage("BLE scan error: ${it.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan() {
        val manager = getApplication<Application>().getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = manager?.adapter?.bluetoothLeScanner
        activeBleScanCallback?.let { cb ->
            runCatching { scanner?.stopScan(cb) }
        }
        activeBleScanCallback = null
        _isBleScanning.value = false
    }

    // ---- Phase 2: Telemetry & DPF Forensics ----

    fun togglePolling() {
        if (telemetryState.value.isPolling) telemetryEngine.stopPolling()
        else telemetryEngine.startPolling()
    }

    fun toggleCsvRecording() {
        if (telemetryState.value.isRecordingCsv) {
            telemetryEngine.stopCsvRecording()
            postMessage("Driving CSV log saved (${telemetryState.value.recordedRowCount} rows)")
        } else {
            if (!telemetryState.value.isPolling) telemetryEngine.startPolling()
            telemetryEngine.startCsvRecording()
            postMessage("CSV driving recorder started")
        }
    }

    fun refreshDpfForensics() {
        viewModelScope.launch {
            runCatching {
                telemetryEngine.readDpfForensicsSnapshot()
                postMessage("DPF 10-regen EEPROM forensics updated")
            }.onFailure {
                postMessage("DPF forensics read failed: ${it.message}")
            }
        }
    }

    fun loadBundledPreset(assetFileName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val text = getApplication<Application>().assets
                    .open("presets/$assetFileName")
                    .bufferedReader()
                    .use { it.readText() }
                telemetryEngine.loadTorquePresetsFromCsv(assetFileName, text)
            }
        }
    }

    fun importTorqueCsv(fileName: String, inputStream: InputStream) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val text = inputStream.bufferedReader().use { it.readText() }
                val count = telemetryEngine.loadTorquePresetsFromCsv(fileName, text).size
                postMessage("Imported $count PIDs from $fileName")
            }.onFailure {
                postMessage("CSV import failed: ${it.message}")
            }
        }
    }

    fun buildExportCsvText(): String {
        val last = telemetryState.value.lastRecordedCsvContent
        if (last.isNotBlank()) return last
        // Fallback: export current live chart history buffer
        val rows = mutableListOf(TelemetryEngine.CSV_HEADER)
        telemetryState.value.chartHistory.forEach { s ->
            rows += "${s.timestampMs},${"%.2f".format(s.sootMassG)},${"%.1f".format(s.diffPressureHpa)}," +
                "${"%.1f".format(s.egtPreTurboC)},${"%.1f".format(s.egtPreCatC)},${"%.1f".format(s.egtPreDpfC)}," +
                "${"%.1f".format(s.egtPostDpfC)},${s.combustionModeCode},${"%.2f".format(s.postInjectionMg)}," +
                "${s.distanceSinceRegenKm},${"%.2f".format(s.oilDilutionPct)},${"%.1f".format(s.coolantTempC)}," +
                "${"%.0f".format(s.boostMbar)},${s.rpm},${s.speedKmh}"
        }
        return rows.joinToString("\n")
    }

    // ---- Phase 3: Multi-Module Scan, DTCs & CLIP Operations ----

    fun toggleScanFittedOnly() {
        _modulesState.value = _modulesState.value.copy(
            scanFittedOnly = !_modulesState.value.scanFittedOnly
        )
    }

    fun scanAllX60bModules() {
        val fittedOnly = _modulesState.value.scanFittedOnly
        viewModelScope.launch {
            val wasPolling = telemetryState.value.isPolling
            if (wasPolling) {
                telemetryEngine.stopPolling()
            }
            _modulesState.value = _modulesState.value.copy(isScanning = true, scannedModules = emptyList())
            try {
                runCatching {
                    val collected = mutableListOf<ScannedModuleResult>()
                    val all = clipEngine.scanAllModules(fittedOnly = fittedOnly) { modRes ->
                        collected.add(modRes)
                        _modulesState.value = _modulesState.value.copy(scannedModules = collected.toList())
                    }
                    val totalDtcs = all.sumOf { it.dtcs.size }
                    val responded = all.count { it.responded }
                    repository.saveDtcScan(
                        DtcScanRecordEntity(
                            scannedAtMs = System.currentTimeMillis(),
                            vehicleProject = if (fittedOnly) "X60B / N_H60A (Fitted)" else "X60B / N_H60A (All)",
                            modulesResponded = responded,
                            totalDtcs = totalDtcs,
                            summaryJson = all.joinToString("; ") { "${it.spec.code}:${it.dtcs.size}" }
                        )
                    )
                    postMessage("X60B scan complete: $responded/${all.size} modules online, $totalDtcs DTCs found")
                }.onFailure {
                    postMessage("Module scan failed: ${it.message}")
                }
            } finally {
                _modulesState.value = _modulesState.value.copy(isScanning = false)
                if (wasPolling && connectionState.value.connected) {
                    telemetryEngine.startPolling()
                }
            }
        }
    }

    fun selectModule(addrHex: String) {
        _modulesState.value = _modulesState.value.copy(selectedModuleAddr = addrHex)
    }

    fun openClipDryRun(module: VehicleModuleSpec, command: ClipCommandSpec) {
        val preview = clipEngine.buildDryRunPreview(module, command)
        _modulesState.value = _modulesState.value.copy(activeDryRun = preview)
    }

    fun dismissClipDryRun() {
        _modulesState.value = _modulesState.value.copy(activeDryRun = null)
    }

    fun executeClipDryRun() {
        val preview = _modulesState.value.activeDryRun ?: return
        viewModelScope.launch {
            _modulesState.value = _modulesState.value.copy(isExecutingCommand = true)
            try {
                val result = clipEngine.executeCommand(
                    module = preview.module,
                    command = preview.command,
                    armToken = safetyGate.state.value.armToken
                )
                _modulesState.value = _modulesState.value.copy(
                    activeDryRun = null,
                    isExecutingCommand = false,
                    lastExecutionResult = result
                )
                postMessage(result.summary)
                // Re-scan if a DTC clear ran
                if (preview.command.hexSequence.any { it.startsWith("14") }) {
                    scanAllX60bModules()
                }
            } catch (replayOnly: ReplayOnlyCommandException) {
                _modulesState.value = _modulesState.value.copy(isExecutingCommand = false)
                postMessage("REPLAY_ONLY: Unverified command refused on live transport. Logged to Wire Audit.")
            } catch (blocked: ReadOnlyViolationException) {
                _modulesState.value = _modulesState.value.copy(isExecutingCommand = false)
                postMessage("BLOCKED (READ_ONLY): Arm SafetyGate first! Logged to Wire Audit.")
            } catch (e: Exception) {
                _modulesState.value = _modulesState.value.copy(isExecutingCommand = false)
                postMessage("Execution error: ${e.message}")
            }
        }
    }

    // ---- Phase 1 & 4: DDT Browser, V5ecu.zip Import, Diff & Rollback ----

    fun updateDdtFilter(query: String) {
        val filtered = ddtEngine.listEcus(query)
        _ddtState.value = _ddtState.value.copy(ecuFilter = query, ecus = filtered)
    }

    fun selectDdtEcu(ecu: DdtEcuSpec) {
        val firstScreen = ecu.screens.firstOrNull()
        _ddtState.value = _ddtState.value.copy(
            selectedEcuFile = ecu.fileName,
            selectedScreenId = firstScreen?.id.orEmpty(),
            decodedFields = emptyList()
        )
        if (firstScreen != null) {
            readDdtScreen(ecu, firstScreen)
        }
    }

    fun selectDdtScreen(ecu: DdtEcuSpec, screen: DdtScreenSpec) {
        _ddtState.value = _ddtState.value.copy(selectedScreenId = screen.id)
        readDdtScreen(ecu, screen)
    }

    fun readDdtScreen(ecu: DdtEcuSpec, screen: DdtScreenSpec) {
        viewModelScope.launch {
            _ddtState.value = _ddtState.value.copy(isReadingScreen = true)
            runCatching {
                val fields = ddtEngine.readScreen(ecu, screen)
                _ddtState.value = _ddtState.value.copy(
                    decodedFields = fields,
                    isReadingScreen = false
                )
            }.onFailure {
                _ddtState.value = _ddtState.value.copy(isReadingScreen = false)
                postMessage("DDT read failed: ${it.message}")
            }
        }
    }

    fun importV5EcuZipFromUri(uri: Uri) {
        if (_ddtState.value.isImportingZip) return
        viewModelScope.launch {
            _ddtState.value = _ddtState.value.copy(
                isImportingZip = true,
                importProgressText = "Opening V5ecu.zip...",
                importProgressFraction = null
            )
            runCatching {
                val resolver = getApplication<Application>().contentResolver
                val count = withContext(Dispatchers.IO) {
                    ddtEngine.importV5EcuZip(
                        openStream = {
                            resolver.openInputStream(uri)
                                ?: throw IllegalStateException("Unable to open selected V5ecu.zip archive")
                        },
                        onProgress = { processed, total, status ->
                            val frac = if (total > 0) (processed.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                            _ddtState.value = _ddtState.value.copy(
                                importProgressText = status,
                                importProgressFraction = frac
                            )
                        }
                    )
                }
                val updated = ddtEngine.listEcus(_ddtState.value.ecuFilter)
                _ddtState.value = _ddtState.value.copy(
                    ecus = updated,
                    isImportingZip = false,
                    importProgressText = "",
                    importProgressFraction = null
                )
                postMessage(
                    if (count > 0) "Cached $count Navara/Alaskan (x60A/x60B) ECUs from V5ecu.zip"
                    else "No matching x60A/x60B DDT JSON files found in archive"
                )
            }.onFailure {
                _ddtState.value = _ddtState.value.copy(
                    isImportingZip = false,
                    importProgressText = "",
                    importProgressFraction = null
                )
                postMessage("V5ecu.zip import failed: ${it.message}")
            }
        }
    }

    fun captureLiveSid309InjectorBackup() {
        if (_ddtState.value.isBackingUpSid309) return
        viewModelScope.launch {
            _ddtState.value = _ddtState.value.copy(isBackingUpSid309 = true)
            runCatching {
                val snap = backupEngine.snapshotTarget(
                    ecuName = "SID309",
                    target = ElmWorker.EcuTarget("7E0", "7E8", flowControl = true),
                    reason = "Manual READ_ONLY SID309 Injector Backup",
                    allowPartial = true
                )
                val payload = backupEngine.parsePayload(snap)
                if (payload.isPartial) {
                    postMessage(
                        "PARTIAL SID309 Backup #${snap.id} saved (${snap.didCount} DIDs; missing ${payload.missingDids.size}: ${payload.missingDids.joinToString()})"
                    )
                } else {
                    postMessage("SID309 Injector Backup #${snap.id} saved (${snap.didCount} DIDs incl. all 12 I2C/CKS/ICVA)")
                }
            }.onFailure {
                postMessage("SID309 injector backup failed: ${it.message}")
            }
            _ddtState.value = _ddtState.value.copy(isBackingUpSid309 = false)
        }
    }

    fun openBackupInspector(entity: BackupSnapshotEntity) {
        _selectedBackupForInspect.value = entity
    }

    fun dismissBackupInspector() {
        _selectedBackupForInspect.value = null
    }

    fun parseBackupPayload(entity: BackupSnapshotEntity): BackupPayload =
        backupEngine.parsePayload(entity)

    fun buildBackupJsonExport(entity: BackupSnapshotEntity): String =
        backupEngine.formatSnapshotJson(entity)

    fun buildBackupTextExport(entity: BackupSnapshotEntity): String =
        backupEngine.formatSnapshotPlainText(entity)

    fun stageDdtWriteDryRun(
        ecu: DdtEcuSpec,
        screen: DdtScreenSpec,
        field: DecodedDdtField,
        newNumericValue: Double
    ) {
        val dryRun = ddtEngine.buildWriteDryRun(ecu, screen, field, newNumericValue)
        _ddtState.value = _ddtState.value.copy(activeWriteDryRun = dryRun)
    }

    fun dismissDdtWriteDryRun() {
        _ddtState.value = _ddtState.value.copy(activeWriteDryRun = null)
    }

    fun executeDdtWrite() {
        val state = _ddtState.value
        val dryRun = state.activeWriteDryRun ?: return
        val ecu = ddtEngine.getEcu(state.selectedEcuFile) ?: return
        val screen = ecu.screens.firstOrNull { it.id == state.selectedScreenId } ?: return

        viewModelScope.launch {
            _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = true)
            try {
                val armToken = safetyGate.state.value.armToken
                if (dryRun.verifiedForLive || !worker.isLiveTransport) {
                    // Ensure SafetyGate validates write first (triggers BLOCKED wire log if locked)
                    try {
                        safetyGate.validate(dryRun.writeCommandHex, armToken)
                    } catch (e: ReadOnlyViolationException) {
                        worker.sendRaw(
                            command = dryRun.writeCommandHex,
                            target = ElmWorker.EcuTarget(ecu.txHeader, ecu.rxFilter),
                            priority = ElmWorker.Priority.HIGH,
                            armToken = armToken,
                            verifiedForLive = dryRun.verifiedForLive
                        )
                        throw e
                    }
                }

                val res = ddtEngine.executeArmedWrite(ecu, screen, dryRun, armToken)
                val refreshed = ddtEngine.readScreen(ecu, screen)
                _ddtState.value = _ddtState.value.copy(
                    activeWriteDryRun = null,
                    isWritingOrRollingBack = false,
                    decodedFields = refreshed,
                    lastDiffEntries = res.diffEntries,
                    lastDiffTitle = "Write Verified (Rollback Snapshot #${res.snapshot.id} saved)"
                )
                postMessage("DDT write verified. Rollback snapshot #${res.snapshot.id} saved.")
            } catch (replayOnly: ReplayOnlyCommandException) {
                _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = false)
                postMessage("REPLAY_ONLY: Unverified DDT write refused on live transport. Logged to Wire Audit.")
            } catch (blocked: ReadOnlyViolationException) {
                _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = false)
                postMessage("BLOCKED (READ_ONLY): Arm SafetyGate before writing DDT values.")
            } catch (e: Exception) {
                _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = false)
                postMessage("DDT write failed: ${e.message}")
            }
        }
    }

    fun rollbackFromSnapshot(snapshot: BackupSnapshotEntity) {
        viewModelScope.launch {
            _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = true)
            try {
                val restored = ddtEngine.rollbackSnapshot(snapshot, safetyGate.state.value.armToken)
                val ecu = ddtEngine.getEcu(_ddtState.value.selectedEcuFile)
                val screen = ecu?.screens?.firstOrNull { it.id == _ddtState.value.selectedScreenId }
                val refreshed = if (ecu != null && screen != null) ddtEngine.readScreen(ecu, screen) else _ddtState.value.decodedFields
                _ddtState.value = _ddtState.value.copy(
                    isWritingOrRollingBack = false,
                    decodedFields = refreshed,
                    lastDiffEntries = restored,
                    lastDiffTitle = "Rolled back from Snapshot #${snapshot.id}"
                )
                postMessage(
                    if (restored.isNotEmpty()) "Rollback complete (${restored.size} DIDs restored)"
                    else "ECU already matches snapshot #${snapshot.id}"
                )
            } catch (replayOnly: ReplayOnlyCommandException) {
                _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = false)
                postMessage("REPLAY_ONLY: Unverified rollback DID refused on live transport. Logged to Wire Audit.")
            } catch (blocked: ReadOnlyViolationException) {
                _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = false)
                postMessage("BLOCKED (READ_ONLY): Arm SafetyGate to execute rollback.")
            } catch (e: Exception) {
                _ddtState.value = _ddtState.value.copy(isWritingOrRollingBack = false)
                postMessage("Rollback error: ${e.message}")
            }
        }
    }

    // ---- Phase 4: Interactive Scenarios & Wire Audit ----

    fun availableScenarios(): List<ScenarioSpec> = scenarioEngine.availableScenarios

    fun startScenario(scenarioId: String) {
        viewModelScope.launch {
            scenarioEngine.startScenario(scenarioId)
        }
    }

    fun submitScenarioChoice(choiceId: String) {
        viewModelScope.launch {
            scenarioEngine.submitChoice(choiceId, safetyGate.state.value.armToken)
        }
    }

    fun sendRawTerminalCommand(rawInput: String, txHeader: String? = null, rxFilter: String? = null) {
        val clean = rawInput.trim()
        if (clean.isEmpty()) return
        val target = if (!txHeader.isNullOrBlank() && !rxFilter.isNullOrBlank()) {
            ElmWorker.EcuTarget(txHeader.trim().uppercase(), rxFilter.trim().uppercase(), flowControl = true)
        } else {
            null
        }
        viewModelScope.launch {
            scenarioEngine.executeRawTerminalCommand(
                rawInput = clean,
                target = target,
                armToken = safetyGate.state.value.armToken
            )
        }
    }

    fun clearWireLog() {
        worker.clearWireLog()
    }

    fun buildWireLogExportText(): String {
        val header = "id,timestamp_ms,dir,header,command,response,latency_ms,note"
        val rows = wireLog.value.map { e ->
            "${e.id},${e.timestampMs},${e.direction},${e.header},${e.command},\"${e.response.replace("\"", "'")}\",${e.latencyMs},\"${e.note}\""
        }
        return (listOf(header) + rows).joinToString("\n")
    }

    fun buildWireLogPlainText(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val header = buildString {
            appendLine("# Navara D23 / SID309 Unified Diagnostic Suite — ELM327 Wire Audit Log")
            appendLine("# Transport: ${connectionState.value.transportLabel} (${if (connectionState.value.isLiveTransport) "LIVE" else "REPLAY"})")
            appendLine("# SafetyGate: ${safetyState.value.mode}")
            appendLine("# Entries: ${wireLog.value.size}")
            appendLine()
        }
        val lines = wireLog.value.map { e ->
            val ts = fmt.format(Date(e.timestampMs))
            val notePart = if (e.note.isNotBlank()) "  // ${e.note}" else ""
            "[$ts] %-7s HDR=%-4s TX=%-18s RX=%s (%dms)%s".format(
                e.direction.name,
                e.header,
                e.command,
                e.response,
                e.latencyMs,
                notePart
            )
        }
        return header + lines.joinToString("\n")
    }

    override fun onCleared() {
        stopBleScan()
        telemetryEngine.stopPolling()
        super.onCleared()
    }

    companion object {
        private const val PREFS_NAME = "navara_diag_prefs"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_REGEN_ALERT_MUTED = "regen_alert_muted"
        private const val KEY_LAST_ADAPTER = "last_adapter_json"
    }
}
