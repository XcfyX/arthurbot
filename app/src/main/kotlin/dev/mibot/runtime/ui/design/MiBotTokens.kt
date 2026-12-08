package dev.mibot.runtime.ui.design

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class MiBotThemeMode {
    LIGHT,
    DARK,
}

@Immutable
data class MiBotColors(
    val isDark: Boolean,
    val surfaceCanvas: Color,
    val surfaceCard: Color,
    val surfaceSunken: Color,
    val surfaceBar: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val borderSubtle: Color,
    val borderStrong: Color,
    val accentPrimary: Color,
    val accentContainer: Color,
    val onAccentPrimary: Color,
    val statusOnline: Color,
    val statusOnlineContainer: Color,
    val statusStale: Color,
    val statusStaleContainer: Color,
    val statusWarning: Color,
    val statusWarningContainer: Color,
    val statusDanger: Color,
    val statusDangerContainer: Color,
    val onStatusDanger: Color,
    val statusOffline: Color,
    val statusOfflineContainer: Color,
)

val LightMiBotColors = MiBotColors(
    isDark = false,
    surfaceCanvas = Color(0xFFF4F6F8),
    surfaceCard = Color(0xFFFFFFFF),
    surfaceSunken = Color(0xFFEBF0F4),
    surfaceBar = Color(0xFFFFFFFF),
    textPrimary = Color(0xFF111827),
    textSecondary = Color(0xFF4B5563),
    textMuted = Color(0xFF6B7280),
    borderSubtle = Color(0xFFDCE2E8),
    borderStrong = Color(0xFF94A3B8),
    accentPrimary = Color(0xFF1D4ED8),
    accentContainer = Color(0xFFDBEAFE),
    onAccentPrimary = Color(0xFFFFFFFF),
    statusOnline = Color(0xFF15803D),
    statusOnlineContainer = Color(0xFFDCFCE7),
    statusStale = Color(0xFFB45309),
    statusStaleContainer = Color(0xFFFEF3C7),
    statusWarning = Color(0xFFC2410C),
    statusWarningContainer = Color(0xFFFFEDD5),
    statusDanger = Color(0xFFDC2626),
    statusDangerContainer = Color(0xFFFEE2E2),
    onStatusDanger = Color(0xFFFFFFFF),
    statusOffline = Color(0xFF64748B),
    statusOfflineContainer = Color(0xFFF1F5F9),
)

val DarkMiBotColors = MiBotColors(
    isDark = true,
    surfaceCanvas = Color(0xFF101317),
    surfaceCard = Color(0xFF181D24),
    surfaceSunken = Color(0xFF0C0F12),
    surfaceBar = Color(0xFF141920),
    textPrimary = Color(0xFFF3F4F6),
    textSecondary = Color(0xFF9CA3AF),
    textMuted = Color(0xFF6B7280),
    borderSubtle = Color(0xFF27303C),
    borderStrong = Color(0xFF475569),
    accentPrimary = Color(0xFF3B82F6),
    accentContainer = Color(0xFF1E3A5F),
    onAccentPrimary = Color(0xFFFFFFFF),
    statusOnline = Color(0xFF22C55E),
    statusOnlineContainer = Color(0xFF122B1E),
    statusStale = Color(0xFFF59E0B),
    statusStaleContainer = Color(0xFF2E220D),
    statusWarning = Color(0xFFFB923C),
    statusWarningContainer = Color(0xFF321D11),
    statusDanger = Color(0xFFEF4444),
    statusDangerContainer = Color(0xFF341618),
    onStatusDanger = Color(0xFFFFFFFF),
    statusOffline = Color(0xFF64748B),
    statusOfflineContainer = Color(0xFF1E242C),
)

@Immutable
data class MiBotTypography(
    val barTitle: TextStyle = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    val sectionTitle: TextStyle = TextStyle(
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    val body: TextStyle = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
    ),
    val label: TextStyle = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    ),
    val caption: TextStyle = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Normal,
    ),
    val telemetryLg: TextStyle = TextStyle(
        fontSize = 18.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    val telemetrySm: TextStyle = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
)

object MiBotSpacing {
    val xxs: Dp = 4.dp
    val xs: Dp = 8.dp
    val sm: Dp = 12.dp
    val md: Dp = 16.dp
    val lg: Dp = 24.dp

    val touchMin: Dp = 44.dp
    val touchCritical: Dp = 56.dp
    val topBarHeight: Dp = 44.dp
    val recoveryBannerHeight: Dp = 40.dp
    val navRailWidth: Dp = 68.dp
    val navBottomHeight: Dp = 56.dp
}

object MiBotRadius {
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val full: Dp = 999.dp
}

val LocalMiBotColors = staticCompositionLocalOf { LightMiBotColors }
val LocalMiBotTypography = staticCompositionLocalOf { MiBotTypography() }

object MiBotTheme {
    val colors: MiBotColors
        @Composable
        @ReadOnlyComposable
        get() = LocalMiBotColors.current

    val typography: MiBotTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalMiBotTypography.current
}

/**
 * L1 控制台主题包装器。L0 脸面页使用独立的纯黑冻结调色板，不套用此主题色。
 */
@Composable
fun MiBotTheme(
    mode: MiBotThemeMode = MiBotThemeMode.LIGHT,
    content: @Composable () -> Unit,
) {
    val colors = if (mode == MiBotThemeMode.DARK) DarkMiBotColors else LightMiBotColors
    val typography = MiBotTypography()
    val materialScheme = if (colors.isDark) {
        darkColorScheme(
            primary = colors.accentPrimary,
            onPrimary = colors.onAccentPrimary,
            primaryContainer = colors.accentContainer,
            onPrimaryContainer = colors.textPrimary,
            background = colors.surfaceCanvas,
            onBackground = colors.textPrimary,
            surface = colors.surfaceCard,
            onSurface = colors.textPrimary,
            surfaceVariant = colors.surfaceSunken,
            onSurfaceVariant = colors.textSecondary,
            outline = colors.borderSubtle,
            outlineVariant = colors.borderStrong,
            error = colors.statusDanger,
            onError = colors.onStatusDanger,
            errorContainer = colors.statusDangerContainer,
            onErrorContainer = colors.statusDanger,
        )
    } else {
        lightColorScheme(
            primary = colors.accentPrimary,
            onPrimary = colors.onAccentPrimary,
            primaryContainer = colors.accentContainer,
            onPrimaryContainer = colors.accentPrimary,
            background = colors.surfaceCanvas,
            onBackground = colors.textPrimary,
            surface = colors.surfaceCard,
            onSurface = colors.textPrimary,
            surfaceVariant = colors.surfaceSunken,
            onSurfaceVariant = colors.textSecondary,
            outline = colors.borderSubtle,
            outlineVariant = colors.borderStrong,
            error = colors.statusDanger,
            onError = colors.onStatusDanger,
            errorContainer = colors.statusDangerContainer,
            onErrorContainer = colors.statusDanger,
        )
    }
    val materialTypography = Typography(
        titleMedium = typography.sectionTitle,
        titleSmall = typography.barTitle,
        bodyMedium = typography.body,
        bodySmall = typography.caption,
        labelLarge = typography.label,
        labelMedium = typography.label,
        labelSmall = typography.caption,
    )

    CompositionLocalProvider(
        LocalMiBotColors provides colors,
        LocalMiBotTypography provides typography,
    ) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = materialTypography,
            content = content,
        )
    }
}
