package com.medhurb.app.core.time

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Tamper-resistant monotonic clock replacing legacy scripts/timeVerifier.js.
 *
 * Anchors authoritative server epoch time against SystemClock.elapsedRealtime()
 * and Settings.Global.BOOT_COUNT so manual device clock changes cannot bypass
 * exam timers, trial windows, or subscription expiry checks.
 */
class MonotonicClock(
    context: Context,
    private val convexUrl: String = DEFAULT_CONVEX_URL,
    private val fallbackDateUrl: String = DEFAULT_FALLBACK_DATE_URL,
    private val serverTimeFetcher: (suspend () -> Long?)? = null,
    private val onTamperDetected: ((TamperEvent) -> Unit)? = null,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {

    enum class DriftStatus {
        /** Trusted anchor active and wall clock within tolerance. */
        OK,
        /** No server anchor for the current boot yet; waiting for sync. */
        UNANCHORED,
        /** Drift exceeded warning threshold (3 min) — warn user & log. */
        WARNING,
        /** Drift exceeded block threshold (10 min) or rollback detected — restrict sensitive flows. */
        TAMPERED
    }

    enum class TimeSource {
        /** Computed from verified server anchor + current-boot monotonic elapsed delta. */
        SERVER_ANCHORED,
        /** Fallback after reboot before resync using highest verified server watermark. */
        LAST_TRUSTED_WATERMARK,
        /** Cold install with zero prior server contact; uses device wall clock. */
        DEVICE_WALL_FALLBACK
    }

    data class TimeVerificationResult(
        val status: DriftStatus,
        val trustedNowMs: Long,
        val deviceWallMs: Long,
        val driftMs: Long,
        val absDriftMs: Long,
        val isAutoTimeEnabled: Boolean,
        val isAutoTimeZoneEnabled: Boolean,
        val isAnchoredToCurrentBoot: Boolean,
        val isRollbackDetected: Boolean,
        val isUsageBlocked: Boolean,
        val source: TimeSource,
        val lastSyncedAtMs: Long,
        val message: String
    )

    data class TamperEvent(
        val status: DriftStatus,
        val driftMs: Long,
        val absDriftMs: Long,
        val isAutoTimeEnabled: Boolean,
        val isRollbackDetected: Boolean,
        val trustedNowMs: Long,
        val deviceWallMs: Long,
        val detectedAtElapsedMs: Long,
        val reason: String
    )

    private data class AnchorState(
        val serverTimeMs: Long = 0L,
        val elapsedAtAnchorMs: Long = -1L,
        val bootCount: Int = INVALID_BOOT_COUNT,
        val lastTrustedWallMs: Long = 0L,
        val lastSyncedAtMs: Long = 0L
    ) {
        val hasEverSynced: Boolean
            get() = serverTimeMs > 0L && lastSyncedAtMs > 0L
    }

    companion object {
        const val DEFAULT_CONVEX_URL = "https://grateful-quail-110.convex.cloud"
        const val DEFAULT_FALLBACK_DATE_URL = "https://grateful-quail-110.convex.site/"
        const val SERVER_TIME_QUERY_PATH = "system/queries:getServerTime"

        /** Client warning threshold (3 minutes). */
        const val DRIFT_WARNING_MS = 3L * 60L * 1000L

        /** Backend audit log tolerance reference (5 minutes). */
        const val SERVER_AUDIT_TOLERANCE_MS = 5L * 60L * 1000L

        /** Client block threshold (10 minutes). */
        const val DRIFT_BLOCK_MS = 10L * 60L * 1000L

        private const val SYNC_COOLDOWN_MS = 15L * 60L * 1000L
        private const val MAX_ACCEPTABLE_RTT_MS = 30_000L
        private const val TAMPER_EVENT_COOLDOWN_MS = 60_000L
        private const val WATERMARK_PERSIST_INTERVAL_MS = 60_000L

        // Sanity bounds for remote timestamps: 2025-01-01 .. 2100-01-01 UTC
        private const val MIN_VALID_EPOCH_MS = 1_735_689_600_000L
        private const val MAX_VALID_EPOCH_MS = 4_102_444_800_000L

        private const val ENCRYPTED_PREFS_NAME = "medvix_clock_secure_prefs"
        private const val FALLBACK_PREFS_NAME = "medvix_clock_prefs_fallback"
        private const val KEY_SERVER_TIME_MS = "anchor_server_time_ms"
        private const val KEY_ELAPSED_MS = "anchor_elapsed_ms"
        private const val KEY_BOOT_COUNT = "anchor_boot_count"
        private const val KEY_LAST_TRUSTED_WALL_MS = "last_trusted_wall_ms"
        private const val KEY_LAST_SYNCED_AT_MS = "last_synced_at_ms"

        private const val INVALID_BOOT_COUNT = -1
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val appContext = context.applicationContext
    private val normalizedConvexUrl = convexUrl.trimEnd('/')
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val prefs: SharedPreferences = openSecurePrefs(appContext)
    private val anchorLock = Any()
    private val syncMutex = Mutex()
    private val receiverRegistered = AtomicBoolean(false)

    private var anchor: AnchorState = loadAnchor()
    private var lastPersistedWatermarkElapsedMs: Long = -1L
    private var lastEmittedStatus: DriftStatus = DriftStatus.OK
    private var lastEmittedElapsedMs: Long = -1L

    private val initialVerification = evaluateLocked()

    private val _verificationState = MutableStateFlow(initialVerification)
    val verificationState: StateFlow<TimeVerificationResult> = _verificationState.asStateFlow()

    private val _isTimeTrusted = MutableStateFlow(
        initialVerification.status == DriftStatus.OK ||
            initialVerification.status == DriftStatus.UNANCHORED
    )
    val isTimeTrusted: StateFlow<Boolean> = _isTimeTrusted.asStateFlow()

    private val _isBlocked = MutableStateFlow(initialVerification.isUsageBlocked)
    val isBlocked: StateFlow<Boolean> = _isBlocked.asStateFlow()

    /**
     * Emits whenever drift crosses into WARNING or TAMPERED (deduplicated with a
     * 60s cooldown per severity level) so MedvixAppContainer can forward straight
     * into AppEventBus.emit(AppEvent.TimeTamperDetected(...)).
     */
    private val _tamperEvents = MutableSharedFlow<TamperEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val tamperEvents: SharedFlow<TamperEvent> = _tamperEvents.asSharedFlow()

    private val timeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_TIME_CHANGED ||
                action == Intent.ACTION_DATE_CHANGED ||
                action == Intent.ACTION_TIMEZONE_CHANGED
            ) {
                detectDrift(emitEvent = true)
            }
        }
    }

    init {
        startMonitoring()
    }

    // ==================== LIFECYCLE ====================

    /**
     * Registers a system broadcast listener for manual clock/date/timezone edits.
     * Idempotent and safe to call on startup or resume.
     */
    fun startMonitoring() {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(
                    timeChangeReceiver,
                    filter,
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                appContext.registerReceiver(timeChangeReceiver, filter)
            }
        } catch (_: Exception) {
            receiverRegistered.set(false)
        }
    }

    fun stopMonitoring() {
        if (receiverRegistered.compareAndSet(true, false)) {
            runCatching { appContext.unregisterReceiver(timeChangeReceiver) }
        }
    }

    fun close() {
        stopMonitoring()
    }

    // ==================== TRUSTED TIME READS ====================

    /**
     * Returns trusted UTC epoch milliseconds derived from the boot-anchored
     * monotonic clock, unaffected by user modifications to device date/time.
     */
    fun nowMs(): Long = synchronized(anchorLock) {
        val currentElapsed = SystemClock.elapsedRealtime()
        val currentBoot = readBootCount()
        val (computed, source, _) = computeTrustedTimeLocked(currentElapsed, currentBoot)

        if (source == TimeSource.SERVER_ANCHORED && computed > anchor.lastTrustedWallMs) {
            anchor = anchor.copy(lastTrustedWallMs = computed)
            maybePersistWatermarkLocked(currentElapsed)
        }
        computed
    }

    /**
     * Returns trusted UTC epoch seconds.
     */
    fun nowSec(): Long = nowMs() / 1000L

    /**
     * Raw monotonic hardware milliseconds since boot (ideal for exam durations).
     */
    fun elapsedMs(): Long = SystemClock.elapsedRealtime()

    /**
     * Non-negative elapsed duration since [startElapsedMs] captured via [elapsedMs].
     */
    fun elapsedSince(startElapsedMs: Long): Long =
        (SystemClock.elapsedRealtime() - startElapsedMs).coerceAtLeast(0L)

    fun isAutoTimeEnabled(): Boolean = readGlobalInt(Settings.Global.AUTO_TIME, 0) == 1

    fun isAutoTimeZoneEnabled(): Boolean = readGlobalInt(Settings.Global.AUTO_TIME_ZONE, 0) == 1

    fun isAnchoredToCurrentBoot(): Boolean = synchronized(anchorLock) {
        isAnchorValidForCurrentBootLocked(SystemClock.elapsedRealtime(), readBootCount())
    }

    // ==================== SERVER SYNC ====================

    /**
     * Fetches authoritative server time from:
     *  1. Optional custom [serverTimeFetcher] if injected
     *  2. Convex query `system/queries:getServerTime` (half-RTT compensated)
     *  3. HTTP `Date` header from `https://grateful-quail-110.convex.site/`
     *
     * Respects a 15-minute cooldown when already anchored to the current boot
     * unless [force] is true.
     */
    suspend fun syncServerTime(force: Boolean = false): TimeVerificationResult =
        withContext(Dispatchers.IO) {
            val shouldSync = synchronized(anchorLock) {
                val elapsed = SystemClock.elapsedRealtime()
                val boot = readBootCount()
                val anchored = isAnchorValidForCurrentBootLocked(elapsed, boot)
                if (force || !anchored) {
                    true
                } else {
                    val ageMs = (elapsed - anchor.elapsedAtAnchorMs).coerceAtLeast(0L)
                    ageMs >= SYNC_COOLDOWN_MS
                }
            }
            if (!shouldSync) {
                return@withContext detectDrift(emitEvent = true)
            }

            syncMutex.withLock {
                // Re-check after acquiring mutex so concurrent callers coalesce
                val stillNeeded = synchronized(anchorLock) {
                    val elapsed = SystemClock.elapsedRealtime()
                    val boot = readBootCount()
                    val anchored = isAnchorValidForCurrentBootLocked(elapsed, boot)
                    force || !anchored || (elapsed - anchor.elapsedAtAnchorMs).coerceAtLeast(0L) >= SYNC_COOLDOWN_MS
                }
                if (!stillNeeded) {
                    return@withLock detectDrift(emitEvent = true)
                }

                val sample = fetchAuthoritativeTimeSample()
                if (sample != null) {
                    applyServerAnchor(
                        serverEpochMs = sample.serverEpochMs,
                        sampleElapsedMs = sample.midpointElapsedMs,
                        rttMs = sample.rttMs
                    )
                }

                detectDrift(emitEvent = true)
            }
        }

    /**
     * Opportunistically refreshes the anchor from an HTTP `Date` header observed on
     * any normal API response (e.g., SyncManager OkHttp calls) with zero extra requests.
     */
    fun updateFromServerHeader(serverEpochMs: Long, rttMs: Long = 0L): Boolean {
        if (!isValidEpochMs(serverEpochMs)) return false
        if (rttMs < 0L || rttMs > MAX_ACCEPTABLE_RTT_MS) return false

        val nowElapsed = SystemClock.elapsedRealtime()
        val adjustedServerMs = serverEpochMs + (rttMs / 2L)
        applyServerAnchor(
            serverEpochMs = adjustedServerMs,
            sampleElapsedMs = nowElapsed,
            rttMs = rttMs
        )
        detectDrift(emitEvent = true)
        return true
    }

    // ==================== DRIFT & TAMPER DETECTION ====================

    /**
     * Compares device wall clock time against the monotonic anchor / watermark,
     * updates reactive StateFlows, and emits a [TamperEvent] when drift exceeds
     * warning (3 min) or block (10 min) thresholds.
     */
    fun detectDrift(emitEvent: Boolean = true): TimeVerificationResult {
        var eventToEmit: TamperEvent? = null
        val result: TimeVerificationResult

        synchronized(anchorLock) {
            result = evaluateLocked()
            val shouldRecordWatermark =
                result.source == TimeSource.SERVER_ANCHORED &&
                    result.trustedNowMs > anchor.lastTrustedWallMs
            if (shouldRecordWatermark) {
                anchor = anchor.copy(lastTrustedWallMs = result.trustedNowMs)
                maybePersistWatermarkLocked(SystemClock.elapsedRealtime())
            }

            if (emitEvent && (result.status == DriftStatus.WARNING || result.status == DriftStatus.TAMPERED)) {
                val nowElapsed = SystemClock.elapsedRealtime()
                val escalated = result.status == DriftStatus.TAMPERED && lastEmittedStatus != DriftStatus.TAMPERED
                val cooldownElapsed = lastEmittedElapsedMs < 0L ||
                    (nowElapsed - lastEmittedElapsedMs) >= TAMPER_EVENT_COOLDOWN_MS
                val statusChanged = result.status != lastEmittedStatus

                if (escalated || statusChanged || cooldownElapsed) {
                    lastEmittedStatus = result.status
                    lastEmittedElapsedMs = nowElapsed
                    eventToEmit = TamperEvent(
                        status = result.status,
                        driftMs = result.driftMs,
                        absDriftMs = result.absDriftMs,
                        isAutoTimeEnabled = result.isAutoTimeEnabled,
                        isRollbackDetected = result.isRollbackDetected,
                        trustedNowMs = result.trustedNowMs,
                        deviceWallMs = result.deviceWallMs,
                        detectedAtElapsedMs = nowElapsed,
                        reason = result.message
                    )
                }
            } else if (result.status == DriftStatus.OK) {
                lastEmittedStatus = DriftStatus.OK
                lastEmittedElapsedMs = -1L
            }
        }

        _verificationState.value = result
        _isTimeTrusted.value =
            result.status == DriftStatus.OK || result.status == DriftStatus.UNANCHORED
        _isBlocked.value = result.isUsageBlocked

        eventToEmit?.let { event ->
            _tamperEvents.tryEmit(event)
            onTamperDetected?.invoke(event)
        }

        return result
    }

    /**
     * Flushes the latest verified watermark to persistent storage.
     */
    fun recordWatermark() {
        synchronized(anchorLock) {
            val currentElapsed = SystemClock.elapsedRealtime()
            val (trusted, source, _) = computeTrustedTimeLocked(currentElapsed, readBootCount())
            if (source == TimeSource.SERVER_ANCHORED && trusted >= anchor.lastTrustedWallMs) {
                anchor = anchor.copy(lastTrustedWallMs = trusted)
                saveAnchorLocked(anchor)
                lastPersistedWatermarkElapsedMs = currentElapsed
            }
        }
    }

    /**
     * Clears persisted clock anchors (e.g., for diagnostics or full app reset).
     */
    fun clearAnchor() {
        synchronized(anchorLock) {
            anchor = AnchorState()
            lastPersistedWatermarkElapsedMs = -1L
            lastEmittedStatus = DriftStatus.OK
            lastEmittedElapsedMs = -1L
            prefs.edit()
                .remove(KEY_SERVER_TIME_MS)
                .remove(KEY_ELAPSED_MS)
                .remove(KEY_BOOT_COUNT)
                .remove(KEY_LAST_TRUSTED_WALL_MS)
                .remove(KEY_LAST_SYNCED_AT_MS)
                .apply()
        }
        detectDrift(emitEvent = false)
    }

    // ==================== INTERNAL EVALUATION ====================

    private fun evaluateLocked(): TimeVerificationResult {
        val currentElapsed = SystemClock.elapsedRealtime()
        val currentBoot = readBootCount()
        val deviceWallMs = System.currentTimeMillis()
        val autoTime = isAutoTimeEnabled()
        val autoTimeZone = isAutoTimeZoneEnabled()

        val (trustedNowMs, source, isRollback) = computeTrustedTimeLocked(currentElapsed, currentBoot)
        val anchoredToCurrentBoot = source == TimeSource.SERVER_ANCHORED
        val driftMs = deviceWallMs - trustedNowMs
        val absDriftMs = abs(driftMs)

        val status: DriftStatus
        val message: String

        when {
            source == TimeSource.DEVICE_WALL_FALLBACK -> {
                status = DriftStatus.UNANCHORED
                message = "Waiting for initial server time verification."
            }

            isRollback && !anchoredToCurrentBoot -> {
                // Device clock moved behind our previously verified server watermark after reboot
                if (deviceWallMs < anchor.lastTrustedWallMs - DRIFT_WARNING_MS) {
                    status = DriftStatus.TAMPERED
                    message = "Device clock moved backward past last verified server time."
                } else {
                    status = DriftStatus.UNANCHORED
                    message = "Device rebooted; re-verifying time with server."
                }
            }

            isRollback && anchoredToCurrentBoot -> {
                status = DriftStatus.TAMPERED
                message = "Monotonic clock rollback detected."
            }

            !anchoredToCurrentBoot -> {
                status = if (!autoTime && deviceWallMs < anchor.lastTrustedWallMs - DRIFT_WARNING_MS) {
                    DriftStatus.TAMPERED
                } else {
                    DriftStatus.UNANCHORED
                }
                message = if (status == DriftStatus.TAMPERED) {
                    "Automatic time is disabled and device clock is behind verified time."
                } else {
                    "Awaiting server time resync after reboot."
                }
            }

            absDriftMs >= DRIFT_BLOCK_MS -> {
                status = DriftStatus.TAMPERED
                val mins = absDriftMs / 60_000L
                val dir = if (driftMs > 0L) "ahead of" else "behind"
                message = "Device clock is $mins min $dir server time (block threshold: 10 min)."
            }

            absDriftMs >= DRIFT_WARNING_MS -> {
                status = DriftStatus.WARNING
                val mins = absDriftMs / 60_000L
                val dir = if (driftMs > 0L) "ahead of" else "behind"
                message = "Device clock is $mins min $dir server time (warning threshold: 3 min)."
            }

            else -> {
                status = DriftStatus.OK
                message = if (autoTime) {
                    "Device clock verified."
                } else {
                    "Device clock matches server time (automatic time setting is off)."
                }
            }
        }

        return TimeVerificationResult(
            status = status,
            trustedNowMs = trustedNowMs,
            deviceWallMs = deviceWallMs,
            driftMs = driftMs,
            absDriftMs = absDriftMs,
            isAutoTimeEnabled = autoTime,
            isAutoTimeZoneEnabled = autoTimeZone,
            isAnchoredToCurrentBoot = anchoredToCurrentBoot,
            isRollbackDetected = isRollback,
            isUsageBlocked = status == DriftStatus.TAMPERED,
            source = source,
            lastSyncedAtMs = anchor.lastSyncedAtMs,
            message = message
        )
    }

    private data class ComputedTime(
        val trustedMs: Long,
        val source: TimeSource,
        val isRollback: Boolean
    )

    private fun computeTrustedTimeLocked(
        currentElapsed: Long,
        currentBoot: Int
    ): ComputedTime {
        val deviceWallMs = System.currentTimeMillis()
        if (!anchor.hasEverSynced) {
            return ComputedTime(deviceWallMs, TimeSource.DEVICE_WALL_FALLBACK, isRollback = false)
        }

        val sameBoot = anchor.bootCount != INVALID_BOOT_COUNT &&
            currentBoot != INVALID_BOOT_COUNT &&
            currentBoot == anchor.bootCount

        if (sameBoot && currentElapsed >= anchor.elapsedAtAnchorMs) {
            val delta = currentElapsed - anchor.elapsedAtAnchorMs
            val computed = anchor.serverTimeMs + delta
            val clamped = if (anchor.lastTrustedWallMs > 0L) {
                max(computed, anchor.lastTrustedWallMs)
            } else {
                computed
            }
            return ComputedTime(clamped, TimeSource.SERVER_ANCHORED, isRollback = false)
        }

        // Same boot yet elapsedRealtime went backward = anomalous monotonic rollback
        if (sameBoot && currentElapsed < anchor.elapsedAtAnchorMs) {
            val floor = max(anchor.serverTimeMs, anchor.lastTrustedWallMs)
            return ComputedTime(floor, TimeSource.LAST_TRUSTED_WATERMARK, isRollback = true)
        }

        // Reboot occurred (or boot count unavailable): never subtract previous-boot elapsedRealtime
        val watermark = max(anchor.serverTimeMs, anchor.lastTrustedWallMs)
        val rolledBack = deviceWallMs < (watermark - 5_000L)
        val safeEstimate = if (rolledBack) watermark else deviceWallMs
        return ComputedTime(safeEstimate, TimeSource.LAST_TRUSTED_WATERMARK, isRollback = rolledBack)
    }

    private fun isAnchorValidForCurrentBootLocked(currentElapsed: Long, currentBoot: Int): Boolean {
        if (!anchor.hasEverSynced || anchor.elapsedAtAnchorMs < 0L) return false
        if (anchor.bootCount == INVALID_BOOT_COUNT || currentBoot == INVALID_BOOT_COUNT) return false
        return currentBoot == anchor.bootCount && currentElapsed >= anchor.elapsedAtAnchorMs
    }

    // ==================== NETWORK TIME FETCHING ====================

    private data class TimeSample(
        val serverEpochMs: Long,
        val midpointElapsedMs: Long,
        val rttMs: Long
    )

    private suspend fun fetchAuthoritativeTimeSample(): TimeSample? {
        // 1. Custom injected fetcher (e.g., unit tests or shared ConvexClient wrapper)
        if (serverTimeFetcher != null) {
            val sample = measureSample { serverTimeFetcher.invoke() }
            if (sample != null) return sample
        }

        // 2. Primary: Convex query system/queries:getServerTime
        val convexSample = measureSample { fetchFromConvexQuery() }
        if (convexSample != null) return convexSample

        // 3. Fallback: HTTP Date header from Convex site URL
        return measureSample { fetchFromHttpDateHeader() }
    }

    private suspend fun measureSample(fetcher: suspend () -> Long?): TimeSample? {
        val startElapsed = SystemClock.elapsedRealtime()
        val rawServerMs = try {
            fetcher()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        } ?: return null

        val endElapsed = SystemClock.elapsedRealtime()
        val rttMs = (endElapsed - startElapsed).coerceAtLeast(0L)
        if (rttMs > MAX_ACCEPTABLE_RTT_MS) return null
        if (!isValidEpochMs(rawServerMs)) return null

        return TimeSample(
            serverEpochMs = rawServerMs,
            midpointElapsedMs = startElapsed + (rttMs / 2L),
            rttMs = rttMs
        )
    }

    private fun fetchFromConvexQuery(): Long? {
        if (normalizedConvexUrl.isBlank()) return null

        val body = buildJsonObject {
            put("path", SERVER_TIME_QUERY_PATH)
            put("args", JsonObject(emptyMap()))
            put("format", "json")
        }.toString()

        val request = Request.Builder()
            .url("$normalizedConvexUrl/api/query")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json")
            .build()

        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@use response.headers.getDate("Date")?.time
            }
            val rawBody = response.body?.string().orEmpty()
            parseServerTimestamp(rawBody) ?: response.headers.getDate("Date")?.time
        }
    }

    private fun fetchFromHttpDateHeader(): Long? {
        if (fallbackDateUrl.isBlank()) return null

        // Try lightweight HEAD first, then GET if server rejects HEAD
        for (method in listOf("HEAD", "GET")) {
            val request = Request.Builder()
                .url(fallbackDateUrl)
                .method(method, null)
                .header("Cache-Control", "no-cache, no-store")
                .build()

            val dateMs = runCatching {
                httpClient.newCall(request).execute().use { response ->
                    response.headers.getDate("Date")?.time
                }
            }.getOrNull()

            if (dateMs != null && isValidEpochMs(dateMs)) {
                return dateMs
            }
        }
        return null
    }

    private fun parseServerTimestamp(rawBody: String): Long? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null

        val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
        val target: JsonElement = if (parsed is JsonObject) {
            if (parsed["status"]?.jsonPrimitive?.contentOrNull == "error") return null
            parsed["value"] ?: parsed
        } else {
            parsed
        }

        val candidateNumber: Long? = when (target) {
            is JsonPrimitive -> target.longOrNull ?: target.doubleOrNull?.toLong()
            is JsonObject -> {
                val keys = listOf("serverTime", "timestamp", "now", "time", "epochMs", "ms")
                keys.firstNotNullOfOrNull { key ->
                    val el = target[key] as? JsonPrimitive ?: return@firstNotNullOfOrNull null
                    el.longOrNull ?: el.doubleOrNull?.toLong()
                }
            }
            else -> null
        }

        return normalizeEpochToMs(candidateNumber)
    }

    private fun normalizeEpochToMs(raw: Long?): Long? {
        if (raw == null || raw <= 0L) return null
        // Convert seconds to milliseconds if value is clearly epoch-seconds (< year 2001 in ms)
        val ms = if (raw < 1_000_000_000_000L) raw * 1000L else raw
        return ms.takeIf { isValidEpochMs(it) }
    }

    private fun isValidEpochMs(epochMs: Long): Boolean =
        epochMs in MIN_VALID_EPOCH_MS..MAX_VALID_EPOCH_MS

    // ==================== PERSISTENCE ====================

    private fun applyServerAnchor(serverEpochMs: Long, sampleElapsedMs: Long, rttMs: Long) {
        val bootCount = readBootCount()
        synchronized(anchorLock) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val projectedNowMs = serverEpochMs + (nowElapsed - sampleElapsedMs).coerceAtLeast(0L)
            val safeWatermark = max(anchor.lastTrustedWallMs, projectedNowMs)
            anchor = AnchorState(
                serverTimeMs = serverEpochMs,
                elapsedAtAnchorMs = sampleElapsedMs,
                bootCount = bootCount,
                lastTrustedWallMs = safeWatermark,
                lastSyncedAtMs = serverEpochMs
            )
            saveAnchorLocked(anchor)
            lastPersistedWatermarkElapsedMs = nowElapsed
        }
    }

    private fun maybePersistWatermarkLocked(currentElapsed: Long) {
        if (lastPersistedWatermarkElapsedMs < 0L ||
            (currentElapsed - lastPersistedWatermarkElapsedMs) >= WATERMARK_PERSIST_INTERVAL_MS
        ) {
            prefs.edit()
                .putLong(KEY_LAST_TRUSTED_WALL_MS, anchor.lastTrustedWallMs)
                .apply()
            lastPersistedWatermarkElapsedMs = currentElapsed
        }
    }

    private fun loadAnchor(): AnchorState {
        return AnchorState(
            serverTimeMs = prefs.getLong(KEY_SERVER_TIME_MS, 0L),
            elapsedAtAnchorMs = prefs.getLong(KEY_ELAPSED_MS, -1L),
            bootCount = prefs.getInt(KEY_BOOT_COUNT, INVALID_BOOT_COUNT),
            lastTrustedWallMs = prefs.getLong(KEY_LAST_TRUSTED_WALL_MS, 0L),
            lastSyncedAtMs = prefs.getLong(KEY_LAST_SYNCED_AT_MS, 0L)
        )
    }

    private fun saveAnchorLocked(state: AnchorState) {
        prefs.edit()
            .putLong(KEY_SERVER_TIME_MS, state.serverTimeMs)
            .putLong(KEY_ELAPSED_MS, state.elapsedAtAnchorMs)
            .putInt(KEY_BOOT_COUNT, state.bootCount)
            .putLong(KEY_LAST_TRUSTED_WALL_MS, state.lastTrustedWallMs)
            .putLong(KEY_LAST_SYNCED_AT_MS, state.lastSyncedAtMs)
            .apply()
    }

    private fun openSecurePrefs(context: Context): SharedPreferences {
        return runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                ENCRYPTED_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse {
            // Safe fallback if Android Keystore is transiently unavailable on certain OEM ROMs
            context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    private fun readBootCount(): Int = readGlobalInt(Settings.Global.BOOT_COUNT, INVALID_BOOT_COUNT)

    private fun readGlobalInt(name: String, defaultValue: Int): Int {
        return runCatching {
            Settings.Global.getInt(appContext.contentResolver, name, defaultValue)
        }.getOrDefault(defaultValue)
    }
}