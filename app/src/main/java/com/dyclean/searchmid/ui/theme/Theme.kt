package com.dyclean.searchmid.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dyclean.searchmid.model.DarkThemeMode
import com.dyclean.searchmid.model.ThemePalette

// ---------------------------------------------------------------------------
// 1. 语义状态色系统（高对比度，自适应深浅主题）
// ---------------------------------------------------------------------------
@Immutable
data class DySemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val info: Color,
    val onInfo: Color,
    val infoContainer: Color,
    val onInfoContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val isDark: Boolean
)

private val LightSemanticColors = DySemanticColors(
    success = Color(0xFF0A8754),
    onSuccess = Color.White,
    successContainer = Color(0xFFC8F7DF),
    onSuccessContainer = Color(0xFF043822),
    info = Color(0xFF0277BD),
    onInfo = Color.White,
    infoContainer = Color(0xFFD6EEFF),
    onInfoContainer = Color(0xFF042D4A),
    warning = Color(0xFFB45309),
    onWarning = Color.White,
    warningContainer = Color(0xFFFEF0C7),
    onWarningContainer = Color(0xFF451A03),
    isDark = false
)

private val DarkSemanticColors = DySemanticColors(
    success = Color(0xFF4CE0A8),
    onSuccess = Color(0xFF003824),
    successContainer = Color(0xFF0B3B2B),
    onSuccessContainer = Color(0xFFA7F7D4),
    info = Color(0xFF60C8FF),
    onInfo = Color(0xFF00334D),
    infoContainer = Color(0xFF0B2F47),
    onInfoContainer = Color(0xFFBEE7FF),
    warning = Color(0xFFFFC15E),
    onWarning = Color(0xFF422600),
    warningContainer = Color(0xFF3E2908),
    onWarningContainer = Color(0xFFFFE0A6),
    isDark = true
)

val LocalDySemanticColors = staticCompositionLocalOf { DarkSemanticColors }

object DyThemeTokens {
    val semantic: DySemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalDySemanticColors.current
}

// ---------------------------------------------------------------------------
// 2. 4 套精选 Material 3 Expressive 调色板（Emerald / Cyan / Amber / Violet）
// ---------------------------------------------------------------------------
private val EmeraldLight = lightColorScheme(
    primary = Color(0xFF006C4C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF8BF8C6),
    onPrimaryContainer = Color(0xFF002114),
    secondary = Color(0xFF00658E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFC7E7FF),
    onSecondaryContainer = Color(0xFF001E2E),
    tertiary = Color(0xFF8D4E00),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDCBE),
    onTertiaryContainer = Color(0xFF2D1600),
    background = Color(0xFFF4FAF5),
    onBackground = Color(0xFF141D18),
    surface = Color(0xFFF8FCF9),
    onSurface = Color(0xFF141D18),
    surfaceVariant = Color(0xFFDCE5DD),
    onSurfaceVariant = Color(0xFF404943),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F6F1),
    surfaceContainer = Color(0xFFEAF0EB),
    surfaceContainerHigh = Color(0xFFE4EAE5),
    surfaceContainerHighest = Color(0xFFDEE4DF),
    outline = Color(0xFF707973),
    outlineVariant = Color(0xFFC0C9C1),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

private val EmeraldDark = darkColorScheme(
    primary = Color(0xFF6EDBA9),
    onPrimary = Color(0xFF003825),
    primaryContainer = Color(0xFF005138),
    onPrimaryContainer = Color(0xFF8BF8C6),
    secondary = Color(0xFF85CFFF),
    onSecondary = Color(0xFF00344C),
    secondaryContainer = Color(0xFF004C6C),
    onSecondaryContainer = Color(0xFFC7E7FF),
    tertiary = Color(0xFFFFB870),
    onTertiary = Color(0xFF4A2800),
    tertiaryContainer = Color(0xFF693B00),
    onTertiaryContainer = Color(0xFFFFDCBE),
    background = Color(0xFF0D1410),
    onBackground = Color(0xFFE0E6E0),
    surface = Color(0xFF101713),
    onSurface = Color(0xFFE0E6E0),
    surfaceVariant = Color(0xFF3E4942),
    onSurfaceVariant = Color(0xFFBFC9C1),
    surfaceContainerLowest = Color(0xFF090F0C),
    surfaceContainerLow = Color(0xFF151E19),
    surfaceContainer = Color(0xFF19221D),
    surfaceContainerHigh = Color(0xFF232D27),
    surfaceContainerHighest = Color(0xFF2D3832),
    outline = Color(0xFF89938C),
    outlineVariant = Color(0xFF3E4942),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val CyanLight = lightColorScheme(
    primary = Color(0xFF00648B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFC4E7FF),
    onPrimaryContainer = Color(0xFF001E2D),
    secondary = Color(0xFF006B58),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFF9CF4DC),
    onSecondaryContainer = Color(0xFF002019),
    tertiary = Color(0xFF5D5791),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE4DFFF),
    onTertiaryContainer = Color(0xFF191249),
    background = Color(0xFFF3F8FC),
    onBackground = Color(0xFF141C22),
    surface = Color(0xFFF7FAFD),
    onSurface = Color(0xFF141C22),
    surfaceVariant = Color(0xFFDCE3EB),
    onSurfaceVariant = Color(0xFF404850),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEEF4F9),
    surfaceContainer = Color(0xFFE8EEF4),
    surfaceContainerHigh = Color(0xFFE2E9EF),
    surfaceContainerHighest = Color(0xFFDCE3E9),
    outline = Color(0xFF707880),
    outlineVariant = Color(0xFFC0C7D0),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

private val CyanDark = darkColorScheme(
    primary = Color(0xFF7BD0FF),
    onPrimary = Color(0xFF00344A),
    primaryContainer = Color(0xFF004C6B),
    onPrimaryContainer = Color(0xFFC4E7FF),
    secondary = Color(0xFF7ED8C0),
    onSecondary = Color(0xFF00382D),
    secondaryContainer = Color(0xFF005142),
    onSecondaryContainer = Color(0xFF9CF4DC),
    tertiary = Color(0xFFC6BFFF),
    onTertiary = Color(0xFF2F285F),
    tertiaryContainer = Color(0xFF453F77),
    onTertiaryContainer = Color(0xFFE4DFFF),
    background = Color(0xFF0C1217),
    onBackground = Color(0xFFDFE5EC),
    surface = Color(0xFF10161C),
    onSurface = Color(0xFFDFE5EC),
    surfaceVariant = Color(0xFF3F4852),
    onSurfaceVariant = Color(0xFFC0C8D2),
    surfaceContainerLowest = Color(0xFF080D12),
    surfaceContainerLow = Color(0xFF141C24),
    surfaceContainer = Color(0xFF182129),
    surfaceContainerHigh = Color(0xFF222B35),
    surfaceContainerHighest = Color(0xFF2D3640),
    outline = Color(0xFF8A929C),
    outlineVariant = Color(0xFF3F4852),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val AmberLight = lightColorScheme(
    primary = Color(0xFF8A4F00),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDCBA),
    onPrimaryContainer = Color(0xFF2C1600),
    secondary = Color(0xFF705B3E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFCDFB9),
    onSecondaryContainer = Color(0xFF271904),
    tertiary = Color(0xFF0E6C4D),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFF9EF6CE),
    onTertiaryContainer = Color(0xFF002115),
    background = Color(0xFFFCF7F1),
    onBackground = Color(0xFF1F1B16),
    surface = Color(0xFFFFFAF5),
    onSurface = Color(0xFF1F1B16),
    surfaceVariant = Color(0xFFEDE0D4),
    onSurfaceVariant = Color(0xFF4F4539),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F1EA),
    surfaceContainer = Color(0xFFF2EBE3),
    surfaceContainerHigh = Color(0xFFECE5DC),
    surfaceContainerHighest = Color(0xFFE6DFD6),
    outline = Color(0xFF817567),
    outlineVariant = Color(0xFFD2C4B4),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

private val AmberDark = darkColorScheme(
    primary = Color(0xFFFFB86B),
    onPrimary = Color(0xFF492800),
    primaryContainer = Color(0xFF693B00),
    onPrimaryContainer = Color(0xFFFFDCBA),
    secondary = Color(0xFFDFC39F),
    onSecondary = Color(0xFF3E2D15),
    secondaryContainer = Color(0xFF574429),
    onSecondaryContainer = Color(0xFFFCDFB9),
    tertiary = Color(0xFF82D9B3),
    onTertiary = Color(0xFF003825),
    tertiaryContainer = Color(0xFF005139),
    onTertiaryContainer = Color(0xFF9EF6CE),
    background = Color(0xFF16110C),
    onBackground = Color(0xFFEBE1D8),
    surface = Color(0xFF1A140E),
    onSurface = Color(0xFFEBE1D8),
    surfaceVariant = Color(0xFF4F4539),
    onSurfaceVariant = Color(0xFFD2C4B4),
    surfaceContainerLowest = Color(0xFF100B07),
    surfaceContainerLow = Color(0xFF211A13),
    surfaceContainer = Color(0xFF261E17),
    surfaceContainerHigh = Color(0xFF312820),
    surfaceContainerHighest = Color(0xFF3C332A),
    outline = Color(0xFF9B8F80),
    outlineVariant = Color(0xFF4F4539),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val VioletLight = lightColorScheme(
    primary = Color(0xFF654EA3),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE9DDFF),
    onPrimaryContainer = Color(0xFF21005E),
    secondary = Color(0xFF006780),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFBBEAFF),
    onSecondaryContainer = Color(0xFF001F29),
    tertiary = Color(0xFF7D5260),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D),
    background = Color(0xFFF9F6FD),
    onBackground = Color(0xFF1C1B21),
    surface = Color(0xFFFCF9FF),
    onSurface = Color(0xFF1C1B21),
    surfaceVariant = Color(0xFFE6E0EC),
    onSurfaceVariant = Color(0xFF48454F),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF3EFF8),
    surfaceContainer = Color(0xFFEDE9F3),
    surfaceContainerHigh = Color(0xFFE7E3ED),
    surfaceContainerHighest = Color(0xFFE1DDE7),
    outline = Color(0xFF797580),
    outlineVariant = Color(0xFFC9C4D0),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

private val VioletDark = darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF361E72),
    primaryContainer = Color(0xFF4D368A),
    onPrimaryContainer = Color(0xFFE9DDFF),
    secondary = Color(0xFF67D4F5),
    onSecondary = Color(0xFF003544),
    secondaryContainer = Color(0xFF004E62),
    onSecondaryContainer = Color(0xFFBBEAFF),
    tertiary = Color(0xFFEFB8C8),
    onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4),
    background = Color(0xFF121017),
    onBackground = Color(0xFFE5E0EA),
    surface = Color(0xFF15131B),
    onSurface = Color(0xFFE5E0EA),
    surfaceVariant = Color(0xFF48454F),
    onSurfaceVariant = Color(0xFFC9C4D0),
    surfaceContainerLowest = Color(0xFF0C0A10),
    surfaceContainerLow = Color(0xFF1B1922),
    surfaceContainer = Color(0xFF201D27),
    surfaceContainerHigh = Color(0xFF2A2732),
    surfaceContainerHighest = Color(0xFF35323D),
    outline = Color(0xFF938F9A),
    outlineVariant = Color(0xFF48454F),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

@Immutable
data class PaletteSwatch(
    val primary: Color,
    val secondary: Color,
    val tertiary: Color,
    val container: Color
)

fun paletteSwatch(palette: ThemePalette, isDark: Boolean): PaletteSwatch {
    val scheme = when (palette) {
        ThemePalette.EMERALD -> if (isDark) EmeraldDark else EmeraldLight
        ThemePalette.CYAN -> if (isDark) CyanDark else CyanLight
        ThemePalette.AMBER -> if (isDark) AmberDark else AmberLight
        ThemePalette.VIOLET -> if (isDark) VioletDark else VioletLight
    }
    return PaletteSwatch(
        primary = scheme.primary,
        secondary = scheme.secondary,
        tertiary = scheme.tertiary,
        container = scheme.primaryContainer
    )
}

private fun ColorScheme.toAmoled(): ColorScheme = copy(
    background = Color(0xFF000000),
    surface = Color(0xFF000000),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0A0C0F),
    surfaceContainer = Color(0xFF111419),
    surfaceContainerHigh = Color(0xFF191D24),
    surfaceContainerHighest = Color(0xFF222730),
    outlineVariant = Color(0xFF242933)
)

// ---------------------------------------------------------------------------
// 3. Material 3 Expressive 2026 排版与 Emphasized 字体层级
// ---------------------------------------------------------------------------
private val BaseFont = FontFamily.SansSerif
private val MonoFont = FontFamily.Monospace

val ExpressiveTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Normal,
        fontSize = 52.sp,
        lineHeight = 60.sp,
        letterSpacing = (-0.5).sp
    ),
    displayMedium = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 40.sp,
        lineHeight = 46.sp,
        letterSpacing = (-0.4).sp
    ),
    displaySmall = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.25).sp
    ),
    headlineLarge = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.2).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.1).sp
    ),
    headlineSmall = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleLarge = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp
    ),
    titleMedium = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Normal,
        fontSize = 15.5.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.5.sp
    ),
    bodySmall = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp
    ),
    labelLarge = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = MonoFont,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp
    ),
    // Emphasized 层级：用于 Expressive 大数字、大标题与关键胶囊标签
    displayLargeEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 52.sp,
        lineHeight = 58.sp,
        letterSpacing = (-0.75).sp
    ),
    displayMediumEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 40.sp,
        lineHeight = 46.sp,
        letterSpacing = (-0.5).sp
    ),
    displaySmallEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.4).sp
    ),
    headlineLargeEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.3).sp
    ),
    headlineMediumEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.25).sp
    ),
    headlineSmallEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.15).sp
    ),
    titleLargeEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleMediumEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmallEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLargeEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Medium,
        fontSize = 15.5.sp,
        lineHeight = 22.sp
    ),
    bodyMediumEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 19.5.sp
    ),
    bodySmallEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 17.sp
    ),
    labelLargeEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelMediumEmphasized = TextStyle(
        fontFamily = BaseFont,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmallEmphasized = TextStyle(
        fontFamily = MonoFont,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 15.sp
    )
)

// ---------------------------------------------------------------------------
// 4. Material 3 Expressive 8 阶形状体系
// ---------------------------------------------------------------------------
val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
    largeIncreased = RoundedCornerShape(28.dp),
    extraLargeIncreased = RoundedCornerShape(32.dp),
    extraExtraLarge = RoundedCornerShape(40.dp)
)

@Composable
fun resolveDarkTheme(mode: DarkThemeMode): Boolean {
    val systemDark = isSystemInDarkTheme()
    return when (mode) {
        DarkThemeMode.SYSTEM -> systemDark
        DarkThemeMode.LIGHT -> false
        DarkThemeMode.DARK, DarkThemeMode.AMOLED -> true
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DyCleanTheme(
    palette: ThemePalette = ThemePalette.EMERALD,
    darkThemeMode: DarkThemeMode = DarkThemeMode.SYSTEM,
    useDynamicColor: Boolean = true,
    useExpressiveMotion: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val isDark = resolveDarkTheme(darkThemeMode)
    val isAmoled = darkThemeMode == DarkThemeMode.AMOLED

    val colorScheme = remember(palette, isDark, isAmoled, useDynamicColor, context) {
        val base = if (useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else {
            when (palette) {
                ThemePalette.EMERALD -> if (isDark) EmeraldDark else EmeraldLight
                ThemePalette.CYAN -> if (isDark) CyanDark else CyanLight
                ThemePalette.AMBER -> if (isDark) AmberDark else AmberLight
                ThemePalette.VIOLET -> if (isDark) VioletDark else VioletLight
            }
        }
        if (isAmoled && isDark) base.toAmoled() else base
    }

    val semanticColors = if (isDark) DarkSemanticColors else LightSemanticColors
    val motionScheme = remember(useExpressiveMotion) {
        if (useExpressiveMotion) MotionScheme.expressive() else MotionScheme.standard()
    }

    CompositionLocalProvider(LocalDySemanticColors provides semanticColors) {
        if (useExpressiveMotion) {
            MaterialExpressiveTheme(
                colorScheme = colorScheme,
                motionScheme = motionScheme,
                shapes = ExpressiveShapes,
                typography = ExpressiveTypography,
                content = content
            )
        } else {
            MaterialTheme(
                colorScheme = colorScheme,
                motionScheme = motionScheme,
                shapes = ExpressiveShapes,
                typography = ExpressiveTypography,
                content = content
            )
        }
    }
}
