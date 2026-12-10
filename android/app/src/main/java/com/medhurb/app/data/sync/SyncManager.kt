package com.medhurb.app.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.medhurb.app.data.local.MedVixDatabase
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.ExamEntity
import com.medhurb.app.data.local.entity.NoteEntity
import com.medhurb.app.data.local.entity.PublicAssetVersionEntity
import com.medhurb.app.data.local.entity.SyncQueueEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Native Kotlin synchronization engine replacing scripts/sync.js, scripts/offline.js,
 * and scripts/public-assets.js.
 *
 * Manages:
 *  1. Real-time ConnectivityManager network state + automatic offline queue draining
 *  2. Convex HTTP RPC (/api/query, /api/mutation, /api/action) with 1-shot token refresh retry
 *  3. Incremental push (exams, notes), FIFO offline queue (max 3 attempts), and conflict-guarded pull
 *  4. 24h versioned public assets sync ("user-manual", "resources-update", "topics") with R2 streaming
 */
class SyncManager private constructor(
    context: Context,
    private val convexUrl: String,
    private val tokenProvider: AuthTokenProvider
) {

    /**
     * Bridge interface implemented by AuthManager (Batch 1) so SyncManager can read
     * the active session token, trigger a single refresh on expiry, and notify on logout.
     */
    interface AuthTokenProvider {
        suspend fun getAccessToken(): String?
        suspend fun refreshSession(): String?
        suspend fun onSessionExpired()
    }

    sealed class SyncEvent {
        data object SyncStarted : SyncEvent()
        data class SyncCompleted(
            val pushedExams: Int,
            val pushedNotes: Int,
            val drainedQueueItems: Int,
            val pulledExams: Int,
            val pulledNotes: Int
        ) : SyncEvent()
        data class SyncFailed(val reason: String) : SyncEvent()
        data object SessionExpired : SyncEvent()
        data class PublicAssetsUpdated(val updatedKeys: List<String>) : SyncEvent()
    }

    enum class ConvexEndpointType(val pathSegment: String) {
        QUERY("query"),
        MUTATION("mutation"),
        ACTION("action")
    }

    private class ConvexRpcException(
        val functionPath: String,
        override val message: String
    ) : Exception(message)

    companion object {
        private const val PREFS_NAME = "medvix_sync_prefs"
        private const val KEY_LAST_FULL_SYNC = "last_full_sync_ms"
        private const val KEY_LAST_PUSH_EXAMS = "last_push_exams_ms"
        private const val KEY_LAST_PUBLIC_ASSETS_SYNC = "last_public_assets_sync_ms"

        const val SYNC_COOLDOWN_MS = 24L * 60L * 60L * 1000L
        const val PUBLIC_ASSET_COOLDOWN_MS = 24L * 60L * 60L * 1000L
        private const val NETWORK_FLAP_COOLDOWN_MS = 10_000L
        private const val MAX_QUEUE_ATTEMPTS = 3

        private val TRACKED_PUBLIC_ASSETS = listOf(
            "user-manual",
            "resources-update",
            "topics"
        )

        private val TOKEN_ERROR_SIGNATURES = listOf(
            "invalid_token",
            "session_expired",
            "verify authentication token",
            "unauthorized",
            "jwt expired",
            "tokenexpirederror",
            "token expired",
            "invalid session",
            "not authenticated",
            "authentication required"
        )

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        @Volatile
        private var INSTANCE: SyncManager? = null

        fun initialize(
            context: Context,
            convexUrl: String,
            tokenProvider: AuthTokenProvider
        ): SyncManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SyncManager(
                    context = context.applicationContext,
                    convexUrl = convexUrl.trimEnd('/'),
                    tokenProvider = tokenProvider
                ).also { INSTANCE = it }
            }
        }

        fun getInstance(): SyncManager {
            return INSTANCE ?: throw IllegalStateException(
                "SyncManager.initialize() must be called in Application.onCreate() before getInstance()"
            )
        }
    }

    private val appContext = context.applicationContext
    private val database = MedVixDatabase.getInstance(appContext)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val syncMutex = Mutex()
    private val queueMutex = Mutex()
    private val assetsMutex = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private val _isOnline = MutableStateFlow(checkCurrentConnectivity())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _events = MutableSharedFlow<SyncEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<SyncEvent> = _events.asSharedFlow()

    // In-memory parsed JSON caches for fast UI lookup (invalidated on asset update)
    @Volatile
    private var topicsJsonCache: JsonElement? = null

    @Volatile
    private var resourcesUpdateCache: JsonElement? = null

    @Volatile
    private var lastNetworkTriggerMs = 0L
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val wasOffline = !_isOnline.value
            _isOnline.value = true
            if (wasOffline) {
                triggerReconnectSync()
            }
        }

        override fun onLost(network: Network) {
            _isOnline.value = checkCurrentConnectivity()
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val wasOffline = !_isOnline.value
            _isOnline.value = hasInternet
            if (wasOffline && hasInternet) {
                triggerReconnectSync()
            }
        }
    }

    private fun triggerReconnectSync() {
        val now = System.currentTimeMillis()
        if ((now - lastNetworkTriggerMs) < NETWORK_FLAP_COOLDOWN_MS) return
        lastNetworkTriggerMs = now

        scope.launch {
            delay(2_000L) // Wait 2s for connection handshake to stabilize
            if (!_isOnline.value) return@launch
            processSyncQueue()
            syncIfNeeded(force = false)
        }
    }

    init {
        registerNetworkMonitor()
    }

    // ==================== NETWORK & LIFECYCLE ====================

    private fun checkCurrentConnectivity(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun registerNetworkMonitor() {
        if (networkCallbackRegistered) return
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
            // Fallback to activeNetwork polling if callback registration fails on restricted OEM ROMs
        }
    }

    /**
     * Starts foreground periodic checks (30m + 0..5m jitter) while app process is alive.
     * OS-guaranteed background execution when app is closed is handled by SyncWorker.
     */
    fun startPeriodicSyncLoop() {
        SyncWorker.schedulePeriodicBackgroundSync(appContext)
    }

    fun stopPeriodicSyncLoop() {
        SyncWorker.cancelAllSyncWork(appContext)
    }

    // ==================== MAIN ORCHESTRATOR (sync.js) ====================

    /**
     * Runs a full bidirectional sync if 24h cooldown has elapsed (or [force] == true).
     * Always drains the offline syncQueue first regardless of cooldown.
     */
    suspend fun syncIfNeeded(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!_isOnline.value) return@withContext false

        // Always drain pending offline mutations even inside the 24h full-sync cooldown
        val drained = processSyncQueue()

        // 1. Obey 24-hour full sync cooldown first (zero hardware/network overhead)
        val lastFullSync = prefs.getLong(KEY_LAST_FULL_SYNC, 0L)
        val now = System.currentTimeMillis()
        if (!force && (now - lastFullSync) < SYNC_COOLDOWN_MS) {
            syncPublicAssets(force = false)
            return@withContext true
        }

        // 2. Check battery, RAM, roaming, and disk floor before pulling delta payloads
        val deltaVerdict = ResourceGuard.evaluate(
            context = appContext,
            tier = ResourceGuard.WorkloadTier.STANDARD_DELTA,
            userInitiated = force
        )
        if (deltaVerdict is ResourceGuard.GuardVerdict.Deferred) {
            return@withContext true
        }

        syncMutex.withLock {
            // Double-check after acquiring lock
            val recheckedLast = prefs.getLong(KEY_LAST_FULL_SYNC, 0L)
            if (!force && (System.currentTimeMillis() - recheckedLast) < SYNC_COOLDOWN_MS) {
                return@withLock true
            }

            val currentUser = database.userDao().getCurrentUser() ?: return@withLock false
            val token = tokenProvider.getAccessToken() ?: return@withLock false

            _isSyncing.value = true
            _events.emit(SyncEvent.SyncStarted)

            try {
                // 1. Push local deltas
                val pushedExams = pushExamResults(currentUser.id, token)
                val pushedNotes = pushNotes(currentUser.id, token)

                // 2. Pull remote updates
                val pulledExams = pullExamHistory(token)
                val pulledNotes = pullNotes(currentUser.id, token)
                pullUserProfileAndMetrics(currentUser.id, token)

                prefs.edit().putLong(KEY_LAST_FULL_SYNC, System.currentTimeMillis()).apply()

                // 3. Check versioned public assets (24h cooldown)
                syncPublicAssets(force = force)

                _events.emit(
                    SyncEvent.SyncCompleted(
                        pushedExams = pushedExams,
                        pushedNotes = pushedNotes,
                        drainedQueueItems = drained,
                        pulledExams = pulledExams,
                        pulledNotes = pulledNotes
                    )
                )
                true
            } catch (e: Exception) {
                _events.emit(SyncEvent.SyncFailed(e.message ?: "Sync failed"))
                false
            } finally {
                _isSyncing.value = false
            }
        }
    }

    // ==================== PUSH: EXAMS & NOTES ====================

    private suspend fun pushExamResults(userId: String, initialToken: String): Int {
        val lastPush = prefs.getLong(KEY_LAST_PUSH_EXAMS, 0L)
        val pendingExams = database.examDao().getCompletedModifiedSince(lastPush)
        if (pendingExams.isEmpty()) return 0

        val examsPayload = buildJsonArray {
            for (exam in pendingExams) {
                val parsed = runCatching { json.parseToJsonElement(exam.rawJson).jsonObject }.getOrNull()
                add(
                    buildJsonObject {
                        put("examId", exam.examId)
                        put("subject", exam.subject)
                        put("mode", exam.mode)
                        put("date", exam.date)
                        put("completedAt", exam.completedAt)
                        put("score", exam.score)
                        put("scorePercentage", exam.scorePercentage)
                        put("correctAnswers", exam.correctAnswers)
                        put("totalQuestions", exam.totalQuestions)
                        put("timeSpent", exam.timeSpent)
                        put("averageTimePerQuestion", exam.averageTimePerQuestion)
                        parsed?.get("topicBreakdown")?.let { put("topicBreakdown", it) }
                        parsed?.get("questions")?.let { put("questions", it) }
                    }
                )
            }
        }

        withTokenRetry(initialToken) { token ->
            callConvex(
                type = ConvexEndpointType.ACTION,
                functionPath = "examResults/mutations:syncExamResults",
                args = buildJsonObject {
                    put("token", token)
                    put("userId", userId)
                    put("results", examsPayload)
                }
            )
        }

        val maxTimestamp = pendingExams.maxOf { maxOf(it.completedAt, it.updatedAt) }
        prefs.edit().putLong(KEY_LAST_PUSH_EXAMS, maxTimestamp).apply()
        return pendingExams.size
    }

    private suspend fun pushNotes(userId: String, initialToken: String): Int {
        val unsyncedNotes = database.noteDao().getUnsyncedNotes(userId)
        if (unsyncedNotes.isEmpty()) return 0

        var pushedCount = 0
        for (note in unsyncedNotes) {
            try {
                if (note.serverId.isNullOrBlank()) {
                    val response = withTokenRetry(initialToken) { token ->
                        callConvex(
                            type = ConvexEndpointType.ACTION,
                            functionPath = "notes/actions:createNote",
                            args = buildNoteArgs(note, token, includeServerId = false)
                        )
                    }
                    val obj = response as? JsonObject
                    val returnedServerId = obj?.get("serverId")?.jsonPrimitive?.contentOrNull
                        ?: obj?.get("_id")?.jsonPrimitive?.contentOrNull
                        ?: obj?.get("noteId")?.jsonPrimitive?.contentOrNull
                        ?: obj?.get("id")?.jsonPrimitive?.contentOrNull

                    database.noteDao().markSynced(
                        id = note.id,
                        serverId = returnedServerId,
                        updatedAt = System.currentTimeMillis()
                    )
                } else {
                    withTokenRetry(initialToken) { token ->
                        callConvex(
                            type = ConvexEndpointType.ACTION,
                            functionPath = "notes/actions:updateNote",
                            args = buildNoteArgs(note, token, includeServerId = true)
                        )
                    }
                    database.noteDao().markSynced(
                        id = note.id,
                        serverId = note.serverId,
                        updatedAt = System.currentTimeMillis()
                    )
                }
                pushedCount++
            } catch (_: Exception) {
                // Keep synced = 0 so the note will retry on the next sync cycle
            }
        }
        return pushedCount
    }

    private fun buildNoteArgs(
        note: NoteEntity,
        token: String,
        includeServerId: Boolean
    ): JsonObject = buildJsonObject {
        put("token", token)
        put("localId", note.id)
        if (includeServerId && !note.serverId.isNullOrBlank()) {
            put("noteId", note.serverId)
            put("serverId", note.serverId)
        }
        put("title", note.title)
        put("content", note.content)
        put("plainText", note.plainText)
        put("isProtected", note.isProtected)
        note.password?.let { put("password", it) }
        note.subject?.let { put("subject", it) }
        note.topic?.let { put("topic", it) }
        note.questionId?.let { put("questionId", it) }
        note.sharedToken?.let { put("sharedToken", it) }
        put("sharedPublic", note.sharedPublic)
        put("reviewCount", note.reviewCount)
        note.lastReviewed?.let { put("lastReviewed", it) }
        put("createdAt", note.createdAt)
        put("updatedAt", note.updatedAt)
    }

    // ==================== OFFLINE QUEUE PROCESSOR (sync.js) ====================

    /**
     * Drains pending offline actions in FIFO order (max 3 attempts per item).
     * Returns the number of items successfully processed and removed from Room.
     */
    suspend fun processSyncQueue(userInitiated: Boolean = false): Int = withContext(Dispatchers.IO) {
        if (!_isOnline.value) return@withContext 0

        val queueVerdict = ResourceGuard.evaluate(
            context = appContext,
            tier = ResourceGuard.WorkloadTier.CRITICAL_QUEUE,
            userInitiated = userInitiated
        )
        if (queueVerdict is ResourceGuard.GuardVerdict.Deferred) {
            return@withContext 0
        }

        queueMutex.withLock {
            val currentUser = database.userDao().getCurrentUser()
            val userId = currentUser?.id ?: "anonymous"
            val pendingItems = database.syncQueueDao().getPendingForUser(userId)
            if (pendingItems.isEmpty()) return@withLock 0

            val initialToken = tokenProvider.getAccessToken()
            var processedCount = 0

            for (item in pendingItems) {
                if (!_isOnline.value) break

                if (item.attempts >= MAX_QUEUE_ATTEMPTS) {
                    database.syncQueueDao().deleteById(item.id)
                    continue
                }

                try {
                    dispatchQueueItem(item, initialToken)
                    database.syncQueueDao().deleteById(item.id)
                    processedCount++
                } catch (e: Exception) {
                    val msg = e.message?.lowercase().orEmpty()
                    // Mirror sync.js: immediately drop note_delete if server confirms 404 / not found
                    if (item.type == "note_delete" &&
                        (msg.contains("not found") || msg.contains("does not exist") || msg.contains("404"))
                    ) {
                        database.syncQueueDao().deleteById(item.id)
                        processedCount++
                    } else {
                        val nextAttempt = item.attempts + 1
                        if (nextAttempt >= MAX_QUEUE_ATTEMPTS) {
                            database.syncQueueDao().deleteById(item.id)
                        } else {
                            database.syncQueueDao().incrementAttempts(item.id)
                        }
                    }
                }
            }
            processedCount
        }
    }

    private suspend fun dispatchQueueItem(item: SyncQueueEntity, initialToken: String?) {
        val payloadObj = runCatching {
            json.parseToJsonElement(item.dataJson).jsonObject
        }.getOrElse { JsonObject(emptyMap()) }

        when (item.type) {
            "note_delete" -> {
                val token = initialToken ?: throw IllegalStateException("Missing auth token for note_delete")
                withTokenRetry(token) { activeToken ->
                    callConvex(
                        type = ConvexEndpointType.ACTION,
                        functionPath = "notes/actions:deleteNote",
                        args = injectToken(payloadObj, activeToken)
                    )
                }
            }

            "exam_results" -> {
                val token = initialToken ?: throw IllegalStateException("Missing auth token for exam_results")
                withTokenRetry(token) { activeToken ->
                    callConvex(
                        type = ConvexEndpointType.ACTION,
                        functionPath = "examResults/mutations:syncExamResults",
                        args = injectToken(payloadObj, activeToken)
                    )
                }
            }

            "challenge_result" -> {
                val token = initialToken ?: throw IllegalStateException("Missing auth token for challenge_result")
                withTokenRetry(token) { activeToken ->
                    callConvex(
                        type = ConvexEndpointType.ACTION,
                        functionPath = "challenges/actions:submitResult",
                        args = injectToken(payloadObj, activeToken)
                    )
                }
            }

            "profile_update" -> {
                val token = initialToken ?: throw IllegalStateException("Missing auth token for profile_update")
                withTokenRetry(token) { activeToken ->
                    callConvex(
                        type = ConvexEndpointType.ACTION,
                        functionPath = "users/mutations:updateProfile",
                        args = injectToken(payloadObj, activeToken)
                    )
                }
            }

            "subscription" -> {
                val actionName = payloadObj["action"]?.jsonPrimitive?.contentOrNull
                val fnPath = when (actionName) {
                    "startFreeTrial" -> "subscriptions/mutations:startFreeTrial"
                    "cancelSubscription" -> "subscriptions/mutations:cancelSubscription"
                    else -> "subscriptions/mutations:purchaseSubscription"
                }
                val argsWithoutAction = JsonObject(payloadObj.filterKeys { it != "action" })
                val argsWithToken = if (!initialToken.isNullOrBlank()) {
                    injectToken(argsWithoutAction, initialToken)
                } else {
                    argsWithoutAction
                }
                callConvex(
                    type = ConvexEndpointType.MUTATION,
                    functionPath = fnPath,
                    args = argsWithToken
                )
            }

            "security_log" -> {
                val argsWithToken = if (!initialToken.isNullOrBlank()) {
                    injectToken(payloadObj, initialToken)
                } else {
                    payloadObj
                }
                callConvex(
                    type = ConvexEndpointType.ACTION,
                    functionPath = "security/actions:reportViolation",
                    args = argsWithToken
                )
            }

            else -> {
                // Unknown legacy queue item: drop cleanly
            }
        }
    }

    private fun injectToken(source: JsonObject, token: String): JsonObject {
        return buildJsonObject {
            source.forEach { (k, v) -> put(k, v) }
            put("token", token)
        }
    }

    // ==================== PULL: EXAMS, NOTES, PROFILE & ANALYTICS ====================

    private suspend fun pullExamHistory(initialToken: String): Int {
        val response = withTokenRetry(initialToken) { token ->
            callConvex(
                type = ConvexEndpointType.ACTION,
                functionPath = "examResults/actions:getExamHistory",
                args = buildJsonObject { put("token", token) }
            )
        }

        val remoteArray: JsonArray = when (response) {
            is JsonArray -> response
            is JsonObject -> response["exams"] as? JsonArray
                ?: response["results"] as? JsonArray
                ?: response["history"] as? JsonArray
                ?: return 0
            else -> return 0
        }

        val mergedExams = mutableListOf<ExamEntity>()
        for (element in remoteArray) {
            val obj = element as? JsonObject ?: continue
            val examId = obj["examId"]?.jsonPrimitive?.contentOrNull
                ?: obj["_id"]?.jsonPrimitive?.contentOrNull
                ?: continue

            val remoteCompletedAt = obj["completedAt"]?.jsonPrimitive?.longOrNull
                ?: obj["_creationTime"]?.jsonPrimitive?.longOrNull
                ?: 0L

            // Conflict guard from sync.js: preserve local exam if modified more recently
            val localExam = database.examDao().getById(examId)
            if (localExam != null && localExam.updatedAt > remoteCompletedAt) {
                continue
            }

            mergedExams.add(
                ExamEntity(
                    examId = examId,
                    isProgress = false,
                    subject = obj["subject"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    mode = obj["mode"]?.jsonPrimitive?.contentOrNull ?: "standard",
                    date = obj["date"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    completedAt = remoteCompletedAt,
                    score = obj["score"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    scorePercentage = obj["scorePercentage"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    correctAnswers = obj["correctAnswers"]?.jsonPrimitive?.intOrNull ?: 0,
                    totalQuestions = obj["totalQuestions"]?.jsonPrimitive?.intOrNull ?: 0,
                    timeSpent = obj["timeSpent"]?.jsonPrimitive?.longOrNull ?: 0L,
                    averageTimePerQuestion = obj["averageTimePerQuestion"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    downloaded = true,
                    challengeResultSubmitted = obj["challengeResultSubmitted"]?.jsonPrimitive?.booleanOrNull ?: false,
                    updatedAt = remoteCompletedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    rawJson = obj.toString()
                )
            )
        }

        if (mergedExams.isNotEmpty()) {
            database.examDao().upsertAll(mergedExams)
        }
        return mergedExams.size
    }

    private suspend fun pullNotes(userId: String, initialToken: String): Int {
        val response = withTokenRetry(initialToken) { token ->
            callConvex(
                type = ConvexEndpointType.ACTION,
                functionPath = "notes/actions:getUserNotes",
                args = buildJsonObject { put("token", token) }
            )
        }

        val remoteArray: JsonArray = when (response) {
            is JsonArray -> response
            is JsonObject -> response["notes"] as? JsonArray ?: return 0
            else -> return 0
        }

        val mergedNotes = mutableListOf<NoteEntity>()
        for (element in remoteArray) {
            val obj = element as? JsonObject ?: continue
            val serverId = obj["_id"]?.jsonPrimitive?.contentOrNull
                ?: obj["serverId"]?.jsonPrimitive?.contentOrNull
            val localId = obj["localId"]?.jsonPrimitive?.contentOrNull
                ?: serverId
                ?: continue

            val remoteUpdatedAt = obj["updatedAt"]?.jsonPrimitive?.longOrNull
                ?: obj["_creationTime"]?.jsonPrimitive?.longOrNull
                ?: System.currentTimeMillis()

            val existingLocal = (serverId?.let { database.noteDao().getByServerId(it) })
                ?: database.noteDao().getById(localId)

            // Conflict guard from sync.js: never overwrite unsynced or newer local edits
            if (existingLocal != null && (!existingLocal.synced || existingLocal.updatedAt > remoteUpdatedAt)) {
                continue
            }

            val resolvedId = existingLocal?.id ?: localId
            mergedNotes.add(
                NoteEntity(
                    id = resolvedId,
                    userId = userId,
                    serverId = serverId ?: existingLocal?.serverId,
                    title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    plainText = obj["plainText"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    isProtected = obj["isProtected"]?.jsonPrimitive?.booleanOrNull ?: false,
                    password = obj["password"]?.jsonPrimitive?.contentOrNull,
                    subject = obj["subject"]?.jsonPrimitive?.contentOrNull,
                    topic = obj["topic"]?.jsonPrimitive?.contentOrNull,
                    questionId = obj["questionId"]?.jsonPrimitive?.contentOrNull,
                    sharedToken = obj["sharedToken"]?.jsonPrimitive?.contentOrNull,
                    sharedPublic = obj["sharedPublic"]?.jsonPrimitive?.booleanOrNull ?: false,
                    synced = true,
                    reviewCount = obj["reviewCount"]?.jsonPrimitive?.intOrNull ?: 0,
                    lastReviewed = obj["lastReviewed"]?.jsonPrimitive?.longOrNull,
                    createdAt = obj["createdAt"]?.jsonPrimitive?.longOrNull ?: remoteUpdatedAt,
                    updatedAt = remoteUpdatedAt,
                    rawJson = obj.toString()
                )
            )
        }

        if (mergedNotes.isNotEmpty()) {
            database.noteDao().upsertAll(mergedNotes)
        }
        return mergedNotes.size
    }

    private suspend fun pullUserProfileAndMetrics(userId: String, initialToken: String) {
        val tokenArg = buildJsonObject { put("token", initialToken) }

        // 1. users/queries:getProfile (must hit /api/action per sync.js verifyToken note)
        runCatching {
            val profileResp = withTokenRetry(initialToken) { token ->
                callConvex(
                    type = ConvexEndpointType.ACTION,
                    functionPath = "users/queries:getProfile",
                    args = buildJsonObject { put("token", token) }
                )
            }
            val profileObj = (profileResp as? JsonObject)?.get("user") as? JsonObject
                ?: profileResp as? JsonObject
            val existingUser = database.userDao().getById(userId)
            if (profileObj != null && existingUser != null) {
                database.userDao().upsert(
                    existingUser.copy(
                        serverId = profileObj["_id"]?.jsonPrimitive?.contentOrNull ?: existingUser.serverId,
                        rating = profileObj["rating"]?.jsonPrimitive?.doubleOrNull ?: existingUser.rating,
                        historyEWMA = profileObj["historyEWMA"]?.jsonPrimitive?.doubleOrNull ?: existingUser.historyEWMA,
                        completedExams = profileObj["completedExams"]?.jsonPrimitive?.intOrNull ?: existingUser.completedExams,
                        startedExams = profileObj["startedExams"]?.jsonPrimitive?.intOrNull ?: existingUser.startedExams,
                        leaderboardPoints = profileObj["leaderboardPoints"]?.jsonPrimitive?.intOrNull ?: existingUser.leaderboardPoints,
                        rank = profileObj["rank"]?.jsonPrimitive?.intOrNull ?: existingUser.rank,
                        completedChallenges = profileObj["completedChallenges"]?.jsonPrimitive?.intOrNull ?: existingUser.completedChallenges,
                        integrityScore = profileObj["integrityScore"]?.jsonPrimitive?.doubleOrNull ?: existingUser.integrityScore,
                        rawJson = profileObj.toString()
                    )
                )
            }
        }

        // 2. users/queries:getUserPerformance -> analytics["userPerformance"]
        runCatching {
            val perfResp = withTokenRetry(initialToken) { token ->
                callConvex(
                    type = ConvexEndpointType.ACTION,
                    functionPath = "users/queries:getUserPerformance",
                    args = buildJsonObject { put("token", token) }
                )
            }
            database.analyticsDao().upsert(
                AnalyticsEntity(
                    id = "userPerformance",
                    updatedAt = System.currentTimeMillis(),
                    payloadJson = perfResp.toString()
                )
            )
        }

        // 3. users/queries:getLeaderboard -> analytics["leaderboard"]
        runCatching {
            val lbResp = withTokenRetry(initialToken) { token ->
                callConvex(
                    type = ConvexEndpointType.ACTION,
                    functionPath = "users/queries:getLeaderboard",
                    args = tokenArg
                )
            }
            database.analyticsDao().upsert(
                AnalyticsEntity(
                    id = "leaderboard",
                    updatedAt = System.currentTimeMillis(),
                    payloadJson = lbResp.toString()
                )
            )
        }

        // 4. challenges/queries:getUserChallengeHistory -> analytics["challengeHistory"]
        runCatching {
            val challengeResp = withTokenRetry(initialToken) { token ->
                callConvex(
                    type = ConvexEndpointType.ACTION,
                    functionPath = "challenges/queries:getUserChallengeHistory",
                    args = tokenArg
                )
            }
            database.analyticsDao().upsert(
                AnalyticsEntity(
                    id = "challengeHistory",
                    updatedAt = System.currentTimeMillis(),
                    payloadJson = challengeResp.toString()
                )
            )
        }
    }

    // ==================== PUBLIC ASSETS SYNC (public-assets.js) ====================

    /**
     * Checks and streams updated public assets ("user-manual", "resources-update", "topics")
     * from Convex + Cloudflare R2 into StorageLayout + Room on a 24-hour cooldown.
     */
    suspend fun syncPublicAssets(force: Boolean = false): List<String> = withContext(Dispatchers.IO) {
        if (!_isOnline.value) return@withContext emptyList()

        // 1. Obey 24-hour public assets cooldown first
        val lastSync = prefs.getLong(KEY_LAST_PUBLIC_ASSETS_SYNC, 0L)
        if (!force && (System.currentTimeMillis() - lastSync) < PUBLIC_ASSET_COOLDOWN_MS) {
            return@withContext emptyList()
        }

        // 2. Require unmetered Wi-Fi + >=100 MB free space + >=25% battery unless user forced
        // Note: KEY_LAST_PUBLIC_ASSETS_SYNC is NOT updated when deferred, so it runs as soon as Wi-Fi connects.
        val assetVerdict = ResourceGuard.evaluate(
            context = appContext,
            tier = ResourceGuard.WorkloadTier.HEAVY_ASSETS,
            userInitiated = force
        )
        if (assetVerdict is ResourceGuard.GuardVerdict.Deferred) {
            return@withContext emptyList()
        }

        assetsMutex.withLock {
            val recheckedLast = prefs.getLong(KEY_LAST_PUBLIC_ASSETS_SYNC, 0L)
            if (!force && (System.currentTimeMillis() - recheckedLast) < PUBLIC_ASSET_COOLDOWN_MS) {
                return@withLock emptyList()
            }

            val versionsRow = database.publicAssetVersionDao().getVersions()
            val versionMap = runCatching {
                json.parseToJsonElement(versionsRow?.versionsJson ?: "{}").jsonObject.toMutableMap()
            }.getOrElse { mutableMapOf() }

            val updatedKeys = mutableListOf<String>()

            for (key in TRACKED_PUBLIC_ASSETS) {
                try {
                    val infoElement = callConvex(
                        type = ConvexEndpointType.QUERY,
                        functionPath = "publicAssets/queries:getAsset",
                        args = buildJsonObject { put("key", key) }
                    )
                    val infoObj = infoElement as? JsonObject ?: continue
                    val serverVersion = infoObj["version"]?.jsonPrimitive?.intOrNull ?: continue
                    val fileType = infoObj["fileType"]?.jsonPrimitive?.contentOrNull ?: "json"
                    val mimeType = infoObj["mimeType"]?.jsonPrimitive?.contentOrNull
                        ?: if (fileType == "json") "application/json" else "application/octet-stream"

                    val localVersion = versionMap[key]?.jsonPrimitive?.intOrNull ?: 0
                    val existsLocally = database.loadPublicAssetBlob(appContext, key) != null

                    if (serverVersion > localVersion || !existsLocally) {
                        val urlElement = callConvex(
                            type = ConvexEndpointType.ACTION,
                            functionPath = "publicAssets/actions:getDownloadUrl",
                            args = buildJsonObject {
                                put("r2Key", "public-assets/$key.$fileType")
                            }
                        )
                        val downloadUrl = when (urlElement) {
                            is JsonPrimitive -> urlElement.contentOrNull
                            is JsonObject -> urlElement["url"]?.jsonPrimitive?.contentOrNull
                                ?: urlElement["downloadUrl"]?.jsonPrimitive?.contentOrNull
                            else -> null
                        } ?: continue

                        val saved = streamR2AssetToDisk(
                            key = key,
                            downloadUrl = downloadUrl,
                            mimeType = mimeType,
                            metadataJson = infoObj.toString()
                        )
                        if (saved) {
                            versionMap[key] = JsonPrimitive(serverVersion)
                            updatedKeys.add(key)
                            if (key == "topics") topicsJsonCache = null
                            if (key == "resources-update") resourcesUpdateCache = null
                        }
                    }
                } catch (_: Exception) {
                    // Continue checking remaining assets even if one fails
                }
            }

            if (updatedKeys.isNotEmpty()) {
                database.publicAssetVersionDao().upsert(
                    PublicAssetVersionEntity(
                        id = "versions",
                        versionsJson = JsonObject(versionMap).toString(),
                        updatedAt = System.currentTimeMillis()
                    )
                )
                _events.emit(SyncEvent.PublicAssetsUpdated(updatedKeys))
            }

            prefs.edit().putLong(KEY_LAST_PUBLIC_ASSETS_SYNC, System.currentTimeMillis()).apply()
            updatedKeys
        }
    }

    private suspend fun streamR2AssetToDisk(
        key: String,
        downloadUrl: String,
        mimeType: String,
        metadataJson: String
    ): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(downloadUrl)
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext false
            val body = response.body ?: return@withContext false

            // Abort before streaming if file size would breach the 100 MB disk safety floor
            if (!ResourceGuard.hasDiskSpaceForContentLength(appContext, body.contentLength())) {
                return@withContext false
            }

            database.savePublicAssetBlob(
                context = appContext,
                key = key,
                mimeType = mimeType,
                metadataJson = metadataJson
            ) {
                body.byteStream()
            }
        }
    }

    /**
     * Reads and caches parsed JSON for "topics" or "resources-update" from local disk.
     */
    suspend fun getCachedPublicJsonAsset(key: String): JsonElement? = withContext(Dispatchers.IO) {
        if (key == "topics" && topicsJsonCache != null) return@withContext topicsJsonCache
        if (key == "resources-update" && resourcesUpdateCache != null) return@withContext resourcesUpdateCache

        val file = database.loadPublicAssetBlob(appContext, key) ?: return@withContext null
        val parsed = runCatching {
            json.parseToJsonElement(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return@withContext null

        if (key == "topics") topicsJsonCache = parsed
        if (key == "resources-update") resourcesUpdateCache = parsed
        parsed
    }

    // ==================== CONVEX HTTP RPC & TOKEN RETRY ====================

    private suspend fun <T> withTokenRetry(
        initialToken: String,
        block: suspend (activeToken: String) -> T
    ): T {
        return try {
            block(initialToken)
        } catch (e: Exception) {
            if (!isTokenError(e)) throw e

            val refreshedToken = tokenProvider.refreshSession()
            if (refreshedToken.isNullOrBlank()) {
                tokenProvider.onSessionExpired()
                _events.emit(SyncEvent.SessionExpired)
                throw e
            }

            try {
                block(refreshedToken)
            } catch (retryError: Exception) {
                if (isTokenError(retryError)) {
                    tokenProvider.onSessionExpired()
                    _events.emit(SyncEvent.SessionExpired)
                }
                throw retryError
            }
        }
    }

    private fun isTokenError(error: Throwable): Boolean {
        val msg = error.message?.lowercase().orEmpty()
        return TOKEN_ERROR_SIGNATURES.any { sig -> msg.contains(sig) }
    }

    suspend fun callConvex(
        type: ConvexEndpointType,
        functionPath: String,
        args: JsonObject
    ): JsonElement = withContext(Dispatchers.IO) {
        val bodyPayload = buildJsonObject {
            put("path", functionPath)
            put("args", args)
            put("format", "json")
        }.toString()

        val request = Request.Builder()
            .url("$convexUrl/api/${type.pathSegment}")
            .post(bodyPayload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json")
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ConvexRpcException(
                    functionPath = functionPath,
                    message = "HTTP ${response.code}: $rawBody"
                )
            }

            if (rawBody.isBlank()) {
                return@withContext JsonObject(emptyMap())
            }

            val parsed = json.parseToJsonElement(rawBody)
            if (parsed is JsonObject) {
                val status = parsed["status"]?.jsonPrimitive?.contentOrNull
                if (status == "error") {
                    val errMsg = parsed["errorMessage"]?.jsonPrimitive?.contentOrNull
                        ?: parsed["message"]?.jsonPrimitive?.contentOrNull
                        ?: "Convex function error"
                    throw ConvexRpcException(functionPath = functionPath, message = errMsg)
                }
                if (status == "success" && parsed.containsKey("value")) {
                    return@withContext parsed["value"] ?: JsonObject(emptyMap())
                }
            }
            parsed
        }
    }
}