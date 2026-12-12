package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.WbSunny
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.DrivingLogSessionEntity
import com.example.engines.DpfForensicsSnapshot
import com.example.engines.TelemetryState
import com.example.transport.ConnectionState
import com.example.ui.components.LiveTelemetryChart
import com.example.ui.components.MotorsportArcGauge
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CockpitScreen(
    telemetry: TelemetryState,
    connection: ConnectionState,
    sessions: List<DrivingLogSessionEntity>,
    keepScreenOn: Boolean,
    regenAlertMuted: Boolean,
    onToggleKeepScreenOn: () -> Unit,
    onToggleRegenAlertMuted: () -> Unit,
    onTogglePolling: () -> Unit,
    onToggleRecordCsv: () -> Unit,
    onExportCsv: () -> Unit,
    onImportTorqueCsv: () -> Unit,
    onRefreshForensics: () -> Unit,
    onToggleSimRegen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    val s = telemetry.latest
    val isReplay = connection.uri.startsWith("replay://")

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Active DPF Regeneration Alert Banner
        item {
            AnimatedVisibility(visible = s.isActiveRegen) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = tc.racingAmberContainer,
                    border = BorderStroke(1.5.dp, tc.racingAmber),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("active_regen_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LocalFireDepartment,
                            contentDescription = "Active DPF regeneration",
                            tint = tc.racingAmber,
                            modifier = Modifier.size(28.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "ACTIVE DPF REGENERATION IN PROGRESS",
                                style = MaterialTheme.typography.titleSmall,
                                color = tc.racingAmber
                            )
                            Text(
                                text = "Mode: ${s.combustionModeLabel} • Post-Inj: ${"%.2f".format(s.postInjectionMg)} mg/strk • Target: ${"%.0f".format(s.egtSetpointC)} °C",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        // Control Deck: Poll / Record CSV / Export / Import Preset / Replay Regen Sim
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, tc.gridBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "SID309 DRIVING TELEMETRY",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Preset: ${telemetry.activePresetName} (${telemetry.loadedPresets.size} PIDs) • dP: ${telemetry.activeDpDid}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.mutedText
                            )
                        }
                        if (isReplay) {
                            FilterChip(
                                selected = connection.simulateActiveRegen,
                                onClick = onToggleSimRegen,
                                label = {
                                    Text(
                                        text = if (connection.simulateActiveRegen) "REGEN ON" else "SIM REGEN",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                modifier = Modifier.testTag("sim_regen_toggle_chip")
                            )
                        }
                    }

                    // Road-readiness toggles: Keep Screen On + Active Regen Chime/Vibrate Alert
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = keepScreenOn,
                            onClick = onToggleKeepScreenOn,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.WbSunny,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = if (keepScreenOn) "Screen On" else "Screen Auto",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.testTag("keep_screen_on_chip")
                        )
                        FilterChip(
                            selected = !regenAlertMuted,
                            onClick = onToggleRegenAlertMuted,
                            leadingIcon = {
                                Icon(
                                    imageVector = if (regenAlertMuted) Icons.Default.NotificationsOff else Icons.Default.NotificationsActive,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = if (regenAlertMuted) "Regen Alert Muted" else "Regen Alert ON",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.testTag("regen_alert_mute_chip")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onTogglePolling,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (telemetry.isPolling) tc.racingAmber else tc.safeEmerald
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("telemetry_poll_toggle_button")
                        ) {
                            Icon(
                                imageVector = if (telemetry.isPolling) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(if (telemetry.isPolling) "Pause" else "Start Poll")
                        }

                        Button(
                            onClick = onToggleRecordCsv,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (telemetry.isRecordingCsv) tc.criticalCrimson else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (telemetry.isRecordingCsv) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("csv_record_toggle_button")
                        ) {
                            Icon(
                                imageVector = if (telemetry.isRecordingCsv) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                                contentDescription = null,
                                tint = if (telemetry.isRecordingCsv) MaterialTheme.colorScheme.onError else tc.criticalCrimson,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(
                                if (telemetry.isRecordingCsv) "Stop (${telemetry.recordedRowCount})"
                                else "Rec CSV"
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onExportCsv,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("export_csv_button")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.size(4.dp))
                            Text("Export CSV")
                        }
                        OutlinedButton(
                            onClick = onImportTorqueCsv,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("import_torque_csv_button")
                        ) {
                            Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.size(4.dp))
                            Text("Import Preset")
                        }
                    }
                }
            }
        }

        // Primary 2x3 Motorsport Radial Gauge Cluster
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MotorsportArcGauge(
                        title = "DPF Soot Mass",
                        valueText = "%.2f".format(s.sootMassG),
                        unit = "grams",
                        value = s.sootMassG,
                        minValue = 0.0,
                        maxValue = 45.0,
                        warningThreshold = 28.0,
                        accentColor = tc.safeEmerald,
                        subtitle = "22242C",
                        modifier = Modifier.weight(1f)
                    )
                    MotorsportArcGauge(
                        title = "Diff Pressure",
                        valueText = "%.0f".format(s.diffPressureHpa),
                        unit = "hPa",
                        value = s.diffPressureHpa,
                        minValue = -10.0,
                        maxValue = 220.0,
                        warningThreshold = 130.0,
                        accentColor = tc.cyanTelemetry,
                        subtitle = s.diffPressurePid,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MotorsportArcGauge(
                        title = "EGT Pre-DPF",
                        valueText = "%.1f".format(s.egtPreDpfC),
                        unit = "°C",
                        value = s.egtPreDpfC,
                        minValue = 0.0,
                        maxValue = 750.0,
                        warningThreshold = 580.0,
                        accentColor = tc.racingAmber,
                        subtitle = "222442",
                        modifier = Modifier.weight(1f)
                    )
                    MotorsportArcGauge(
                        title = "EGT Pre-Turbo",
                        valueText = "%.1f".format(s.egtPreTurboC),
                        unit = "°C",
                        value = s.egtPreTurboC,
                        minValue = 0.0,
                        maxValue = 850.0,
                        warningThreshold = 680.0,
                        accentColor = tc.racingAmber,
                        subtitle = "222439",
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MotorsportArcGauge(
                        title = "Oil Dilution",
                        valueText = "%.2f".format(s.oilDilutionPct),
                        unit = "%",
                        value = s.oilDilutionPct,
                        minValue = 0.0,
                        maxValue = 12.0,
                        warningThreshold = 8.0,
                        accentColor = tc.cyanTelemetry,
                        subtitle = "22211B",
                        modifier = Modifier.weight(1f)
                    )
                    MotorsportArcGauge(
                        title = "Post-Injection",
                        valueText = "%.2f".format(s.postInjectionMg),
                        unit = "mg/strk",
                        value = s.postInjectionMg,
                        minValue = 0.0,
                        maxValue = 30.0,
                        warningThreshold = 18.0,
                        accentColor = tc.racingAmber,
                        subtitle = "22280D",
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Secondary Vitals Strip
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, tc.gridBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        VitalTile("COMB MODE", "${s.combustionModeCode} (${s.combustionModeLabel})", Modifier.weight(1.4f))
                        VitalTile("DIST REGEN", "${s.distanceSinceRegenKm} km", Modifier.weight(1f))
                        VitalTile("COOLANT", "${"%.1f".format(s.coolantTempC)} °C", Modifier.weight(1f))
                    }
                    HorizontalDivider(color = tc.gridBorder)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        VitalTile("EGT POST-DPF", "${"%.1f".format(s.egtPostDpfC)} °C", Modifier.weight(1f))
                        VitalTile("BOOST", "${"%.0f".format(s.boostMbar)} mbar", Modifier.weight(1f))
                        VitalTile("RPM / SPD", "${s.rpm} / ${s.speedKmh} km/h", Modifier.weight(1.2f))
                    }
                }
            }
        }

        // Multi-Channel Scrolling Telemetry Chart
        item {
            LiveTelemetryChart(samples = telemetry.chartHistory)
        }

        // DPF Forensics & 10-Slot EEPROM Regeneration History Table
        item {
            DpfForensicsCard(
                snapshot = telemetry.dpfForensics,
                isLoading = telemetry.isLoadingForensics,
                onRefresh = onRefreshForensics
            )
        }

        // Recent Saved CSV Driving Sessions (Room)
        if (sessions.isNotEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, tc.gridBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "SAVED DRIVING CSV LOGS (${sessions.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val fmt = SimpleDateFormat("dd MMM HH:mm", Locale.US)
                        sessions.take(4).forEach { sess ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tc.deepRecess, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = "${fmt.format(Date(sess.startedAtMs))} • ${sess.rowCount} rows",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "Peak Soot: ${"%.2f".format(sess.maxSootG)}g • Peak Pre-DPF: ${"%.0f".format(sess.maxEgtPreDpfC)}°C",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tc.mutedText
                                    )
                                }
                                if (sess.activeRegenDetected) {
                                    Text(
                                        text = "REGEN",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = tc.racingAmber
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

@Composable
private fun VitalTile(label: String, value: String, modifier: Modifier = Modifier) {
    val tc = LocalTelemetryColors.current
    Column(modifier = modifier.padding(end = 6.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = tc.mutedText)
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun DpfForensicsCard(
    snapshot: DpfForensicsSnapshot?,
    isLoading: Boolean,
    onRefresh: () -> Unit
) {
    val tc = LocalTelemetryColors.current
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
                        text = "DPF 10-REGEN EEPROM FORENSICS",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Multi-frame ISO-TP 22255A • 22255B • 22255D • 2225A2 • 22255C",
                        style = MaterialTheme.typography.labelSmall,
                        color = tc.mutedText
                    )
                }
                OutlinedButton(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    modifier = Modifier.testTag("read_dpf_forensics_button")
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("Read")
                }
            }

            if (snapshot == null) {
                Text(
                    text = "Tap Read to capture SID309 scalar regen counters and the 10-slot rolling EEPROM history table.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tc.mutedText
                )
            } else {
                // Scalar Counters Grid
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tc.deepRecess, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    VitalTile("ODOMETER", "${snapshot.odometerKm} km", Modifier.weight(1f))
                    VitalTile("COLD/MED/HOT", "${snapshot.successCold}/${snapshot.successMedium}/${snapshot.successHot}", Modifier.weight(1.2f))
                    VitalTile("OIL STARTS/INT", "${snapshot.startsSinceOilDrain}/${snapshot.interruptsSinceOilDrain}", Modifier.weight(1f))
                }

                // 10-Row EEPROM History Table Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Text("SLOT", style = MaterialTheme.typography.labelSmall, color = tc.mutedText, modifier = Modifier.weight(0.55f))
                    Text("DIST", style = MaterialTheme.typography.labelSmall, color = tc.mutedText, modifier = Modifier.weight(0.75f))
                    Text("SOOT", style = MaterialTheme.typography.labelSmall, color = tc.mutedText, modifier = Modifier.weight(0.7f))
                    Text("BURN%", style = MaterialTheme.typography.labelSmall, color = tc.mutedText, modifier = Modifier.weight(0.75f))
                    Text("START / STOP", style = MaterialTheme.typography.labelSmall, color = tc.mutedText, modifier = Modifier.weight(1.75f))
                }

                snapshot.historySlots.forEach { slot ->
                    val burnGood = slot.burntSootRatioPct >= com.example.engines.TelemetryEngine.REGEN_COMPLETE_BURN_THRESHOLD_PCT
                    val stopNormal = slot.stopReasonCode == 2 || slot.stopReasonCode == 0
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "H%02d".format(slot.slotIndex),
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = tc.cyanTelemetry,
                            modifier = Modifier.weight(0.55f)
                        )
                        Text(
                            text = "${slot.distanceBetweenRegensKm}km",
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(0.75f)
                        )
                        Text(
                            text = "%.1fg".format(slot.sootAtStartG),
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(0.7f)
                        )
                        Text(
                            text = "%.1f%%".format(slot.burntSootRatioPct),
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (burnGood) tc.safeEmerald else tc.racingAmber,
                            modifier = Modifier.weight(0.75f)
                        )
                        Column(modifier = Modifier.weight(1.75f)) {
                            Text(
                                text = slot.startReasonLabel,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = tc.cyanTelemetry
                            )
                            Text(
                                text = slot.stopReasonLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (stopNormal) tc.safeEmerald else tc.racingAmber
                            )
                        }
                    }
                    HorizontalDivider(color = tc.gridBorder.copy(alpha = 0.5f))
                }
            }
        }
    }
}
