package com.helmet.guard.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val GuardNavy = Color(0xFF103783)
val GuardBlue = Color(0xFF2463FA)
val GuardOcean = Color(0xFF1489B8)
val GuardCyan = Color(0xFF0A8794)
val GuardGreen = Color(0xFF12875C)
val GuardOrange = Color(0xFFD97706)
val GuardRed = Color(0xFFDC2646)
val GuardPurple = Color(0xFF6D4AFF)
val Ink = Color(0xFF0F1F3A)
val SlateMuted = Color(0xFF52637E)
val Cloud = Color(0xFFF2F6FC)

val GuardHeroGradient = Brush.linearGradient(
    listOf(Color(0xFF103888), Color(0xFF2563FA), Color(0xFF1589B8))
)

val GuardSubtleHeroGradient = Brush.linearGradient(
    listOf(Color(0xFF133B8A), Color(0xFF1F5CE8), Color(0xFF147FA8))
)

private val LightColors = lightColorScheme(
    primary = GuardBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDEE9FF),
    onPrimaryContainer = Color(0xFF0A2B6E),
    secondary = GuardCyan,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDFEAFF),
    onSecondaryContainer = Color(0xFF103783),
    tertiary = GuardOrange,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFEDD5),
    onTertiaryContainer = Color(0xFF7C2D12),
    error = GuardRed,
    onError = Color.White,
    errorContainer = Color(0xFFFFE4E8),
    onErrorContainer = Color(0xFF881337),
    background = Cloud,
    onBackground = Ink,
    surface = Color.White,
    onSurface = Ink,
    surfaceVariant = Color(0xFFE7EEF9),
    onSurfaceVariant = SlateMuted,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7FAFF),
    surfaceContainer = Color(0xFFEEF3FB),
    surfaceContainerHigh = Color(0xFFE6EDF8),
    surfaceContainerHighest = Color(0xFFDCE6F5),
    outline = Color(0xFF9AA9C2),
    outlineVariant = Color(0xFFDCE5F2)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FB2FF),
    onPrimary = Color(0xFF002C6F),
    primaryContainer = Color(0xFF16439C),
    onPrimaryContainer = Color(0xFFDCE7FF),
    secondary = Color(0xFF5AD5DF),
    onSecondary = Color(0xFF00363B),
    secondaryContainer = Color(0xFF19355E),
    onSecondaryContainer = Color(0xFFD5E4FF),
    tertiary = Color(0xFFFFB866),
    onTertiary = Color(0xFF4A2800),
    tertiaryContainer = Color(0xFF693C00),
    onTertiaryContainer = Color(0xFFFFDDB8),
    error = Color(0xFFFF8A9A),
    onError = Color(0xFF680019),
    errorContainer = Color(0xFF5C1123),
    onErrorContainer = Color(0xFFFFD9DE),
    background = Color(0xFF09111F),
    onBackground = Color(0xFFE6EEF9),
    surface = Color(0xFF111C2E),
    onSurface = Color(0xFFE6EEF9),
    surfaceVariant = Color(0xFF1B2A42),
    onSurfaceVariant = Color(0xFF9FB0CB),
    surfaceContainerLowest = Color(0xFF0B1424),
    surfaceContainerLow = Color(0xFF111C2E),
    surfaceContainer = Color(0xFF152238),
    surfaceContainerHigh = Color(0xFF1B2B45),
    surfaceContainerHighest = Color(0xFF233654),
    outline = Color(0xFF6E809D),
    outlineVariant = Color(0xFF23344E)
)

private val GuardTypography = Typography(
    displaySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 25.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.5.sp, lineHeight = 21.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 19.sp),
    bodyLarge = TextStyle(fontSize = 15.5.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, lineHeight = 18.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp)
)

@Composable
fun HelmetGuardTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = GuardTypography,
        content = content
    )
}
