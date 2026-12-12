package com.example.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.engines.TelemetrySample
import com.example.transport.ConnectionState
import com.example.transport.LastAdapterConfig
import com.example.transport.RiskTier
import com.example.transport.SafetyState
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTelemetryColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Persistent top motorsport status header: Adapter link pill, hard READ-ONLY / ARMED lock pill,
 * battery voltage, one-tap reconnect chip when disconnected, & wire audit drawer trigger.
 */
@Composable
fun TopTelemetryStatusBar(
    connection: ConnectionState,
    safety: SafetyState,
    blockedCount: Int,
    lastAdapter: LastAdapterConfig? = null,
    onReconnectLastAdapter: () -> Unit = {},
    onOpenConnectionSheet: () -> Unit,
    onToggleLockClick: () -> Unit,
    onOpenWireDrawer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, tc.gridBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Brand + Vehicle ID
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name).uppercase(),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${stringResource(R.string.vehicle_subtitle)} • ${connection.batteryVoltage}",
                        style = MaterialTheme.typography.labelSmall,
                        color = tc.mutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Wire Drawer Pill
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (blockedCount > 0) tc.criticalCrimson else tc.gridBorder
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenWireDrawer)
                        .testTag("wire_drawer_toggle_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = stringResource(R.string.cd_wire_drawer),
                            tint = if (blockedCount > 0) tc.criticalCrimson else tc.cyanTelemetry,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (blockedCount > 0) "WIRE ($blockedCount BLK)" else "WIRE",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (blockedCount > 0) tc.criticalCrimson else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Connection Pill
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.deepRecess,
                    border = BorderStroke(
                        1.dp,
                        if (connection.connected) tc.cyanTelemetry.copy(alpha = 0.55f)
                        else tc.criticalCrimson.copy(alpha = 0.6f)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenConnectionSheet)
                        .testTag("connection_pill_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (connection.connected) tc.safeEmerald else tc.criticalCrimson)
                        )
                        Icon(
                            imageVector = Icons.Default.SettingsEthernet,
                            contentDescription = stringResource(R.string.cd_connection_status),
                            tint = tc.cyanTelemetry,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = if (connection.connected) "${connection.transportLabel} [${connection.activeTxHeader}]"
                            else "DISCONNECTED • Tap to Connect",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Hard SafetyGate Read-Only / Armed Lock Pill
                val armed = safety.isArmed
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (armed) tc.criticalCrimsonContainer else tc.safeEmeraldContainer,
                    border = BorderStroke(
                        1.5.dp,
                        if (armed) tc.criticalCrimson else tc.safeEmerald
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onToggleLockClick)
                        .testTag("safety_lock_pill_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = if (armed) Icons.Default.LockOpen else Icons.Default.Lock,
                            contentDescription = stringResource(R.string.cd_safety_lock),
                            tint = if (armed) tc.criticalCrimson else tc.safeEmerald,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = if (armed) "ARMED ${safety.remainingSec}s" else "READ-ONLY",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (armed) tc.criticalCrimson else tc.safeEmerald
                        )
                    }
                }
            }

            if (!connection.connected && lastAdapter != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tc.cyanTelemetryContainer,
                    border = BorderStroke(1.dp, tc.cyanTelemetry),
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onReconnectLastAdapter)
                        .testTag("top_bar_reconnect_chip")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reconnect last adapter",
                            tint = tc.cyanTelemetry,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Reconnect ${lastAdapter.displayLabel} (${lastAdapter.type})",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = tc.cyanTelemetry,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * Custom Canvas Motorsport Radial Sweep Gauge with spring needle dynamics and warning zone.
 */
@Composable
fun MotorsportArcGauge(
    title: String,
    valueText: String,
    unit: String,
    value: Double,
    minValue: Double,
    maxValue: Double,
    warningThreshold: Double,
    accentColor: Color,
    subtitle: String = "",
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    val range = (maxValue - minValue).coerceAtLeast(0.001)
    val rawFraction = ((value - minValue) / range).toFloat().coerceIn(0f, 1f)
    val warnFraction = ((warningThreshold - minValue) / range).toFloat().coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = rawFraction,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
        label = "gauge_sweep"
    )
    val isWarning = value >= warningThreshold
    val activeColor = if (isWarning) tc.criticalCrimson else accentColor

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (isWarning) tc.criticalCrimson.copy(alpha = 0.7f) else tc.gridBorder
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title.uppercase(),
                    style = MaterialTheme.typography.titleSmall,
                    color = tc.mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = accentColor
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp),
                contentAlignment = Alignment.Center
            ) {
                val trackColor = tc.gridBorder
                val warnColor = tc.criticalCrimson.copy(alpha = 0.45f)

                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokePx = 10.dp.toPx()
                    val diameter = (size.minDimension - strokePx).coerceAtLeast(24f)
                    val topLeft = Offset(
                        (size.width - diameter) / 2f,
                        (size.height - diameter) / 2f + 8.dp.toPx()
                    )
                    val arcSize = Size(diameter, diameter)
                    val startAngle = 145f
                    val totalSweep = 250f

                    // Base track arc
                    drawArc(
                        color = trackColor,
                        startAngle = startAngle,
                        sweepAngle = totalSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )

                    // Warning zone segment
                    val warnStart = startAngle + totalSweep * warnFraction
                    val warnSweep = totalSweep * (1f - warnFraction)
                    drawArc(
                        color = warnColor,
                        startAngle = warnStart,
                        sweepAngle = warnSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx * 0.55f, cap = StrokeCap.Butt)
                    )

                    // Active value sweep
                    drawArc(
                        color = activeColor,
                        startAngle = startAngle,
                        sweepAngle = totalSweep * animatedFraction,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )

                    // Precision outer tick marks
                    val radius = diameter / 2f + 5.dp.toPx()
                    val center = Offset(topLeft.x + diameter / 2f, topLeft.y + diameter / 2f)
                    for (t in 0..10) {
                        val deg = startAngle + (totalSweep / 10f) * t
                        val rad = deg * PI / 180.0
                        val innerR = radius - 3.dp.toPx()
                        val outerR = radius + if (t % 5 == 0) 3.dp.toPx() else 1.dp.toPx()
                        drawLine(
                            color = if (t / 10f >= warnFraction) warnColor else trackColor,
                            start = Offset(
                                center.x + (cos(rad) * innerR).toFloat(),
                                center.y + (sin(rad) * innerR).toFloat()
                            ),
                            end = Offset(
                                center.x + (cos(rad) * outerR).toFloat(),
                                center.y + (sin(rad) * outerR).toFloat()
                            ),
                            strokeWidth = 1.5.dp.toPx()
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 14.dp)
                ) {
                    Text(
                        text = valueText,
                        fontFamily = JetBrainsMonoFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                        color = if (isWarning) tc.criticalCrimson else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = unit,
                        style = MaterialTheme.typography.labelSmall,
                        color = tc.mutedText
                    )
                }
            }
        }
    }
}

/**
 * Multi-channel live scrolling pit-wall chart (EGT Pre-DPF, Soot Mass, Diff Pressure).
 */
@Composable
fun LiveTelemetryChart(
    samples: List<TelemetrySample>,
    modifier: Modifier = Modifier
) {
    val tc = LocalTelemetryColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, tc.gridBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "LIVE TRACE — EGT / SOOT / dP",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ChartLegendDot("EGT", tc.racingAmber)
                    ChartLegendDot("SOOT", tc.safeEmerald)
                    ChartLegendDot("dP", tc.cyanTelemetry)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            val gridCol = tc.gridBorder
            val amberCol = tc.racingAmber
            val emeraldCol = tc.safeEmerald
            val cyanCol = tc.cyanTelemetry

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(132.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tc.deepRecess)
            ) {
                if (samples.size < 2) {
                    Text(
                        text = "Collecting live SID309 telemetry frames...",
                        style = MaterialTheme.typography.labelMedium,
                        color = tc.mutedText,
                        modifier = Modifier.align(Alignment.Center)
                    )
                } else {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 6.dp, vertical = 10.dp)
                    ) {
                        // Subtle horizontal pit-wall gridlines
                        for (i in 0..4) {
                            val y = size.height * (i / 4f)
                            drawLine(
                                color = gridCol.copy(alpha = 0.65f),
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = 1f
                            )
                        }

                        fun drawSeries(values: List<Double>, minV: Double, maxV: Double, color: Color) {
                            val path = Path()
                            val n = values.size
                            val stepX = size.width / (n - 1).coerceAtLeast(1)
                            values.forEachIndexed { idx, v ->
                                val norm = ((v - minV) / (maxV - minV)).toFloat().coerceIn(0f, 1f)
                                val x = idx * stepX
                                val y = size.height - norm * size.height
                                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                            }
                            drawPath(
                                path = path,
                                color = color,
                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }

                        drawSeries(samples.map { it.egtPreDpfC }, 50.0, 750.0, amberCol)
                        drawSeries(samples.map { it.sootMassG }, 0.0, 45.0, emeraldCol)
                        drawSeries(samples.map { it.diffPressureHpa }, -10.0, 200.0, cyanCol)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartLegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

@Composable
fun RiskTierBadge(tier: RiskTier, modifier: Modifier = Modifier) {
    val tc = LocalTelemetryColors.current
    val (bg, fg) = when (tier) {
        RiskTier.SAFE_RESET -> tc.safeEmeraldContainer to tc.safeEmerald
        RiskTier.ACTUATOR -> tc.cyanTelemetryContainer to tc.cyanTelemetry
        RiskTier.DTC_CLEAR -> tc.racingAmberContainer to tc.racingAmber
        RiskTier.DANGEROUS_CODING -> tc.criticalCrimsonContainer to tc.criticalCrimson
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.6f)),
        modifier = modifier
    ) {
        Text(
            text = tier.label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun ReadOnlyBadge(readOnly: Boolean, modifier: Modifier = Modifier) {
    val tc = LocalTelemetryColors.current
    val bg = if (readOnly) tc.safeEmeraldContainer else tc.racingAmberContainer
    val fg = if (readOnly) tc.safeEmerald else tc.racingAmber
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.6f)),
        modifier = modifier
    ) {
        Text(
            text = if (readOnly) "READ-ONLY" else "WRITE-ENABLED",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun ReplayOnlyBadge(verifiedForLive: Boolean, modifier: Modifier = Modifier) {
    val tc = LocalTelemetryColors.current
    val bg = if (verifiedForLive) tc.safeEmeraldContainer else tc.criticalCrimsonContainer
    val fg = if (verifiedForLive) tc.safeEmerald else tc.criticalCrimson
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.7f)),
        modifier = modifier
    ) {
        Text(
            text = if (verifiedForLive) "LIVE OK" else "REPLAY_ONLY",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
        )
    }
}

