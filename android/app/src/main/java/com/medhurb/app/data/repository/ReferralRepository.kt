package com.medhurb.app.data.repository

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.local.prefs.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Native Kotlin repository replacing legacy referral.js.
 *
 * Handles:
 *  - Pending referral attribution code persistence (30-day TTL)
 *  - Server validation (`referrals/queries:validateReferralCode`)
 *  - User & Agent dashboards with per-user offline caching in AppPreferences
 *  - M-PESA withdrawal validation (min KSh 100, 254 normalization) & mutations
 *  - Native referral link generation, clipboard copy, and Android share sheet
 */
class ReferralRepository(
    context: Context,
    private val appPreferences: AppPreferences,
    private val accountRepository: AccountRepository,
    private val networkMonitor: NetworkMonitor,
    private val convexUrl: String = DEFAULT_CONVEX_URL,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val nowProvider: () -> Long = System::currentTimeMillis
) {

    enum class ValidationStatus {
        VALID,
        INVALID,
        NETWORK_ERROR
    }

    data class ReferralValidationResult(
        val status: ValidationStatus,
        val valid: Boolean,
        val code: String,
        val referrerName: String? = null,
        val isAgent: Boolean = false,
        val errorMessage: String? = null
    )

    data class ReferralEntry(
        val id: String? = null,
        val referredName: String? = null,
        val referredEmail: String? = null,
        val status: String = "pending",
        val commissionKes: Double = 0.0,
        val createdAtMs: Long = 0L
    )

    data class WithdrawalEntry(
        val id: String? = null,
        val amountKes: Double = 0.0,
        val phoneNumber: String? = null,
        val status: String = "pending",
        val requestedAtMs: Long = 0L,
        val reference: String? = null
    )

    data class ReferralDashboard(
        val referralCode: String = "",
        val isAgent: Boolean = false,
        val totalReferrals: Int = 0,
        val activeReferrals: Int = 0,
        val totalEarnedKes: Double = 0.0,
        val availableBalanceKes: Double = 0.0,
        val pendingBalanceKes: Double = 0.0,
        val commissionRate: Double = 0.0,
        val referrals: List<ReferralEntry> = emptyList(),
        val withdrawals: List<WithdrawalEntry> = emptyList(),
        val fetchedAtMs: Long = 0L,
        val fromCache: Boolean = false,
        val rawJson: String = "{}"
    )

    data class AgentDashboard(
        val agentCode: String = "",
        val totalReferrals: Int = 0,
        val activeReferrals: Int = 0,
        val convertedSubscribers: Int = 0,
        val totalEarnedKes: Double = 0.0,
        val availableBalanceKes: Double = 0.0,
        val pendingBalanceKes: Double = 0.0,
        val commissionRate: Double = 0.0,
        val tier: String? = null,
        val referrals: List<ReferralEntry> = emptyList(),
        val withdrawals: List<WithdrawalEntry> = emptyList(),
        val fetchedAtMs: Long = 0L,
        val fromCache: Boolean = false,
        val rawJson: String = "{}"
    )

    data class WithdrawalRequestResult(
        val success: Boolean,
        val normalizedPhone: String,
        val amountKes: Double,
        val withdrawalId: String? = null,
        val message: String? = null
    )

    sealed class ReferralResult<out T> {
        data class Success<T>(val data: T) : ReferralResult<T>()
        data class Error(
            val message: String,
            val isOffline: Boolean = false,
            val isAuthError: Boolean = false
        ) : ReferralResult<Nothing>()
    }

    companion object {
        const val DEFAULT_CONVEX_URL = "https://grateful-quail-110.convex.cloud"
        const val REFERRAL_WEB_BASE_URL = "https://medvix.co.ke/"
        const val PLAY_STORE_PACKAGE_ID = "com.medhurb.app"

        const val QUERY_VALIDATE_CODE = "referrals/queries:validateReferralCode"
        const val QUERY_REFERRAL_DASHBOARD = "referrals/queries:getReferralDashboard"
        const val QUERY_AGENT_DASHBOARD = "referrals/queries:getAgentDashboard"
        const val MUTATION_REQUEST_WITHDRAWAL = "referrals/mutations:requestWithdrawal"

        const val MIN_WITHDRAWAL_KES = 100.0
        private const val PENDING_CODE_TTL_MS = 30L * 24L * 60L * 60L * 1000L

        private const val KEY_PENDING_CODE = "medvix.referral.pendingCode.v1"
        private const val KEY_PENDING_SAVED_AT = "medvix.referral.pendingSavedAt.v1"
        private const val KEY_USER_DASHBOARD_PREFIX = "medvix.referral.dashboard.v1."
        private const val KEY_AGENT_DASHBOARD_PREFIX = "medvix.referral.agentDashboard.v1."

        private val CODE_SANITIZE_REGEX = Regex("[^A-Za-z0-9_-]")
        private val KE_PHONE_254_REGEX = Regex("^254[17]\\d{8}$")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        /**
         * Normalizes Kenyan mobile numbers to `254XXXXXXXXX` format for M-PESA payouts.
         * Accepts `07...`, `01...`, `7...`, `1...`, `+254...`, or `254...`.
         * Returns null if invalid.
         */
        fun normalizeKenyanPhoneNumber(raw: String): String? {
            val cleaned = raw.trim()
                .replace(" ", "")
                .replace("-", "")
                .replace("(", "")
                .replace(")", "")
                .removePrefix("+")

            if (!cleaned.all { it.isDigit() }) return null

            val normalized = when {
                cleaned.length == 10 && (cleaned.startsWith("07") || cleaned.startsWith("01")) ->
                    "254" + cleaned.substring(1)
                cleaned.length == 9 && (cleaned.startsWith("7") || cleaned.startsWith("1")) ->
                    "254$cleaned"
                cleaned.length == 12 && cleaned.startsWith("254") ->
                    cleaned
                else -> return null
            }

            return normalized.takeIf { KE_PHONE_254_REGEX.matches(it) }
        }
    }

    private val appContext = context.applicationContext
    private val normalizedConvexUrl = convexUrl.trimEnd('/')
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val _pendingReferralCode = MutableStateFlow(readValidPendingCodeFromPrefs())
    val pendingReferralCode: StateFlow<String?> = _pendingReferralCode.asStateFlow()

    private val _referralDashboard = MutableStateFlow<ReferralDashboard?>(null)
    val referralDashboard: StateFlow<ReferralDashboard?> = _referralDashboard.asStateFlow()

    private val _agentDashboard = MutableStateFlow<AgentDashboard?>(null)
    val agentDashboard: StateFlow<AgentDashboard?> = _agentDashboard.asStateFlow()

    // ==================== PENDING REFERRAL CODE ====================

    fun savePendingReferralCode(code: String) {
        val clean = sanitizeCode(code) ?: return
        appPreferences.setString(KEY_PENDING_CODE, clean)
        appPreferences.setLong(KEY_PENDING_SAVED_AT, nowProvider())
        _pendingReferralCode.value = clean
    }

    fun getPendingReferralCode(): String? {
        val code = readValidPendingCodeFromPrefs()
        if (_pendingReferralCode.value != code) {
            _pendingReferralCode.value = code
        }
        return code
    }

    fun consumePendingReferralCode(): String? {
        val code = getPendingReferralCode()
        if (code != null) clearPendingReferralCode()
        return code
    }

    fun clearPendingReferralCode() {
        appPreferences.remove(KEY_PENDING_CODE)
        appPreferences.remove(KEY_PENDING_SAVED_AT)
        _pendingReferralCode.value = null
    }

    private fun readValidPendingCodeFromPrefs(): String? {
        val stored = appPreferences.getString(KEY_PENDING_CODE, null)
            ?.let(::sanitizeCode)
            ?: return null

        val savedAt = appPreferences.getLong(KEY_PENDING_SAVED_AT, 0L)
        if (savedAt > 0L && (nowProvider() - savedAt) > PENDING_CODE_TTL_MS) {
            appPreferences.remove(KEY_PENDING_CODE)
            appPreferences.remove(KEY_PENDING_SAVED_AT)
            return null
        }
        return stored
    }

    private fun sanitizeCode(raw: String): String? {
        val trimmed = raw.trim().replace(CODE_SANITIZE_REGEX, "")
        return trimmed.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)
    }

    // ==================== CODE VALIDATION ====================

    /**
     * Boolean contract matched directly to MedvixAppCoordinator.
     *
     * Returns `false` ONLY when the server definitively rejects the code (so the
     * coordinator clears invalid codes). On transient offline/network errors it
     * returns `true` to avoid discarding a legitimate attribution code.
     */
    suspend fun validateReferralCode(code: String): Boolean {
        val result = validateReferralCodeDetailed(code)
        return result.status != ValidationStatus.INVALID
    }

    suspend fun validateReferralCodeDetailed(code: String): ReferralValidationResult =
        withContext(Dispatchers.IO) {
            val clean = sanitizeCode(code)
                ?: return@withContext ReferralValidationResult(
                    status = ValidationStatus.INVALID,
                    valid = false,
                    code = "",
                    errorMessage = "Referral code is empty or invalid."
                )

            if (!networkMonitor.checkCurrentConnectivity()) {
                return@withContext ReferralValidationResult(
                    status = ValidationStatus.NETWORK_ERROR,
                    valid = false,
                    code = clean,
                    errorMessage = "Offline — unable to validate referral code right now."
                )
            }

            val args = buildJsonObject {
                put("referralCode", clean)
            }

            when (val call = convexQuery(QUERY_VALIDATE_CODE, args)) {
                is RpcResult.Ok -> {
                    val obj = call.value as? JsonObject
                        ?: return@withContext ReferralValidationResult(
                            status = ValidationStatus.INVALID,
                            valid = false,
                            code = clean,
                            errorMessage = "Unexpected validation response."
                        )

                    val isValid = obj.optBoolean("valid") == true
                    val referrerName = obj.optString("referrerName")
                    val isAgent = obj.optBoolean("isAgent") == true
                    val errorMsg = obj.optString("error") ?: obj.optString("message")

                    ReferralValidationResult(
                        status = if (isValid) ValidationStatus.VALID else ValidationStatus.INVALID,
                        valid = isValid,
                        code = clean,
                        referrerName = referrerName,
                        isAgent = isAgent,
                        errorMessage = if (isValid) null else (errorMsg ?: "Invalid referral code.")
                    )
                }

                is RpcResult.Failure -> {
                    ReferralValidationResult(
                        status = ValidationStatus.NETWORK_ERROR,
                        valid = false,
                        code = clean,
                        errorMessage = call.message
                    )
                }
            }
        }

    // ==================== DASHBOARDS (WITH OFFLINE CACHE) ====================

    suspend fun getReferralDashboard(forceRefresh: Boolean = false): ReferralResult<ReferralDashboard> =
        withContext(Dispatchers.IO) {
            val userId = accountRepository.getCurrentUserId()
            val token = accountRepository.getAccessToken()
            if (token.isNullOrBlank()) {
                return@withContext ReferralResult.Error(
                    message = "Please sign in to view your referral dashboard.",
                    isAuthError = true
                )
            }

            val cached = readCachedUserDashboard(userId)
            if (!forceRefresh && cached != null && !networkMonitor.checkCurrentConnectivity()) {
                _referralDashboard.value = cached
                return@withContext ReferralResult.Success(cached)
            }

            if (!networkMonitor.checkCurrentConnectivity()) {
                return@withContext if (cached != null) {
                    _referralDashboard.value = cached
                    ReferralResult.Success(cached)
                } else {
                    ReferralResult.Error(
                        message = "You are offline and no cached referral dashboard is available.",
                        isOffline = true
                    )
                }
            }

            val args = buildJsonObject { put("token", token) }
            when (val call = convexQuery(QUERY_REFERRAL_DASHBOARD, args)) {
                is RpcResult.Ok -> {
                    val obj = call.value as? JsonObject
                        ?: return@withContext ReferralResult.Error("Invalid referral dashboard response.")
                    val fetchedAt = nowProvider()
                    val parsed = parseReferralDashboard(obj, fetchedAt, fromCache = false)
                    cacheUserDashboard(userId, obj, fetchedAt)
                    _referralDashboard.value = parsed
                    ReferralResult.Success(parsed)
                }

                is RpcResult.Failure -> {
                    if (cached != null) {
                        _referralDashboard.value = cached
                        ReferralResult.Success(cached)
                    } else {
                        ReferralResult.Error(call.message)
                    }
                }
            }
        }

    suspend fun getAgentDashboard(forceRefresh: Boolean = false): ReferralResult<AgentDashboard> =
        withContext(Dispatchers.IO) {
            val userId = accountRepository.getCurrentUserId()
            val token = accountRepository.getAccessToken()
            if (token.isNullOrBlank()) {
                return@withContext ReferralResult.Error(
                    message = "Please sign in to view your agent dashboard.",
                    isAuthError = true
                )
            }

            val cached = readCachedAgentDashboard(userId)
            if (!forceRefresh && cached != null && !networkMonitor.checkCurrentConnectivity()) {
                _agentDashboard.value = cached
                return@withContext ReferralResult.Success(cached)
            }

            if (!networkMonitor.checkCurrentConnectivity()) {
                return@withContext if (cached != null) {
                    _agentDashboard.value = cached
                    ReferralResult.Success(cached)
                } else {
                    ReferralResult.Error(
                        message = "You are offline and no cached agent dashboard is available.",
                        isOffline = true
                    )
                }
            }

            val args = buildJsonObject { put("token", token) }
            when (val call = convexQuery(QUERY_AGENT_DASHBOARD, args)) {
                is RpcResult.Ok -> {
                    val obj = call.value as? JsonObject
                        ?: return@withContext ReferralResult.Error("Invalid agent dashboard response.")
                    val fetchedAt = nowProvider()
                    val parsed = parseAgentDashboard(obj, fetchedAt, fromCache = false)
                    cacheAgentDashboard(userId, obj, fetchedAt)
                    _agentDashboard.value = parsed
                    ReferralResult.Success(parsed)
                }

                is RpcResult.Failure -> {
                    if (cached != null) {
                        _agentDashboard.value = cached
                        ReferralResult.Success(cached)
                    } else {
                        ReferralResult.Error(call.message)
                    }
                }
            }
        }

    fun clearCachedDashboards(userId: String? = accountRepository.getCurrentUserId()) {
        if (!userId.isNullOrBlank()) {
            appPreferences.remove(userDashboardCacheKey(userId))
            appPreferences.remove(agentDashboardCacheKey(userId))
        }
        _referralDashboard.value = null
        _agentDashboard.value = null
    }

    // ==================== M-PESA WITHDRAWAL ====================

    suspend fun requestWithdrawal(
        amountKes: Double,
        phoneNumber: String
    ): ReferralResult<WithdrawalRequestResult> = withContext(Dispatchers.IO) {
        val token = accountRepository.getAccessToken()
        if (token.isNullOrBlank()) {
            return@withContext ReferralResult.Error(
                message = "Please sign in to request a withdrawal.",
                isAuthError = true
            )
        }

        if (amountKes.isNaN() || amountKes.isInfinite() || amountKes < MIN_WITHDRAWAL_KES) {
            return@withContext ReferralResult.Error(
                message = "Minimum withdrawal amount is KSh ${MIN_WITHDRAWAL_KES.toInt()}."
            )
        }

        val normalizedPhone = normalizeKenyanPhoneNumber(phoneNumber)
            ?: return@withContext ReferralResult.Error(
                message = "Enter a valid Kenyan M-PESA number (e.g. 0712345678 or 254712345678)."
            )

        if (!networkMonitor.checkCurrentConnectivity()) {
            return@withContext ReferralResult.Error(
                message = "Internet connection required to submit a withdrawal request.",
                isOffline = true
            )
        }

        val args = buildJsonObject {
            put("token", token)
            put("amount", amountKes)
            put("phoneNumber", normalizedPhone)
        }

        when (val call = convexMutation(MUTATION_REQUEST_WITHDRAWAL, args)) {
            is RpcResult.Ok -> {
                val obj = call.value as? JsonObject
                val success = obj?.optBoolean("success") == true
                val message = obj?.optString("message") ?: obj?.optString("error")
                val withdrawalId = obj?.optString("withdrawalId") ?: obj?.optString("id")

                if (success) {
                    ReferralResult.Success(
                        WithdrawalRequestResult(
                            success = true,
                            normalizedPhone = normalizedPhone,
                            amountKes = amountKes,
                            withdrawalId = withdrawalId,
                            message = message ?: "Withdrawal request submitted."
                        )
                    )
                } else {
                    ReferralResult.Error(message ?: "Withdrawal request could not be completed.")
                }
            }

            is RpcResult.Failure -> ReferralResult.Error(call.message)
        }
    }

    // ==================== LINKS, CLIPBOARD & SHARE SHEET ====================

    fun buildReferralLink(referralCode: String): String {
        val clean = sanitizeCode(referralCode).orEmpty()
        if (clean.isEmpty()) return REFERRAL_WEB_BASE_URL
        val encoded = URLEncoder.encode(clean, "UTF-8")
        return "$REFERRAL_WEB_BASE_URL?ref=$encoded"
    }

    fun buildPlayStoreReferralLink(referralCode: String): String {
        val clean = sanitizeCode(referralCode).orEmpty()
        val base = "https://play.google.com/store/apps/details?id=$PLAY_STORE_PACKAGE_ID"
        if (clean.isEmpty()) return base
        val encodedReferrer = URLEncoder.encode("ref=$clean", "UTF-8")
        return "$base&referrer=$encodedReferrer"
    }

    fun buildShareMessage(referralCode: String): String {
        val clean = sanitizeCode(referralCode).orEmpty()
        val link = buildReferralLink(clean)
        return if (clean.isNotEmpty()) {
            "Join me on MedVix for smart medical exam prep! Use my referral code $clean or open: $link"
        } else {
            "Join me on MedVix for smart medical exam prep: $link"
        }
    }

    fun copyReferralCode(code: String, label: String = "MedVix Referral Code"): Boolean {
        val clean = sanitizeCode(code) ?: return false
        return copyToClipboard(label, clean)
    }

    fun copyReferralLink(code: String, label: String = "MedVix Referral Link"): Boolean =
        copyToClipboard(label, buildReferralLink(code))

    fun shareReferralLink(
        context: Context,
        referralCode: String,
        chooserTitle: String = "Share MedVix referral"
    ): Boolean {
        return runCatching {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Join me on MedVix")
                putExtra(Intent.EXTRA_TEXT, buildShareMessage(referralCode))
            }
            val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    private fun copyToClipboard(label: String, text: String): Boolean {
        return runCatching {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
    }

    // ==================== CACHE HELPERS ====================

    private fun userDashboardCacheKey(userId: String): String = "$KEY_USER_DASHBOARD_PREFIX$userId"
    private fun agentDashboardCacheKey(userId: String): String = "$KEY_AGENT_DASHBOARD_PREFIX$userId"

    private fun cacheUserDashboard(userId: String?, rawObj: JsonObject, fetchedAtMs: Long) {
        if (userId.isNullOrBlank()) return
        val envelope = buildJsonObject {
            put("fetchedAtMs", fetchedAtMs)
            put("payload", rawObj)
        }
        appPreferences.setString(userDashboardCacheKey(userId), envelope.toString())
    }

    private fun readCachedUserDashboard(userId: String?): ReferralDashboard? {
        if (userId.isNullOrBlank()) return null
        val raw = appPreferences.getString(userDashboardCacheKey(userId), null) ?: return null
        val env = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val payload = env["payload"] as? JsonObject ?: return null
        val fetchedAt = env.optLong("fetchedAtMs") ?: 0L
        return parseReferralDashboard(payload, fetchedAt, fromCache = true)
    }

    private fun cacheAgentDashboard(userId: String?, rawObj: JsonObject, fetchedAtMs: Long) {
        if (userId.isNullOrBlank()) return
        val envelope = buildJsonObject {
            put("fetchedAtMs", fetchedAtMs)
            put("payload", rawObj)
        }
        appPreferences.setString(agentDashboardCacheKey(userId), envelope.toString())
    }

    private fun readCachedAgentDashboard(userId: String?): AgentDashboard? {
        if (userId.isNullOrBlank()) return null
        val raw = appPreferences.getString(agentDashboardCacheKey(userId), null) ?: return null
        val env = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val payload = env["payload"] as? JsonObject ?: return null
        val fetchedAt = env.optLong("fetchedAtMs") ?: 0L
        return parseAgentDashboard(payload, fetchedAt, fromCache = true)
    }

    // ==================== PARSING ====================

    private fun parseReferralDashboard(
        obj: JsonObject,
        fetchedAtMs: Long,
        fromCache: Boolean
    ): ReferralDashboard {
        val code = obj.optString("referralCode") ?: obj.optString("code").orEmpty()
        val isAgent = obj.optBoolean("isAgent") == true
        val totalReferrals = obj.optInt("totalReferrals") ?: obj.optInt("referralCount") ?: 0
        val activeReferrals = obj.optInt("activeReferrals") ?: obj.optInt("convertedCount") ?: 0
        val totalEarned = obj.optDouble("totalEarned") ?: obj.optDouble("totalEarnings") ?: obj.optDouble("earnings") ?: 0.0
        val availableBalance = obj.optDouble("availableBalance") ?: obj.optDouble("balance") ?: obj.optDouble("withdrawableBalance") ?: 0.0
        val pendingBalance = obj.optDouble("pendingBalance") ?: obj.optDouble("pendingEarnings") ?: 0.0
        val commissionRate = obj.optDouble("commissionRate") ?: 0.0

        return ReferralDashboard(
            referralCode = code,
            isAgent = isAgent,
            totalReferrals = totalReferrals,
            activeReferrals = activeReferrals,
            totalEarnedKes = totalEarned,
            availableBalanceKes = availableBalance,
            pendingBalanceKes = pendingBalance,
            commissionRate = commissionRate,
            referrals = parseReferralList(obj.optArray("referrals") ?: obj.optArray("recentReferrals")),
            withdrawals = parseWithdrawalList(obj.optArray("withdrawals") ?: obj.optArray("payouts")),
            fetchedAtMs = fetchedAtMs,
            fromCache = fromCache,
            rawJson = obj.toString()
        )
    }

    private fun parseAgentDashboard(
        obj: JsonObject,
        fetchedAtMs: Long,
        fromCache: Boolean
    ): AgentDashboard {
        val code = obj.optString("agentCode") ?: obj.optString("referralCode") ?: obj.optString("code").orEmpty()
        val totalReferrals = obj.optInt("totalReferrals") ?: obj.optInt("referralCount") ?: 0
        val activeReferrals = obj.optInt("activeReferrals") ?: 0
        val converted = obj.optInt("convertedSubscribers") ?: obj.optInt("convertedCount") ?: activeReferrals
        val totalEarned = obj.optDouble("totalEarned") ?: obj.optDouble("totalEarnings") ?: obj.optDouble("earnings") ?: 0.0
        val availableBalance = obj.optDouble("availableBalance") ?: obj.optDouble("balance") ?: 0.0
        val pendingBalance = obj.optDouble("pendingBalance") ?: obj.optDouble("pendingEarnings") ?: 0.0
        val commissionRate = obj.optDouble("commissionRate") ?: 0.0
        val tier = obj.optString("tier") ?: obj.optString("level")

        return AgentDashboard(
            agentCode = code,
            totalReferrals = totalReferrals,
            activeReferrals = activeReferrals,
            convertedSubscribers = converted,
            totalEarnedKes = totalEarned,
            availableBalanceKes = availableBalance,
            pendingBalanceKes = pendingBalance,
            commissionRate = commissionRate,
            tier = tier,
            referrals = parseReferralList(obj.optArray("referrals") ?: obj.optArray("recentReferrals")),
            withdrawals = parseWithdrawalList(obj.optArray("withdrawals") ?: obj.optArray("payouts")),
            fetchedAtMs = fetchedAtMs,
            fromCache = fromCache,
            rawJson = obj.toString()
        )
    }

    private fun parseReferralList(arr: JsonArray?): List<ReferralEntry> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            ReferralEntry(
                id = obj.optString("_id") ?: obj.optString("id"),
                referredName = obj.optString("referredName") ?: obj.optString("name") ?: obj.optString("userName"),
                referredEmail = obj.optString("referredEmail") ?: obj.optString("email"),
                status = obj.optString("status") ?: "pending",
                commissionKes = obj.optDouble("commission") ?: obj.optDouble("commissionAmount") ?: obj.optDouble("amount") ?: 0.0,
                createdAtMs = obj.optLong("_creationTime") ?: obj.optLong("createdAt") ?: 0L
            )
        }
    }

    private fun parseWithdrawalList(arr: JsonArray?): List<WithdrawalEntry> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            WithdrawalEntry(
                id = obj.optString("_id") ?: obj.optString("id"),
                amountKes = obj.optDouble("amount") ?: obj.optDouble("amountKes") ?: 0.0,
                phoneNumber = obj.optString("phoneNumber") ?: obj.optString("phone"),
                status = obj.optString("status") ?: "pending",
                requestedAtMs = obj.optLong("requestedAt") ?: obj.optLong("_creationTime") ?: obj.optLong("createdAt") ?: 0L,
                reference = obj.optString("reference") ?: obj.optString("mpesaReceipt")
            )
        }
    }

    // ==================== CONVEX RPC HELPERS ====================

    private sealed class RpcResult {
        data class Ok(val value: JsonElement) : RpcResult()
        data class Failure(val message: String) : RpcResult()
    }

    private fun convexQuery(path: String, args: JsonObject): RpcResult =
        executeConvexRpc("/api/query", path, args)

    private fun convexMutation(path: String, args: JsonObject): RpcResult =
        executeConvexRpc("/api/mutation", path, args)

    private fun executeConvexRpc(endpoint: String, path: String, args: JsonObject): RpcResult {
        val body = buildJsonObject {
            put("path", path)
            put("args", args)
            put("format", "json")
        }.toString()

        val request = Request.Builder()
            .url("$normalizedConvexUrl$endpoint")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json")
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val serverMsg = runCatching {
                        val errObj = json.parseToJsonElement(rawBody) as? JsonObject
                        errObj?.optString("errorMessage") ?: errObj?.optString("error")
                    }.getOrNull()
                    return RpcResult.Failure(serverMsg ?: "Server error (${response.code}).")
                }

                val parsed = runCatching { json.parseToJsonElement(rawBody) }.getOrNull()
                    ?: return RpcResult.Failure("Invalid JSON returned by server.")

                if (parsed is JsonObject && parsed.optString("status") == "error") {
                    val msg = parsed.optString("errorMessage") ?: parsed.optString("error") ?: "Request failed."
                    return RpcResult.Failure(msg)
                }

                val value = if (parsed is JsonObject && parsed.containsKey("value")) {
                    parsed["value"] ?: JsonObject(emptyMap())
                } else {
                    parsed
                }
                RpcResult.Ok(value)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            RpcResult.Failure(e.message ?: "Network request failed.")
        }
    }

    // ==================== JSON EXTENSIONS ====================

    private fun JsonObject.optString(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.content != "null" }?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.optBoolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.optInt(key: String): Int? =
        (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }

    private fun JsonObject.optLong(key: String): Long? =
        (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

    private fun JsonObject.optDouble(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.optArray(key: String): JsonArray? =
        this[key] as? JsonArray
}