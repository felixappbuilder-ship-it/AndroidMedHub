package com.medhurb.app.ui.theme

import android.app.Activity
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay

// ============================================================================
// 1. CORE PALETTE & DESIGN TOKENS
// ============================================================================

object MedvixPalette {
    // Brand Accent
    val Accent = Color(0xFF2563EB)
    val AccentLight = Color(0xFF3B82F6)
    val AccentDark = Color(0xFF1D4ED8)
    val AccentSoft = Color(0x1F2563EB)
    val SplashBadgeBlue = Color(0xFF60A5FA)

    // Semantic Status
    val Success = Color(0xFF10B981)
    val SuccessSoft = Color(0x1F10B981)
    val Warning = Color(0xFFF59E0B)
    val WarningSoft = Color(0x1FF59E0B)
    val Danger = Color(0xFFEF4444)
    val DangerDark = Color(0xFFDC2626)
    val DangerSoft = Color(0x1FEF4444)

    // Extended Domain Icon Palette
    val IconInfo = Color(0xFF0891B2)
    val IconPurple = Color(0xFF8B5CF6)
    val IconGold = Color(0xFFEAB308)
    val IconMoney = Color(0xFF059669)
    val IconOrange = Color(0xFFF97316)
    val IconPink = Color(0xFFEC4899)
    val IconSlate = Color(0xFF64748B)

    // Light Surfaces & Text
    val LightBgPrimary = Color(0xFFF8FAFC)
    val LightBgSecondary = Color(0xFFFFFFFF)
    val LightBgCard = Color(0xFFFFFFFF)
    val LightTextPrimary = Color(0xFF0F172A)
    val LightTextSecondary = Color(0xFF334155)
    val LightTextMuted = Color(0xFF64748B)
    val LightBorder = Color(0xFFE2E8F0)
    val LightBorderStrong = Color(0xFFCBD5E1)
    val LightOverlay = Color(0x80000000)
    val LightShimmerBase = Color(0xFFE9EDF2)
    val LightShimmerHighlight = Color(0xFFF6F8FA)

    // Dark Surfaces & Text
    val DarkBgPrimary = Color(0xFF0B1120)
    val DarkBgSecondary = Color(0xFF1E293B)
    val DarkBgCard = Color(0xFF1E293B)
    val DarkTextPrimary = Color(0xFFF1F5F9)
    val DarkTextSecondary = Color(0xFFCBD5E1)
    val DarkTextMuted = Color(0xFF94A3B8)
    val DarkBorder = Color(0xFF334155)
    val DarkBorderStrong = Color(0xFF475569)
    val DarkOverlay = Color(0xB3000000)
    val DarkShimmerBase = Color(0xFF1F2630)
    val DarkShimmerHighlight = Color(0xFF2B3441)
}

enum class MedvixThemeMode {
    SYSTEM,
    LIGHT,
    DARK;

    companion object {
        fun fromStoredValue(raw: String?): MedvixThemeMode = when (raw?.lowercase()) {
            "light" -> LIGHT
            "dark" -> DARK
            else -> SYSTEM
        }
    }
}

@Immutable
data class MedvixExtendedColors(
    val isDark: Boolean,
    val bgPrimary: Color,
    val bgSecondary: Color,
    val bgCard: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentLight: Color,
    val accentDark: Color,
    val accentSoft: Color,
    val splashBadgeBlue: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerDark: Color,
    val dangerSoft: Color,
    val border: Color,
    val borderLight: Color,
    val borderDark: Color,
    val overlay: Color,
    val iconInfo: Color,
    val iconPurple: Color,
    val iconGold: Color,
    val iconMoney: Color,
    val iconOrange: Color,
    val iconPink: Color,
    val iconSlate: Color,
    val shimmerBase: Color,
    val shimmerHighlight: Color
)

val LightMedvixColors = MedvixExtendedColors(
    isDark = false,
    bgPrimary = MedvixPalette.LightBgPrimary,
    bgSecondary = MedvixPalette.LightBgSecondary,
    bgCard = MedvixPalette.LightBgCard,
    textPrimary = MedvixPalette.LightTextPrimary,
    textSecondary = MedvixPalette.LightTextSecondary,
    textMuted = MedvixPalette.LightTextMuted,
    accent = MedvixPalette.Accent,
    accentLight = MedvixPalette.AccentLight,
    accentDark = MedvixPalette.AccentDark,
    accentSoft = MedvixPalette.AccentSoft,
    splashBadgeBlue = MedvixPalette.SplashBadgeBlue,
    success = MedvixPalette.Success,
    successSoft = MedvixPalette.SuccessSoft,
    warning = MedvixPalette.Warning,
    warningSoft = MedvixPalette.WarningSoft,
    danger = MedvixPalette.Danger,
    dangerDark = MedvixPalette.DangerDark,
    dangerSoft = MedvixPalette.DangerSoft,
    border = MedvixPalette.LightBorder,
    borderLight = MedvixPalette.LightBorder,
    borderDark = MedvixPalette.LightBorderStrong,
    overlay = MedvixPalette.LightOverlay,
    iconInfo = MedvixPalette.IconInfo,
    iconPurple = MedvixPalette.IconPurple,
    iconGold = MedvixPalette.IconGold,
    iconMoney = MedvixPalette.IconMoney,
    iconOrange = MedvixPalette.IconOrange,
    iconPink = MedvixPalette.IconPink,
    iconSlate = MedvixPalette.IconSlate,
    shimmerBase = MedvixPalette.LightShimmerBase,
    shimmerHighlight = MedvixPalette.LightShimmerHighlight
)

val DarkMedvixColors = MedvixExtendedColors(
    isDark = true,
    bgPrimary = MedvixPalette.DarkBgPrimary,
    bgSecondary = MedvixPalette.DarkBgSecondary,
    bgCard = MedvixPalette.DarkBgCard,
    textPrimary = MedvixPalette.DarkTextPrimary,
    textSecondary = MedvixPalette.DarkTextSecondary,
    textMuted = MedvixPalette.DarkTextMuted,
    accent = MedvixPalette.Accent,
    accentLight = MedvixPalette.AccentLight,
    accentDark = MedvixPalette.AccentDark,
    accentSoft = MedvixPalette.AccentSoft,
    splashBadgeBlue = MedvixPalette.SplashBadgeBlue,
    success = MedvixPalette.Success,
    successSoft = MedvixPalette.SuccessSoft,
    warning = MedvixPalette.Warning,
    warningSoft = MedvixPalette.WarningSoft,
    danger = MedvixPalette.Danger,
    dangerDark = MedvixPalette.DangerDark,
    dangerSoft = MedvixPalette.DangerSoft,
    border = MedvixPalette.DarkBorder,
    borderLight = MedvixPalette.DarkBorder,
    borderDark = MedvixPalette.DarkBorderStrong,
    overlay = MedvixPalette.DarkOverlay,
    iconInfo = MedvixPalette.IconInfo,
    iconPurple = MedvixPalette.IconPurple,
    iconGold = MedvixPalette.IconGold,
    iconMoney = MedvixPalette.IconMoney,
    iconOrange = MedvixPalette.IconOrange,
    iconPink = MedvixPalette.IconPink,
    iconSlate = MedvixPalette.IconSlate,
    shimmerBase = MedvixPalette.DarkShimmerBase,
    shimmerHighlight = MedvixPalette.DarkShimmerHighlight
)

private val MaterialLightScheme = lightColorScheme(
    primary = MedvixPalette.Accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = MedvixPalette.AccentDark,
    secondary = MedvixPalette.IconInfo,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF0E7490),
    tertiary = MedvixPalette.IconPurple,
    onTertiary = Color.White,
    background = MedvixPalette.LightBgPrimary,
    onBackground = MedvixPalette.LightTextPrimary,
    surface = MedvixPalette.LightBgCard,
    onSurface = MedvixPalette.LightTextPrimary,
    surfaceVariant = MedvixPalette.LightBgSecondary,
    onSurfaceVariant = MedvixPalette.LightTextSecondary,
    outline = MedvixPalette.LightBorder,
    outlineVariant = MedvixPalette.LightBorderStrong,
    error = MedvixPalette.Danger,
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = MedvixPalette.DangerDark
)

private val MaterialDarkScheme = darkColorScheme(
    primary = MedvixPalette.AccentLight,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF1E3A8A),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = MedvixPalette.IconInfo,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF164E63),
    onSecondaryContainer = Color(0xFFCFFAFE),
    tertiary = MedvixPalette.IconPurple,
    onTertiary = Color.White,
    background = MedvixPalette.DarkBgPrimary,
    onBackground = MedvixPalette.DarkTextPrimary,
    surface = MedvixPalette.DarkBgCard,
    onSurface = MedvixPalette.DarkTextPrimary,
    surfaceVariant = MedvixPalette.DarkBgSecondary,
    onSurfaceVariant = MedvixPalette.DarkTextSecondary,
    outline = MedvixPalette.DarkBorder,
    outlineVariant = MedvixPalette.DarkBorderStrong,
    error = MedvixPalette.Danger,
    onError = Color.White,
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFECACA)
)

// ============================================================================
// 2. SHAPES, ELEVATION & TYPOGRAPHY
// ============================================================================

@Immutable
data class MedvixShapes(
    val small: Shape = RoundedCornerShape(6.dp),
    val medium: Shape = RoundedCornerShape(8.dp),
    val large: Shape = RoundedCornerShape(12.dp),
    val iconBadge: Shape = RoundedCornerShape(10.dp),
    val subjectIcon: Shape = RoundedCornerShape(12.dp),
    val pill: Shape = CircleShape
)

@Immutable
data class MedvixElevation(
    val small: Dp = 1.dp,
    val medium: Dp = 4.dp,
    val large: Dp = 10.dp
)

val MedvixTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 32.sp,
        lineHeight = 38.sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 29.sp
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 24.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 22.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 19.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.5.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 13.sp
    )
)

val LocalMedvixColors = staticCompositionLocalOf { DarkMedvixColors }
val LocalMedvixShapes = staticCompositionLocalOf { MedvixShapes() }
val LocalMedvixElevation = staticCompositionLocalOf { MedvixElevation() }

object MedvixTheme {
    val colors: MedvixExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalMedvixColors.current

    val shapes: MedvixShapes
        @Composable
        @ReadOnlyComposable
        get() = LocalMedvixShapes.current

    val elevation: MedvixElevation
        @Composable
        @ReadOnlyComposable
        get() = LocalMedvixElevation.current
}

// ============================================================================
// 3. ROOT COMPOSABLE THEME & EDGE-TO-EDGE SYSTEM BAR ICON SYNC
// ============================================================================

@Composable
fun MedvixTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    themeMode: MedvixThemeMode? = null,
    content: @Composable () -> Unit
) {
    val resolvedDark = when (themeMode) {
        MedvixThemeMode.DARK -> true
        MedvixThemeMode.LIGHT -> false
        MedvixThemeMode.SYSTEM -> isSystemInDarkTheme()
        null -> darkTheme
    }

    val extendedColors = if (resolvedDark) DarkMedvixColors else LightMedvixColors
    val materialScheme = if (resolvedDark) MaterialDarkScheme else MaterialLightScheme
    val shapes = remember { MedvixShapes() }
    val elevation = remember { MedvixElevation() }

    // Keep Android status-bar & navigation-bar icon polarity synchronized with theme
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !resolvedDark
            insetsController.isAppearanceLightNavigationBars = !resolvedDark
        }
    }

    CompositionLocalProvider(
        LocalMedvixColors provides extendedColors,
        LocalMedvixShapes provides shapes,
        LocalMedvixElevation provides elevation
    ) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = MedvixTypography,
            content = content
        )
    }
}

// ============================================================================
// 4. SHIMMER BRUSH FOR SKELETON LOADERS
// ============================================================================

@Composable
fun rememberMedvixShimmerBrush(): Brush {
    val colors = MedvixTheme.colors
    val transition = rememberInfiniteTransition(label = "medvix_shimmer")
    val translateAnim by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1000f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "medvix_shimmer_offset"
    )

    return Brush.linearGradient(
        colors = listOf(
            colors.shimmerBase,
            colors.shimmerHighlight,
            colors.shimmerBase
        ),
        start = Offset(translateAnim - 300f, translateAnim - 300f),
        end = Offset(translateAnim, translateAnim)
    )
}

// ============================================================================
// 5. REUSABLE DESIGN-SYSTEM PRIMITIVES
// ============================================================================

@Composable
fun MedvixPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    compact: Boolean = false
) {
    val colors = MedvixTheme.colors
    val shapes = MedvixTheme.shapes
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = shapes.small,
        contentPadding = if (compact) {
            PaddingValues(horizontal = 12.dp, vertical = 6.dp)
        } else {
            PaddingValues(horizontal = 20.dp, vertical = 10.dp)
        },
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.accent,
            contentColor = Color.White,
            disabledContainerColor = colors.accent.copy(alpha = 0.5f),
            disabledContentColor = Color.White.copy(alpha = 0.75f)
        )
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(if (compact) 14.dp else 18.dp)
            )
            Spacer(modifier = Modifier.size(6.dp))
        }
        Text(
            text = text,
            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
fun MedvixSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    compact: Boolean = false
) {
    val colors = MedvixTheme.colors
    val shapes = MedvixTheme.shapes
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = shapes.small,
        border = BorderStroke(1.dp, colors.border),
        contentPadding = if (compact) {
            PaddingValues(horizontal = 12.dp, vertical = 6.dp)
        } else {
            PaddingValues(horizontal = 20.dp, vertical = 10.dp)
        },
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = colors.bgSecondary,
            contentColor = colors.textPrimary
        )
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(if (compact) 14.dp else 18.dp)
            )
            Spacer(modifier = Modifier.size(6.dp))
        }
        Text(
            text = text,
            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.labelLarge
        )
    }
}

@Composable
fun MedvixOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null
) {
    val colors = MedvixTheme.colors
    val shapes = MedvixTheme.shapes
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = shapes.small,
        border = BorderStroke(1.dp, colors.accent),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = colors.accent
        )
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.size(6.dp))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun MedvixDangerButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null
) {
    val colors = MedvixTheme.colors
    val shapes = MedvixTheme.shapes
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = shapes.small,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.danger,
            contentColor = Color.White,
            disabledContainerColor = colors.danger.copy(alpha = 0.5f),
            disabledContentColor = Color.White.copy(alpha = 0.75f)
        )
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.size(6.dp))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun MedvixCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MedvixTheme.colors
    val shapes = MedvixTheme.shapes
    val clickModifier = if (onClick != null) {
        Modifier.clickable(onClick = onClick)
    } else {
        Modifier
    }

    Surface(
        modifier = modifier.then(clickModifier),
        shape = shapes.medium,
        color = colors.bgCard,
        border = BorderStroke(1.dp, colors.border),
        shadowElevation = MedvixTheme.elevation.small
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content
        )
    }
}

@Composable
fun MedvixBadge(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MedvixTheme.colors.bgSecondary,
    contentColor: Color = MedvixTheme.colors.textSecondary,
    borderColor: Color = MedvixTheme.colors.border
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(containerColor)
            .border(1.dp, borderColor, CircleShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun MedvixIconBadge(
    icon: ImageVector,
    contentDescription: String? = null,
    tint: Color = MedvixTheme.colors.accent,
    containerColor: Color = tint.copy(alpha = 0.12f),
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(MedvixTheme.shapes.iconBadge)
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(iconSize)
        )
    }
}

enum class MedvixAlertKind {
    INFO,
    SUCCESS,
    WARNING,
    ERROR
}

@Composable
fun MedvixAlertBanner(
    message: String,
    kind: MedvixAlertKind = MedvixAlertKind.INFO,
    modifier: Modifier = Modifier
) {
    val colors = MedvixTheme.colors
    val (bg, fg) = when (kind) {
        MedvixAlertKind.INFO -> colors.accentSoft to (if (colors.isDark) colors.accentLight else colors.accentDark)
        MedvixAlertKind.SUCCESS -> colors.successSoft to colors.success
        MedvixAlertKind.WARNING -> colors.warningSoft to colors.warning
        MedvixAlertKind.ERROR -> colors.dangerSoft to colors.danger
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(MedvixTheme.shapes.small)
            .background(bg)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = fg
        )
    }
}

@Composable
fun MedvixProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 8.dp,
    fillColor: Color = MedvixTheme.colors.accent
) {
    val colors = MedvixTheme.colors
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(CircleShape)
            .background(colors.border)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(clamped)
                .height(height)
                .clip(CircleShape)
                .background(fillColor)
        )
    }
}

/**
 * Full-screen scrim loading overlay matching the slow-connection message
 * transition after 5 seconds.
 */
@Composable
fun MedvixLoadingOverlay(
    visible: Boolean,
    initialLabel: String = "Loading...",
    slowNetworkLabel: String = "Still working… slow connection."
) {
    if (!visible) return

    var currentLabel by remember(visible, initialLabel) { mutableStateOf(initialLabel) }

    LaunchedEffect(visible, initialLabel, slowNetworkLabel) {
        currentLabel = initialLabel
        delay(5_000L)
        currentLabel = slowNetworkLabel
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MedvixTheme.colors.overlay)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(48.dp),
                color = Color.White,
                trackColor = Color.White.copy(alpha = 0.3f),
                strokeWidth = 4.dp
            )
            Text(
                text = currentLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 280.dp)
            )
        }
    }
}

// ============================================================================
// 6. SHARED AUTHENTICATED BOTTOM NAVIGATION BAR
// ============================================================================

data class MedvixFooterItem(
    val routeKey: String,
    val label: String,
    val icon: ImageVector,
    val selected: Boolean,
    val badgeCount: Int = 0,
    val onClick: () -> Unit
)

@Composable
fun MedvixFooterNavBar(
    items: List<MedvixFooterItem>,
    modifier: Modifier = Modifier
) {
    val colors = MedvixTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.bgCard)
    ) {
        HorizontalDivider(thickness = 1.dp, color = colors.border)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEach { item ->
                val semanticIconTint = when (item.routeKey.lowercase()) {
                    "profile" -> colors.iconSlate
                    "performance" -> colors.accent
                    "ai" -> colors.iconPurple
                    "notes" -> colors.warning
                    "referral" -> colors.iconMoney
                    "subjects" -> colors.accent
                    "notifications" -> colors.warning
                    else -> colors.accent
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(MedvixTheme.shapes.small)
                        .background(if (item.selected) colors.accentSoft else Color.Transparent)
                        .clickable(onClick = item.onClick)
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Box {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                            tint = semanticIconTint,
                            modifier = Modifier.size(20.dp)
                        )
                        if (item.badgeCount > 0) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(colors.danger)
                            )
                        }
                    }
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.selected) colors.textPrimary else colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}