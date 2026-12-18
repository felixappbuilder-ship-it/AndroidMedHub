package com.medhurb.app.data.local.prefs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.medVixDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "medvix_secure_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler(
        produceNewData = { emptyPreferences() }
    )
)

/**
 * First-party Android Jetpack DataStore + AndroidKeyStore AES-256-GCM preferences manager.
 *
 * Replaces scattered localStorage / sessionStorage keys across:
 *  - scripts/auth.js (accessToken, refreshToken, sessionId, deviceFingerprint, resetToken, clearAllLocalData)
 *  - scripts/subscription.js (appConfig, subscription fallback cache)
 *  - scripts/payment.js (selectedPlan, currentTransaction, payment_history)
 *  - scripts/referral.js (referral_code)
 */
class AppPreferences private constructor(context: Context) {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "com.medhurb.app.prefs.aes256gcm"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128

        // Password reset tokens expire after 15 minutes (replaces sessionStorage resetToken)
        private const val RESET_TOKEN_TTL_MS = 15L * 60L * 1000L

        // ---- Encrypted Auth & Security Keys ----
        private val KEY_ENC_ACCESS_TOKEN = stringPreferencesKey("enc_access_token")
        private val KEY_ENC_REFRESH_TOKEN = stringPreferencesKey("enc_refresh_token")
        private val KEY_ENC_SESSION_ID = stringPreferencesKey("enc_session_id")
        private val KEY_ENC_DEVICE_FINGERPRINT = stringPreferencesKey("enc_device_fingerprint")
        private val KEY_ENC_RESET_TOKEN = stringPreferencesKey("enc_reset_token")
        private val KEY_RESET_TOKEN_EXPIRES_AT = longPreferencesKey("reset_token_expires_at")

        // ---- Referral Keys (referral.js / auth.js) ----
        private val KEY_PENDING_REFERRAL_CODE = stringPreferencesKey("referral_code")

        // ---- Subscription & Payment Keys (subscription.js / payment.js) ----
        private val KEY_SELECTED_PLAN_JSON = stringPreferencesKey("selected_plan_json")
        private val KEY_CURRENT_TRANSACTION_ID = stringPreferencesKey("current_transaction_id")
        private val KEY_PAYMENT_HISTORY_JSON = stringPreferencesKey("payment_history_json")
        private val KEY_APP_CONFIG_BACKUP_JSON = stringPreferencesKey("app_config_backup_json")
        private val KEY_SUBSCRIPTION_BACKUP_JSON = stringPreferencesKey("subscription_backup_json")

        // ---- General App / User Preferences (auth.js clearAllLocalData) ----
        private val KEY_REMEMBERED_EMAIL = stringPreferencesKey("remembered_email")
        private val KEY_APP_SETTINGS_JSON = stringPreferencesKey("app_settings_json")
        private val KEY_AI_USAGE_COUNT = intPreferencesKey("ai_usage_count")
        private val KEY_LAST_EXAM_JSON = stringPreferencesKey("last_exam_json")

        @Volatile
        private var INSTANCE: AppPreferences? = null

        fun getInstance(context: Context): AppPreferences {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: AppPreferences(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val appContext = context.applicationContext
    private val dataStore = appContext.medVixDataStore
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Eager in-memory snapshots so synchronous callers never block the UI thread
    @Volatile
    private var cachedAccessToken: String? = null

    @Volatile
    private var cachedRefreshToken: String? = null

    @Volatile
    private var cachedSessionId: String? = null

    @Volatile
    private var cachedDeviceFingerprint: String? = null

    @Volatile
    private var cachedSelectedPlanJson: String? = null

    @Volatile
    private var cachedCurrentTransactionId: String? = null

    private val safePrefsFlow: Flow<Preferences> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }

    init {
        // Warm in-memory cache asynchronously on first instantiation
        ioScope.launch {
            warmCache()
        }
    }

    /**
     * Suspends until the initial encrypted preferences are decrypted into RAM.
     * Call during Application / Splash startup before checking checkAuth().
     */
    suspend fun warmCache() = withContext(Dispatchers.IO) {
        val prefs = safePrefsFlow.first()
        cachedAccessToken = decryptNullable(prefs[KEY_ENC_ACCESS_TOKEN])
        cachedRefreshToken = decryptNullable(prefs[KEY_ENC_REFRESH_TOKEN])
        cachedSessionId = decryptNullable(prefs[KEY_ENC_SESSION_ID])
        cachedDeviceFingerprint = decryptNullable(prefs[KEY_ENC_DEVICE_FINGERPRINT])
        cachedSelectedPlanJson = prefs[KEY_SELECTED_PLAN_JSON]
        cachedCurrentTransactionId = prefs[KEY_CURRENT_TRANSACTION_ID]
    }

    // ==================== REACTIVE FLOWS ====================

    val accessTokenFlow: Flow<String?> = safePrefsFlow
        .map { prefs -> decryptNullable(prefs[KEY_ENC_ACCESS_TOKEN]) }
        .distinctUntilChanged()

    val isAuthenticatedFlow: Flow<Boolean> = accessTokenFlow
        .map { !it.isNullOrBlank() }
        .distinctUntilChanged()

    val pendingReferralCodeFlow: Flow<String?> = safePrefsFlow
        .map { it[KEY_PENDING_REFERRAL_CODE] }
        .distinctUntilChanged()

    val selectedPlanJsonFlow: Flow<String?> = safePrefsFlow
        .map { it[KEY_SELECTED_PLAN_JSON] }
        .distinctUntilChanged()

    // ==================== AUTH TOKENS & SESSION (auth.js) ====================

    fun getCachedAccessToken(): String? = cachedAccessToken

    suspend fun getAccessToken(): String? = withContext(Dispatchers.IO) {
        cachedAccessToken?.let { return@withContext it }
        val prefs = safePrefsFlow.first()
        decryptNullable(prefs[KEY_ENC_ACCESS_TOKEN]).also { cachedAccessToken = it }
    }

    /**
     * Mirrors auth.js setToken(token):
     * Passing non-null saves encrypted accessToken; passing null/blank clears both
     * accessToken and refreshToken.
     */
    suspend fun setAccessToken(token: String?) = withContext(Dispatchers.IO) {
        if (!token.isNullOrBlank()) {
            val encrypted = encrypt(token)
            dataStore.edit { prefs ->
                prefs[KEY_ENC_ACCESS_TOKEN] = encrypted
            }
            cachedAccessToken = token
        } else {
            clearTokens()
        }
    }

    suspend fun getRefreshToken(): String? = withContext(Dispatchers.IO) {
        cachedRefreshToken?.let { return@withContext it }
        val prefs = safePrefsFlow.first()
        decryptNullable(prefs[KEY_ENC_REFRESH_TOKEN]).also { cachedRefreshToken = it }
    }

    suspend fun setRefreshToken(token: String?) = withContext(Dispatchers.IO) {
        if (!token.isNullOrBlank()) {
            val encrypted = encrypt(token)
            dataStore.edit { prefs ->
                prefs[KEY_ENC_REFRESH_TOKEN] = encrypted
            }
            cachedRefreshToken = token
        } else {
            dataStore.edit { prefs ->
                prefs.remove(KEY_ENC_REFRESH_TOKEN)
            }
            cachedRefreshToken = null
        }
    }

    suspend fun clearTokens() = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs.remove(KEY_ENC_ACCESS_TOKEN)
            prefs.remove(KEY_ENC_REFRESH_TOKEN)
        }
        cachedAccessToken = null
        cachedRefreshToken = null
    }

    fun getCachedSessionId(): String? = cachedSessionId

    suspend fun getSessionId(): String? = withContext(Dispatchers.IO) {
        cachedSessionId?.let { return@withContext it }
        val prefs = safePrefsFlow.first()
        decryptNullable(prefs[KEY_ENC_SESSION_ID]).also { cachedSessionId = it }
    }

    suspend fun setSessionId(sessionId: String?) = withContext(Dispatchers.IO) {
        if (!sessionId.isNullOrBlank()) {
            val encrypted = encrypt(sessionId)
            dataStore.edit { prefs ->
                prefs[KEY_ENC_SESSION_ID] = encrypted
            }
            cachedSessionId = sessionId
        } else {
            dataStore.edit { prefs ->
                prefs.remove(KEY_ENC_SESSION_ID)
            }
            cachedSessionId = null
        }
    }

    // ==================== DEVICE FINGERPRINT (auth.js / security.js) ====================

    fun getCachedDeviceFingerprint(): String? = cachedDeviceFingerprint

    suspend fun getDeviceFingerprint(): String? = withContext(Dispatchers.IO) {
        cachedDeviceFingerprint?.let { return@withContext it }
        val prefs = safePrefsFlow.first()
        decryptNullable(prefs[KEY_ENC_DEVICE_FINGERPRINT]).also { cachedDeviceFingerprint = it }
    }

    suspend fun setDeviceFingerprint(fingerprint: String?) = withContext(Dispatchers.IO) {
        if (!fingerprint.isNullOrBlank()) {
            val encrypted = encrypt(fingerprint)
            dataStore.edit { prefs ->
                prefs[KEY_ENC_DEVICE_FINGERPRINT] = encrypted
            }
            cachedDeviceFingerprint = fingerprint
        } else {
            dataStore.edit { prefs ->
                prefs.remove(KEY_ENC_DEVICE_FINGERPRINT)
            }
            cachedDeviceFingerprint = null
        }
    }

    // ==================== PASSWORD RESET TOKEN (auth.js sessionStorage replacement) ====================

    suspend fun setResetToken(resetToken: String?) = withContext(Dispatchers.IO) {
        if (!resetToken.isNullOrBlank()) {
            val encrypted = encrypt(resetToken)
            val expiresAt = System.currentTimeMillis() + RESET_TOKEN_TTL_MS
            dataStore.edit { prefs ->
                prefs[KEY_ENC_RESET_TOKEN] = encrypted
                prefs[KEY_RESET_TOKEN_EXPIRES_AT] = expiresAt
            }
        } else {
            clearResetToken()
        }
    }

    suspend fun getResetToken(): String? = withContext(Dispatchers.IO) {
        val prefs = safePrefsFlow.first()
        val expiresAt = prefs[KEY_RESET_TOKEN_EXPIRES_AT] ?: 0L
        if (expiresAt > 0L && System.currentTimeMillis() > expiresAt) {
            clearResetToken()
            return@withContext null
        }
        decryptNullable(prefs[KEY_ENC_RESET_TOKEN])
    }

    suspend fun clearResetToken() = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs.remove(KEY_ENC_RESET_TOKEN)
            prefs.remove(KEY_RESET_TOKEN_EXPIRES_AT)
        }
    }

    // ==================== REFERRAL CODE (referral.js / auth.js) ====================

    suspend fun getStoredReferralCode(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_PENDING_REFERRAL_CODE]
    }

    suspend fun setStoredReferralCode(code: String?) = withContext(Dispatchers.IO) {
        val trimmed = code?.trim()
        if (!trimmed.isNullOrBlank() && trimmed.length >= 6) {
            dataStore.edit { prefs ->
                prefs[KEY_PENDING_REFERRAL_CODE] = trimmed
            }
        } else {
            clearStoredReferralCode()
        }
    }

    suspend fun clearStoredReferralCode() = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs.remove(KEY_PENDING_REFERRAL_CODE)
        }
    }

    // ==================== PAYMENT & SUBSCRIPTION PREFS (payment.js / subscription.js) ====================

    fun getCachedSelectedPlanJson(): String? = cachedSelectedPlanJson

    suspend fun getSelectedPlanJson(): String? = withContext(Dispatchers.IO) {
        cachedSelectedPlanJson ?: safePrefsFlow.first()[KEY_SELECTED_PLAN_JSON].also {
            cachedSelectedPlanJson = it
        }
    }

    suspend fun setSelectedPlanJson(planJson: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!planJson.isNullOrBlank()) {
                prefs[KEY_SELECTED_PLAN_JSON] = planJson
            } else {
                prefs.remove(KEY_SELECTED_PLAN_JSON)
            }
        }
        cachedSelectedPlanJson = planJson?.takeIf { it.isNotBlank() }
    }

    fun getCachedCurrentTransaction(): String? = cachedCurrentTransactionId

    suspend fun getCurrentTransaction(): String? = withContext(Dispatchers.IO) {
        cachedCurrentTransactionId ?: safePrefsFlow.first()[KEY_CURRENT_TRANSACTION_ID].also {
            cachedCurrentTransactionId = it
        }
    }

    suspend fun setCurrentTransaction(transactionId: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!transactionId.isNullOrBlank()) {
                prefs[KEY_CURRENT_TRANSACTION_ID] = transactionId
            } else {
                prefs.remove(KEY_CURRENT_TRANSACTION_ID)
            }
        }
        cachedCurrentTransactionId = transactionId?.takeIf { it.isNotBlank() }
    }

    suspend fun getPaymentHistoryJson(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_PAYMENT_HISTORY_JSON]
    }

    suspend fun setPaymentHistoryJson(historyJson: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!historyJson.isNullOrBlank()) {
                prefs[KEY_PAYMENT_HISTORY_JSON] = historyJson
            } else {
                prefs.remove(KEY_PAYMENT_HISTORY_JSON)
            }
        }
    }

    suspend fun getAppConfigBackupJson(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_APP_CONFIG_BACKUP_JSON]
    }

    suspend fun setAppConfigBackupJson(configJson: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!configJson.isNullOrBlank()) {
                prefs[KEY_APP_CONFIG_BACKUP_JSON] = configJson
            } else {
                prefs.remove(KEY_APP_CONFIG_BACKUP_JSON)
            }
        }
    }

    suspend fun getSubscriptionBackupJson(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_SUBSCRIPTION_BACKUP_JSON]
    }

    suspend fun setSubscriptionBackupJson(subJson: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!subJson.isNullOrBlank()) {
                prefs[KEY_SUBSCRIPTION_BACKUP_JSON] = subJson
            } else {
                prefs.remove(KEY_SUBSCRIPTION_BACKUP_JSON)
            }
        }
    }

    // ==================== GENERAL APP PREFERENCES ====================

    suspend fun getRememberedEmail(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_REMEMBERED_EMAIL]
    }

    suspend fun setRememberedEmail(email: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!email.isNullOrBlank()) {
                prefs[KEY_REMEMBERED_EMAIL] = email.trim()
            } else {
                prefs.remove(KEY_REMEMBERED_EMAIL)
            }
        }
    }

    suspend fun getAppSettingsJson(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_APP_SETTINGS_JSON]
    }

    suspend fun setAppSettingsJson(settingsJson: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!settingsJson.isNullOrBlank()) {
                prefs[KEY_APP_SETTINGS_JSON] = settingsJson
            } else {
                prefs.remove(KEY_APP_SETTINGS_JSON)
            }
        }
    }

    suspend fun getAiUsageCount(): Int = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_AI_USAGE_COUNT] ?: 0
    }

    suspend fun setAiUsageCount(count: Int) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs[KEY_AI_USAGE_COUNT] = count.coerceAtLeast(0)
        }
    }

    suspend fun getLastExamJson(): String? = withContext(Dispatchers.IO) {
        safePrefsFlow.first()[KEY_LAST_EXAM_JSON]
    }

    suspend fun setLastExamJson(examJson: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (!examJson.isNullOrBlank()) {
                prefs[KEY_LAST_EXAM_JSON] = examJson
            } else {
                prefs.remove(KEY_LAST_EXAM_JSON)
            }
        }
    }

    // ==================== GENERIC KEY/VALUE ESCAPE HATCH (UI screens) ====================
    //
    // Adds the SharedPreferences-shaped getString/setString/getBoolean/setBoolean family
    // that LoginScreen, BootstrapScreen, MedvixNavHost, and WelcomeScreen call directly.
    // Backed by the same DataStore as the typed methods above.
    //
    // Values written through this API are stored PLAINTEXT (no AES-GCM envelope), so
    // do NOT use it to persist tokens or secrets — use the typed setAccessToken() /
    // setSessionId() / setDeviceFingerprint() methods for anything sensitive.

    suspend fun getString(key: String, defaultValue: String? = null): String? =
        withContext(Dispatchers.IO) {
            safePrefsFlow.first()[stringPreferencesKey(key)] ?: defaultValue
        }

    suspend fun setString(key: String, value: String?) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            if (value == null) {
                prefs.remove(stringPreferencesKey(key))
            } else {
                prefs[stringPreferencesKey(key)] = value
            }
        }
    }

    suspend fun getBoolean(key: String, defaultValue: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            safePrefsFlow.first()[booleanPreferencesKey(key)] ?: defaultValue
        }

    suspend fun setBoolean(key: String, value: Boolean) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs[booleanPreferencesKey(key)] = value
        }
    }

    suspend fun getLong(key: String, defaultValue: Long = 0L): Long =
        withContext(Dispatchers.IO) {
            safePrefsFlow.first()[longPreferencesKey(key)] ?: defaultValue
        }

    suspend fun setLong(key: String, value: Long) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs[longPreferencesKey(key)] = value
        }
    }

    suspend fun getInt(key: String, defaultValue: Int = 0): Int =
        withContext(Dispatchers.IO) {
            safePrefsFlow.first()[intPreferencesKey(key)] ?: defaultValue
        }

    suspend fun setInt(key: String, value: Int) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs[intPreferencesKey(key)] = value
        }
    }

    /**
     * Removes a generic key across every preference type (String/Boolean/Long/Int).
     * Safe to call even if the key was never written.
     */
    suspend fun remove(key: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs.remove(stringPreferencesKey(key))
            prefs.remove(booleanPreferencesKey(key))
            prefs.remove(longPreferencesKey(key))
            prefs.remove(intPreferencesKey(key))
        }
    }

    // ==================== LOGOUT & ACCOUNT DELETION WIPE (auth.js) ====================

    /**
     * Clears active session credentials while keeping rememberedEmail, appConfigBackup,
     * and deviceFingerprint intact (mirrors auth.js logout()).
     */
    suspend fun clearSessionData() = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs.remove(KEY_ENC_ACCESS_TOKEN)
            prefs.remove(KEY_ENC_REFRESH_TOKEN)
            prefs.remove(KEY_ENC_SESSION_ID)
            prefs.remove(KEY_ENC_RESET_TOKEN)
            prefs.remove(KEY_RESET_TOKEN_EXPIRES_AT)
            prefs.remove(KEY_SUBSCRIPTION_BACKUP_JSON)
            prefs.remove(KEY_SELECTED_PLAN_JSON)
            prefs.remove(KEY_CURRENT_TRANSACTION_ID)
        }
        cachedAccessToken = null
        cachedRefreshToken = null
        cachedSessionId = null
        cachedSelectedPlanJson = null
        cachedCurrentTransactionId = null
    }

    /**
     * Wipes every preference key in DataStore (mirrors auth.js clearAllLocalData()
     * called during permanent account deletion).
     */
    suspend fun clearAllLocalData() = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            prefs.clear()
        }
        cachedAccessToken = null
        cachedRefreshToken = null
        cachedSessionId = null
        cachedDeviceFingerprint = null
        cachedSelectedPlanJson = null
        cachedCurrentTransactionId = null
    }

    // ==================== ANDROID KEYSTORE AES-256-GCM ENGINE ====================

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingKey = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existingKey != null) return existingKey

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val packed = ByteBuffer.allocate(4 + iv.size + ciphertext.size)
            .putInt(iv.size)
            .put(iv)
            .put(ciphertext)
            .array()

        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decryptNullable(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return try {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size < 4 + GCM_IV_LENGTH_BYTES + 16) return null

            val buffer = ByteBuffer.wrap(packed)
            val ivLength = buffer.int
            if (ivLength <= 0 || ivLength > 32 || packed.size < 4 + ivLength + 16) return null

            val iv = ByteArray(ivLength)
            buffer.get(iv)
            val ciphertext = ByteArray(buffer.remaining())
            buffer.get(ciphertext)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateSecretKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            // Key invalidated (e.g., OEM keystore reset) or corrupted payload -> fail closed
            null
        }
    }
}