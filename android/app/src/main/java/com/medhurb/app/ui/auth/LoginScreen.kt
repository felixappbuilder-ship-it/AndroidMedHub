package com.medhurb.app.ui.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.medhurb.app.MedvixApplication
import com.medhurb.app.R
import com.medhurb.app.data.repository.AccountRepository.GoogleLoginOutcome
import com.medhurb.app.data.repository.AccountRepository.LoginOutcome
import com.medhurb.app.system.notifications.NotificationHelper
import com.medhurb.app.system.notifications.StudyReminderWorker
import com.medhurb.app.ui.theme.MedvixAlertBanner
import com.medhurb.app.ui.theme.MedvixAlertKind
import com.medhurb.app.ui.theme.MedvixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// ============================================================================
// 1. LIGHT & DARK COLOR PALETTE (MATCHING REFERENCE SCREENSHOT)
// ============================================================================

private data class LoginPalette(
    val bgTop: Color,
    val bgBottom: Color,
    val wordmarkText: Color,
    val headingText: Color,
    val subtitleText: Color,
    val segmentTrackBg: Color,
    val segmentActiveBg: Color,
    val segmentActiveText: Color,
    val segmentInactiveText: Color,
    val inputBg: Color,
    val inputBorder: Color,
    val inputFocusedBorder: Color,
    val inputText: Color,
    val inputPlaceholder: Color,
    val inputIcon: Color,
    val checkboxActive: Color,
    val checkboxUncheckedBorder: Color,
    val linkBlue: Color,
    val ctaGradientStart: Color,
    val ctaGradientMid: Color,
    val ctaGradientEnd: Color,
    val ctaShadow: Color,
    val dividerLine: Color,
    val dividerText: Color,
    val googleBtnBg: Color,
    val googleBtnBorder: Color,
    val googleBtnText: Color,
    val footerMuted: Color,
    val dialogSurface: Color,
    val dialogBorder: Color,
    val deviceCardBg: Color,
    val dangerBg: Color,
    val dangerText: Color
)

private val LightLoginPalette = LoginPalette(
    bgTop = Color(0xFFF6F9FE),
    bgBottom = Color(0xFFEEF4FC),
    wordmarkText = Color(0xFF0F172A),
    headingText = Color(0xFF0F172A),
    subtitleText = Color(0xFF334155),
    segmentTrackBg = Color(0xFFE3EAF4),
    segmentActiveBg = Color(0xFF006CE6),
    segmentActiveText = Color(0xFFFFFFFF),
    segmentInactiveText = Color(0xFF1E293B),
    inputBg = Color(0xFFFFFFFF),
    inputBorder = Color(0xFFD5DFEC),
    inputFocusedBorder = Color(0xFF006CE6),
    inputText = Color(0xFF0F172A),
    inputPlaceholder = Color(0xFF64748B),
    inputIcon = Color(0xFF475569),
    checkboxActive = Color(0xFF006CE6),
    checkboxUncheckedBorder = Color(0xFF94A3B8),
    linkBlue = Color(0xFF006CE6),
    ctaGradientStart = Color(0xFF0A84FF),
    ctaGradientMid = Color(0xFF0062D6),
    ctaGradientEnd = Color(0xFF0077F5),
    ctaShadow = Color(0x3D006CE6),
    dividerLine = Color(0xFFD0DBE9),
    dividerText = Color(0xFF64748B),
    googleBtnBg = Color(0xFFFFFFFF),
    googleBtnBorder = Color(0xFFD5DFEC),
    googleBtnText = Color(0xFF0F172A),
    footerMuted = Color(0xFF334155),
    dialogSurface = Color(0xFFFFFFFF),
    dialogBorder = Color(0xFFD5DFEC),
    deviceCardBg = Color(0xFFF8FAFC),
    dangerBg = Color(0xFFFEE2E2),
    dangerText = Color(0xFFDC2626)
)

private val DarkLoginPalette = LoginPalette(
    bgTop = Color(0xFF091120),
    bgBottom = Color(0xFF0D172A),
    wordmarkText = Color(0xFFF8FAFC),
    headingText = Color(0xFFF8FAFC),
    subtitleText = Color(0xFFCBD5E1),
    segmentTrackBg = Color(0xFF172338),
    segmentActiveBg = Color(0xFF0A78F5),
    segmentActiveText = Color(0xFFFFFFFF),
    segmentInactiveText = Color(0xFFCBD5E1),
    inputBg = Color(0xFF111C30),
    inputBorder = Color(0xFF26354D),
    inputFocusedBorder = Color(0xFF38BDF8),
    inputText = Color(0xFFF8FAFC),
    inputPlaceholder = Color(0xFF94A3B8),
    inputIcon = Color(0xFF94A3B8),
    checkboxActive = Color(0xFF0A78F5),
    checkboxUncheckedBorder = Color(0xFF475569),
    linkBlue = Color(0xFF38BDF8),
    ctaGradientStart = Color(0xFF0E8BFF),
    ctaGradientMid = Color(0xFF0066DE),
    ctaGradientEnd = Color(0xFF087EF7),
    ctaShadow = Color(0x52006CE6),
    dividerLine = Color(0xFF243248),
    dividerText = Color(0xFF94A3B8),
    googleBtnBg = Color(0xFF111C30),
    googleBtnBorder = Color(0xFF26354D),
    googleBtnText = Color(0xFFF8FAFC),
    footerMuted = Color(0xFFCBD5E1),
    dialogSurface = Color(0xFF111C30),
    dialogBorder = Color(0xFF2A3B56),
    deviceCardBg = Color(0xFF0B1322),
    dangerBg = Color(0x33EF4444),
    dangerText = Color(0xFFF87171)
)

// ============================================================================
// 2. REGISTERED DEVICE MODEL FOR DEVICE-LIMIT REMOVAL MODAL
// ============================================================================

data class RegisteredDeviceUi(
    val id: String,
    val deviceName: String,
    val platform: String,
    val lastActive: String,
    val isCurrentDevice: Boolean = false
)

private enum class PendingAuthSource {
    CREDENTIALS,
    GOOGLE
}

private const val PREF_REMEMBER_ME = "medvix.remember_me"
private const val PREF_SAVED_IDENTIFIER = "medvix.saved_identifier"
private const val GOOGLE_WEB_CLIENT_ID = "YOUR_GOOGLE_WEB_CLIENT_ID.apps.googleusercontent.com"

// ============================================================================
// 3. MAIN LOGIN SCREEN COMPOSABLE
// ============================================================================

/**
 * MedVix Login Screen — exact visual match to the Login / Signup design
 * with full light & dark theme support and end-to-end integration with:
 *  - [AccountRepository] (Email/Student ID login, Google OAuth, device-limit removal)
 *  - [SecurityManager] (device fingerprint, clock-tamper check, audit logging)
 *  - [AppPreferences] (encrypted Remember Me & saved identifier persistence)
 */
@Composable
fun LoginScreen(
    prefillEmail: String? = null,
    onLoginSuccess: () -> Unit,
    onNavigateToRegister: () -> Unit,
    onNavigateToForgotPassword: () -> Unit,
    onBack: () -> Unit = {}
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val container = remember(appContext) {
        runCatching { MedvixApplication.from(appContext).container }.getOrNull()
    }
    val accountRepository = container?.accountRepository
    val securityManager = container?.securityManager
    val appPreferences = container?.appPreferences

    val isOnline by (container?.networkMonitor?.isOnline?.collectAsState()
        ?: remember { mutableStateOf(true) })

    // Resolve Light vs Dark theme from AppPreferences or MedvixTheme
    val systemIsDark = MedvixTheme.isDark
    val isDark = remember(systemIsDark, appPreferences) {
        when (appPreferences?.getString("theme", null)?.lowercase()) {
            "dark" -> true
            "light" -> false
            else -> systemIsDark
        }
    }
    val palette = if (isDark) DarkLoginPalette else LightLoginPalette

    // Form state (restores Remember Me + saved Email/Student ID from encrypted AppPreferences)
    var identifier by remember {
        val savedRemember = appPreferences?.getBoolean(PREF_REMEMBER_ME, true) ?: true
        val initialValue = when {
            !prefillEmail.isNullOrBlank() -> prefillEmail.trim()
            savedRemember -> appPreferences?.getString(PREF_SAVED_IDENTIFIER, "").orEmpty()
            else -> ""
        }
        mutableStateOf(initialValue)
    }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var rememberMe by remember {
        mutableStateOf(appPreferences?.getBoolean(PREF_REMEMBER_ME, true) ?: true)
    }

    var isSigningIn by remember { mutableStateOf(false) }
    var isGoogleSigningIn by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Device-limit modal state ("Remove Device UI")
    var showDeviceLimitModal by remember { mutableStateOf(false) }
    var maxAllowedDevices by remember { mutableStateOf(2) }
    var pendingAuthSource by remember { mutableStateOf(PendingAuthSource.CREDENTIALS) }
    var cachedGoogleIdToken by remember { mutableStateOf<String?>(null) }
    // ADDED: server-issued switchToken from LoginOutcome.DeviceLimitReached / GoogleLoginOutcome.DeviceLimitReached.
    // Required as the first argument to AccountRepository.removeDeviceAndContinue().
    var pendingSwitchToken by remember { mutableStateOf<String?>(null) }
    var removingDeviceId by remember { mutableStateOf<String?>(null) }
    var deviceModalError by remember { mutableStateOf<String?>(null) }
    val registeredDevices = remember { mutableStateListOf<RegisteredDeviceUi>() }

    // Persist Remember Me toggle immediately
    fun onRememberMeChanged(checked: Boolean) {
        rememberMe = checked
        appPreferences?.setBoolean(PREF_REMEMBER_ME, checked)
        if (!checked) {
            appPreferences?.setString(PREF_SAVED_IDENTIFIER, "")
        } else if (identifier.isNotBlank()) {
            appPreferences?.setString(PREF_SAVED_IDENTIFIER, identifier.trim())
        }
    }

    // Complete login housekeeping (save identifier, sync FCM token & reminders, navigate Home)
    suspend fun finalizeAuthenticatedSession(usedIdentifier: String) {
        if (rememberMe) {
            appPreferences?.setBoolean(PREF_REMEMBER_ME, true)
            appPreferences?.setString(PREF_SAVED_IDENTIFIER, usedIdentifier.trim())
        } else {
            appPreferences?.setBoolean(PREF_REMEMBER_ME, false)
            appPreferences?.setString(PREF_SAVED_IDENTIFIER, "")
        }

        withContext(Dispatchers.IO) {
            runCatching {
                val cachedToken = NotificationHelper.getCachedFcmToken(appContext)
                if (cachedToken.isNotBlank()) {
                    container?.notificationRepository?.syncFcmToken(cachedToken)
                }
            }
            runCatching {
                StudyReminderWorker.triggerImmediateReconcile(appContext)
            }
        }
        onLoginSuccess()
    }

    // Execute Email / Student ID + Password Login
    fun submitCredentialsLogin() {
        focusManager.clearFocus()
        val cleanIdentifier = identifier.trim()

        if (cleanIdentifier.isEmpty()) {
            errorMessage = "Please enter your Email or Student ID."
            return
        }
        if (password.isEmpty()) {
            errorMessage = "Please enter your password."
            return
        }
        if (!isOnline) {
            errorMessage = "You are offline. Connect to the internet to sign in."
            return
        }

        errorMessage = null
        isSigningIn = true

        scope.launch {
            try {
                // 1. SecurityManager integrity & device metadata check
                val timeOk = withContext(Dispatchers.IO) {
                    runCatching { securityManager?.verifyTimeIntegrity() ?: true }.getOrDefault(true)
                }
                if (!timeOk) {
                    runCatching {
                        securityManager?.logSecurityEvent(
                            event = "LOGIN_CLOCK_TAMPER_DETECTED",
                            details = "Device clock failed monotonic verification during sign-in."
                        )
                    }
                    errorMessage = "Device date & time appear out of sync. Enable automatic time in Settings and try again."
                    isSigningIn = false
                    return@launch
                }

                val deviceName = withContext(Dispatchers.IO) {
                    runCatching { securityManager?.getDeviceName() }.getOrNull()
                        ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
                }

                // 2. Authenticate via AccountRepository
                if (accountRepository == null) {
                    errorMessage = "Account service unavailable. Please restart the app."
                    isSigningIn = false
                    return@launch
                }

                // AccountRepository builds its own device identity (buildDeviceIdentity())
                // — the login() signature takes identifier + password only.
                val result = withContext(Dispatchers.IO) {
                    accountRepository.login(
                        identifier = cleanIdentifier,
                        password = password
                    )
                }

                when (result) {
                    is LoginOutcome.Success -> {
                        runCatching {
                            securityManager?.logSecurityEvent(
                                event = "LOGIN_SUCCESS",
                                details = "Authenticated via credentials on $deviceName"
                            )
                        }
                        finalizeAuthenticatedSession(cleanIdentifier)
                    }

                    is LoginOutcome.DeviceLimitReached -> {
                        runCatching {
                            securityManager?.logSecurityEvent(
                                event = "LOGIN_DEVICE_LIMIT_REACHED",
                                details = "Max devices (${result.maxDevices}) reached for $cleanIdentifier"
                            )
                        }
                        pendingAuthSource = PendingAuthSource.CREDENTIALS
                        pendingSwitchToken = result.switchToken
                        maxAllowedDevices = result.maxDevices
                        registeredDevices.clear()
                        registeredDevices.addAll(result.devices.toRegisteredDeviceUiList())
                        deviceModalError = null
                        showDeviceLimitModal = true
                    }
                }
            } catch (e: Exception) {
                errorMessage = e.message ?: "Sign-in failed. Please try again."
            } finally {
                isSigningIn = false
            }
        }
    }

    // Execute Google Sign-In via Android Credential Manager -> AccountRepository
    fun submitGoogleLogin() {
        focusManager.clearFocus()
        if (!isOnline) {
            errorMessage = "You are offline. Connect to the internet to continue with Google."
            return
        }

        val activity = context.findActivity()
        if (activity == null) {
            errorMessage = "Unable to launch Google Sign-In from this screen."
            return
        }

        errorMessage = null
        isGoogleSigningIn = true

        scope.launch {
            try {
                val credentialManager = CredentialManager.create(activity)
                val googleIdOption = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(GOOGLE_WEB_CLIENT_ID)
                    .setAutoSelectEnabled(false)
                    .build()

                val request = GetCredentialRequest.Builder()
                    .addCredentialOption(googleIdOption)
                    .build()

                val response = credentialManager.getCredential(
                    context = activity,
                    request = request
                )

                val credential = response.credential
                if (credential is CustomCredential &&
                    credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                ) {
                    val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
                    val idToken = googleCred.idToken
                    val googleEmail = googleCred.id

                    val deviceName = withContext(Dispatchers.IO) {
                        runCatching { securityManager?.getDeviceName() }.getOrNull()
                            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
                    }

                    if (accountRepository == null) {
                        errorMessage = "Account service unavailable. Please restart the app."
                        isGoogleSigningIn = false
                        return@launch
                    }

                    // AccountRepository builds its own device identity (buildDeviceIdentity())
                    // — the loginWithGoogle() signature takes idToken only.
                    val authResult = withContext(Dispatchers.IO) {
                        accountRepository.loginWithGoogle(idToken = idToken)
                    }

                    when (authResult) {
                        is GoogleLoginOutcome.Success -> {
                            runCatching {
                                securityManager?.logSecurityEvent(
                                    event = "GOOGLE_LOGIN_SUCCESS",
                                    details = "Authenticated via Google on $deviceName"
                                )
                            }
                            finalizeAuthenticatedSession(googleEmail)
                        }

                        is GoogleLoginOutcome.DeviceLimitReached -> {
                            pendingAuthSource = PendingAuthSource.GOOGLE
                            cachedGoogleIdToken = idToken
                            pendingSwitchToken = authResult.switchToken
                            maxAllowedDevices = authResult.maxDevices
                            registeredDevices.clear()
                            registeredDevices.addAll(authResult.devices.toRegisteredDeviceUiList())
                            deviceModalError = null
                            showDeviceLimitModal = true
                        }

                        is GoogleLoginOutcome.RequiresLink -> {
                            identifier = authResult.email
                            errorMessage = "An account with this email already exists. Please sign in with your password to continue."
                        }

                        GoogleLoginOutcome.Cancelled -> {
                            // User dismissed the Google sheet — no error banner
                        }
                    }
                } else {
                    errorMessage = "Unsupported Google credential response."
                }
            } catch (_: GetCredentialCancellationException) {
                // User dismissed Google account picker — no error banner needed
            } catch (e: Exception) {
                errorMessage = e.message ?: "Google Sign-In failed. Please try again."
            } finally {
                isGoogleSigningIn = false
            }
        }
    }

    // Remove a registered device via AccountRepository.removeDeviceAndContinue,
    // which deletes the device on the server AND completes authentication in one call.
    fun handleRemoveDevice(device: RegisteredDeviceUi) {
        if (removingDeviceId != null) return
        val switchToken = pendingSwitchToken
        if (switchToken.isNullOrBlank()) {
            deviceModalError = "Login session expired. Please sign in again."
            return
        }
        removingDeviceId = device.id
        deviceModalError = null

        scope.launch {
            try {
                val user = withContext(Dispatchers.IO) {
                    accountRepository?.removeDeviceAndContinue(
                        switchToken = switchToken,
                        deviceToRemoveId = device.id
                    )
                }
                if (user != null) {
                    runCatching {
                        securityManager?.logSecurityEvent(
                            event = "DEVICE_REMOVED_FOR_LOGIN",
                            details = "Removed device ${device.deviceName} (${device.id})"
                        )
                    }
                    showDeviceLimitModal = false
                    pendingSwitchToken = null
                    pendingAuthSource = PendingAuthSource.CREDENTIALS
                    cachedGoogleIdToken = null
                    val usedIdentifier = identifier.trim().takeIf { it.isNotEmpty() }
                        ?: user.email.ifBlank { "user" }
                    finalizeAuthenticatedSession(usedIdentifier)
                } else {
                    deviceModalError = "Could not remove ${device.deviceName}. Please try again."
                }
            } catch (e: Exception) {
                deviceModalError = e.message ?: "Failed to remove device."
            } finally {
                removingDeviceId = null
            }
        }
    }

    // ========================================================================
    // UI STAGE (EXACT LAYOUT FROM REFERENCE IMAGE)
    // ========================================================================
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                brush = Brush.verticalGradient(
                    colors = listOf(palette.bgTop, palette.bgBottom)
                )
            )
    ) {
        val isCompactHeight = maxHeight <= 680.dp
        val busy = isSigningIn || isGoogleSigningIn

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = if (isCompactHeight) 14.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top section: Logo + Title + Segmented Pill + Inputs + Utility Row + Sign In + Google
            Column(
                modifier = Modifier
                    .widthIn(max = 440.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(if (isCompactHeight) 6.dp else 18.dp))

                // ── 1. OPEN BOOK ECG LOGO + "MedVix" WORDMARK ─────────────────
                Image(
                    painter = painterResource(id = R.drawable.logo),
                    contentDescription = "MedVix Open Book ECG Logo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .width(if (isCompactHeight) 60.dp else 72.dp)
                        .height(if (isCompactHeight) 48.dp else 58.dp)
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "MedVix",
                    style = TextStyle(
                        color = palette.wordmarkText,
                        fontSize = if (isCompactHeight) 28.sp else 32.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.8).sp
                    )
                )

                Spacer(modifier = Modifier.height(if (isCompactHeight) 14.dp else 22.dp))

                // ── 2. "Welcome Back!" + Subtitle ────────────────────────────
                Text(
                    text = "Welcome Back!",
                    style = TextStyle(
                        color = palette.headingText,
                        fontSize = if (isCompactHeight) 22.sp else 25.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp
                    ),
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = "Sign in to continue your journey",
                    style = TextStyle(
                        color = palette.subtitleText,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Normal
                    ),
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(if (isCompactHeight) 18.dp else 24.dp))

                // ── 3. SEGMENTED MODE PILL ("Login" | "Sign Up") ─────────────
                LoginSegmentedControl(
                    palette = palette,
                    enabled = !busy,
                    onSignUpClick = onNavigateToRegister
                )

                Spacer(modifier = Modifier.height(if (isCompactHeight) 16.dp else 20.dp))

                // Inline error banner if validation or network error occurred
                AnimatedVisibility(
                    visible = !errorMessage.isNullOrBlank(),
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        MedvixAlertBanner(
                            message = errorMessage.orEmpty(),
                            kind = MedvixAlertKind.ERROR
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                    }
                }

                // ── 4. INPUT 1: "Email or Student ID" ────────────────────────
                LoginPillTextField(
                    value = identifier,
                    onValueChange = {
                        identifier = it
                        if (errorMessage != null) errorMessage = null
                    },
                    placeholder = "Email or Student ID",
                    palette = palette,
                    enabled = !busy,
                    isPassword = false,
                    passwordVisible = true,
                    onTogglePasswordVisibility = {},
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                        imeAction = ImeAction.Next
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) }
                    ),
                    leadingIcon = {
                        EnvelopeBadgeIcon(
                            tint = palette.inputIcon,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                )

                Spacer(modifier = Modifier.height(14.dp))

                // ── 5. INPUT 2: "Password" + Eye Toggle ──────────────────────
                LoginPillTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (errorMessage != null) errorMessage = null
                    },
                    placeholder = "Password",
                    palette = palette,
                    enabled = !busy,
                    isPassword = true,
                    passwordVisible = passwordVisible,
                    onTogglePasswordVisibility = { passwordVisible = !passwordVisible },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { submitCredentialsLogin() }
                    ),
                    leadingIcon = {
                        PadlockIcon(
                            tint = palette.inputIcon,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                )

                Spacer(modifier = Modifier.height(8.dp))

                // ── 6. UTILITY ROW: "Remember me" & "Forgot Password?" ───────
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Remember me checkbox + label (full 48dp accessible hit target)
                    Row(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(
                                enabled = !busy,
                                role = Role.Checkbox
                            ) {
                                onRememberMeChanged(!rememberMe)
                            }
                            .padding(end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        LoginCheckbox(
                            checked = rememberMe,
                            palette = palette
                        )
                        Text(
                            text = "Remember me",
                            color = palette.headingText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }

                    // Forgot Password? link (48dp accessible hit target)
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(
                                enabled = !busy,
                                role = Role.Button,
                                onClick = onNavigateToForgotPassword
                            )
                            .padding(start = 8.dp),
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Text(
                            text = "Forgot Password?",
                            color = palette.linkBlue,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Spacer(modifier = Modifier.height(if (isCompactHeight) 10.dp else 14.dp))

                // ── 7. PRIMARY GRADIENT PILL BUTTON: "Sign In" ───────────────
                SignInGradientButton(
                    palette = palette,
                    isLoading = isSigningIn,
                    enabled = !busy,
                    onClick = ::submitCredentialsLogin
                )

                Spacer(modifier = Modifier.height(if (isCompactHeight) 18.dp else 24.dp))

                // ── 8. DIVIDER: "or continue with" ───────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(
                        modifier = Modifier.weight(1f),
                        thickness = 1.dp,
                        color = palette.dividerLine
                    )
                    Text(
                        text = "or continue with",
                        color = palette.dividerText,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Normal
                    )
                    HorizontalDivider(
                        modifier = Modifier.weight(1f),
                        thickness = 1.dp,
                        color = palette.dividerLine
                    )
                }

                Spacer(modifier = Modifier.height(if (isCompactHeight) 16.dp else 20.dp))

                // ── 9. GOOGLE SIGN-IN PILL BUTTON ────────────────────────────
                GoogleContinueButton(
                    palette = palette,
                    isLoading = isGoogleSigningIn,
                    enabled = !busy,
                    onClick = ::submitGoogleLogin
                )
            }

            // ── 10. FOOTER: "Don't have an account? Sign Up" ─────────────────
            Row(
                modifier = Modifier
                    .padding(top = 20.dp, bottom = 6.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(
                        enabled = !busy,
                        role = Role.Button,
                        onClick = onNavigateToRegister
                    )
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = palette.footerMuted)) {
                            append("Don’t have an account? ")
                        }
                        withStyle(
                            SpanStyle(
                                color = palette.linkBlue,
                                fontWeight = FontWeight.SemiBold
                            )
                        ) {
                            append("Sign Up")
                        }
                    },
                    fontSize = 14.5.sp
                )
            }
        }

        // ── 11. REMOVE DEVICE / DEVICE LIMIT REACHED MODAL UI ────────────────
        DeviceLimitOverlay(
            visible = showDeviceLimitModal,
            palette = palette,
            maxDevices = maxAllowedDevices,
            devices = registeredDevices,
            removingDeviceId = removingDeviceId,
            errorText = deviceModalError,
            onRemoveDevice = ::handleRemoveDevice,
            onRetrySignIn = {
                showDeviceLimitModal = false
                pendingSwitchToken = null
                if (pendingAuthSource == PendingAuthSource.GOOGLE && !cachedGoogleIdToken.isNullOrBlank()) {
                    submitGoogleLogin()
                } else {
                    submitCredentialsLogin()
                }
            },
            onDismiss = {
                if (removingDeviceId == null) {
                    showDeviceLimitModal = false
                    pendingSwitchToken = null
                }
            }
        )
    }
}

// ============================================================================
// 4. SEGMENTED PILL ("Login" | "Sign Up")
// ============================================================================

@Composable
private fun LoginSegmentedControl(
    palette: LoginPalette,
    enabled: Boolean,
    onSignUpClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(CircleShape)
            .background(palette.segmentTrackBg)
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Active Left Pill: "Login"
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxSize()
                .clip(CircleShape)
                .background(palette.segmentActiveBg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Login",
                color = palette.segmentActiveText,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        // Inactive Right Segment: "Sign Up"
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxSize()
                .clip(CircleShape)
                .clickable(
                    enabled = enabled,
                    role = Role.Tab,
                    onClick = onSignUpClick
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Sign Up",
                color = palette.segmentInactiveText,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

// ============================================================================
// 5. PILL INPUT FIELD (MATCHING REFERENCE SCREENSHOT)
// ============================================================================

@Composable
private fun LoginPillTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    palette: LoginPalette,
    enabled: Boolean,
    isPassword: Boolean,
    passwordVisible: Boolean,
    onTogglePasswordVisibility: () -> Unit,
    keyboardOptions: KeyboardOptions,
    keyboardActions: KeyboardActions,
    leadingIcon: @Composable () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val borderColor = if (isFocused) palette.inputFocusedBorder else palette.inputBorder
    val borderWidth = if (isFocused) 1.5.dp else 1.dp

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(
            color = palette.inputText,
            fontSize = 15.sp,
            fontWeight = FontWeight.Normal
        ),
        cursorBrush = SolidColor(palette.linkBlue),
        visualTransformation = if (isPassword && !passwordVisible) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .onFocusChanged { isFocused = it.isFocused },
        decorationBox = { innerTextField ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.inputBg)
                    .border(borderWidth, borderColor, RoundedCornerShape(16.dp))
                    .padding(
                        start = 16.dp,
                        end = if (isPassword) 4.dp else 16.dp
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                leadingIcon()

                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            color = palette.inputPlaceholder,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    innerTextField()
                }

                if (isPassword) {
                    IconButton(
                        onClick = onTogglePasswordVisibility,
                        enabled = enabled,
                        modifier = Modifier.size(48.dp)
                    ) {
                        EyeVisibilityIcon(
                            visible = passwordVisible,
                            tint = palette.inputIcon,
                            modifier = Modifier
                                .size(22.dp)
                                .semantics {
                                    contentDescription = if (passwordVisible) {
                                        "Hide password"
                                    } else {
                                        "Show password"
                                    }
                                }
                        )
                    }
                }
            }
        }
    )
}

// ============================================================================
// 6. CHECKBOX, GRADIENT "SIGN IN" & "CONTINUE WITH GOOGLE" BUTTONS
// ============================================================================

@Composable
private fun LoginCheckbox(
    checked: Boolean,
    palette: LoginPalette
) {
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(if (checked) palette.checkboxActive else Color.Transparent)
            .border(
                width = if (checked) 0.dp else 1.5.dp,
                color = if (checked) palette.checkboxActive else palette.checkboxUncheckedBorder,
                shape = RoundedCornerShape(5.dp)
            ),
        contentAlignment = Alignment.Center
    ) {
        if (checked) {
            Canvas(modifier = Modifier.size(12.dp)) {
                val path = Path().apply {
                    moveTo(size.width * 0.16f, size.height * 0.52f)
                    lineTo(size.width * 0.42f, size.height * 0.78f)
                    lineTo(size.width * 0.85f, size.height * 0.24f)
                }
                drawPath(
                    path = path,
                    color = Color.White,
                    style = Stroke(
                        width = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            }
        }
    }
}

@Composable
private fun SignInGradientButton(
    palette: LoginPalette,
    isLoading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.985f else 1f,
        animationSpec = tween(140),
        label = "signin_btn_scale"
    )

    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent
        ),
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .scale(scale)
            .shadow(
                elevation = 10.dp,
                shape = CircleShape,
                ambientColor = palette.ctaShadow,
                spotColor = palette.ctaShadow
            )
            .clip(CircleShape)
            .background(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        palette.ctaGradientStart,
                        palette.ctaGradientMid,
                        palette.ctaGradientEnd
                    )
                )
            )
    ) {
        if (isLoading) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = Color.White,
                    strokeWidth = 2.2.dp
                )
                Text(
                    text = "Signing In...",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Text(
                text = "Sign In",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun GoogleContinueButton(
    palette: LoginPalette,
    isLoading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.985f else 1f,
        animationSpec = tween(140),
        label = "google_btn_scale"
    )

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        shape = CircleShape,
        border = BorderStroke(1.dp, palette.googleBtnBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = palette.googleBtnBg,
            contentColor = palette.googleBtnText
        ),
        contentPadding = PaddingValues(horizontal = 20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .scale(scale)
    ) {
        if (isLoading) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = palette.linkBlue,
                    strokeWidth = 2.2.dp
                )
                Text(
                    text = "Connecting to Google...",
                    color = palette.googleBtnText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GoogleGLogoIcon(modifier = Modifier.size(22.dp))
                Text(
                    text = "Continue with Google",
                    color = palette.googleBtnText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

// ============================================================================
// 7. REMOVE DEVICE / DEVICE LIMIT REACHED MODAL UI
// ============================================================================

@Composable
private fun DeviceLimitOverlay(
    visible: Boolean,
    palette: LoginPalette,
    maxDevices: Int,
    devices: List<RegisteredDeviceUi>,
    removingDeviceId: String?,
    errorText: String?,
    onRemoveDevice: (RegisteredDeviceUi) -> Unit,
    onRetrySignIn: () -> Unit,
    onDismiss: () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)) + scaleIn(initialScale = 0.96f, animationSpec = tween(220)),
        exit = fadeOut(tween(160))
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x99020617))
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 18.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = palette.dialogSurface,
                border = BorderStroke(1.dp, palette.dialogBorder),
                shadowElevation = 18.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Header + Close Button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Device Limit Reached",
                                color = palette.headingText,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Your account allows up to $maxDevices active devices. Remove a device below to continue signing in.",
                                color = palette.subtitleText,
                                fontSize = 13.sp,
                                lineHeight = 18.sp
                            )
                        }

                        IconButton(
                            onClick = onDismiss,
                            enabled = removingDeviceId == null,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Text(
                                text = "×",
                                color = palette.inputIcon,
                                fontSize = 24.sp
                            )
                        }
                    }

                    if (!errorText.isNullOrBlank()) {
                        MedvixAlertBanner(
                            message = errorText,
                            kind = MedvixAlertKind.ERROR
                        )
                    }

                    // Registered Devices List
                    if (devices.isEmpty()) {
                        Text(
                            text = "Slot available! Tap Continue Sign In below.",
                            color = palette.linkBlue,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            devices.forEach { device ->
                                val isRemovingThis = removingDeviceId == device.id
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(palette.deviceCardBg)
                                        .border(1.dp, palette.inputBorder, RoundedCornerShape(14.dp))
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    DevicePhoneIcon(
                                        tint = palette.linkBlue,
                                        modifier = Modifier.size(22.dp)
                                    )

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = device.deviceName,
                                            color = palette.headingText,
                                            fontSize = 14.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${device.platform} · ${device.lastActive}",
                                            color = palette.inputPlaceholder,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Button(
                                        onClick = { onRemoveDevice(device) },
                                        enabled = removingDeviceId == null,
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.dangerBg,
                                            contentColor = palette.dangerText
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) {
                                        if (isRemovingThis) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                color = palette.dangerText,
                                                strokeWidth = 2.dp
                                            )
                                        } else {
                                            Text(
                                                text = "Remove",
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Bottom Action Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onDismiss,
                            enabled = removingDeviceId == null,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, palette.inputBorder),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text(
                                text = "Cancel",
                                color = palette.headingText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        Button(
                            onClick = onRetrySignIn,
                            enabled = removingDeviceId == null && devices.size < maxDevices,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.segmentActiveBg,
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .weight(1.3f)
                                .height(48.dp)
                        ) {
                            Text(
                                text = "Continue Sign In",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// 8. EXACT VECTOR ICONS (ENVELOPE-ID, PADLOCK, EYE, OFFICIAL 4-COLOR GOOGLE G)
// ============================================================================

@Composable
private fun EnvelopeBadgeIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.7f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Open envelope with student ID card emerging at top
        val body = Path().apply {
            moveTo(3f * s, 9.5f * s)
            lineTo(3f * s, 19f * s)
            quadraticTo(3f * s, 20.5f * s, 4.5f * s, 20.5f * s)
            lineTo(19.5f * s, 20.5f * s)
            quadraticTo(21f * s, 20.5f * s, 21f * s, 19f * s)
            lineTo(21f * s, 9.5f * s)
            lineTo(18f * s, 7.5f * s)
            moveTo(3f * s, 9.5f * s)
            lineTo(6f * s, 7.5f * s)
        }
        drawPath(body, color = tint, style = stroke)

        // Envelope V-flap
        val flap = Path().apply {
            moveTo(3.5f * s, 10f * s)
            lineTo(12f * s, 15.2f * s)
            lineTo(20.5f * s, 10f * s)
        }
        drawPath(flap, color = tint, style = stroke)

        // Emerging Student ID card top
        val card = Path().apply {
            moveTo(6f * s, 11f * s)
            lineTo(6f * s, 4.5f * s)
            quadraticTo(6f * s, 3.5f * s, 7f * s, 3.5f * s)
            lineTo(17f * s, 3.5f * s)
            quadraticTo(18f * s, 3.5f * s, 18f * s, 4.5f * s)
            lineTo(18f * s, 11f * s)
        }
        drawPath(card, color = tint, style = stroke)

        // Card lines
        drawLine(tint, Offset(9f * s, 7f * s), Offset(15f * s, 7f * s), 1.5f * s, StrokeCap.Round)
        drawLine(tint, Offset(9f * s, 9.8f * s), Offset(13.5f * s, 9.8f * s), 1.5f * s, StrokeCap.Round)
    }
}

@Composable
private fun PadlockIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.75f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Lock body
        drawRoundRect(
            color = tint,
            topLeft = Offset(4.5f * s, 10.5f * s),
            size = Size(15f * s, 10.5f * s),
            cornerRadius = CornerRadius(3f * s, 3f * s),
            style = stroke
        )

        // Shackle
        val shackle = Path().apply {
            moveTo(8f * s, 10.5f * s)
            lineTo(8f * s, 7.2f * s)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(8f * s, 3.2f * s, 16f * s, 11.2f * s),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 180f,
                forceMoveTo = false
            )
            lineTo(16f * s, 10.5f * s)
        }
        drawPath(shackle, color = tint, style = stroke)

        // Keyhole dot
        drawCircle(
            color = tint,
            radius = 1.4f * s,
            center = Offset(12f * s, 15.6f * s)
        )
    }
}

@Composable
private fun EyeVisibilityIcon(
    visible: Boolean,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.75f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        val outerEye = Path().apply {
            moveTo(2f * s, 12f * s)
            cubicTo(5.2f * s, 6.5f * s, 9f * s, 5f * s, 12f * s, 5f * s)
            cubicTo(15f * s, 5f * s, 18.8f * s, 6.5f * s, 22f * s, 12f * s)
            cubicTo(18.8f * s, 17.5f * s, 15f * s, 19f * s, 12f * s, 19f * s)
            cubicTo(9f * s, 19f * s, 5.2f * s, 17.5f * s, 2f * s, 12f * s)
            close()
        }
        drawPath(outerEye, color = tint, style = stroke)
        drawCircle(color = tint, radius = 3f * s, center = Offset(12f * s, 12f * s), style = stroke)

        if (visible) {
            drawLine(
                color = tint,
                start = Offset(4f * s, 20f * s),
                end = Offset(20f * s, 4f * s),
                strokeWidth = 1.8f * s,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
private fun DevicePhoneIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val stroke = Stroke(width = 1.8f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = tint,
            topLeft = Offset(6f * s, 2.5f * s),
            size = Size(12f * s, 19f * s),
            cornerRadius = CornerRadius(2.5f * s, 2.5f * s),
            style = stroke
        )
        drawCircle(color = tint, radius = 1f * s, center = Offset(12f * s, 18.2f * s))
    }
}

/**
 * Exact 4-Color Google "G" Brand Mark matching the Continue with Google button.
 */
@Composable
private fun GoogleGLogoIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        val strokeWidth = w * 0.195f
        val radius = (w - strokeWidth) / 2f
        val arcRect = androidx.compose.ui.geometry.Rect(
            left = cx - radius,
            top = cy - radius,
            right = cx + radius,
            bottom = cy + radius
        )

        // 1. Google Red top arc (-142 deg to -42 deg)
        drawArc(
            color = Color(0xFFEA4335),
            startAngle = -144f,
            sweepAngle = 104f,
            useCenter = false,
            topLeft = arcRect.topLeft,
            size = arcRect.size,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt)
        )

        // 2. Google Yellow left arc (142 deg to 218 deg)
        drawArc(
            color = Color(0xFFFBBC05),
            startAngle = 142f,
            sweepAngle = 76f,
            useCenter = false,
            topLeft = arcRect.topLeft,
            size = arcRect.size,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt)
        )

        // 3. Google Green bottom arc (40 deg to 144 deg)
        drawArc(
            color = Color(0xFF34A853),
            startAngle = 38f,
            sweepAngle = 106f,
            useCenter = false,
            topLeft = arcRect.topLeft,
            size = arcRect.size,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt)
        )

        // 4. Google Blue right arc (-8 deg to 42 deg) + horizontal crossbar
        drawArc(
            color = Color(0xFF4285F4),
            startAngle = -6f,
            sweepAngle = 48f,
            useCenter = false,
            topLeft = arcRect.topLeft,
            size = arcRect.size,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt)
        )

        drawLine(
            color = Color(0xFF4285F4),
            start = Offset(cx, cy),
            end = Offset(cx + radius + strokeWidth * 0.42f, cy),
            strokeWidth = strokeWidth * 0.92f,
            cap = StrokeCap.Butt
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

// ============================================================================
// 9. JSON → RegisteredDeviceUi CONVERSION HELPER
// ============================================================================

/**
 * Converts the server's `devices: JsonArray` payload (from `LoginOutcome.DeviceLimitReached`
 * or `GoogleLoginOutcome.DeviceLimitReached`) into UI-ready [RegisteredDeviceUi] items.
 *
 * Field-name fallbacks cover the plausible Convex schemas: `deviceId`/`id`,
 * `deviceName`/`name`/`deviceInfo.deviceName`, `lastActive`/`lastActiveAt`/`lastSeen`.
 */
private fun JsonArray.toRegisteredDeviceUiList(): List<RegisteredDeviceUi> {
    return mapNotNull { element ->
        runCatching {
            val obj = element.jsonObject
            val deviceInfo = obj["deviceInfo"]?.takeIf { it is JsonObject }?.jsonObject
            val id = obj["deviceId"]?.jsonPrimitive?.contentOrNull
                ?: obj["id"]?.jsonPrimitive?.contentOrNull
                ?: return@runCatching null
            RegisteredDeviceUi(
                id = id,
                deviceName = obj["deviceName"]?.jsonPrimitive?.contentOrNull
                    ?: deviceInfo?.get("deviceName")?.jsonPrimitive?.contentOrNull
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull
                    ?: "Unknown device",
                platform = obj["platform"]?.jsonPrimitive?.contentOrNull
                    ?: deviceInfo?.get("platform")?.jsonPrimitive?.contentOrNull
                    ?: "Android",
                lastActive = obj["lastActive"]?.jsonPrimitive?.contentOrNull
                    ?: obj["lastActiveAt"]?.jsonPrimitive?.contentOrNull
                    ?: obj["lastSeen"]?.jsonPrimitive?.contentOrNull
                    ?: "Recently",
                isCurrentDevice = (obj["isCurrentDevice"] as? JsonPrimitive)?.booleanOrNull ?: false
            )
        }.getOrNull()
    }
}