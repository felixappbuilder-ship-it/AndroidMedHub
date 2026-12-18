package com.medhurb.app.data.repository

import android.util.Log
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.navigation.AppRoute
import com.medhurb.app.core.navigation.AppRoutes
import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.core.security.DeviceIntegrity
import com.medhurb.app.data.local.dao.NotificationDao
import com.medhurb.app.data.local.entity.NotificationEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.repository.AccountRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * ============================================================================
 * NotificationRepository — In-App Notification Engine, Sync & Push Opt-In
 * ============================================================================
 * Pure Kotlin (zero XML/DOM) translation of `scripts/notifications.js`, linked
 * to Batch 1 (`ConvexClient`, `NetworkMonitor`, `AppEventBus`, `DeviceIntegrity`),
 * Batch 2 (`NotificationDao`, `AppPreferences`), Batch 3 (`AccountRepository`),
 * File 1 (`AppRoutes`), and Batch 8 (`NotificationHelper`, `MedvixMessagingService`).
 */
class NotificationRepository(
    private val convexClient: ConvexClient,
    private val notificationDao: NotificationDao,
    private val appPreferences: AppPreferences,
    private val accountRepository: AccountRepository,
    private val networkMonitor: NetworkMonitor,
    private val deviceIntegrity: DeviceIntegrity,
    private val appEventBus: AppEventBus
) {
    companion object {
        private const val TAG = "Notifications"

        const val NOTIFICATION_COOLDOWN_MS: Long = 3L * 60L * 1000L // 3 minutes
        const val POLL_INTERVAL_MS: Long = 30_000L // 30 seconds
        const val SNIPPET_MAX = 120
        const val DEFAULT_PAGE_LIMIT = 50
        const val POLL_PAGE_LIMIT = 20

        const val PREF_NOTIFICATION_TIMER = "notification_timer"
        const val PREF_PENDING_READS = "medvix.notification.pendingReads"
        const val PREF_PUSH_ENABLED = "medvix.notification.pushEnabled"
        const val PREF_FCM_TOKEN = "fcmToken"

        private val HIGH_PRIORITY_TYPES = setOf(
            "admin_broadcast",
            "payment_failed",
            "subscription_expiry",
            "security"
        )

        private val TYPE_ICONS: Map<String, String> = mapOf(
            "admin_broadcast" to "📢",
            "exam_shared" to "📤",
            "note_shared" to "📝",
            "note_shared_with_user" to "📝",
            "subscription_expiry" to "⏰",
            "subscription_expiry_warning" to "⏰",
            "subscription_renewed" to "✅",
            "subscription_cancelled" to "❌",
            "challenge_invite" to "🏆",
            "challenge_created" to "🏆",
            "challenge_results" to "📊",
            "challenge_timeout" to "⏳",
            "payment_success" to "💳",
            "payment_failed" to "❌",
            "trial_started" to "🎉",
            "exam_result" to "📊",
            "account_created" to "👋",
            "new_device" to "🔐",
            "password_changed" to "🔑",
            "password_reset_requested" to "🔐",
            "password_reset_completed" to "🔓",
            "system" to "⚙️",
            "security" to "🛡️",
            "referral_reward" to "💰",
            "admin_account_locked" to "🔒",
            "admin_account_unlocked" to "🔓",
            "admin_role_changed" to "👤",
            "admin_force_logout" to "🚪",
            "admin_password_reset" to "🔑",
            "admin_subscription_extended" to "✅",
            "admin_subscription_terminated" to "⛔",
            "admin_trial_granted" to "🎉",
            "admin_manual_payment" to "💳",
            "admin_withdrawal_processed" to "💸",
            "admin_withdrawal_rejected" to "❌",
            "admin_reversal_processed" to "↩️",
            "admin_reversal_rejected" to "↩️",
            "admin_agent_verified" to "✅",
            "admin_system_lockdown" to "🔧"
        )

        fun getPriority(type: String?): NotificationPriority {
            val safe = type.orEmpty()
            return when {
                safe in HIGH_PRIORITY_TYPES -> NotificationPriority.HIGH
                safe == "critical" -> NotificationPriority.CRITICAL
                else -> NotificationPriority.NORMAL
            }
        }

        fun getIconForType(type: String?): String =
            TYPE_ICONS[type ?: "general"] ?: "📩"

        fun getSubtitleForType(type: String?, data: Map<String, String>): String {
            return when (type ?: "general") {
                "payment_success" -> data["plan"]?.let { "Plan: $it" }.orEmpty()
                "payment_failed" -> data["reason"]?.let { "Reason: $it" }.orEmpty()
                "exam_result" -> data["subject"]?.let { "Subject: $it" }.orEmpty()
                "challenge_invite" -> data["challengeCode"]?.let { "Code: $it" }.orEmpty()
                "note_shared" -> data["noteTitle"]?.let { "Note: $it" }.orEmpty()
                "admin_broadcast" -> "Admin Announcement"
                else -> ""
            }
        }

        /**
         * Strips HTML tags/entities and truncates to [SNIPPET_MAX] characters
         * for collapsed notification cards (`notifications.js#makeSnippet`).
         */
        fun makeSnippet(body: String?): String {
            if (body.isNullOrBlank()) return ""
            var text = body
            if (text.trimStart().startsWith("<")) {
                text = text
                    .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("</(p|li|div|h[1-6])>", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("<[^>]+>"), "")
                    .replace("&nbsp;", " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replace(Regex("\\s+"), " ")
                    .trim()
            } else {
                text = text.replace(Regex("\\s+"), " ").trim()
            }

            return if (text.length <= SNIPPET_MAX) {
                text
            } else {
                text.take(SNIPPET_MAX).trimEnd() + "…"
            }
        }
    }

    // ========================================================================
    // DOMAIN & UI STATE MODELS
    // ========================================================================

    enum class NotificationPriority(val rank: Int) {
        CRITICAL(0),
        HIGH(1),
        NORMAL(2),
        LOW(3),
        SILENT(4)
    }

    enum class NotificationFilter {
        ALL,
        UNREAD,
        PINNED,
        ARCHIVED,
        IMPORTANT
    }

    enum class NotificationSort {
        NEWEST,
        OLDEST,
        PRIORITY
    }

    data class NotificationMedia(
        val type: String, // "image" | "video"
        val url: String,
        val alt: String = ""
    )

    data class NotificationProgress(
        val value: Int,
        val max: Int = 100
    )

    data class NotificationItem(
        val id: String,
        val title: String,
        val body: String,
        val snippet: String,
        val timestamp: Long,
        val read: Boolean,
        val category: String,
        val data: Map<String, String>,
        val senderId: String?,
        val pinned: Boolean,
        val archived: Boolean,
        val important: Boolean,
        val priority: NotificationPriority,
        val icon: String,
        val subtitle: String,
        val media: NotificationMedia?,
        val progress: NotificationProgress?,
        val userId: String?
    )

    data class NotificationSection(
        val label: String,
        val items: List<NotificationItem>
    )

    data class NotificationStats(
        val unread: Int = 0,
        val read: Int = 0,
        val pinned: Int = 0,
        val archived: Int = 0,
        val today: Int = 0
    )

    data class NotificationsUiState(
        val isLoading: Boolean = false,
        val hasLoadedOnce: Boolean = false,
        val errorMessage: String? = null,
        val allItems: List<NotificationItem> = emptyList(),
        val filteredItems: List<NotificationItem> = emptyList(),
        val sections: List<NotificationSection> = emptyList(),
        val filter: NotificationFilter = NotificationFilter.ALL,
        val sort: NotificationSort = NotificationSort.NEWEST,
        val searchQuery: String = "",
        val stats: NotificationStats = NotificationStats(),
        val unreadCount: Int = 0,
        val pushEnabled: Boolean = true,
        val expandedIds: Set<String> = emptySet()
    )

    sealed interface NotificationActionOutcome {
        data class CustomExecuted(val action: String) : NotificationActionOutcome
        data class BackendSuccess(val apiName: String, val message: String = "Action completed") : NotificationActionOutcome
        data class BackendError(val message: String) : NotificationActionOutcome
        data class Navigate(val route: AppRoute) : NotificationActionOutcome
        data class InfoToast(val message: String) : NotificationActionOutcome
    }

    data class PushToggleOutcome(
        val success: Boolean,
        val enabled: Boolean,
        val message: String
    )

    @Serializable
    private data class PendingReadEntry(
        val id: String,
        val at: Long
    )

    // ========================================================================
    // INTERNAL STATE & COROUTINES
    // ========================================================================

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()

    private val _uiState = MutableStateFlow(
        NotificationsUiState(pushEnabled = isPushEnabled())
    )
    val uiState: StateFlow<NotificationsUiState> = _uiState.asStateFlow()

    private val _unreadCount = MutableStateFlow(0)
    val unreadCount: StateFlow<Int> = _unreadCount.asStateFlow()

    // Extensible custom action registry (`notifications.js#registerAction`)
    private val customActionHandlers =
        ConcurrentHashMap<String, suspend (NotificationItem?, Map<String, String>) -> Unit>()

    // Hook wired to `NotificationHelper` (Batch 8) for high/critical foreground arrivals
    var onHighPriorityAlert: ((NotificationItem) -> Unit)? = null

    private var pollingJob: Job? = null
    private var connectivityObserverJob: Job? = null
    private var initialized = false

    // ========================================================================
    // INITIALIZATION & CONNECTIVITY DRAIN
    // ========================================================================

    fun init() {
        if (initialized) return
        initialized = true

        _uiState.update { it.copy(pushEnabled = isPushEnabled()) }

        // Automatically drain offline read receipts when device regains internet
        connectivityObserverJob = scope.launch {
            networkMonitor.isOnlineFlow
                .distinctUntilChanged()
                .collectLatest { online ->
                    if (online) {
                        drainReadQueue()
                    }
                }
        }
    }

    fun registerAction(
        name: String,
        handler: suspend (NotificationItem?, Map<String, String>) -> Unit
    ) {
        if (name.isNotBlank()) {
            customActionHandlers[name] = handler
        }
    }

    // ========================================================================
    // COOLDOWN TIMER MANAGEMENT
    // ========================================================================

    private fun getLastNotificationFetch(): Long =
        appPreferences.getLong(PREF_NOTIFICATION_TIMER, 0L)

    private fun setLastNotificationFetch(ts: Long) {
        appPreferences.setLong(PREF_NOTIFICATION_TIMER, ts)
    }

    fun isNotificationFetchAllowed(): Boolean {
        val last = getLastNotificationFetch()
        return (System.currentTimeMillis() - last) > NOTIFICATION_COOLDOWN_MS
    }

    // ========================================================================
    // LOAD NOTIFICATIONS (LOCAL CACHE FIRST -> CONVEX BACKEND)
    // ========================================================================

    suspend fun loadNotifications(force: Boolean = false) = withContext(Dispatchers.IO) {
        val userId = accountRepository.getCurrentUserId()
        if (userId.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    hasLoadedOnce = true,
                    errorMessage = null,
                    allItems = emptyList(),
                    filteredItems = emptyList(),
                    sections = emptyList(),
                    stats = NotificationStats(),
                    unreadCount = 0
                )
            }
            _unreadCount.value = 0
            return@withContext
        }

        _uiState.update { it.copy(isLoading = true, errorMessage = null) }

        try {
            // 1. Load immediately from encrypted Room cache
            val cachedEntities = notificationDao.getNotificationsForUser(userId, DEFAULT_PAGE_LIMIT)
            if (cachedEntities.isNotEmpty()) {
                val mappedLocal = cachedEntities.map { it.toDomain() }
                publishNotifications(mappedLocal, isLoading = false, hasLoadedOnce = true)
            }

            // 2. Fetch from Convex backend if online and cooldown allows (or forced)
            if (networkMonitor.isOnline() && (force || isNotificationFetchAllowed())) {
                val token = accountRepository.getAccessToken()
                if (!token.isNullOrBlank()) {
                    val existingById = cachedEntities.associateBy { it.id }
                    val pendingReadIds = getPendingReads().map { it.id }.toSet()

                    val response = convexClient.action(
                        functionPath = "notifications/queries:getNotifications",
                        args = mapOf(
                            "token" to token,
                            "limit" to DEFAULT_PAGE_LIMIT
                        )
                    )

                    val notificationsArray = extractNotificationsArray(response)
                    if (notificationsArray != null) {
                        val entitiesToUpsert = notificationsArray.mapNotNull { element ->
                            parseBackendEntity(
                                element = element,
                                fallbackUserId = userId,
                                existing = existingById,
                                pendingReadIds = pendingReadIds
                            )
                        }
                        if (entitiesToUpsert.isNotEmpty()) {
                            notificationDao.upsertAll(entitiesToUpsert)
                        }

                        val refreshed = notificationDao
                            .getNotificationsForUser(userId, DEFAULT_PAGE_LIMIT)
                            .map { it.toDomain() }

                        publishNotifications(refreshed, isLoading = false, hasLoadedOnce = true)
                        setLastNotificationFetch(System.currentTimeMillis())
                    }
                }
            } else if (!force) {
                Log.d(TAG, "Cooldown active – using cached notifications.")
            }

            _uiState.update { it.copy(isLoading = false, hasLoadedOnce = true) }
        } catch (e: Exception) {
            Log.e(TAG, "Load error", e)
            _uiState.update {
                it.copy(
                    isLoading = false,
                    hasLoadedOnce = true,
                    errorMessage = if (it.allItems.isEmpty()) {
                        e.message ?: "Unable to load notifications"
                    } else {
                        null
                    }
                )
            }
        }
    }

    // ========================================================================
    // FOREGROUND POLLING (EVERY 30 SECONDS, RESPECTING COOLDOWN)
    // ========================================================================

    fun startPolling() {
        stopPolling()

        val userId = accountRepository.getCurrentUserId()
        val token = accountRepository.getAccessToken()
        if (userId.isNullOrBlank() || token.isNullOrBlank() || !networkMonitor.isOnline()) {
            Log.d(TAG, "Not starting polling: offline or unauthenticated")
            return
        }

        Log.i(TAG, "Starting foreground polling (${POLL_INTERVAL_MS}ms interval)")

        pollingJob = scope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)

                val currentUserId = accountRepository.getCurrentUserId()
                val currentToken = accountRepository.getAccessToken()
                if (currentUserId.isNullOrBlank() ||
                    currentToken.isNullOrBlank() ||
                    !networkMonitor.isOnline()
                ) {
                    stopPolling()
                    break
                }

                if (!isNotificationFetchAllowed()) continue

                try {
                    val lastTimestamp = _uiState.value.allItems.maxOfOrNull { it.timestamp } ?: 0L
                    val response = convexClient.action(
                        functionPath = "notifications/queries:getNotificationsSince",
                        args = mapOf(
                            "token" to currentToken,
                            "since" to lastTimestamp,
                            "limit" to POLL_PAGE_LIMIT
                        )
                    )

                    val array = extractNotificationsArray(response)
                    if (array != null && array.isNotEmpty()) {
                        val existingById = notificationDao
                            .getNotificationsForUser(currentUserId, DEFAULT_PAGE_LIMIT)
                            .associateBy { it.id }
                        val pendingReadIds = getPendingReads().map { it.id }.toSet()

                        val newEntities = array.mapNotNull { el ->
                            parseBackendEntity(el, currentUserId, existingById, pendingReadIds)
                        }

                        if (newEntities.isNotEmpty()) {
                            handleNewNotifications(currentUserId, newEntities)
                            setLastNotificationFetch(System.currentTimeMillis())
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Polling tick failed: ${e.message}")
                }
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    private suspend fun handleNewNotifications(
        userId: String,
        newEntities: List<NotificationEntity>
    ) {
        notificationDao.upsertAll(newEntities)
        val updatedList = notificationDao
            .getNotificationsForUser(userId, DEFAULT_PAGE_LIMIT)
            .map { it.toDomain() }
        publishNotifications(updatedList, isLoading = false, hasLoadedOnce = true)

        val newDomainItems = newEntities.map { it.toDomain() }
        val latest = newDomainItems.lastOrNull()

        // Trigger high/critical alert hook if user has notifications enabled
        if (latest != null &&
            appPreferences.getBoolean("notifications", true) &&
            (latest.priority == NotificationPriority.CRITICAL || latest.priority == NotificationPriority.HIGH)
        ) {
            onHighPriorityAlert?.invoke(latest)
        }

        appEventBus.emit(AppEvent.NewNotifications(count = newDomainItems.size))
    }

    // ========================================================================
    // INGESTION FROM FCM PUSH (`MedvixMessagingService`)
    // ========================================================================

    suspend fun ingestPushNotification(
        id: String,
        title: String,
        body: String,
        type: String = "general",
        data: Map<String, String> = emptyMap(),
        timestamp: Long = System.currentTimeMillis()
    ) = withContext(Dispatchers.IO) {
        val userId = accountRepository.getCurrentUserId() ?: return@withContext
        val entity = NotificationEntity(
            id = id,
            userId = userId,
            title = title.ifBlank { "Notification" },
            body = body,
            timestamp = timestamp,
            read = false,
            category = type,
            dataJson = json.encodeToString(data),
            senderId = data["senderId"],
            pinned = false,
            archived = false,
            important = data["important"].equals("true", ignoreCase = true),
            mediaJson = null,
            progressJson = null
        )
        notificationDao.upsert(entity)
        val updated = notificationDao
            .getNotificationsForUser(userId, DEFAULT_PAGE_LIMIT)
            .map { it.toDomain() }
        publishNotifications(updated, isLoading = false, hasLoadedOnce = true)
    }

    // ========================================================================
    // PUSH OPT-IN STATE (`isPushEnabled`, `setPushEnabled`, `togglePush`, `syncFcmToken`)
    // ========================================================================

    fun isPushEnabled(): Boolean =
        appPreferences.getBoolean(PREF_PUSH_ENABLED, true)

    private fun setPushEnabledLocal(enabled: Boolean) {
        appPreferences.setBoolean(PREF_PUSH_ENABLED, enabled)
        _uiState.update { it.copy(pushEnabled = enabled) }
    }

    /**
     * Syncs a newly issued FCM token to Convex when push is enabled on this device.
     */
    suspend fun syncFcmToken(fcmToken: String): Boolean = withContext(Dispatchers.IO) {
        if (fcmToken.isBlank()) return@withContext false
        appPreferences.setString(PREF_FCM_TOKEN, fcmToken)

        if (!isPushEnabled() || !networkMonitor.isOnline()) return@withContext false
        val authToken = accountRepository.getAccessToken() ?: return@withContext false
        val deviceId = deviceIntegrity.getDeviceId(deviceIntegrity.appContext)

        return@withContext try {
            val res = convexClient.action(
                functionPath = "push/mutations:registerDevice",
                args = mapOf(
                    "token" to authToken,
                    "fcmToken" to fcmToken,
                    "deviceId" to deviceId,
                    "platform" to "android"
                )
            )
            extractSuccessFlag(res)
        } catch (e: Exception) {
            Log.w(TAG, "syncFcmToken failed: ${e.message}")
            false
        }
    }

    /**
     * Enables or disables push notifications for this device on Convex
     * (`push/mutations:registerDevice` vs `push/mutations:deactivateDevice`).
     */
    suspend fun setPushEnabled(enabled: Boolean): PushToggleOutcome = withContext(Dispatchers.IO) {
        if (!networkMonitor.isOnline()) {
            return@withContext PushToggleOutcome(
                success = false,
                enabled = isPushEnabled(),
                message = "You need to be online to change push settings"
            )
        }

        val token = accountRepository.getAccessToken()
        if (token.isNullOrBlank()) {
            return@withContext PushToggleOutcome(
                success = false,
                enabled = isPushEnabled(),
                message = "Please log in to change push settings"
            )
        }

        try {
            val deviceId = deviceIntegrity.getDeviceId(deviceIntegrity.appContext)

            if (enabled) {
                val fcmToken = appPreferences.getString(PREF_FCM_TOKEN, "").orEmpty()
                if (fcmToken.isBlank()) {
                    return@withContext PushToggleOutcome(
                        success = false,
                        enabled = false,
                        message = "Push token not ready on this device. Please try again shortly."
                    )
                }

                val result = convexClient.action(
                    functionPath = "push/mutations:registerDevice",
                    args = mapOf(
                        "token" to token,
                        "fcmToken" to fcmToken,
                        "deviceId" to deviceId,
                        "platform" to "android"
                    )
                )
                if (!extractSuccessFlag(result)) {
                    val msg = extractMessage(result) ?: "Could not enable push"
                    return@withContext PushToggleOutcome(success = false, enabled = false, message = msg)
                }
            } else {
                val result = convexClient.action(
                    functionPath = "push/mutations:deactivateDevice",
                    args = mapOf(
                        "token" to token,
                        "deviceId" to deviceId
                    )
                )
                if (!extractSuccessFlag(result)) {
                    val msg = extractMessage(result) ?: "Could not disable push"
                    return@withContext PushToggleOutcome(success = false, enabled = true, message = msg)
                }
            }

            setPushEnabledLocal(enabled)
            PushToggleOutcome(
                success = true,
                enabled = enabled,
                message = if (enabled) "Push notifications enabled" else "Push notifications disabled"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Push toggle failed", e)
            PushToggleOutcome(
                success = false,
                enabled = isPushEnabled(),
                message = "Could not update push setting"
            )
        }
    }

    suspend fun togglePush(): PushToggleOutcome =
        setPushEnabled(!isPushEnabled())

    // ========================================================================
    // OFFLINE READ RECEIPT QUEUE (`_queueRead`, `drainReadQueue`)
    // ========================================================================

    private fun getPendingReads(): List<PendingReadEntry> {
        val raw = appPreferences.getString(PREF_PENDING_READS, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<PendingReadEntry>>(raw)
        }.getOrDefault(emptyList())
    }

    private fun savePendingReads(entries: List<PendingReadEntry>) {
        if (entries.isEmpty()) {
            appPreferences.remove(PREF_PENDING_READS)
        } else {
            appPreferences.setString(PREF_PENDING_READS, json.encodeToString(entries))
        }
    }

    private fun queueRead(id: String) {
        val current = getPendingReads().toMutableList()
        if (current.none { it.id == id }) {
            current.add(PendingReadEntry(id = id, at = System.currentTimeMillis()))
            savePendingReads(current)
        }
    }

    /**
     * Drains queued offline read receipts to Convex. Guarded by [drainMutex]
     * so concurrent connectivity events never double-send receipts.
     */
    suspend fun drainReadQueue(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        drainMutex.withLock {
            if (!networkMonitor.isOnline()) return@withLock (0 to 0)
            val pending = getPendingReads()
            if (pending.isEmpty()) return@withLock (0 to 0)

            val token = accountRepository.getAccessToken()
            if (token.isNullOrBlank()) return@withLock (0 to 0)

            val stillFailed = mutableListOf<PendingReadEntry>()
            var sent = 0

            for (entry in pending) {
                try {
                    val result = convexClient.action(
                        functionPath = "notifications/mutations:markNotificationRead",
                        args = mapOf(
                            "token" to token,
                            "notificationId" to entry.id
                        )
                    )
                    if (extractSuccessFlag(result)) {
                        sent++
                    } else {
                        stillFailed.add(entry)
                    }
                } catch (_: Exception) {
                    stillFailed.add(entry)
                }
            }

            savePendingReads(stillFailed)
            if (sent > 0) {
                Log.i(TAG, "Drained $sent pending read receipt(s)")
            }
            (sent to stillFailed.size)
        }
    }

    // ========================================================================
    // CRUD OPERATIONS (`markRead`, `markAllRead`, `togglePin`, `toggleArchive`, `delete`)
    // ========================================================================

    suspend fun markRead(id: String) = withContext(Dispatchers.IO) {
        val existing = _uiState.value.allItems.find { it.id == id } ?: return@withContext
        if (existing.read) return@withContext // Idempotent

        // 1. Update local Room DB immediately
        notificationDao.markRead(id)
        refreshFromLocalCache()

        // 2. Sync to Convex backend (or queue offline)
        if (networkMonitor.isOnline()) {
            val token = accountRepository.getAccessToken()
            if (!token.isNullOrBlank()) {
                try {
                    val result = convexClient.action(
                        functionPath = "notifications/mutations:markNotificationRead",
                        args = mapOf(
                            "token" to token,
                            "notificationId" to id
                        )
                    )
                    if (!extractSuccessFlag(result)) {
                        queueRead(id)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Mark read network error — queueing: ${e.message}")
                    queueRead(id)
                }
            }
        } else {
            queueRead(id)
        }
    }

    suspend fun markAllRead() = withContext(Dispatchers.IO) {
        val userId = accountRepository.getCurrentUserId() ?: return@withContext

        notificationDao.markAllReadForUser(userId)
        savePendingReads(emptyList())
        refreshFromLocalCache()

        try {
            val token = accountRepository.getAccessToken()
            if (!token.isNullOrBlank() && networkMonitor.isOnline()) {
                convexClient.action(
                    functionPath = "notifications/mutations:markAllNotificationsRead",
                    args = mapOf("token" to token)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Mark all read network error: ${e.message}")
        }
    }

    suspend fun togglePin(id: String) = withContext(Dispatchers.IO) {
        val current = _uiState.value.allItems.find { it.id == id } ?: return@withContext
        notificationDao.setPinned(id, !current.pinned)
        refreshFromLocalCache()
    }

    suspend fun toggleArchive(id: String) = withContext(Dispatchers.IO) {
        val current = _uiState.value.allItems.find { it.id == id } ?: return@withContext
        notificationDao.setArchived(id, !current.archived)
        refreshFromLocalCache()
    }

    suspend fun deleteNotification(id: String) = withContext(Dispatchers.IO) {
        notificationDao.deleteById(id)
        _uiState.update { it.copy(expandedIds = it.expandedIds - id) }
        refreshFromLocalCache()
    }

    /**
     * Expands/collapses a card in Compose UI; expanding an unread card
     * automatically marks it read on first expansion (`notifications.js` parity).
     */
    suspend fun toggleExpanded(id: String) {
        val currentlyExpanded = id in _uiState.value.expandedIds
        if (!currentlyExpanded) {
            _uiState.update { it.copy(expandedIds = it.expandedIds + id) }
            val notif = _uiState.value.allItems.find { it.id == id }
            if (notif != null && !notif.read) {
                markRead(id)
            }
        } else {
            _uiState.update { it.copy(expandedIds = it.expandedIds - id) }
        }
    }

    // ========================================================================
    // DYNAMIC ACTION PROCESSOR (`notifications.js#processAction` & `callBackendAction`)
    // ========================================================================

    suspend fun processAction(
        action: String,
        data: Map<String, String>,
        notif: NotificationItem?
    ): NotificationActionOutcome {
        // 1. Registered custom handler
        val custom = customActionHandlers[action]
        if (custom != null) {
            custom.invoke(notif, data)
            if (notif != null && !notif.read) markRead(notif.id)
            return NotificationActionOutcome.CustomExecuted(action)
        }

        // 2. Convex backend action (`data["api"]` or `action.startsWith("api:")`)
        val apiName = data["api"] ?: action.takeIf { it.startsWith("api:") }?.removePrefix("api:")
        if (!apiName.isNullOrBlank()) {
            val token = accountRepository.getAccessToken()
            if (token.isNullOrBlank()) {
                return NotificationActionOutcome.BackendError("Not authenticated")
            }

            val payload = LinkedHashMap<String, Any>().apply {
                put("token", token)
                for ((k, v) in data) {
                    if (k != "action" && k != "api") put(k, v)
                }
            }

            return try {
                convexClient.action(functionPath = apiName, args = payload)
                if (notif != null && !notif.read) markRead(notif.id)
                if (notif != null && data.containsKey("dismiss")) {
                    deleteNotification(notif.id)
                }
                NotificationActionOutcome.BackendSuccess(apiName)
            } catch (e: Exception) {
                Log.e(TAG, "Backend action failed ($apiName)", e)
                NotificationActionOutcome.BackendError(e.message ?: "Action failed")
            }
        }

        // 3. Navigation route (`data["route"]`)
        val targetRouteStr = data["route"]
        if (!targetRouteStr.isNullOrBlank()) {
            val extraParams = data.filterKeys { it != "route" && it != "api" && it != "action" }
            val appRoute = AppRoutes.fromRouteString(
                raw = targetRouteStr,
                extraParams = extraParams,
                isAuthenticated = !accountRepository.getCurrentUserId().isNullOrBlank()
            )
            if (notif != null && !notif.read) markRead(notif.id)
            return NotificationActionOutcome.Navigate(appRoute)
        }

        // 4. Fallback
        return NotificationActionOutcome.InfoToast("Action: $action")
    }

    // ========================================================================
    // FILTERS, SEARCH, SORTING, GROUPING & STATS
    // ========================================================================

    fun setFilter(filter: NotificationFilter) {
        _uiState.update { state ->
            recomputeDerivedState(state.copy(filter = filter))
        }
    }

    fun setSort(sort: NotificationSort) {
        _uiState.update { state ->
            recomputeDerivedState(state.copy(sort = sort))
        }
    }

    fun setSearch(query: String) {
        _uiState.update { state ->
            recomputeDerivedState(state.copy(searchQuery = query))
        }
    }

    fun resetFilters() {
        _uiState.update { state ->
            recomputeDerivedState(
                state.copy(
                    filter = NotificationFilter.ALL,
                    searchQuery = ""
                )
            )
        }
    }

    fun clearOnLogout() {
        stopPolling()
        appPreferences.remove(PREF_PUSH_ENABLED)
        appPreferences.remove(PREF_PENDING_READS)
        appPreferences.remove(PREF_NOTIFICATION_TIMER)
        _unreadCount.value = 0
        _uiState.value = NotificationsUiState(pushEnabled = true)
    }

    private suspend fun refreshFromLocalCache() {
        val userId = accountRepository.getCurrentUserId() ?: return
        val items = notificationDao
            .getNotificationsForUser(userId, DEFAULT_PAGE_LIMIT)
            .map { it.toDomain() }
        publishNotifications(
            items = items,
            isLoading = _uiState.value.isLoading,
            hasLoadedOnce = true
        )
    }

    private fun publishNotifications(
        items: List<NotificationItem>,
        isLoading: Boolean,
        hasLoadedOnce: Boolean
    ) {
        val unread = items.count { !it.read }
        _unreadCount.value = unread
        _uiState.update { prev ->
            recomputeDerivedState(
                prev.copy(
                    isLoading = isLoading,
                    hasLoadedOnce = hasLoadedOnce,
                    allItems = items,
                    unreadCount = unread,
                    stats = computeStats(items)
                )
            )
        }
    }

    private fun recomputeDerivedState(state: NotificationsUiState): NotificationsUiState {
        var list = state.allItems

        // 1. Tab filter
        list = when (state.filter) {
            NotificationFilter.ALL -> list
            NotificationFilter.UNREAD -> list.filter { !it.read }
            NotificationFilter.PINNED -> list.filter { it.pinned }
            NotificationFilter.ARCHIVED -> list.filter { it.archived }
            NotificationFilter.IMPORTANT -> list.filter { it.important }
        }

        // 2. Search query across title, body, subtitle
        val q = state.searchQuery.trim().lowercase(Locale.US)
        if (q.isNotEmpty()) {
            list = list.filter { item ->
                item.title.lowercase(Locale.US).contains(q) ||
                    item.body.lowercase(Locale.US).contains(q) ||
                    item.subtitle.lowercase(Locale.US).contains(q)
            }
        }

        // 3. Sort mode + pinned-always-first secondary comparator
        val baseComparator: Comparator<NotificationItem> = when (state.sort) {
            NotificationSort.NEWEST -> compareByDescending { it.timestamp }
            NotificationSort.OLDEST -> compareBy { it.timestamp }
            NotificationSort.PRIORITY -> compareBy { it.priority.rank }
        }
        val finalComparator = compareByDescending<NotificationItem> { it.pinned }
            .then(baseComparator)

        val sorted = list.sortedWith(finalComparator)
        val grouped = groupNotificationsByDate(sorted)

        return state.copy(
            filteredItems = sorted,
            sections = grouped
        )
    }

    private fun groupNotificationsByDate(items: List<NotificationItem>): List<NotificationSection> {
        if (items.isEmpty()) return emptyList()

        val nowCal = Calendar.getInstance()
        val currentYear = nowCal.get(Calendar.YEAR)
        val todayDay = nowCal.get(Calendar.DAY_OF_YEAR)

        val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val yesterdayYear = yesterdayCal.get(Calendar.YEAR)
        val yesterdayDay = yesterdayCal.get(Calendar.DAY_OF_YEAR)

        val sameYearFmt = SimpleDateFormat("MMMM d", Locale.US)
        val otherYearFmt = SimpleDateFormat("MMMM d, yyyy", Locale.US)

        val grouped = LinkedHashMap<String, MutableList<NotificationItem>>()
        val itemCal = Calendar.getInstance()

        for (item in items) {
            itemCal.timeInMillis = item.timestamp
            val y = itemCal.get(Calendar.YEAR)
            val d = itemCal.get(Calendar.DAY_OF_YEAR)

            val label = when {
                y == currentYear && d == todayDay -> "Today"
                y == yesterdayYear && d == yesterdayDay -> "Yesterday"
                y == currentYear -> sameYearFmt.format(Date(item.timestamp))
                else -> otherYearFmt.format(Date(item.timestamp))
            }

            grouped.getOrPut(label) { mutableListOf() }.add(item)
        }

        return grouped.map { (label, list) -> NotificationSection(label = label, items = list) }
    }

    private fun computeStats(items: List<NotificationItem>): NotificationStats {
        val nowCal = Calendar.getInstance()
        val currentYear = nowCal.get(Calendar.YEAR)
        val todayDay = nowCal.get(Calendar.DAY_OF_YEAR)
        val itemCal = Calendar.getInstance()

        var unread = 0
        var read = 0
        var pinned = 0
        var archived = 0
        var today = 0

        for (n in items) {
            if (!n.read) unread++
            if (n.read && !n.archived) read++
            if (n.pinned) pinned++
            if (n.archived) archived++

            itemCal.timeInMillis = n.timestamp
            if (itemCal.get(Calendar.YEAR) == currentYear &&
                itemCal.get(Calendar.DAY_OF_YEAR) == todayDay
            ) {
                today++
            }
        }

        return NotificationStats(
            unread = unread,
            read = read,
            pinned = pinned,
            archived = archived,
            today = today
        )
    }

    // ========================================================================
    // JSON / ENTITY MAPPING HELPERS
    // ========================================================================

    private fun extractNotificationsArray(root: JsonElement?): JsonArray? {
        val obj = root as? JsonObject ?: return null
        val dataObj = obj["data"] as? JsonObject ?: obj
        return (dataObj["notifications"] as? JsonArray)
            ?: (obj["notifications"] as? JsonArray)
    }

    private fun extractSuccessFlag(root: JsonElement?): Boolean {
        val obj = root as? JsonObject ?: return true
        val prim = obj["success"] as? JsonPrimitive ?: return true
        return prim.booleanOrNull ?: true
    }

    private fun extractMessage(root: JsonElement?): String? {
        val obj = root as? JsonObject ?: return null
        return (obj["message"] as? JsonPrimitive)?.contentOrNull
    }

    private fun parseBackendEntity(
        element: JsonElement,
        fallbackUserId: String,
        existing: Map<String, NotificationEntity>,
        pendingReadIds: Set<String>
    ): NotificationEntity? {
        val obj = element as? JsonObject ?: return null
        val id = obj["_id"]?.jsonPrimitive?.contentOrNull
            ?: obj["id"]?.jsonPrimitive?.contentOrNull
            ?: return null

        val local = existing[id]
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "general"
        val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: "Notification"
        val body = obj["message"]?.jsonPrimitive?.contentOrNull
            ?: obj["body"]?.jsonPrimitive?.contentOrNull
            ?: ""
        val timestamp = obj["createdAt"]?.jsonPrimitive?.longOrNull
            ?: obj["timestamp"]?.jsonPrimitive?.longOrNull
            ?: System.currentTimeMillis()

        val remoteRead = obj["read"]?.jsonPrimitive?.booleanOrNull ?: false
        val mergedRead = remoteRead || (local?.read == true) || (id in pendingReadIds)

        val dataElement = obj["data"]
        val dataJson = dataElement?.toString()
        val mediaJson = obj["media"]?.toString()
        val progressJson = obj["progress"]?.toString()

        return NotificationEntity(
            id = id,
            userId = obj["userId"]?.jsonPrimitive?.contentOrNull ?: fallbackUserId,
            title = title,
            body = body,
            timestamp = timestamp,
            read = mergedRead,
            category = type,
            dataJson = dataJson,
            senderId = obj["senderId"]?.jsonPrimitive?.contentOrNull,
            pinned = local?.pinned ?: (obj["pinned"]?.jsonPrimitive?.booleanOrNull ?: false),
            archived = local?.archived ?: (obj["archived"]?.jsonPrimitive?.booleanOrNull ?: false),
            important = obj["important"]?.jsonPrimitive?.booleanOrNull ?: false,
            mediaJson = mediaJson,
            progressJson = progressJson
        )
    }

    private fun NotificationEntity.toDomain(): NotificationItem {
        val dataMap = parseFlatStringMap(dataJson)
        val media = parseMedia(mediaJson)
        val progress = parseProgress(progressJson)

        return NotificationItem(
            id = id,
            title = title,
            body = body,
            snippet = makeSnippet(body),
            timestamp = timestamp,
            read = read,
            category = category,
            data = dataMap,
            senderId = senderId,
            pinned = pinned,
            archived = archived,
            important = important,
            priority = getPriority(category),
            icon = getIconForType(category),
            subtitle = getSubtitleForType(category, dataMap),
            media = media,
            progress = progress,
            userId = userId
        )
    }

    private fun parseFlatStringMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            obj.mapValues { (_, v) ->
                (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
            }
        }.getOrDefault(emptyMap())
    }

    private fun parseMedia(raw: String?): NotificationMedia? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: return null
            val alt = obj["alt"]?.jsonPrimitive?.contentOrNull.orEmpty()
            NotificationMedia(type = type, url = url, alt = alt)
        }.getOrNull()
    }

    private fun parseProgress(raw: String?): NotificationProgress? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val value = obj["value"]?.jsonPrimitive?.intOrNull ?: return null
            val max = obj["max"]?.jsonPrimitive?.intOrNull ?: 100
            NotificationProgress(value = value, max = max)
        }.getOrNull()
    }
}