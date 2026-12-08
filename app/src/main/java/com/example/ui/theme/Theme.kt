package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.R

// Motorsport Pit-Wall Dark Palette
val ObsidianAsphalt = Color(0xFF0A0D12)
val CarbonPanel = Color(0xFF121720)
val MachinedSlate = Color(0xFF1B2230)
val DeepRecess = Color(0xFF0D1118)
val GridBorder = Color(0xFF263042)

val RacingAmber = Color(0xFFF59E0B)
val RacingAmberDark = Color(0xFF3A2506)
val CyanTelemetry = Color(0xFF22D3EE)
val CyanTelemetryDark = Color(0xFF082F38)
val SafeEmerald = Color(0xFF10B981)
val SafeEmeraldDark = Color(0xFF062C22)
val CriticalCrimson = Color(0xFFEF4444)
val CriticalCrimsonDark = Color(0xFF380D11)
val CoolTungsten = Color(0xFF94A3B8)
val CrispPlatinum = Color(0xFFF1F5F9)

@Immutable
data class TelemetryColors(
    val racingAmber: Color = RacingAmber,
    val racingAmberContainer: Color = RacingAmberDark,
    val cyanTelemetry: Color = CyanTelemetry,
    val cyanTelemetryContainer: Color = CyanTelemetryDark,
    val safeEmerald: Color = SafeEmerald,
    val safeEmeraldContainer: Color = SafeEmeraldDark,
    val criticalCrimson: Color = CriticalCrimson,
    val criticalCrimsonContainer: Color = CriticalCrimsonDark,
    val gridBorder: Color = GridBorder,
    val deepRecess: Color = DeepRecess,
    val mutedText: Color = CoolTungsten
)

val LocalTelemetryColors = staticCompositionLocalOf { TelemetryColors() }

val ChakraPetchFamily = FontFamily(
    Font(R.font.chakra_petch, FontWeight.Normal),
    Font(R.font.chakra_petch, FontWeight.SemiBold),
    Font(R.font.chakra_petch, FontWeight.Bold)
)

val JetBrainsMonoFamily = FontFamily(
    Font(R.font.jetbrains_mono, FontWeight.Normal),
    Font(R.font.jetbrains_mono, FontWeight.Medium),
    Font(R.font.jetbrains_mono, FontWeight.Bold)
)

val InterFamily = FontFamily(
    Font(R.font.inter, FontWeight.Normal),
    Font(R.font.inter, FontWeight.Medium),
    Font(R.font.inter, FontWeight.SemiBold),
    Font(R.font.inter, FontWeight.Bold)
)

private val MotorsportDarkScheme = darkColorScheme(
    primary = RacingAmber,
    onPrimary = ObsidianAsphalt,
    primaryContainer = RacingAmberDark,
    onPrimaryContainer = RacingAmber,
    secondary = CyanTelemetry,
    onSecondary = ObsidianAsphalt,
    secondaryContainer = CyanTelemetryDark,
    onSecondaryContainer = CyanTelemetry,
    tertiary = SafeEmerald,
    onTertiary = ObsidianAsphalt,
    tertiaryContainer = SafeEmeraldDark,
    onTertiaryContainer = SafeEmerald,
    background = ObsidianAsphalt,
    onBackground = CrispPlatinum,
    surface = CarbonPanel,
    onSurface = CrispPlatinum,
    surfaceVariant = MachinedSlate,
    onSurfaceVariant = CoolTungsten,
    outline = GridBorder,
    outlineVariant = Color(0xFF1E2738),
    error = CriticalCrimson,
    onError = CrispPlatinum,
    errorContainer = CriticalCrimsonDark,
    onErrorContainer = Color(0xFFFCA5A5)
)

val NavaraTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = ChakraPetchFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = 0.5.sp
    ),
    headlineSmall = TextStyle(
        fontFamily = ChakraPetchFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.4.sp
    ),
    titleMedium = TextStyle(
        fontFamily = ChakraPetchFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.3.sp
    ),
    titleSmall = TextStyle(
        fontFamily = ChakraPetchFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.5.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.3.sp
    ),
    labelMedium = TextStyle(
        fontFamily = JetBrainsMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.4.sp
    ),
    labelSmall = TextStyle(
        fontFamily = JetBrainsMonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.3.sp
    )
)

@Composable
fun NavaraDiagTheme(
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalTelemetryColors provides TelemetryColors()) {
        MaterialTheme(
            colorScheme = MotorsportDarkScheme,
            typography = NavaraTypography,
            content = content
        )
    }
}
