package com.medhurb.app.core.security

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.media.MediaDrm
import android.os.Build
import android.os.Debug
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * Complete native Android device identity, Keystore-backed persistence,
 * clone/drift detection, and runtime environment integrity engine.
 *
 * Replaces legacy `security/device.js` with zero runtime permissions
 * and zero extra hardware-feature requirements (API 26+).
 */
class DeviceIdentity(
    context: Context,
    private val namespaceSalt: String = DEFAULT_NAMESPACE_SALT,
    private val expectedSigningCertSha256: Set<String> = emptySet(),
    private val nowProvider: () -> Long = System::currentTimeMillis
) {

    enum class IdSource {
        ANDROID_ID,
        WIDEVINE_DRM,
        INSTALL_FALLBACK
    }

    enum class RiskLevel {
        LOW,
        MEDIUM,
        HIGH,
        CRITICAL
    }

    enum class KeystoreSecurityLevel {
        STRONGBOX,
        HARDWARE_TEE,
        SOFTWARE,
        UNAVAILABLE
    }

    data class DriftState(
        val androidIdChanged: Boolean = false,
        val hardwareChanged: Boolean = false,
        val keystoreResetDetected: Boolean = false,
        val cloneSuspected: Boolean = false,
        val driftCount: Int = 0
    )

    data class HardwareProfile(
        val manufacturer: String,
        val brand: String,
        val model: String,
        val device: String,
        val product: String,
        val hardware: String,
        val board: String,
        val bootloader: String,
        val deviceName: String,
        val supportedAbis: List<String>,
        val primaryAbi: String,
        val cpuCores: Int,
        val totalRamMb: Long,
        val screenWidthPx: Int,
        val screenHeightPx: Int,
        val densityDpi: Int,
        val isTablet: Boolean
    )

    data class AppAndOsInfo(
        val platform: String = PLATFORM_ANDROID,
        val osVersion: String,
        val sdkInt: Int,
        val securityPatch: String,
        val buildTags: String,
        val buildType: String,
        val buildFingerprintHash: String,
        val packageName: String,
        val appVersion: String,
        val appVersionCode: Long,
        val installerPackage: String?,
        val isInstalledFromPlayStore: Boolean,
        val locale: String,
        val language: String,
        val country: String,
        val timezone: String
    )

    data class IntegritySignals(
        val isRooted: Boolean,
        val isEmulator: Boolean,
        val isDebuggable: Boolean,
        val isDebuggerAttached: Boolean,
        val isAdbEnabled: Boolean,
        val isDeveloperOptionsEnabled: Boolean,
        val isHookFrameworkDetected: Boolean,
        val signingCertSha256: String?,
        val signingCertsSha256: List<String>,
        val isSignatureValid: Boolean,
        val keystoreSecurityLevel: KeystoreSecurityLevel,
        val isKeystoreHardwareBacked: Boolean,
        val isStrongBoxBacked: Boolean,
        val widevineSecurityLevel: String,
        val isDevEnvironment: Boolean,
        val isCompromised: Boolean,
        val integrityScore: Int,
        val riskLevel: RiskLevel,
        val riskReasons: List<String>
    )

    /**
     * Compact DTO aligned with Convex `devices` registration / auth payloads.
     */
    data class DeviceInfoDto(
        val deviceId: String,
        val installId: String,
        val hardwareFingerprint: String,
        val compositeFingerprint: String,
        val idSource: String,
        val platform: String,
        val model: String,
        val manufacturer: String,
        val brand: String,
        val deviceName: String,
        val osVersion: String,
        val sdkInt: Int,
        val appVersion: String,
        val appVersionCode: Long,
        val isRooted: Boolean,
        val isEmulator: Boolean,
        val isCompromised: Boolean,
        val integrityScore: Int,
        val riskLevel: String,
        val signingCertSha256: String?,
        val isInstalledFromPlayStore: Boolean,
        val locale: String,
        val timezone: String,
        val firstSeenAtMs: Long,
        val collectedAtMs: Long
    ) {
        fun toJsonObject(): JsonObject = buildJsonObject {
            put("deviceId", deviceId)
            put("installId", installId)
            put("hardwareFingerprint", hardwareFingerprint)
            put("compositeFingerprint", compositeFingerprint)
            put("idSource", idSource)
            put("platform", platform)
            put("model", model)
            put("manufacturer", manufacturer)
            put("brand", brand)
            put("deviceName", deviceName)
            put("osVersion", osVersion)
            put("sdkInt", sdkInt)
            put("appVersion", appVersion)
            put("appVersionCode", appVersionCode)
            put("isRooted", isRooted)
            put("isEmulator", isEmulator)
            put("isCompromised", isCompromised)
            put("integrityScore", integrityScore)
            put("riskLevel", riskLevel)
            signingCertSha256?.let { put("signingCertSha256", it) }
            put("isInstalledFromPlayStore", isInstalledFromPlayStore)
            put("locale", locale)
            put("timezone", timezone)
            put("firstSeenAtMs", firstSeenAtMs)
            put("collectedAtMs", collectedAtMs)
        }
    }

    /**
     * Full identity snapshot combining IDs, hardware profile, OS/app metadata,
     * drift flags, and runtime integrity signals.
     */
    data class Snapshot(
        val deviceId: String,
        val installId: String,
        val hardwareFingerprint: String,
        val compositeFingerprint: String,
        val idSource: IdSource,
        val widevineIdHash: String?,
        val androidIdHash: String?,
        val firstSeenAtMs: Long,
        val collectedAtMs: Long,
        val hardware: HardwareProfile,
        val osAndApp: AppAndOsInfo,
        val integrity: IntegritySignals,
        val drift: DriftState
    ) {
        val platform: String get() = osAndApp.platform
        val deviceName: String get() = hardware.deviceName
        val shortFingerprint: String get() = hardwareFingerprint.removePrefix(PREFIX_FINGERPRINT).take(12)

        fun toDeviceInfoDto(): DeviceInfoDto = DeviceInfoDto(
            deviceId = deviceId,
            installId = installId,
            hardwareFingerprint = hardwareFingerprint,
            compositeFingerprint = compositeFingerprint,
            idSource = idSource.name,
            platform = osAndApp.platform,
            model = hardware.model,
            manufacturer = hardware.manufacturer,
            brand = hardware.brand,
            deviceName = hardware.deviceName,
            osVersion = osAndApp.osVersion,
            sdkInt = osAndApp.sdkInt,
            appVersion = osAndApp.appVersion,
            appVersionCode = osAndApp.appVersionCode,
            isRooted = integrity.isRooted,
            isEmulator = integrity.isEmulator,
            isCompromised = integrity.isCompromised,
            integrityScore = integrity.integrityScore,
            riskLevel = integrity.riskLevel.name,
            signingCertSha256 = integrity.signingCertSha256,
            isInstalledFromPlayStore = osAndApp.isInstalledFromPlayStore,
            locale = osAndApp.locale,
            timezone = osAndApp.timezone,
            firstSeenAtMs = firstSeenAtMs,
            collectedAtMs = collectedAtMs
        )

        fun toHeaders(): Map<String, String> = buildMap {
            put("X-Medvix-Device-Id", deviceId)
            put("X-Medvix-Install-Id", installId)
            put("X-Medvix-Device-Fingerprint", hardwareFingerprint)
            put("X-Medvix-Platform", osAndApp.platform)
            put("X-Medvix-App-Version", osAndApp.appVersion)
            put("X-Medvix-App-Version-Code", osAndApp.appVersionCode.toString())
            put("X-Medvix-Integrity-Score", integrity.integrityScore.toString())
        }

        fun toDeviceRegistrationPayload(token: String? = null): JsonObject = buildJsonObject {
            if (!token.isNullOrBlank()) {
                put("token", token)
            }
            put("deviceId", deviceId)
            put("installId", installId)
            put("fingerprint", compositeFingerprint)
            put("hardwareFingerprint", hardwareFingerprint)
            put("platform", osAndApp.platform)
            put("model", hardware.model)
            put("manufacturer", hardware.manufacturer)
            put("brand", hardware.brand)
            put("deviceName", hardware.deviceName)
            put("osVersion", osAndApp.osVersion)
            put("sdkInt", osAndApp.sdkInt)
            put("appVersion", osAndApp.appVersion)
            put("appVersionCode", osAndApp.appVersionCode)
            put("locale", osAndApp.locale)
            put("timezone", osAndApp.timezone)
            put("isRooted", integrity.isRooted)
            put("isEmulator", integrity.isEmulator)
            put("isCompromised", integrity.isCompromised)
            put("integrityScore", integrity.integrityScore)
            put("riskLevel", integrity.riskLevel.name)
            put("cloneSuspected", drift.cloneSuspected)
        }

        fun toDiagnosticsJson(): JsonObject = buildJsonObject {
            put("deviceId", deviceId)
            put("installId", installId)
            put("idSource", idSource.name)
            put("hardwareFingerprint", hardwareFingerprint)
            put("compositeFingerprint", compositeFingerprint)
            put("widevineIdHash", widevineIdHash ?: "")
            put("androidIdHash", androidIdHash ?: "")
            put("firstSeenAtMs", firstSeenAtMs)
            put("collectedAtMs", collectedAtMs)
            put("hardware", buildJsonObject {
                put("manufacturer", hardware.manufacturer)
                put("brand", hardware.brand)
                put("model", hardware.model)
                put("device", hardware.device)
                put("product", hardware.product)
                put("hardware", hardware.hardware)
                put("board", hardware.board)
                put("deviceName", hardware.deviceName)
                put("primaryAbi", hardware.primaryAbi)
                put("supportedAbis", JsonArray(hardware.supportedAbis.map(::JsonPrimitive)))
                put("cpuCores", hardware.cpuCores)
                put("totalRamMb", hardware.totalRamMb)
                put("screenWidthPx", hardware.screenWidthPx)
                put("screenHeightPx", hardware.screenHeightPx)
                put("densityDpi", hardware.densityDpi)
                put("isTablet", hardware.isTablet)
            })
            put("osAndApp", buildJsonObject {
                put("platform", osAndApp.platform)
                put("osVersion", osAndApp.osVersion)
                put("sdkInt", osAndApp.sdkInt)
                put("securityPatch", osAndApp.securityPatch)
                put("buildTags", osAndApp.buildTags)
                put("buildType", osAndApp.buildType)
                put("buildFingerprintHash", osAndApp.buildFingerprintHash)
                put("packageName", osAndApp.packageName)
                put("appVersion", osAndApp.appVersion)
                put("appVersionCode", osAndApp.appVersionCode)
                put("installerPackage", osAndApp.installerPackage ?: "")
                put("isInstalledFromPlayStore", osAndApp.isInstalledFromPlayStore)
                put("locale", osAndApp.locale)
                put("timezone", osAndApp.timezone)
            })
            put("integrity", buildJsonObject {
                put("isRooted", integrity.isRooted)
                put("isEmulator", integrity.isEmulator)
                put("isDebuggable", integrity.isDebuggable)
                put("isDebuggerAttached", integrity.isDebuggerAttached)
                put("isAdbEnabled", integrity.isAdbEnabled)
                put("isDeveloperOptionsEnabled", integrity.isDeveloperOptionsEnabled)
                put("isHookFrameworkDetected", integrity.isHookFrameworkDetected)
                put("signingCertSha256", integrity.signingCertSha256 ?: "")
                put("isSignatureValid", integrity.isSignatureValid)
                put("keystoreSecurityLevel", integrity.keystoreSecurityLevel.name)
                put("isKeystoreHardwareBacked", integrity.isKeystoreHardwareBacked)
                put("isStrongBoxBacked", integrity.isStrongBoxBacked)
                put("widevineSecurityLevel", integrity.widevineSecurityLevel)
                put("isDevEnvironment", integrity.isDevEnvironment)
                put("isCompromised", integrity.isCompromised)
                put("integrityScore", integrity.integrityScore)
                put("riskLevel", integrity.riskLevel.name)
                put("riskReasons", JsonArray(integrity.riskReasons.map(::JsonPrimitive)))
            })
            put("drift", buildJsonObject {
                put("androidIdChanged", drift.androidIdChanged)
                put("hardwareChanged", drift.hardwareChanged)
                put("keystoreResetDetected", drift.keystoreResetDetected)
                put("cloneSuspected", drift.cloneSuspected)
                put("driftCount", drift.driftCount)
            })
        }
    }

    companion object {
        const val PLATFORM_ANDROID = "android"
        const val DEFAULT_NAMESPACE_SALT = "medvix:android:device:v1"

        private const val PREFIX_DEVICE_ID = "dv_"
        private const val PREFIX_INSTALL_ID = "in_"
        private const val PREFIX_FINGERPRINT = "fp_"
        private const val PREFIX_COMPOSITE_FP = "cfp_"

        private const val PREFS_NAME = "medvix_device_identity_vault"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "medvix_device_identity_aes_key_v1"
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        private const val PREF_ENCRYPTED_STATE = "vault_state_v1"
        private const val PREF_PLAIN_INSTALL_FALLBACK = "fallback_install_id_v1"
        private const val PREF_FIRST_SEEN = "first_seen_at_ms"
        private const val PREF_BASELINE_ANDROID_HASH = "baseline_android_hash"
        private const val PREF_BASELINE_HW_FP = "baseline_hw_fp"
        private const val PREF_DRIFT_COUNT = "drift_count"

        private const val PLAY_STORE_INSTALLER = "com.android.vending"
        private const val MAX_MAPS_LINES_SCANNED = 8_000
        private const val TABLET_MIN_SMALLEST_WIDTH_DP = 600

        private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

        // Known broken / placeholder ANDROID_ID values on emulators and certain OEM ROMs
        private val INVALID_ANDROID_IDS = setOf(
            "9774d56d682e549c",
            "0000000000000000",
            "ffffffffffffffff"
        )

        private val ROOT_BINARY_PATHS = arrayOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/system/su",
            "/system/bin/.ext/.su",
            "/system/usr/we-need-root/su-backup",
            "/system/xbin/mu",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/data/local/bin/su",
            "/data/local/xbin/su",
            "/data/adb/magisk",
            "/data/adb/ksu",
            "/data/adb/ap",
            "/sbin/.magisk",
            "/cache/.disable_magisk",
            "/system/app/Superuser.apk",
            "/system/app/SuperSU.apk"
        )

        private val ROOT_PACKAGES = arrayOf(
            "com.topjohnwu.magisk",
            "io.github.vvb2060.magisk",
            "me.weishu.kernelsu",
            "me.bmax.apatch",
            "eu.chainfire.supersu",
            "com.koushikdutta.superuser",
            "com.noshufou.android.su",
            "com.thirdparty.superuser",
            "com.yellowes.su"
        )

        private val HOOK_MAP_MARKERS = arrayOf(
            "frida-agent",
            "frida-gadget",
            "libfrida",
            "linjector",
            "libxposed",
            "xposedbridge",
            "lsposed",
            "libsubstrate",
            "com.saurik.substrate",
            "libzygisk",
            "riru_core"
        )

        private val HOOK_STACK_MARKERS = arrayOf(
            "de.robv.android.xposed.XposedBridge",
            "de.robv.android.xposed.XC_MethodHook",
            "org.lsposed.lspd",
            "com.saurik.substrate.MS$",
            "com.elderdrivers.riru",
            "io.github.libxposed"
        )

        private val EMULATOR_DEVICE_FILES = arrayOf(
            "/dev/qemu_pipe",
            "/dev/socket/qemud",
            "/dev/socket/genyd",
            "/dev/socket/baseband_genyd",
            "/dev/goldfish_pipe",
            "/system/lib/libc_malloc_debug_qemu.so",
            "/system/bin/qemu-props"
        )
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val buildLock = Any()

    private val normalizedExpectedCerts: Set<String> = expectedSigningCertSha256
        .map { it.trim().replace(":", "").lowercase(Locale.US) }
        .filter { it.isNotEmpty() }
        .toSet()

    @Volatile
    private var cachedSnapshot: Snapshot? = null

    private val _identityState = MutableStateFlow<Snapshot?>(null)
    val identityState: StateFlow<Snapshot?> = _identityState.asStateFlow()

    // ==================== PUBLIC API ====================

    /**
     * Thread-safe identity builder. Returns the cached snapshot unless [forceRefresh] is true.
     * Safe to invoke from `Dispatchers.IO` or directly from `MedvixAppCoordinator`.
     */
    fun buildDeviceIdentity(forceRefresh: Boolean = false): Snapshot {
        if (!forceRefresh) {
            cachedSnapshot?.let { return it }
        }
        synchronized(buildLock) {
            if (!forceRefresh) {
                cachedSnapshot?.let { return it }
            }
            val built = collectSnapshot()
            cachedSnapshot = built
            _identityState.value = built
            return built
        }
    }

    /**
     * Coroutine-friendly wrapper guaranteeing execution on [Dispatchers.IO].
     */
    suspend fun buildDeviceIdentityAsync(forceRefresh: Boolean = false): Snapshot =
        withContext(Dispatchers.IO) {
            buildDeviceIdentity(forceRefresh = forceRefresh)
        }

    fun getCached(): Snapshot? = cachedSnapshot

    fun getDeviceId(): String = buildDeviceIdentity(forceRefresh = false).deviceId

    fun getInstallId(): String = buildDeviceIdentity(forceRefresh = false).installId

    fun getShortFingerprint(): String = buildDeviceIdentity(forceRefresh = false).shortFingerprint

    fun getDeviceInfoDto(forceRefresh: Boolean = false): DeviceInfoDto =
        buildDeviceIdentity(forceRefresh = forceRefresh).toDeviceInfoDto()

    fun getRequestHeaders(forceRefresh: Boolean = false): Map<String, String> =
        buildDeviceIdentity(forceRefresh = forceRefresh).toHeaders()

    fun isDeviceCompromised(forceRefresh: Boolean = false): Boolean =
        buildDeviceIdentity(forceRefresh = forceRefresh).integrity.isCompromised

    /**
     * Rotates the per-install ID (e.g., on explicit full account wipe) while preserving
     * the hardware-derived `dv_<32-hex>` identifier.
     */
    fun rotateInstallId(): String {
        synchronized(buildLock) {
            val freshInstallId = generateInstallId()
            val stored = loadPersistedState()
            val nextState = stored.state.copy(
                installId = freshInstallId,
                firstSeenAtMs = nowProvider()
            )
            savePersistedState(nextState)
            val refreshed = collectSnapshot()
            cachedSnapshot = refreshed
            _identityState.value = refreshed
            return freshInstallId
        }
    }

    /**
     * Re-anchors stored baseline hashes to the current device after server-approved
     * re-verification. Never call automatically during suspected clone events.
     */
    fun reanchorBaseline() {
        synchronized(buildLock) {
            val snap = collectSnapshot()
            prefs.edit()
                .putString(PREF_BASELINE_ANDROID_HASH, snap.androidIdHash.orEmpty())
                .putString(PREF_BASELINE_HW_FP, snap.hardwareFingerprint)
                .putInt(PREF_DRIFT_COUNT, 0)
                .apply()
            val updated = collectSnapshot()
            cachedSnapshot = updated
            _identityState.value = updated
        }
    }

    /**
     * Wipes persisted vault state (primarily for diagnostics or factory reset flows).
     */
    fun clearStoredState() {
        synchronized(buildLock) {
            prefs.edit().clear().apply()
            runCatching {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                if (ks.containsAlias(KEY_ALIAS)) {
                    ks.deleteEntry(KEY_ALIAS)
                }
            }
            cachedSnapshot = null
            _identityState.value = null
        }
    }

    fun exportDiagnosticsJson(): String =
        buildDeviceIdentity(forceRefresh = true).toDiagnosticsJson().toString()

    // ==================== CORE COLLECTION ====================

    private fun collectSnapshot(): Snapshot {
        val nowMs = nowProvider()
        val persistedLoad = loadPersistedState()
        val existingState = persistedLoad.state
        var installId = existingState.installId
        val firstSeenAtMs = existingState.firstSeenAtMs.takeIf { it > 0L } ?: nowMs

        if (installId.isBlank()) {
            installId = generateInstallId()
        }

        // 1. Hardware & OS / App metadata
        val hardware = collectHardwareProfile()
        val osAndApp = collectAppAndOsInfo()

        // 2. Identifiers (raw seeds are never persisted or exposed)
        val rawAndroidId = readValidAndroidId()
        val androidIdHash = rawAndroidId?.let { sha256Hex("$namespaceSalt:aid:$it").take(32) }

        val widevineInfo = readWidevineInfo()
        val widevineIdHash = widevineInfo.deviceIdHash

        val (deviceId, idSource) = when {
            rawAndroidId != null ->
                PREFIX_DEVICE_ID + sha256Hex("$namespaceSalt:$rawAndroidId").take(32) to IdSource.ANDROID_ID
            widevineIdHash != null ->
                PREFIX_DEVICE_ID + sha256Hex("$namespaceSalt:wv:$widevineIdHash").take(32) to IdSource.WIDEVINE_DRM
            else ->
                PREFIX_DEVICE_ID + sha256Hex("$namespaceSalt:fb:$installId").take(32) to IdSource.INSTALL_FALLBACK
        }

        // 3. OTA-safe hardware fingerprint (excludes OS version, security patch, app version, locale)
        val hwMaterial = listOf(
            hardware.manufacturer.lowercase(Locale.US),
            hardware.brand.lowercase(Locale.US),
            hardware.model.lowercase(Locale.US),
            hardware.device.lowercase(Locale.US),
            hardware.product.lowercase(Locale.US),
            hardware.hardware.lowercase(Locale.US),
            hardware.board.lowercase(Locale.US),
            hardware.supportedAbis.joinToString(",").lowercase(Locale.US)
        ).joinToString("|")
        val hardwareFingerprint = PREFIX_FINGERPRINT + sha256Hex("$namespaceSalt:hw:$hwMaterial").take(32)

        // 4. Signing certificate & Keystore backing
        val signingCerts = readSigningCertsSha256()
        val primaryCert = signingCerts.firstOrNull()
        val isSignatureValid = if (normalizedExpectedCerts.isEmpty()) {
            primaryCert != null
        } else {
            signingCerts.any { cert ->
                normalizedExpectedCerts.any { expected -> constantTimeEquals(cert, expected) }
            }
        }

        val keystoreLevel = inspectKeystoreSecurityLevel()
        val isHardwareBacked =
            keystoreLevel == KeystoreSecurityLevel.STRONGBOX ||
                keystoreLevel == KeystoreSecurityLevel.HARDWARE_TEE
        val isStrongBox = keystoreLevel == KeystoreSecurityLevel.STRONGBOX

        // 5. Composite fingerprint binding device + install + hardware + signature
        val compositeMaterial = listOf(
            deviceId,
            installId,
            hardwareFingerprint,
            primaryCert.orEmpty()
        ).joinToString("|")
        val compositeFingerprint = PREFIX_COMPOSITE_FP + sha256Hex("$namespaceSalt:cfp:$compositeMaterial").take(32)

        // 6. Clone / drift evaluation & baseline persistence
        val drift = evaluateAndPersistDrift(
            androidIdHash = androidIdHash,
            hardwareFingerprint = hardwareFingerprint,
            keystoreResetDetected = persistedLoad.keystoreResetDetected
        )
        if (existingState.installId.isBlank() ||
            existingState.firstSeenAtMs <= 0L ||
            persistedLoad.keystoreResetDetected
        ) {
            savePersistedState(
                PersistedVaultState(
                    installId = installId,
                    firstSeenAtMs = firstSeenAtMs
                )
            )
        }

        // 7. Integrity & risk scoring
        val integrity = evaluateIntegrity(
            hardware = hardware,
            osAndApp = osAndApp,
            signingCerts = signingCerts,
            primaryCert = primaryCert,
            isSignatureValid = isSignatureValid,
            keystoreLevel = keystoreLevel,
            isHardwareBacked = isHardwareBacked,
            isStrongBox = isStrongBox,
            widevineSecurityLevel = widevineInfo.securityLevel,
            drift = drift
        )

        return Snapshot(
            deviceId = deviceId,
            installId = installId,
            hardwareFingerprint = hardwareFingerprint,
            compositeFingerprint = compositeFingerprint,
            idSource = idSource,
            widevineIdHash = widevineIdHash,
            androidIdHash = androidIdHash,
            firstSeenAtMs = firstSeenAtMs,
            collectedAtMs = nowMs,
            hardware = hardware,
            osAndApp = osAndApp,
            integrity = integrity,
            drift = drift
        )
    }

    // ==================== HARDWARE, OS & APP METADATA ====================

    private fun collectHardwareProfile(): HardwareProfile {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val brand = Build.BRAND.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val device = Build.DEVICE.orEmpty().trim()
        val product = Build.PRODUCT.orEmpty().trim()
        val hardware = Build.HARDWARE.orEmpty().trim()
        val board = Build.BOARD.orEmpty().trim()
        val bootloader = Build.BOOTLOADER.orEmpty().trim()
        val abis = Build.SUPPORTED_ABIS?.filter { !it.isNullOrBlank() } ?: emptyList()

        val deviceName = when {
            model.isBlank() && manufacturer.isBlank() -> "Android Device"
            model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isBlank() -> model
            else -> "$manufacturer $model".trim()
        }

        val dm = appContext.resources.displayMetrics
        val config = appContext.resources.configuration
        val totalRamMb = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem / (1024L * 1024L)
        }.getOrDefault(0L)

        return HardwareProfile(
            manufacturer = manufacturer,
            brand = brand,
            model = model,
            device = device,
            product = product,
            hardware = hardware,
            board = board,
            bootloader = bootloader,
            deviceName = deviceName,
            supportedAbis = abis,
            primaryAbi = abis.firstOrNull().orEmpty(),
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            totalRamMb = totalRamMb,
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            densityDpi = dm.densityDpi,
            isTablet = config.smallestScreenWidthDp >= TABLET_MIN_SMALLEST_WIDTH_DP
        )
    }

    private fun collectAppAndOsInfo(): AppAndOsInfo {
        val pkgName = appContext.packageName
        val pkgInfo = getPackageInfoCompat(pkgName, flags = 0)
        val versionName = pkgInfo?.versionName.orEmpty().ifBlank { "unknown" }
        val versionCode = pkgInfo?.let(::readVersionCodeCompat) ?: 0L
        val installerPackage = readInstallerPackage(pkgName)
        val localeObj = Locale.getDefault()

        return AppAndOsInfo(
            platform = PLATFORM_ANDROID,
            osVersion = Build.VERSION.RELEASE.orEmpty().ifBlank { Build.VERSION.SDK_INT.toString() },
            sdkInt = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty(),
            buildTags = Build.TAGS.orEmpty(),
            buildType = Build.TYPE.orEmpty(),
            buildFingerprintHash = sha256Hex(Build.FINGERPRINT.orEmpty()).take(32),
            packageName = pkgName,
            appVersion = versionName,
            appVersionCode = versionCode,
            installerPackage = installerPackage,
            isInstalledFromPlayStore = installerPackage == PLAY_STORE_INSTALLER,
            locale = localeObj.toLanguageTag(),
            language = localeObj.language.orEmpty(),
            country = localeObj.country.orEmpty(),
            timezone = TimeZone.getDefault().id.orEmpty()
        )
    }

    private fun readValidAndroidId(): String? {
        return runCatching {
            val id = Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.ANDROID_ID
            )?.trim()?.lowercase(Locale.US)
            if (id.isNullOrBlank() || id.length < 8 || id in INVALID_ANDROID_IDS) {
                null
            } else {
                id
            }
        }.getOrNull()
    }

    private data class WidevineInfo(
        val deviceIdHash: String? = null,
        val securityLevel: String = "UNKNOWN"
    )

    private fun readWidevineInfo(): WidevineInfo {
        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(WIDEVINE_UUID)
            val rawId = runCatching {
                drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            }.getOrNull()
            val secLevel = runCatching {
                drm.getPropertyString("securityLevel")?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: "UNKNOWN"

            val hashed = rawId
                ?.takeIf { it.isNotEmpty() }
                ?.let { sha256Hex("$namespaceSalt:drm:${bytesToHex(it)}").take(32) }

            WidevineInfo(deviceIdHash = hashed, securityLevel = secLevel)
        } catch (_: Exception) {
            WidevineInfo()
        } finally {
            drm?.let { instance ->
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        instance.close()
                    } else {
                        @Suppress("DEPRECATION")
                        instance.release()
                    }
                }
            }
        }
    }

    private fun readSigningCertsSha256(): List<String> {
        return runCatching {
            val pm = appContext.packageManager
            val pkg = appContext.packageName
            val sigs: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val flags = PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                }
                val signingInfo = info.signingInfo ?: return emptyList()
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners ?: emptyArray()
                } else {
                    signingInfo.signingCertificateHistory ?: emptyArray()
                }
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures ?: emptyArray()
            }

            sigs.map { sha256Hex(it.toByteArray()) }
                .distinct()
                .sorted()
        }.getOrDefault(emptyList())
    }

    private fun readInstallerPackage(pkgName: String): String? {
        return runCatching {
            val pm = appContext.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pm.getInstallSourceInfo(pkgName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                pm.getInstallerPackageName(pkgName)
            }
        }.getOrNull()
    }

    private fun getPackageInfoCompat(pkgName: String, flags: Int): PackageInfo? {
        return runCatching {
            val pm = appContext.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkgName, flags)
            }
        }.getOrNull()
    }

    private fun readVersionCodeCompat(pkgInfo: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }
    }

    // ==================== INTEGRITY & RISK EVALUATION ====================

    private fun evaluateIntegrity(
        hardware: HardwareProfile,
        osAndApp: AppAndOsInfo,
        signingCerts: List<String>,
        primaryCert: String?,
        isSignatureValid: Boolean,
        keystoreLevel: KeystoreSecurityLevel,
        isHardwareBacked: Boolean,
        isStrongBox: Boolean,
        widevineSecurityLevel: String,
        drift: DriftState
    ): IntegritySignals {
        val isRooted = detectRoot()
        val isEmulator = detectEmulator(hardware)
        val isDebuggable = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val isDebuggerAttached = Debug.isDebuggerConnected() || Debug.waitingForDebugger()
        val isAdbEnabled = readGlobalInt(Settings.Global.ADB_ENABLED) == 1
        val isDeveloperOptionsEnabled =
            readGlobalInt(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == 1
        val isHookDetected = detectHookingFrameworks()

        val reasons = mutableListOf<String>()
        var score = 100

        if (!isSignatureValid) {
            score -= 50
            reasons += if (primaryCert == null) "signing_cert_unreadable" else "signing_cert_mismatch"
        }
        if (isHookDetected) {
            score -= 40
            reasons += "hook_framework_detected"
        }
        if (isRooted) {
            score -= 35
            reasons += "root_indicators_detected"
        }
        if (drift.cloneSuspected) {
            score -= 30
            reasons += "identity_clone_suspected"
        } else if (drift.hardwareChanged) {
            score -= 10
            reasons += "hardware_fingerprint_changed"
        }
        if (drift.keystoreResetDetected) {
            score -= 10
            reasons += "keystore_reset_detected"
        }
        if (isEmulator) {
            score -= 25
            reasons += "emulator_detected"
        }
        if (isDebuggerAttached) {
            score -= 20
            reasons += "debugger_attached"
        }
        if (isDebuggable) {
            score -= 10
            reasons += "app_debuggable"
        }
        if (isAdbEnabled) {
            score -= 5
            reasons += "adb_enabled"
        }
        if (isDeveloperOptionsEnabled) {
            score -= 2
            reasons += "developer_options_enabled"
        }
        if (!isHardwareBacked) {
            score -= 5
            reasons += "keystore_not_hardware_backed"
        }

        val clampedScore = score.coerceIn(0, 100)
        val isDevEnvironment = isDebuggable || isDebuggerAttached || isAdbEnabled || isDeveloperOptionsEnabled
        val isCompromised = !isSignatureValid || isHookDetected || isRooted || drift.cloneSuspected

        val riskLevel = when {
            !isSignatureValid || isHookDetected || clampedScore < 40 -> RiskLevel.CRITICAL
            isRooted || drift.cloneSuspected || clampedScore < 65 -> RiskLevel.HIGH
            isEmulator || isDebuggerAttached || clampedScore < 85 -> RiskLevel.MEDIUM
            else -> RiskLevel.LOW
        }

        return IntegritySignals(
            isRooted = isRooted,
            isEmulator = isEmulator,
            isDebuggable = isDebuggable,
            isDebuggerAttached = isDebuggerAttached,
            isAdbEnabled = isAdbEnabled,
            isDeveloperOptionsEnabled = isDeveloperOptionsEnabled,
            isHookFrameworkDetected = isHookDetected,
            signingCertSha256 = primaryCert,
            signingCertsSha256 = signingCerts,
            isSignatureValid = isSignatureValid,
            keystoreSecurityLevel = keystoreLevel,
            isKeystoreHardwareBacked = isHardwareBacked,
            isStrongBoxBacked = isStrongBox,
            widevineSecurityLevel = widevineSecurityLevel,
            isDevEnvironment = isDevEnvironment,
            isCompromised = isCompromised,
            integrityScore = clampedScore,
            riskLevel = riskLevel,
            riskReasons = reasons
        )
    }

    private fun detectRoot(): Boolean {
        if (Build.TAGS?.contains("test-keys", ignoreCase = true) == true) return true
        if (ROOT_BINARY_PATHS.any { path -> runCatching { File(path).exists() }.getOrDefault(false) }) {
            return true
        }
        if (ROOT_PACKAGES.any { pkg -> getPackageInfoCompat(pkg, 0) != null }) {
            return true
        }
        if (isSystemPartitionWritable()) return true
        return false
    }

    private fun isSystemPartitionWritable(): Boolean {
        return runCatching {
            val mounts = File("/proc/self/mounts")
            if (!mounts.canRead()) return@runCatching false
            BufferedReader(FileReader(mounts)).useLines { lines ->
                lines.any { line ->
                    val parts = line.split(' ')
                    if (parts.size < 4) return@any false
                    val mountPoint = parts[1]
                    if (mountPoint != "/system" && mountPoint != "/system_root") return@any false
                    val options = parts[3].split(',')
                    options.contains("rw")
                }
            }
        }.getOrDefault(false)
    }

    private fun detectEmulator(hw: HardwareProfile): Boolean {
        var signals = 0
        val fp = Build.FINGERPRINT.orEmpty().lowercase(Locale.US)
        val model = hw.model.lowercase(Locale.US)
        val brand = hw.brand.lowercase(Locale.US)
        val device = hw.device.lowercase(Locale.US)
        val product = hw.product.lowercase(Locale.US)
        val manufacturer = hw.manufacturer.lowercase(Locale.US)
        val hardware = hw.hardware.lowercase(Locale.US)

        if (fp.startsWith("generic") || fp.startsWith("unknown") || fp.contains("emulator")) signals += 2
        if (model.contains("google_sdk") || model.contains("emulator") || model.contains("android sdk built for")) signals += 2
        if (manufacturer.contains("genymotion") || manufacturer.contains("bluestacks") || manufacturer.contains("nox")) signals += 2
        if (hardware.contains("goldfish") || hardware.contains("ranchu") || hardware.contains("vbox86")) signals += 2
        if (product.contains("sdk_gphone") || product.contains("vbox86p") || product == "sdk" || product == "sdk_x86") signals += 2
        if (brand.startsWith("generic") && device.startsWith("generic")) signals += 2
        if (EMULATOR_DEVICE_FILES.any { path -> runCatching { File(path).exists() }.getOrDefault(false) }) signals += 2

        // Require >= 2 combined signals to avoid false positives on budget ARM devices
        return signals >= 2
    }

    private fun detectHookingFrameworks(): Boolean {
        val mapsHit = runCatching {
            val maps = File("/proc/self/maps")
            if (!maps.canRead()) return@runCatching false
            var lineCount = 0
            BufferedReader(FileReader(maps)).useLines { lines ->
                lines.any { rawLine ->
                    if (++lineCount > MAX_MAPS_LINES_SCANNED) return@any false
                    val lower = rawLine.lowercase(Locale.US)
                    HOOK_MAP_MARKERS.any { marker -> lower.contains(marker) }
                }
            }
        }.getOrDefault(false)
        if (mapsHit) return true

        val stackHit = runCatching {
            Thread.currentThread().stackTrace.any { frame ->
                val cls = frame.className
                HOOK_STACK_MARKERS.any { marker -> cls.startsWith(marker) }
            }
        }.getOrDefault(false)
        return stackHit
    }

    // ==================== DRIFT & CLONE DETECTION ====================

    private fun evaluateAndPersistDrift(
        androidIdHash: String?,
        hardwareFingerprint: String,
        keystoreResetDetected: Boolean
    ): DriftState {
        val baselineAndroid = prefs.getString(PREF_BASELINE_ANDROID_HASH, null)
            ?.takeIf { it.isNotBlank() }
        val baselineHw = prefs.getString(PREF_BASELINE_HW_FP, null)
            ?.takeIf { it.isNotBlank() }
        var driftCount = prefs.getInt(PREF_DRIFT_COUNT, 0)

        // First run baseline capture
        if (baselineAndroid == null && baselineHw == null) {
            prefs.edit()
                .putString(PREF_BASELINE_ANDROID_HASH, androidIdHash.orEmpty())
                .putString(PREF_BASELINE_HW_FP, hardwareFingerprint)
                .putInt(PREF_DRIFT_COUNT, 0)
                .apply()
            return DriftState(keystoreResetDetected = keystoreResetDetected)
        }

        val androidChanged =
            baselineAndroid != null &&
                androidIdHash != null &&
                !constantTimeEquals(baselineAndroid, androidIdHash)

        val hwChanged =
            baselineHw != null &&
                !constantTimeEquals(baselineHw, hardwareFingerprint)

        // Strong indicator of backed-up/cloned app data moved onto another physical device
        val cloneSuspected = (androidChanged && hwChanged) || (androidChanged && keystoreResetDetected)

        if (androidChanged || hwChanged || keystoreResetDetected) {
            driftCount += 1
            prefs.edit().putInt(PREF_DRIFT_COUNT, driftCount).apply()
        }

        return DriftState(
            androidIdChanged = androidChanged,
            hardwareChanged = hwChanged,
            keystoreResetDetected = keystoreResetDetected,
            cloneSuspected = cloneSuspected,
            driftCount = driftCount
        )
    }

    // ==================== ANDROID KEYSTORE AES-256-GCM VAULT ====================

    private data class PersistedVaultState(
        val installId: String = "",
        val firstSeenAtMs: Long = 0L
    )

    private data class VaultLoadResult(
        val state: PersistedVaultState,
        val keystoreResetDetected: Boolean
    )

    private fun loadPersistedState(): VaultLoadResult {
        val encryptedBlob = prefs.getString(PREF_ENCRYPTED_STATE, null)
        val fallbackFirstSeen = prefs.getLong(PREF_FIRST_SEEN, 0L)
        if (encryptedBlob.isNullOrBlank()) {
            val plainFallback = prefs.getString(PREF_PLAIN_INSTALL_FALLBACK, null).orEmpty()
            return VaultLoadResult(
                state = PersistedVaultState(
                    installId = plainFallback,
                    firstSeenAtMs = fallbackFirstSeen
                ),
                keystoreResetDetected = false
            )
        }

        val decrypted = decryptFromKeystore(encryptedBlob)
        if (decrypted == null) {
            // Blob exists yet cannot decrypt (e.g., Auto Backup restored to a new device/keystore)
            prefs.edit().remove(PREF_ENCRYPTED_STATE).apply()
            return VaultLoadResult(
                state = PersistedVaultState(
                    installId = "",
                    firstSeenAtMs = fallbackFirstSeen
                ),
                keystoreResetDetected = true
            )
        }

        val parts = decrypted.split('|')
        val installId = parts.getOrNull(0).orEmpty()
        val firstSeen = parts.getOrNull(1)?.toLongOrNull() ?: fallbackFirstSeen
        return VaultLoadResult(
            state = PersistedVaultState(
                installId = installId,
                firstSeenAtMs = firstSeen
            ),
            keystoreResetDetected = false
        )
    }

    private fun savePersistedState(state: PersistedVaultState) {
        val payload = "${state.installId}|${state.firstSeenAtMs}"
        val encrypted = encryptWithKeystore(payload)
        val editor = prefs.edit().putLong(PREF_FIRST_SEEN, state.firstSeenAtMs)
        if (encrypted != null) {
            editor
                .putString(PREF_ENCRYPTED_STATE, encrypted)
                .remove(PREF_PLAIN_INSTALL_FALLBACK)
        } else {
            // Fallback only if device Keystore is unavailable on a broken OEM ROM
            editor.putString(PREF_PLAIN_INSTALL_FALLBACK, state.installId)
        }
        editor.apply()
    }

    private fun getOrCreateKeystoreKey(): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing

            // Prefer StrongBox on API 28+ devices that advertise support
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            ) {
                val strongBoxKey = runCatching {
                    val spec = KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setIsStrongBoxBacked(true)
                        .build()
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                        .apply { init(spec) }
                        .generateKey()
                }.getOrNull()
                if (strongBoxKey != null) return@runCatching strongBoxKey
            }

            // Standard hardware-backed TEE / Keystore fallback
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                .apply { init(spec) }
                .generateKey()
        }.getOrNull()
    }

    private fun encryptWithKeystore(plainText: String): String? {
        return runCatching {
            val key = getOrCreateKeystoreKey() ?: return null
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherText = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            val packed = ByteArray(1 + iv.size + cipherText.size)
            packed[0] = iv.size.toByte()
            System.arraycopy(iv, 0, packed, 1, iv.size)
            System.arraycopy(cipherText, 0, packed, 1 + iv.size, cipherText.size)
            Base64.encodeToString(packed, Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun decryptFromKeystore(encoded: String): String? {
        return runCatching {
            val key = getOrCreateKeystoreKey() ?: return null
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size < 2) return null
            val ivLen = packed[0].toInt() and 0xFF
            if (ivLen !in 12..16 || packed.size <= 1 + ivLen) return null
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val cipherText = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherText), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun inspectKeystoreSecurityLevel(): KeystoreSecurityLevel {
        return runCatching {
            val key = getOrCreateKeystoreKey() ?: return KeystoreSecurityLevel.UNAVAILABLE
            val factory = SecretKeyFactory.getInstance(key.algorithm, KEYSTORE_PROVIDER)
            val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeystoreSecurityLevel.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                    KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> KeystoreSecurityLevel.HARDWARE_TEE
                    else -> KeystoreSecurityLevel.SOFTWARE
                }
            } else {
                @Suppress("DEPRECATION")
                if (info.isInsideSecureHardware) {
                    KeystoreSecurityLevel.HARDWARE_TEE
                } else {
                    KeystoreSecurityLevel.SOFTWARE
                }
            }
        }.getOrDefault(KeystoreSecurityLevel.UNAVAILABLE)
    }

    // ==================== CRYPTO & MISC HELPERS ====================

    private fun generateInstallId(): String {
        val randomBytes = ByteArray(32)
        SecureRandom().nextBytes(randomBytes)
        return PREFIX_INSTALL_ID + sha256Hex(randomBytes).take(32)
    }

    private fun readGlobalInt(name: String): Int = runCatching {
        Settings.Global.getInt(appContext.contentResolver, name, 0)
    }.getOrDefault(0)

    private fun sha256Hex(input: String): String =
        sha256Hex(input.toByteArray(StandardCharsets.UTF_8))

    private fun sha256Hex(input: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        return bytesToHex(digest)
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
}