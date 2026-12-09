package com.example.ui.screens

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.example.engines.ScenarioConsoleState
import com.example.engines.ScenarioSpec
import com.example.engines.TerminalLineKind
import com.example.transport.SafetyState
import com.example.ui.components.ReplayOnlyBadge
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors

private data class RawTargetPreset(
    val id: String,
    val label: String,
    val txHeader: String?,
    val rxFilter: String?
)

private val RAW_TARGET_PRESETS = listOf(
    RawTargetPreset("active", "Active Bus", null, null),
    RawTargetPreset("sid309", "SID309 7E0/7E8", "7E0", "7E8"),
    RawTargetPreset("4wd", "4WD 748/768", "748", "768"),
    RawTargetPreset("diff", "DIFF 7A4/7AC", "7A4", "7AC"),
    RawTargetPreset("abs", "ABS 740/760", "740", "760"),
    RawTargetPreset("bcm", "BCM 745/765", "745", "765")
)

@Composable
fun ConsoleScreen(
    scenarios: List<ScenarioSpec>,
    consoleState: ScenarioConsoleState,
    safety: SafetyState,
    isLiveTransport: Boolean,
    onStartScenario: (String) -> Unit,
    onSubmitChoice: (String) -> Unit,
    onSendRawCommand: (rawInput: String, txHeader: String?, rxFilter: String?) -> Unit,
    onExportWireLogTxt: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    var rawCmdText by remember { mutableStateOf("") }
    var selectedTarget by remember { mutableStateOf(RAW_TARGET_PRESETS[1]) }

    fun submitRaw() {
        val trimmed = rawCmdText.trim()
        if (trimmed.isNotEmpty()) {
            onSendRawCommand(trimmed, selectedTarget.txHeader, selectedTarget.rxFilter)
            rawCmdText = ""
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Active Interactive Terminal Panel + Raw ELM327 Terminal Input + Export Wire Log (.txt)
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = tc.deepRecess,
                border = BorderStroke(1.dp, tc.cyanTelemetry.copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("scenario_terminal_panel")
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
                            Icon(Icons.Default.Terminal, contentDescription = null, tint = tc.cyanTelemetry, modifier = Modifier.size(18.dp))
                            Text(
                                text = consoleState.activeScenario?.let { "${it.code} • ${it.title}" }
                                    ?: "ELM327 / SCENENGINE TERMINAL",
                                style = MaterialTheme.typography.titleSmall,
                                color = tc.cyanTelemetry
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = when {
                                    consoleState.running -> "ACTIVE"
                                    consoleState.completed -> "DONE"
                                    else -> "IDLE"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = if (consoleState.running) tc.racingAmber else tc.mutedText
                            )
                            OutlinedButton(
                                onClick = onExportWireLogTxt,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("export_wire_log_txt_button")
                            ) {
                                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.size(4.dp))
                                Text("Export Wire Log (.txt)", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    HorizontalDivider(color = tc.gridBorder)

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp)
                            .background(MaterialTheme.colorScheme.background, RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (consoleState.lines.isEmpty()) {
                            Text(
                                text = "$ Ready. Send raw ELM327 / UDS commands below or launch a guided Navara D23 / SID309 scenario.\n$ All frames pass strictly through ElmWorker + SafetyGate (READ_ONLY blocks writes).",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.mutedText
                            )
                        } else {
                            consoleState.lines.forEach { line ->
                                val col = when (line.kind) {
                                    TerminalLineKind.HEADER -> tc.cyanTelemetry
                                    TerminalLineKind.INFO -> MaterialTheme.colorScheme.onSurface
                                    TerminalLineKind.HEX -> tc.mutedText
                                    TerminalLineKind.PASS -> tc.safeEmerald
                                    TerminalLineKind.WARN -> tc.racingAmber
                                    TerminalLineKind.ERROR -> tc.criticalCrimson
                                    TerminalLineKind.USER -> tc.cyanTelemetry
                                }
                                Text(
                                    text = line.text,
                                    fontFamily = JetBrainsMonoFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = col
                                )
                            }
                        }
                    }

                    if (consoleState.awaitingChoice.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            consoleState.awaitingChoice.forEach { opt ->
                                if (opt.isDestructive) {
                                    Button(
                                        onClick = { onSubmitChoice(opt.id) },
                                        colors = ButtonDefaults.buttonColors(containerColor = tc.criticalCrimson),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("scenario_choice_${opt.id}")
                                    ) {
                                        Text(opt.label)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { onSubmitChoice(opt.id) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("scenario_choice_${opt.id}")
                                    ) {
                                        Text(opt.label)
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = tc.gridBorder)

                    // Raw ELM327 Terminal Input (Routed strictly through ElmWorker + SafetyGate)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "RAW ELM327 TERMINAL",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = tc.racingAmber
                            )
                            Text(
                                text = "${if (safety.isArmed) "ARMED" else "READ_ONLY"} • ${if (isLiveTransport) "LIVE" else "REPLAY"}",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (safety.isArmed) tc.criticalCrimson else tc.safeEmerald
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            RAW_TARGET_PRESETS.forEach { preset ->
                                FilterChip(
                                    selected = selectedTarget.id == preset.id,
                                    onClick = { selectedTarget = preset },
                                    label = { Text(preset.label, style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.testTag("raw_target_${preset.id}")
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = rawCmdText,
                                onValueChange = { rawCmdText = it },
                                singleLine = true,
                                label = { Text("AT or UDS Hex (e.g. ATRV, 2180, 22FD0D, 1902FF)") },
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFamily),
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Characters,
                                    imeAction = ImeAction.Send
                                ),
                                keyboardActions = KeyboardActions(onSend = { submitRaw() }),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("raw_elm_input")
                            )
                            Button(
                                onClick = { submitRaw() },
                                enabled = rawCmdText.isNotBlank(),
                                modifier = Modifier.testTag("raw_elm_send_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Send,
                                    contentDescription = "Send Raw Command",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.size(4.dp))
                                Text("Send")
                            }
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "GUIDED CLIP SCENARIOS (SC / SCENENGINE)",
                style = MaterialTheme.typography.titleSmall,
                color = tc.mutedText
            )
        }

        items(scenarios, key = { it.id }) { spec ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, tc.gridBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "${spec.code} — ${spec.title}",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = spec.ecuName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tc.cyanTelemetry
                                )
                                ReplayOnlyBadge(spec.verifiedForLive)
                            }
                        }
                        OutlinedButton(
                            onClick = { onStartScenario(spec.id) },
                            modifier = Modifier.testTag("start_scenario_${spec.id}")
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.size(4.dp))
                            Text("Run")
                        }
                    }
                    Text(
                        text = spec.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = tc.mutedText
                    )
                }
            }
        }
    }
}
