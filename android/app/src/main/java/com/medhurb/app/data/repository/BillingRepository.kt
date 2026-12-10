package com.medhurb.app.data.repository

import android.content.Context
import android.os.SystemClock
import com.medhurb.app.data.local.MedVixDatabase
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.SubscriptionEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.sync.SyncManager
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Unified native Kotlin repository consolidating:
 *  - scripts/subscription.js (backend-driven plans, trial eligibility/start, anti-tamper expiry
 *    checks, free-topic gating, subscription status sync & cancellation)
 *  - scripts/payment.js (Kenyan phone normalization, Safaricom Daraja M-Pesa STK initiation,
 *    15s x 10 status polling, manual M-Pesa claim, VAT breakdown, idempotent receipt generation)
 */
class BillingRepository private constructor(
    context: Context
) : AccountRepository.SubscriptionLifecycleHook {

    /**
     * Optional bridge to your existing SilentPdfPrinter / PrintDocumentAdapter so
     * [printReceipt] can generate a native PDF receipt directly in `Documents/MedVix`.
     */
    interface ReceiptPdfPrinterHook {
        fun printReceiptHtml(transactionId: String, htmlContent: String)
    }

    // ==================== DATA MODELS ====================

    data class DeviceTierOption(
        val devices: Int,
        val price: Double,
        val label: String,
        val icon: String,
        val featured: Boolean = false
    )

    data class SubscriptionPlan(
        val id: String,
        val name: String,
        val price: Double,
        val days: Int,
        val durationText: String,
        val features: List<String>,
        val limitations: List<String>,
        val savings: String?,
        val popular: Boolean,
        val ctaText: String,
        val ctaColor: String,
        val deviceOptions: List<DeviceTierOption>
    )

    data class NormalizedSubscription(
        val id: String,
        val plan: String,
        val isActive: Boolean,
        val expiryDate: Long,
        val status: String,
        val startDate: Long?,
        val autoRenew: Boolean,
        val paymentMethod: String?,
        val maxDevices: Int,
        val hasTwoDeviceDiscount: Boolean,
        val devicesUsed: Int,
        val devicesJson: String
    )

    @Serializable
    data class PaymentRecord(
        val id: String,
        val paymentId: String? = null,
        val phoneNumber: String,
        val amount: Double,
        val plan: String,
        val planName: String,
        val durationText: String? = null,
        val deviceCount: Int = 1,
        val description: String,
        val status: String = "pending",
        val initiatedAt: String,
        val completedAt: String? = null,
        val updatedAt: Long? = null,
        val expiryDate: Long? = null,
        val mpesaReceipt: String? = null,
        val userId: String? = null,
        val error: String? = null,
        val lastChecked: Long = 0L,
        val checkCount: Int = 0,
        val receiptHandled: Boolean = false,
        val receiptPayload: ReceiptPayload? = null
    )

    @Serializable
    data class ReceiptPayload(
        val transactionId: String,
        val paymentId: String?,
        val mpesaReceipt: String?,
        val status: String,
        val amount: Double,
        val amountLabel: String,
        val planId: String,
        val planName: String,
        val durationText: String?,
        val phoneNumber: String,
        val phoneDisplay: String,
        val completedAt: String,
        val dateLabel: String,
        val devices: Int,
        val deviceLabel: String,
        val expiryDate: Long?,
        val expiryLabel: String
    )

    data class InitiationResult(
        val success: Boolean,
        val transactionId: String,
        val paymentId: String?,
        val message: String,
        val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        val maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS
    )

    data class StatusCheckResult(
        val success: Boolean,
        val status: String,
        val receipt: String? = null,
        val amount: Double? = null,
        val updatedAt: Long? = null,
        val payment: PaymentRecord? = null,
        val message: String? = null
    )

    data class PaymentMethodInfo(
        val id: String,
        val name: String,
        val description: String,
        val icon: String,
        val available: Boolean
    )

    data class TaxBreakdown(
        val subtotal: Double,
        val vat: Double,
        val vatRate: Double,
        val total: Double,
        val currency: String,
        val items: List<Pair<String, Double>>
    )

    data class PaymentSummary(
        val total: Int,
        val completed: Int,
        val pending: Int,
        val failed: Int,
        val totalAmount: Double,
        val averageAmount: Double
    )

    sealed class BillingEvent {
        data class SubscriptionUpdated(val subscription: NormalizedSubscription?) : BillingEvent()
        data class PaymentPollUpdate(
            val transactionId: String,
            val status: String,
            val payment: PaymentRecord?,
            val attempt: Int
        ) : BillingEvent()
        data class PaymentPollComplete(
            val transactionId: String,
            val status: String,
            val payment: PaymentRecord?,
            val attempts: Int,
            val timedOut: Boolean
        ) : BillingEvent()
        data class PaymentCompleted(val receipt: ReceiptPayload) : BillingEvent()
        data class PaymentError(val transactionId: String?, val message: String) : BillingEvent()
    }

    companion object {
        private const val CACHE_KEY_APP_CONFIG = "app_config_cache"
        private const val DEFAULT_TRIAL_HOURS = 24
        private const val DEFAULT_TWO_DEVICE_DISCOUNT_PCT = 15.0

        private const val CUSTOM_MIN_AMOUNT_KES = 50.0
        private const val CUSTOM_MAX_AMOUNT_KES = 150_000.0

        const val DEFAULT_POLL_INTERVAL_MS = 15_000L
        const val DEFAULT_MAX_POLL_ATTEMPTS = 10

        // Allow up to 15 seconds of benign NTP drift before flagging backward clock tamper
        private const val MAX_ALLOWED_CLOCK_REWIND_MS = 15_000L

        /**
         * Static free-topic whitelist (identical to FREE_TOPICS in subscription.js).
         */
        val FREE_TOPICS: Map<String, Set<String>> = mapOf(
            "anatomy" to setOf("back", "introduction-anatomy", "cross-sectional-anatomy"),
            "physiology" to setOf("introduction-homeostasis", "body-fluids-compartments", "membrane-physiology"),
            "biochemistry" to setOf("nucleic-acids", "bioenergetics", "metabolism-overview"),
            "histology" to setOf("introduction-histology", "cell-structure", "adipose-tissue"),
            "embryology" to setOf("introduction-embryology", "gametogenesis", "fertilization"),
            "pathology" to setOf("adaptations", "intracellular-accumulations", "hemodynamic-disorders"),
            "pharmacology" to setOf("drug-metabolism", "drug-interactions", "pharmacodynamics"),
            "microbiology" to setOf("bacterial-structure", "bacterial-physiology", "sterilization-disinfection")
        )

        private val TOKEN_ERROR_SIGNATURES = listOf(
            "invalid_token",
            "session_expired",
            "session_revoked",
            "token"
        )

        @Volatile
        private var INSTANCE: BillingRepository? = null

        fun getInstance(context: Context): BillingRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: BillingRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val appContext = context.applicationContext
    private val prefs = AppPreferences.getInstance(appContext)
    private val database = MedVixDatabase.getInstance(appContext)
    private val accountRepo = AccountRepository.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    // In-memory state caches
    @Volatile
    private var appConfigCache: JsonObject? = null

    @Volatile
    private var selectedPlanCache: JsonObject? = null

    private val paymentStatusMap = ConcurrentHashMap<String, PaymentRecord>()
    private val paymentHistoryList = mutableListOf<PaymentRecord>()
    private val historyLock = Any()
    private val receiptMutex = Mutex()

    private var activePollJob: Job? = null

    private val _isPolling = MutableStateFlow(false)
    val isPolling: StateFlow<Boolean> = _isPolling.asStateFlow()

    private val _subscriptionFlow = MutableStateFlow<NormalizedSubscription?>(null)
    val subscriptionFlow: StateFlow<NormalizedSubscription?> = _subscriptionFlow.asStateFlow()

    private val _events = MutableSharedFlow<BillingEvent>(extraBufferCapacity = 24)
    val events: SharedFlow<BillingEvent> = _events.asSharedFlow()

    @Volatile
    var receiptPdfPrinterHook: ReceiptPdfPrinterHook? = null

    // Monotonic anti-tamper clock anchor (SystemClock.elapsedRealtime() vs verified wall time)
    @Volatile
    private var anchorServerWallMs: Long = System.currentTimeMillis()

    @Volatile
    private var anchorElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()

    init {
        accountRepo.subscriptionHook = this
        scope.launch {
            loadPaymentHistoryFromDisk()
            initSubscription()
        }
    }

    // ==================== AccountRepository.SubscriptionLifecycleHook ====================

    override suspend fun onAuthenticated() {
        runCatching { refreshSubscription() }
    }

    override suspend fun onLoggedOut() {
        cancelPolling()
        clearSubscription()
    }

    // ==================== MONOTONIC ANTI-TAMPER CLOCK (timeVerifier.js) ====================

    /**
     * Re-anchors monotonic time against a verified server timestamp (or current wall time
     * immediately following a fresh Convex response).
     */
    fun resetTimeVerifier(verifiedServerTimeMs: Long = System.currentTimeMillis()) {
        anchorServerWallMs = verifiedServerTimeMs
        anchorElapsedRealtimeMs = SystemClock.elapsedRealtime()
    }

    /**
     * Returns tamper-resistant current epoch milliseconds derived from [SystemClock.elapsedRealtime].
     * Returns `null` if the user rewound their device clock significantly below the verified anchor.
     */
    fun getSafeTimestamp(): Long? {
        val elapsedDelta = (SystemClock.elapsedRealtime() - anchorElapsedRealtimeMs).coerceAtLeast(0L)
        val expectedWallMs = anchorServerWallMs + elapsedDelta
        val currentWallMs = System.currentTimeMillis()

        // Detect backward wall-clock manipulation aimed at extending expired trials/plans
        if (currentWallMs + MAX_ALLOWED_CLOCK_REWIND_MS < expectedWallMs) {
            return null
        }
        return expectedWallMs
    }

    // ==================== APP CONFIG & PLANS (subscription.js) ====================

    private suspend fun loadCachedAppConfig(): JsonObject? {
        appConfigCache?.let { return it }

        val fromDb = runCatching {
            val entity = database.analyticsDao().getById(CACHE_KEY_APP_CONFIG)
            entity?.let { json.parseToJsonElement(it.payloadJson).jsonObject }
        }.getOrNull()

        if (fromDb != null) {
            appConfigCache = fromDb
            return fromDb
        }

        val fromPrefs = runCatching {
            prefs.getAppConfigBackupJson()?.let { json.parseToJsonElement(it).jsonObject }
        }.getOrNull()

        if (fromPrefs != null) {
            appConfigCache = fromPrefs
            return fromPrefs
        }

        return null
    }

    private suspend fun saveAppConfig(config: JsonObject) {
        appConfigCache = config
        val raw = config.toString()
        runCatching {
            database.analyticsDao().upsert(
                AnalyticsEntity(
                    id = CACHE_KEY_APP_CONFIG,
                    updatedAt = System.currentTimeMillis(),
                    payloadJson = raw
                )
            )
        }
        runCatching { prefs.setAppConfigBackupJson(raw) }
    }

    /**
     * Fetches `system/queries:getAppConfig` (plans, trialDurationHours, twoDeviceDiscountPercent)
     * from Convex and caches offline. Returns cached config immediately when [forceRefresh] is false
     * and refreshes silently in the background when online.
     */
    suspend fun fetchAppConfig(forceRefresh: Boolean = false): JsonObject? = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            val cached = loadCachedAppConfig()
            if (cached != null) {
                if (isOnline()) {
                    scope.launch { fetchAndCacheAppConfig() }
                }
                return@withContext cached
            }
        }

        if (!isOnline()) {
            return@withContext loadCachedAppConfig()
        }

        fetchAndCacheAppConfig()
    }

    private suspend fun fetchAndCacheAppConfig(): JsonObject? {
        return try {
            val result = callConvexQuery(
                functionPath = "system/queries:getAppConfig",
                args = JsonObject(emptyMap())
            )
            val data = result["data"]?.jsonObject
            if (result["success"]?.jsonPrimitive?.booleanOrNull == true && data != null) {
                saveAppConfig(data)
                data
            } else {
                loadCachedAppConfig()
            }
        } catch (_: Exception) {
            loadCachedAppConfig()
        }
    }

    private fun computeTwoDevicePrice(basePrice: Double, discountPercent: Double): Double {
        return (basePrice * 2.0 * (1.0 - discountPercent / 100.0)).roundToLong().toDouble()
    }

    /**
     * Returns UI-ready subscription plans populated exclusively from backend `getAppConfig`.
     * Never invents hardcoded fallback prices — returns an empty list if uncached & offline.
     */
    suspend fun getSubscriptionPlans(): List<SubscriptionPlan> = withContext(Dispatchers.IO) {
        val config = fetchAppConfig() ?: return@withContext emptyList()
        val plansArray = config["subscriptionPlans"] as? JsonArray ?: return@withContext emptyList()
        val discountPct = config["twoDeviceDiscountPercent"]?.jsonPrimitive?.doubleOrNull
            ?: DEFAULT_TWO_DEVICE_DISCOUNT_PCT

        plansArray.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id
            val basePrice = obj["price"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            val days = obj["days"]?.jsonPrimitive?.intOrNull ?: 30
            val durationText = obj["durationText"]?.jsonPrimitive?.contentOrNull ?: "$days days"
            val features = (obj["features"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
            val limitations = (obj["limitations"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
            val savings = obj["savings"]?.jsonPrimitive?.contentOrNull
            val popular = obj["popular"]?.jsonPrimitive?.booleanOrNull ?: false
            val ctaText = obj["ctaText"]?.jsonPrimitive?.contentOrNull
                ?: "Subscribe – KES ${basePrice.toInt()}"
            val ctaColor = obj["ctaColor"]?.jsonPrimitive?.contentOrNull ?: "success"
            val twoDevicePrice = computeTwoDevicePrice(basePrice, discountPct)

            SubscriptionPlan(
                id = id,
                name = name,
                price = basePrice,
                days = days,
                durationText = durationText,
                features = features,
                limitations = limitations,
                savings = savings,
                popular = popular,
                ctaText = ctaText,
                ctaColor = ctaColor,
                deviceOptions = listOf(
                    DeviceTierOption(
                        devices = 1,
                        price = basePrice,
                        label = "1 DEVICE",
                        icon = "📱",
                        featured = false
                    ),
                    DeviceTierOption(
                        devices = 2,
                        price = twoDevicePrice,
                        label = "2 DEVICES",
                        icon = "📱 + 💻",
                        featured = true
                    )
                )
            )
        }
    }

    suspend fun getTrialDurationHours(): Int {
        val config = fetchAppConfig() ?: return DEFAULT_TRIAL_HOURS
        return config["trialDurationHours"]?.jsonPrimitive?.intOrNull ?: DEFAULT_TRIAL_HOURS
    }

    // ==================== SUBSCRIPTION STATE & PERSISTENCE ====================

    suspend fun getSubscription(): NormalizedSubscription? = withContext(Dispatchers.IO) {
        _subscriptionFlow.value?.let { return@withContext it }

        val userId = accountRepo.getUser()?.id
        val entity = runCatching {
            if (!userId.isNullOrBlank()) {
                database.subscriptionDao().getByUserId(userId)
            } else {
                database.subscriptionDao().getActiveSubscription()
            }
        }.getOrNull()

        if (entity != null) {
            val parsed = parseNormalizedSubscriptionFromEntity(entity)
            _subscriptionFlow.value = parsed
            return@withContext parsed
        }

        val backupJson = prefs.getSubscriptionBackupJson()
        if (!backupJson.isNullOrBlank()) {
            val parsed = runCatching {
                parseNormalizedSubscriptionFromJson(json.parseToJsonElement(backupJson).jsonObject)
            }.getOrNull()
            if (parsed != null) {
                _subscriptionFlow.value = parsed
                return@withContext parsed
            }
        }

        null
    }

    suspend fun setSubscription(sub: NormalizedSubscription) = withContext(Dispatchers.IO) {
        _subscriptionFlow.value = sub
        val userId = accountRepo.getUser()?.id ?: "current_user"
        val serializedJson = buildJsonObject {
            put("_id", sub.id)
            put("plan", sub.plan)
            put("isActive", sub.isActive)
            put("expiryDate", sub.expiryDate)
            put("status", sub.status)
            sub.startDate?.let { put("startDate", it) }
            put("autoRenew", sub.autoRenew)
            sub.paymentMethod?.let { put("paymentMethod", it) }
            put("maxDevices", sub.maxDevices)
            put("hasTwoDeviceDiscount", sub.hasTwoDeviceDiscount)
            put("devicesUsed", sub.devicesUsed)
            put("devices", runCatching { json.parseToJsonElement(sub.devicesJson) }.getOrElse { buildJsonArray {} })
        }.toString()

        runCatching {
            database.subscriptionDao().upsert(
                SubscriptionEntity(
                    id = sub.id,
                    userId = userId,
                    plan = sub.plan,
                    status = sub.status,
                    isActive = sub.isActive,
                    startDate = sub.startDate,
                    expiryDate = sub.expiryDate,
                    autoRenew = sub.autoRenew,
                    paymentMethod = sub.paymentMethod,
                    maxDevices = sub.maxDevices,
                    hasTwoDeviceDiscount = sub.hasTwoDeviceDiscount,
                    devicesUsed = sub.devicesUsed,
                    updatedAt = System.currentTimeMillis(),
                    rawJson = serializedJson
                )
            )
        }
        runCatching { prefs.setSubscriptionBackupJson(serializedJson) }
        _events.emit(BillingEvent.SubscriptionUpdated(sub))
    }

    suspend fun clearSubscription() = withContext(Dispatchers.IO) {
        _subscriptionFlow.value = null
        val userId = accountRepo.getUser()?.id
        runCatching {
            if (!userId.isNullOrBlank()) {
                database.subscriptionDao().deleteByUserId(userId)
            }
        }
        runCatching { prefs.setSubscriptionBackupJson(null) }
        _events.emit(BillingEvent.SubscriptionUpdated(null))
    }

    suspend fun initSubscription(): NormalizedSubscription? = withContext(Dispatchers.IO) {
        val online = isOnline()
        val hasToken = accountRepo.isTokenValid()

        // Always fetch/cache plans first regardless of auth state
        fetchAppConfig(forceRefresh = online)

        if (online && hasToken) {
            getSubscriptionStatus(forceRefresh = true)
        } else {
            getSubscriptionStatus(forceRefresh = false)
        }
    }

    /**
     * Fetches the authoritative subscription record from `subscriptions/queries:getSubscriptionStatus`
     * (invoked via Convex `/api/action`) or falls back to local Room/DataStore cache.
     */
    suspend fun getSubscriptionStatus(
        forceRefresh: Boolean = false
    ): NormalizedSubscription? = withContext(Dispatchers.IO) {
        if (isOnline() && (forceRefresh || _subscriptionFlow.value == null)) {
            val token = prefs.getAccessToken()
            if (!token.isNullOrBlank()) {
                try {
                    val result = executeAuthenticatedAction(
                        functionPath = "subscriptions/queries:getSubscriptionStatus",
                        extraArgs = JsonObject(emptyMap())
                    )

                    val data = result["data"]?.jsonObject
                    if (result["success"]?.jsonPrimitive?.booleanOrNull == true && data != null) {
                        val serverNow = data["serverTime"]?.jsonPrimitive?.longOrNull
                            ?: System.currentTimeMillis()
                        resetTimeVerifier(serverNow)

                        val now = getSafeTimestamp() ?: return@withContext null
                        val expiryDate = data["expiryDate"]?.jsonPrimitive?.longOrNull ?: 0L
                        val explicitActive = data["isActive"]?.jsonPrimitive?.booleanOrNull
                        val computedActive = explicitActive ?: (expiryDate > now)

                        val normalized = NormalizedSubscription(
                            id = data["_id"]?.jsonPrimitive?.contentOrNull ?: "sub_active",
                            plan = data["plan"]?.jsonPrimitive?.contentOrNull ?: "free",
                            isActive = computedActive,
                            expiryDate = expiryDate,
                            status = data["status"]?.jsonPrimitive?.contentOrNull
                                ?: if (computedActive) "active" else "expired",
                            startDate = data["startDate"]?.jsonPrimitive?.longOrNull,
                            autoRenew = data["autoRenew"]?.jsonPrimitive?.booleanOrNull ?: false,
                            paymentMethod = data["paymentMethod"]?.jsonPrimitive?.contentOrNull,
                            maxDevices = data["maxDevices"]?.jsonPrimitive?.intOrNull ?: 1,
                            hasTwoDeviceDiscount = data["hasTwoDeviceDiscount"]?.jsonPrimitive?.booleanOrNull
                                ?: false,
                            devicesUsed = data["devicesUsed"]?.jsonPrimitive?.intOrNull ?: 0,
                            devicesJson = (data["devices"] as? JsonArray)?.toString() ?: "[]"
                        )
                        setSubscription(normalized)
                        return@withContext normalized
                    }
                } catch (_: Exception) {
                    // Fall through to cached subscription on transient network failure
                }
            }
        }

        getSubscription()
    }

    suspend fun syncSubscription(forceOnline: Boolean = false): NormalizedSubscription? {
        if (forceOnline) {
            fetchAppConfig(forceRefresh = true)
        }
        return getSubscriptionStatus(forceRefresh = forceOnline)
    }

    suspend fun refreshSubscription(): NormalizedSubscription? = syncSubscription(forceOnline = true)

    // ==================== ACTIVE CHECKS & TIME CALCULATIONS ====================

    suspend fun hasActiveSubscription(): Boolean {
        val now = getSafeTimestamp() ?: return false
        val sub = getSubscription() ?: return false
        return sub.isActive && (if (sub.expiryDate > 0L) sub.expiryDate > now else true)
    }

    suspend fun isTrialActive(): Boolean {
        val now = getSafeTimestamp() ?: return false
        val sub = getSubscription() ?: return false
        return sub.plan == "trial" && sub.isActive && sub.expiryDate > now
    }

    suspend fun isPaidSubscription(): Boolean {
        val now = getSafeTimestamp() ?: return false
        val sub = getSubscription() ?: return false
        return sub.plan != "trial" && sub.isActive && sub.expiryDate > now
    }

    suspend fun calculateRemainingSeconds(): Long {
        val now = getSafeTimestamp() ?: return 0L
        val sub = getSubscription() ?: return 0L
        if (!sub.isActive || sub.expiryDate <= 0L) return 0L
        return ((sub.expiryDate - now) / 1000L).coerceAtLeast(0L)
    }

    suspend fun formatRemainingTime(): String {
        val seconds = calculateRemainingSeconds()
        if (seconds <= 0L) return "Expired"
        val days = seconds / 86_400L
        val hours = (seconds % 86_400L) / 3_600L
        val minutes = (seconds % 3_600L) / 60L
        return when {
            days > 0L -> "${days}d ${hours}h"
            hours > 0L -> "${hours}h ${minutes}m"
            else -> "${minutes}m"
        }
    }

    suspend fun getTrialRemaining(): String? {
        val now = getSafeTimestamp() ?: return null
        val sub = getSubscription() ?: return null
        if (sub.plan != "trial" || !sub.isActive || sub.expiryDate <= 0L) return null
        val remainingSec = (sub.expiryDate - now) / 1000L
        if (remainingSec <= 0L) return null
        val hours = remainingSec / 3_600L
        val minutes = (remainingSec % 3_600L) / 60L
        val secs = remainingSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, secs)
        }
    }

    suspend fun isExpiringSoon(hours: Int = 24): Boolean {
        val seconds = calculateRemainingSeconds()
        return seconds > 0L && seconds < hours * 3_600L
    }

    // ==================== TRIAL MANAGEMENT (subscription.js) ====================

    /**
     * Checks trial eligibility (`subscriptions/queries:checkTrialEligibility`).
     * Strict Convex validator: sends ONLY `{ token, deviceId }` (omits `deviceInfo`).
     */
    suspend fun checkTrialEligibility(): Boolean = withContext(Dispatchers.IO) {
        requireOnline()
        if (!accountRepo.isTokenValid()) throw IllegalStateException("Not authenticated")

        val identity = accountRepo.buildDeviceIdentity()
        val result = executeAuthenticatedAction(
            functionPath = "subscriptions/queries:checkTrialEligibility",
            extraArgs = buildJsonObject {
                put("deviceId", identity.deviceId)
            }
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                extractErrorMessage(result, "Could not verify trial eligibility")
            )
        }
        result["data"]?.jsonObject?.get("eligible")?.jsonPrimitive?.booleanOrNull ?: false
    }

    /**
     * Starts the user's free trial (`subscriptions/actions:startFreeTrial`).
     */
    suspend fun startFreeTrial(): NormalizedSubscription = withContext(Dispatchers.IO) {
        requireOnline()
        if (!accountRepo.isTokenValid()) throw IllegalStateException("Not authenticated")

        val identity = accountRepo.buildDeviceIdentity()
        val result = executeAuthenticatedAction(
            functionPath = "subscriptions/actions:startFreeTrial",
            extraArgs = buildJsonObject {
                put("deviceId", identity.deviceId)
                put("deviceInfo", identity.deviceInfo)
            }
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                extractErrorMessage(result, "Could not start trial")
            )
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val normalized = NormalizedSubscription(
            id = data["subscriptionId"]?.jsonPrimitive?.contentOrNull ?: "trial_sub",
            plan = data["plan"]?.jsonPrimitive?.contentOrNull ?: "trial",
            isActive = true,
            expiryDate = data["expiryDate"]?.jsonPrimitive?.longOrNull ?: 0L,
            status = "active",
            startDate = System.currentTimeMillis(),
            autoRenew = false,
            paymentMethod = null,
            maxDevices = data["maxDevices"]?.jsonPrimitive?.intOrNull ?: 1,
            hasTwoDeviceDiscount = false,
            devicesUsed = 1,
            devicesJson = "[]"
        )
        setSubscription(normalized)
        resetTimeVerifier()
        normalized
    }

    suspend fun cancelSubscription() = withContext(Dispatchers.IO) {
        requireOnline()
        getSubscription() ?: throw IllegalStateException("No active subscription")
        if (!accountRepo.isTokenValid()) throw IllegalStateException("Not authenticated")

        val result = executeAuthenticatedAction(
            functionPath = "subscriptions/actions:cancelSubscription",
            extraArgs = JsonObject(emptyMap())
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Cancel failed"))
        }
        getSubscriptionStatus(forceRefresh = true)
    }

    // ==================== FEATURE & TOPIC ACCESS GATING (subscription.js) ====================

    fun isTopicFree(subject: String, topicId: String): Boolean {
        return FREE_TOPICS[subject.lowercase(Locale.US)]?.contains(topicId) == true
    }

    fun areAllTopicsFree(subject: String?, topicIds: List<String>): Boolean {
        if (subject.isNullOrBlank() || topicIds.isEmpty()) return false
        return topicIds.all { topicId -> isTopicFree(subject, topicId) }
    }

    suspend fun canTakeExam(subject: String?, topicIds: List<String>): Boolean {
        if (hasActiveSubscription()) return true
        return areAllTopicsFree(subject, topicIds)
    }

    suspend fun canViewAnalytics(): Boolean = hasActiveSubscription()

    suspend fun canExportResults(): Boolean = isPaidSubscription()

    // ==================== PLAN SELECTION (subscription.js / payment.js) ====================

    suspend fun selectPlan(planId: String, devices: Int = 1) = withContext(Dispatchers.IO) {
        val plans = getSubscriptionPlans()
        val plan = plans.find { it.id == planId } ?: return@withContext
        val clampedDevices = devices.coerceIn(1, 2)
        val tier = plan.deviceOptions.find { it.devices == clampedDevices }
            ?: plan.deviceOptions.firstOrNull()

        val effectivePrice = tier?.price ?: plan.price
        val effectiveDevices = tier?.devices ?: 1

        val selectedObj = buildJsonObject {
            put("id", plan.id)
            put("name", plan.name)
            put("price", effectivePrice)
            put("days", plan.days)
            put("durationText", plan.durationText)
            put("devices", effectiveDevices)
            put("ctaText", "Subscribe – KES ${formatNumber(effectivePrice)}")
        }
        setSelectedPlan(selectedObj)
    }

    suspend fun setCustomPlan(amount: Double) = withContext(Dispatchers.IO) {
        val planObj = buildJsonObject {
            put("id", "custom")
            put("name", "Custom Amount")
            put("price", amount)
            put("days", 0)
            put("durationText", "Custom")
            put("devices", 1)
            put("ctaText", "Pay KES ${formatNumber(amount)}")
        }
        setSelectedPlan(planObj)
    }

    suspend fun setSelectedPlan(planObj: JsonObject?) = withContext(Dispatchers.IO) {
        selectedPlanCache = planObj
        prefs.setSelectedPlanJson(planObj?.toString())
    }

    suspend fun getSelectedPlan(): JsonObject? = withContext(Dispatchers.IO) {
        selectedPlanCache?.let { return@withContext it }
        val raw = prefs.getSelectedPlanJson() ?: return@withContext null
        runCatching { json.parseToJsonElement(raw).jsonObject }
            .getOrNull()
            ?.also { selectedPlanCache = it }
    }

    // ==================== KENYAN PHONE VALIDATION (payment.js) ====================

    /**
     * Normalizes valid Kenyan Safaricom/Airtel mobile numbers to `254XXXXXXXXX`.
     * Returns `null` if invalid.
     */
    fun validatePhoneNumber(phone: String): String? {
        val digits = phone.filter { it.isDigit() }
        return when {
            digits.length == 9 && digits.startsWith("7") -> "254$digits"
            digits.length == 10 && digits.startsWith("07") -> "254${digits.substring(1)}"
            digits.length == 12 && digits.startsWith("254") -> digits
            else -> null
        }
    }

    fun formatPhoneDisplay(phone: String): String {
        val formatted = validatePhoneNumber(phone) ?: return phone
        val last9 = formatted.takeLast(9)
        return "0${last9.substring(0, 2)} ${last9.substring(2, 5)} ${last9.substring(5)}"
    }

    fun validatePaymentData(
        phoneNumber: String,
        planId: String?,
        amount: Double?
    ): Pair<Boolean, String?> {
        if (phoneNumber.isBlank()) {
            return false to "Phone number is required"
        }
        if (validatePhoneNumber(phoneNumber) == null) {
            return false to "Valid Kenyan phone number is required (format: 0712345678)"
        }
        if (planId.isNullOrBlank()) {
            return false to "Subscription plan is required"
        }
        if (planId == "custom") {
            if (amount == null || amount < CUSTOM_MIN_AMOUNT_KES) {
                return false to "Amount must be at least KES 50"
            }
            if (amount > CUSTOM_MAX_AMOUNT_KES) {
                return false to "Amount cannot exceed KES 150,000"
            }
        }
        return true to null
    }

    // ==================== M-PESA DARAJA STK PUSH & POLLING (payment.js) ====================

    /**
     * Convenience wrapper using the currently persisted [getSelectedPlan] (mirrors
     * `initiateMPesaPayment(phoneNumber, planId, devicesOverride)` in payment.js).
     */
    suspend fun initiateMPesaPaymentFromSelectedPlan(
        phoneNumber: String,
        planIdOverride: String? = null,
        devicesOverride: Int? = null
    ): InitiationResult {
        val plan = getSelectedPlan()
            ?: throw IllegalStateException("No plan selected. Please go back and choose a plan.")

        val effectivePlanId = planIdOverride?.takeIf { it.isNotBlank() }
            ?: plan["id"]?.jsonPrimitive?.contentOrNull
            ?: "monthly"
        val amount = plan["price"]?.jsonPrimitive?.doubleOrNull
            ?: throw IllegalArgumentException("Invalid plan amount")
        if (amount <= 0.0) throw IllegalArgumentException("Invalid plan amount")

        val baseDevices = plan["devices"]?.jsonPrimitive?.intOrNull ?: 1
        val deviceCount = (devicesOverride ?: baseDevices).coerceIn(1, 2)
        val planName = plan["name"]?.jsonPrimitive?.contentOrNull ?: humanPlanName(effectivePlanId)
        val durationText = plan["durationText"]?.jsonPrimitive?.contentOrNull

        return initiateMpesaPayment(
            phoneNumber = phoneNumber,
            planId = effectivePlanId,
            amount = amount,
            deviceCount = deviceCount,
            planName = planName,
            durationText = durationText,
            description = "Subscription: $effectivePlanId ($deviceCount device${if (deviceCount > 1) "s" else ""})"
        )
    }

    /**
     * Initiates Safaricom Daraja M-Pesa STK Push (`subscriptions/actions:purchaseSubscription`).
     */
    suspend fun initiateMpesaPayment(
        phoneNumber: String,
        planId: String,
        amount: Double? = null,
        deviceCount: Int = 1,
        planName: String? = null,
        durationText: String? = null,
        description: String? = null
    ): InitiationResult = withContext(Dispatchers.IO) {
        requireOnline()

        val (valid, validationErr) = validatePaymentData(phoneNumber, planId, amount)
        if (!valid) throw IllegalArgumentException(validationErr ?: "Invalid payment details")

        if (!accountRepo.isTokenValid()) throw IllegalStateException("Not authenticated")

        val identity = accountRepo.buildDeviceIdentity()
        val normalizedPhone = validatePhoneNumber(phoneNumber) ?: phoneNumber
        val clampedDevices = deviceCount.coerceIn(1, 2)
        val isCustom = planId == "custom"

        if (isCustom && (amount == null || amount < CUSTOM_MIN_AMOUNT_KES)) {
            throw IllegalArgumentException("Custom amount must be at least KES 50")
        }

        val actionArgs = buildJsonObject {
            put("planId", planId)
            put("phoneNumber", normalizedPhone)
            put("deviceId", identity.deviceId)
            put("deviceInfo", identity.deviceInfo)
            put("deviceCount", clampedDevices)
            if (isCustom && amount != null) {
                put("customAmount", amount)
            }
        }

        val result = executeAuthenticatedAction(
            functionPath = "subscriptions/actions:purchaseSubscription",
            extraArgs = actionArgs
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                extractErrorMessage(result, "Payment initiation failed")
            )
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val transactionId = data["transactionId"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Missing transactionId from payment server")
        val paymentId = data["paymentId"]?.jsonPrimitive?.contentOrNull
        val returnedAmount = data["amount"]?.jsonPrimitive?.doubleOrNull ?: amount ?: 0.0
        val returnedDevices = data["deviceCount"]?.jsonPrimitive?.intOrNull ?: clampedDevices
        val message = data["message"]?.jsonPrimitive?.contentOrNull
            ?: "Check your phone for M-Pesa prompt"

        val nowIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(Date())
        val record = PaymentRecord(
            id = transactionId,
            paymentId = paymentId,
            phoneNumber = phoneNumber,
            amount = returnedAmount,
            plan = planId,
            planName = planName ?: humanPlanName(planId),
            durationText = durationText,
            deviceCount = returnedDevices,
            description = description ?: "Subscription: $planId",
            status = "pending",
            initiatedAt = nowIso,
            userId = accountRepo.getUser()?.id,
            lastChecked = System.currentTimeMillis(),
            checkCount = 0
        )

        paymentStatusMap[transactionId] = record
        synchronized(historyLock) {
            paymentHistoryList.removeAll { it.id == transactionId }
            paymentHistoryList.add(0, record)
        }
        savePaymentHistoryToDisk()
        prefs.setCurrentTransaction(transactionId)

        InitiationResult(
            success = true,
            transactionId = transactionId,
            paymentId = paymentId,
            message = message,
            pollIntervalMs = DEFAULT_POLL_INTERVAL_MS,
            maxPollAttempts = DEFAULT_MAX_POLL_ATTEMPTS
        )
    }

    /**
     * Checks a single M-Pesa transaction status (`payments/queries:checkPaymentStatus` via `/api/action`).
     * Automatically triggers [_handleSuccessfulPayment] once on first transition to `"completed"`.
     */
    suspend fun checkPaymentStatus(transactionId: String): StatusCheckResult =
        withContext(Dispatchers.IO) {
            if (!accountRepo.isTokenValid()) {
                return@withContext StatusCheckResult(
                    success = false,
                    status = "expired",
                    message = "Not authenticated"
                )
            }

            try {
                val result = executeAuthenticatedAction(
                    functionPath = "payments/queries:checkPaymentStatus",
                    extraArgs = buildJsonObject { put("transactionId", transactionId) }
                )

                if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
                    val errMsg = extractErrorMessage(result, "Status check failed")
                    if (isTokenErrorMessage(errMsg)) {
                        accountRepo.logout()
                        return@withContext StatusCheckResult(
                            success = false,
                            status = "expired",
                            message = errMsg
                        )
                    }
                    throw IllegalStateException(errMsg)
                }

                val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
                val status = data["status"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val receipt = data["receipt"]?.jsonPrimitive?.contentOrNull
                val amount = data["amount"]?.jsonPrimitive?.doubleOrNull
                val updatedAt = data["updatedAt"]?.jsonPrimitive?.longOrNull

                val existing = paymentStatusMap[transactionId]
                var shouldTriggerReceipt = false
                var updatedRecord: PaymentRecord? = null

                if (existing != null) {
                    val prevStatus = existing.status
                    val isTerminal = status in setOf("completed", "failed", "expired")
                    val completedIso = if (isTerminal) {
                        existing.completedAt
                            ?: SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                                .format(Date())
                    } else {
                        existing.completedAt
                    }

                    updatedRecord = existing.copy(
                        status = status,
                        mpesaReceipt = receipt ?: existing.mpesaReceipt,
                        amount = amount ?: existing.amount,
                        updatedAt = updatedAt ?: System.currentTimeMillis(),
                        completedAt = completedIso,
                        lastChecked = System.currentTimeMillis(),
                        checkCount = existing.checkCount + 1
                    )
                    paymentStatusMap[transactionId] = updatedRecord
                    upsertHistoryRecord(updatedRecord)
                    savePaymentHistoryToDisk()

                    if (status == "completed" && prevStatus != "completed" && !updatedRecord.receiptHandled) {
                        shouldTriggerReceipt = true
                    }
                }

                if (shouldTriggerReceipt) {
                    scope.launch {
                        runCatching { handleSuccessfulPayment(transactionId) }
                    }
                }

                StatusCheckResult(
                    success = true,
                    status = status,
                    receipt = receipt,
                    amount = amount,
                    updatedAt = updatedAt,
                    payment = updatedRecord ?: paymentStatusMap[transactionId]
                )
            } catch (e: Exception) {
                val msg = e.message ?: "Status check failed"
                if (isTokenErrorMessage(msg)) {
                    accountRepo.logout()
                    return@withContext StatusCheckResult(
                        success = false,
                        status = "expired",
                        message = msg
                    )
                }
                StatusCheckResult(success = false, status = "unknown", message = msg)
            }
        }

    /**
     * Polls `checkPaymentStatus` every [intervalMs] (default 15,000 ms) up to [maxAttempts]
     * (default 10 = 150s) until a terminal status (`completed`, `failed`, `expired`) or timeout.
     */
    fun pollPaymentStatus(
        transactionId: String,
        intervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
        onUpdate: ((status: String, payment: PaymentRecord?, attempt: Int) -> Unit)? = null,
        onComplete: ((status: String, payment: PaymentRecord?, attempts: Int, timedOut: Boolean) -> Unit)? = null
    ): Job {
        cancelPolling()
        _isPolling.value = true

        val job = scope.launch {
            var attempts = 0
            try {
                while (isActive && attempts < maxAttempts) {
                    attempts++
                    val check = checkPaymentStatus(transactionId)
                    val status = check.status
                    val payment = check.payment

                    onUpdate?.invoke(status, payment, attempts)
                    _events.emit(
                        BillingEvent.PaymentPollUpdate(
                            transactionId = transactionId,
                            status = status,
                            payment = payment,
                            attempt = attempts
                        )
                    )

                    if (status in setOf("completed", "failed", "expired")) {
                        _isPolling.value = false
                        onComplete?.invoke(status, payment, attempts, false)
                        _events.emit(
                            BillingEvent.PaymentPollComplete(
                                transactionId = transactionId,
                                status = status,
                                payment = payment,
                                attempts = attempts,
                                timedOut = false
                            )
                        )
                        return@launch
                    }

                    if (attempts < maxAttempts) {
                        delay(intervalMs)
                    }
                }

                if (isActive) {
                    _isPolling.value = false
                    val finalPayment = paymentStatusMap[transactionId]
                    onComplete?.invoke(finalPayment?.status ?: "pending", finalPayment, attempts, true)
                    _events.emit(
                        BillingEvent.PaymentPollComplete(
                            transactionId = transactionId,
                            status = finalPayment?.status ?: "pending",
                            payment = finalPayment,
                            attempts = attempts,
                            timedOut = true
                        )
                    )
                }
            } finally {
                _isPolling.value = false
            }
        }
        activePollJob = job
        return job
    }

    fun cancelPolling() {
        activePollJob?.cancel()
        activePollJob = null
        _isPolling.value = false
    }

    // ==================== MANUAL M-PESA CLAIM & PENDING QUERIES ====================

    suspend fun claimManualPayment(
        mpesaCode: String? = null,
        phoneNumber: String? = null
    ): JsonObject = withContext(Dispatchers.IO) {
        requireOnline()
        if (!accountRepo.isTokenValid()) throw IllegalStateException("Not authenticated")

        val payload = buildJsonObject {
            if (!mpesaCode.isNullOrBlank()) {
                put("mpesaCode", mpesaCode.trim().uppercase(Locale.US))
            }
            if (!phoneNumber.isNullOrBlank()) {
                put("phoneNumber", validatePhoneNumber(phoneNumber) ?: phoneNumber.trim())
            }
        }

        val result = executeAuthenticatedAction(
            functionPath = "payments/actions:claimManualPayment",
            extraArgs = payload
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                extractErrorMessage(result, "Failed to claim payment")
            )
        }

        refreshSubscription()
        result["data"]?.jsonObject ?: JsonObject(emptyMap())
    }

    suspend fun getPendingPayments(phoneNumber: String): JsonArray = withContext(Dispatchers.IO) {
        if (!accountRepo.isTokenValid()) throw IllegalStateException("Not authenticated")
        val normalized = validatePhoneNumber(phoneNumber) ?: phoneNumber.trim()

        return@withContext try {
            val result = executeAuthenticatedAction(
                functionPath = "payments/queries:getPendingPaymentsByPhone",
                extraArgs = buildJsonObject { put("phoneNumber", normalized) }
            )
            if (result["success"]?.jsonPrimitive?.booleanOrNull == true) {
                result["data"] as? JsonArray ?: buildJsonArray {}
            } else {
                buildJsonArray {}
            }
        } catch (_: Exception) {
            buildJsonArray {}
        }
    }

    // ==================== IDEMPOTENT SUCCESS & RECEIPT PIPELINE ====================

    /**
     * Runs strictly once per completed transaction:
     *  1. Force-refreshes subscription from Convex for authoritative `expiryDate`.
     *  2. Builds formatted [ReceiptPayload].
     *  3. Saves receipt snapshot into payment history & emits [BillingEvent.PaymentCompleted].
     */
    suspend fun handleSuccessfulPayment(transactionId: String): ReceiptPayload? =
        receiptMutex.withLock {
            val current = paymentStatusMap[transactionId] ?: return@withLock null
            if (current.receiptHandled && current.receiptPayload != null) {
                return@withLock current.receiptPayload
            }

            val freshSub = runCatching { refreshSubscription() }.getOrNull()
                ?: runCatching { getSubscription() }.getOrNull()

            val updatedExpiry = freshSub?.expiryDate ?: current.expiryDate
            val withExpiry = current.copy(
                receiptHandled = true,
                expiryDate = updatedExpiry
            )

            val payload = buildReceiptPayload(withExpiry, freshSub)
            val finalized = withExpiry.copy(receiptPayload = payload)

            paymentStatusMap[transactionId] = finalized
            upsertHistoryRecord(finalized)
            savePaymentHistoryToDisk()

            _events.emit(BillingEvent.PaymentCompleted(payload))
            payload
        }

    fun buildReceiptPayload(
        payment: PaymentRecord,
        subscriptionData: NormalizedSubscription?
    ): ReceiptPayload {
        val devices = if (payment.deviceCount > 0) {
            payment.deviceCount
        } else {
            subscriptionData?.maxDevices ?: 1
        }

        val deviceLabel = when {
            devices <= 1 -> "1 device · 📱"
            devices == 2 -> "2 devices · 📱 + 💻"
            else -> "$devices devices"
        }

        val expiry = payment.expiryDate ?: subscriptionData?.expiryDate
        val completedAt = payment.completedAt
            ?: SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(Date())

        val formattedAmount = NumberFormat.getNumberInstance(Locale.US)
            .format(payment.amount.roundToLong())

        val dateLabel = runCatching {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            val parsed = iso.parse(completedAt)
            if (parsed != null) {
                SimpleDateFormat("MMM d, yyyy h:mm a", Locale.US).format(parsed)
            } else {
                completedAt
            }
        }.getOrDefault(completedAt)

        val expiryLabel = if (expiry != null && expiry > 0L) {
            SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(expiry))
        } else {
            "—"
        }

        return ReceiptPayload(
            transactionId = payment.id,
            paymentId = payment.paymentId,
            mpesaReceipt = payment.mpesaReceipt,
            status = payment.status,
            amount = payment.amount,
            amountLabel = "KES $formattedAmount",
            planId = payment.plan,
            planName = payment.planName.ifBlank { humanPlanName(payment.plan) },
            durationText = payment.durationText,
            phoneNumber = payment.phoneNumber,
            phoneDisplay = formatPhoneDisplay(payment.phoneNumber),
            completedAt = completedAt,
            dateLabel = dateLabel,
            devices = devices,
            deviceLabel = deviceLabel,
            expiryDate = expiry,
            expiryLabel = expiryLabel
        )
    }

    /**
     * Generates clean printable HTML for a receipt and forwards it to [receiptPdfPrinterHook]
     * (wired to SilentPdfPrinter / PrintDocumentAdapter) if registered.
     */
    fun generateReceiptHtml(transactionId: String): String? {
        val payment = paymentStatusMap[transactionId] ?: return null
        val completedLabel = payment.completedAt ?: "Pending"
        return """
            <html><head><title>Receipt</title><style>
            body{font-family:Arial,sans-serif;margin:20px;color:#111}
            .row{display:flex;justify-content:space-between;margin:8px 0}
            .label{font-weight:bold}
            </style></head>
            <body><div class="receipt">
            <h2>MedVix</h2><h3>Payment Receipt</h3><p>${payment.id}</p>
            <div class="row"><span class="label">Date:</span><span>$completedLabel</span></div>
            <div class="row"><span class="label">Amount:</span><span>KES ${String.format(Locale.US, "%.2f", payment.amount)}</span></div>
            <div class="row"><span class="label">Plan:</span><span>${payment.plan.uppercase(Locale.US)}</span></div>
            <div class="row"><span class="label">Devices:</span><span>${payment.deviceCount}</span></div>
            <div class="row"><span class="label">Phone:</span><span>${formatPhoneDisplay(payment.phoneNumber)}</span></div>
            <div class="row"><span class="label">M-Pesa Receipt:</span><span>${payment.mpesaReceipt ?: "N/A"}</span></div>
            <div class="row"><span class="label">Status:</span><span style="color:green;font-weight:bold">${payment.status.uppercase(Locale.US)}</span></div>
            <p>Thank you for your payment!</p>
            </div></body></html>
        """.trimIndent()
    }

    fun printReceipt(transactionId: String): Boolean {
        val html = generateReceiptHtml(transactionId) ?: return false
        val hook = receiptPdfPrinterHook ?: return false
        hook.printReceiptHtml(transactionId, html)
        return true
    }

    // ==================== PAYMENT HISTORY, METHODS & TAX HELPERS ====================

    fun getPaymentMethods(): List<PaymentMethodInfo> = listOf(
        PaymentMethodInfo(
            id = "mpesa",
            name = "M-Pesa",
            description = "Mobile money payment",
            icon = "💰",
            available = true
        ),
        PaymentMethodInfo(
            id = "cash",
            name = "Cash",
            description = "Manual cash payment (Buy Goods Till)",
            icon = "💵",
            available = true
        )
    )

    fun calculateTaxAndFees(amount: Double): TaxBreakdown {
        val vatRate = 0.16
        val vat = amount * vatRate
        return TaxBreakdown(
            subtotal = amount,
            vat = vat,
            vatRate = vatRate,
            total = amount + vat,
            currency = "KES",
            items = listOf(
                "Subscription" to amount,
                "VAT (16%)" to vat
            )
        )
    }

    fun getPaymentHistory(limit: Int = 20): List<PaymentRecord> {
        synchronized(historyLock) {
            return paymentHistoryList
                .sortedByDescending { it.initiatedAt }
                .take(limit)
        }
    }

    fun getPaymentSummary(): PaymentSummary {
        val snapshot = synchronized(historyLock) { paymentHistoryList.toList() }
        val total = snapshot.size
        val completedRecords = snapshot.filter { it.status == "completed" }
        val completed = completedRecords.size
        val pending = snapshot.count { it.status == "pending" }
        val failed = snapshot.count { it.status == "failed" || it.status == "expired" }
        val totalAmount = completedRecords.sumOf { it.amount }
        return PaymentSummary(
            total = total,
            completed = completed,
            pending = pending,
            failed = failed,
            totalAmount = totalAmount,
            averageAmount = if (completed > 0) totalAmount / completed else 0.0
        )
    }

    suspend fun clearPaymentData() = withContext(Dispatchers.IO) {
        paymentStatusMap.clear()
        synchronized(historyLock) {
            paymentHistoryList.clear()
        }
        prefs.setPaymentHistoryJson(null)
        prefs.setCurrentTransaction(null)
    }

    // ==================== INTERNAL HELPERS ====================

    private suspend fun loadPaymentHistoryFromDisk() {
        val raw = prefs.getPaymentHistoryJson() ?: return
        val loaded = runCatching {
            json.decodeFromString<List<PaymentRecord>>(raw)
        }.getOrNull() ?: return

        synchronized(historyLock) {
            paymentHistoryList.clear()
            paymentHistoryList.addAll(loaded)
        }
        for (item in loaded) {
            paymentStatusMap[item.id] = item
        }
    }

    private suspend fun savePaymentHistoryToDisk() {
        val serialized = synchronized(historyLock) {
            runCatching { json.encodeToString(paymentHistoryList) }.getOrNull()
        } ?: return
        runCatching { prefs.setPaymentHistoryJson(serialized) }
    }

    private fun upsertHistoryRecord(record: PaymentRecord) {
        synchronized(historyLock) {
            val idx = paymentHistoryList.indexOfFirst { it.id == record.id }
            if (idx != -1) {
                paymentHistoryList[idx] = record
            } else {
                paymentHistoryList.add(0, record)
            }
        }
    }

    private fun parseNormalizedSubscriptionFromEntity(entity: SubscriptionEntity): NormalizedSubscription {
        val rawObj = runCatching { json.parseToJsonElement(entity.rawJson).jsonObject }.getOrNull()
        val devicesJson = (rawObj?.get("devices") as? JsonArray)?.toString() ?: "[]"
        return NormalizedSubscription(
            id = entity.id,
            plan = entity.plan,
            isActive = entity.isActive,
            expiryDate = entity.expiryDate ?: 0L,
            status = entity.status,
            startDate = entity.startDate,
            autoRenew = entity.autoRenew,
            paymentMethod = entity.paymentMethod,
            maxDevices = entity.maxDevices,
            hasTwoDeviceDiscount = entity.hasTwoDeviceDiscount,
            devicesUsed = entity.devicesUsed,
            devicesJson = devicesJson
        )
    }

    private fun parseNormalizedSubscriptionFromJson(obj: JsonObject): NormalizedSubscription {
        return NormalizedSubscription(
            id = obj["_id"]?.jsonPrimitive?.contentOrNull ?: "sub_cached",
            plan = obj["plan"]?.jsonPrimitive?.contentOrNull ?: "free",
            isActive = obj["isActive"]?.jsonPrimitive?.booleanOrNull ?: false,
            expiryDate = obj["expiryDate"]?.jsonPrimitive?.longOrNull ?: 0L,
            status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "expired",
            startDate = obj["startDate"]?.jsonPrimitive?.longOrNull,
            autoRenew = obj["autoRenew"]?.jsonPrimitive?.booleanOrNull ?: false,
            paymentMethod = obj["paymentMethod"]?.jsonPrimitive?.contentOrNull,
            maxDevices = obj["maxDevices"]?.jsonPrimitive?.intOrNull ?: 1,
            hasTwoDeviceDiscount = obj["hasTwoDeviceDiscount"]?.jsonPrimitive?.booleanOrNull ?: false,
            devicesUsed = obj["devicesUsed"]?.jsonPrimitive?.intOrNull ?: 0,
            devicesJson = (obj["devices"] as? JsonArray)?.toString() ?: "[]"
        )
    }

    private suspend fun executeAuthenticatedAction(
        functionPath: String,
        extraArgs: JsonObject
    ): JsonObject {
        val token = prefs.getAccessToken() ?: throw IllegalStateException("Not authenticated")
        val firstResult = callConvexAction(
            functionPath = functionPath,
            args = buildJsonObject {
                extraArgs.forEach { (k, v) -> put(k, v) }
                put("token", token)
            }
        )

        if (isTokenFailurePayload(firstResult)) {
            val refreshed = accountRepo.refreshSession()
            if (!refreshed.isNullOrBlank()) {
                return callConvexAction(
                    functionPath = functionPath,
                    args = buildJsonObject {
                        extraArgs.forEach { (k, v) -> put(k, v) }
                        put("token", refreshed)
                    }
                )
            } else {
                accountRepo.logout()
                throw IllegalStateException("Session expired.")
            }
        }
        return firstResult
    }

    private suspend fun callConvexAction(
        functionPath: String,
        args: JsonObject
    ): JsonObject {
        val element = SyncManager.getInstance().callConvex(
            type = SyncManager.ConvexEndpointType.ACTION,
            functionPath = functionPath,
            args = args
        )
        return element as? JsonObject ?: JsonObject(emptyMap())
    }

    private suspend fun callConvexQuery(
        functionPath: String,
        args: JsonObject
    ): JsonObject {
        val element = SyncManager.getInstance().callConvex(
            type = SyncManager.ConvexEndpointType.QUERY,
            functionPath = functionPath,
            args = args
        )
        return element as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun isTokenFailurePayload(result: JsonObject): Boolean {
        if (result["success"]?.jsonPrimitive?.booleanOrNull == true) return false
        val err = result["error"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
        val msg = result["message"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
        return err in setOf("invalid_token", "session_revoked", "session_expired") ||
            isTokenErrorMessage(msg)
    }

    private fun isTokenErrorMessage(message: String): Boolean {
        val lower = message.lowercase(Locale.US)
        return TOKEN_ERROR_SIGNATURES.any { sig -> lower.contains(sig) }
    }

    private fun extractErrorMessage(
        result: JsonObject,
        fallback: String = "An unknown error occurred"
    ): String {
        return result["data"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?: result["message"]?.jsonPrimitive?.contentOrNull
            ?: fallback
    }

    private fun humanPlanName(planId: String): String {
        if (planId.isBlank()) return "Subscription"
        return planId.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString()
        }
    }

    private fun formatNumber(value: Double): String {
        return NumberFormat.getNumberInstance(Locale.US).format(value.roundToLong())
    }

    private fun isOnline(): Boolean {
        return runCatching { SyncManager.getInstance().isOnline.value }.getOrDefault(false)
    }

    private fun requireOnline() {
        if (!isOnline()) {
            throw IllegalStateException("You need to be online to perform this action.")
        }
    }
}