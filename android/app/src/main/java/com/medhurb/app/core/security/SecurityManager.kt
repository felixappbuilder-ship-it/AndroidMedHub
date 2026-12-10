package com.medhurb.app.core.security

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.provider.Settings
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.ConvexClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Native Kotlin replacement for scripts/security.js and scripts/timeVerifier.js.
 *
 * Uses Android's SystemClock.elapsedRealtime() monotonic clock, Settings.Global.AUTO_TIME,
 * and ConnectivityManager while preserving every Convex action/query contract and
 * 3-strike / 24-hour account lock rule.
 *
 * Runs on an Application-scoped SupervisorJob so UI lifecycle changes (Activity recreation
 * or Fragment navigation) never destroy active security checks or event logging.
 */
object SecurityManager {

    // Exact thresholds from security.js & timeVerifier.js
    private const val MAX_TIME_DRIFT_MS = 10 * 60 * 1000L      // 10 minutes tolerance
    private const val WARNING_THRESHOLD_MS = 3 * 60 * 1000L    // 3 minutes warning
    private const val ROLLBACK_TOLERANCE_MS = 60 * 1000L       // 1 minute monotonic rollback
    private const val LOCK_THRESHOLD_COUNT = 3                 // 3 violations -> lock
    private const val LOCK_WINDOW_MS = 24 * 60 * 60 * 1000L    // 24-hour window
    private const val SERVER_TIME_CACHE_TTL_MS = 60 * 1000L    // 1 minute cache
    private const val PERIODIC_CHECK_INTERVAL_MS = 5 * 60 * 1000L // 5 minutes

    // Application-scoped coroutine context — survives Activity/Fragment destruction
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var periodicJob: Job? = null

    // Server time cache anchored to SystemClock.elapsedRealtime()
    @Volatile
    private var cachedServerTimeMs: Long? = null

    @Volatile
    private var cachedServerElapsedRealtimeMs: Long = 0L

    // Monotonic rollback anchor (replaces timeVerifier.js localStorage check)
    @Volatile
    private var lastVerifiedWallClockMs: Long? = null

    @Volatile
    private var lastVerifiedElapsedMs: Long? = null

    @Volatile
    var isTimeBlocked: Boolean = false
        private set

    // Wired to Room + EncryptedSharedPreferences in Batch 2 & Batch 3
    var storageDelegate: SecurityStorageDelegate? = null

    // ==================== DATA MODELS ====================

    enum class TimeAction { OK, WARN, BLOCK, LOCK }

    data class TimeCheckResult(
        val valid: Boolean,
        val driftMs: Long,
        val message: String,
        val action: TimeAction
    )

    data class ViolationRecord(
        val type: String,
        val timestamp: Long,
        val details: Long
    )

    data class LockStatus(
        val locked: Boolean,
        val reason: String? = null,
        val details: Long? = null,
        val timestamp: Long? = null
    )

    data class SecurityLogEntry(
        val event: String,
        val timestamp: Long,
        val deviceId: String,
        val sessionId: String?,
        val details: JsonElement
    )

    @Serializable
    data class ActiveDevicesResponse(
        val devices: List<JsonObject> = emptyList(),
        val maxDevices: Int = 1,
        val devicesUsed: Int = 0,
        val overLimit: Boolean = false
    )

    data class ActionOutcome(
        val success: Boolean,
        val message: String? = null
    )

    /**
     * Bridge interface implemented by Batch 2 (Room DB) & Batch 3 (Account/Billing).
     */
    interface SecurityStorageDelegate {
        fun getAccessToken(): String?
        fun getSessionId(): String?
        fun getCurrentUserDeviceId(): String?
        fun isAuthenticated(): Boolean
        suspend fun clearSessionAndUser()
        suspend fun clearSubscription()
        suspend fun getSecurityViolations(): List<ViolationRecord>
        suspend fun saveSecurityViolations(violations: List<ViolationRecord>)
        suspend fun getLockStatus(): LockStatus
        suspend fun saveLockStatus(status: LockStatus)
        suspend fun addSecurityLog(entry: SecurityLogEntry)
        suspend fun enqueueSync(type: String, payloadJson: String)
        fun scheduleBackgroundSyncWork()
    }

    // ==================== INITIALIZATION ====================

    /**
     * Call once from Application.onCreate().
     * Initializes DeviceIntegrity and starts the 5-minute background consistency loop.
     */
    fun initSecurity(context: Context) {
        val appContext = context.applicationContext
        DeviceIntegrity.initialize(appContext)
        anchorMonotonicClock()

        periodicJob?.cancel()
        periodicJob = appScope.launch {
            checkTimeConsistency(appContext)
            while (isActive) {
                delay(PERIODIC_CHECK_INTERVAL_MS)
                checkTimeConsistency(appContext)
            }
        }
    }

    // ==================== MONOTONIC CLOCK (replaces timeVerifier.js) ====================

    fun anchorMonotonicClock() {
        lastVerifiedWallClockMs = System.currentTimeMillis()
        lastVerifiedElapsedMs = SystemClock.elapsedRealtime()
    }

    /**
     * Verifies wall-clock time against Android's monotonic SystemClock.elapsedRealtime().
     * Detects manual clock rollbacks even while completely offline.
     */
    fun verifyMonotonicTime(): Boolean {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val prevWall = lastVerifiedWallClockMs
        val prevElapsed = lastVerifiedElapsedMs

        if (prevWall != null && prevElapsed != null) {
            val expectedWall = prevWall + (nowElapsed - prevElapsed)
            if (nowWall < expectedWall - ROLLBACK_TOLERANCE_MS || nowWall < prevWall - ROLLBACK_TOLERANCE_MS) {
                val drift = kotlin.math.abs(expectedWall - nowWall)
                AppEventBus.emit(AppEvent.TimeTamperDetected(drift))
                return false
            }
        }

        lastVerifiedWallClockMs = nowWall
        lastVerifiedElapsedMs = nowElapsed
        return true
    }

    fun isAutoTimeEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(
                context.applicationContext.contentResolver,
                Settings.Global.AUTO_TIME,
                0
            ) == 1
        } catch (_: Exception) {
            true
        }
    }

    // ==================== SERVER TIME & DRIFT DETECTION ====================

    /**
     * Fetches authoritative server timestamp from Convex (`system/queries:getServerTime`),
     * falling back to the HTTP Date header on `https://grateful-quail-110.convex.site/`.
     * Uses SystemClock.elapsedRealtime() for the 1-minute cache TTL so local clock edits
     * cannot extend or expire the cache prematurely.
     */
    suspend fun getServerTime(context: Context): Long? {
        val cached = cachedServerTimeMs
        val elapsedSinceCache = SystemClock.elapsedRealtime() - cachedServerElapsedRealtimeMs
        if (cached != null && elapsedSinceCache in 0 until SERVER_TIME_CACHE_TTL_MS) {
            return cached + elapsedSinceCache
        }

        if (!isNetworkAvailable(context)) return null

        // 1. Preferred: Convex backend query
        val queryResult = ConvexClient.query("system/queries:getServerTime")
        queryResult.getOrNull()?.let { element ->
            runCatching {
                val obj = element.jsonObject
                val success = obj["success"]?.jsonPrimitive?.booleanOrNull == true
                val serverTime = obj["data"]?.jsonObject?.get("serverTime")?.jsonPrimitive?.longOrNull
                if (success && serverTime != null) {
                    cachedServerTimeMs = serverTime
                    cachedServerElapsedRealtimeMs = SystemClock.elapsedRealtime()
                    return serverTime
                }
            }
        }

        // 2. Fallback: HTTP HEAD Date header on .convex.site
        val headerTime = ConvexClient.fetchSiteDateHeaderMillis()
        if (headerTime != null) {
            cachedServerTimeMs = headerTime
            cachedServerElapsedRealtimeMs = SystemClock.elapsedRealtime()
            return headerTime
        }

        return null
    }

    suspend fun getSafeTimestamp(context: Context): Long {
        getServerTime(context)?.let { return it }
        val cached = cachedServerTimeMs
        if (cached != null) {
            val elapsed = SystemClock.elapsedRealtime() - cachedServerElapsedRealtimeMs
            if (elapsed >= 0) return cached + elapsed
        }
        return System.currentTimeMillis()
    }

    suspend fun detectTimeManipulation(context: Context): TimeCheckResult {
        val serverTime = getServerTime(context)
        if (serverTime == null) {
            val monotonicOk = verifyMonotonicTime()
            if (!monotonicOk) {
                return TimeCheckResult(
                    valid = false,
                    driftMs = ROLLBACK_TOLERANCE_MS,
                    message = "Device clock rollback detected. Please enable automatic time sync to continue.",
                    action = TimeAction.BLOCK
                )
            }
            return TimeCheckResult(
                valid = true,
                driftMs = 0L,
                message = "Offline mode – time not verified. Please ensure your device time is correct.",
                action = TimeAction.WARN
            )
        }

        val clientTime = System.currentTimeMillis()
        val drift = kotlin.math.abs(clientTime - serverTime)

        if (drift > MAX_TIME_DRIFT_MS) {
            recordViolation("time_manipulation", drift)
            val count = getViolationCount("time_manipulation")

            return if (count >= LOCK_THRESHOLD_COUNT) {
                TimeCheckResult(
                    valid = false,
                    driftMs = drift,
                    message = "Your device time is significantly off. Account locked for security.",
                    action = TimeAction.LOCK
                )
            } else {
                TimeCheckResult(
                    valid = false,
                    driftMs = drift,
                    message = "Your device time does not match our servers. Please enable automatic time sync to continue.",
                    action = TimeAction.BLOCK
                )
            }
        }

        if (drift > WARNING_THRESHOLD_MS || !isAutoTimeEnabled(context)) {
            return TimeCheckResult(
                valid = true,
                driftMs = drift,
                message = "Your device time is slightly off. For accurate exam timing, please enable automatic time sync.",
                action = TimeAction.WARN
            )
        }

        anchorMonotonicClock()
        return TimeCheckResult(valid = true, driftMs = 0L, message = "", action = TimeAction.OK)
    }

    /**
     * Runs time consistency check and online token verification (`auth/actions:verifyToken`).
     * Emits AppEvent.AccountLocked / AppEvent.SessionExpired / AppEvent.TimeTamperDetected
     * for foreground UI observers while persisting state safely in background.
     */
    suspend fun checkTimeConsistency(context: Context): Boolean {
        val result = detectTimeManipulation(context)

        when (result.action) {
            TimeAction.LOCK -> {
                lockAccount("time_manipulation", result.driftMs)
                AppEventBus.emit(AppEvent.AccountLocked("time_manipulation"))
                return false
            }
            TimeAction.BLOCK -> {
                isTimeBlocked = true
                AppEventBus.emit(AppEvent.TimeTamperDetected(result.driftMs))
                return false
            }
            TimeAction.WARN, TimeAction.OK -> {
                isTimeBlocked = false
            }
        }

        if (isNetworkAvailable(context)) {
            val token = storageDelegate?.getAccessToken()
            if (!token.isNullOrBlank()) {
                val valid = validateSessionWithBackend(token)
                if (!valid) {
                    storageDelegate?.clearSessionAndUser()
                    AppEventBus.emit(AppEvent.SessionExpired)
                    return false
                }
            }
        }

        return true
    }

    // ==================== VIOLATIONS & ACCOUNT LOCKING ====================

    private suspend fun recordViolation(type: String, details: Long) {
        val delegate = storageDelegate ?: return
        val now = System.currentTimeMillis()
        val recent = delegate.getSecurityViolations()
            .filter { (now - it.timestamp) < LOCK_WINDOW_MS }
            .toMutableList()
        recent.add(ViolationRecord(type = type, timestamp = now, details = details))
        delegate.saveSecurityViolations(recent)
    }

    private suspend fun getViolationCount(type: String): Int {
        val delegate = storageDelegate ?: return 0
        val now = System.currentTimeMillis()
        return delegate.getSecurityViolations()
            .count { it.type == type && (now - it.timestamp) < LOCK_WINDOW_MS }
    }

    private suspend fun lockAccount(reason: String, details: Long) {
        val delegate = storageDelegate ?: return
        delegate.saveLockStatus(
            LockStatus(
                locked = true,
                reason = reason,
                details = details,
                timestamp = System.currentTimeMillis()
            )
        )
        delegate.clearSessionAndUser()
        delegate.clearSubscription()
    }

    suspend fun getLockStatus(): LockStatus {
        return storageDelegate?.getLockStatus() ?: LockStatus(locked = false)
    }

    // ==================== SECURITY EVENT LOGGING ====================

    /**
     * Logs a security event locally and dispatches to `security/actions:logSecurityEvent`
     * on `appScope` (survives Activity destruction) or queues for WorkManager sync.
     */
    fun logSecurityEvent(
        context: Context,
        event: String,
        details: JsonElement = buildJsonObject {}
    ) {
        val appContext = context.applicationContext
        appScope.launch {
            val delegate = storageDelegate
            val deviceId = DeviceIntegrity.getDeviceId(appContext)
            val entry = SecurityLogEntry(
                event = event,
                timestamp = System.currentTimeMillis(),
                deviceId = deviceId,
                sessionId = delegate?.getSessionId(),
                details = details
            )

            delegate?.addSecurityLog(entry)

            val token = delegate?.getAccessToken()
            if (isNetworkAvailable(appContext) && delegate?.isAuthenticated() == true && !token.isNullOrBlank()) {
                val args = buildJsonObject {
                    put("token", token)
                    put("event", event)
                    put("details", details)
                    put("deviceId", deviceId)
                }
                val result = ConvexClient.action("security/actions:logSecurityEvent", args)
                if (result.isFailure) {
                    enqueueSecurityLogForWorkManager(delegate, entry)
                }
            } else if (delegate != null) {
                enqueueSecurityLogForWorkManager(delegate, entry)
            }
        }
    }

    private suspend fun enqueueSecurityLogForWorkManager(
        delegate: SecurityStorageDelegate,
        entry: SecurityLogEntry
    ) {
        val payload = buildJsonObject {
            put("event", entry.event)
            put("timestamp", entry.timestamp)
            put("deviceId", entry.deviceId)
            put("sessionId", entry.sessionId)
            put("details", entry.details)
        }.toString()
        delegate.enqueueSync("security_log", payload)
        delegate.scheduleBackgroundSyncWork()
    }

    // ==================== SESSION & DEVICE MANAGEMENT ====================

    suspend fun validateSessionWithBackend(tokenOverride: String? = null): Boolean {
        val token = tokenOverride ?: storageDelegate?.getAccessToken() ?: return false
        val args = buildJsonObject { put("token", token) }
        val result = ConvexClient.action("auth/actions:verifyToken", args).getOrNull() ?: return false
        return runCatching {
            result.jsonObject["success"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
    }

    suspend fun validateSession(context: Context): Boolean {
        if (getLockStatus().locked) return false
        if (!checkTimeConsistency(context)) return false

        val expectedDeviceId = storageDelegate?.getCurrentUserDeviceId()
        if (!expectedDeviceId.isNullOrBlank()) {
            val currentId = DeviceIntegrity.getDeviceId(context)
            if (expectedDeviceId != currentId) {
                AppEventBus.emit(AppEvent.DeviceMismatchWarning)
            }
        }
        return true
    }

    suspend fun getUserDevices(context: Context): ActiveDevicesResponse = withContext(Dispatchers.IO) {
        val token = storageDelegate?.getAccessToken() ?: return@withContext ActiveDevicesResponse()
        val currentDeviceId = DeviceIntegrity.getDeviceId(context)
        val args = buildJsonObject {
            put("token", token)
            put("currentDeviceId", currentDeviceId)
        }
        val result = ConvexClient.action("auth/actions:listActiveDevices", args).getOrNull()
            ?: return@withContext ActiveDevicesResponse()

        runCatching {
            val root = result.jsonObject
            if (root["success"]?.jsonPrimitive?.booleanOrNull != true) {
                return@withContext ActiveDevicesResponse()
            }
            val data = root["data"] ?: return@withContext ActiveDevicesResponse()
            ConvexClient.json.decodeFromJsonElement<ActiveDevicesResponse>(data)
        }.getOrDefault(ActiveDevicesResponse())
    }

    suspend fun logoutDevice(context: Context, targetDeviceId: String): ActionOutcome = withContext(Dispatchers.IO) {
        val token = storageDelegate?.getAccessToken()
            ?: return@withContext ActionOutcome(false, "Not authenticated")
        val currentDeviceId = DeviceIntegrity.getDeviceId(context)
        val args = buildJsonObject {
            put("token", token)
            put("deviceId", targetDeviceId)
            put("currentDeviceId", currentDeviceId)
        }
        val result = ConvexClient.action("auth/actions:removeOtherDevice", args).getOrNull()
            ?: return@withContext ActionOutcome(false, "Failed to remove device")

        runCatching {
            val root = result.jsonObject
            val success = root["success"]?.jsonPrimitive?.booleanOrNull == true
            val message = root["message"]?.jsonPrimitive?.content
            ActionOutcome(success, if (success) null else (message ?: "Failed to remove device"))
        }.getOrDefault(ActionOutcome(false, "Failed to remove device"))
    }

    suspend fun logoutAllOtherDevices(): ActionOutcome = withContext(Dispatchers.IO) {
        val token = storageDelegate?.getAccessToken()
            ?: return@withContext ActionOutcome(false, "Not authenticated")
        val currentSessionId = storageDelegate?.getSessionId()
            ?: return@withContext ActionOutcome(false, "No active session")

        val args = buildJsonObject {
            put("token", token)
            put("currentSessionId", currentSessionId)
        }
        val result = ConvexClient.action("auth/actions:removeOtherDevices", args).getOrNull()
            ?: return@withContext ActionOutcome(false, "Failed to log out other devices")

        runCatching {
            val root = result.jsonObject
            val success = root["success"]?.jsonPrimitive?.booleanOrNull == true
            val msg = root["data"]?.jsonObject?.get("message")?.jsonPrimitive?.content
                ?: root["message"]?.jsonPrimitive?.content
            ActionOutcome(success, msg)
        }.getOrDefault(ActionOutcome(false, "Failed to log out other devices"))
    }

    // ==================== NATIVE CONNECTIVITY CHECK ====================

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}