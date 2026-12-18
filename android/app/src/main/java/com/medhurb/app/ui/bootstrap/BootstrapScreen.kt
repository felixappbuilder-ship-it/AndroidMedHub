package com.medhurb.app.ui.bootstrap

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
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
import com.medhurb.app.system.notifications.NotificationHelper
import com.medhurb.app.system.notifications.StudyReminderWorker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ============================================================================
// BOOTSTRAP MODELS & COLOR CONSTANTS (EXACT MATCH TO INDEX.HTML)
// ============================================================================

enum class BootstrapTaskKey(
    val number: Int,
    val title: String,
    val subtitle: String
) {
    SERVICES(1, "Loading core services", "App framework and modules"),
    RESOURCES(2, "Synchronizing resources", "Notes, textbooks, past papers and more"),
    CONNECTION(3, "Checking connectivity", "Internet and server status"),
    ENVIRONMENT(4, "Preparing your learning environment", "Personalizing your experience")
}

enum class BootstrapTaskState {
    PENDING,
    ACTIVE,
    DONE
}

private object BootstrapColors {
    val BgTop = Color(0xFF020711)
    val BgMid = Color(0xFF061326)
    val RadialGlowBlue = Color(0x33005BBE)
    val RadialGlowDeep = Color(0x260046A0)
    val GridLine = Color(0x14207EDC)

    val AmbientOne = Color(0xFF006CFF)
    val AmbientTwo = Color(0xFF00C7F5)
    val AnatomyTint = Color(0xFF087CFF)

    val TextWhite = Color(0xFFF4F8FF)
    val TextTagline = Color(0xFFC2D8F4)
    val TextHeroCopy = Color(0xFFA9C9F2)
    val TextProgressPercent = Color(0xFFC7DCF8)
    val TextTaskTitle = Color(0xFFE5F0FF)
    val TextTaskSub = Color(0xFF91B4DF)

    val CyanBright = Color(0xFF16C9F5)
    val CyanAccent = Color(0xFF16C8F4)
    val CyanDot = Color(0xFF1DBDF5)
    val BluePrimary = Color(0xFF087AFF)
    val BlueDeep = Color(0xFF034BBA)
    val FooterBlue = Color(0xFF32A9FF)

    val EcgBase = Color(0xFF06C8FF)
    val EcgGlow = Color(0xFF078BFF)
    val EcgCore = Color(0xFFB9F5FF)

    val PanelTop = Color(0xE00E1F37)
    val PanelBottom = Color(0xD1040D1B)
    val PanelBorder = Color(0x471E84FF)
    val TrackBg = Color(0xFF1A2B43)

    val TaskPendingBorder = Color(0xFF315579)
    val TaskPendingText = Color(0xFF91B5DC)
    val TaskDoneBorder = Color(0xFF18D69B)
    val TaskDoneBg = Color(0x1418D69B)
    val TaskDoneText = Color(0xFF20E0A6)
    val TaskActiveIcon = Color(0xFF1BC6FF)

    // Notification Rationale Overlay Palette
    val OverlayScrim = Color(0xAD00040D)
    val CardTop = Color(0xFF07172E)
    val CardMid = Color(0xFF061329)
    val CardBottom = Color(0xFF06152B)
    val CardBorder = Color(0x9E157EE8)
    val BellBorder = Color(0xFF087CDA)
    val BellCenter = Color(0xFF0A3970)
    val BellOuter = Color(0xFF071A34)
    val EyebrowCyan = Color(0xFF09C4EE)
    val TitleCyan = Color(0xFF08BFF0)
    val CopyMuted = Color(0xFFC0D3ED)
    val BenefitBoxBg = Color(0x38031022)
    val BenefitBorder = Color(0x386697D2)
    val BenefitIconTop = Color(0xFF0C6DBB)
    val BenefitIconBottom = Color(0xFF04305B)
    val BenefitStroke = Color(0xFF12D8F4)
    val ButtonTextDark = Color(0xFF03162E)
    val NotNowBlue = Color(0xFF08AAF0)
    val FootnoteText = Color(0xFFA8C4E9)
    val GearColor = Color(0xFF75A8DF)
}

private const val PREF_KEY_RATIONALE_SHOWN = "notif_rationale_shown"
private const val PREF_KEY_REFERRAL_CODE = "medvix.referral.code"

// ============================================================================
// ROOT BOOTSTRAP COMPOSABLE — WIRED TO MEDVIX REPOSITORIES & AUTH ROUTING
// ============================================================================

/**
 * Full-screen MedVix Bootstrap Splash Screen.
 *
 * Preserves the exact visual hierarchy, dual ECG waveforms, rotating heart orbits,
 * 4-step progress tracker, referral badge, and Android 13+ notification rationale
 * modal while executing real native startup initialization:
 *  - Authenticated user -> [onNavigateToHome] (lands on Home Dashboard, NOT Subjects)
 *  - Unauthenticated user -> [onNavigateToWelcome] (lands on Welcome Screen)
 */
@Composable
fun BootstrapScreen(
    pendingRoute: String? = null,
    onNavigateToHome: (resolvedPendingRoute: String?) -> Unit,
    onNavigateToWelcome: (referralCode: String?) -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()

    var statusTitle by remember { mutableStateOf("Initializing MedVix...") }
    var targetProgress by remember { mutableFloatStateOf(0f) }
    var referralCode by remember { mutableStateOf<String?>(null) }
    var showNotificationRationale by remember { mutableStateOf(false) }

    val taskStates = remember {
        mutableStateMapOf(
            BootstrapTaskKey.SERVICES to BootstrapTaskState.PENDING,
            BootstrapTaskKey.RESOURCES to BootstrapTaskState.PENDING,
            BootstrapTaskKey.CONNECTION to BootstrapTaskState.PENDING,
            BootstrapTaskKey.ENVIRONMENT to BootstrapTaskState.PENDING
        )
    }

    // Deferred gate used when pausing bootstrap at Task 4 for the notification rationale card
    var rationaleDecisionDeferred by remember {
        mutableStateOf<CompletableDeferred<Boolean>?>(null)
    }

    // System Android 13+ POST_NOTIFICATIONS launcher
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            scope.launch(Dispatchers.IO) {
                NotificationHelper.createNotificationChannels(appContext)
                StudyReminderWorker.schedulePeriodic(appContext)
                runCatching {
                    val container = MedvixApplication.from(appContext).container
                    val cachedToken = NotificationHelper.getCachedFcmToken(appContext)
                    if (cachedToken.isNotBlank()) {
                        container.notificationRepository.syncFcmToken(cachedToken)
                    }
                }
            }
        }
        showNotificationRationale = false
        rationaleDecisionDeferred?.complete(granted)
    }

    val animatedProgress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "bootstrap_progress"
    )

    // Execute real native startup pipeline
    LaunchedEffect(Unit) {
        val container = runCatching {
            MedvixApplication.from(appContext).container
        }.getOrNull()

        val prefs = container?.appPreferences

        // ── TASK 1: Loading core services ────────────────────────────────────
        taskStates[BootstrapTaskKey.SERVICES] = BootstrapTaskState.ACTIVE
        statusTitle = "Loading core services..."
        targetProgress = 0.16f

        val resolvedReferral = withContext(Dispatchers.IO) {
            NotificationHelper.createNotificationChannels(appContext)

            // Extract referral code from launch route (?ref=...) or saved preferences
            val routeRef = pendingRoute?.let { raw ->
                runCatching { Uri.parse(raw).getQueryParameter("ref") }.getOrNull()
            }?.trim()?.takeIf { it.isNotEmpty() }

            if (routeRef != null && prefs != null) {
                prefs.setString(PREF_KEY_REFERRAL_CODE, routeRef)
            }

            routeRef ?: prefs?.getString(PREF_KEY_REFERRAL_CODE, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
        referralCode = resolvedReferral

        delay(220L)
        taskStates[BootstrapTaskKey.SERVICES] = BootstrapTaskState.DONE
        targetProgress = 0.30f

        // ── TASK 2: Synchronizing resources ──────────────────────────────────
        taskStates[BootstrapTaskKey.RESOURCES] = BootstrapTaskState.ACTIVE
        statusTitle = "Synchronizing resources..."
        targetProgress = 0.48f

        withContext(Dispatchers.IO) {
            runCatching {
                StudyReminderWorker.schedulePeriodic(appContext)
            }
            if (container != null) {
                // Warm local subjects catalog & cached notifications
                runCatching { container.questionRepository.getAllSubjects() }
                runCatching { container.notificationRepository.loadNotifications(force = false) }
            }
        }

        delay(220L)
        taskStates[BootstrapTaskKey.RESOURCES] = BootstrapTaskState.DONE
        targetProgress = 0.62f

        // ── TASK 3: Checking connectivity & session state ────────────────────
        taskStates[BootstrapTaskKey.CONNECTION] = BootstrapTaskState.ACTIVE
        statusTitle = "Checking connectivity..."
        targetProgress = 0.76f

        val isAuthenticated = withContext(Dispatchers.IO) {
            if (container == null) return@withContext false

            val hasSession = runCatching {
                container.accountRepository.checkAuth()
            }.getOrDefault(false)

            val isOnline = runCatching {
                container.networkMonitor.isOnline.value
            }.getOrDefault(false)

            if (hasSession && isOnline) {
                // Non-blocking background sync of profile, unread badge, and FCM token
                scope.launch(Dispatchers.IO) {
                    runCatching { container.accountRepository.refreshSession() }
                    runCatching { container.notificationRepository.loadNotifications(force = true) }
                    val token = NotificationHelper.getCachedFcmToken(appContext)
                    if (token.isNotBlank()) {
                        runCatching { container.notificationRepository.syncFcmToken(token) }
                    }
                }
            }

            hasSession
        }

        delay(200L)
        taskStates[BootstrapTaskKey.CONNECTION] = BootstrapTaskState.DONE
        targetProgress = 0.85f

        // ── TASK 4: Preparing your learning environment ──────────────────────
        taskStates[BootstrapTaskKey.ENVIRONMENT] = BootstrapTaskState.ACTIVE
        statusTitle = "Preparing your learning environment..."
        targetProgress = 0.92f

        // Show notification rationale overlay on Android 13+ if not yet granted or dismissed
        val shouldShowRationale = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationHelper.hasNotificationPermission(appContext) &&
            !(prefs?.getBoolean(PREF_KEY_RATIONALE_SHOWN, false) ?: false)

        if (shouldShowRationale) {
            val gate = CompletableDeferred<Boolean>()
            rationaleDecisionDeferred = gate
            showNotificationRationale = true
            gate.await()
            prefs?.setBoolean(PREF_KEY_RATIONALE_SHOWN, true)
        }

        delay(180L)
        taskStates[BootstrapTaskKey.ENVIRONMENT] = BootstrapTaskState.DONE
        statusTitle = "Ready!"
        targetProgress = 1.0f
        delay(240L)

        // ── FINAL AUTH ROUTING: Home (when auth) vs Welcome (when unauth) ────
        val safePendingRoute = pendingRoute?.takeIf { NotificationHelper.validateRoute(it) }
        if (isAuthenticated) {
            onNavigateToHome(safePendingRoute)
        } else {
            onNavigateToWelcome(resolvedReferral)
        }
    }

    // ========================================================================
    // VISUAL STAGE RENDERING
    // ========================================================================
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(BootstrapColors.BgTop)
    ) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight
        val isLandscape = screenWidth > screenHeight && screenHeight <= 560.dp
        val isTwoColumnDesktop = screenWidth >= 700.dp && screenHeight >= 561.dp
        val isCompactHeight = screenHeight <= 700.dp && !isLandscape
        val isUltraShortHeight = screenHeight <= 600.dp && !isLandscape
        val isUltraNarrow = screenWidth <= 280.dp

        // 1. Deep navy gradients + subtle 38dp cyan grid + ambient glows
        BootstrapBackdropCanvas()

        // Decorative background star/plus marks (hidden on <=280dp)
        if (!isUltraNarrow) {
            Text(
                text = "✧",
                color = BootstrapColors.AnatomyTint.copy(alpha = 0.07f),
                fontSize = 150.sp,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset(x = (-36).dp, y = (-40).dp)
            )
            Text(
                text = "＋",
                color = BootstrapColors.AnatomyTint.copy(alpha = 0.07f),
                fontSize = 150.sp,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .offset(x = 20.dp, y = 20.dp)
            )
        }

        // 2. Referral Badge (when referral code exists)
        if (!referralCode.isNullOrBlank()) {
            BootstrapReferralPill(
                code = referralCode!!,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 8.dp)
            )
        }

        // 3. Main Responsive Stage
        val outerPaddingH = when {
            isUltraNarrow -> 6.dp
            screenWidth <= 380.dp -> 12.dp
            else -> 16.dp
        }
        val outerPaddingV = when {
            isUltraShortHeight || isLandscape -> 8.dp
            isCompactHeight -> 10.dp
            else -> 14.dp
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = outerPaddingH, vertical = outerPaddingV),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ── TOP: Brand + Tagline ─────────────────────────────────────────
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 4.dp else 8.dp)
            ) {
                BootstrapBrandHeader(
                    compact = isCompactHeight || isUltraNarrow,
                    ultraNarrow = isUltraNarrow
                )
                if (!isUltraShortHeight && !isUltraNarrow) {
                    BootstrapTagline(compact = isCompactHeight || screenWidth <= 380.dp)
                }
            }

            // ── MIDDLE: Hero + Progress Panel (1-Col Portrait vs 2-Col Wide) ──
            if (isLandscape || isTwoColumnDesktop) {
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .widthIn(max = 1080.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(
                        if (isLandscape) 24.dp else 44.dp,
                        Alignment.CenterHorizontally
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        BootstrapHeroSection(
                            heartSize = if (isLandscape) 128.dp else 210.dp,
                            headlineSizeSp = if (isLandscape) 20f else 30f,
                            showCopy = true,
                            showEcg = true,
                            compact = isLandscape
                        )
                    }
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        BootstrapProgressCard(
                            statusTitle = statusTitle,
                            progress = animatedProgress,
                            taskStates = taskStates,
                            compact = isLandscape,
                            hideSubtitles = false,
                            hideTasks = false
                        )
                    }
                }
            } else {
                val heartSize = when {
                    isUltraNarrow -> 78.dp
                    isUltraShortHeight -> 74.dp
                    isCompactHeight -> 108.dp
                    screenHeight <= 800.dp -> 148.dp
                    else -> 182.dp
                }
                val headlineSp = when {
                    isUltraNarrow -> 15f
                    isUltraShortHeight -> 18f
                    isCompactHeight -> 21f
                    screenHeight <= 800.dp -> 25f
                    else -> 29f
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .widthIn(max = 610.dp)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(
                        when {
                            isUltraShortHeight -> 6.dp
                            isCompactHeight -> 8.dp
                            else -> 14.dp
                        },
                        Alignment.CenterVertically
                    )
                ) {
                    BootstrapHeroSection(
                        heartSize = heartSize,
                        headlineSizeSp = headlineSp,
                        showCopy = !isUltraShortHeight,
                        showEcg = !isUltraNarrow,
                        compact = isCompactHeight || isUltraShortHeight
                    )

                    BootstrapProgressCard(
                        statusTitle = statusTitle,
                        progress = animatedProgress,
                        taskStates = taskStates,
                        compact = isCompactHeight || isUltraShortHeight || screenWidth <= 380.dp,
                        hideSubtitles = isUltraShortHeight,
                        hideTasks = isUltraNarrow
                    )
                }
            }

            // ── BOTTOM: Footer ("Great things take a little time...") ─────────
            BootstrapFooter(compact = isCompactHeight || isUltraShortHeight || isUltraNarrow)
        }

        // 4. Notification Rationale Overlay (matches #notificationOverlay)
        NotificationRationaleOverlay(
            visible = showNotificationRationale && !isUltraNarrow,
            onEnableClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    showNotificationRationale = false
                    rationaleDecisionDeferred?.complete(true)
                }
            },
            onDismissClick = {
                showNotificationRationale = false
                rationaleDecisionDeferred?.complete(false)
            }
        )
    }
}

// ============================================================================
// SUB-COMPONENTS MATCHING INDEX.HTML SECTIONS
// ============================================================================

@Composable
private fun BootstrapBackdropCanvas() {
    Canvas(modifier = Modifier.fillMaxSize()) {
        // Base 160deg linear gradient
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(
                    BootstrapColors.BgTop,
                    BootstrapColors.BgMid,
                    BootstrapColors.BgTop
                ),
                start = Offset.Zero,
                end = Offset(size.width * 0.45f, size.height)
            )
        )

        // Top-center radial glow
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(BootstrapColors.RadialGlowBlue, Color.Transparent),
                center = Offset(size.width * 0.5f, size.height * 0.36f),
                radius = size.maxDimension * 0.45f
            ),
            radius = size.maxDimension * 0.45f,
            center = Offset(size.width * 0.5f, size.height * 0.36f)
        )

        // Bottom radial glow
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(BootstrapColors.RadialGlowDeep, Color.Transparent),
                center = Offset(size.width * 0.5f, size.height),
                radius = size.maxDimension * 0.48f
            ),
            radius = size.maxDimension * 0.48f,
            center = Offset(size.width * 0.5f, size.height)
        )

        // Ambient blurred accent orbs
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(BootstrapColors.AmbientOne.copy(alpha = 0.20f), Color.Transparent),
                center = Offset(0f, size.height * 0.22f),
                radius = 220.dp.toPx()
            ),
            radius = 220.dp.toPx(),
            center = Offset(0f, size.height * 0.22f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(BootstrapColors.AmbientTwo.copy(alpha = 0.18f), Color.Transparent),
                center = Offset(size.width, size.height * 0.52f),
                radius = 220.dp.toPx()
            ),
            radius = 220.dp.toPx(),
            center = Offset(size.width, size.height * 0.52f)
        )

        // 38dp subtle architectural grid faded vertically
        val step = 38.dp.toPx()
        var x = 0f
        while (x <= size.width) {
            drawLine(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        BootstrapColors.GridLine,
                        BootstrapColors.GridLine,
                        Color.Transparent
                    )
                ),
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 1.dp.toPx()
            )
            x += step
        }
        var y = 0f
        while (y <= size.height) {
            val verticalRatio = (y / size.height).coerceIn(0f, 1f)
            val edgeFade = when {
                verticalRatio < 0.25f -> verticalRatio / 0.25f
                verticalRatio > 0.75f -> (1f - verticalRatio) / 0.25f
                else -> 1f
            }
            if (edgeFade > 0.02f) {
                drawLine(
                    color = BootstrapColors.GridLine.copy(alpha = BootstrapColors.GridLine.alpha * edgeFade),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx()
                )
            }
            y += step
        }
    }
}

@Composable
private fun BootstrapReferralPill(
    code: String,
    modifier: Modifier = Modifier
) {
    val pulseTransition = rememberInfiniteTransition(label = "referral_pulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "referral_scale"
    )
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "referral_alpha"
    )

    Surface(
        modifier = modifier
            .scale(pulseScale)
            .alpha(pulseAlpha),
        shape = CircleShape,
        color = Color(0x8C000000),
        border = BorderStroke(1.dp, Color(0x662563EB)),
        shadowElevation = 6.dp
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = Color(0xFF60A5FA), fontSize = 12.sp)) {
                    append("🎯 Referral: ")
                }
                withStyle(
                    SpanStyle(
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                ) {
                    append(code)
                }
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            letterSpacing = 0.5.sp
        )
    }
}

@Composable
private fun BootstrapBrandHeader(
    compact: Boolean,
    ultraNarrow: Boolean
) {
    val logoWidth = when {
        ultraNarrow -> 28.dp
        compact -> 38.dp
        else -> 50.dp
    }
    val logoHeight = when {
        ultraNarrow -> 24.dp
        compact -> 32.dp
        else -> 42.dp
    }
    val fontSize = when {
        ultraNarrow -> 22.sp
        compact -> 32.sp
        else -> 42.sp
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 11.dp)
    ) {
        Image(
            painter = painterResource(id = R.drawable.logo),
            contentDescription = "MedVix Logo",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .width(logoWidth)
                .height(logoHeight)
        )

        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = BootstrapColors.TextWhite)) {
                    append("Med")
                }
                withStyle(
                    SpanStyle(
                        brush = Brush.linearGradient(
                            colors = listOf(BootstrapColors.CyanBright, BootstrapColors.BluePrimary)
                        )
                    )
                ) {
                    append("Vix")
                }
            },
            style = TextStyle(
                fontSize = fontSize,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-1.8).sp
            )
        )
    }
}

@Composable
private fun BootstrapTagline(compact: Boolean) {
    val items = listOf("LEARN", "PRACTICE", "CONNECT", "GROW", "ACHIEVE")
    Text(
        text = buildAnnotatedString {
            items.forEachIndexed { idx, word ->
                withStyle(SpanStyle(color = BootstrapColors.TextTagline)) {
                    append(word)
                }
                if (idx < items.lastIndex) {
                    withStyle(SpanStyle(color = BootstrapColors.CyanDot)) {
                        append("  ·  ")
                    }
                }
            }
        },
        style = TextStyle(
            fontSize = if (compact) 8.5.sp else 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = if (compact) 1.2.sp else 2.2.sp
        ),
        textAlign = TextAlign.Center
    )
}

@Composable
private fun BootstrapHeroSection(
    heartSize: Dp,
    headlineSizeSp: Float,
    showCopy: Boolean,
    showEcg: Boolean,
    compact: Boolean
) {
    val infiniteTransition = rememberInfiniteTransition(label = "hero_animations")

    val orbitOneAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 12_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbit_one"
    )

    val orbitTwoAngle by infiniteTransition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 25_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbit_two"
    )

    val ecgPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3_500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ecg_phase"
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Heart + Orbits + Left/Right ECG Traces
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(heartSize),
            contentAlignment = Alignment.Center
        ) {
            if (showEcg) {
                // Left ECG trace
                BootstrapEcgTrace(
                    phase = ecgPhase,
                    mirrored = false,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth(0.34f)
                        .height(if (compact) 32.dp else 54.dp)
                        .offset(y = (-4).dp)
                )
                // Right ECG trace (mirrored)
                BootstrapEcgTrace(
                    phase = ecgPhase,
                    mirrored = true,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxWidth(0.34f)
                        .height(if (compact) 32.dp else 54.dp)
                        .offset(y = (-4).dp)
                )
            }

            // Heart Orbit Container
            Box(
                modifier = Modifier
                    .size(heartSize)
                    .aspectRatio(1f),
                contentAlignment = Alignment.Center
            ) {
                // Outer dashed reverse-rotating orbit
                Canvas(
                    modifier = Modifier
                        .fillMaxSize(0.98f)
                        .rotate(orbitTwoAngle)
                ) {
                    drawCircle(
                        color = Color(0x3800C3FF),
                        style = Stroke(
                            width = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                        )
                    )
                }

                // Inner solid forward-rotating orbit
                Canvas(
                    modifier = Modifier
                        .fillMaxSize(0.82f)
                        .rotate(orbitOneAngle)
                ) {
                    drawCircle(
                        color = Color(0x6B0091FF),
                        style = Stroke(width = 1.2.dp.toPx())
                    )
                }

                // Soft blue radial glow behind heart PNG
                Canvas(modifier = Modifier.fillMaxSize(0.76f)) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0x5C0080FF),
                                Color(0x1F0080FF),
                                Color.Transparent
                            )
                        )
                    )
                }

                // Heart artwork (`res/drawable/medvix_heart.png`) with soft vignette blend
                Image(
                    painter = painterResource(id = R.drawable.medvix_heart),
                    contentDescription = "MedVix Anatomical Heart",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize(0.84f)
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                brush = Brush.radialGradient(
                                    0.46f to Color.Transparent,
                                    0.64f to BootstrapColors.BgMid.copy(alpha = 0.45f),
                                    0.85f to BootstrapColors.BgTop.copy(alpha = 0.92f)
                                ),
                                blendMode = BlendMode.SrcAtop
                            )
                        }
                )
            }
        }

        Spacer(modifier = Modifier.height(if (compact) 2.dp else 6.dp))

        // Hero Headline
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = BootstrapColors.TextWhite)) {
                    append("Your Medical Journey\n")
                }
                withStyle(SpanStyle(color = BootstrapColors.CyanAccent)) {
                    append("Starts Here")
                }
            },
            style = TextStyle(
                fontSize = headlineSizeSp.sp,
                lineHeight = (headlineSizeSp * 1.15f).sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.6).sp
            ),
            textAlign = TextAlign.Center
        )

        if (showCopy) {
            Spacer(modifier = Modifier.height(if (compact) 4.dp else 8.dp))
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = BootstrapColors.TextHeroCopy)) {
                        append("Preparing the best learning experience for you")
                    }
                    withStyle(SpanStyle(color = Color(0xFF17C7F4), fontWeight = FontWeight.Bold)) {
                        append("...")
                    }
                },
                style = TextStyle(
                    fontSize = if (compact) 11.sp else 13.5.sp,
                    lineHeight = if (compact) 15.sp else 19.sp
                ),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }
    }
}

@Composable
private fun BootstrapEcgTrace(
    phase: Float,
    mirrored: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        fun sx(x: Float): Float = (x / 360f) * w
        fun sy(y: Float): Float = (y / 100f) * h

        val fullPath = Path().apply {
            moveTo(sx(0f), sy(53f))
            lineTo(sx(105f), sy(53f))
            lineTo(sx(117f), sy(52f))
            lineTo(sx(126f), sy(37f))
            lineTo(sx(138f), sy(68f))
            lineTo(sx(151f), sy(0f))
            lineTo(sx(166f), sy(83f))
            lineTo(sx(179f), sy(46f))
            lineTo(sx(191f), sy(53f))
            lineTo(sx(360f), sy(53f))
        }

        val measure = PathMeasure().apply { setPath(fullPath, false) }
        val totalLen = measure.length
        if (totalLen <= 0f) return@Canvas

        val drawAction: () -> Unit = {
            // 1. Base ECG line
            val baseEnd = ((phase / 0.45f).coerceIn(0f, 1f)) * totalLen
            val baseSegment = Path()
            measure.getSegment(0f, baseEnd, baseSegment, true)
            drawPath(
                path = baseSegment,
                color = BootstrapColors.EcgBase.copy(alpha = 0.85f),
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )

            // 2. Traveling outer glow pulse
            val head = phase * totalLen
            val glowTail = (head - totalLen * 0.14f).coerceAtLeast(0f)
            if (head > glowTail) {
                val glowSegment = Path()
                measure.getSegment(glowTail, head, glowSegment, true)
                drawPath(
                    path = glowSegment,
                    color = BootstrapColors.EcgGlow.copy(alpha = 0.65f),
                    style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }

            // 3. Traveling bright core highlight
            val coreTail = (head - totalLen * 0.06f).coerceAtLeast(0f)
            if (head > coreTail) {
                val coreSegment = Path()
                measure.getSegment(coreTail, head, coreSegment, true)
                drawPath(
                    path = coreSegment,
                    color = BootstrapColors.EcgCore,
                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
        }

        if (mirrored) {
            scale(scaleX = -1f, scaleY = 1f, pivot = Offset(w / 2f, h / 2f)) {
                drawAction()
            }
        } else {
            drawAction()
        }
    }
}

@Composable
private fun BootstrapProgressCard(
    statusTitle: String,
    progress: Float,
    taskStates: Map<BootstrapTaskKey, BootstrapTaskState>,
    compact: Boolean,
    hideSubtitles: Boolean,
    hideTasks: Boolean
) {
    val cardRadius = if (compact) 16.dp else 24.dp
    val innerPad = if (compact) 10.dp else 14.dp
    val percentInt = (progress.coerceIn(0f, 1f) * 100f).toInt()

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(cardRadius))
            .background(
                brush = Brush.linearGradient(
                    colors = listOf(BootstrapColors.PanelTop, BootstrapColors.PanelBottom)
                )
            )
            .border(1.dp, BootstrapColors.PanelBorder, RoundedCornerShape(cardRadius))
            .padding(innerPad)
    ) {
        Column {
            // Progress Header Box (`rgba(255,255,255,.035)`)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.035f))
                    .padding(
                        horizontal = if (compact) 10.dp else 12.dp,
                        vertical = if (compact) 9.dp else 13.dp
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp)
            ) {
                BootstrapConicSpinner(size = if (compact) 24.dp else 30.dp)

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = statusTitle,
                            color = BootstrapColors.TextWhite,
                            fontSize = if (compact) 12.sp else 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "$percentInt%",
                            color = BootstrapColors.TextProgressPercent,
                            fontSize = if (compact) 12.sp else 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Spacer(modifier = Modifier.height(if (compact) 6.dp else 10.dp))

                    // Progress Track & Gradient Fill
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (compact) 6.dp else 8.dp)
                            .clip(CircleShape)
                            .background(BootstrapColors.TrackBg)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(
                                            Color(0xFF09C7F4),
                                            BootstrapColors.BluePrimary
                                        )
                                    )
                                )
                        )
                    }
                }
            }

            // 4-Item Task List
            if (!hideTasks) {
                Spacer(modifier = Modifier.height(if (compact) 8.dp else 14.dp))
                Column(
                    modifier = Modifier.padding(horizontal = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 11.dp)
                ) {
                    BootstrapTaskKey.entries.forEach { task ->
                        val state = taskStates[task] ?: BootstrapTaskState.PENDING
                        BootstrapTaskRow(
                            task = task,
                            state = state,
                            compact = compact,
                            hideSubtitle = hideSubtitles
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BootstrapConicSpinner(size: Dp) {
    val infiniteTransition = rememberInfiniteTransition(label = "spinner_transition")
    val angle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "spinner_angle"
    )

    Canvas(
        modifier = Modifier
            .size(size)
            .rotate(angle)
    ) {
        val strokePx = 3.5.dp.toPx()
        drawArc(
            brush = Brush.sweepGradient(
                0.0f to Color.Transparent,
                0.35f to BootstrapColors.BluePrimary.copy(alpha = 0.25f),
                0.78f to BootstrapColors.BluePrimary,
                0.95f to BootstrapColors.BlueDeep,
                1.0f to Color.Transparent
            ),
            startAngle = 0f,
            sweepAngle = 320f,
            useCenter = false,
            style = Stroke(width = strokePx, cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun BootstrapTaskRow(
    task: BootstrapTaskKey,
    state: BootstrapTaskState,
    compact: Boolean,
    hideSubtitle: Boolean
) {
    val badgeSize = if (compact) 24.dp else 31.dp
    val spinTransition = rememberInfiniteTransition(label = "task_spin_${task.name}")
    val activeAngle by spinTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "task_ring_${task.name}"
    )

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 9.dp else 12.dp)
    ) {
        Box(
            modifier = Modifier.size(badgeSize),
            contentAlignment = Alignment.Center
        ) {
            when (state) {
                BootstrapTaskState.DONE -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(BootstrapColors.TaskDoneBg)
                            .border(1.8.dp, BootstrapColors.TaskDoneBorder, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "✓",
                            color = BootstrapColors.TaskDoneText,
                            fontSize = if (compact) 12.sp else 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                BootstrapTaskState.ACTIVE -> {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .rotate(activeAngle)
                    ) {
                        drawArc(
                            brush = Brush.sweepGradient(
                                0.0f to Color.Transparent,
                                0.55f to BootstrapColors.BluePrimary.copy(alpha = 0.35f),
                                0.85f to BootstrapColors.CyanAccent,
                                0.96f to BootstrapColors.EcgCore,
                                1.0f to Color.Transparent
                            ),
                            startAngle = 0f,
                            sweepAngle = 300f,
                            useCenter = false,
                            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                    Text(
                        text = task.number.toString(),
                        color = BootstrapColors.TaskActiveIcon,
                        fontSize = if (compact) 10.5.sp else 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                BootstrapTaskState.PENDING -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .border(1.8.dp, BootstrapColors.TaskPendingBorder, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = task.number.toString(),
                            color = BootstrapColors.TaskPendingText,
                            fontSize = if (compact) 10.5.sp else 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = task.title,
                color = if (state == BootstrapTaskState.ACTIVE) Color.White else BootstrapColors.TextTaskTitle,
                fontSize = if (compact) 11.5.sp else 13.5.sp,
                fontWeight = FontWeight.SemiBold
            )
            if (!hideSubtitle) {
                Text(
                    text = task.subtitle,
                    color = BootstrapColors.TextTaskSub,
                    fontSize = if (compact) 9.5.sp else 11.5.sp,
                    lineHeight = if (compact) 12.sp else 15.sp
                )
            }
        }
    }
}

@Composable
private fun BootstrapFooter(compact: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp, Alignment.CenterHorizontally)
    ) {
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .widthIn(min = 20.dp, max = 80.dp)
                .height(1.dp)
                .background(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.Transparent, BootstrapColors.BluePrimary)
                    )
                )
        )
        Text(
            text = "Great things take a little time...",
            color = BootstrapColors.FooterBlue,
            fontSize = if (compact) 10.sp else 12.5.sp,
            textAlign = TextAlign.Center
        )
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .widthIn(min = 20.dp, max = 80.dp)
                .height(1.dp)
                .background(
                    brush = Brush.horizontalGradient(
                        colors = listOf(BootstrapColors.BluePrimary, Color.Transparent)
                    )
                )
        )
    }
}

// ============================================================================
// NOTIFICATION RATIONALE OVERLAY (`#notificationOverlay`)
// ============================================================================

@Composable
fun NotificationRationaleOverlay(
    visible: Boolean,
    onEnableClick: () -> Unit,
    onDismissClick: () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(240)) + scaleIn(initialScale = 0.97f, animationSpec = tween(260)),
        exit = fadeOut(tween(180))
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(BootstrapColors.OverlayScrim)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(30.dp))
                    .background(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                BootstrapColors.CardTop,
                                BootstrapColors.CardMid,
                                BootstrapColors.CardBottom
                            )
                        )
                    )
                    .border(1.dp, BootstrapColors.CardBorder, RoundedCornerShape(30.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 24.dp)
            ) {
                // Close × button in top-right
                IconButton(
                    onClick = onDismissClick,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(34.dp)
                ) {
                    Text(
                        text = "×",
                        color = Color(0xFF7196C2),
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Normal
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Glowing Bell Circle
                    Box(
                        modifier = Modifier
                            .size(84.dp)
                            .clip(CircleShape)
                            .background(
                                brush = Brush.radialGradient(
                                    colors = listOf(BootstrapColors.BellCenter, BootstrapColors.BellOuter)
                                )
                            )
                            .border(2.5.dp, BootstrapColors.BellBorder, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        BellVectorIcon(modifier = Modifier.size(42.dp))
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "STAY IN THE LOOP",
                        color = BootstrapColors.EyebrowCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.8.sp
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = BootstrapColors.TextWhite)) {
                                append("Let ")
                            }
                            withStyle(SpanStyle(color = BootstrapColors.TitleCyan)) {
                                append("MedVix")
                            }
                            withStyle(SpanStyle(color = BootstrapColors.TextWhite)) {
                                append(" keep you updated")
                            }
                        },
                        style = TextStyle(
                            fontSize = 24.sp,
                            lineHeight = 29.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.5).sp
                        ),
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "Get important announcements, new resources, exam reminders and updates directly on your device.",
                        color = BootstrapColors.CopyMuted,
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(max = 460.dp)
                    )

                    Spacer(modifier = Modifier.height(18.dp))

                    // 3 Benefits Container
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(BootstrapColors.BenefitBoxBg)
                            .border(1.dp, BootstrapColors.BenefitBorder, RoundedCornerShape(20.dp))
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                    ) {
                        RationaleBenefitRow(
                            title = "New resources",
                            subtitle = "Know when notes and past papers arrive.",
                            iconContent = { BookVectorIcon(modifier = Modifier.size(28.dp)) }
                        )
                        HorizontalDivider(color = Color(0x336997D1))
                        RationaleBenefitRow(
                            title = "Exam reminders",
                            subtitle = "Stay on top of important academic dates.",
                            iconContent = { CalendarVectorIcon(modifier = Modifier.size(28.dp)) }
                        )
                        HorizontalDivider(color = Color(0x336997D1))
                        RationaleBenefitRow(
                            title = "Announcements",
                            subtitle = "Don't miss important MedVix updates.",
                            iconContent = { MegaphoneVectorIcon(modifier = Modifier.size(28.dp)) }
                        )
                    }

                    Spacer(modifier = Modifier.height(20.dp))

                    // Primary Pill CTA ("Enable notifications")
                    Button(
                        onClick = onEnableClick,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(CircleShape)
                            .background(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(Color(0xFF08C9E8), BootstrapColors.BluePrimary)
                                )
                            )
                    ) {
                        Text(
                            text = "Enable notifications",
                            color = BootstrapColors.ButtonTextDark,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // Secondary Text Button ("Not now")
                    TextButton(onClick = onDismissClick) {
                        Text(
                            text = "Not now",
                            color = BootstrapColors.NotNowBlue,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    HorizontalDivider(
                        color = Color(0x296997D1),
                        modifier = Modifier.padding(top = 6.dp, bottom = 12.dp)
                    )

                    // Footnote with Gear icon
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                    ) {
                        GearVectorIcon(modifier = Modifier.size(18.dp))
                        Text(
                            text = "You can always enable notifications later in Settings.",
                            color = BootstrapColors.FootnoteText,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RationaleBenefitRow(
    title: String,
    subtitle: String,
    iconContent: @Composable () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 11.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            BootstrapColors.BenefitIconTop,
                            BootstrapColors.BenefitIconBottom
                        )
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            iconContent()
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = BootstrapColors.TextWhite,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = BootstrapColors.TextHeroCopy,
                fontSize = 13.sp,
                lineHeight = 17.sp
            )
        }
    }
}

// ============================================================================
// CUSTOM VECTOR ICONS (MATCHING SVGS IN INDEX.HTML)
// ============================================================================

@Composable
private fun BellVectorIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 48f
        val bellBody = Path().apply {
            moveTo(24f * s, 5f * s)
            cubicTo(18f * s, 5f * s, 14f * s, 9.8f * s, 14f * s, 16f * s)
            lineTo(14f * s, 22.2f * s)
            cubicTo(14f * s, 25.3f * s, 12.8f * s, 27.6f * s, 10.5f * s, 30f * s)
            cubicTo(9.6f * s, 30.9f * s, 10.2f * s, 32.5f * s, 11.5f * s, 32.5f * s)
            lineTo(36.5f * s, 32.5f * s)
            cubicTo(37.8f * s, 32.5f * s, 38.4f * s, 30.9f * s, 37.5f * s, 30f * s)
            cubicTo(35.2f * s, 27.6f * s, 34f * s, 25.3f * s, 34f * s, 22.2f * s)
            lineTo(34f * s, 16f * s)
            cubicTo(34f * s, 9.8f * s, 30f * s, 5f * s, 24f * s, 5f * s)
            close()
        }
        drawPath(path = bellBody, color = Color.White)
        drawArc(
            color = Color.White,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = true,
            topLeft = Offset(19f * s, 32f * s),
            size = Size(10f * s, 10f * s)
        )
    }
}

@Composable
private fun BookVectorIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 48f
        val stroke = Stroke(width = 2.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val book = Path().apply {
            moveTo(6f * s, 11f * s)
            quadraticTo(15f * s, 8f * s, 24f * s, 13f * s)
            lineTo(24f * s, 39f * s)
            quadraticTo(15f * s, 34f * s, 6f * s, 37f * s)
            close()

            moveTo(42f * s, 11f * s)
            quadraticTo(33f * s, 8f * s, 24f * s, 13f * s)
            lineTo(24f * s, 39f * s)
            quadraticTo(33f * s, 34f * s, 42f * s, 37f * s)
            close()
        }
        drawPath(path = book, color = BootstrapColors.BenefitStroke, style = stroke)
    }
}

@Composable
private fun CalendarVectorIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 48f
        val stroke = Stroke(width = 2.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = BootstrapColors.BenefitStroke,
            topLeft = Offset(7f * s, 11f * s),
            size = Size(34f * s, 30f * s),
            cornerRadius = CornerRadius(4f * s, 4f * s),
            style = stroke
        )
        drawLine(BootstrapColors.BenefitStroke, Offset(15f * s, 6f * s), Offset(15f * s, 16f * s), 2.6f * s, StrokeCap.Round)
        drawLine(BootstrapColors.BenefitStroke, Offset(33f * s, 6f * s), Offset(33f * s, 16f * s), 2.6f * s, StrokeCap.Round)
        drawLine(BootstrapColors.BenefitStroke, Offset(7f * s, 20f * s), Offset(41f * s, 20f * s), 2.6f * s, StrokeCap.Round)
        drawLine(BootstrapColors.BenefitStroke, Offset(15f * s, 27f * s), Offset(20f * s, 27f * s), 2.6f * s, StrokeCap.Round)
        drawLine(BootstrapColors.BenefitStroke, Offset(27f * s, 27f * s), Offset(32f * s, 27f * s), 2.6f * s, StrokeCap.Round)
        drawLine(BootstrapColors.BenefitStroke, Offset(15f * s, 34f * s), Offset(20f * s, 34f * s), 2.6f * s, StrokeCap.Round)
        drawLine(BootstrapColors.BenefitStroke, Offset(27f * s, 34f * s), Offset(32f * s, 34f * s), 2.6f * s, StrokeCap.Round)
    }
}

@Composable
private fun MegaphoneVectorIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 48f
        val horn = Path().apply {
            moveTo(7f * s, 19.5f * s)
            lineTo(17f * s, 19.5f * s)
            lineTo(34f * s, 11f * s)
            lineTo(34f * s, 37f * s)
            lineTo(17f * s, 28.5f * s)
            lineTo(7f * s, 28.5f * s)
            close()
        }
        drawPath(
            path = horn,
            brush = Brush.linearGradient(listOf(Color(0xFF42E4FF), Color(0xFF0875FF)))
        )
        drawPath(
            path = horn,
            color = Color(0xFF9DEEFF),
            style = Stroke(width = 1.4f * s, join = StrokeJoin.Round)
        )

        val handle = Path().apply {
            moveTo(17f * s, 28.5f * s)
            lineTo(20.5f * s, 41f * s)
            lineTo(27f * s, 41f * s)
            lineTo(23.5f * s, 31.7f * s)
            close()
        }
        drawPath(path = handle, color = Color(0xFF0875FF))

        val wave1 = Path().apply {
            moveTo(38f * s, 19f * s)
            quadraticTo(44f * s, 24f * s, 38f * s, 29f * s)
        }
        val wave2 = Path().apply {
            moveTo(41f * s, 14f * s)
            quadraticTo(49f * s, 24f * s, 41f * s, 34f * s)
        }
        val waveStroke = Stroke(width = 2.4f * s, cap = StrokeCap.Round)
        drawPath(wave1, Color(0xFF42DFFF), style = waveStroke)
        drawPath(wave2, Color(0xFF42DFFF), style = waveStroke)
    }
}

@Composable
private fun GearVectorIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val rOuter = size.minDimension * 0.44f
        val rInner = size.minDimension * 0.30f
        drawCircle(color = BootstrapColors.GearColor, radius = rInner, center = center)
        for (i in 0 until 8) {
            val rad = Math.toRadians((i * 45).toDouble())
            val start = Offset(
                center.x + (kotlin.math.cos(rad) * (rInner * 0.8f)).toFloat(),
                center.y + (kotlin.math.sin(rad) * (rInner * 0.8f)).toFloat()
            )
            val end = Offset(
                center.x + (kotlin.math.cos(rad) * rOuter).toFloat(),
                center.y + (kotlin.math.sin(rad) * rOuter).toFloat()
            )
            drawLine(BootstrapColors.GearColor, start, end, 2.5.dp.toPx(), StrokeCap.Round)
        }
        drawCircle(color = BootstrapColors.CardMid, radius = size.minDimension * 0.14f, center = center)
    }
}

// ============================================================================
// GOOGLE PLAY FLEXIBLE IN-APP UPDATE BANNER (`#play-update-banner`)
// ============================================================================

@Composable
fun MedvixPlayUpdateBanner(
    visible: Boolean,
    isRestarting: Boolean = false,
    onRestartClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            color = Color(0xFF0F172A),
            shadowElevation = 12.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "MedVix update ready",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Restart to apply the new version.",
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 12.5.sp
                    )
                }

                Button(
                    onClick = onRestartClick,
                    enabled = !isRestarting,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF22C55E),
                        contentColor = Color.White,
                        disabledContainerColor = Color(0xFF64748B),
                        disabledContentColor = Color.White.copy(alpha = 0.85f)
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = if (isRestarting) "RESTARTING…" else "RESTART",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.4.sp
                    )
                }
            }
        }
    }
}