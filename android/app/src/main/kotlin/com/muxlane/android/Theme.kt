package com.muxlane.android

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import muxlane.protocol.AgentStatus

@Immutable
data class MuxColors(
    val isDark: Boolean,
    val canvas: Color,
    val bg0: Color,
    val bg1: Color,
    val bg2: Color,
    val bg3: Color,
    val line: Color,
    val controlLine: Color,
    val fg0: Color,
    val fg1: Color,
    val fg2: Color,
    val accent: Color,
    val onAccent: Color,
    val cobalt: Color,
    val accentBg: Color,
    val accentBorder: Color,
    val userSurface: Color,
    val userBorder: Color,
    val codeBg: Color,
    val codeHeader: Color,
    val green: Color,
    val greenBg: Color,
    val greenLine: Color,
    val yellow: Color,
    val warningBg: Color,
    val warningFg: Color,
    val warningLine: Color,
    val red: Color,
    val errorBg: Color,
    val errorFg: Color,
    val errorLine: Color,
    val scrim: Color,
)

@Immutable
data class TerminalPalette(
    val isDark: Boolean,
    val surface: Color,
    val dockBg: Color,
    val keycap: Color,
    val border: Color,
    val divider: Color,
    val foreground: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    val dangerBg: Color,
    val dangerBorder: Color,
    val dangerFg: Color,
    val ansi16: IntArray,
)

val LightMuxColors = MuxColors(
    isDark = false,
    canvas = Color(0xFFF1F3F5),
    bg0 = Color(0xFFF7F9FB),
    bg1 = Color(0xFFFFFFFF),
    bg2 = Color(0xFFEEF1F5),
    bg3 = Color(0xFFE4E9F0),
    line = Color(0xFFE5E8EE),
    controlLine = Color(0xFFCFD6E1),
    fg0 = Color(0xFF0F1115),
    fg1 = Color(0xFF3B3F46),
    fg2 = Color(0xFF5B616B),
    accent = Color(0xFF0F1115),
    onAccent = Color(0xFFFFFFFF),
    cobalt = Color(0xFF2563EB),
    accentBg = Color(0xFFEFF5FF),
    accentBorder = Color(0xFFB9D1FD),
    userSurface = Color(0xFFEDF4FF),
    userBorder = Color(0xFFC6DCFF),
    codeBg = Color(0xFFF7F9FC),
    codeHeader = Color(0xFFECEFF4),
    green = Color(0xFF15803D),
    greenBg = Color(0xFFECFDF3),
    greenLine = Color(0xFFBBF7D0),
    yellow = Color(0xFFB45309),
    warningBg = Color(0xFFFFFBEB),
    warningFg = Color(0xFF92400E),
    warningLine = Color(0xFFFCD34D),
    red = Color(0xFFDC2626),
    errorBg = Color(0xFFFEF2F2),
    errorFg = Color(0xFFB91C1C),
    errorLine = Color(0xFFFECACA),
    scrim = Color(0x80090C12),
)

val DarkMuxColors = MuxColors(
    isDark = true,
    canvas = Color(0xFF0A0C10),
    bg0 = Color(0xFF101318),
    bg1 = Color(0xFF151921),
    bg2 = Color(0xFF1C222D),
    bg3 = Color(0xFF242C3A),
    line = Color(0xFF262E3B),
    controlLine = Color(0xFF364152),
    fg0 = Color(0xFFF3F6FA),
    fg1 = Color(0xFFC8D0DC),
    fg2 = Color(0xFF94A0B2),
    accent = Color(0xFFF3F6FA),
    onAccent = Color(0xFF0D1016),
    cobalt = Color(0xFF60A5FA),
    accentBg = Color(0xFF17253D),
    accentBorder = Color(0xFF2A4673),
    userSurface = Color(0xFF182742),
    userBorder = Color(0xFF2B4978),
    codeBg = Color(0xFF0D1016),
    codeHeader = Color(0xFF161C26),
    green = Color(0xFF4ADE80),
    greenBg = Color(0xFF0F291E),
    greenLine = Color(0xFF1E563A),
    yellow = Color(0xFFFBBF24),
    warningBg = Color(0xFF2B210E),
    warningFg = Color(0xFFFCD34D),
    warningLine = Color(0xFF694D14),
    red = Color(0xFFF87171),
    errorBg = Color(0xFF2E1417),
    errorFg = Color(0xFFFCA5A5),
    errorLine = Color(0xFF7F262D),
    scrim = Color(0x99000000),
)

val LightTerminalPalette = TerminalPalette(
    isDark = false,
    surface = Color(0xFFFFFFFF),
    dockBg = Color(0xFFEEF1F5),
    keycap = Color(0xFFFFFFFF),
    border = Color(0xFFCFD6E1),
    divider = Color(0xFFE5E8EE),
    foreground = Color(0xFF0F1115),
    muted = Color(0xFF5B616B),
    accent = Color(0xFF2563EB),
    onAccent = Color(0xFFFFFFFF),
    dangerBg = Color(0xFFFEF2F2),
    dangerBorder = Color(0xFFFECACA),
    dangerFg = Color(0xFFB91C1C),
    ansi16 = intArrayOf(
        0xFF171A21.toInt(), 0xFFC81E1E.toInt(), 0xFF166534.toInt(), 0xFFA16207.toInt(),
        0xFF1D4ED8.toInt(), 0xFF7E22CE.toInt(), 0xFF0E7490.toInt(), 0xFF4B5563.toInt(),
        0xFF6B7280.toInt(), 0xFFDC2626.toInt(), 0xFF15803D.toInt(), 0xFFB45309.toInt(),
        0xFF2563EB.toInt(), 0xFF9333EA.toInt(), 0xFF0891B2.toInt(), 0xFF111827.toInt(),
    ),
)

val DarkTerminalPalette = TerminalPalette(
    isDark = true,
    surface = Color(0xFF0D1117),
    dockBg = Color(0xFF131922),
    keycap = Color(0xFF1C2431),
    border = Color(0xFF313C4E),
    divider = Color(0xFF242D3B),
    foreground = Color(0xFFE6EDF3),
    muted = Color(0xFF8B949E),
    accent = Color(0xFF60A5FA),
    onAccent = Color(0xFF0A0F1A),
    dangerBg = Color(0xFF2E1417),
    dangerBorder = Color(0xFF7F262D),
    dangerFg = Color(0xFFFCA5A5),
    ansi16 = intArrayOf(
        0xFF484F58.toInt(), 0xFFFF7B72.toInt(), 0xFF3FB950.toInt(), 0xFFD29922.toInt(),
        0xFF58A6FF.toInt(), 0xFFBC8CFF.toInt(), 0xFF39C5CF.toInt(), 0xFFB1BAC4.toInt(),
        0xFF6E7681.toInt(), 0xFFFFA198.toInt(), 0xFF56D364.toInt(), 0xFFE3B341.toInt(),
        0xFF79C0FF.toInt(), 0xFFD2A8FF.toInt(), 0xFF56D4DD.toInt(), 0xFFF0F6FC.toInt(),
    ),
)

object MuxSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
}

object MuxMotion {
    const val fastMs = 150
    const val standardMs = 220
    const val exitMs = 140
}

val LocalMuxColors = staticCompositionLocalOf { LightMuxColors }
val LocalTerminalPalette = staticCompositionLocalOf { LightTerminalPalette }
val LocalReducedMotion = staticCompositionLocalOf { false }

object MuxTheme {
    val colors: MuxColors
        @Composable
        @ReadOnlyComposable
        get() = LocalMuxColors.current

    val terminal: TerminalPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalTerminalPalette.current

    val reducedMotion: Boolean
        @Composable
        @ReadOnlyComposable
        get() = LocalReducedMotion.current
}

private val zeroRadius = CutCornerShape(0.dp)

private val squareShapes = Shapes(
    extraSmall = zeroRadius,
    small = zeroRadius,
    medium = zeroRadius,
    large = zeroRadius,
    extraLarge = zeroRadius,
)

private val cjkLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

@Suppress("DEPRECATION")
private val cjkPlatformStyle = PlatformTextStyle(includeFontPadding = false)

private fun editorialStyle(
    fontSize: Float,
    lineHeight: Float,
    fontWeight: FontWeight = FontWeight.Normal,
    letterSpacing: Float = 0f,
): TextStyle = TextStyle(
    fontSize = fontSize.sp,
    lineHeight = lineHeight.sp,
    fontWeight = fontWeight,
    letterSpacing = letterSpacing.sp,
    lineHeightStyle = cjkLineHeightStyle,
    platformStyle = cjkPlatformStyle,
)

private val typography = Typography(
    headlineSmall = editorialStyle(22f, 32f, FontWeight.Bold, -0.2f),
    titleLarge = editorialStyle(18f, 26f, FontWeight.SemiBold, -0.15f),
    titleMedium = editorialStyle(15f, 22f, FontWeight.SemiBold),
    bodyLarge = editorialStyle(15.5f, 24f),
    bodyMedium = editorialStyle(14.5f, 23f),
    bodySmall = editorialStyle(13f, 20f),
    labelLarge = editorialStyle(14f, 20f, FontWeight.SemiBold),
    labelMedium = editorialStyle(12.5f, 18f, FontWeight.Medium),
    labelSmall = editorialStyle(11.5f, 16f, FontWeight.Medium, 0.15f),
)

@Composable
fun resolveDarkTheme(mode: AppThemeMode): Boolean = when (mode) {
    AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    AppThemeMode.LIGHT -> false
    AppThemeMode.DARK -> true
}

@Composable
fun resolveTerminalDark(mode: TerminalThemeMode, appDark: Boolean): Boolean = when (mode) {
    TerminalThemeMode.MATCH_APP -> appDark
    TerminalThemeMode.LIGHT -> false
    TerminalThemeMode.DARK -> true
}

@Composable
fun MuxlaneTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    terminalThemeMode: TerminalThemeMode = TerminalThemeMode.MATCH_APP,
    content: @Composable () -> Unit,
) {
    val isDark = resolveDarkTheme(themeMode)
    val muxColors = if (isDark) DarkMuxColors else LightMuxColors
    val termDark = resolveTerminalDark(terminalThemeMode, isDark)
    val terminalPalette = if (termDark) DarkTerminalPalette else LightTerminalPalette
    val context = LocalContext.current
    val reducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }

    val materialColors = remember(muxColors) {
        if (muxColors.isDark) {
            darkColorScheme(
                primary = muxColors.accent,
                onPrimary = muxColors.onAccent,
                primaryContainer = muxColors.accentBg,
                onPrimaryContainer = muxColors.fg0,
                secondary = muxColors.cobalt,
                onSecondary = muxColors.onAccent,
                secondaryContainer = muxColors.bg2,
                onSecondaryContainer = muxColors.fg0,
                background = muxColors.bg1,
                onBackground = muxColors.fg0,
                surface = muxColors.bg1,
                onSurface = muxColors.fg0,
                surfaceVariant = muxColors.bg0,
                onSurfaceVariant = muxColors.fg2,
                outline = muxColors.controlLine,
                outlineVariant = muxColors.line,
                error = muxColors.red,
                onError = Color.White,
            )
        } else {
            lightColorScheme(
                primary = muxColors.accent,
                onPrimary = muxColors.onAccent,
                primaryContainer = muxColors.accentBg,
                onPrimaryContainer = muxColors.fg0,
                secondary = muxColors.cobalt,
                onSecondary = Color.White,
                secondaryContainer = muxColors.bg2,
                onSecondaryContainer = muxColors.fg0,
                background = muxColors.bg1,
                onBackground = muxColors.fg0,
                surface = muxColors.bg1,
                onSurface = muxColors.fg0,
                surfaceVariant = muxColors.bg0,
                onSurfaceVariant = muxColors.fg2,
                outline = muxColors.controlLine,
                outlineVariant = muxColors.line,
                error = muxColors.red,
                onError = Color.White,
            )
        }
    }

    CompositionLocalProvider(
        LocalMuxColors provides muxColors,
        LocalTerminalPalette provides terminalPalette,
        LocalReducedMotion provides reducedMotion,
    ) {
        MaterialTheme(
            colorScheme = materialColors,
            shapes = squareShapes,
            typography = typography,
            content = content,
        )
    }
}

internal fun statusColor(status: AgentStatus, colors: MuxColors): Color = when (status) {
    AgentStatus.WORKING -> colors.cobalt
    AgentStatus.BLOCKED -> colors.yellow
    AgentStatus.DONE -> colors.green
    AgentStatus.FAILED -> colors.red
    else -> colors.fg2
}

val Square = RectangleShape
val MonoFamily = FontFamily.Monospace
val TabularNumberFeature = "tnum"
