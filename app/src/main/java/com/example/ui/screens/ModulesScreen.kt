package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.engines.ClipCommandCategory
import com.example.engines.ClipCommandSpec
import com.example.engines.ClipDryRunPreview
import com.example.engines.DecodedDtc
import com.example.engines.VehicleModuleSpec
import com.example.transport.SafetyState
import com.example.ui.components.ReplayOnlyBadge
import com.example.ui.components.RiskTierBadge
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors
import com.example.viewmodel.ModulesUiState

@Composable
fun ModulesScreen(
    state: ModulesUiState,
    allModules: List<VehicleModuleSpec>,
    commandsForSelectedModule: List<ClipCommandSpec>,
    safety: SafetyState,
    isLiveTransport: Boolean,
    onScanAllModules: () -> Unit,
    onToggleScanFittedOnly: () -> Unit,
    onSelectModule: (String) -> Unit,
    onOpenDryRun: (VehicleModuleSpec, ClipCommandSpec) -> Unit,
    onDismissDryRun: () -> Unit,
    onConfirmExecuteDryRun: () -> Unit,
    onLaunchScenario: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    var selectedCategory by remember { mutableStateOf<ClipCommandCategory?>(null) }

    val displayedModules = if (state.scanFittedOnly) {
        allModules.filter { it.fittedOnTargetTrim }.ifEmpty { allModules }
    } else {
        allModules
    }
    val selectedSpec = allModules.firstOrNull { it.addressHex == state.selectedModuleAddr }
        ?: displayedModules.first()
    val scannedResult = state.scannedModules.firstOrNull { it.spec.addressHex == selectedSpec.addressHex }

    val filteredCommands = if (selectedCategory == null) {
        commandsForSelectedModule
    } else {
        commandsForSelectedModule.filter { it.category == selectedCategory }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Multi-Module Auto-Scan Banner
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, tc.gridBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "X60B / N_H60A MULTI-MODULE SCAN",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "PyREN3 / CLIP sweep (${displayedModules.size} ${if (state.scanFittedOnly) "fitted" else "total"} modules) • No silent 14FFFFFF clears",
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.mutedText
                            )
                        }
                        Button(
                            onClick = onScanAllModules,
                            enabled = !state.isScanning,
                            modifier = Modifier.testTag("clip_scan_modules_button")
                        ) {
                            if (state.isScanning) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(if (state.isScanning) "Scanning..." else "Auto-Scan")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val fittedCount = allModules.count { it.fittedOnTargetTrim }
                        FilterChip(
                            selected = state.scanFittedOnly,
                            onClick = { if (!state.scanFittedOnly) onToggleScanFittedOnly() },
                            label = { Text("Fitted ($fittedCount)") },
                            modifier = Modifier.testTag("scan_scope_fitted_chip")
                        )
                        FilterChip(
                            selected = !state.scanFittedOnly,
                            onClick = { if (state.scanFittedOnly) onToggleScanFittedOnly() },
                            label = { Text("All X60B (${allModules.size})") },
                            modifier = Modifier.testTag("scan_scope_all_chip")
                        )
                    }
                }
            }
        }

        // Module Selector Strip
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                displayedModules.forEach { mod ->
                    val scan = state.scannedModules.firstOrNull { it.spec.addressHex == mod.addressHex }
                    val isSelected = mod.addressHex == selectedSpec.addressHex
                    val dtcCount = scan?.dtcs?.size ?: 0
                    val borderCol = when {
                        isSelected -> tc.racingAmber
                        dtcCount > 0 -> tc.criticalCrimson.copy(alpha = 0.7f)
                        scan?.responded == true -> tc.safeEmerald.copy(alpha = 0.5f)
                        else -> tc.gridBorder
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderCol),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectModule(mod.addressHex) }
                            .testTag("module_card_${mod.addressHex}")
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = mod.code,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = mod.addressHex,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tc.cyanTelemetry
                                )
                            }
                            Text(
                                text = "${mod.txHeader}/${mod.rxFilter}${if (!mod.verifiedForLive) " • RO" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (mod.verifiedForLive) tc.mutedText else tc.racingAmber
                            )
                            Text(
                                text = when {
                                    scan == null -> "Not scanned"
                                    !scan.responded -> "Offline"
                                    dtcCount == 0 -> "0 DTCs OK"
                                    else -> "$dtcCount DTCs"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = when {
                                    scan == null -> tc.mutedText
                                    dtcCount > 0 -> tc.criticalCrimson
                                    scan.responded -> tc.safeEmerald
                                    else -> tc.mutedText
                                }
                            )
                        }
                    }
                }
            }
        }

        // Selected Module DTCs Card
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, tc.gridBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${selectedSpec.code} — ${selectedSpec.name}",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Addr ${selectedSpec.addressHex} • CAN ${selectedSpec.txHeader}/${selectedSpec.rxFilter} • ${selectedSpec.dtcReadCmd} • ${selectedSpec.ecuFamily}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.cyanTelemetry
                            )
                            if (!selectedSpec.verifiedForLive) {
                                Text(
                                    text = "11-bit CAN TX/RX header not verified in reference dumps — live bus writes refused (REPLAY_ONLY).",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tc.racingAmber
                                )
                            }
                        }
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            ReplayOnlyBadge(selectedSpec.verifiedForLive)
                            if (scannedResult != null) {
                                Text(
                                    text = "${scannedResult.latencyMs}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tc.mutedText
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = tc.gridBorder)

                    when {
                        scannedResult == null -> {
                            Text(
                                text = "Run Auto-Scan above to inspect UDS fault memory across fitted modules (SID309 1902AF/3B, 4WD P181B, DIFF_LOCK P18CD).",
                                style = MaterialTheme.typography.bodySmall,
                                color = tc.mutedText
                            )
                        }
                        !scannedResult.responded -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.Warning, contentDescription = null, tint = tc.racingAmber)
                                Text(
                                    text = "No positive response from ${selectedSpec.code} (${selectedSpec.txHeader}/${selectedSpec.rxFilter}) — module offline, sleeping, or not fitted on this trim.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tc.racingAmber
                                )
                            }
                        }
                        scannedResult.dtcs.isEmpty() -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = tc.safeEmerald)
                                Text(
                                    text = "No active or stored DTCs in ${selectedSpec.code}.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tc.safeEmerald
                                )
                            }
                        }
                        else -> {
                            scannedResult.dtcs.forEach { dtc ->
                                DtcCardItem(dtc)
                            }
                        }
                    }
                }
            }
        }

        // Categorized CLIP Command Tree (RZ / AC / VP / SC / Extended)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "CLIP OPERATIONS — ${selectedSpec.code}",
                    style = MaterialTheme.typography.titleSmall,
                    color = tc.mutedText
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedCategory == null,
                        onClick = { selectedCategory = null },
                        label = { Text("ALL") }
                    )
                    ClipCommandCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                            label = { Text(cat.name) }
                        )
                    }
                }
            }
        }

        if (filteredCommands.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "No CLIP operations in this category for ${selectedSpec.code}. Select SID309 (7A) or 4WD (1E) for dealer resets & routines.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tc.mutedText,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(filteredCommands, key = { it.id }) { cmd ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = cmd.id,
                                    fontFamily = JetBrainsMonoFamily,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = tc.cyanTelemetry
                                )
                                Text(
                                    text = cmd.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ReplayOnlyBadge(selectedSpec.verifiedForLive && cmd.verifiedForLive)
                                RiskTierBadge(cmd.riskTier)
                            }
                        }

                        Text(
                            text = cmd.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.mutedText
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "HEX: ${cmd.hexSequence.joinToString(" -> ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.mutedText,
                                modifier = Modifier.weight(1f)
                            )
                            if (cmd.linkedScenarioId != null) {
                                OutlinedButton(
                                    onClick = { onLaunchScenario(cmd.linkedScenarioId) },
                                    modifier = Modifier.testTag("launch_scenario_${cmd.id}")
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("Open Console")
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { onOpenDryRun(selectedSpec, cmd) },
                                    modifier = Modifier.testTag("dry_run_cmd_${cmd.id}")
                                ) {
                                    Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.size(4.dp))
                                    Text("Dry-Run Preview")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Mandatory Dry-Run Hex Preview Modal before any write/reset execution
    val preview = state.activeDryRun
    if (preview != null) {
        ClipDryRunModal(
            preview = preview,
            safety = safety,
            isLiveTransport = isLiveTransport,
            isExecuting = state.isExecutingCommand,
            onDismiss = onDismissDryRun,
            onExecute = onConfirmExecuteDryRun
        )
    }
}

@Composable
private fun DtcCardItem(dtc: DecodedDtc) {
    val tc = LocalTelemetryColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = tc.criticalCrimsonContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, tc.criticalCrimson.copy(alpha = 0.7f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dtc_item_${dtc.code}")
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = tc.criticalCrimson, modifier = Modifier.size(18.dp))
                    Text(
                        text = dtc.code,
                        fontFamily = JetBrainsMonoFamily,
                        style = MaterialTheme.typography.titleMedium,
                        color = tc.criticalCrimson
                    )
                    Text(
                        text = "FTB ${dtc.ftb} • ST 0x%02X".format(dtc.statusByte),
                        style = MaterialTheme.typography.labelSmall,
                        color = tc.mutedText
                    )
                }
                Text(
                    text = dtc.severityLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = tc.racingAmber
                )
            }
            Text(
                text = dtc.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            // UDS Status Byte Breakdown Flags
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StatusFlagChip("testFailed", dtc.testFailed)
                StatusFlagChip("confirmed", dtc.confirmedDtc)
                StatusFlagChip("pending", dtc.pendingDtc)
                StatusFlagChip("MIL", dtc.warningIndicatorRequested)
            }
        }
    }
}

@Composable
private fun StatusFlagChip(label: String, active: Boolean) {
    val tc = LocalTelemetryColors.current
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = if (active) tc.criticalCrimson.copy(alpha = 0.25f) else tc.deepRecess,
        border = BorderStroke(1.dp, if (active) tc.criticalCrimson else tc.gridBorder)
    ) {
        Text(
            text = "$label=${if (active) "1" else "0"}",
            style = MaterialTheme.typography.labelSmall,
            color = if (active) MaterialTheme.colorScheme.onSurface else tc.mutedText,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun ClipDryRunModal(
    preview: ClipDryRunPreview,
    safety: SafetyState,
    isLiveTransport: Boolean,
    isExecuting: Boolean,
    onDismiss: () -> Unit,
    onExecute: () -> Unit
) {
    val tc = LocalTelemetryColors.current
    val blockedLiveReplayOnly = isLiveTransport && !preview.verifiedForLive
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "DRY-RUN HEX PREVIEW",
                    style = MaterialTheme.typography.titleMedium,
                    color = tc.racingAmber
                )
                Text(
                    text = "${preview.command.id} — ${preview.command.name}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "CAN ${preview.txHeader} -> ${preview.rxFilter}",
                        style = MaterialTheme.typography.labelMedium,
                        color = tc.cyanTelemetry
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ReplayOnlyBadge(preview.verifiedForLive)
                        RiskTierBadge(preview.riskTier)
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.deepRecess,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("RAW TX SEQUENCE:", style = MaterialTheme.typography.labelSmall, color = tc.mutedText)
                        preview.rawFrames.forEachIndexed { idx, hex ->
                            Text(
                                text = "${idx + 1}. $hex",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                if (preview.requiresPreWriteBackup) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Default.Shield, contentDescription = null, tint = tc.safeEmerald, modifier = Modifier.size(16.dp))
                        Text(
                            text = "Mandatory pre-write backup (incl. SID309 I2C/ICVA injector codes) runs before transmit.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.safeEmerald
                        )
                    }
                }

                Text(
                    text = preview.warningNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = tc.mutedText
                )

                if (blockedLiveReplayOnly) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = tc.criticalCrimsonContainer,
                        border = BorderStroke(1.dp, tc.criticalCrimson),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "REPLAY_ONLY GUARD: This unverified command is hard-blocked on live transports (TCP, BLE, Classic BT) even when SafetyGate is armed. Attempting execution will refuse transmit and log BLOCKED_REPLAY_ONLY.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.criticalCrimson,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                } else if (!safety.isArmed) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = tc.criticalCrimsonContainer,
                        border = BorderStroke(1.dp, tc.criticalCrimson),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "SafetyGate is READ_ONLY. Executing now will be BLOCKED and audited on the Wire Drawer. Arm the top lock pill first to transmit.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.criticalCrimson,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onExecute,
                enabled = !isExecuting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (safety.isArmed && !blockedLiveReplayOnly) tc.criticalCrimson else MaterialTheme.colorScheme.surfaceVariant
                ),
                modifier = Modifier.testTag("confirm_execute_clip_button")
            ) {
                Text(
                    when {
                        blockedLiveReplayOnly -> "Refused (REPLAY_ONLY)"
                        safety.isArmed -> "Backup & Execute"
                        else -> "Test SafetyGate Block"
                    }
                )
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
