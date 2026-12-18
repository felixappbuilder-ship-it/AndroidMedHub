package com.medhurb.app.ui.navigation

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.medhurb.app.MedvixApplication
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.system.notifications.NotificationHelper
import com.medhurb.app.system.notifications.StudyReminderWorker
import com.medhurb.app.ui.auth.LoginScreen
import com.medhurb.app.ui.bootstrap.BootstrapScreen
import com.medhurb.app.ui.theme.MedvixAlertBanner
import com.medhurb.app.ui.theme.MedvixAlertKind
import com.medhurb.app.ui.theme.MedvixFooterItem
import com.medhurb.app.ui.theme.MedvixFooterNavBar
import com.medhurb.app.ui.theme.MedvixTheme
import com.medhurb.app.ui.theme.MedvixThemeMode
import com.medhurb.app.ui.welcome.WelcomeScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREF_KEY_REDIRECT_RETURN_TO = "medvix.redirect.returnTo"
private const val PREF_KEY_REDIRECT_REASON = "medvix.redirect.reason"
private const val PREF_KEY_THEME = "theme"

// ============================================================================
// 1. TYPED ROUTE DEFINITIONS & UNIVERSAL BACKEND/DEEP-LINK PARSER
// ============================================================================

/**
 * Complete typed navigation contract for all 20 MedVix screens.
 *
 * Bridges string routes emitted by:
 *  - [NotificationHelper] & [MedVixFirebaseMessagingService] (`route` / `deepLink`)
 *  - [MedVixNotificationReceiver] (`NotificationActionOutcome.Navigate(route)`)
 *  - [StudyReminderWorker] (`/exam?mode=quick&count=10`)
 *  - `MainActivity` (`ACTION_VIEW` PDF `Uri` & `https://medvix.co.ke/...` app links)
 */
sealed class MedvixRoute(val pattern: String) {

    // ── Startup & Unauthenticated Flow ───────────────────────────────────────
    data object Bootstrap : MedvixRoute("bootstrap")

    data class Welcome(
        val referralCode: String? = null,
        val returnTo: String? = null,
        val redirectReason: String? = null
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "welcome",
            "ref" to referralCode,
            "returnTo" to returnTo,
            "redirect_reason" to redirectReason
        )

        companion object {
            const val PATTERN =
                "welcome?ref={ref}&returnTo={returnTo}&redirect_reason={redirect_reason}"

            fun create(
                ref: String? = null,
                returnTo: String? = null,
                redirectReason: String? = null
            ): String = Welcome(ref, returnTo, redirectReason).toRouteString()
        }
    }

    data class Login(
        val prefillEmail: String? = null,
        val returnTo: String? = null,
        val redirectReason: String? = null
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "login",
            "email" to prefillEmail,
            "returnTo" to returnTo,
            "redirect_reason" to redirectReason
        )

        companion object {
            const val PATTERN =
                "login?email={email}&returnTo={returnTo}&redirect_reason={redirect_reason}"

            fun create(
                email: String? = null,
                returnTo: String? = null,
                redirectReason: String? = null
            ): String = Login(email, returnTo, redirectReason).toRouteString()
        }
    }

    data class Register(
        val referralCode: String? = null,
        val returnTo: String? = null,
        val redirectReason: String? = null
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "register",
            "ref" to referralCode,
            "returnTo" to returnTo,
            "redirect_reason" to redirectReason
        )

        companion object {
            const val PATTERN =
                "register?ref={ref}&returnTo={returnTo}&redirect_reason={redirect_reason}"

            fun create(
                ref: String? = null,
                returnTo: String? = null,
                redirectReason: String? = null
            ): String = Register(ref, returnTo, redirectReason).toRouteString()
        }
    }

    data object ForgotPassword : MedvixRoute("forgot-password") {
        override fun toRouteString(): String = "forgot-password"
    }

    data class Legal(val docType: String = "terms") : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = "legal/${Uri.encode(docType)}"

        companion object {
            const val PATTERN = "legal/{docType}"
            fun create(docType: String): String = Legal(docType).toRouteString()
        }
    }

    // ── Authenticated Primary Destinations ───────────────────────────────────
    data object Home : MedvixRoute("home") {
        override fun toRouteString(): String = "home"
    }

    data object Subjects : MedvixRoute("subjects") {
        override fun toRouteString(): String = "subjects"
    }

    data class SubjectDetail(
        val subjectId: String,
        val subjectName: String = ""
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String =
            "subject/${Uri.encode(subjectId)}?name=${Uri.encode(subjectName)}"

        companion object {
            const val PATTERN = "subject/{subjectId}?name={name}"
            fun create(subjectId: String, subjectName: String = ""): String =
                SubjectDetail(subjectId, subjectName).toRouteString()
        }
    }

    data class Exam(
        val subjectId: String? = null,
        val topicId: String? = null,
        val mode: String = "practice",
        val count: Int = 20,
        val challengeId: String? = null
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "exam",
            "mode" to mode,
            "count" to count.coerceAtLeast(1),
            "subjectId" to subjectId,
            "topicId" to topicId,
            "challengeId" to challengeId
        )

        companion object {
            const val PATTERN =
                "exam?subjectId={subjectId}&topicId={topicId}&mode={mode}&count={count}&challengeId={challengeId}"

            fun create(
                subjectId: String? = null,
                topicId: String? = null,
                mode: String = "practice",
                count: Int = 20,
                challengeId: String? = null
            ): String = Exam(subjectId, topicId, mode, count, challengeId).toRouteString()
        }
    }

    data class ExamResults(val sessionId: String) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = "results/${Uri.encode(sessionId)}"

        companion object {
            const val PATTERN = "results/{sessionId}"
            fun create(sessionId: String): String = ExamResults(sessionId).toRouteString()
        }
    }

    data class Notes(val noteId: String? = null) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "notes",
            "noteId" to noteId
        )

        companion object {
            const val PATTERN = "notes?noteId={noteId}"
            fun create(noteId: String? = null): String = Notes(noteId).toRouteString()
        }
    }

    data class ResourceViewer(
        val uriString: String? = null,
        val resourceId: String? = null,
        val title: String = "Document",
        val mimeType: String = "application/pdf"
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "viewer",
            "title" to title,
            "mimeType" to mimeType,
            "uri" to uriString,
            "resourceId" to resourceId
        )

        companion object {
            const val PATTERN =
                "viewer?uri={uri}&resourceId={resourceId}&title={title}&mimeType={mimeType}"

            fun create(
                uriString: String? = null,
                resourceId: String? = null,
                title: String = "Document",
                mimeType: String = "application/pdf"
            ): String = ResourceViewer(uriString, resourceId, title, mimeType).toRouteString()
        }
    }

    data class AiTutor(
        val prompt: String? = null,
        val subjectId: String? = null
    ) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "ai",
            "prompt" to prompt,
            "subjectId" to subjectId
        )

        companion object {
            const val PATTERN = "ai?prompt={prompt}&subjectId={subjectId}"
            fun create(prompt: String? = null, subjectId: String? = null): String =
                AiTutor(prompt, subjectId).toRouteString()
        }
    }

    data object Performance : MedvixRoute("performance") {
        override fun toRouteString(): String = "performance"
    }

    data object StudyPlanner : MedvixRoute("planner") {
        override fun toRouteString(): String = "planner"
    }

    data object Notifications : MedvixRoute("notifications") {
        override fun toRouteString(): String = "notifications"
    }

    data object Referral : MedvixRoute("referral") {
        override fun toRouteString(): String = "referral"
    }

    data class Subscription(val plan: String? = null) : MedvixRoute(PATTERN) {
        override fun toRouteString(): String = buildQueryRoute(
            base = "subscription",
            "plan" to plan
        )

        companion object {
            const val PATTERN = "subscription?plan={plan}"
            fun create(plan: String? = null): String = Subscription(plan).toRouteString()
        }
    }

    data object Profile : MedvixRoute("profile") {
        override fun toRouteString(): String = "profile"
    }

    open fun toRouteString(): String = pattern

    /** Returns true if this destination belongs to the unauthenticated auth funnel. */
    val isAuthRoute: Boolean
        get() = this is Welcome || this is Login || this is Register || this is ForgotPassword

    companion object {
        private val MEDVIX_PREFIXES = listOf(
            "https://medvix.co.ke",
            "http://medvix.co.ke",
            "https://www.medvix.co.ke",
            "http://www.medvix.co.ke",
            "medvix://"
        )

        private fun buildQueryRoute(
            base: String,
            vararg params: Pair<String, Any?>
        ): String {
            val encoded = params.mapNotNull { (key, value) ->
                val str = value?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                "$key=${Uri.encode(str)}"
            }
            return if (encoded.isEmpty()) base else "$base?${encoded.joinToString("&")}"
        }

        /**
         * Parses any backend JSON route, FCM deep-link path, or `https://medvix.co.ke/...`
         * URL into a strongly typed [MedvixRoute]. External non-MedVix schemes fall back to [Home].
         */
        fun fromPath(rawInput: String?): MedvixRoute {
            if (rawInput.isNullOrBlank()) return Home

            val trimmed = rawInput.trim()
            val matchedPrefix = MEDVIX_PREFIXES.firstOrNull {
                trimmed.startsWith(it, ignoreCase = true)
            }

            // Reject foreign URL schemes (e.g. https://evil.com, javascript:, etc.)
            if (matchedPrefix == null && trimmed.contains("://")) {
                return Home
            }

            val stripped = if (matchedPrefix != null) {
                trimmed.substring(matchedPrefix.length)
            } else {
                trimmed
            }

            // Reject protocol-relative paths like "//evil.com"
            if (stripped.startsWith("//")) return Home

            val withLeadingSlash = if (stripped.startsWith("/")) stripped else "/$stripped"
            val uri = runCatching { Uri.parse(withLeadingSlash) }.getOrNull() ?: return Home
            val segments = uri.pathSegments.orEmpty()
            val head = segments.firstOrNull()?.lowercase().orEmpty()

            return when (head) {
                "", "home", "dashboard", "index" -> Home
                "welcome" -> Welcome(
                    referralCode = uri.getQueryParameter("ref"),
                    returnTo = uri.getQueryParameter("returnTo"),
                    redirectReason = uri.getQueryParameter("redirect_reason")
                )
                "login", "signin" -> Login(
                    prefillEmail = uri.getQueryParameter("email"),
                    returnTo = uri.getQueryParameter("returnTo"),
                    redirectReason = uri.getQueryParameter("redirect_reason")
                )
                "register", "signup" -> Register(
                    referralCode = uri.getQueryParameter("ref"),
                    returnTo = uri.getQueryParameter("returnTo"),
                    redirectReason = uri.getQueryParameter("redirect_reason")
                )
                "forgot-password", "reset-password" -> ForgotPassword
                "terms" -> Legal("terms")
                "privacy" -> Legal("privacy")
                "legal" -> Legal(segments.getOrNull(1) ?: "terms")
                "subjects", "learn" -> {
                    val subId = segments.getOrNull(1) ?: uri.getQueryParameter("subjectId")
                    if (!subId.isNullOrBlank()) {
                        SubjectDetail(subId, uri.getQueryParameter("name").orEmpty())
                    } else {
                        Subjects
                    }
                }
                "subject" -> {
                    val subId = segments.getOrNull(1) ?: uri.getQueryParameter("id").orEmpty()
                    if (subId.isNotBlank()) {
                        SubjectDetail(subId, uri.getQueryParameter("name").orEmpty())
                    } else {
                        Subjects
                    }
                }
                "exam", "practice", "quiz", "revision", "challenge" -> Exam(
                    subjectId = uri.getQueryParameter("subjectId"),
                    topicId = uri.getQueryParameter("topicId"),
                    mode = uri.getQueryParameter("mode")
                        ?: if (head == "challenge") "challenge" else "practice",
                    count = (uri.getQueryParameter("count")?.toIntOrNull() ?: 20).coerceAtLeast(1),
                    challengeId = uri.getQueryParameter("challengeId") ?: segments.getOrNull(1)
                )
                "results", "result" -> {
                    val sessionId =
                        segments.getOrNull(1) ?: uri.getQueryParameter("sessionId").orEmpty()
                    if (sessionId.isNotBlank()) ExamResults(sessionId) else Performance
                }
                "notes", "note", "library", "resources", "resource-browser" -> {
                    val noteId = segments.getOrNull(1) ?: uri.getQueryParameter("noteId")
                    Notes(noteId)
                }
                "viewer", "pdf" -> ResourceViewer(
                    uriString = uri.getQueryParameter("uri"),
                    resourceId = segments.getOrNull(1) ?: uri.getQueryParameter("resourceId"),
                    title = uri.getQueryParameter("title") ?: "Document",
                    mimeType = uri.getQueryParameter("mimeType") ?: "application/pdf"
                )
                "ai", "tutor" -> AiTutor(
                    prompt = uri.getQueryParameter("prompt"),
                    subjectId = uri.getQueryParameter("subjectId")
                )
                "performance", "progress", "analytics" -> Performance
                "planner", "schedule", "timetable" -> StudyPlanner
                "notifications", "inbox" -> Notifications
                "referral", "referrals", "invite" -> Referral
                "subscription", "billing", "pricing", "upgrade", "payment" ->
                    Subscription(uri.getQueryParameter("plan"))
                "profile", "settings", "account" -> Profile
                else -> Home
            }
        }
    }
}

// ============================================================================
// 2. ROOT MEDVIX NAVHOST
// ============================================================================

/**
 * Central Jetpack Compose Navigation Graph connecting all 20 MedVix routes.
 *
 * Directly wired screens (completed):
 *  - [BootstrapScreen] (`bootstrap`)
 *  - [WelcomeScreen] (`welcome`)
 *  - [LoginScreen] (`login`)
 *
 * Remaining 17 screen slots provide defaults so the graph compiles immediately
 * and each screen can be swapped in as it is completed.
 */
@Composable
fun MedvixNavHost(
    navController: NavHostController = rememberNavController(),
    initialPendingRoute: String? = null,
    initialFileUri: Uri? = null,
    initialFileMimeType: String? = null,
    onPendingRouteConsumed: (() -> Unit)? = null,
    onFileUriConsumed: (() -> Unit)? = null,
    onContinueAsGuest: (() -> Unit)? = null,
    onWelcomeBackToHome: (() -> Unit)? = null,
    onThemeModeChanged: ((MedvixThemeMode) -> Unit)? = null,
    // Remaining screen slots (wired directly as each file is finalized)
    registerScreen: @Composable (
        referralCode: String?,
        onRegisterSuccess: () -> Unit,
        onNavigateToLogin: () -> Unit,
        onNavigateToLegal: (String) -> Unit,
        onBack: () -> Unit
    ) -> Unit = { _, _, _, _, _ -> },
    forgotPasswordScreen: @Composable (
        onBackToLogin: () -> Unit
    ) -> Unit = { _ -> },
    legalScreen: @Composable (
        docType: String,
        onBack: () -> Unit
    ) -> Unit = { _, _ -> },
    homeScreen: @Composable (
        onNavigate: (MedvixRoute) -> Unit
    ) -> Unit = { _ -> },
    subjectsScreen: @Composable (
        onOpenSubject: (subjectId: String, subjectName: String) -> Unit,
        onStartQuickExam: (subjectId: String) -> Unit
    ) -> Unit = { _, _ -> },
    subjectDetailScreen: @Composable (
        subjectId: String,
        subjectName: String,
        onStartExam: (subjectId: String, topicId: String?, mode: String, count: Int) -> Unit,
        onOpenResource: (resourceId: String, title: String) -> Unit,
        onBack: () -> Unit
    ) -> Unit = { _, _, _, _, _ -> },
    examScreen: @Composable (
        subjectId: String?,
        topicId: String?,
        mode: String,
        count: Int,
        challengeId: String?,
        onExamCompleted: (sessionId: String) -> Unit,
        onExitExam: () -> Unit
    ) -> Unit = { _, _, _, _, _, _, _ -> },
    examResultsScreen: @Composable (
        sessionId: String,
        onRetryExam: () -> Unit,
        onAskAiTutor: (prompt: String) -> Unit,
        onBackHome: () -> Unit
    ) -> Unit = { _, _, _, _ -> },
    notesScreen: @Composable (
        initialNoteId: String?,
        onOpenPdfViewer: (uriString: String?, resourceId: String?, title: String) -> Unit
    ) -> Unit = { _, _ -> },
    resourceViewerScreen: @Composable (
        uriString: String?,
        resourceId: String?,
        title: String,
        mimeType: String,
        onBack: () -> Unit
    ) -> Unit = { _, _, _, _, _ -> },
    aiTutorScreen: @Composable (
        initialPrompt: String?,
        subjectId: String?,
        onBack: () -> Unit
    ) -> Unit = { _, _, _ -> },
    performanceScreen: @Composable (
        onStartWeakTopicExam: (subjectId: String, topicId: String?) -> Unit
    ) -> Unit = { _ -> },
    studyPlannerScreen: @Composable (
        onStartPlannedSession: (route: String) -> Unit,
        onBack: () -> Unit
    ) -> Unit = { _, _ -> },
    notificationsScreen: @Composable (
        onNavigateToRoute: (MedvixRoute) -> Unit,
        onBack: () -> Unit
    ) -> Unit = { _, _ -> },
    referralScreen: @Composable (
        onBack: () -> Unit
    ) -> Unit = { _ -> },
    subscriptionScreen: @Composable (
        selectedPlan: String?,
        onBack: () -> Unit
    ) -> Unit = { _, _ -> },
    profileScreen: @Composable (
        onThemeModeChanged: (MedvixThemeMode) -> Unit,
        onOpenSubscription: () -> Unit,
        onOpenStudyPlanner: () -> Unit,
        onOpenLegal: (String) -> Unit,
        onLoggedOut: () -> Unit
    ) -> Unit = { _, _, _, _, _ -> }
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val container = remember(appContext) {
        runCatching { MedvixApplication.from(appContext).container }.getOrNull()
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentPattern = navBackStackEntry?.destination?.route
    val isPastBootstrap =
        currentPattern != null && currentPattern != MedvixRoute.Bootstrap.pattern

    // Track consumed initial intents so tab navigation or rotation never replays them
    var consumedRouteKey by rememberSaveable { mutableStateOf<String?>(null) }
    var consumedFileKey by rememberSaveable { mutableStateOf<String?>(null) }
    var deferredFileUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var deferredFileMime by rememberSaveable { mutableStateOf<String?>(null) }

    fun safePopBack(fallbackRoute: String) {
        if (!navController.popBackStack()) {
            navController.navigate(fallbackRoute) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    fun applyThemeMode(mode: MedvixThemeMode) {
        container?.appPreferences?.setString(PREF_KEY_THEME, mode.name.lowercase())
        onThemeModeChanged?.invoke(mode)
    }

    /**
     * Completes post-login / post-registration routing:
     *  1. Reconciles StudyReminderWorker.
     *  2. Establishes [MedvixRoute.Home] as the clean root back-stack entry.
     *  3. Pushes any deferred external PDF intent or validated `returnTo` route above Home.
     */
    fun navigateAfterAuth(explicitReturnTo: String? = null) {
        StudyReminderWorker.triggerImmediateReconcile(appContext)

        val prefs = container?.appPreferences
        val pendingReturnTo = explicitReturnTo
            ?.takeIf { it.isNotBlank() }
            ?: prefs?.getString(PREF_KEY_REDIRECT_RETURN_TO, null)
                ?.takeIf { it.isNotBlank() }

        // Clear stored redirect context so future logins land cleanly on Home
        prefs?.setString(PREF_KEY_REDIRECT_RETURN_TO, "")
        prefs?.setString(PREF_KEY_REDIRECT_REASON, "")

        val fileToOpen = deferredFileUriString?.takeIf { it.isNotBlank() }
        val fileMimeToOpen = deferredFileMime ?: "application/pdf"
        deferredFileUriString = null
        deferredFileMime = null

        navController.navigate(MedvixRoute.Home.toRouteString()) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }

        when {
            fileToOpen != null -> {
                val parsedUri = runCatching { Uri.parse(fileToOpen) }.getOrNull()
                navController.navigate(
                    MedvixRoute.ResourceViewer.create(
                        uriString = fileToOpen,
                        title = parsedUri?.lastPathSegment ?: "MedVix Document",
                        mimeType = fileMimeToOpen
                    )
                ) {
                    launchSingleTop = true
                }
            }

            !pendingReturnTo.isNullOrBlank() && NotificationHelper.validateRoute(pendingReturnTo) -> {
                val target = MedvixRoute.fromPath(pendingReturnTo)
                if (target !is MedvixRoute.Home && !target.isAuthRoute) {
                    navController.navigate(target.toRouteString()) {
                        launchSingleTop = true
                    }
                }
            }
        }
    }

    fun logoutToWelcome() {
        StudyReminderWorker.cancelAll(appContext)
        navController.navigate(MedvixRoute.Welcome.create()) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
    }

    // Global session-expiration & force-logout listener via AppEventBus
    LaunchedEffect(container) {
        val bus = container?.appEventBus ?: return@LaunchedEffect
        bus.events.collect { event ->
            when (event) {
                is AppEvent.SessionExpired,
                is AppEvent.ForceLogout -> logoutToWelcome()
                else -> Unit
            }
        }
    }

    // Handle runtime ACTION_VIEW external PDF file intents exactly once
    LaunchedEffect(initialFileUri, isPastBootstrap) {
        val uriString = initialFileUri?.toString()
        if (uriString != null && isPastBootstrap && consumedFileKey != uriString) {
            consumedFileKey = uriString
            val authenticated = withContext(Dispatchers.IO) {
                runCatching { container?.accountRepository?.isAuthenticated() ?: false }
                    .getOrDefault(false)
            }
            if (authenticated) {
                navController.navigate(
                    MedvixRoute.ResourceViewer.create(
                        uriString = uriString,
                        title = initialFileUri.lastPathSegment ?: "MedVix Document",
                        mimeType = initialFileMimeType ?: "application/pdf"
                    )
                ) {
                    launchSingleTop = true
                }
            } else {
                // Defer opening until after the user authenticates
                deferredFileUriString = uriString
                deferredFileMime = initialFileMimeType ?: "application/pdf"
            }
            onFileUriConsumed?.invoke()
        }
    }

    // Handle runtime notification tap / deep link arriving after Bootstrap exactly once
    LaunchedEffect(initialPendingRoute, isPastBootstrap) {
        if (!initialPendingRoute.isNullOrBlank() &&
            isPastBootstrap &&
            consumedRouteKey != initialPendingRoute &&
            NotificationHelper.validateRoute(initialPendingRoute)
        ) {
            consumedRouteKey = initialPendingRoute
            val target = MedvixRoute.fromPath(initialPendingRoute)
            val authenticated = withContext(Dispatchers.IO) {
                runCatching { container?.accountRepository?.isAuthenticated() ?: false }
                    .getOrDefault(false)
            }

            if (authenticated) {
                if (target !is MedvixRoute.Home) {
                    navController.navigate(target.toRouteString()) {
                        launchSingleTop = true
                    }
                }
            } else if (target.isAuthRoute || target is MedvixRoute.Legal) {
                navController.navigate(target.toRouteString()) {
                    launchSingleTop = true
                }
            } else {
                container?.appPreferences?.setString(PREF_KEY_REDIRECT_RETURN_TO, initialPendingRoute)
                container?.appPreferences?.setString(PREF_KEY_REDIRECT_REASON, "auth")
            }
            onPendingRouteConsumed?.invoke()
        }
    }

    NavHost(
        navController = navController,
        startDestination = MedvixRoute.Bootstrap.pattern,
        modifier = Modifier.fillMaxSize()
    ) {
        // ── 1. BOOTSTRAP SPLASH SCREEN ───────────────────────────────────────
        composable(MedvixRoute.Bootstrap.pattern) {
            BootstrapScreen(
                pendingRoute = initialPendingRoute,
                onNavigateToHome = { resolvedRoute ->
                    // Mark startup intents consumed so runtime LaunchedEffects don't replay them
                    consumedRouteKey = initialPendingRoute
                    consumedFileKey = initialFileUri?.toString()
                    onPendingRouteConsumed?.invoke()
                    onFileUriConsumed?.invoke()

                    // Authenticated: ALWAYS establish Home Dashboard as root (never Subjects)
                    navController.navigate(MedvixRoute.Home.toRouteString()) {
                        popUpTo(MedvixRoute.Bootstrap.pattern) { inclusive = true }
                        launchSingleTop = true
                    }

                    // Push external PDF intent or validated notification/deep-link above Home
                    when {
                        initialFileUri != null -> {
                            navController.navigate(
                                MedvixRoute.ResourceViewer.create(
                                    uriString = initialFileUri.toString(),
                                    title = initialFileUri.lastPathSegment ?: "MedVix Document",
                                    mimeType = initialFileMimeType ?: "application/pdf"
                                )
                            ) {
                                launchSingleTop = true
                            }
                        }

                        !resolvedRoute.isNullOrBlank() &&
                            NotificationHelper.validateRoute(resolvedRoute) -> {
                            val target = MedvixRoute.fromPath(resolvedRoute)
                            if (target !is MedvixRoute.Home && !target.isAuthRoute) {
                                navController.navigate(target.toRouteString()) {
                                    launchSingleTop = true
                                }
                            }
                        }
                    }
                },
                onNavigateToWelcome = { referralCode ->
                    consumedRouteKey = initialPendingRoute
                    consumedFileKey = initialFileUri?.toString()
                    onPendingRouteConsumed?.invoke()
                    onFileUriConsumed?.invoke()

                    // Preserve external PDF or protected deep-link route until login succeeds
                    val returnToRoute = initialPendingRoute?.takeIf {
                        NotificationHelper.validateRoute(it) &&
                            !MedvixRoute.fromPath(it).isAuthRoute &&
                            MedvixRoute.fromPath(it) !is MedvixRoute.Home
                    }
                    if (initialFileUri != null) {
                        deferredFileUriString = initialFileUri.toString()
                        deferredFileMime = initialFileMimeType ?: "application/pdf"
                    }

                    navController.navigate(
                        MedvixRoute.Welcome.create(
                            ref = referralCode,
                            returnTo = returnToRoute,
                            redirectReason = if (returnToRoute != null) "auth" else null
                        )
                    ) {
                        popUpTo(MedvixRoute.Bootstrap.pattern) { inclusive = true }
                        launchSingleTop = true
                    }
                }
            )
        }

        // ── 2. WELCOME SCREEN (DIRECTLY WIRED) ───────────────────────────────
        composable(
            route = MedvixRoute.Welcome.PATTERN,
            arguments = listOf(
                navArgument("ref") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnTo") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("redirect_reason") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val ref = entry.arguments?.getString("ref")
            val returnTo = entry.arguments?.getString("returnTo")
            val redirectReason = entry.arguments?.getString("redirect_reason")

            WelcomeScreen(
                referralCode = ref,
                returnTo = returnTo,
                redirectReason = redirectReason,
                onAlreadyAuthenticated = { navigateAfterAuth(returnTo) },
                onNavigateToLogin = { prefillEmail ->
                    navController.navigate(
                        MedvixRoute.Login.create(
                            email = prefillEmail,
                            returnTo = returnTo,
                            redirectReason = redirectReason
                        )
                    ) {
                        launchSingleTop = true
                    }
                },
                onNavigateToRegister = { code ->
                    navController.navigate(
                        MedvixRoute.Register.create(
                            ref = code,
                            returnTo = returnTo,
                            redirectReason = redirectReason
                        )
                    ) {
                        launchSingleTop = true
                    }
                },
                onBackToHome = {
                    if (onWelcomeBackToHome != null) {
                        onWelcomeBackToHome()
                    } else {
                        scope.launch {
                            val authenticated = withContext(Dispatchers.IO) {
                                runCatching {
                                    container?.accountRepository?.isAuthenticated() ?: false
                                }.getOrDefault(false)
                            }
                            if (authenticated) {
                                navigateAfterAuth(returnTo)
                            } else {
                                onContinueAsGuest?.invoke()
                            }
                        }
                    }
                },
                onContinueAsGuest = onContinueAsGuest,
                onThemeModeChanged = ::applyThemeMode
            )
        }

        // ── 3. LOGIN SCREEN (DIRECTLY WIRED) ─────────────────────────────────
        composable(
            route = MedvixRoute.Login.PATTERN,
            arguments = listOf(
                navArgument("email") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnTo") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("redirect_reason") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val email = entry.arguments?.getString("email")
            val returnTo = entry.arguments?.getString("returnTo")
            val redirectReason = entry.arguments?.getString("redirect_reason")

            LoginScreen(
                prefillEmail = email,
                onLoginSuccess = { navigateAfterAuth(returnTo) },
                onNavigateToRegister = {
                    navController.navigate(
                        MedvixRoute.Register.create(
                            returnTo = returnTo,
                            redirectReason = redirectReason
                        )
                    ) {
                        popUpTo(MedvixRoute.Login.PATTERN) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onNavigateToForgotPassword = {
                    navController.navigate(MedvixRoute.ForgotPassword.toRouteString()) {
                        launchSingleTop = true
                    }
                },
                onBack = { safePopBack(MedvixRoute.Welcome.create()) }
            )
        }

        // ── 4. REGISTER SCREEN ───────────────────────────────────────────────
        composable(
            route = MedvixRoute.Register.PATTERN,
            arguments = listOf(
                navArgument("ref") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnTo") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("redirect_reason") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val ref = entry.arguments?.getString("ref")
            val returnTo = entry.arguments?.getString("returnTo")
            val redirectReason = entry.arguments?.getString("redirect_reason")

            registerScreen(
                ref,
                { navigateAfterAuth(returnTo) },
                {
                    navController.navigate(
                        MedvixRoute.Login.create(
                            returnTo = returnTo,
                            redirectReason = redirectReason
                        )
                    ) {
                        popUpTo(MedvixRoute.Register.PATTERN) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                { docType ->
                    navController.navigate(MedvixRoute.Legal.create(docType)) {
                        launchSingleTop = true
                    }
                },
                { safePopBack(MedvixRoute.Welcome.create(ref)) }
            )
        }

        // ── 5. FORGOT PASSWORD SCREEN ────────────────────────────────────────
        composable(MedvixRoute.ForgotPassword.pattern) {
            forgotPasswordScreen {
                safePopBack(MedvixRoute.Login.create())
            }
        }

        // ── 6. TERMS & PRIVACY SCREEN ────────────────────────────────────────
        composable(
            route = MedvixRoute.Legal.PATTERN,
            arguments = listOf(
                navArgument("docType") {
                    type = NavType.StringType
                    defaultValue = "terms"
                }
            )
        ) { entry ->
            val docType = entry.arguments?.getString("docType") ?: "terms"
            legalScreen(docType) {
                safePopBack(MedvixRoute.Welcome.create())
            }
        }

        // ── 7. HOME DASHBOARD (AUTHENTICATED ROOT — NOT SUBJECTS) ────────────
        composable(MedvixRoute.Home.pattern) {
            MedvixMainScaffold(
                navController = navController,
                selectedTabKey = "home"
            ) {
                homeScreen { destination ->
                    navController.navigate(destination.toRouteString()) {
                        launchSingleTop = true
                    }
                }
            }
        }

        // ── 8. SUBJECTS CATALOG ──────────────────────────────────────────────
        composable(MedvixRoute.Subjects.pattern) {
            MedvixMainScaffold(
                navController = navController,
                selectedTabKey = "subjects"
            ) {
                subjectsScreen(
                    { subjectId, subjectName ->
                        navController.navigate(
                            MedvixRoute.SubjectDetail.create(subjectId, subjectName)
                        ) {
                            launchSingleTop = true
                        }
                    },
                    { subjectId ->
                        navController.navigate(MedvixRoute.Exam.create(subjectId = subjectId)) {
                            launchSingleTop = true
                        }
                    }
                )
            }
        }

        // ── 9. SUBJECT DETAIL ────────────────────────────────────────────────
        composable(
            route = MedvixRoute.SubjectDetail.PATTERN,
            arguments = listOf(
                navArgument("subjectId") { type = NavType.StringType },
                navArgument("name") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { entry ->
            val subjectId = entry.arguments?.getString("subjectId").orEmpty()
            val subjectName = entry.arguments?.getString("name").orEmpty()
            subjectDetailScreen(
                subjectId,
                subjectName,
                { subId, topicId, mode, count ->
                    navController.navigate(
                        MedvixRoute.Exam.create(
                            subjectId = subId,
                            topicId = topicId,
                            mode = mode,
                            count = count
                        )
                    ) {
                        launchSingleTop = true
                    }
                },
                { resourceId, title ->
                    navController.navigate(
                        MedvixRoute.ResourceViewer.create(
                            resourceId = resourceId,
                            title = title
                        )
                    ) {
                        launchSingleTop = true
                    }
                },
                { safePopBack(MedvixRoute.Subjects.toRouteString()) }
            )
        }

        // ── 10. PRACTICE & TIMED EXAM ENGINE ─────────────────────────────────
        composable(
            route = MedvixRoute.Exam.PATTERN,
            arguments = listOf(
                navArgument("subjectId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("topicId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("mode") {
                    type = NavType.StringType
                    defaultValue = "practice"
                },
                navArgument("count") {
                    type = NavType.IntType
                    defaultValue = 20
                },
                navArgument("challengeId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val subjectId = entry.arguments?.getString("subjectId")
            val topicId = entry.arguments?.getString("topicId")
            val mode = entry.arguments?.getString("mode") ?: "practice"
            val count = entry.arguments?.getInt("count") ?: 20
            val challengeId = entry.arguments?.getString("challengeId")

            examScreen(
                subjectId,
                topicId,
                mode,
                count,
                challengeId,
                { sessionId ->
                    navController.navigate(MedvixRoute.ExamResults.create(sessionId)) {
                        popUpTo(MedvixRoute.Exam.PATTERN) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                { safePopBack(MedvixRoute.Home.toRouteString()) }
            )
        }

        // ── 11. EXAM RESULTS & EXPLANATIONS ──────────────────────────────────
        composable(
            route = MedvixRoute.ExamResults.PATTERN,
            arguments = listOf(
                navArgument("sessionId") { type = NavType.StringType }
            )
        ) { entry ->
            val sessionId = entry.arguments?.getString("sessionId").orEmpty()
            examResultsScreen(
                sessionId,
                {
                    navController.navigate(MedvixRoute.Exam.create()) {
                        popUpTo(MedvixRoute.ExamResults.PATTERN) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                { prompt ->
                    navController.navigate(MedvixRoute.AiTutor.create(prompt = prompt)) {
                        launchSingleTop = true
                    }
                },
                {
                    navController.navigate(MedvixRoute.Home.toRouteString()) {
                        popUpTo(MedvixRoute.Home.pattern) { inclusive = false }
                        launchSingleTop = true
                    }
                }
            )
        }

        // ── 12. NOTES & RESOURCE LIBRARY ─────────────────────────────────────
        composable(
            route = MedvixRoute.Notes.PATTERN,
            arguments = listOf(
                navArgument("noteId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val noteId = entry.arguments?.getString("noteId")
            MedvixMainScaffold(
                navController = navController,
                selectedTabKey = "notes"
            ) {
                notesScreen(noteId) { uriString, resourceId, title ->
                    navController.navigate(
                        MedvixRoute.ResourceViewer.create(
                            uriString = uriString,
                            resourceId = resourceId,
                            title = title
                        )
                    ) {
                        launchSingleTop = true
                    }
                }
            }
        }

        // ── 13. NATIVE PDF & DOCUMENT VIEWER ─────────────────────────────────
        composable(
            route = MedvixRoute.ResourceViewer.PATTERN,
            arguments = listOf(
                navArgument("uri") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("resourceId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("title") {
                    type = NavType.StringType
                    defaultValue = "Document"
                },
                navArgument("mimeType") {
                    type = NavType.StringType
                    defaultValue = "application/pdf"
                }
            )
        ) { entry ->
            val uriString = entry.arguments?.getString("uri")
            val resourceId = entry.arguments?.getString("resourceId")
            val title = entry.arguments?.getString("title") ?: "Document"
            val mimeType = entry.arguments?.getString("mimeType") ?: "application/pdf"

            resourceViewerScreen(
                uriString,
                resourceId,
                title,
                mimeType
            ) {
                safePopBack(MedvixRoute.Notes.create())
            }
        }

        // ── 14. CLINICAL AI TUTOR ────────────────────────────────────────────
        composable(
            route = MedvixRoute.AiTutor.PATTERN,
            arguments = listOf(
                navArgument("prompt") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("subjectId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val prompt = entry.arguments?.getString("prompt")
            val subjectId = entry.arguments?.getString("subjectId")
            MedvixMainScaffold(
                navController = navController,
                selectedTabKey = "ai"
            ) {
                aiTutorScreen(prompt, subjectId) {
                    safePopBack(MedvixRoute.Home.toRouteString())
                }
            }
        }

        // ── 15. PERFORMANCE & ANALYTICS ──────────────────────────────────────
        composable(MedvixRoute.Performance.pattern) {
            MedvixMainScaffold(
                navController = navController,
                selectedTabKey = "performance"
            ) {
                performanceScreen { subjectId, topicId ->
                    navController.navigate(
                        MedvixRoute.Exam.create(
                            subjectId = subjectId,
                            topicId = topicId,
                            mode = "targeted"
                        )
                    ) {
                        launchSingleTop = true
                    }
                }
            }
        }

        // ── 16. STUDY PLANNER & REMINDERS ────────────────────────────────────
        composable(MedvixRoute.StudyPlanner.pattern) {
            studyPlannerScreen(
                { rawRoute ->
                    if (NotificationHelper.validateRoute(rawRoute)) {
                        val dest = MedvixRoute.fromPath(rawRoute)
                        navController.navigate(dest.toRouteString()) {
                            launchSingleTop = true
                        }
                    }
                },
                { safePopBack(MedvixRoute.Home.toRouteString()) }
            )
        }

        // ── 17. IN-APP NOTIFICATION CENTER ───────────────────────────────────
        composable(MedvixRoute.Notifications.pattern) {
            notificationsScreen(
                { targetRoute ->
                    navController.navigate(targetRoute.toRouteString()) {
                        launchSingleTop = true
                    }
                },
                { safePopBack(MedvixRoute.Home.toRouteString()) }
            )
        }

        // ── 18. REFERRAL & REWARDS DASHBOARD ─────────────────────────────────
        composable(MedvixRoute.Referral.pattern) {
            referralScreen {
                safePopBack(MedvixRoute.Home.toRouteString())
            }
        }

        // ── 19. SUBSCRIPTION & M-PESA BILLING ────────────────────────────────
        composable(
            route = MedvixRoute.Subscription.PATTERN,
            arguments = listOf(
                navArgument("plan") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { entry ->
            val plan = entry.arguments?.getString("plan")
            subscriptionScreen(plan) {
                safePopBack(MedvixRoute.Profile.toRouteString())
            }
        }

        // ── 20. PROFILE & SETTINGS ───────────────────────────────────────────
        composable(MedvixRoute.Profile.pattern) {
            MedvixMainScaffold(
                navController = navController,
                selectedTabKey = "profile"
            ) {
                profileScreen(
                    ::applyThemeMode,
                    {
                        navController.navigate(MedvixRoute.Subscription.create()) {
                            launchSingleTop = true
                        }
                    },
                    {
                        navController.navigate(MedvixRoute.StudyPlanner.toRouteString()) {
                            launchSingleTop = true
                        }
                    },
                    { docType ->
                        navController.navigate(MedvixRoute.Legal.create(docType)) {
                            launchSingleTop = true
                        }
                    },
                    ::logoutToWelcome
                )
            }
        }
    }
}

// ============================================================================
// 3. AUTHENTICATED SCAFFOLD (OFFLINE BANNER + BOTTOM NAVIGATION BAR)
// ============================================================================

@Composable
fun MedvixMainScaffold(
    navController: NavHostController,
    selectedTabKey: String,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val container = remember(context) {
        runCatching { MedvixApplication.from(context.applicationContext).container }.getOrNull()
    }

    // Slot-safe online connectivity observation
    val fallbackOnlineFlow = remember { MutableStateFlow(true) }
    val onlineFlow = remember(container) {
        container?.networkMonitor?.isOnline ?: fallbackOnlineFlow
    }
    val isOnline by onlineFlow.collectAsState()

    // Slot-safe unread notification badge count observation
    var unreadNotifications by remember { mutableIntStateOf(0) }
    LaunchedEffect(container) {
        val uiStateFlow = container?.notificationRepository?.uiState ?: return@LaunchedEffect
        uiStateFlow.collect { state ->
            unreadNotifications = state.unreadCount
        }
    }

    fun switchPrimaryTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val footerItems = remember(selectedTabKey, unreadNotifications) {
        listOf(
            MedvixFooterItem(
                routeKey = "home",
                label = "Home",
                icon = Icons.Outlined.Home,
                selected = selectedTabKey == "home",
                badgeCount = unreadNotifications,
                onClick = { switchPrimaryTab(MedvixRoute.Home.toRouteString()) }
            ),
            MedvixFooterItem(
                routeKey = "subjects",
                label = "Subjects",
                icon = Icons.Outlined.MenuBook,
                selected = selectedTabKey == "subjects",
                onClick = { switchPrimaryTab(MedvixRoute.Subjects.toRouteString()) }
            ),
            MedvixFooterItem(
                routeKey = "ai",
                label = "AI Tutor",
                icon = Icons.Outlined.AutoAwesome,
                selected = selectedTabKey == "ai",
                onClick = { switchPrimaryTab(MedvixRoute.AiTutor.create()) }
            ),
            MedvixFooterItem(
                routeKey = "notes",
                label = "Notes",
                icon = Icons.Outlined.Description,
                selected = selectedTabKey == "notes",
                onClick = { switchPrimaryTab(MedvixRoute.Notes.create()) }
            ),
            MedvixFooterItem(
                routeKey = "performance",
                label = "Progress",
                icon = Icons.Outlined.BarChart,
                selected = selectedTabKey == "performance",
                onClick = { switchPrimaryTab(MedvixRoute.Performance.toRouteString()) }
            ),
            MedvixFooterItem(
                routeKey = "profile",
                label = "Profile",
                icon = Icons.Outlined.Person,
                selected = selectedTabKey == "profile",
                onClick = { switchPrimaryTab(MedvixRoute.Profile.toRouteString()) }
            )
        )
    }

    Scaffold(
        containerColor = MedvixTheme.colors.bgPrimary,
        bottomBar = {
            MedvixFooterNavBar(items = footerItems)
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Live Offline-First Indicator Banner (Scaffold innerPadding already includes status bar insets)
            AnimatedVisibility(
                visible = !isOnline,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    MedvixAlertBanner(
                        message = "Offline mode — studying from encrypted local storage. Changes will sync automatically.",
                        kind = MedvixAlertKind.WARNING
                    )
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                content()
            }
        }
    }
}