package com.medhurb.app.core.security

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.medhurb.app.data.local.prefs.AppPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.UUID

/**
 * Native Kotlin replacement for scripts/security/device.js.
 *
 * Reads Settings.Secure.ANDROID_ID and android.os.Build metadata directly from the OS,
 * deriving the exact `dv_<32-hex>` identifier and 6-field `deviceInfo` object expected
 * by the Convex backend without Capacitor plugins or WebView fallbacks.
 *
 * Converted from `object` to `class` so [com.medhurb.app.MedvixAppContainer] can
 * construct it with `appContext` + `appPreferences` and inject it into repositories.
 * All method signatures are preserved (they still take `context: Context`) so that
 * existing callers do not need to change.
 */
class DeviceIntegrity(
    val appContext: Context,
    @Suppress("unused")
    val appPreferences: AppPreferences  // reserved for future time/device-based gating
) {

    companion object {
        private const val ID_NAMESPACE = "medvix.device.v1"
        private val MEDVIX_ID_REGEX = Regex("^dv_[0-9a-f]{32}$")

        @Volatile
        private var compatibilityInstance: DeviceIntegrity? = null

        private fun instance(context: Context): DeviceIntegrity =
            compatibilityInstance ?: synchronized(this) {
                compatibilityInstance ?: DeviceIntegrity(
                    context.applicationContext,
                    AppPreferences.getInstance(context.applicationContext)
                ).also { compatibilityInstance = it }
            }

        // Compatibility facade for SecurityManager's legacy static call sites.
        fun initialize(context: Context): DeviceIdentity =
            instance(context).initialize(context)

        fun getDeviceId(context: Context): String =
            instance(context).getDeviceId(context)

        fun getDeviceInfo(context: Context): DeviceInfoDto =
            instance(context).getDeviceInfo(context)

        fun buildDeviceIdentity(context: Context): DeviceIdentity =
            instance(context).buildDeviceIdentity(context)

        fun clearCache(context: Context) {
            instance(context).clearCache()
        }
    }

    @Volatile
    private var cachedDeviceId: String? = null

    @Volatile
    private var cachedDeviceInfo: DeviceInfoDto? = null

    @Serializable
    data class DeviceInfoDto(
        val platform: String = "android",
        val browser: String? = null,
        val model: String?,
        val osName: String = "Android",
        val osVersion: String?,
        val appVersion: String?
    ) {
        fun toJsonObject(): JsonObject = buildJsonObject {
            put("platform", platform)
            put("browser", browser)
            put("model", model)
            put("osName", osName)
            put("osVersion", osVersion)
            put("appVersion", appVersion)
        }
    }

    data class DeviceIdentity(
        val deviceId: String,
        val deviceInfo: DeviceInfoDto
    ) {
        fun toJsonObject(): JsonObject = buildJsonObject {
            put("deviceId", deviceId)
            put("deviceInfo", deviceInfo.toJsonObject())
        }
    }

    /**
     * Initializes and caches device identity at app startup (Application.onCreate).
     */
    fun initialize(context: Context): DeviceIdentity {
        val id = getDeviceId(context)
        val info = getDeviceInfo(context)
        return DeviceIdentity(deviceId = id, deviceInfo = info)
    }

    /**
     * Returns the canonical MedVix device ID (`dv_<32-hex>`).
     * Derived from SHA-256("medvix.device.v1:android:" + ANDROID_ID).
     */
    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        cachedDeviceId?.let { if (MEDVIX_ID_REGEX.matches(it)) return it }

        val appContext = context.applicationContext
        val rawAndroidId = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.ANDROID_ID
        )?.takeIf { it.isNotBlank() && it != "9774d56d682e549c" }
            ?: getOrCreateFallbackInstallationId(appContext)

        val derived = deriveMedvixId("android:$rawAndroidId")
        cachedDeviceId = derived
        return derived
    }

    /**
     * Returns the exact 6-field DeviceInfoDto expected by Convex auth actions.
     */
    fun getDeviceInfo(context: Context): DeviceInfoDto {
        cachedDeviceInfo?.let { return it }

        val appContext = context.applicationContext
        val versionName = try {
            appContext.packageManager
                .getPackageInfo(appContext.packageName, 0)
                .versionName
        } catch (_: Exception) {
            null
        }

        val info = DeviceInfoDto(
            platform = "android",
            browser = null,
            model = Build.MODEL?.takeIf { it.isNotBlank() },
            osName = "Android",
            osVersion = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() },
            appVersion = versionName
        )
        cachedDeviceInfo = info
        return info
    }

    /**
     * Canonical payload for login, register, googleSignIn, and device actions.
     */
    fun buildDeviceIdentity(context: Context): DeviceIdentity {
        return DeviceIdentityPayload(
            deviceId = getDeviceId(context),
            deviceInfo = getDeviceInfo(context)
        )
    }

    fun getCachedDeviceId(): String? = cachedDeviceId
    fun getCachedDeviceInfo(): DeviceInfoDto? = cachedDeviceInfo

    fun clearCache() {
        cachedDeviceId = null
        cachedDeviceInfo = null
    }

    private fun deriveMedvixId(source: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$ID_NAMESPACE:$source".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "dv_${hex.take(32)}"
    }

    /**
     * Rare edge-case fallback only if ANDROID_ID is null or emulator-default.
     */
    private fun getOrCreateFallbackInstallationId(appContext: Context): String {
        val prefs = appContext.getSharedPreferences("medvix_device_fallback", Context.MODE_PRIVATE)
        val existing = prefs.getString("raw_uuid", null)
        if (!existing.isNullOrBlank()) return existing
        val created = "android-${UUID.randomUUID()}"
        prefs.edit().putString("raw_uuid", created).apply()
        return created
    }
}