package io.sholdon.tgwsproxy.ui.theme

import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class ExtendedColors(
    val success: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val heroStart: Color,
    val heroEnd: Color,
)

private val LightScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF2C56DA),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE2FF),
    onPrimaryContainer = Color(0xFF0C2477),
    inversePrimary = Color(0xFFB4C3FF),
    secondary = Color(0xFF566079),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDDE3F7),
    onSecondaryContainer = Color(0xFF121B2E),
    tertiary = Color(0xFF96502A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDCCB),
    onTertiaryContainer = Color(0xFF341200),
    background = Color(0xFFF7F8FD),
    onBackground = Color(0xFF171B24),
    surface = Color(0xFFF7F8FD),
    onSurface = Color(0xFF171B24),
    surfaceVariant = Color(0xFFE1E7F4),
    onSurfaceVariant = Color(0xFF444C5D),
    surfaceTint = Color(0xFF2C56DA),
    inverseSurface = Color(0xFF2C303A),
    inverseOnSurface = Color(0xFFF1F4FB),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF747D90),
    outlineVariant = Color(0xFFC4CCDD),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFF7F8FD),
    surfaceDim = Color(0xFFD7DEEF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF1F4FB),
    surfaceContainer = Color(0xFFE9EEF8),
    surfaceContainerHigh = Color(0xFFE1E7F4),
    surfaceContainerHighest = Color(0xFFD7DEEF),
    primaryFixed = Color(0xFFDCE2FF),
    primaryFixedDim = Color(0xFFB4C3FF),
    onPrimaryFixed = Color(0xFF0C2477),
    onPrimaryFixedVariant = Color(0xFF1B3D9C),
    secondaryFixed = Color(0xFFDDE3F7),
    secondaryFixedDim = Color(0xFFBDC6E0),
    onSecondaryFixed = Color(0xFF121B2E),
    onSecondaryFixedVariant = Color(0xFF3A445B),
    tertiaryFixed = Color(0xFFFFDCCB),
    tertiaryFixedDim = Color(0xFFE8B69E),
    onTertiaryFixed = Color(0xFF341200),
    onTertiaryFixedVariant = Color(0xFF74381A),
)

private val DarkScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFB4C3FF),
    onPrimary = Color(0xFF0A2672),
    primaryContainer = Color(0xFF1B3D9C),
    onPrimaryContainer = Color(0xFFDCE2FF),
    inversePrimary = Color(0xFF2C56DA),
    secondary = Color(0xFFBDC6E0),
    onSecondary = Color(0xFF263047),
    secondaryContainer = Color(0xFF2B354A),
    onSecondaryContainer = Color(0xFFDDE3F7),
    tertiary = Color(0xFFFFB693),
    onTertiary = Color(0xFF522300),
    tertiaryContainer = Color(0xFF74381A),
    onTertiaryContainer = Color(0xFFFFDCCB),
    background = Color(0xFF0D1117),
    onBackground = Color(0xFFE5E9F2),
    surface = Color(0xFF0D1117),
    onSurface = Color(0xFFE5E9F2),
    surfaceVariant = Color(0xFF232B38),
    onSurfaceVariant = Color(0xFFB5BECF),
    surfaceTint = Color(0xFFB4C3FF),
    inverseSurface = Color(0xFFE5E9F2),
    inverseOnSurface = Color(0xFF1C232E),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF5C1A16),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF8A94A8),
    outlineVariant = Color(0xFF3A4352),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF333B48),
    surfaceDim = Color(0xFF0D1117),
    surfaceContainerLowest = Color(0xFF090C11),
    surfaceContainerLow = Color(0xFF131820),
    surfaceContainer = Color(0xFF161C25),
    surfaceContainerHigh = Color(0xFF1C232E),
    surfaceContainerHighest = Color(0xFF232B38),
    primaryFixed = Color(0xFFDCE2FF),
    primaryFixedDim = Color(0xFFB4C3FF),
    onPrimaryFixed = Color(0xFF0C2477),
    onPrimaryFixedVariant = Color(0xFF1B3D9C),
    secondaryFixed = Color(0xFFDDE3F7),
    secondaryFixedDim = Color(0xFFBDC6E0),
    onSecondaryFixed = Color(0xFF121B2E),
    onSecondaryFixedVariant = Color(0xFF3A445B),
    tertiaryFixed = Color(0xFFFFDCCB),
    tertiaryFixedDim = Color(0xFFE8B69E),
    onTertiaryFixed = Color(0xFF341200),
    onTertiaryFixedVariant = Color(0xFF74381A),
)

private val LightExtended = ExtendedColors(
    success = Color(0xFF1B6E42),
    successContainer = Color(0xFFC7F0D8),
    onSuccessContainer = Color(0xFF032A16),
    warning = Color(0xFFB4650F),
    heroStart = Color(0xFFDCE2FF),
    heroEnd = Color(0xFFE9ECFF),
)

private val DarkExtended = ExtendedColors(
    success = Color(0xFF7BDB9F),
    successContainer = Color(0xFF12452A),
    onSuccessContainer = Color(0xFFB9F3CE),
    warning = Color(0xFFE39A3B),
    heroStart = Color(0xFF1B3D9C),
    heroEnd = Color(0xFF2247AE),
)

val LocalExtendedColors = staticCompositionLocalOf { LightExtended }

object TgColors {
    val ext: ExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalExtendedColors.current
}

private val TgTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 31.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.6).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.1).sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.1.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.3.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
)

@Composable
fun TgWsTheme(
    darkTheme: Boolean,
    dynamicColor: Boolean,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val useDynamic = dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val scheme: ColorScheme
    val ext: ExtendedColors
    if (useDynamic) {
        scheme = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        val base = if (darkTheme) DarkExtended else LightExtended
        ext = if (darkTheme) {
            base.copy(
                heroStart = scheme.primaryContainer,
                heroEnd = lerp(scheme.primaryContainer, scheme.primary, 0.12f),
            )
        } else {
            base.copy(
                heroStart = scheme.primaryContainer,
                heroEnd = lerp(scheme.primaryContainer, Color.White, 0.35f),
            )
        }
    } else {
        scheme = if (darkTheme) DarkScheme else LightScheme
        ext = if (darkTheme) DarkExtended else LightExtended
    }

    CompositionLocalProvider(LocalExtendedColors provides ext) {
        MaterialTheme(
            colorScheme = scheme,
            typography = TgTypography,
            content = content,
        )
    }
}
