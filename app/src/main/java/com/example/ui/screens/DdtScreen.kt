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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.data.BackupSnapshotEntity
import com.example.engines.BackupEngine
import com.example.engines.BackupPayload
import com.example.engines.DdtEcuSpec
import com.example.engines.DdtScreenSpec
import com.example.engines.DdtWriteDryRun
import com.example.engines.DecodedDdtField
import com.example.transport.SafetyState
import com.example.ui.components.BackupSnapshotInspectorDialog
import com.example.ui.components.ReadOnlyBadge
import com.example.ui.components.ReplayOnlyBadge
import com.example.ui.components.RiskTierBadge
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors
import com.example.viewmodel.DdtUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DdtScreen(
    state: DdtUiState,
    backups: List<BackupSnapshotEntity>,
    selectedBackupForInspect: BackupSnapshotEntity?,
    safety: SafetyState,
    isLiveTransport: Boolean,
    parseBackupPayload: (BackupSnapshotEntity) -> BackupPayload,
    onFilterChange: (String) -> Unit,
    onImportV5EcuZip: () -> Unit,
    onSelectEcu: (DdtEcuSpec) -> Unit,
    onSelectScreen: (DdtEcuSpec, DdtScreenSpec) -> Unit,
    onRefreshScreen: (DdtEcuSpec, DdtScreenSpec) -> Unit,
    onStageWrite: (DdtEcuSpec, DdtScreenSpec, DecodedDdtField, Double) -> Unit,
    onDismissDryRun: () -> Unit,
    onConfirmExecuteWrite: () -> Unit,
    onRollbackSnapshot: (BackupSnapshotEntity) -> Unit,
    onBackupSid309Injectors: () -> Unit,
    onInspectBackup: (BackupSnapshotEntity) -> Unit,
    onDismissBackupInspector: () -> Unit,
    onExportBackupJson: (BackupSnapshotEntity) -> Unit,
    onExportBackupTxt: (BackupSnapshotEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    val selectedEcu = state.ecus.firstOrNull { it.fileName == state.selectedEcuFile } ?: state.ecus.firstOrNull()
    val selectedScreen = selectedEcu?.screens?.firstOrNull { it.id == state.selectedScreenId }
        ?: selectedEcu?.screens?.firstOrNull()

    var editingField by remember { mutableStateOf<DecodedDdtField?>(null) }
    var editInputText by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // V5ecu.zip Header + Search Filter
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, tc.gridBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "DDT PARAMETER BROWSER (V5ecu.zip)",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${state.ecus.size} ECUs loaded • Automatic READ-ONLY vs WRITE-ENABLED tagging",
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.mutedText
                            )
                        }
                        OutlinedButton(
                            onClick = onImportV5EcuZip,
                            enabled = !state.isImportingZip,
                            modifier = Modifier.testTag("import_v5ecu_zip_button")
                        ) {
                            if (state.isImportingZip) {
                                CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.FolderZip, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(if (state.isImportingZip) "Importing..." else "Import Zip")
                        }
                    }

                    if (state.isImportingZip) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("v5ecu_import_progress")
                        ) {
                            val frac = state.importProgressFraction
                            if (frac != null) {
                                LinearProgressIndicator(
                                    progress = { frac },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = tc.cyanTelemetry,
                                    trackColor = tc.deepRecess
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = tc.cyanTelemetry,
                                    trackColor = tc.deepRecess
                                )
                            }
                            Text(
                                text = state.importProgressText.ifEmpty { "Indexing V5ecu.zip..." },
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.cyanTelemetry
                            )
                        }
                    }

                    OutlinedTextField(
                        value = state.ecuFilter,
                        onValueChange = onFilterChange,
                        singleLine = true,
                        label = { Text("Filter ECUs (SID309, N_H60A, N_H60B)") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ddt_ecu_filter_input")
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        state.ecus.forEach { ecu ->
                            val isSel = ecu.fileName == selectedEcu?.fileName
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (isSel) tc.racingAmberContainer else tc.deepRecess,
                                border = BorderStroke(1.dp, if (isSel) tc.racingAmber else tc.gridBorder),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onSelectEcu(ecu) }
                                    .testTag("ddt_ecu_chip_${ecu.fileName}")
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                    Text(
                                        text = ecu.name,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (isSel) tc.racingAmber else MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "${ecu.txHeader}/${ecu.rxFilter} • ${ecu.source}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tc.mutedText
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Screen Selector with Automatic RO / WRITE-ENABLED Tags
        if (selectedEcu != null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "SCREENS (${selectedEcu.screens.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = tc.mutedText
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        selectedEcu.screens.forEach { screen ->
                            val isSel = screen.id == selectedScreen?.id
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSel) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, if (isSel) tc.cyanTelemetry else tc.gridBorder),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSelectScreen(selectedEcu, screen) }
                                    .testTag("ddt_screen_${screen.id}")
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    ReadOnlyBadge(readOnly = screen.readOnly)
                                    Text(
                                        text = screen.name,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "${screen.fields.size} fields • ${screen.buttons.size} buttons",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tc.mutedText
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Active Screen Parameter Table
        if (selectedEcu != null && selectedScreen != null) {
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
                            Column(
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = selectedScreen.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ReadOnlyBadge(selectedScreen.readOnly)
                                    if (!selectedEcu.verifiedForLive) {
                                        ReplayOnlyBadge(verifiedForLive = false)
                                    }
                                }
                                Text(
                                    text = "Category: ${selectedScreen.category} • CAN ${selectedEcu.txHeader}/${selectedEcu.rxFilter}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tc.mutedText
                                )
                            }
                            OutlinedButton(
                                onClick = { onRefreshScreen(selectedEcu, selectedScreen) },
                                enabled = !state.isReadingScreen,
                                modifier = Modifier.testTag("ddt_poll_screen_button")
                            ) {
                                if (state.isReadingScreen) {
                                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(modifier = Modifier.size(4.dp))
                                Text("Poll")
                            }
                        }

                        HorizontalDivider(color = tc.gridBorder)

                        if (state.decodedFields.isEmpty()) {
                            Text(
                                text = "Tap Poll to read and decode DataRead (22xxxx) parameters on this screen.",
                                style = MaterialTheme.typography.bodySmall,
                                color = tc.mutedText
                            )
                        } else {
                            state.decodedFields.forEach { field ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(tc.deepRecess, RoundedCornerShape(8.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = field.spec.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            if (!selectedScreen.readOnly && field.spec.writable) {
                                                ReplayOnlyBadge(selectedEcu.verifiedForLive && field.spec.verifiedForLive)
                                            }
                                        }
                                        Text(
                                            text = "DID 22${field.spec.did} • RAW ${field.rawFrameHex}",
                                            fontFamily = JetBrainsMonoFamily,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = tc.mutedText
                                        )
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = field.formattedValue,
                                            fontFamily = JetBrainsMonoFamily,
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                            color = tc.cyanTelemetry
                                        )
                                        if (!selectedScreen.readOnly && field.spec.writable) {
                                            IconButton(
                                                onClick = {
                                                    editingField = field
                                                    editInputText = "%.2f".format(field.numericValue)
                                                },
                                                modifier = Modifier.testTag("ddt_edit_${field.spec.did}")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Edit,
                                                    contentDescription = "Edit ${field.spec.name}",
                                                    tint = tc.racingAmber
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Before/After Diff Verification Banner (Phase 4)
        if (state.lastDiffEntries.isNotEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = tc.cyanTelemetryContainer,
                    border = BorderStroke(1.dp, tc.cyanTelemetry),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ddt_diff_card")
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = state.lastDiffTitle.ifEmpty { "BEFORE / AFTER DIFF" },
                            style = MaterialTheme.typography.titleSmall,
                            color = tc.cyanTelemetry
                        )
                        state.lastDiffEntries.forEach { d ->
                            Text(
                                text = "${d.fieldName} (${d.did}): ${d.beforeFormatted} [${d.beforeHex}]  ->  ${d.afterFormatted} [${d.afterHex}]",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        // Saved Pre-Write Backups & DDT Rollback Snapshots (Room)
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.History, contentDescription = null, tint = tc.safeEmerald, modifier = Modifier.size(18.dp))
                            Text(
                                text = "ECU BACKUPS & SNAPSHOTS (${backups.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        OutlinedButton(
                            onClick = onBackupSid309Injectors,
                            enabled = !state.isBackingUpSid309,
                            modifier = Modifier.testTag("backup_sid309_ro_button")
                        ) {
                            if (state.isBackingUpSid309) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Shield, contentDescription = null, modifier = Modifier.size(15.dp))
                            }
                            Spacer(modifier = Modifier.size(4.dp))
                            Text("Backup SID309")
                        }
                    }

                    if (backups.isEmpty()) {
                        Text(
                            text = "Tap Backup SID309 for a live READ_ONLY snapshot of confirmed I2C/CKS/ICVA injector DIDs (22FD0D..FE64, 2180, F187, F190). Pre-write snapshots also save automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.mutedText
                        )
                    } else {
                        val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
                        backups.take(8).forEach { snap ->
                            val isPartial = snap.snapshotType == BackupEngine.SNAPSHOT_TYPE_INJECTOR_PARTIAL
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(tc.deepRecess, RoundedCornerShape(8.dp))
                                    .clickable { onInspectBackup(snap) }
                                    .padding(10.dp)
                                    .testTag("inspect_backup_${snap.id}"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "#${snap.id} • ${snap.ecuName} (${snap.snapshotType})",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (isPartial) tc.racingAmber else tc.safeEmerald
                                        )
                                        if (isPartial) {
                                            Surface(
                                                shape = RoundedCornerShape(4.dp),
                                                color = tc.racingAmberContainer,
                                                border = BorderStroke(1.dp, tc.racingAmber)
                                            ) {
                                                Text(
                                                    text = "PARTIAL",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                    color = tc.racingAmber,
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = "${snap.reason} • ${snap.didCount} DIDs • ${fmt.format(Date(snap.timestampMs))} • Tap to inspect",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tc.mutedText
                                    )
                                }
                                if (snap.snapshotType == BackupEngine.SNAPSHOT_TYPE_DDT_ROLLBACK) {
                                    OutlinedButton(
                                        onClick = { onRollbackSnapshot(snap) },
                                        enabled = !state.isWritingOrRollingBack,
                                        modifier = Modifier.testTag("rollback_snapshot_${snap.id}")
                                    ) {
                                        Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.size(4.dp))
                                        Text("Rollback")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Field Edit Input Dialog -> triggers Dry-Run Preview
    val targetEdit = editingField
    if (targetEdit != null && selectedEcu != null && selectedScreen != null) {
        AlertDialog(
            onDismissRequest = { editingField = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Edit ${targetEdit.spec.name}", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Current: ${targetEdit.formattedValue} (DID 22${targetEdit.spec.did})",
                        style = MaterialTheme.typography.labelMedium,
                        color = tc.cyanTelemetry
                    )
                    OutlinedTextField(
                        value = editInputText,
                        onValueChange = { editInputText = it },
                        singleLine = true,
                        label = { Text("New numeric value (${targetEdit.spec.unit})") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val parsed = editInputText.trim().toDoubleOrNull()
                        if (parsed != null) {
                            onStageWrite(selectedEcu, selectedScreen, targetEdit, parsed)
                            editingField = null
                        }
                    }
                ) {
                    Text("Preview Write")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { editingField = null }) { Text("Cancel") }
            }
        )
    }

    // DDT Armed Write Dry-Run Preview Modal
    val dryRun = state.activeWriteDryRun
    if (dryRun != null) {
        DdtWriteDryRunDialog(
            dryRun = dryRun,
            safety = safety,
            isLiveTransport = isLiveTransport,
            isWriting = state.isWritingOrRollingBack,
            onDismiss = onDismissDryRun,
            onExecute = onConfirmExecuteWrite
        )
    }

    // Backup Snapshot Inspector Modal (VIN, Part Number, Ident 2180, Cyl 1-4 Injector Codes & Export)
    if (selectedBackupForInspect != null) {
        val parsedPayload = remember(selectedBackupForInspect.id, selectedBackupForInspect.payloadJson) {
            parseBackupPayload(selectedBackupForInspect)
        }
        BackupSnapshotInspectorDialog(
            snapshot = selectedBackupForInspect,
            payload = parsedPayload,
            onExportJson = { onExportBackupJson(selectedBackupForInspect) },
            onExportTxt = { onExportBackupTxt(selectedBackupForInspect) },
            onDismiss = onDismissBackupInspector
        )
    }
}

@Composable
private fun DdtWriteDryRunDialog(
    dryRun: DdtWriteDryRun,
    safety: SafetyState,
    isLiveTransport: Boolean,
    isWriting: Boolean,
    onDismiss: () -> Unit,
    onExecute: () -> Unit
) {
    val tc = LocalTelemetryColors.current
    val blockedLiveReplayOnly = isLiveTransport && !dryRun.verifiedForLive
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("DDT WRITE DRY-RUN PREVIEW", style = MaterialTheme.typography.titleMedium, color = tc.racingAmber)
                Text(dryRun.fieldName, style = MaterialTheme.typography.bodyMedium)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("CAN ${dryRun.txHeader} -> ${dryRun.rxFilter}", style = MaterialTheme.typography.labelMedium, color = tc.cyanTelemetry)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ReplayOnlyBadge(dryRun.verifiedForLive)
                        RiskTierBadge(dryRun.riskTier)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.deepRecess,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("OLD: ${dryRun.oldFormattedValue} [${dryRun.oldRawHex}]", fontFamily = JetBrainsMonoFamily, style = MaterialTheme.typography.labelSmall, color = tc.mutedText)
                        Text("NEW: ${dryRun.newFormattedValue}", fontFamily = JetBrainsMonoFamily, style = MaterialTheme.typography.labelSmall, color = tc.racingAmber)
                        Text("TX FRAME: ${dryRun.writeCommandHex}", fontFamily = JetBrainsMonoFamily, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Default.Shield, contentDescription = null, tint = tc.safeEmerald, modifier = Modifier.size(16.dp))
                    Text(
                        text = "Pre-write rollback snapshot + SID309 injector backup will be saved before transmitting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tc.safeEmerald
                    )
                }
                if (blockedLiveReplayOnly) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = tc.criticalCrimsonContainer,
                        border = BorderStroke(1.dp, tc.criticalCrimson),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "REPLAY_ONLY GUARD: Built-in DDT write DID ${dryRun.did} is hard-blocked on live transports (TCP, BLE, Classic BT) even when armed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.criticalCrimson,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                } else if (!safety.isArmed) {
                    Text(
                        text = "SafetyGate is READ_ONLY. Arm the top lock pill first to commit this write.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tc.criticalCrimson
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onExecute,
                enabled = !isWriting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (safety.isArmed && !blockedLiveReplayOnly) tc.criticalCrimson else MaterialTheme.colorScheme.surfaceVariant
                ),
                modifier = Modifier.testTag("confirm_ddt_write_button")
            ) {
                Text(
                    when {
                        blockedLiveReplayOnly -> "Refused (REPLAY_ONLY)"
                        safety.isArmed -> "Snapshot & Write"
                        else -> "Test SafetyGate Block"
                    }
                )
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
