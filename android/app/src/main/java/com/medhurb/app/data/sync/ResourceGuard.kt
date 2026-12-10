package com.medhurb.app.data.sync

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import androidx.work.Constraints
import androidx.work.NetworkType
import com.medhurb.app.data.local.storage.StorageLayout

/**
 * Central system & user resource governor for all background activity
 * (SyncManager, SyncWorker, public asset streaming, and offline pack downloads).
 *
 * Protects:
 *  - User mobile data bundles (metered vs. unmetered enforcement)
 *  - Device battery & Battery Saver mode
 *  - Disk free-space safety floors (prevents SQLiteFullException)
 *  - System RAM under memory pressure (prevents LMK foreground kills)
 */
object ResourceGuard {

    private const val PREFS_NAME = "medvix_resource_prefs"
    private const val KEY_ALLOW_METERED_ASSETS = "allow_metered_assets"

    // Minimum disk headroom thresholds
    private const val MIN_FREE_BYTES_CRITICAL_QUEUE = 15L * 1024L * 1024L   // 15 MB
    private const val MIN_FREE_BYTES_DELTA_SYNC = 50L * 1024L * 1024L       // 50 MB
    private const val MIN_FREE_BYTES_HEAVY_ASSETS = 100L * 1024L * 1024L    // 100 MB

    // Minimum battery percentages when unplugged
    private const val MIN_BATTERY_CRITICAL_QUEUE = 10
    private const val MIN_BATTERY_DELTA_SYNC = 20
    private const val MIN_BATTERY_HEAVY_ASSETS = 25

    enum class WorkloadTier {
        /** Tiny outbound mutations (< 50 KB): exam results, note deletes, challenge scores */
        CRITICAL_QUEUE,
        /** Incremental JSON pulls: notes, exam history, profile, leaderboard */
        STANDARD_DELTA,
        /** Multi-megabyte downloads: public-assets, offline question packs, PDFs */
        HEAVY_ASSETS
    }

    data class ResourceSnapshot(
        val isConnected: Boolean,
        val isMetered: Boolean,
        val isRoaming: Boolean,
        val batteryPercent: Int,
        val isCharging: Boolean,
        val isPowerSaveMode: Boolean,
        val isLowMemory: Boolean,
        val freeStorageBytes: Long
    )

    sealed class GuardVerdict {
        data object Allowed : GuardVerdict()
        data class Deferred(val reason: String) : GuardVerdict()
    }

    // ==================== USER DATA PREFERENCE ====================

    fun isMeteredAssetDownloadAllowed(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_METERED_ASSETS, false)
    }

    fun setMeteredAssetDownloadAllowed(context: Context, allowed: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ALLOW_METERED_ASSETS, allowed)
            .apply()
    }

    // ==================== LIVE HARDWARE & NETWORK SNAPSHOT ====================

    fun captureSnapshot(context: Context): ResourceSnapshot {
        val appContext = context.applicationContext

        // 1. Network & Metered Status
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val isConnected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val isMetered = cm?.isActiveNetworkMetered ?: true
        val isRoaming = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) == false

        // 2. Battery & Power Save Mode
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isPowerSave = pm?.isPowerSaveMode == true

        val batteryIntent = appContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        // 3. RAM Pressure
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        // 4. Active Root Free Storage
        val freeBytes = runCatching {
            StorageLayout.getActiveWriteRoot(appContext).freeBytes
        }.getOrDefault(0L)

        return ResourceSnapshot(
            isConnected = isConnected,
            isMetered = isMetered,
            isRoaming = isRoaming,
            batteryPercent = batteryPct,
            isCharging = isCharging,
            isPowerSaveMode = isPowerSave,
            isLowMemory = memInfo.lowMemory,
            freeStorageBytes = freeBytes
        )
    }

    // ==================== WORKLOAD ADMISSION CHECK ====================

    /**
     * Evaluates whether a background workload is safe to execute right now.
     * Pass [userInitiated] = true when the user explicitly tapped "Sync Now" or "Download".
     */
    fun evaluate(
        context: Context,
        tier: WorkloadTier,
        expectedBytes: Long = 0L,
        userInitiated: Boolean = false
    ): GuardVerdict {
        val snap = captureSnapshot(context)

        if (!snap.isConnected) {
            return GuardVerdict.Deferred("No active internet connection")
        }

        if (snap.isLowMemory) {
            return GuardVerdict.Deferred("Device under low-memory pressure")
        }

        // Never burn roaming mobile data in background
        if (!userInitiated && snap.isRoaming) {
            return GuardVerdict.Deferred("Device is on roaming network")
        }

        when (tier) {
            WorkloadTier.CRITICAL_QUEUE -> {
                if (snap.freeStorageBytes < MIN_FREE_BYTES_CRITICAL_QUEUE) {
                    return GuardVerdict.Deferred("Critically low disk space (< 15 MB)")
                }
                if (!userInitiated && !snap.isCharging && snap.batteryPercent < MIN_BATTERY_CRITICAL_QUEUE) {
                    return GuardVerdict.Deferred("Battery critically low (${snap.batteryPercent}%)")
                }
            }

            WorkloadTier.STANDARD_DELTA -> {
                if (snap.freeStorageBytes < MIN_FREE_BYTES_DELTA_SYNC) {
                    return GuardVerdict.Deferred("Low disk space (< 50 MB)")
                }
                if (!userInitiated) {
                    if (snap.isPowerSaveMode) {
                        return GuardVerdict.Deferred("Battery Saver mode active")
                    }
                    if (!snap.isCharging && snap.batteryPercent < MIN_BATTERY_DELTA_SYNC) {
                        return GuardVerdict.Deferred("Battery below 20% (${snap.batteryPercent}%)")
                    }
                }
            }

            WorkloadTier.HEAVY_ASSETS -> {
                val requiredFloor = MIN_FREE_BYTES_HEAVY_ASSETS + expectedBytes.coerceAtLeast(0L)
                if (snap.freeStorageBytes < requiredFloor) {
                    return GuardVerdict.Deferred("Insufficient storage for asset download")
                }
                if (!userInitiated) {
                    if (snap.isMetered && !isMeteredAssetDownloadAllowed(context)) {
                        return GuardVerdict.Deferred("Metered cellular connection; waiting for Wi-Fi")
                    }
                    if (snap.isPowerSaveMode) {
                        return GuardVerdict.Deferred("Battery Saver mode active")
                    }
                    if (!snap.isCharging && snap.batteryPercent < MIN_BATTERY_HEAVY_ASSETS) {
                        return GuardVerdict.Deferred("Battery below 25% (${snap.batteryPercent}%)")
                    }
                }
            }
        }

        return GuardVerdict.Allowed
    }

    /**
     * Verifies incoming HTTP Content-Length before streaming to disk so a large file
     * cannot exhaust the remaining disk safety buffer mid-download.
     */
    fun hasDiskSpaceForContentLength(context: Context, contentLengthBytes: Long): Boolean {
        val freeBytes = runCatching {
            StorageLayout.getActiveWriteRoot(context.applicationContext).freeBytes
        }.getOrDefault(0L)
        val safeContentLength = contentLengthBytes.coerceAtLeast(0L)
        return freeBytes >= (MIN_FREE_BYTES_HEAVY_ASSETS + safeContentLength)
    }

    // ==================== WORKMANAGER CONSTRAINT BUILDERS ====================

    /**
     * Constraints for urgent small queue flushes (allowed on cellular, respects low storage).
     */
    fun criticalQueueWorkConstraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresStorageNotLow(true)
        .build()

    /**
     * Constraints for periodic background sync (OS defers when battery or storage is low).
     */
    fun periodicSyncWorkConstraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()

    /**
     * Constraints for background heavy asset downloads (Wi-Fi only + battery/storage healthy).
     */
    fun heavyAssetWorkConstraints(context: Context): Constraints {
        val networkType = if (isMeteredAssetDownloadAllowed(context)) {
            NetworkType.CONNECTED
        } else {
            NetworkType.UNMETERED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()
    }
}