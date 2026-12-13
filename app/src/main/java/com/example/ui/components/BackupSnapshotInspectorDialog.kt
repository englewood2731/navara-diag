package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.BackupSnapshotEntity
import com.example.engines.BackupEngine
import com.example.engines.BackupPayload
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupSnapshotInspectorDialog(
    snapshot: BackupSnapshotEntity,
    payload: BackupPayload,
    onExportJson: () -> Unit,
    onExportTxt: () -> Unit,
    onDismiss: () -> Unit
) {
    val tc = LocalTelemetryColors.current
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US) }
    val isPartial = payload.isPartial || snapshot.snapshotType == BackupEngine.SNAPSHOT_TYPE_INJECTOR_PARTIAL

    val vinText = remember(payload) { BackupEngine.decodeVinAscii(payload) }
    val partNumberText = remember(payload) { BackupEngine.decodePartNumberAscii(payload) }
    val identText = remember(payload) { BackupEngine.decodeIdentSummary(payload) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (isPartial) Icons.Default.Warning else Icons.Default.Shield,
                        contentDescription = null,
                        tint = if (isPartial) tc.racingAmber else tc.safeEmerald,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "BACKUP #${snapshot.id} • ${payload.ecuName}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "CAN ${payload.txHeader}/${payload.rxFilter} • ${fmt.format(Date(payload.timestampMs))} • ${if (isPartial) "PARTIAL" else "COMPLETE"}",
                    fontFamily = JetBrainsMonoFamily,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isPartial) tc.racingAmber else tc.cyanTelemetry
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("backup_inspector_dialog_content"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isPartial) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = tc.racingAmberContainer,
                        border = BorderStroke(1.dp, tc.racingAmber),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "PARTIAL SNAPSHOT: Some injector DIDs returned NRC 0x31 / timeout and were not present on this ECU (${payload.missingDids.joinToString(", ").ifEmpty { "none listed" }}). All other captured DIDs are preserved below.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.racingAmber,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }

                // Vehicle & ECU Identification
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.deepRecess,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "ECU METADATA & IDENTIFICATION",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = tc.cyanTelemetry
                        )
                        Text("Reason : ${payload.reason}", style = MaterialTheme.typography.labelSmall, color = tc.mutedText)
                        Text("VIN (F190) : $vinText", fontFamily = JetBrainsMonoFamily, style = MaterialTheme.typography.labelSmall)
                        Text("Part (F187): $partNumberText", fontFamily = JetBrainsMonoFamily, style = MaterialTheme.typography.labelSmall)
                        Text("Ident(2180): $identText", fontFamily = JetBrainsMonoFamily, style = MaterialTheme.typography.labelSmall)
                    }
                }

                // Decoded Cylinder 1-4 Injector Calibration Table
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.deepRecess,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "CYLINDER 1–4 INJECTOR CODES (CLIP 8-CHAR: CKS + I2C + ICVA[0..1])",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = tc.safeEmerald
                        )
                        for (cyl in 1..4) {
                            val i2cDid = BackupEngine.INJECTOR_I2C_DATA_DIDS[cyl - 1]
                            val cksDid = BackupEngine.INJECTOR_I2C_CKS_DIDS[cyl - 1]
                            val icvaDid = BackupEngine.INJECTOR_ICVA_ASCII_DIDS[cyl - 1]
                            val i2cHex = payload.didValues[i2cDid]
                            val cksHex = payload.didValues[cksDid]
                            val icvaHex = payload.didValues[icvaDid]
                            val icvaAscii = icvaHex?.let { "${BackupEngine.hexToAsciiSafe(it)} [$it]" }
                            val clipFull = BackupEngine.assembleClipInjectorCode(payload, cyl)

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                                    .padding(6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "CYL $cyl  •  CLIP8: ${clipFull ?: "INCOMPLETE"}",
                                    fontFamily = JetBrainsMonoFamily,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (clipFull != null) tc.cyanTelemetry else tc.racingAmber
                                )
                                Text(
                                    text = "CKS($cksDid): ${cksHex ?: "MISSING"} | I2C($i2cDid): ${i2cHex ?: "MISSING"} | ICVA($icvaDid): ${icvaAscii ?: "MISSING"}",
                                    fontFamily = JetBrainsMonoFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                // Raw DID Hex Map
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.deepRecess,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "RAW CAPTURED DIDs (${payload.didValues.size})",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = tc.mutedText
                        )
                        HorizontalDivider(color = tc.gridBorder)
                        payload.didValues.forEach { (did, rawHex) ->
                            val cmd = if (did == "2180") "2180" else "22$did"
                            Text(
                                text = "$cmd = $rawHex",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                // One-tap Export Row (.json and .txt via Android SAF)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onExportJson,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("export_backup_json_button")
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("Export .json")
                    }
                    OutlinedButton(
                        onClick = onExportTxt,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("export_backup_txt_button")
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("Export .txt")
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
