package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.BackupSnapshotEntity
import com.example.transport.WireDirection
import com.example.ui.components.AdapterConnectionDialog
import com.example.ui.components.LiveWireAuditSheet
import com.example.ui.components.SafetyGateArmDialog
import com.example.ui.components.TopTelemetryStatusBar
import com.example.ui.screens.CockpitScreen
import com.example.ui.screens.ConsoleScreen
import com.example.ui.screens.DdtScreen
import com.example.ui.screens.ModulesScreen
import com.example.ui.theme.NavaraDiagTheme
import com.example.viewmodel.DiagnosticViewModel
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable

@Serializable object CockpitRoute
@Serializable object ModulesRoute
@Serializable object DdtRoute
@Serializable object ConsoleRoute

private data class NavTabItem(
    val route: Any,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            NavaraDiagTheme {
                NavaraDiagApp()
            }
        }
    }
}

@Composable
fun NavaraDiagApp(viewModel: DiagnosticViewModel = viewModel()) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val safety by viewModel.safetyState.collectAsStateWithLifecycle()
    val wireLog by viewModel.wireLog.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetryState.collectAsStateWithLifecycle()
    val modulesState by viewModel.modulesState.collectAsStateWithLifecycle()
    val ddtState by viewModel.ddtState.collectAsStateWithLifecycle()
    val scenarioState by viewModel.scenarioState.collectAsStateWithLifecycle()
    val backups by viewModel.backups.collectAsStateWithLifecycle()
    val drivingSessions by viewModel.drivingSessions.collectAsStateWithLifecycle()
    val bleDevices by viewModel.bleDevices.collectAsStateWithLifecycle()
    val pairedBtDevices by viewModel.pairedBtDevices.collectAsStateWithLifecycle()
    val isBleScanning by viewModel.isBleScanning.collectAsStateWithLifecycle()
    val keepScreenOn by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val regenAlertMuted by viewModel.regenAlertMuted.collectAsStateWithLifecycle()
    val lastAdapter by viewModel.lastAdapter.collectAsStateWithLifecycle()
    val selectedBackupForInspect by viewModel.selectedBackupForInspect.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()

    var showConnectionDialog by remember { mutableStateOf(false) }
    var showSafetyDialog by remember { mutableStateOf(false) }
    var showWireSheet by remember { mutableStateOf(false) }
    var pendingExportBackup by remember { mutableStateOf<BackupSnapshotEntity?>(null) }

    // Apply FLAG_KEEP_SCREEN_ON reactively when toggled
    DisposableEffect(context, keepScreenOn) {
        val window = (context as? Activity)?.window
        if (keepScreenOn) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // One-shot chime + vibration on rising edge of Active DPF Regeneration (false -> true)
    var prevActiveRegen by remember { mutableStateOf(false) }
    LaunchedEffect(telemetry.latest.isActiveRegen, regenAlertMuted) {
        val activeNow = telemetry.latest.isActiveRegen
        if (activeNow && !prevActiveRegen && !regenAlertMuted) {
            triggerActiveRegenAlert(context)
        }
        prevActiveRegen = activeNow
    }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    // Zero-permission SAF pickers (Google Play Policy compliant)
    val importV5ZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importV5EcuZipFromUri(uri)
        }
    }

    val importCsvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                viewModel.importTorqueCsv(uri.lastPathSegment ?: "custom_preset.csv", stream)
            }
        }
    }

    val exportDrivingCsvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.buildExportCsvText().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    val exportWireLogLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.buildWireLogExportText().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    val exportWireLogTxtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.buildWireLogPlainText().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    val exportBackupJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val snap = pendingExportBackup
        if (uri != null && snap != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.buildBackupJsonExport(snap).toByteArray(Charsets.UTF_8))
                }
            }
        }
        pendingExportBackup = null
    }

    val exportBackupTxtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val snap = pendingExportBackup
        if (uri != null && snap != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.buildBackupTextExport(snap).toByteArray(Charsets.UTF_8))
                }
            }
        }
        pendingExportBackup = null
    }

    // Runtime BLE permission launcher (Android 12+ BLUETOOTH_SCAN/CONNECT, legacy location <= 30)
    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            viewModel.startBleScan()
        }
    }

    val requestBleScanWithPermissions = {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val alreadyGranted = perms.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (alreadyGranted) {
            viewModel.startBleScan()
        } else {
            blePermissionLauncher.launch(perms)
        }
    }

    // Runtime Classic Bluetooth permission launcher (Android 12+ BLUETOOTH_CONNECT)
    val btClassicPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.refreshPairedBluetoothDevices()
        } else {
            // Triggers user-facing guidance snackbar when permission is denied
            viewModel.refreshPairedBluetoothDevices()
        }
    }

    val requestPairedBtWithPermissions = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                viewModel.refreshPairedBluetoothDevices()
            } else {
                btClassicPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            viewModel.refreshPairedBluetoothDevices()
        }
    }

    val tabs = remember {
        listOf(
            NavTabItem(CockpitRoute, R.string.nav_cockpit, Icons.Filled.Speed, Icons.Outlined.Speed, "nav_cockpit"),
            NavTabItem(ModulesRoute, R.string.nav_modules, Icons.Filled.Memory, Icons.Outlined.Memory, "nav_modules"),
            NavTabItem(DdtRoute, R.string.nav_ddt, Icons.Filled.Build, Icons.Outlined.Build, "nav_ddt"),
            NavTabItem(ConsoleRoute, R.string.nav_console, Icons.Filled.Terminal, Icons.Outlined.Terminal, "nav_console")
        )
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val blockedCount = remember(wireLog) { wireLog.count { it.direction == WireDirection.BLOCKED } }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useNavRail) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        tabs.forEach { tab ->
                            val selected = currentDestination?.hasRoute(tab.route::class) == true
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    navController.navigate(tab.route) {
                                        popUpTo(CockpitRoute) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag(tab.tag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavRail) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.surface) {
                        tabs.forEach { tab ->
                            val selected = currentDestination?.hasRoute(tab.route::class) == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = {
                                    navController.navigate(tab.route) {
                                        popUpTo(CockpitRoute) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag(tab.tag)
                            )
                        }
                    }
                }

                Column(modifier = Modifier.fillMaxSize()) {
                    TopTelemetryStatusBar(
                        connection = connection,
                        safety = safety,
                        blockedCount = blockedCount,
                        lastAdapter = lastAdapter,
                        onReconnectLastAdapter = viewModel::reconnectLastAdapter,
                        onOpenConnectionSheet = { showConnectionDialog = true },
                        onToggleLockClick = { showSafetyDialog = true },
                        onOpenWireDrawer = { showWireSheet = true },
                        modifier = Modifier.statusBarsPadding()
                    )

                    Box(modifier = Modifier.weight(1f)) {
                        NavHost(
                            navController = navController,
                            startDestination = CockpitRoute
                        ) {
                            composable<CockpitRoute> {
                                CockpitScreen(
                                    telemetry = telemetry,
                                    connection = connection,
                                    sessions = drivingSessions,
                                    keepScreenOn = keepScreenOn,
                                    regenAlertMuted = regenAlertMuted,
                                    onToggleKeepScreenOn = viewModel::toggleKeepScreenOn,
                                    onToggleRegenAlertMuted = viewModel::toggleRegenAlertMuted,
                                    onTogglePolling = viewModel::togglePolling,
                                    onToggleRecordCsv = viewModel::toggleCsvRecording,
                                    onExportCsv = {
                                        exportDrivingCsvLauncher.launch("navara_d23_sid309_log.csv")
                                    },
                                    onImportTorqueCsv = {
                                        importCsvLauncher.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"))
                                    },
                                    onRefreshForensics = viewModel::refreshDpfForensics,
                                    onToggleSimRegen = viewModel::toggleSimulateActiveRegen
                                )
                            }

                            composable<ModulesRoute> {
                                ModulesScreen(
                                    state = modulesState,
                                    allModules = viewModel.clipEngine.listModules(),
                                    commandsForSelectedModule = viewModel.clipEngine.getCommandsForModule(modulesState.selectedModuleAddr),
                                    safety = safety,
                                    isLiveTransport = connection.isLiveTransport,
                                    onScanAllModules = viewModel::scanAllX60bModules,
                                    onToggleScanFittedOnly = viewModel::toggleScanFittedOnly,
                                    onSelectModule = viewModel::selectModule,
                                    onOpenDryRun = viewModel::openClipDryRun,
                                    onDismissDryRun = viewModel::dismissClipDryRun,
                                    onConfirmExecuteDryRun = viewModel::executeClipDryRun,
                                    onLaunchScenario = { scenarioId ->
                                        viewModel.startScenario(scenarioId)
                                        navController.navigate(ConsoleRoute) {
                                            popUpTo(CockpitRoute) { saveState = true }
                                            launchSingleTop = true
                                        }
                                    }
                                )
                            }

                            composable<DdtRoute> {
                                DdtScreen(
                                    state = ddtState,
                                    backups = backups,
                                    selectedBackupForInspect = selectedBackupForInspect,
                                    safety = safety,
                                    isLiveTransport = connection.isLiveTransport,
                                    parseBackupPayload = viewModel::parseBackupPayload,
                                    onFilterChange = viewModel::updateDdtFilter,
                                    onImportV5EcuZip = {
                                        importV5ZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                                    },
                                    onSelectEcu = viewModel::selectDdtEcu,
                                    onSelectScreen = viewModel::selectDdtScreen,
                                    onRefreshScreen = viewModel::readDdtScreen,
                                    onStageWrite = viewModel::stageDdtWriteDryRun,
                                    onDismissDryRun = viewModel::dismissDdtWriteDryRun,
                                    onConfirmExecuteWrite = viewModel::executeDdtWrite,
                                    onRollbackSnapshot = viewModel::rollbackFromSnapshot,
                                    onBackupSid309Injectors = viewModel::captureLiveSid309InjectorBackup,
                                    onInspectBackup = viewModel::openBackupInspector,
                                    onDismissBackupInspector = viewModel::dismissBackupInspector,
                                    onExportBackupJson = { snap ->
                                        pendingExportBackup = snap
                                        exportBackupJsonLauncher.launch("navara_backup_${snap.ecuName}_${snap.id}.json")
                                    },
                                    onExportBackupTxt = { snap ->
                                        pendingExportBackup = snap
                                        exportBackupTxtLauncher.launch("navara_backup_${snap.ecuName}_${snap.id}.txt")
                                    }
                                )
                            }

                            composable<ConsoleRoute> {
                                ConsoleScreen(
                                    scenarios = viewModel.availableScenarios(),
                                    consoleState = scenarioState,
                                    safety = safety,
                                    isLiveTransport = connection.isLiveTransport,
                                    onStartScenario = viewModel::startScenario,
                                    onSubmitChoice = viewModel::submitScenarioChoice,
                                    onSendRawCommand = viewModel::sendRawTerminalCommand,
                                    onExportWireLogTxt = {
                                        exportWireLogTxtLauncher.launch("navara_wire_audit.txt")
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSafetyDialog) {
        SafetyGateArmDialog(
            safety = safety,
            onArm = viewModel::armSafetyGate,
            onDisarm = viewModel::disarmSafetyGate,
            onDismiss = { showSafetyDialog = false }
        )
    }

    if (showConnectionDialog) {
        AdapterConnectionDialog(
            connection = connection,
            lastAdapter = lastAdapter,
            bleDevices = bleDevices,
            pairedBtDevices = pairedBtDevices,
            isBleScanning = isBleScanning,
            onReconnectLastAdapter = viewModel::reconnectLastAdapter,
            onConnectReplay = viewModel::connectReplay,
            onConnectTcp = viewModel::connectTcp,
            onRequestBleScan = requestBleScanWithPermissions,
            onConnectBle = viewModel::connectBle,
            onRequestPairedBt = requestPairedBtWithPermissions,
            onConnectBtClassic = viewModel::connectBluetoothClassic,
            onDisconnect = viewModel::disconnect,
            onDismiss = { showConnectionDialog = false }
        )
    }

    if (showWireSheet) {
        LiveWireAuditSheet(
            wireEvents = wireLog,
            onClear = viewModel::clearWireLog,
            onExportWireLog = { exportWireLogLauncher.launch("navara_wire_audit.csv") },
            onDismiss = { showWireSheet = false }
        )
    }
}

private suspend fun triggerActiveRegenAlert(context: Context) {
    runCatching {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator?.hasVibrator() == true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(350L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(350L)
            }
        }
    }
    runCatching {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
        try {
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 350)
            delay(400L)
        } finally {
            tone.release()
        }
    }
}
