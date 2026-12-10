package com.medhurb.app.data.repository

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.medhurb.app.data.local.MedVixDatabase
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.UserEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.sync.SyncManager
import com.medhurb.app.data.sync.SyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Unified native Kotlin repository consolidating:
 *  - scripts/auth.js (login, register, session refresh, device limits, password reset, profile, account deletion)
 *  - scripts/auth/google.js & google-native.js (Android Credential Manager Google Sign-In & account linking)
 *  - scripts/referral.js (deep-link ref capture, validation, offline-cached dashboards, M-Pesa withdrawals, native sharing)
 *
 * Also implements [SyncManager.AuthTokenProvider] so SyncManager and SyncWorker share a single
 * authoritative token and session-refresh lifecycle.
 */
class AccountRepository private constructor(context: Context) : SyncManager.AuthTokenProvider {

    /**
     * Optional hook wired by Batch 8 (MedVixMessagingService / NotificationHelper) so
     * AccountRepository can attach cached FCM tokens on login/register and deactivate
     * the device registration BEFORE clearing JWTs on logout.
     */
    interface FcmTokenBridge {
        fun getCachedFcmToken(): String?
        suspend fun syncFcmToBackend()
        suspend fun unregisterFromBackend()
    }

    /**
     * Optional hook wired by BillingRepository (File 3 of Batch 3) to refresh or clear
     * subscription state right after login, register, link, or logout.
     */
    interface SubscriptionLifecycleHook {
        suspend fun onAuthenticated()
        suspend fun onLoggedOut()
    }

    data class DeviceIdentity(
        val deviceId: String,
        val deviceInfo: JsonObject
    )

    data class SecurityQuestionInput(
        val question: String,
        val answer: String
    )

    data class SecurityAnswerInput(
        val question: String,
        val answer: String
    )

    data class RegisterRequest(
        val name: String,
        val email: String,
        val phone: String,
        val password: String,
        val securityQuestions: List<SecurityQuestionInput>,
        val referralCode: String? = null,
        val isAgent: Boolean = false,
        val agentVerified: Boolean = false
    )

    sealed class LoginOutcome {
        data class Success(
            val user: UserEntity,
            val isNewDevice: Boolean
        ) : LoginOutcome()

        data class DeviceLimitReached(
            val message: String,
            val devices: JsonArray,
            val maxDevices: Int,
            val devicesUsed: Int,
            val switchToken: String,
            val newDevice: JsonObject?,
            val via: String?
        ) : LoginOutcome()
    }

    sealed class GoogleLoginOutcome {
        data class Success(
            val user: UserEntity,
            val isNewUser: Boolean
        ) : GoogleLoginOutcome()

        data class DeviceLimitReached(
            val message: String,
            val devices: JsonArray,
            val maxDevices: Int,
            val devicesUsed: Int,
            val switchToken: String,
            val newDevice: JsonObject?,
            val via: String?
        ) : GoogleLoginOutcome()

        data class RequiresLink(
            val email: String,
            val linkToken: String,
            val idToken: String,
            val deviceId: String,
            val deviceInfo: JsonObject,
            val referralCode: String?
        ) : GoogleLoginOutcome()

        data object Cancelled : GoogleLoginOutcome()
    }

    data class ActiveDevicesResult(
        val devices: JsonArray,
        val maxDevices: Int,
        val devicesUsed: Int,
        val overLimit: Boolean
    )

    data class ExportDataResult(
        val downloadUrl: String,
        val fileName: String,
        val systemDownloadId: Long?
    )

    data class ReferralValidationResult(
        val valid: Boolean,
        val referrerName: String?,
        val isAgent: Boolean
    )

    sealed class AuthEvent {
        data class LoggedIn(val user: UserEntity, val isNewDevice: Boolean = false) : AuthEvent()
        data object LoggedOut : AuthEvent()
        data object AccountDeleted : AuthEvent()
        data object SessionExpired : AuthEvent()
        data class InfoMessage(val message: String) : AuthEvent()
    }

    companion object {
        // Google Web OAuth Client ID (required by Credential Manager serverClientId so Google
        // mints a standard JWT idToken verifiable by Convex auth/actions:googleSignIn)
        const val GOOGLE_WEB_CLIENT_ID =
            "811569563531-s9dhe1v0jvgdo0ii48ce7h933l07pq9k.apps.googleusercontent.com"

        private const val REFERRAL_BASE_URL = "https://app.medvix.co.ke/signup"
        private const val MIN_REFERRAL_CODE_LENGTH = 6
        private const val MIN_WITHDRAWAL_KES = 100.0

        private const val CACHE_KEY_REFERRAL_DASHBOARD = "referral_cache_referral"
        private const val CACHE_KEY_AGENT_DASHBOARD = "referral_cache_agent"

        private val TOKEN_ERROR_SIGNATURES = listOf(
            "invalid_token",
            "session_expired",
            "session_revoked",
            "verify authentication token",
            "failed to verify authentication token",
            "unauthorized",
            "authentication failed",
            "jwt verification error",
            "jwt expired",
            "tokenexpirederror"
        )

        @Volatile
        private var INSTANCE: AccountRepository? = null

        fun getInstance(context: Context): AccountRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: AccountRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val appContext = context.applicationContext
    private val prefs = AppPreferences.getInstance(appContext)
    private val database = MedVixDatabase.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val _currentUser = MutableStateFlow<UserEntity?>(null)
    val currentUser: StateFlow<UserEntity?> = _currentUser.asStateFlow()

    private val _events = MutableSharedFlow<AuthEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<AuthEvent> = _events.asSharedFlow()

    @Volatile
    var fcmBridge: FcmTokenBridge? = null

    @Volatile
    var subscriptionHook: SubscriptionLifecycleHook? = null

    init {
        scope.launch {
            initUser()
        }
    }

    // ==================== SyncManager.AuthTokenProvider ====================

    override suspend fun getAccessToken(): String? {
        return prefs.getAccessToken()
    }

    /**
     * Refreshes the 30-day JWT using the stored sessionId via `auth/actions:refreshSession`.
     * Returns the fresh JWT token on success, or null if offline / expired.
     */
    override suspend fun refreshSession(): String? = withContext(Dispatchers.IO) {
        if (!isOnline()) return@withContext null
        val sessionId = prefs.getSessionId() ?: return@withContext null

        try {
            val result = callConvexAction(
                functionPath = "auth/actions:refreshSession",
                args = buildJsonObject { put("sessionId", sessionId) }
            )
            if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
                return@withContext null
            }
            val newToken = result["data"]?.jsonObject?.get("token")?.jsonPrimitive?.contentOrNull
                ?: return@withContext null

            prefs.setAccessToken(newToken)
            newToken
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun onSessionExpired() {
        prefs.clearTokens()
        prefs.setSessionId(null)
        _events.emit(AuthEvent.SessionExpired)
    }

    // ==================== USER & TOKEN STATE (auth.js) ====================

    suspend fun initUser(): UserEntity? = withContext(Dispatchers.IO) {
        prefs.warmCache()
        val userFromDb = runCatching { database.userDao().getCurrentUser() }.getOrNull()
        _currentUser.value = userFromDb
        userFromDb
    }

    fun getUser(): UserEntity? = _currentUser.value

    suspend fun setUser(user: UserEntity) = withContext(Dispatchers.IO) {
        if (user.id.isBlank()) return@withContext
        _currentUser.value = user
        runCatching { database.userDao().upsert(user) }
    }

    suspend fun clearUser() = withContext(Dispatchers.IO) {
        _currentUser.value = null
        runCatching { database.clearUserSessionData() }
        prefs.clearTokens()
    }

    suspend fun checkAuth(): Boolean = withContext(Dispatchers.IO) {
        val token = prefs.getAccessToken()
        if (token.isNullOrBlank()) return@withContext false
        if (_currentUser.value != null) return@withContext true
        val dbUser = runCatching { database.userDao().getCurrentUser() }.getOrNull()
        if (dbUser != null) {
            _currentUser.value = dbUser
            return@withContext true
        }
        false
    }

    suspend fun isTokenValid(): Boolean = !prefs.getAccessToken().isNullOrBlank()

    // ==================== DEVICE IDENTITY ====================

    /**
     * Builds the canonical `{ deviceId: "dv_...", deviceInfo: {...} }` payload required
     * by every Convex `auth/actions:*` endpoint.
     */
    @SuppressLint("HardwareIds")
    suspend fun buildDeviceIdentity(): DeviceIdentity = withContext(Dispatchers.IO) {
        val cachedId = prefs.getDeviceFingerprint()
        val deviceId = if (!cachedId.isNullOrBlank() && cachedId.startsWith("dv_")) {
            cachedId
        } else {
            val androidId = runCatching {
                Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull().orEmpty()

            val seed = if (androidId.isNotBlank() && androidId != "9774d56d682e549c") {
                "android:$androidId:${appContext.packageName}"
            } else {
                "android:fallback:${UUID.randomUUID()}"
            }
            val derived = "dv_" + sha256Hex(seed).take(32)
            prefs.setDeviceFingerprint(derived)
            derived
        }

        val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }

        val appVersion = runCatching {
            val pInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            pInfo.versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")

        val deviceInfo = buildJsonObject {
            put("platform", "android")
            put("os", "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            put("deviceName", deviceName.ifBlank { "Android Device" })
            put("manufacturer", Build.MANUFACTURER.orEmpty())
            put("model", Build.MODEL.orEmpty())
            put("brand", Build.BRAND.orEmpty())
            put("appVersion", appVersion)
            put("packageId", appContext.packageName)
        }

        DeviceIdentity(deviceId = deviceId, deviceInfo = deviceInfo)
    }

    // ==================== LOGIN & DEVICE LIMIT RESOLUTION ====================

    /**
     * Authenticates with email/phone + password (`auth/actions:login`).
     * Returns either [LoginOutcome.Success] or [LoginOutcome.DeviceLimitReached] containing
     * the `switchToken` and active device list needed for [removeDeviceAndContinue].
     */
    suspend fun login(identifier: String, password: String): LoginOutcome = withContext(Dispatchers.IO) {
        requireOnline()

        val identity = buildDeviceIdentity()
        val fcmToken = fcmBridge?.getCachedFcmToken()

        val result = callConvexAction(
            functionPath = "auth/actions:login",
            args = buildJsonObject {
                put("identifier", identifier.trim())
                put("password", password)
                put("deviceId", identity.deviceId)
                put("deviceInfo", identity.deviceInfo)
                if (!fcmToken.isNullOrBlank()) put("fcmToken", fcmToken)
            }
        )

        val status = result["status"]?.jsonPrimitive?.contentOrNull
        if (status == "DEVICE_LIMIT_REACHED") {
            val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
            return@withContext LoginOutcome.DeviceLimitReached(
                message = result["message"]?.jsonPrimitive?.contentOrNull ?: "Device limit reached.",
                devices = data["devices"] as? JsonArray ?: buildJsonArray {},
                maxDevices = data["maxDevices"]?.jsonPrimitive?.intOrNull ?: 1,
                devicesUsed = data["devicesUsed"]?.jsonPrimitive?.intOrNull ?: 1,
                switchToken = data["switchToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                newDevice = data["newDevice"] as? JsonObject,
                via = data["via"]?.jsonPrimitive?.contentOrNull
            )
        }

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                result["message"]?.jsonPrimitive?.contentOrNull ?: "Login failed"
            )
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val isNewDevice = data["isNewDevice"]?.jsonPrimitive?.booleanOrNull ?: false
        val user = finalizeAuthenticatedSession(data, identity.deviceId)

        if (isNewDevice) {
            _events.emit(
                AuthEvent.InfoMessage("New device detected. You are now logged in on this device.")
            )
        }
        _events.emit(AuthEvent.LoggedIn(user = user, isNewDevice = isNewDevice))

        LoginOutcome.Success(user = user, isNewDevice = isNewDevice)
    }

    /**
     * Completes a login blocked by `DEVICE_LIMIT_REACHED` after the user selects
     * which existing device to remove (`auth/actions:removeDeviceAndContinue`).
     */
    suspend fun removeDeviceAndContinue(
        switchToken: String,
        deviceToRemoveId: String
    ): UserEntity = withContext(Dispatchers.IO) {
        requireOnline()

        val identity = buildDeviceIdentity()
        val fcmToken = fcmBridge?.getCachedFcmToken()

        val result = callConvexAction(
            functionPath = "auth/actions:removeDeviceAndContinue",
            args = buildJsonObject {
                put("switchToken", switchToken)
                put("deviceToRemoveId", deviceToRemoveId)
                if (!fcmToken.isNullOrBlank()) put("fcmToken", fcmToken)
            }
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                result["message"]?.jsonPrimitive?.contentOrNull
                    ?: "Could not complete login after removing device"
            )
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val user = finalizeAuthenticatedSession(data, identity.deviceId)
        _events.emit(AuthEvent.LoggedIn(user = user, isNewDevice = false))
        user
    }

    // ==================== REGISTRATION ====================

    suspend fun register(request: RegisterRequest): UserEntity = withContext(Dispatchers.IO) {
        requireOnline()

        val effectiveReferral = request.referralCode?.takeIf { it.isNotBlank() }
            ?: prefs.getStoredReferralCode()
        val identity = buildDeviceIdentity()
        val fcmToken = fcmBridge?.getCachedFcmToken()

        val questionsArray = buildJsonArray {
            for (q in request.securityQuestions) {
                add(
                    buildJsonObject {
                        put("question", q.question)
                        put("answer", q.answer)
                    }
                )
            }
        }

        val result = callConvexAction(
            functionPath = "auth/actions:register",
            args = buildJsonObject {
                put("name", request.name.trim())
                put("email", request.email.trim().lowercase(Locale.US))
                put("phone", request.phone.trim())
                put("password", request.password)
                put("securityQuestions", questionsArray)
                put("deviceId", identity.deviceId)
                put("deviceInfo", identity.deviceInfo)
                if (!effectiveReferral.isNullOrBlank()) put("referralCode", effectiveReferral)
                put("isAgent", request.isAgent)
                put("agentVerified", request.agentVerified)
                if (!fcmToken.isNullOrBlank()) put("fcmToken", fcmToken)
            }
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                result["message"]?.jsonPrimitive?.contentOrNull ?: "Registration failed"
            )
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val user = finalizeAuthenticatedSession(data, identity.deviceId)
        prefs.clearStoredReferralCode()
        _events.emit(AuthEvent.LoggedIn(user = user, isNewDevice = true))
        user
    }

    // ==================== LOGOUT & ACCOUNT DELETION ====================

    /**
     * Logs out cleanly:
     *  1. Deactivates FCM device registration BEFORE clearing JWTs (so the token is still valid).
     *  2. Cancels scheduled WorkManager sync jobs.
     *  3. Wipes encrypted session preferences, Room user/session data, subscription cache, and Google credential state.
     */
    suspend fun logout() = withContext(Dispatchers.IO) {
        runCatching { fcmBridge?.unregisterFromBackend() }
        runCatching { SyncWorker.cancelAllSyncWork(appContext) }
        runCatching { subscriptionHook?.onLoggedOut() }

        prefs.clearSessionData()
        _currentUser.value = null
        runCatching { database.clearUserSessionData() }
        runCatching { disableGoogleAutoSelect() }

        _events.emit(AuthEvent.LoggedOut)
    }

    suspend fun deleteAccount(password: String) = withContext(Dispatchers.IO) {
        requireOnline()
        val token = prefs.getAccessToken()
            ?: throw IllegalStateException("Not authenticated. Please log in again.")
        if (_currentUser.value == null && database.userDao().getCurrentUser() == null) {
            throw IllegalStateException("User data not found. Please log in again.")
        }

        val result = callConvexAction(
            functionPath = "users/mutations:deleteAccount",
            args = buildJsonObject {
                put("token", token)
                put("password", password)
            }
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            if (isTokenFailurePayload(result)) {
                handleTokenError(IllegalStateException(extractErrorMessage(result)))
                return@withContext
            }
            val msg = extractErrorMessage(result)
            if (msg.lowercase(Locale.US).contains("password")) {
                throw IllegalArgumentException(
                    "The password you entered is incorrect. Please try again."
                )
            }
            throw IllegalStateException(msg)
        }

        runCatching { SyncWorker.cancelAllSyncWork(appContext) }
        runCatching { subscriptionHook?.onLoggedOut() }
        runCatching { database.clearAllTables() }
        prefs.clearAllLocalData()
        _currentUser.value = null
        runCatching { disableGoogleAutoSelect() }

        _events.emit(AuthEvent.AccountDeleted)
    }

    // ==================== PASSWORD RESET (SECURITY QUESTIONS) ====================

    suspend fun getSecurityQuestions(identifier: String): List<String> = withContext(Dispatchers.IO) {
        requireOnline()
        val result = callConvexQuery(
            functionPath = "auth/queries:getSecurityQuestions",
            args = buildJsonObject { put("identifier", identifier.trim()) }
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                extractErrorMessage(result, "Failed to retrieve security questions")
            )
        }
        val arr = result["data"]?.jsonObject?.get("questions")?.jsonArray
            ?: return@withContext emptyList()
        arr.mapNotNull { it.jsonPrimitive.contentOrNull }
    }

    suspend fun verifySecurityAnswers(
        identifier: String,
        answers: List<SecurityAnswerInput>
    ): String = withContext(Dispatchers.IO) {
        requireOnline()
        val answersArray = buildJsonArray {
            for (item in answers) {
                add(
                    buildJsonObject {
                        put("question", item.question)
                        put("answer", item.answer)
                    }
                )
            }
        }
        val result = callConvexAction(
            functionPath = "auth/actions:verifySecurityAnswers",
            args = buildJsonObject {
                put("identifier", identifier.trim())
                put("answers", answersArray)
            }
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Verification failed"))
        }
        val resetToken = result["data"]?.jsonObject?.get("resetToken")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Missing reset token from server")

        prefs.setResetToken(resetToken)
        resetToken
    }

    suspend fun resetPassword(identifier: String, newPassword: String) = withContext(Dispatchers.IO) {
        val resetToken = prefs.getResetToken()
            ?: throw IllegalStateException("No reset token. Please restart the process.")
        requireOnline()

        val result = callConvexAction(
            functionPath = "auth/actions:resetPassword",
            args = buildJsonObject {
                put("identifier", identifier.trim())
                put("newPassword", newPassword)
                put("resetToken", resetToken)
            }
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Password reset failed"))
        }
        prefs.clearResetToken()
        _events.emit(AuthEvent.InfoMessage("Password reset successfully. Please login."))
    }

    // ==================== PROFILE, PREFERENCES, PASSWORD & EXPORT ====================

    suspend fun updateProfile(updates: JsonObject): UserEntity? = withContext(Dispatchers.IO) {
        requireOnline()
        if (!checkAuth()) throw IllegalStateException("Not authenticated")

        val result = executeAuthenticatedAction("users/mutations:updateProfile", updates)
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Update failed"))
        }
        val userObj = result["data"]?.jsonObject?.get("user")?.jsonObject
            ?: return@withContext _currentUser.value
        val updated = parseUserEntity(userObj, fallbackDeviceId = buildDeviceIdentity().deviceId)
        setUser(updated)
        updated
    }

    suspend fun changePassword(currentPassword: String, newPassword: String) =
        withContext(Dispatchers.IO) {
            requireOnline()
            if (!checkAuth()) throw IllegalStateException("Not authenticated")

            val result = executeAuthenticatedAction(
                functionPath = "auth/actions:changePassword",
                extraArgs = buildJsonObject {
                    put("currentPassword", currentPassword)
                    put("newPassword", newPassword)
                }
            )
            if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
                throw IllegalStateException(extractErrorMessage(result, "Password change failed"))
            }
            _events.emit(
                AuthEvent.InfoMessage(
                    "Password changed successfully. You have been logged out from other devices."
                )
            )
        }

    suspend fun updatePreferences(preferences: JsonObject): UserEntity? = withContext(Dispatchers.IO) {
        requireOnline()
        if (!checkAuth()) throw IllegalStateException("Not authenticated")

        val result = executeAuthenticatedAction("users/mutations:updatePreferences", preferences)
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Update preferences failed"))
        }
        val userObj = result["data"]?.jsonObject?.get("user")?.jsonObject
            ?: return@withContext _currentUser.value
        val updated = parseUserEntity(userObj, fallbackDeviceId = buildDeviceIdentity().deviceId)
        setUser(updated)
        updated
    }

    /**
     * Calls `users/actions:exportData` and enqueues a native Android [DownloadManager]
     * download to `Downloads/` so the JSON archive saves cleanly in the background.
     */
    suspend fun exportData(): ExportDataResult = withContext(Dispatchers.IO) {
        requireOnline()
        if (!checkAuth()) throw IllegalStateException("Not authenticated")

        val result = executeAuthenticatedAction("users/actions:exportData", JsonObject(emptyMap()))
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Export failed"))
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val downloadUrl = data["downloadUrl"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Missing export download URL")
        val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val fileName = data["fileName"]?.jsonPrimitive?.contentOrNull
            ?: "medical-exam-data-$dateStamp.json"

        val downloadId = runCatching {
            val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(downloadUrl))
                .setTitle(fileName)
                .setDescription("MedVix account data export")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            dm.enqueue(request)
        }.getOrNull()

        ExportDataResult(
            downloadUrl = downloadUrl,
            fileName = fileName,
            systemDownloadId = downloadId
        )
    }

    // ==================== ACTIVE DEVICE MANAGEMENT ====================

    suspend fun listActiveDevices(): ActiveDevicesResult = withContext(Dispatchers.IO) {
        val identity = buildDeviceIdentity()
        val result = executeAuthenticatedAction(
            functionPath = "auth/actions:listActiveDevices",
            extraArgs = buildJsonObject { put("currentDeviceId", identity.deviceId) }
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Failed to fetch devices"))
        }
        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        ActiveDevicesResult(
            devices = data["devices"] as? JsonArray ?: buildJsonArray {},
            maxDevices = data["maxDevices"]?.jsonPrimitive?.intOrNull ?: 1,
            devicesUsed = data["devicesUsed"]?.jsonPrimitive?.intOrNull ?: 0,
            overLimit = data["overLimit"]?.jsonPrimitive?.booleanOrNull ?: false
        )
    }

    suspend fun removeOtherDevice(deviceId: String) = withContext(Dispatchers.IO) {
        val identity = buildDeviceIdentity()
        val result = executeAuthenticatedAction(
            functionPath = "auth/actions:removeOtherDevice",
            extraArgs = buildJsonObject {
                put("deviceId", deviceId)
                put("currentDeviceId", identity.deviceId)
            }
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(extractErrorMessage(result, "Failed to remove device"))
        }
        _events.emit(AuthEvent.InfoMessage("Device removed"))
    }

    suspend fun removeOtherDevices(): String = withContext(Dispatchers.IO) {
        val currentSessionId = prefs.getSessionId()
            ?: throw IllegalStateException("No active session")
        val result = executeAuthenticatedAction(
            functionPath = "auth/actions:removeOtherDevices",
            extraArgs = buildJsonObject { put("currentSessionId", currentSessionId) }
        )
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                extractErrorMessage(result, "Failed to log out other devices")
            )
        }
        val msg = result["data"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?: "Other devices logged out"
        _events.emit(AuthEvent.InfoMessage(msg))
        msg
    }

    // ==================== GOOGLE SIGN-IN (ANDROID CREDENTIAL MANAGER) ====================

    /**
     * Launches Android's native Credential Manager Google Sign-In sheet using an Activity
     * [activityContext], extracts the JWT `idToken`, and exchanges it with Convex via
     * [loginWithGoogle].
     */
    suspend fun signInWithGoogleCredentialManager(
        activityContext: Context,
        referralCode: String? = null
    ): GoogleLoginOutcome {
        requireOnline()

        val credentialManager = CredentialManager.create(activityContext)
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(GOOGLE_WEB_CLIENT_ID)
            .setAutoSelectEnabled(false)
            .build()

        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        return try {
            val response = credentialManager.getCredential(
                context = activityContext,
                request = request
            )
            val credential = response.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
                val idToken = googleCred.idToken
                if (idToken.isBlank()) {
                    throw IllegalStateException("Google did not return an ID token.")
                }
                loginWithGoogle(idToken = idToken, referralCode = referralCode)
            } else {
                throw IllegalStateException("Unexpected credential type returned by Google.")
            }
        } catch (_: GetCredentialCancellationException) {
            GoogleLoginOutcome.Cancelled
        } catch (e: GetCredentialException) {
            val msg = e.message.orEmpty()
            if (msg.contains("12501") || msg.contains("cancel", ignoreCase = true)) {
                GoogleLoginOutcome.Cancelled
            } else {
                throw IllegalStateException(e.message ?: "Google sign-in failed", e)
            }
        }
    }

    /**
     * Exchanges a Google ID token with `auth/actions:googleSignIn`, handling all 4 backend
     * outcomes (`SUCCESS`, `NEW_ACCOUNT`, `DEVICE_LIMIT_REACHED`, `EXISTING_ACCOUNT_REQUIRES_LINK`).
     */
    suspend fun loginWithGoogle(
        idToken: String,
        referralCode: String? = null
    ): GoogleLoginOutcome = withContext(Dispatchers.IO) {
        if (idToken.isBlank()) throw IllegalArgumentException("Missing Google ID token")
        requireOnline()

        val identity = buildDeviceIdentity()
        val fcmToken = fcmBridge?.getCachedFcmToken()
        val effectiveReferral = referralCode?.takeIf { it.isNotBlank() }
            ?: prefs.getStoredReferralCode()

        val result = callConvexAction(
            functionPath = "auth/actions:googleSignIn",
            args = buildJsonObject {
                put("idToken", idToken)
                put("deviceId", identity.deviceId)
                put("deviceInfo", identity.deviceInfo)
                if (!effectiveReferral.isNullOrBlank()) put("referralCode", effectiveReferral)
                if (!fcmToken.isNullOrBlank()) put("fcmToken", fcmToken)
            }
        )

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val status = result["status"]?.jsonPrimitive?.contentOrNull
            ?: data["status"]?.jsonPrimitive?.contentOrNull

        if (status == "DEVICE_LIMIT_REACHED") {
            return@withContext GoogleLoginOutcome.DeviceLimitReached(
                message = result["message"]?.jsonPrimitive?.contentOrNull ?: "Device limit reached.",
                devices = data["devices"] as? JsonArray ?: buildJsonArray {},
                maxDevices = data["maxDevices"]?.jsonPrimitive?.intOrNull ?: 1,
                devicesUsed = data["devicesUsed"]?.jsonPrimitive?.intOrNull ?: 1,
                switchToken = data["switchToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                newDevice = data["newDevice"] as? JsonObject,
                via = data["via"]?.jsonPrimitive?.contentOrNull
            )
        }

        if (status == "EXISTING_ACCOUNT_REQUIRES_LINK") {
            return@withContext GoogleLoginOutcome.RequiresLink(
                email = data["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                linkToken = data["linkToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                idToken = idToken,
                deviceId = identity.deviceId,
                deviceInfo = identity.deviceInfo,
                referralCode = effectiveReferral
            )
        }

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                result["message"]?.jsonPrimitive?.contentOrNull ?: "Google sign-in failed"
            )
        }

        val successStatus = data["status"]?.jsonPrimitive?.contentOrNull ?: "SUCCESS"
        if (successStatus == "SUCCESS" || successStatus == "NEW_ACCOUNT") {
            val isNewUser = successStatus == "NEW_ACCOUNT"
            val user = finalizeAuthenticatedSession(data, identity.deviceId)
            prefs.clearStoredReferralCode()
            _events.emit(AuthEvent.LoggedIn(user = user, isNewDevice = isNewUser))
            return@withContext GoogleLoginOutcome.Success(user = user, isNewUser = isNewUser)
        }

        throw IllegalStateException(
            data["reason"]?.jsonPrimitive?.contentOrNull ?: "Google sign-in failed"
        )
    }

    /**
     * Completes linking a Google account to an existing email/password account
     * (`auth/actions:linkGoogleAccount`).
     */
    suspend fun linkGoogleAccount(
        linkToken: String,
        password: String,
        deviceId: String? = null,
        deviceInfo: JsonObject? = null
    ): UserEntity = withContext(Dispatchers.IO) {
        requireOnline()
        if (password.isBlank()) {
            throw IllegalArgumentException("Password is required to link your account.")
        }
        if (linkToken.isBlank()) {
            throw IllegalArgumentException("Missing link token. Please sign in with Google again.")
        }

        val fallback = buildDeviceIdentity()
        val effectiveDeviceId = deviceId?.takeIf { it.isNotBlank() } ?: fallback.deviceId
        val effectiveDeviceInfo = deviceInfo ?: fallback.deviceInfo
        val fcmToken = fcmBridge?.getCachedFcmToken()

        val result = callConvexAction(
            functionPath = "auth/actions:linkGoogleAccount",
            args = buildJsonObject {
                put("linkToken", linkToken)
                put("password", password)
                put("deviceId", effectiveDeviceId)
                put("deviceInfo", effectiveDeviceInfo)
                if (!fcmToken.isNullOrBlank()) put("fcmToken", fcmToken)
            }
        )

        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(
                result["message"]?.jsonPrimitive?.contentOrNull ?: "Account linking failed"
            )
        }

        val data = result["data"]?.jsonObject ?: JsonObject(emptyMap())
        val user = finalizeAuthenticatedSession(data, effectiveDeviceId)
        prefs.clearStoredReferralCode()
        _events.emit(AuthEvent.LoggedIn(user = user, isNewDevice = false))
        user
    }

    suspend fun disableGoogleAutoSelect() = withContext(Dispatchers.IO) {
        runCatching {
            CredentialManager.create(appContext)
                .clearCredentialState(ClearCredentialStateRequest())
        }
    }

    // ==================== REFERRAL SYSTEM (referral.js) ====================

    /**
     * Extracts and saves a `?ref=` parameter from an incoming Android App Link / Deep Link URI.
     */
    suspend fun detectReferralFromDeepLink(uri: Uri?): String? = withContext(Dispatchers.IO) {
        val ref = uri?.getQueryParameter("ref")?.trim() ?: return@withContext null
        if (ref.length >= MIN_REFERRAL_CODE_LENGTH) {
            prefs.setStoredReferralCode(ref)
            return@withContext ref
        }
        null
    }

    suspend fun getStoredReferralCode(): String? = prefs.getStoredReferralCode()

    suspend fun clearStoredReferralCode() = prefs.clearStoredReferralCode()

    suspend fun validateReferralCode(referralCode: String): ReferralValidationResult =
        withContext(Dispatchers.IO) {
            val trimmed = referralCode.trim()
            if (trimmed.length < MIN_REFERRAL_CODE_LENGTH) {
                return@withContext ReferralValidationResult(
                    valid = false,
                    referrerName = null,
                    isAgent = false
                )
            }

            try {
                val result = callConvexAction(
                    functionPath = "referrals/queries:validateReferralCode",
                    args = buildJsonObject { put("referralCode", trimmed) }
                )
                val data = result["data"]?.jsonObject
                if (result["success"]?.jsonPrimitive?.booleanOrNull == true && data != null) {
                    ReferralValidationResult(
                        valid = data["valid"]?.jsonPrimitive?.booleanOrNull ?: false,
                        referrerName = data["referrerName"]?.jsonPrimitive?.contentOrNull,
                        isAgent = data["isAgent"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                } else {
                    ReferralValidationResult(valid = false, referrerName = null, isAgent = false)
                }
            } catch (_: Exception) {
                ReferralValidationResult(valid = false, referrerName = null, isAgent = false)
            }
        }

    /**
     * Fetches the user's referral dashboard (`referrals/queries:getReferralDashboard`) when online,
     * caches it in Room [AnalyticsEntity], and falls back to the Room cache when offline.
     */
    suspend fun getReferralDashboard(): JsonObject = withContext(Dispatchers.IO) {
        if (!isTokenValid()) throw IllegalStateException("Not authenticated")

        if (isOnline()) {
            try {
                val result = executeAuthenticatedAction(
                    functionPath = "referrals/queries:getReferralDashboard",
                    extraArgs = JsonObject(emptyMap())
                )
                val data = result["data"]?.jsonObject
                if (result["success"]?.jsonPrimitive?.booleanOrNull == true && data != null) {
                    saveAnalyticsCache(CACHE_KEY_REFERRAL_DASHBOARD, data)
                    return@withContext data
                }
                throw IllegalStateException(
                    extractErrorMessage(result, "Failed to load referral dashboard")
                )
            } catch (err: Exception) {
                if (handleTokenError(err)) return@withContext JsonObject(emptyMap())
                // Fall through to offline Room cache on transient network errors
            }
        }

        loadAnalyticsCache(CACHE_KEY_REFERRAL_DASHBOARD)
            ?: throw IllegalStateException("No cached data available and offline")
    }

    /**
     * Fetches the agent dashboard (`referrals/queries:getAgentDashboard`) when online,
     * caches it in Room [AnalyticsEntity], and falls back to the Room cache when offline.
     */
    suspend fun getAgentDashboard(): JsonObject = withContext(Dispatchers.IO) {
        if (!isTokenValid()) throw IllegalStateException("Not authenticated")

        if (isOnline()) {
            try {
                val result = executeAuthenticatedAction(
                    functionPath = "referrals/queries:getAgentDashboard",
                    extraArgs = JsonObject(emptyMap())
                )
                val data = result["data"]?.jsonObject
                if (result["success"]?.jsonPrimitive?.booleanOrNull == true && data != null) {
                    saveAnalyticsCache(CACHE_KEY_AGENT_DASHBOARD, data)
                    return@withContext data
                }
                throw IllegalStateException(
                    extractErrorMessage(result, "Failed to load agent dashboard")
                )
            } catch (err: Exception) {
                if (handleTokenError(err)) return@withContext JsonObject(emptyMap())
            }
        }

        loadAnalyticsCache(CACHE_KEY_AGENT_DASHBOARD)
            ?: throw IllegalStateException("No cached agent data available and offline")
    }

    /**
     * Submits an M-Pesa referral earnings withdrawal (`referrals/mutations:requestWithdrawal`).
     * Validates amount >= KSh 100 and normalizes Kenyan mobile numbers to `254XXXXXXXXX`.
     */
    suspend fun requestWithdrawal(amount: Double, phoneNumber: String): JsonObject =
        withContext(Dispatchers.IO) {
            if (!isTokenValid()) throw IllegalStateException("Not authenticated")
            if (amount <= 0.0) throw IllegalArgumentException("Please enter a valid amount")
            if (amount < MIN_WITHDRAWAL_KES) {
                throw IllegalArgumentException("Minimum withdrawal is KSh 100")
            }

            val formattedPhone = normalizeKenyanPhone(phoneNumber)
                ?: throw IllegalArgumentException("Please enter a valid Kenyan phone number")

            try {
                val result = executeAuthenticatedAction(
                    functionPath = "referrals/mutations:requestWithdrawal",
                    extraArgs = buildJsonObject {
                        put("amount", amount)
                        put("phoneNumber", formattedPhone)
                    }
                )
                if (result["success"]?.jsonPrimitive?.booleanOrNull == true) {
                    return@withContext result["data"]?.jsonObject ?: JsonObject(emptyMap())
                }
                throw IllegalStateException(
                    extractErrorMessage(result, "Withdrawal request failed")
                )
            } catch (err: Exception) {
                if (handleTokenError(err)) {
                    throw IllegalStateException("Session expired. Please login again.")
                }
                throw err
            }
        }

    fun generateReferralLink(referralCode: String): String {
        val encoded = URLEncoder.encode(referralCode.trim(), "UTF-8")
        return "$REFERRAL_BASE_URL/?ref=$encoded"
    }

    fun copyReferralLink(referralCode: String): Boolean {
        val link = generateReferralLink(referralCode)
        return copyTextToClipboard("MedVix Referral Link", link)
    }

    /**
     * Opens the native Android share sheet (`Intent.ACTION_SEND`) with the referral message
     * and link, falling back to clipboard copy if no share target resolves.
     */
    fun shareReferralLink(activityContext: Context, referralCode: String): Boolean {
        val link = generateReferralLink(referralCode)
        val title = "Join MedVix and ace your medical exams!"
        val message = "Use my referral link to join MedVix and get started with premium medical exam prep:"
        val fullPayload = "$message\n\n$link"

        return try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, fullPayload)
            }
            val chooser = Intent.createChooser(sendIntent, "Share Referral Link").apply {
                if (activityContext !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            activityContext.startActivity(chooser)
            true
        } catch (_: Exception) {
            copyTextToClipboard("MedVix Referral Link", fullPayload)
        }
    }

    // ==================== INTERNAL HELPERS ====================

    private suspend fun finalizeAuthenticatedSession(
        data: JsonObject,
        fallbackDeviceId: String
    ): UserEntity {
        val token = data["token"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Authentication succeeded but server omitted session token")
        val sessionId = data["sessionId"]?.jsonPrimitive?.contentOrNull
        val serverDeviceId = data["deviceId"]?.jsonPrimitive?.contentOrNull ?: fallbackDeviceId

        prefs.setAccessToken(token)
        if (!sessionId.isNullOrBlank()) {
            prefs.setSessionId(sessionId)
        }
        if (serverDeviceId.isNotBlank()) {
            prefs.setDeviceFingerprint(serverDeviceId)
        }

        val user = parseUserEntity(data, fallbackDeviceId = serverDeviceId)
        setUser(user)

        // Belt-and-suspenders FCM registration after session persistence
        runCatching { fcmBridge?.syncFcmToBackend() }

        // Trigger immediate bidirectional sync + subscription refresh
        runCatching { SyncWorker.enqueueImmediateFullSync(appContext, forceFullSync = true) }
        runCatching { subscriptionHook?.onAuthenticated() }

        return user
    }

    private fun parseUserEntity(
        source: JsonObject,
        fallbackDeviceId: String
    ): UserEntity {
        val obj = (source["user"] as? JsonObject)
            ?.takeIf { it.containsKey("_id") || it.containsKey("userId") }
            ?: source

        val id = obj["_id"]?.jsonPrimitive?.contentOrNull
            ?: obj["userId"]?.jsonPrimitive?.contentOrNull
            ?: _currentUser.value?.id
            ?: throw IllegalStateException("Invalid user payload: missing userId")

        val existing = _currentUser.value?.takeIf { it.id == id }
        val resolvedDeviceId = obj["deviceId"]?.jsonPrimitive?.contentOrNull
            ?: fallbackDeviceId.takeIf { it.isNotBlank() }
            ?: existing?.deviceId

        return UserEntity(
            id = id,
            serverId = obj["_id"]?.jsonPrimitive?.contentOrNull ?: existing?.serverId ?: id,
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: existing?.name.orEmpty(),
            email = obj["email"]?.jsonPrimitive?.contentOrNull ?: existing?.email.orEmpty(),
            username = obj["username"]?.jsonPrimitive?.contentOrNull ?: existing?.username,
            displayName = obj["displayName"]?.jsonPrimitive?.contentOrNull ?: existing?.displayName,
            role = obj["role"]?.jsonPrimitive?.contentOrNull ?: existing?.role ?: "student",
            isAgent = obj["isAgent"]?.jsonPrimitive?.booleanOrNull ?: existing?.isAgent ?: false,
            referralCode = obj["referralCode"]?.jsonPrimitive?.contentOrNull ?: existing?.referralCode,
            deviceId = resolvedDeviceId,
            picture = obj["picture"]?.jsonPrimitive?.contentOrNull ?: existing?.picture,
            rating = obj["rating"]?.jsonPrimitive?.doubleOrNull ?: existing?.rating ?: 1000.0,
            historyEWMA = obj["historyEWMA"]?.jsonPrimitive?.doubleOrNull ?: existing?.historyEWMA ?: 0.0,
            completedExams = obj["completedExams"]?.jsonPrimitive?.intOrNull ?: existing?.completedExams ?: 0,
            startedExams = obj["startedExams"]?.jsonPrimitive?.intOrNull ?: existing?.startedExams ?: 0,
            leaderboardPoints = obj["leaderboardPoints"]?.jsonPrimitive?.intOrNull ?: existing?.leaderboardPoints ?: 0,
            rank = obj["rank"]?.jsonPrimitive?.intOrNull ?: existing?.rank,
            completedChallenges = obj["completedChallenges"]?.jsonPrimitive?.intOrNull ?: existing?.completedChallenges ?: 0,
            integrityScore = obj["integrityScore"]?.jsonPrimitive?.doubleOrNull ?: existing?.integrityScore ?: 100.0,
            updatedAt = System.currentTimeMillis(),
            rawJson = obj.toString()
        )
    }

    /**
     * Executes an authenticated Convex `/api/action` call with automatic 1-shot
     * session token refresh if Convex rejects the current JWT.
     */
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
            val refreshedToken = refreshSession()
            if (!refreshedToken.isNullOrBlank()) {
                return callConvexAction(
                    functionPath = functionPath,
                    args = buildJsonObject {
                        extraArgs.forEach { (k, v) -> put(k, v) }
                        put("token", refreshedToken)
                    }
                )
            } else {
                handleTokenError(IllegalStateException(extractErrorMessage(firstResult)))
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

    private suspend fun handleTokenError(error: Throwable): Boolean {
        val msg = error.message?.lowercase(Locale.US).orEmpty()
        val isTokenErr = TOKEN_ERROR_SIGNATURES.any { sig -> msg.contains(sig) }
        if (!isTokenErr) return false

        // Offline safeguard: never wipe a student's local session while studying offline
        if (!isOnline()) return true

        val refreshed = refreshSession()
        if (!refreshed.isNullOrBlank()) return true

        onSessionExpired()
        return true
    }

    private fun isTokenFailurePayload(result: JsonObject): Boolean {
        if (result["success"]?.jsonPrimitive?.booleanOrNull == true) return false
        val errCode = result["error"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
        val msg = result["message"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
        return errCode == "invalid_token" ||
            errCode == "session_expired" ||
            errCode == "session_revoked" ||
            TOKEN_ERROR_SIGNATURES.any { sig -> msg.contains(sig) }
    }

    private fun extractErrorMessage(
        result: JsonObject,
        fallback: String = "An unknown error occurred"
    ): String {
        return result["data"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?: result["message"]?.jsonPrimitive?.contentOrNull
            ?: fallback
    }

    private suspend fun saveAnalyticsCache(cacheId: String, payload: JsonObject) {
        val wrapper = buildJsonObject {
            put("data", payload)
            put("timestamp", System.currentTimeMillis())
        }
        runCatching {
            database.analyticsDao().upsert(
                AnalyticsEntity(
                    id = cacheId,
                    updatedAt = System.currentTimeMillis(),
                    payloadJson = wrapper.toString()
                )
            )
        }
    }

    private suspend fun loadAnalyticsCache(cacheId: String): JsonObject? {
        val entity = runCatching { database.analyticsDao().getById(cacheId) }.getOrNull()
            ?: return null
        return runCatching {
            val wrapper = json.parseToJsonElement(entity.payloadJson).jsonObject
            wrapper["data"]?.jsonObject ?: wrapper
        }.getOrNull()
    }

    private fun normalizeKenyanPhone(phone: String): String? {
        val digits = phone.filter { it.isDigit() }
        return when {
            digits.length == 12 && digits.startsWith("254") -> digits
            digits.length == 10 && digits.startsWith("07") -> "254${digits.substring(1)}"
            digits.length == 9 && digits.startsWith("7") -> "254$digits"
            else -> null
        }
    }

    private fun copyTextToClipboard(label: String, text: String): Boolean {
        return try {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isOnline(): Boolean {
        return runCatching { SyncManager.getInstance().isOnline.value }.getOrDefault(false)
    }

    private fun requireOnline() {
        if (!isOnline()) {
            throw IllegalStateException("You need to be online to perform this action.")
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}