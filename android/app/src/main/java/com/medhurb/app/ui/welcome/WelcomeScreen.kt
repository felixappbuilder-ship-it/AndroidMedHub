package com.medhurb.app.ui.welcome

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.medhurb.app.MedvixApplication
import com.medhurb.app.R
import com.medhurb.app.ui.theme.MedvixTheme
import com.medhurb.app.ui.theme.MedvixThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// ============================================================================
// SCOPED WELCOME PALETTE (EXACT MATCH TO WELCOME.CSS LIGHT & .DARK-THEME)
// ============================================================================

private data class WelcomePalette(
    val accent: Color,
    val accentDark: Color,
    val bg: Color,
    val headerBg: Color,
    val card: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val border: Color,
    val hover: Color,
    val radialGlow: Color,
    val brainGlow: Color,
    val featureIconBg: Color,
    val featureIconBorder: Color,
    val cardShadowElevation: Dp
)

private val LightWelcomePalette = WelcomePalette(
    accent = Color(0xFF2563EB),
    accentDark = Color(0xFF1D4ED8),
    bg = Color(0xFFF8FAFC),
    headerBg = Color(0xFFF8FAFC),
    card = Color(0xFFFFFFFF),
    textPrimary = Color(0xFF0F172A),
    textSecondary = Color(0xFF475569),
    textMuted = Color(0xFF94A3B8),
    border = Color(0xFFE2E8F0),
    hover = Color(0xFFF1F5F9),
    radialGlow = Color(0x122563EB),        // rgba(37, 99, 235, 0.07)
    brainGlow = Color(0x1A3B82F6),         // rgba(59, 130, 246, 0.10)
    featureIconBg = Color(0x172563EB),     // rgba(37, 99, 235, 0.09)
    featureIconBorder = Color(0x142563EB), // rgba(37, 99, 235, 0.08)
    cardShadowElevation = 10.dp
)

private val DarkWelcomePalette = WelcomePalette(
    accent = Color(0xFF2563EB),
    accentDark = Color(0xFF1D4ED8),
    bg = Color(0xFF0B1120),
    headerBg = Color(0xFF0F172A),
    card = Color(0xFF111827),
    textPrimary = Color(0xFFF1F5F9),
    textSecondary = Color(0xFFCBD5E1),
    textMuted = Color(0xFF94A3B8),
    border = Color(0xFF263244),
    hover = Color(0xFF1E293B),
    radialGlow = Color(0x1F3B82F6),        // rgba(59, 130, 246, 0.12)
    brainGlow = Color(0x243B82F6),         // rgba(59, 130, 246, 0.14)
    featureIconBg = Color(0x243B82F6),     // rgba(59, 130, 246, 0.14)
    featureIconBorder = Color(0x1F3B82F6), // rgba(59, 130, 246, 0.12)
    cardShadowElevation = 14.dp
)

// ============================================================================
// ROOT WELCOME SCREEN COMPOSABLE
// ============================================================================

/**
 * MedVix Welcome Screen (`welcome.html` + `welcome.js` + `welcome.css`).
 *
 * Preserves:
 *  - Top header with `logo.png` + "MedVix" wordmark and circular `🌓` theme toggle button
 *  - Centered elevated card with `medvix-brain.png` illustration & soft radial blue glow
 *  - "Welcome back, future doctor 👋" headline with one-shot 2.5s waving hand keyframes
 *  - "Your next breakthrough starts here. Practice. Learn. Prepare for your exams."
 *  - Primary "Login →" CTA & Secondary "Create Account" CTA (preserving referral & redirect context)
 *  - 3-column feature highlights ("Study Resources", "AI Tutor", "Exam Practice") with custom SVGs
 *  - Footer with "← Back to Home" button and "Learn. Practice. Grow. Connect." tagline
 */
@Composable
fun WelcomeScreen(
    referralCode: String? = null,
    returnTo: String? = null,
    redirectReason: String? = null,
    onAlreadyAuthenticated: () -> Unit = {},
    onNavigateToLogin: (prefillEmail: String?) -> Unit,
    onNavigateToRegister: (referralCode: String?) -> Unit,
    onBackToHome: () -> Unit = {},
    onContinueAsGuest: (() -> Unit)? = null,
    onThemeModeChanged: ((MedvixThemeMode) -> Unit)? = null
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val container = remember(appContext) {
        runCatching { MedvixApplication.from(appContext).container }.getOrNull()
    }

    // Track local & persisted theme state so `#themeToggle` works immediately on tap
    val systemIsDark = MedvixTheme.isDark
    var isDark by remember(systemIsDark) {
        val saved = container?.appPreferences?.getString("theme", null)?.lowercase()
        mutableStateOf(
            when (saved) {
                "dark" -> true
                "light" -> false
                else -> systemIsDark
            }
        )
    }

    val palette = if (isDark) DarkWelcomePalette else LightWelcomePalette

    // Effective referral code (from navigation arg or persisted preference)
    val effectiveReferralCode = remember(referralCode, container) {
        referralCode?.trim()?.takeIf { it.isNotEmpty() }
            ?: container?.appPreferences?.getString("medvix.referral.code", null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
    }

    // `welcome.js`: If already authenticated, continue directly to destination
    LaunchedEffect(container) {
        if (container != null) {
            val authenticated = withContext(Dispatchers.IO) {
                runCatching { container.accountRepository.isAuthenticated() }.getOrDefault(false)
            }
            if (authenticated) {
                onAlreadyAuthenticated()
            }
        }
    }

    // Persist pending redirect context if passed into WelcomeScreen
    LaunchedEffect(returnTo, redirectReason, container) {
        if (!returnTo.isNullOrBlank() && returnTo.startsWith("/")) {
            container?.appPreferences?.setString("medvix.redirect.returnTo", returnTo)
            if (!redirectReason.isNullOrBlank()) {
                container?.appPreferences?.setString("medvix.redirect.reason", redirectReason)
            }
        }
    }

    // One-shot 2.5s waving hand animation (`@keyframes welcome-wave`)
    val waveRotation = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        waveRotation.animateTo(
            targetValue = 0f,
            animationSpec = keyframes {
                durationMillis = 2500
                0f at 0 using FastOutSlowInEasing
                12f at 375 using FastOutSlowInEasing
                (-8f) at 625 using FastOutSlowInEasing
                12f at 875 using FastOutSlowInEasing
                (-8f) at 1125 using FastOutSlowInEasing
                0f at 2500 using FastOutSlowInEasing
            }
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight

        // Responsive breakpoints matching welcome.css (`<= 640px`, `<= 720px` height, `<= 360px`)
        val isMobile = screenWidth <= 640.dp
        val isShortScreen = screenHeight <= 720.dp
        val isVeryNarrow = screenWidth <= 360.dp

        // Radial ellipse background glow at 50% 35%
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(palette.radialGlow, Color.Transparent),
                    center = Offset(size.width * 0.50f, size.height * 0.35f),
                    radius = size.maxDimension * 0.58f
                ),
                radius = size.maxDimension * 0.58f,
                center = Offset(size.width * 0.50f, size.height * 0.35f)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ── 1. HEADER (`<header class="welcome-header">`) ─────────────────
            WelcomeHeader(
                palette = palette,
                isDark = isDark,
                isMobile = isMobile,
                onToggleTheme = {
                    val nextDark = !isDark
                    isDark = nextDark
                    val nextMode = if (nextDark) MedvixThemeMode.DARK else MedvixThemeMode.LIGHT
                    container?.appPreferences?.setString("theme", if (nextDark) "dark" else "light")
                    onThemeModeChanged?.invoke(nextMode)
                }
            )

            // ── 2. MAIN CONTENT (`<main class="welcome-main">`) ──────────────
            val mainGap = when {
                isShortScreen -> 12.dp
                isMobile -> 16.dp
                else -> 28.dp
            }
            val mainPadV = when {
                isShortScreen -> 12.dp
                isMobile -> 18.dp
                else -> 32.dp
            }
            val mainPadH = if (isMobile) 16.dp else 20.dp
            val cardMaxWidth = if (isMobile) 440.dp else 520.dp

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .widthIn(max = 900.dp)
                    .fillMaxWidth()
                    .align(Alignment.CenterHorizontally)
                    .padding(horizontal = mainPadH, vertical = mainPadV),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(mainGap, Alignment.CenterVertically)
            ) {
                // Welcome Card (`.welcome-card`)
                WelcomeCard(
                    palette = palette,
                    waveRotation = waveRotation.value,
                    referralCode = effectiveReferralCode,
                    isMobile = isMobile,
                    isShortScreen = isShortScreen,
                    isVeryNarrow = isVeryNarrow,
                    modifier = Modifier
                        .widthIn(max = cardMaxWidth)
                        .fillMaxWidth(),
                    onLoginClick = { onNavigateToLogin(null) },
                    onSignupClick = { onNavigateToRegister(effectiveReferralCode) },
                    onGuestClick = onContinueAsGuest
                )

                // Feature Highlights (`.welcome-features`)
                WelcomeFeatureHighlights(
                    palette = palette,
                    isMobile = isMobile,
                    isShortScreen = isShortScreen,
                    isVeryNarrow = isVeryNarrow,
                    modifier = Modifier
                        .widthIn(max = cardMaxWidth)
                        .fillMaxWidth()
                )
            }

            // ── 3. FOOTER (`<footer class="welcome-footer">`) ─────────────────
            WelcomeFooter(
                palette = palette,
                isMobile = isMobile,
                isShortScreen = isShortScreen,
                onBackHomeClick = onBackToHome
            )
        }
    }
}

// ============================================================================
// HEADER COMPONENT (`<header class="welcome-header">`)
// ============================================================================

@Composable
private fun WelcomeHeader(
    palette: WelcomePalette,
    isDark: Boolean,
    isMobile: Boolean,
    onToggleTheme: () -> Unit
) {
    val toggleInteraction = remember { MutableInteractionSource() }
    val togglePressed by toggleInteraction.collectIsPressedAsState()
    val toggleScale by animateFloatAsState(
        targetValue = if (togglePressed) 0.96f else 1f,
        animationSpec = tween(160),
        label = "theme_toggle_scale"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.headerBg)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (isMobile) 16.dp else 32.dp,
                    vertical = if (isMobile) 12.dp else 16.dp
                ),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // `.logo`
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.logo),
                    contentDescription = "MedVix Logo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                Text(
                    text = "MedVix",
                    style = TextStyle(
                        color = palette.textPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.9).sp
                    )
                )
            }

            // `#themeToggle` (`42dp x 42dp` circle button with `🌓`)
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .scale(toggleScale)
                    .clip(CircleShape)
                    .background(if (togglePressed) palette.hover else Color.Transparent)
                    .border(1.dp, palette.border, CircleShape)
                    .semantics {
                        contentDescription = "Toggle theme"
                        role = Role.Button
                        stateDescription = if (isDark) "Dark theme active" else "Light theme active"
                    }
                    .clickable(
                        interactionSource = toggleInteraction,
                        indication = null,
                        onClick = onToggleTheme
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "🌓",
                    fontSize = 18.sp,
                    lineHeight = 18.sp
                )
            }
        }

        HorizontalDivider(
            thickness = 1.dp,
            color = palette.border
        )
    }
}

// ============================================================================
// WELCOME CARD COMPONENT (`.welcome-card`)
// ============================================================================

@Composable
private fun WelcomeCard(
    palette: WelcomePalette,
    waveRotation: Float,
    referralCode: String?,
    isMobile: Boolean,
    isShortScreen: Boolean,
    isVeryNarrow: Boolean,
    modifier: Modifier = Modifier,
    onLoginClick: () -> Unit,
    onSignupClick: () -> Unit,
    onGuestClick: (() -> Unit)?
) {
    val cardRadius = when {
        isVeryNarrow -> 18.dp
        isMobile -> 22.dp
        else -> 26.dp
    }
    val cardPadH = when {
        isVeryNarrow -> 16.dp
        isMobile -> 20.dp
        else -> 36.dp
    }
    val cardPadV = when {
        isShortScreen -> 20.dp
        isMobile -> 24.dp
        else -> 36.dp
    }

    val brainContainerMinHeight = when {
        isShortScreen -> 95.dp
        isMobile -> 125.dp
        else -> 150.dp
    }
    val brainWidth = if (isMobile) 165.dp else 190.dp
    val brainHeight = when {
        isShortScreen -> 105.dp
        isMobile -> 135.dp
        else -> 160.dp
    }

    val headlineSize = when {
        isVeryNarrow -> 26.sp
        isShortScreen -> 28.sp
        isMobile -> 31.sp
        else -> 38.sp
    }

    val buttonMinHeight = when {
        isShortScreen -> 46.dp
        isVeryNarrow -> 48.dp
        else -> 52.dp
    }

    Surface(
        modifier = modifier.shadow(
            elevation = palette.cardShadowElevation,
            shape = RoundedCornerShape(cardRadius),
            ambientColor = Color(0x0E0F172A),
            spotColor = Color(0x140F172A)
        ),
        shape = RoundedCornerShape(cardRadius),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = cardPadH, vertical = cardPadV),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // ── Brain Illustration (`.brain-container`) ──────────────────────
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = brainContainerMinHeight),
                contentAlignment = Alignment.Center
            ) {
                // Soft radial blue glow (`150dp x 130dp`, `rgba(59, 130, 246, 0.10)`)
                Canvas(modifier = Modifier.size(width = 160.dp, height = 140.dp)) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(palette.brainGlow, Color.Transparent)
                        ),
                        radius = size.maxDimension * 0.55f
                    )
                }

                Image(
                    painter = painterResource(id = R.drawable.medvix_brain),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .width(brainWidth)
                        .height(brainHeight)
                )
            }

            Spacer(modifier = Modifier.height(if (isMobile) 8.dp else 12.dp))

            // ── Welcome Intro (`.welcome-intro`) ─────────────────────────────
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = palette.textPrimary)) {
                        append("Welcome back,\n")
                    }
                    withStyle(SpanStyle(color = palette.accent)) {
                        append("future doctor")
                    }
                },
                style = TextStyle(
                    fontSize = headlineSize,
                    lineHeight = headlineSize * 1.16f,
                    fontWeight = FontWeight.Black,
                    letterSpacing = (-1.1).sp
                ),
                textAlign = TextAlign.Center
            )

            // Animated Waving Hand (`👋`) placed inline-style below/beside headline
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.padding(top = 2.dp)
            ) {
                Text(
                    text = "👋",
                    fontSize = (headlineSize.value * 0.78f).sp,
                    modifier = Modifier.graphicsLayer {
                        rotationZ = waveRotation
                        transformOrigin = TransformOrigin(0.70f, 0.70f)
                    }
                )
            }

            Spacer(modifier = Modifier.height(if (isShortScreen) 10.dp else 14.dp))

            Text(
                text = "Your next breakthrough starts here.\nPractice. Learn. Prepare for your exams.",
                style = TextStyle(
                    color = palette.textSecondary,
                    fontSize = if (isMobile) 14.5.sp else 15.5.sp,
                    lineHeight = if (isMobile) 24.sp else 27.sp
                ),
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 340.dp)
            )

            // Active referral code badge if arriving via referral link
            if (!referralCode.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = CircleShape,
                    color = palette.featureIconBg,
                    border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.25f))
                ) {
                    Text(
                        text = "Referral code applied: $referralCode",
                        color = palette.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp)
                    )
                }
            }

            Spacer(
                modifier = Modifier.height(
                    when {
                        isShortScreen -> 16.dp
                        isMobile -> 22.dp
                        else -> 28.dp
                    }
                )
            )

            // ── Primary Actions (`.action-buttons`) ──────────────────────────
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(if (isShortScreen) 10.dp else 13.dp)
            ) {
                // `#loginBtn` (`.btn-primary`)
                WelcomePrimaryLoginButton(
                    palette = palette,
                    minHeight = buttonMinHeight,
                    fontSize = if (isVeryNarrow) 14.5.sp else 15.5.sp,
                    onClick = onLoginClick
                )

                // `#signupBtn` (`.btn-secondary`)
                WelcomeSecondarySignupButton(
                    palette = palette,
                    minHeight = buttonMinHeight,
                    fontSize = if (isVeryNarrow) 14.5.sp else 15.5.sp,
                    onClick = onSignupClick
                )

                // Optional `#guestBtn` supported by `welcome.js`
                if (onGuestClick != null) {
                    TextButton(
                        onClick = onGuestClick,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) {
                        Text(
                            text = "Explore Subjects as Guest",
                            color = palette.textSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WelcomePrimaryLoginButton(
    palette: WelcomePalette,
    minHeight: Dp,
    fontSize: androidx.compose.ui.unit.TextUnit,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.985f else 1f,
        animationSpec = tween(160),
        label = "login_btn_scale"
    )
    val arrowOffset by animateDpAsState(
        targetValue = if (isPressed) 3.dp else 0.dp,
        animationSpec = tween(160),
        label = "login_arrow_shift"
    )

    Button(
        onClick = onClick,
        interactionSource = interaction,
        shape = RoundedCornerShape(15.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isPressed) palette.accentDark else palette.accent,
            contentColor = Color.White
        ),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 4.dp,
            pressedElevation = 2.dp
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 13.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .scale(scale)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Login",
                color = Color.White,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "→",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .offset(x = arrowOffset)
            )
        }
    }
}

@Composable
private fun WelcomeSecondarySignupButton(
    palette: WelcomePalette,
    minHeight: Dp,
    fontSize: androidx.compose.ui.unit.TextUnit,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.985f else 1f,
        animationSpec = tween(160),
        label = "signup_btn_scale"
    )

    OutlinedButton(
        onClick = onClick,
        interactionSource = interaction,
        shape = RoundedCornerShape(15.dp),
        border = BorderStroke(1.dp, if (isPressed) palette.textMuted else palette.border),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (isPressed) palette.hover else Color.Transparent,
            contentColor = palette.textPrimary
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 13.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .scale(scale)
    ) {
        Text(
            text = "Create Account",
            color = palette.textPrimary,
            fontSize = fontSize,
            fontWeight = FontWeight.Bold
        )
    }
}

// ============================================================================
// FEATURE HIGHLIGHTS ROW (`.welcome-features`)
// ============================================================================

@Composable
private fun WelcomeFeatureHighlights(
    palette: WelcomePalette,
    isMobile: Boolean,
    isShortScreen: Boolean,
    isVeryNarrow: Boolean,
    modifier: Modifier = Modifier
) {
    val iconBoxSize = when {
        isShortScreen -> 38.dp
        isMobile -> 43.dp
        else -> 48.dp
    }
    val iconRadius = when {
        isShortScreen -> 12.dp
        isMobile -> 14.dp
        else -> 16.dp
    }
    val svgSize = if (isShortScreen) 20.dp else 23.dp
    val labelSize = when {
        isVeryNarrow -> 10.5.sp
        isMobile -> 11.5.sp
        else -> 12.5.sp
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(if (isMobile) 4.dp else 14.dp)
    ) {
        WelcomeFeatureItem(
            label = "Study Resources",
            palette = palette,
            iconBoxSize = iconBoxSize,
            iconRadius = iconRadius,
            labelSize = labelSize,
            isShortScreen = isShortScreen,
            isMobile = isMobile,
            modifier = Modifier.weight(1f)
        ) {
            StudyResourcesSvgIcon(
                tint = palette.accent,
                modifier = Modifier.size(svgSize)
            )
        }

        WelcomeFeatureItem(
            label = "AI Tutor",
            palette = palette,
            iconBoxSize = iconBoxSize,
            iconRadius = iconRadius,
            labelSize = labelSize,
            isShortScreen = isShortScreen,
            isMobile = isMobile,
            modifier = Modifier.weight(1f)
        ) {
            AiTutorBrainSvgIcon(
                tint = palette.accent,
                modifier = Modifier.size(svgSize)
            )
        }

        WelcomeFeatureItem(
            label = "Exam Practice",
            palette = palette,
            iconBoxSize = iconBoxSize,
            iconRadius = iconRadius,
            labelSize = labelSize,
            isShortScreen = isShortScreen,
            isMobile = isMobile,
            modifier = Modifier.weight(1f)
        ) {
            ExamPracticeCapSvgIcon(
                tint = palette.accent,
                modifier = Modifier.size(svgSize)
            )
        }
    }
}

@Composable
private fun WelcomeFeatureItem(
    label: String,
    palette: WelcomePalette,
    iconBoxSize: Dp,
    iconRadius: Dp,
    labelSize: androidx.compose.ui.unit.TextUnit,
    isShortScreen: Boolean,
    isMobile: Boolean,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit
) {
    Column(
        modifier = modifier.padding(
            horizontal = if (isMobile) 2.dp else 8.dp,
            vertical = when {
                isShortScreen -> 6.dp
                isMobile -> 10.dp
                else -> 16.dp
            }
        ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isMobile) 8.dp else 10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(iconBoxSize)
                .clip(RoundedCornerShape(iconRadius))
                .background(palette.featureIconBg)
                .border(1.dp, palette.featureIconBorder, RoundedCornerShape(iconRadius)),
            contentAlignment = Alignment.Center
        ) {
            icon()
        }

        Text(
            text = label,
            color = palette.textSecondary,
            fontSize = labelSize,
            fontWeight = FontWeight.SemiBold,
            lineHeight = (labelSize.value * 1.35f).sp,
            textAlign = TextAlign.Center
        )
    }
}

// ============================================================================
// CUSTOM SVG ICONS MATCHING WELCOME.HTML EXACT PATHS
// ============================================================================

@Composable
private fun StudyResourcesSvgIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.8f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        val bottomCover = Path().apply {
            moveTo(4f * s, 19.5f * s)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(4f * s, 17f * s, 9f * s, 22f * s),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false
            )
            lineTo(20f * s, 17f * s)
        }

        val bookBody = Path().apply {
            moveTo(6.5f * s, 2f * s)
            lineTo(20f * s, 2f * s)
            lineTo(20f * s, 22f * s)
            lineTo(6.5f * s, 22f * s)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(4f * s, 17f * s, 9f * s, 22f * s),
                startAngleDegrees = 90f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false
            )
            lineTo(4f * s, 4.5f * s)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(4f * s, 2f * s, 9f * s, 7f * s),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false
            )
            close()
        }

        drawPath(bottomCover, color = tint, style = stroke)
        drawPath(bookBody, color = tint, style = stroke)
    }
}

@Composable
private fun AiTutorBrainSvgIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.8f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        val leftHemisphere = Path().apply {
            moveTo(12f * s, 3f * s)
            cubicTo(10f * s, 1.5f * s, 7.2f * s, 1.2f * s, 6.3f * s, 1.7f * s)
            cubicTo(4.2f * s, 2.5f * s, 3f * s, 4.5f * s, 3f * s, 6.5f * s)
            cubicTo(2.4f * s, 8.2f * s, 2.6f * s, 10.3f * s, 3.5f * s, 11.8f * s)
            cubicTo(3.6f * s, 14.2f * s, 5.1f * s, 15.8f * s, 7f * s, 16.5f * s)
        }

        val rightHemisphere = Path().apply {
            moveTo(12f * s, 3f * s)
            cubicTo(14f * s, 1.5f * s, 16.8f * s, 1.2f * s, 17.7f * s, 1.7f * s)
            cubicTo(19.8f * s, 2.5f * s, 21f * s, 4.5f * s, 21f * s, 6.5f * s)
            cubicTo(21.6f * s, 8.2f * s, 21.4f * s, 10.3f * s, 20.5f * s, 11.8f * s)
            cubicTo(20.4f * s, 14.2f * s, 18.9f * s, 15.8f * s, 17f * s, 16.5f * s)
        }

        drawPath(leftHemisphere, color = tint, style = stroke)
        drawPath(rightHemisphere, color = tint, style = stroke)

        // Central stem `M12 3v18`
        drawLine(tint, Offset(12f * s, 3f * s), Offset(12f * s, 21f * s), 1.8f * s, StrokeCap.Round)

        // Neural branches
        drawLine(tint, Offset(7f * s, 7f * s), Offset(9f * s, 7f * s), 1.8f * s, StrokeCap.Round)
        drawLine(tint, Offset(15f * s, 7f * s), Offset(17f * s, 7f * s), 1.8f * s, StrokeCap.Round)
        drawLine(tint, Offset(6f * s, 12f * s), Offset(9f * s, 12f * s), 1.8f * s, StrokeCap.Round)
        drawLine(tint, Offset(15f * s, 12f * s), Offset(18f * s, 12f * s), 1.8f * s, StrokeCap.Round)
        drawLine(tint, Offset(8f * s, 17f * s), Offset(10f * s, 17f * s), 1.8f * s, StrokeCap.Round)
        drawLine(tint, Offset(14f * s, 17f * s), Offset(16f * s, 17f * s), 1.8f * s, StrokeCap.Round)
    }
}

@Composable
private fun ExamPracticeCapSvgIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.8f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Cap diamond `M2 10l10-5 10 5-10 5-10-5Z`
        val capDiamond = Path().apply {
            moveTo(2f * s, 10f * s)
            lineTo(12f * s, 5f * s)
            lineTo(22f * s, 10f * s)
            lineTo(12f * s, 15f * s)
            close()
        }
        drawPath(capDiamond, color = tint, style = stroke)

        // Tassel `M22 10v6`
        drawLine(tint, Offset(22f * s, 10f * s), Offset(22f * s, 16f * s), 1.8f * s, StrokeCap.Round)

        // Cap base `M6 12v5c3.5 3 8.5 3 12 0v-5`
        val capBase = Path().apply {
            moveTo(6f * s, 12f * s)
            lineTo(6f * s, 17f * s)
            cubicTo(9.5f * s, 20f * s, 14.5f * s, 20f * s, 18f * s, 17f * s)
            lineTo(18f * s, 12f * s)
        }
        drawPath(capBase, color = tint, style = stroke)
    }
}

// ============================================================================
// FOOTER COMPONENT (`<footer class="welcome-footer">`)
// ============================================================================

@Composable
private fun WelcomeFooter(
    palette: WelcomePalette,
    isMobile: Boolean,
    isShortScreen: Boolean,
    onBackHomeClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = when {
                    isShortScreen -> 4.dp
                    isMobile -> 8.dp
                    else -> 12.dp
                },
                bottom = 20.dp
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // `#backHomeBtn` (`← Back to Home`)
        TextButton(
            onClick = onBackHomeClick,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.textButtonColors(
                contentColor = palette.textSecondary
            ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.heightIn(min = 40.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "←",
                    color = palette.textSecondary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Back to Home",
                    color = palette.textSecondary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // `.welcome-tagline`
        Text(
            text = "Learn. Practice. Grow. Connect.",
            color = palette.textMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            textAlign = TextAlign.Center
        )
    }
}