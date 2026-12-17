package com.medhurb.app.system.review

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.play.core.review.ReviewException
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.ReviewManagerFactory
import com.google.android.play.core.review.model.ReviewErrorCode
import com.medhurb.app.data.local.prefs.AppPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ============================================================================
 * PlayReviewManager — Native Google Play In-App Review Service (45-Day Gate)
 * ============================================================================
 * Pure Kotlin translation of `scripts/rate-us.js` and its native Play Core
 * implementation.
 *
 * Guarantees Preserved (100% Parity with `rate-us.js`):
 *  1. Authoritative 45-day cooldown (`45 * 24 * 60 * 60 * 1000L` ms) persisted
 *     under `medvix_last_review_request` in [AppPreferences].
 *  2. Atomic concurrency guard ([inFlight]) blocking duplicate launches from
 *     rapid double-taps (`ReviewOutcome.InFlight`).
 *  3. Activity lifecycle validation before and between Play Core's two-step
 *     `requestReviewFlow()` -> `launchReviewFlow()` pipeline (`ActivityUnavailable`).
 *  4. Bounded in-session retry on transient Play Core IPC failures; if retries
 *     exhaust, returns `NativeFailed` WITHOUT stamping the cooldown so the
 *     next eligible session can try again.
 *  5. Stamps `System.currentTimeMillis()` AFTER `launchReviewFlow()` completes
 *     (matching `rate-us.js`: cooldown clock starts when the flow finishes,
 *     not when it begins).
 */
class PlayReviewManager(
    context: Context,
    private val appPreferences: AppPreferences
) {
    companion object {
        private const val TAG = "RateUs"
        const val PREF_KEY_LAST_REVIEW_REQUEST = "medvix_last_review_request"
        const val COOLDOWN_PERIOD_MS: Long = 45L * 24L * 60L * 60L * 1000L // 45 days

        private const val PLAY_STORE_PACKAGE = "com.android.vending"
        private const val MAX_FLOW_ATTEMPTS = 2
        private const val RETRY_BACKOFF_MS = 350L

        // Legacy Capacitor preference files checked once for seamless Play Store upgrades
        private const val LEGACY_CAPACITOR_PREFS = "CapacitorStorage"
        private const val LEGACY_NATIVE_REVIEW_PREFS = "MedvixReviewPrefs"
    }

    /**
     * Exact parity with `rate-us.js` resolution shapes:
     *  - `Success`             -> Play accepted the request and cooldown was stamped.
     *  - `Unsupported`         -> Google Play Store unavailable on this device.
     *  - `CooldownActive`      -> 45-day gate is still active.
     *  - `InFlight`            -> Another review request is already running.
     *  - `ActivityUnavailable` -> Activity is null, finishing, or destroyed.
     *  - `NativeFailed`        -> Play Core failed after retries; cooldown NOT stamped.
     */
    sealed interface ReviewOutcome {
        val success: Boolean

        data class Success(
            val stampedAtMs: Long
        ) : ReviewOutcome {
            override val success: Boolean = true
        }

        data class Unsupported(
            val reason: String = "unsupported"
        ) : ReviewOutcome {
            override val success: Boolean = false
        }

        data class CooldownActive(
            val remainingMs: Long,
            val lastRequestedAtMs: Long
        ) : ReviewOutcome {
            override val success: Boolean = false
        }

        data object InFlight : ReviewOutcome {
            override val success: Boolean = false
        }

        data object ActivityUnavailable : ReviewOutcome {
            override val success: Boolean = false
        }

        data class NativeFailed(
            val detail: String,
            val errorCode: Int? = null
        ) : ReviewOutcome {
            override val success: Boolean = false
        }
    }

    private val appContext: Context = context.applicationContext
    private val reviewManager: ReviewManager = ReviewManagerFactory.create(appContext)
    private val inFlight = AtomicBoolean(false)

    // ========================================================================
    // PUBLIC API
    // ========================================================================

    /**
     * Launches Google Play's native In-App Review sheet if the device supports
     * Play Store, no request is currently in flight, and the 45-day cooldown
     * has elapsed.
     *
     * Note: Consistent with `rate-us.js`, the native 45-day cooldown is always
     * authoritative to protect Play Store quota.
     */
    suspend fun requestAppReview(activity: Activity?): ReviewOutcome {
        if (!isPlayStoreAvailable()) {
            Log.i(TAG, "In-app review unavailable: Google Play Store not installed")
            return ReviewOutcome.Unsupported()
        }

        // 1. Authoritative 45-day cooldown gate
        val lastRequestTime = readLastReviewTimestamp()
        if (lastRequestTime > 0L) {
            val elapsed = System.currentTimeMillis() - lastRequestTime
            if (elapsed in 0 until COOLDOWN_PERIOD_MS) {
                val remaining = COOLDOWN_PERIOD_MS - elapsed
                Log.i(TAG, "Skipped: 45-day cooldown active (${remaining / 86_400_000L}d left).")
                return ReviewOutcome.CooldownActive(
                    remainingMs = remaining,
                    lastRequestedAtMs = lastRequestTime
                )
            }
        }

        // 2. Activity lifecycle check
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            Log.w(TAG, "Activity unavailable for review.")
            return ReviewOutcome.ActivityUnavailable
        }

        // 3. Atomic concurrency guard against rapid double-taps
        if (!inFlight.compareAndSet(false, true)) {
            Log.i(TAG, "Skipped: request already in flight.")
            return ReviewOutcome.InFlight
        }

        try {
            // Step A: Request ReviewInfo token from Play Core (with bounded retry)
            val reviewInfo = requestReviewInfoWithRetry()

            // Re-verify Activity survived the async Play Store IPC round-trip
            if (activity.isFinishing || activity.isDestroyed) {
                Log.w(TAG, "Activity finished while requesting ReviewInfo.")
                return ReviewOutcome.ActivityUnavailable
            }

            // Step B: Launch the bottom-sheet review overlay on the foreground Activity
            reviewManager.launchReviewFlow(activity, reviewInfo).awaitTask()

            // Stamp timestamp AFTER flow completes (exact parity with `rate-us.js`)
            val finishedAt = System.currentTimeMillis()
            appPreferences.setLong(PREF_KEY_LAST_REVIEW_REQUEST, finishedAt)

            Log.i(TAG, "Review flow completed successfully; cooldown stamped at $finishedAt")
            return ReviewOutcome.Success(stampedAtMs = finishedAt)
        } catch (e: ReviewException) {
            val code = e.errorCode
            val msg = "ReviewErrorCode($code): ${e.message.orEmpty()}"
            if (code == ReviewErrorCode.PLAY_STORE_NOT_FOUND) {
                Log.w(TAG, "Play Store not found during review flow: $msg")
                return ReviewOutcome.Unsupported(detail = msg)
            }
            Log.w(TAG, "Native review flow failed (cooldown NOT stamped): $msg")
            return ReviewOutcome.NativeFailed(detail = msg, errorCode = code)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "Native review flow failed (cooldown NOT stamped): $msg")
            return ReviewOutcome.NativeFailed(detail = msg)
        } finally {
            inFlight.set(false)
        }
    }

    /**
     * Checks whether the 45-day cooldown has elapsed without launching a flow.
     */
    fun isEligibleForPrompt(): Boolean {
        if (!isPlayStoreAvailable()) return false
        val last = readLastReviewTimestamp()
        if (last <= 0L) return true
        val elapsed = System.currentTimeMillis() - last
        return elapsed < 0L || elapsed >= COOLDOWN_PERIOD_MS
    }

    /**
     * Direct fallback for explicit user taps on "Rate Us on Google Play" in
     * Profile/Settings when inside the 45-day in-app review cooldown.
     */
    fun openPlayStoreListing(context: Context = appContext) {
        val pkg = context.packageName
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
        }
        try {
            context.startActivity(marketIntent)
        } catch (_: ActivityNotFoundException) {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=$pkg")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(webIntent) }
        }
    }

    // ========================================================================
    // INTERNAL HELPERS
    // ========================================================================

    private suspend fun requestReviewInfoWithRetry(): ReviewInfo {
        var lastError: Throwable? = null
        for (attempt in 1..MAX_FLOW_ATTEMPTS) {
            try {
                return reviewManager.requestReviewFlow().awaitTask()
            } catch (e: ReviewException) {
                lastError = e
                // Do not retry non-transient errors (e.g., Play Store missing or invalid package)
                if (e.errorCode == ReviewErrorCode.PLAY_STORE_NOT_FOUND ||
                    e.errorCode == ReviewErrorCode.INVALID_REQUEST
                ) {
                    throw e
                }
                if (attempt < MAX_FLOW_ATTEMPTS) {
                    delay(RETRY_BACKOFF_MS * attempt)
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < MAX_FLOW_ATTEMPTS) {
                    delay(RETRY_BACKOFF_MS * attempt)
                }
            }
        }
        throw lastError ?: IllegalStateException("Review flow failed after $MAX_FLOW_ATTEMPTS attempts")
    }

    private fun readLastReviewTimestamp(): Long {
        val current = appPreferences.getLong(PREF_KEY_LAST_REVIEW_REQUEST, 0L)
        if (current > 0L) return current

        // One-time migration check from legacy Capacitor/Java SharedPreferences
        val migrated = readLegacyTimestamp()
        if (migrated > 0L) {
            appPreferences.setLong(PREF_KEY_LAST_REVIEW_REQUEST, migrated)
        }
        return migrated
    }

    private fun readLegacyTimestamp(): Long {
        // 1. Check native Java MedvixReviewPlugin SharedPreferences
        runCatching {
            val nativePrefs = appContext.getSharedPreferences(
                LEGACY_NATIVE_REVIEW_PREFS,
                Context.MODE_PRIVATE
            )
            val ts = nativePrefs.getLong(PREF_KEY_LAST_REVIEW_REQUEST, 0L)
            if (ts > 0L) return ts
        }

        // 2. Check Capacitor localStorage SharedPreferences mirror
        runCatching {
            val capPrefs = appContext.getSharedPreferences(
                LEGACY_CAPACITOR_PREFS,
                Context.MODE_PRIVATE
            )
            val raw = capPrefs.getString(PREF_KEY_LAST_REVIEW_REQUEST, null)
            val parsed = raw?.toLongOrNull() ?: 0L
            if (parsed > 0L) return parsed
        }

        return 0L
    }

    private fun isPlayStoreAvailable(): Boolean {
        return try {
            val pm = appContext.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(PLAY_STORE_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(PLAY_STORE_PACKAGE, 0)
            }
            info.applicationInfo?.enabled == true
        } catch (_: Exception) {
            false
        }
    }
}

// ============================================================================
// COROUTINE ADAPTER FOR GOOGLE PLAY CORE TASK<T>
// ============================================================================

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exception ->
        if (cont.isActive) cont.resumeWithException(exception)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}