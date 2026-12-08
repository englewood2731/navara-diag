package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import com.example.engines.ScenarioConsoleState
import com.example.engines.ScenarioSpec
import com.example.engines.TerminalLineKind
import com.example.ui.components.ReplayOnlyBadge
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors

@Composable
fun ConsoleScreen(
    scenarios: List<ScenarioSpec>,
    consoleState: ScenarioConsoleState,
    onStartScenario: (String) -> Unit,
    onSubmitChoice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Active Interactive Terminal Panel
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
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Default.Terminal, contentDescription = null, tint = tc.cyanTelemetry, modifier = Modifier.size(18.dp))
                            Text(
                                text = consoleState.activeScenario?.let { "${it.code} • ${it.title}" }
                                    ?: "CLIP SC / SCENENGINE TERMINAL",
                                style = MaterialTheme.typography.titleSmall,
                                color = tc.cyanTelemetry
                            )
                        }
                        Text(
                            text = when {
                                consoleState.running -> "ACTIVE"
                                consoleState.completed -> "DONE"
                                else -> "IDLE"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = if (consoleState.running) tc.racingAmber else tc.mutedText
                        )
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
                                text = "$ Ready. Select a guided Navara D23 / SID309 CLIP scenario below.\n$ All UDS frames pass strictly through ElmWorker + SafetyGate + BackupEngine.",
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
