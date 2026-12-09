package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import com.example.transport.BleDeviceInfo
import com.example.transport.ConnectionState
import com.example.transport.LastAdapterConfig
import com.example.transport.PairedBtDeviceInfo
import com.example.transport.SafetyState
import com.example.transport.WireDirection
import com.example.transport.WireEvent
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun SafetyGateArmDialog(
    safety: SafetyState,
    onArm: (Int) -> Unit,
    onDisarm: () -> Unit,
    onDismiss: () -> Unit
) {
    val tc = LocalTelemetryColors.current
    var ttlSlider by remember { mutableFloatStateOf(120f) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (safety.isArmed) Icons.Default.LockOpen else Icons.Default.Lock,
                    contentDescription = null,
                    tint = if (safety.isArmed) tc.criticalCrimson else tc.safeEmerald
                )
                Text(
                    text = if (safety.isArmed) "SAFETYGATE ARMED (${safety.remainingSec}s)" else "UNLOCK WRITE SAFETYGATE",
                    style = MaterialTheme.typography.titleMedium
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (safety.isArmed) {
                        "ECU write services (10C0, 14, 2E, 31, 3B) are currently unlocked with an active arm_token. Tap Disarm to immediately restore READ_ONLY protection."
                    } else {
                        "Navara Diag boots in hard READ_ONLY mode. Arming issues a short-lived arm_token (max 300s) and auto-relocks on timeout or disconnect."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = tc.mutedText
                )

                if (!safety.isArmed) {
                    Text(
                        text = "Arm TTL Duration: ${ttlSlider.roundToInt()} seconds",
                        fontFamily = JetBrainsMonoFamily,
                        style = MaterialTheme.typography.labelLarge,
                        color = tc.racingAmber
                    )
                    Slider(
                        value = ttlSlider,
                        onValueChange = { ttlSlider = it },
                        valueRange = 30f..300f,
                        steps = 8
                    )
                } else {
                    Text(
                        text = "Last state: ${safety.lastReason}",
                        style = MaterialTheme.typography.labelSmall,
                        color = tc.mutedText
                    )
                }
            }
        },
        confirmButton = {
            if (safety.isArmed) {
                Button(
                    onClick = {
                        onDisarm()
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = tc.safeEmerald),
                    modifier = Modifier.testTag("confirm_disarm_button")
                ) {
                    Text("DISARM NOW")
                }
            } else {
                Button(
                    onClick = {
                        onArm(ttlSlider.roundToInt())
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = tc.criticalCrimson),
                    modifier = Modifier.testTag("confirm_arm_button")
                ) {
                    Text("ARM WRITES (${ttlSlider.roundToInt()}s)")
                }
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
fun AdapterConnectionDialog(
    connection: ConnectionState,
    lastAdapter: LastAdapterConfig?,
    bleDevices: List<BleDeviceInfo>,
    pairedBtDevices: List<PairedBtDeviceInfo>,
    isBleScanning: Boolean,
    onReconnectLastAdapter: () -> Unit,
    onConnectReplay: () -> Unit,
    onConnectTcp: (String, Int) -> Unit,
    onRequestBleScan: () -> Unit,
    onConnectBle: (String, String) -> Unit,
    onRequestPairedBt: () -> Unit,
    onConnectBtClassic: (String, String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit
) {
    val tc = LocalTelemetryColors.current
    var selectedTab by remember { mutableIntStateOf(0) } // 0=Replay, 1=BLE+, 2=BT Classic, 3=TCP
    var tcpHost by remember(lastAdapter) {
        mutableStateOf(if (lastAdapter?.type == "TCP") lastAdapter.addressOrHost else "192.168.50.10")
    }
    var tcpPort by remember(lastAdapter) {
        mutableStateOf(if (lastAdapter?.type == "TCP") lastAdapter.port.toString() else "35000")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text("ELM327 ADAPTER TRANSPORT", style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Active: ${connection.uri} (${connection.elmVersion})",
                    style = MaterialTheme.typography.labelSmall,
                    color = tc.cyanTelemetry
                )

                if (lastAdapter != null) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = tc.cyanTelemetryContainer,
                        border = BorderStroke(1.dp, tc.cyanTelemetry),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                onReconnectLastAdapter()
                                onDismiss()
                            }
                            .testTag("dialog_reconnect_last_adapter")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Reconnect saved adapter",
                                tint = tc.cyanTelemetry,
                                modifier = Modifier.size(18.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Reconnect ${lastAdapter.displayLabel}",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = tc.cyanTelemetry
                                )
                                Text(
                                    text = "Last adapter (${lastAdapter.type}) • One-tap connect",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        label = { Text("Replay") },
                        modifier = Modifier.testTag("transport_tab_replay")
                    )
                    FilterChip(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        label = { Text("BLE+") },
                        modifier = Modifier.testTag("transport_tab_ble")
                    )
                    FilterChip(
                        selected = selectedTab == 2,
                        onClick = {
                            selectedTab = 2
                            if (pairedBtDevices.isEmpty()) onRequestPairedBt()
                        },
                        label = { Text("BT Classic") },
                        modifier = Modifier.testTag("transport_tab_bt_classic")
                    )
                    FilterChip(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        label = { Text("TCP Bridge") },
                        modifier = Modifier.testTag("transport_tab_tcp")
                    )
                }

                when (selectedTab) {
                    0 -> {
                        Text(
                            text = "Offline Replay Simulator seeded with verified 2017 Navara D23 SID309 hex captures, 23-byte multi-frame 22255A history, and N_H60A_4WD P181B.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.mutedText
                        )
                        Button(
                            onClick = {
                                onConnectReplay()
                                onDismiss()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("connect_replay_button")
                        ) {
                            Text("Connect replay://default")
                        }
                    }
                    1 -> {
                        Text(
                            text = "Direct Android BLE GATT for Veepeak OBDCheck BLE+ (FFF0, FFE0, 18F0/2AF0/2AF1, Vgate profiles with MTU 247 chunking).",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.mutedText
                        )
                        Button(
                            onClick = onRequestBleScan,
                            enabled = !isBleScanning,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("scan_ble_button")
                        ) {
                            if (isBleScanning) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.BluetoothSearching, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(if (isBleScanning) "Scanning BLE Adapters..." else "Scan for Veepeak BLE+")
                        }

                        if (bleDevices.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 160.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                bleDevices.take(5).forEach { dev ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = tc.deepRecess,
                                        border = BorderStroke(1.dp, tc.gridBorder),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                onConnectBle(dev.address, dev.name)
                                                onDismiss()
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(10.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column {
                                                Text(dev.name, style = MaterialTheme.typography.labelLarge)
                                                Text(dev.address, style = MaterialTheme.typography.labelSmall, color = tc.mutedText)
                                            }
                                            Text("${dev.rssi} dBm", style = MaterialTheme.typography.labelSmall, color = tc.cyanTelemetry)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    2 -> {
                        Text(
                            text = "Android Classic Bluetooth RFCOMM / SPP (UUID 00001101) for paired ELM327 adapters such as VEEPEAK.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tc.mutedText
                        )
                        Button(
                            onClick = onRequestPairedBt,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("refresh_bt_classic_button")
                        ) {
                            Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text("Load Paired BT Devices")
                        }

                        if (pairedBtDevices.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 170.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                pairedBtDevices.take(6).forEach { dev ->
                                    val isObdMatch = dev.name.contains("VEEPEAK", ignoreCase = true) ||
                                        dev.name.contains("OBD", ignoreCase = true) ||
                                        dev.name.contains("ELM", ignoreCase = true)
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = tc.deepRecess,
                                        border = BorderStroke(
                                            1.dp,
                                            if (isObdMatch) tc.cyanTelemetry else tc.gridBorder
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                onConnectBtClassic(dev.address, dev.name)
                                                onDismiss()
                                            }
                                            .testTag("connect_bt_classic_${dev.address}")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(10.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column {
                                                Text(dev.name, style = MaterialTheme.typography.labelLarge)
                                                Text(dev.address, style = MaterialTheme.typography.labelSmall, color = tc.mutedText)
                                            }
                                            Text(
                                                text = if (isObdMatch) "OBD SPP" else "SPP",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (isObdMatch) tc.safeEmerald else tc.cyanTelemetry
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Text(
                                text = "Pair your adapter (e.g. VEEPEAK) in Android Bluetooth Settings, then tap Load Paired BT Devices.",
                                style = MaterialTheme.typography.labelSmall,
                                color = tc.mutedText
                            )
                        }
                    }
                    3 -> {
                        OutlinedTextField(
                            value = tcpHost,
                            onValueChange = { tcpHost = it },
                            singleLine = true,
                            label = { Text("Bridge Host IP") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = tcpPort,
                            onValueChange = { tcpPort = it },
                            singleLine = true,
                            label = { Text("TCP Port") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                onConnectTcp(tcpHost, tcpPort.toIntOrNull() ?: 35000)
                                onDismiss()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("connect_tcp_button")
                        ) {
                            Text("Connect tcp://$tcpHost:$tcpPort")
                        }
                    }
                }

                if (connection.connected) {
                    HorizontalDivider(color = tc.gridBorder)
                    OutlinedButton(
                        onClick = {
                            onDisconnect()
                            onDismiss()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("disconnect_adapter_button")
                    ) {
                        Icon(Icons.Default.PowerOff, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("Disconnect & Relock READ_ONLY")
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveWireAuditSheet(
    wireEvents: List<WireEvent>,
    onClear: () -> Unit,
    onExportWireLog: () -> Unit,
    onDismiss: () -> Unit
) {
    val tc = LocalTelemetryColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var filterDir by remember { mutableStateOf<WireDirection?>(null) }

    val visibleEvents = remember(wireEvents, filterDir) {
        val list = if (filterDir == null) wireEvents else wireEvents.filter { it.direction == filterDir }
        list.asReversed()
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("LIVE ELM327 HEX WIRE AUDIT", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "${wireEvents.size} frames • TX / RX / BLOCKED / Latency (ms)",
                        style = MaterialTheme.typography.labelSmall,
                        color = tc.mutedText
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onExportWireLog) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                    }
                    OutlinedButton(onClick = onClear) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(15.dp))
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = filterDir == null, onClick = { filterDir = null }, label = { Text("ALL") })
                WireDirection.entries.forEach { d ->
                    FilterChip(
                        selected = filterDir == d,
                        onClick = { filterDir = d },
                        label = { Text(d.name) }
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(360.dp)
                    .background(tc.deepRecess, RoundedCornerShape(8.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(visibleEvents, key = { it.id }) { ev ->
                    val dirColor = when (ev.direction) {
                        WireDirection.TX -> tc.cyanTelemetry
                        WireDirection.RX -> tc.safeEmerald
                        WireDirection.BLOCKED -> tc.criticalCrimson
                        WireDirection.SYS -> tc.racingAmber
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (ev.direction == WireDirection.BLOCKED) tc.criticalCrimsonContainer.copy(alpha = 0.4f)
                                else MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
                                RoundedCornerShape(6.dp)
                            )
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${timeFmt.format(Date(ev.timestampMs))} [${ev.direction}] ${ev.header}",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = dirColor
                            )
                            if (ev.latencyMs > 0) {
                                Text(
                                    text = "${ev.latencyMs}ms",
                                    fontFamily = JetBrainsMonoFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tc.mutedText
                                )
                            }
                        }
                        Text(
                            text = if (ev.response.isNotEmpty()) "${ev.command}  ->  ${ev.response}" else ev.command,
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (ev.note.isNotEmpty()) {
                            Text(
                                text = ev.note,
                                style = MaterialTheme.typography.labelSmall,
                                color = dirColor
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}
