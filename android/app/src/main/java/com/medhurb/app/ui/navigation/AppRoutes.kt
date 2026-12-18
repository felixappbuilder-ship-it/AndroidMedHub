package com.medhurb.app.core.navigation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.serialization.Serializable
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// ============================================================================
// 1. CANONICAL TYPED ROUTES (20 Destinations)
// ============================================================================

/**
 * Single source of truth for MedVix Android navigation destinations.
 * Compatible with Jetpack Compose Navigation 2.8+ (@Serializable) and
 * legacy/web path serialization via [toPath].
 */
@Serializable
sealed interface AppRoute {
    val routeKey: String
    val requireAuth: Boolean get() = true
    val requireSubscription: Boolean get() = false

    fun toPath(): String

    // --- Bootstrap, Onboarding, Auth & Legal ---

    @Serializable
    data object Bootstrap : AppRoute {
        override val routeKey: String = "bootstrap"
        override val requireAuth: Boolean = false
        override fun toPath(): String = "/bootstrap"
    }

    @Serializable
    data class Welcome(
        val referralCode: String? = null
    ) : AppRoute {
        override val routeKey: String = "welcome"
        override val requireAuth: Boolean = false
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/welcome",
            "ref" to referralCode
        )
    }

    @Serializable
    data class Login(
        val error: String? = null,
        val returnTo: String? = null,
        val referralCode: String? = null
    ) : AppRoute {
        override val routeKey: String = "login"
        override val requireAuth: Boolean = false
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/login",
            "error" to error,
            "returnTo" to returnTo,
            "ref" to referralCode
        )
    }

    @Serializable
    data class Register(
        val referralCode: String? = null,
        val returnTo: String? = null
    ) : AppRoute {
        override val routeKey: String = "register"
        override val requireAuth: Boolean = false
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/register",
            "ref" to referralCode,
            "returnTo" to returnTo
        )
    }

    @Serializable
    data class ForgotPassword(
        val email: String? = null
    ) : AppRoute {
        override val routeKey: String = "forgot-password"
        override val requireAuth: Boolean = false
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/forgot-password",
            "email" to email
        )
    }

    @Serializable
    data class Legal(
        val section: String? = null
    ) : AppRoute {
        override val routeKey: String = "legal"
        override val requireAuth: Boolean = false
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/legal",
            "section" to section
        )
    }

    // --- Core Learning, Library & Viewer ---

    @Serializable
    data object Home : AppRoute {
        override val routeKey: String = "home"
        override fun toPath(): String = "/home"
    }

    @Serializable
    data class Subjects(
        val referralCode: String? = null
    ) : AppRoute {
        override val routeKey: String = "subjects"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/subjects",
            "ref" to referralCode
        )
    }

    @Serializable
    data class SubjectDetail(
        val subjectId: String,
        val tab: String? = null
    ) : AppRoute {
        override val routeKey: String = "subject"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/subjects/${AppRoutes.encodeSegment(subjectId)}",
            "tab" to tab
        )
    }

    @Serializable
    data class Resources(
        val subjectId: String? = null,
        val category: String? = null,
        val query: String? = null,
        val offlineOnly: Boolean = false
    ) : AppRoute {
        override val routeKey: String = "resources"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/resources",
            "subjectId" to subjectId,
            "category" to category,
            "q" to query,
            "offline" to if (offlineOnly) "true" else null
        )
    }

    @Serializable
    data class Viewer(
        val resourceId: String? = null,
        val externalUri: String? = null,
        val title: String? = null,
        val mimeType: String? = null,
        val subjectId: String? = null,
        val page: Int = 1
    ) : AppRoute {
        override val routeKey: String = "viewer"
        // Allow external PDFs/images opened via ACTION_VIEW / ACTION_SEND without requiring login
        override val requireAuth: Boolean
            get() = externalUri.isNullOrBlank()

        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/viewer",
            "resourceId" to resourceId,
            "externalUri" to externalUri,
            "title" to title,
            "mimeType" to mimeType,
            "subjectId" to subjectId,
            "page" to if (page > 1) page.toString() else null
        )
    }

    // --- Practice, Results, Notes, AI Tutor & Analytics ---

    @Serializable
    data class Exam(
        val examId: String? = null,
        val subjectId: String? = null,
        val topicId: String? = null,
        val mode: String? = null,
        val questionCount: Int? = null,
        val durationMinutes: Int? = null,
        val resumeSessionId: String? = null
    ) : AppRoute {
        override val routeKey: String = "exam"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/exam",
            "examId" to examId,
            "subjectId" to subjectId,
            "topicId" to topicId,
            "mode" to mode,
            "count" to questionCount?.toString(),
            "duration" to durationMinutes?.toString(),
            "sessionId" to resumeSessionId
        )
    }

    @Serializable
    data class Results(
        val attemptId: String? = null,
        val examId: String? = null,
        val subjectId: String? = null
    ) : AppRoute {
        override val routeKey: String = "results"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/results",
            "attemptId" to attemptId,
            "examId" to examId,
            "subjectId" to subjectId
        )
    }

    @Serializable
    data class Notes(
        val noteId: String? = null,
        val subjectId: String? = null,
        val folderId: String? = null
    ) : AppRoute {
        override val routeKey: String = "notes"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/notes",
            "noteId" to noteId,
            "subjectId" to subjectId,
            "folderId" to folderId
        )
    }

    @Serializable
    data class AiTutor(
        val conversationId: String? = null,
        val subjectId: String? = null,
        val prompt: String? = null
    ) : AppRoute {
        override val routeKey: String = "ai-tutor"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/ai-tutor",
            "conversationId" to conversationId,
            "subjectId" to subjectId,
            "prompt" to prompt
        )
    }

    @Serializable
    data class Performance(
        val subjectId: String? = null,
        val range: String? = null
    ) : AppRoute {
        override val routeKey: String = "performance"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/performance",
            "subjectId" to subjectId,
            "range" to range
        )
    }

    @Serializable
    data class StudyPlanner(
        val taskId: String? = null,
        val date: String? = null,
        val tab: String? = null
    ) : AppRoute {
        override val routeKey: String = "planner"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/planner",
            "taskId" to taskId,
            "date" to date,
            "tab" to tab
        )
    }

    // --- Notifications, Account & Billing ---

    @Serializable
    data class Notifications(
        val notificationId: String? = null,
        val filter: String? = null
    ) : AppRoute {
        override val routeKey: String = "notifications"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/notifications",
            "notificationId" to notificationId,
            "filter" to filter
        )
    }

    @Serializable
    data class Profile(
        val section: String? = null
    ) : AppRoute {
        override val routeKey: String = "profile"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/profile",
            "section" to section
        )
    }

    @Serializable
    data class Subscription(
        val planId: String? = null,
        val promoCode: String? = null,
        val referralCode: String? = null,
        val returnTo: String? = null,
        val reason: String? = null
    ) : AppRoute {
        override val routeKey: String = "subscription"
        override fun toPath(): String = AppRoutes.buildPathWithQuery(
            base = "/subscription",
            "planId" to planId,
            "promo" to promoCode,
            "ref" to referralCode,
            "returnTo" to returnTo,
            "reason" to reason
        )
    }
}

// ============================================================================
// 2. INCOMING INTENT / DEEP-LINK CLASSIFICATION
// ============================================================================

sealed interface IncomingTarget {
    data class ExternalFile(
        val uri: Uri,
        val displayName: String,
        val mimeType: String
    ) : IncomingTarget

    data class Screen(
        val route: AppRoute,
        val rawPath: String,
        val extractedReferralCode: String? = null
    ) : IncomingTarget
}

// ============================================================================
// 3. ONE-SHOT TRANSIENT NAVIGATION PAYLOAD STORE
// ============================================================================

/**
 * Thread-safe in-memory handoff replacing ad-hoc sessionStorage transfers
 * between screens (e.g., large exam result snapshots or draft attachments).
 */
object NavPayloadStore {
    private val store = ConcurrentHashMap<String, Any>()

    fun put(key: String, value: Any) {
        if (key.isNotBlank()) {
            store[key] = value
        }
    }

    fun putTemp(value: Any, prefix: String = "nav"): String {
        val key = "${prefix}_${UUID.randomUUID()}"
        store[key] = value
        return key
    }

    fun getAny(key: String): Any? = store[key]

    fun takeAny(key: String): Any? = store.remove(key)

    inline fun <reified T : Any> get(key: String): T? =
        getAny(key) as? T

    inline fun <reified T : Any> take(key: String): T? =
        takeAny(key) as? T

    fun contains(key: String): Boolean = store.containsKey(key)

    fun remove(key: String) {
        store.remove(key)
    }

    fun clear() {
        store.clear()
    }
}

// ============================================================================
// 4. CENTRAL ROUTE PARSER, INTENT RESOLVER & URL BUILDER
// ============================================================================

object AppRoutes {
    const val CUSTOM_SCHEME = "medvix"
    const val WEB_BASE_URL = "https://medvix.co.ke"

    private val MEDVIX_WEB_HOSTS = setOf(
        "medvix.co.ke",
        "www.medvix.co.ke",
        "app.medvix.co.ke",
        "links.medvix.co.ke"
    )

    private val CUSTOM_SCHEME_WRAPPER_HOSTS = setOf(
        "open",
        "app",
        "link",
        "links",
        "medvix.co.ke",
        "www.medvix.co.ke"
    )

    private val SUPPORTED_FILE_EXTENSIONS = setOf(
        "pdf", "png", "jpg", "jpeg", "webp", "gif", "bmp", "svg",
        "doc", "docx", "ppt", "pptx", "xls", "xlsx", "txt", "md", "csv"
    )

    private val NOTIFICATION_ROUTE_KEYS = arrayOf(
        "route",
        "deep_link",
        "deepLink",
        "medvix_route",
        "target_route",
        "path"
    )

    private val NON_RETURNABLE_KEYS = setOf(
        "bootstrap",
        "welcome",
        "login",
        "register",
        "forgot-password"
    )

    private val REF_KEYS = arrayOf("ref", "referral", "referral_code", "referralCode")
    private val REF_SANITIZE_REGEX = Regex("[^A-Za-z0-9_-]")

    data class ParsedRoute(
        val raw: String,
        val normalizedPath: String,
        val segments: List<String>,
        val query: Map<String, String>
    )

    // ------------------------------------------------------------------------
    // Intent resolution (`MainActivity` & `MedvixAppCoordinator`)
    // ------------------------------------------------------------------------

    /**
     * Classifies an incoming Android [Intent] into either an [IncomingTarget.ExternalFile]
     * or an [IncomingTarget.Screen], or returns `null` for plain launcher starts.
     */
    fun fromIntent(
        context: Context,
        intent: Intent?,
        isAuthenticated: Boolean = true
    ): IncomingTarget? {
        if (intent == null) return null

        val action = intent.action
        val data = intent.data

        // 1. ACTION_SEND (Share Sheet PDFs / images)
        if (action == Intent.ACTION_SEND) {
            val streamUri = extractSendStreamUri(intent)
            if (streamUri != null) {
                return resolveExternalFile(context, streamUri, intent.type)
            }
            return null
        }

        // 2. ACTION_VIEW (App Links, medvix:// deep links, external documents)
        if (action == Intent.ACTION_VIEW && data != null) {
            if (isFileIntent(data, intent.type)) {
                return resolveExternalFile(context, data, intent.type)
            }

            val scheme = data.scheme?.lowercase(Locale.US).orEmpty()
            val host = data.host?.lowercase(Locale.US).orEmpty()

            val isSupportedScheme = scheme == CUSTOM_SCHEME ||
                ((scheme == "https" || scheme == "http") && host in MEDVIX_WEB_HOSTS)

            if (isSupportedScheme) {
                return fromUri(context, data, isAuthenticated = isAuthenticated)
            }

            return null
        }

        // 3. Cold-start notification / shortcut route carried via Intent extras
        val extraRoute = extractRouteFromExtras(intent)
        if (!extraRoute.isNullOrBlank()) {
            val extraParams = extractStringExtras(intent)
            val query = extractQuery(extraRoute) + extraParams
            val refCode = extractReferralCode(query)
            val route = fromRouteString(
                raw = extraRoute,
                extraParams = extraParams,
                isAuthenticated = isAuthenticated
            )
            return IncomingTarget.Screen(
                route = route,
                rawPath = extraRoute,
                extractedReferralCode = refCode
            )
        }

        return null
    }

    /**
     * Resolves a [Uri] into a non-null [IncomingTarget].
     * Defaults [isAuthenticated] to `true` so explicit deep links reach their
     * destination screen and allow the screen/NavHost to own auth gating.
     */
    fun fromUri(
        context: Context,
        uri: Uri,
        isAuthenticated: Boolean = true
    ): IncomingTarget {
        if (isFileIntent(uri, declaredMimeType = null)) {
            return resolveExternalFile(context, uri, declaredMimeType = null)
        }

        val raw = uri.toString()
        val parsed = parseRawRoute(raw)
        val refCode = extractReferralCode(parsed.query)
        val route = fromPath(
            path = parsed.normalizedPath,
            params = parsed.query,
            isAuthenticated = isAuthenticated
        )
        return IncomingTarget.Screen(
            route = route,
            rawPath = raw,
            extractedReferralCode = refCode
        )
    }

    // ------------------------------------------------------------------------
    // Route string parsing (`MedvixAppCoordinator` & `NotificationRepository`)
    // ------------------------------------------------------------------------

    /**
     * Converts any raw route path, URL, or notification payload string into a typed [AppRoute].
     */
    fun fromRouteString(
        raw: String,
        extraParams: Map<String, String> = emptyMap(),
        isAuthenticated: Boolean = false
    ): AppRoute {
        val parsed = parseRawRoute(raw)
        val mergedParams = if (extraParams.isEmpty()) {
            parsed.query
        } else {
            parsed.query + extraParams.filterValues { it.isNotBlank() }
        }
        return fromPath(
            path = parsed.normalizedPath,
            params = mergedParams,
            isAuthenticated = isAuthenticated
        )
    }

    /**
     * Maps a normalized path string and merged parameter map to an [AppRoute],
     * enforcing [AppRoute.requireAuth] redirects when [isAuthenticated] is `false`.
     */
    fun fromPath(
        path: String,
        params: Map<String, String> = emptyMap(),
        isAuthenticated: Boolean = true
    ): AppRoute {
        val cleanPath = normalizePath(path)
        val rawSegments = if (cleanPath.isEmpty()) emptyList() else cleanPath.split('/')
        val primary = rawSegments.firstOrNull()?.lowercase(Locale.US).orEmpty()
        val second = rawSegments.getOrNull(1)
        val third = rawSegments.getOrNull(2)
        val refCode = extractReferralCode(params)
        val returnTo = sanitizeReturnTo(params["returnTo"] ?: params["return_to"] ?: params["next"])

        val candidate: AppRoute = when (primary) {
            "", "index", "landing" -> {
                if (isAuthenticated) AppRoute.Home else AppRoute.Welcome(referralCode = refCode)
            }

            "bootstrap", "splash", "loading" -> AppRoute.Bootstrap

            "welcome", "onboarding", "intro" -> AppRoute.Welcome(referralCode = refCode)

            "login", "signin", "sign-in", "auth" -> {
                when (second?.lowercase(Locale.US)) {
                    "register", "signup", "sign-up" -> AppRoute.Register(
                        referralCode = refCode,
                        returnTo = returnTo
                    )
                    "forgot", "forgot-password", "reset", "reset-password" -> AppRoute.ForgotPassword(
                        email = params["email"]
                    )
                    else -> AppRoute.Login(
                        error = params["error"] ?: params["err"],
                        returnTo = returnTo,
                        referralCode = refCode
                    )
                }
            }

            "register", "signup", "sign-up", "join", "create-account" -> AppRoute.Register(
                referralCode = refCode,
                returnTo = returnTo
            )

            "forgot", "forgot-password", "reset-password", "password-reset" -> AppRoute.ForgotPassword(
                email = params["email"]
            )

            "legal" -> AppRoute.Legal(
                section = second ?: params["section"] ?: params["doc"]
            )

            "terms", "tos" -> AppRoute.Legal(section = "terms")
            "privacy", "privacy-policy" -> AppRoute.Legal(section = "privacy")
            "disclaimer" -> AppRoute.Legal(section = "disclaimer")
            "about" -> AppRoute.Legal(section = "about")

            "home", "dashboard", "main" -> AppRoute.Home

            "subjects", "learn", "courses" -> {
                val subjectId = second ?: params["subjectId"] ?: params["subject_id"] ?: params["subject"]
                if (!subjectId.isNullOrBlank()) {
                    AppRoute.SubjectDetail(
                        subjectId = subjectId,
                        tab = third ?: params["tab"]
                    )
                } else {
                    AppRoute.Subjects(referralCode = refCode)
                }
            }

            "subject", "subject-detail", "subject-details" -> {
                val subjectId = second ?: params["subjectId"] ?: params["subject_id"] ?: params["subject"]
                if (!subjectId.isNullOrBlank()) {
                    AppRoute.SubjectDetail(
                        subjectId = subjectId,
                        tab = third ?: params["tab"]
                    )
                } else {
                    AppRoute.Subjects(referralCode = refCode)
                }
            }

            "resources", "resource-library", "library", "books", "textbooks", "past-papers" -> AppRoute.Resources(
                subjectId = params["subjectId"] ?: params["subject_id"] ?: params["subject"],
                category = params["category"] ?: params["type"] ?: if (primary == "past-papers") "past-papers" else null,
                query = params["q"] ?: params["query"] ?: params["search"],
                offlineOnly = params["offline"].toBoolFlag()
            )

            "offline", "offline-library" -> AppRoute.Resources(
                subjectId = params["subjectId"] ?: params["subject"],
                category = params["category"],
                query = params["q"] ?: params["query"],
                offlineOnly = true
            )

            "anatomy", "3d-anatomy" -> AppRoute.Resources(
                subjectId = params["subjectId"] ?: "anatomy",
                category = "anatomy",
                query = params["q"] ?: params["query"]
            )

            "viewer", "pdf", "pdf-viewer", "reader", "document", "doc" -> AppRoute.Viewer(
                resourceId = second ?: params["resourceId"] ?: params["resource_id"] ?: params["docId"] ?: params["id"],
                externalUri = params["externalUri"] ?: params["uri"] ?: params["fileUri"],
                title = params["title"] ?: params["name"],
                mimeType = params["mimeType"] ?: params["mime"],
                subjectId = params["subjectId"] ?: params["subject"],
                page = (params["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
            )

            "exam", "exams", "practice", "quiz", "mcqs", "question-bank",
            "virtual-exam", "virtual-exams", "exam-room" -> AppRoute.Exam(
                examId = second ?: params["examId"] ?: params["exam_id"] ?: params["id"],
                subjectId = params["subjectId"] ?: params["subject_id"] ?: params["subject"],
                topicId = params["topicId"] ?: params["topic_id"] ?: params["topic"],
                mode = params["mode"] ?: if (primary.startsWith("virtual")) "virtual" else null,
                questionCount = (params["count"] ?: params["questionCount"] ?: params["questions"])?.toIntOrNull(),
                durationMinutes = (params["duration"] ?: params["durationMinutes"] ?: params["minutes"])?.toIntOrNull(),
                resumeSessionId = params["sessionId"] ?: params["resumeSessionId"] ?: params["session"]
            )

            "results", "result", "exam-results", "attempt", "history", "exam-history" -> AppRoute.Results(
                attemptId = second ?: params["attemptId"] ?: params["attempt_id"] ?: params["id"],
                examId = params["examId"] ?: params["exam_id"],
                subjectId = params["subjectId"] ?: params["subject"]
            )

            "notes", "note", "my-notes", "study-notes" -> AppRoute.Notes(
                noteId = second ?: params["noteId"] ?: params["note_id"] ?: params["id"],
                subjectId = params["subjectId"] ?: params["subject_id"] ?: params["subject"],
                folderId = params["folderId"] ?: params["folder_id"] ?: params["folder"]
            )

            "ai", "ai-tutor", "tutor", "assistant", "chat", "ask" -> AppRoute.AiTutor(
                conversationId = second ?: params["conversationId"] ?: params["conversation_id"] ?: params["id"],
                subjectId = params["subjectId"] ?: params["subject"],
                prompt = params["prompt"] ?: params["q"] ?: params["question"]
            )

            "performance", "progress", "my-progress", "analytics", "stats" -> AppRoute.Performance(
                subjectId = second ?: params["subjectId"] ?: params["subject"],
                range = params["range"] ?: params["period"]
            )

            "planner", "study-planner", "schedule", "calendar", "reminders" -> AppRoute.StudyPlanner(
                taskId = second ?: params["taskId"] ?: params["task_id"] ?: params["id"],
                date = params["date"],
                tab = params["tab"]
            )

            "notifications", "notification", "alerts", "inbox" -> AppRoute.Notifications(
                notificationId = second ?: params["notificationId"] ?: params["notification_id"] ?: params["id"],
                filter = params["filter"]
            )

            "profile", "account" -> AppRoute.Profile(
                section = second ?: params["section"]
            )

            "settings", "preferences" -> AppRoute.Profile(section = "settings")
            "referrals", "referral", "invite" -> AppRoute.Profile(section = "referrals")
            "agent", "agent-dashboard" -> AppRoute.Profile(section = "agent")
            "devices", "security" -> AppRoute.Profile(section = "devices")
            "storage" -> AppRoute.Profile(section = "storage")
            "help", "support" -> AppRoute.Profile(section = "support")

            "subscription", "subscriptions", "billing", "plans", "pricing",
            "upgrade", "pro", "payment", "payments", "mpesa", "checkout" -> AppRoute.Subscription(
                planId = second ?: params["planId"] ?: params["plan_id"] ?: params["plan"],
                promoCode = params["promo"] ?: params["promoCode"] ?: params["coupon"],
                referralCode = refCode,
                returnTo = returnTo,
                reason = params["reason"] ?: params["source"]
            )

            else -> {
                if (isAuthenticated) AppRoute.Home else AppRoute.Welcome(referralCode = refCode)
            }
        }

        // Auth gate: redirect protected destinations to Login with safe returnTo
        if (!isAuthenticated && candidate.requireAuth) {
            return AppRoute.Login(
                returnTo = sanitizeReturnTo(candidate.toPath()),
                referralCode = refCode
            )
        }

        // Authenticated guard: avoid landing back on auth/welcome unless displaying an error
        if (isAuthenticated && (
                candidate is AppRoute.Welcome ||
                    candidate is AppRoute.Register ||
                    (candidate is AppRoute.Login && candidate.error.isNullOrBlank())
                )
        ) {
            return AppRoute.Home
        }

        return candidate
    }

    // ------------------------------------------------------------------------
    // Parsing, normalization & query extraction
    // ------------------------------------------------------------------------

    fun parseRawRoute(raw: String): ParsedRoute {
        val trimmed = raw.trim()
        val query = extractQuery(trimmed)
        val normalizedPath = normalizePath(trimmed)
        val segments = if (normalizedPath.isEmpty()) emptyList() else normalizedPath.split('/')
        return ParsedRoute(
            raw = trimmed,
            normalizedPath = normalizedPath,
            segments = segments,
            query = query
        )
    }

    /**
     * Normalizes HTTP(S) MedVix URLs, `medvix://` URIs, SPA hash routes (`#/exam`),
     * and legacy `.html` paths into a slash-trimmed relative path (preserving ID case).
     */
    fun normalizePath(raw: String): String {
        var working = raw.trim()
        if (working.isEmpty()) return ""

        // Prefer SPA hash route if it looks like `#/...`
        val hashIndex = working.indexOf('#')
        if (hashIndex >= 0) {
            val afterHash = working.substring(hashIndex + 1)
            working = if (afterHash.startsWith("/")) {
                afterHash
            } else {
                working.substring(0, hashIndex)
            }
        }

        // Strip query string
        val queryIndex = working.indexOf('?')
        if (queryIndex >= 0) {
            working = working.substring(0, queryIndex)
        }

        // Strip scheme + host carefully (note: in `medvix://subjects`, `subjects` is the host)
        val schemeSep = working.indexOf("://")
        if (schemeSep >= 0) {
            val scheme = working.substring(0, schemeSep).lowercase(Locale.US)
            val rest = working.substring(schemeSep + 3)
            val firstSlash = rest.indexOf('/')
            val host = (if (firstSlash >= 0) rest.substring(0, firstSlash) else rest)
                .lowercase(Locale.US)
            val pathPart = if (firstSlash >= 0) rest.substring(firstSlash + 1) else ""

            working = when (scheme) {
                CUSTOM_SCHEME -> {
                    if (host.isEmpty() || host in CUSTOM_SCHEME_WRAPPER_HOSTS) {
                        pathPart
                    } else if (pathPart.isEmpty()) {
                        host
                    } else {
                        "$host/$pathPart"
                    }
                }
                "http", "https" -> pathPart
                else -> pathPart
            }
        }

        // Collapse slashes, trim edges
        val segments = working.split('/')
            .map { decodeUrlPart(it).trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()

        // Strip legacy web prefixes/extensions (e.g., `pages/login.html` -> `login`)
        if (segments.firstOrNull()?.equals("pages", ignoreCase = true) == true) {
            segments.removeAt(0)
        }
        if (segments.isNotEmpty()) {
            val last = segments.last()
            if (last.endsWith(".html", ignoreCase = true)) {
                segments[segments.lastIndex] = last.dropLast(5)
            } else if (last.endsWith(".htm", ignoreCase = true)) {
                segments[segments.lastIndex] = last.dropLast(4)
            }
        }

        return segments.filter { it.isNotEmpty() }.joinToString("/")
    }

    /**
     * Safely extracts query parameters from:
     *  - full URLs (`https://medvix.co.ke/subjects?ref=ABC`)
     *  - custom schemes (`medvix://exam?mode=timed`)
     *  - SPA hash queries (`#/exam?mode=timed`)
     *  - Play Install Referrer strings (`?ref=ABC&route=/subjects` or `ref=ABC`)
     */
    fun extractQuery(raw: String): Map<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyMap()

        val result = linkedMapOf<String, String>()

        val hashIdx = trimmed.indexOf('#')
        val beforeHash = if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
        val afterHash = if (hashIdx >= 0) trimmed.substring(hashIdx + 1) else ""

        // 1. Standard query string before `#`
        val qIdx = beforeHash.indexOf('?')
        if (qIdx >= 0) {
            parseQueryChunk(beforeHash.substring(qIdx + 1), result)
        } else if (!beforeHash.contains("://") && !beforeHash.contains('/') && beforeHash.contains('=')) {
            // Bare key=value string (e.g., raw Play Referrer payload)
            parseQueryChunk(beforeHash, result)
        }

        // 2. Hash-fragment query string (overrides duplicates if present)
        val hashQIdx = afterHash.indexOf('?')
        if (hashQIdx >= 0) {
            parseQueryChunk(afterHash.substring(hashQIdx + 1), result)
        }

        return result
    }

    /**
     * Validates an internal `returnTo` path to prevent open redirects or auth loops.
     */
    fun sanitizeReturnTo(raw: String?): String? {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = candidate.lowercase(Locale.US)
        if (lower.startsWith("javascript:") || lower.startsWith("data:")) return null
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val host = runCatching { Uri.parse(candidate).host?.lowercase(Locale.US) }.getOrNull()
            if (host == null || host !in MEDVIX_WEB_HOSTS) return null
        }

        val normalized = normalizePath(candidate)
        val primary = normalized.substringBefore('/').lowercase(Locale.US)
        if (normalized.isEmpty() || primary in NON_RETURNABLE_KEYS) return null

        val query = extractQuery(candidate)
        return buildPathWithQuery(
            base = "/$normalized",
            *query.entries.map { it.key to it.value }.toTypedArray()
        )
    }

    // ------------------------------------------------------------------------
    // URL builders
    // ------------------------------------------------------------------------

    fun buildUrl(route: AppRoute, useCustomScheme: Boolean = false): String {
        val path = route.toPath()
        return if (useCustomScheme) {
            "$CUSTOM_SCHEME://${path.removePrefix("/")}"
        } else {
            "$WEB_BASE_URL$path"
        }
    }

    fun toUri(route: AppRoute, useCustomScheme: Boolean = false): Uri =
        Uri.parse(buildUrl(route, useCustomScheme = useCustomScheme))

    internal fun buildPathWithQuery(
        base: String,
        vararg params: Pair<String, String?>
    ): String {
        val encoded = params.mapNotNull { (k, v) ->
            val cleanVal = v?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            "${encodeSegment(k)}=${encodeSegment(cleanVal)}"
        }
        return if (encoded.isEmpty()) base else "$base?${encoded.joinToString("&")}"
    }

    internal fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    // ------------------------------------------------------------------------
    // Internal helpers
    // ------------------------------------------------------------------------

    private fun parseQueryChunk(chunk: String, out: MutableMap<String, String>) {
        for (pair in chunk.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = decodeUrlPart(if (eq >= 0) pair.substring(0, eq) else pair).trim()
            if (key.isEmpty()) continue
            val value = if (eq >= 0) decodeUrlPart(pair.substring(eq + 1)) else ""
            out[key] = value
        }
    }

    private fun decodeUrlPart(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    private fun extractReferralCode(params: Map<String, String>): String? {
        val raw = REF_KEYS.firstNotNullOfOrNull { key ->
            params[key]?.trim()?.takeIf { it.isNotEmpty() }
        } ?: return null
        return raw.replace(REF_SANITIZE_REGEX, "").takeIf { it.isNotEmpty() }
    }

    private fun extractRouteFromExtras(intent: Intent): String? {
        val extras = intent.extras ?: return null
        return NOTIFICATION_ROUTE_KEYS.firstNotNullOfOrNull { key ->
            extras.getString(key)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun extractStringExtras(intent: Intent): Map<String, String> {
        val extras = intent.extras ?: return emptyMap()
        val out = linkedMapOf<String, String>()
        for (key in extras.keySet()) {
            if (key.startsWith("google.") || key.startsWith("gcm.") || key == "from" || key == "collapse_key") {
                continue
            }
            val value = runCatching { extras.getString(key) }.getOrNull()
            if (!value.isNullOrBlank()) {
                out[key] = value
            }
        }
        return out
    }

    private fun extractSendStreamUri(intent: Intent): Uri? {
        val parcelableUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (parcelableUri != null) return parcelableUri

        return intent.clipData
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.uri
    }

    private fun isFileIntent(uri: Uri, declaredMimeType: String?): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme == "content" || scheme == "file") return true

        val mime = declaredMimeType?.lowercase(Locale.US).orEmpty()
        if (mime == "application/pdf" ||
            mime.startsWith("image/") ||
            mime.startsWith("text/") ||
            mime.startsWith("application/vnd.") ||
            mime == "application/msword"
        ) {
            return true
        }

        val ext = extractExtension(uri.lastPathSegment.orEmpty())
        return ext in SUPPORTED_FILE_EXTENSIONS
    }

    private fun resolveExternalFile(
        context: Context,
        uri: Uri,
        declaredMimeType: String?
    ): IncomingTarget.ExternalFile {
        val displayName = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.let(::decodeUrlPart)?.takeIf { it.isNotBlank() }
            ?: if (declaredMimeType?.startsWith("image/") == true) "Image" else "Document"

        val mimeType = resolveMimeType(context, uri, displayName, declaredMimeType)
        return IncomingTarget.ExternalFile(
            uri = uri,
            displayName = displayName,
            mimeType = mimeType
        )
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme?.equals("content", ignoreCase = true) != true) return null
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun resolveMimeType(
        context: Context,
        uri: Uri,
        displayName: String,
        declaredMimeType: String?
    ): String {
        val cleanDeclared = declaredMimeType
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "*/*" && it != "application/octet-stream" }
        if (cleanDeclared != null) return cleanDeclared

        val resolvedFromResolver = runCatching {
            context.contentResolver.getType(uri)
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "*/*" }
        if (resolvedFromResolver != null) return resolvedFromResolver

        val ext = extractExtension(displayName).ifEmpty {
            extractExtension(uri.lastPathSegment.orEmpty())
        }
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            if (ext == "pdf") return "application/pdf"
            if (ext == "md") return "text/markdown"
        }

        return "application/octet-stream"
    }

    private fun extractExtension(name: String): String =
        name.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.US)

    private fun String?.toBoolFlag(): Boolean {
        val clean = this?.trim()?.lowercase(Locale.US) ?: return false
        return clean == "true" || clean == "1" || clean == "yes"
    }
}