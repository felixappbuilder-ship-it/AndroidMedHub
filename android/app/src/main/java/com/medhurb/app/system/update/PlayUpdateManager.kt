package com.medhurb.app.system.update

import android.app.Activity
import android.content.Context
import android.content.IntentSender
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.tasks.Task
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.ActivityResult
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ============================================================================
 * PlayUpdateManager — Native Google Play In-App Updates Policy Engine
 * ============================================================================
 * Pure Kotlin translation of `scripts/app-update.js` and `app.js#runPlayUpdateCheck`
 * / `app.js#showFlexibleUpdateBanner`.
 *
 * Update Severity Policy (100% Parity with `app-update.js`):
 *  - `diff <= 0` -> [UpdateSeverity.NONE] (already current, or ahead)
 *  - `diff == 1` -> [UpdateSeverity.SOFT] (one version behind -> Flexible update;
 *                   falls back to Immediate if Play disallows Flexible)
 *  - `diff >= 2` -> [UpdateSeverity.HARD] (two+ versions behind -> Immediate update;
 *                   falls back to Flexible if Play disallows Immediate)
 *  - Previous-session flexible download already on disk (`InstallStatus.DOWNLOADED`)
 *    -> immediately surfaces [bannerState] (`isVisible = true`) so the user can
 *    trigger [applyDownloadedUpdate] (`completeUpdate()`).
 *  - Interrupted immediate update (`DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS`)
 *    -> automatically resumes the Immediate flow on startup / `onResume`.
 */
class PlayUpdateManager(
    context: Context
) {
    companion object {
        private const val TAG = "PlayUpdate"
        const val REQUEST_CODE_APP_UPDATE = 9401

        /**
         * Pure version-gap classifier matching `app-update.js#classifyUpdate`:
         *   diff == 1  -> SOFT (one version behind)
         *   diff >= 2  -> HARD (two or more versions behind)
         *   diff <= 0  -> NONE (current or ahead)
         */
        fun classifyUpdate(currentCode: Int, newCode: Int): UpdateSeverity {
            val diff = newCode - currentCode
            return when {
                diff <= 0 -> UpdateSeverity.NONE
                diff == 1 -> UpdateSeverity.SOFT
                else -> UpdateSeverity.HARD
            }
        }

        fun installStatusName(status: Int): String = when (status) {
            InstallStatus.UNKNOWN -> "UNKNOWN"
            InstallStatus.PENDING -> "PENDING"
            InstallStatus.DOWNLOADING -> "DOWNLOADING"
            InstallStatus.DOWNLOADED -> "DOWNLOADED"
            InstallStatus.INSTALLING -> "INSTALLING"
            InstallStatus.INSTALLED -> "INSTALLED"
            InstallStatus.FAILED -> "FAILED"
            InstallStatus.CANCELED -> "CANCELED"
            else -> "STATUS_$status"
        }
    }

    enum class UpdateSeverity {
        NONE,
        SOFT,
        HARD
    }

    sealed interface UpdateEvent {
        data class DownloadProgress(
            val bytesDownloaded: Long,
            val totalBytesToDownload: Long,
            val progressFraction: Float
        ) : UpdateEvent

        data object UpdateDownloaded : UpdateEvent
        data class UpdateFailed(val errorCode: Int) : UpdateEvent
        data object UpdateCanceled : UpdateEvent
    }

    data class UpdateCheckInfo(
        val supported: Boolean,
        val updateAvailable: Boolean = false,
        val updateInProgress: Boolean = false,
        val flexibleAllowed: Boolean = false,
        val immediateAllowed: Boolean = false,
        val updatePriority: Int = 0,
        val availableVersionCode: Int = 0,
        val installStatus: Int = InstallStatus.UNKNOWN,
        val installStatusName: String = "UNKNOWN",
        internal val rawInfo: AppUpdateInfo? = null
    )

    data class PolicyOutcome(
        val action: String, // "none" | "flexible" | "flexible-ready" | "immediate" | "unsupported"
        val started: Boolean = false,
        val info: UpdateCheckInfo? = null
    )

    /**
     * Reactive UI state for Jetpack Compose restart banner
     * (replaces `window.MedVixUpdateBanner` & `showFlexibleUpdateBanner()` in `app.js`).
     */
    data class FlexibleUpdateBannerState(
        val isVisible: Boolean = false,
        val isApplying: Boolean = false,
        val isDownloading: Boolean = false,
        val downloadProgress: Float = 0f,
        val availableVersionCode: Int = 0
    )

    private val appUpdateManager: AppUpdateManager =
        AppUpdateManagerFactory.create(context.applicationContext)

    private val listenerRegistered = AtomicBoolean(false)

    private val _events = MutableSharedFlow<UpdateEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<UpdateEvent> = _events.asSharedFlow()

    private val _bannerState = MutableStateFlow(FlexibleUpdateBannerState())
    val bannerState: StateFlow<FlexibleUpdateBannerState> = _bannerState.asStateFlow()

    private val installStateListener = InstallStateUpdatedListener { state ->
        when (state.installStatus()) {
            InstallStatus.PENDING -> {
                _bannerState.update { it.copy(isDownloading = true, downloadProgress = 0f) }
            }
            InstallStatus.DOWNLOADING -> {
                val downloaded = state.bytesDownloaded()
                val total = state.totalBytesToDownload()
                val fraction = if (total > 0L) {
                    (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                _bannerState.update {
                    it.copy(isDownloading = true, downloadProgress = fraction)
                }
                _events.tryEmit(
                    UpdateEvent.DownloadProgress(
                        bytesDownloaded = downloaded,
                        totalBytesToDownload = total,
                        progressFraction = fraction
                    )
                )
            }
            InstallStatus.DOWNLOADED -> {
                Log.i(TAG, "Download complete – showing restart banner")
                _bannerState.update {
                    it.copy(
                        isVisible = true,
                        isDownloading = false,
                        isApplying = false,
                        downloadProgress = 1f
                    )
                }
                _events.tryEmit(UpdateEvent.UpdateDownloaded)
            }
            InstallStatus.INSTALLED -> {
                _bannerState.value = FlexibleUpdateBannerState()
            }
            InstallStatus.FAILED -> {
                val code = state.installErrorCode()
                Log.w(TAG, "Install failed with errorCode=$code")
                _bannerState.update { it.copy(isDownloading = false, isApplying = false) }
                _events.tryEmit(UpdateEvent.UpdateFailed(code))
            }
            InstallStatus.CANCELED -> {
                Log.i(TAG, "Install canceled by user")
                _bannerState.update { it.copy(isDownloading = false, isApplying = false) }
                _events.tryEmit(UpdateEvent.UpdateCanceled)
            }
            else -> Unit
        }
    }

    // ========================================================================
    // LISTENER LIFECYCLE
    // ========================================================================

    fun bindListeners() {
        if (listenerRegistered.compareAndSet(false, true)) {
            runCatching {
                appUpdateManager.registerListener(installStateListener)
            }.onFailure { err ->
                listenerRegistered.set(false)
                Log.w(TAG, "registerListener failed: ${err.message}")
            }
        }
    }

    fun release() {
        if (listenerRegistered.compareAndSet(true, false)) {
            runCatching {
                appUpdateManager.unregisterListener(installStateListener)
            }
        }
    }

    // ========================================================================
    // RAW CHECK API (`app-update.js#checkForUpdate`)
    // ========================================================================

    suspend fun checkForUpdate(): UpdateCheckInfo {
        return try {
            val info = appUpdateManager.appUpdateInfo.awaitTask()
            val availability = info.updateAvailability()
            val status = info.installStatus()

            UpdateCheckInfo(
                supported = true,
                updateAvailable = availability == UpdateAvailability.UPDATE_AVAILABLE,
                updateInProgress = availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS,
                flexibleAllowed = info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE),
                immediateAllowed = info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE),
                updatePriority = info.updatePriority(),
                availableVersionCode = info.availableVersionCode(),
                installStatus = status,
                installStatusName = installStatusName(status),
                rawInfo = info
            )
        } catch (e: Exception) {
            // Occurs on sideloaded debug builds or devices without Play Store
            Log.d(TAG, "checkForUpdate unavailable: ${e.message}")
            UpdateCheckInfo(supported = false)
        }
    }

    // ========================================================================
    // UPDATE FLOW LAUNCHERS (`startFlexibleUpdate` / `startImmediateUpdate`)
    // ========================================================================

    suspend fun startFlexibleUpdate(
        activity: Activity,
        launcher: ActivityResultLauncher<IntentSenderRequest>? = null,
        cachedInfo: AppUpdateInfo? = null
    ): Boolean {
        val info = cachedInfo ?: checkForUpdate().rawInfo ?: return false
        if (!info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)) return false
        bindListeners()
        return launchFlow(activity, info, AppUpdateType.FLEXIBLE, launcher)
    }

    suspend fun startImmediateUpdate(
        activity: Activity,
        launcher: ActivityResultLauncher<IntentSenderRequest>? = null,
        cachedInfo: AppUpdateInfo? = null
    ): Boolean {
        val info = cachedInfo ?: checkForUpdate().rawInfo ?: return false
        if (!info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)) return false
        return launchFlow(activity, info, AppUpdateType.IMMEDIATE, launcher)
    }

    private fun launchFlow(
        activity: Activity,
        info: AppUpdateInfo,
        @AppUpdateType updateType: Int,
        launcher: ActivityResultLauncher<IntentSenderRequest>?
    ): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val options = AppUpdateOptions.newBuilder(updateType)
            .setAllowAssetPackDeletion(false)
            .build()

        return try {
            if (launcher != null) {
                appUpdateManager.startUpdateFlowForResult(info, launcher, options)
            } else {
                @Suppress("DEPRECATION")
                appUpdateManager.startUpdateFlowForResult(
                    info,
                    activity,
                    options,
                    REQUEST_CODE_APP_UPDATE
                )
            }
        } catch (e: IntentSender.SendIntentException) {
            Log.w(TAG, "startUpdateFlowForResult SendIntentException: ${e.message}")
            false
        } catch (e: Exception) {
            Log.w(TAG, "startUpdateFlowForResult failed: ${e.message}")
            false
        }
    }

    // ========================================================================
    // COMPLETE DOWNLOADED FLEXIBLE UPDATE (`app-update.js#applyDownloadedUpdate`)
    // ========================================================================

    /**
     * Triggers Play Core `completeUpdate()` to restart and install a downloaded
     * flexible update. Updates [bannerState] busy flag automatically on error
     * (matching `app.js#showFlexibleUpdateBanner` `banner.setBusy(true/false)`).
     */
    suspend fun applyDownloadedUpdate(): Boolean {
        _bannerState.update { it.copy(isApplying = true) }
        return try {
            appUpdateManager.completeUpdate().awaitTask()
            true
        } catch (e: Exception) {
            Log.e(TAG, "completeUpdate failed", e)
            _bannerState.update { it.copy(isApplying = false) }
            false
        }
    }

    fun dismissFlexibleBanner() {
        _bannerState.update { it.copy(isVisible = false) }
    }

    // ========================================================================
    // FULL VERSION-GAP POLICY (`app-update.js#runUpdatePolicy`)
    // ========================================================================

    /**
     * Evaluates Play Store update availability against [currentVersionCode]:
     *  - `InstallStatus.DOWNLOADED` -> surfaces restart banner immediately.
     *  - `DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS` -> resumes immediate flow.
     *  - `diff >= 2` (HARD) -> Immediate update (fallback to Flexible if disallowed).
     *  - `diff == 1` (SOFT) -> Flexible update (fallback to Immediate if disallowed).
     *  - `diff <= 0` (NONE) -> No action.
     */
    suspend fun runUpdatePolicy(
        activity: Activity,
        currentVersionCode: Int,
        launcher: ActivityResultLauncher<IntentSenderRequest>? = null
    ): PolicyOutcome {
        if (currentVersionCode <= 0) {
            Log.w(TAG, "No valid versionCode ($currentVersionCode) — skipping update policy")
            return PolicyOutcome(action = "none")
        }

        bindListeners()

        val info = checkForUpdate()
        if (!info.supported || info.rawInfo == null) {
            return PolicyOutcome(action = "unsupported", info = info)
        }

        // 1. A previous-session flexible download is already sitting on disk.
        if (info.installStatus == InstallStatus.DOWNLOADED) {
            _bannerState.update {
                it.copy(
                    isVisible = true,
                    isDownloading = false,
                    isApplying = false,
                    downloadProgress = 1f,
                    availableVersionCode = info.availableVersionCode
                )
            }
            _events.tryEmit(UpdateEvent.UpdateDownloaded)
            return PolicyOutcome(action = "flexible-ready", started = true, info = info)
        }

        // 2. An Immediate update was already started and interrupted — resume it.
        if (info.updateInProgress && info.immediateAllowed) {
            val resumed = launchFlow(activity, info.rawInfo, AppUpdateType.IMMEDIATE, launcher)
            return PolicyOutcome(action = "immediate", started = resumed, info = info)
        }

        if (!info.updateAvailable && !info.updateInProgress) {
            return PolicyOutcome(action = "none", info = info)
        }

        val newCode = info.availableVersionCode
        val severity = classifyUpdate(currentVersionCode, newCode)

        Log.i(
            TAG,
            "current=$currentVersionCode available=$newCode " +
                "diff=${newCode - currentVersionCode} severity=$severity"
        )

        return when (severity) {
            UpdateSeverity.HARD -> {
                if (!info.immediateAllowed) {
                    Log.w(TAG, "hard wanted but immediate not allowed — falling back")
                    if (info.flexibleAllowed) {
                        _bannerState.update { it.copy(availableVersionCode = newCode) }
                        val started = launchFlow(
                            activity,
                            info.rawInfo,
                            AppUpdateType.FLEXIBLE,
                            launcher
                        )
                        PolicyOutcome(action = "flexible", started = started, info = info)
                    } else {
                        PolicyOutcome(action = "none", info = info)
                    }
                } else {
                    val started = launchFlow(
                        activity,
                        info.rawInfo,
                        AppUpdateType.IMMEDIATE,
                        launcher
                    )
                    PolicyOutcome(action = "immediate", started = started, info = info)
                }
            }

            UpdateSeverity.SOFT -> {
                if (!info.flexibleAllowed) {
                    if (info.immediateAllowed) {
                        val started = launchFlow(
                            activity,
                            info.rawInfo,
                            AppUpdateType.IMMEDIATE,
                            launcher
                        )
                        PolicyOutcome(action = "immediate", started = started, info = info)
                    } else {
                        PolicyOutcome(action = "none", info = info)
                    }
                } else {
                    _bannerState.update { it.copy(availableVersionCode = newCode) }
                    val started = launchFlow(
                        activity,
                        info.rawInfo,
                        AppUpdateType.FLEXIBLE,
                        launcher
                    )
                    PolicyOutcome(action = "flexible", started = started, info = info)
                }
            }

            UpdateSeverity.NONE -> PolicyOutcome(action = "none", info = info)
        }
    }

    // ========================================================================
    // ACTIVITY LIFECYCLE & RESULT HOOKS
    // ========================================================================

    /**
     * Call from `MainActivity.onResume()` so:
     *  - A flexible update downloaded while backgrounded surfaces the restart banner.
     *  - An interrupted immediate update is resumed immediately.
     */
    suspend fun onActivityResumed(
        activity: Activity,
        launcher: ActivityResultLauncher<IntentSenderRequest>? = null
    ) {
        val info = checkForUpdate()
        if (!info.supported || info.rawInfo == null) return

        if (info.installStatus == InstallStatus.DOWNLOADED) {
            _bannerState.update {
                it.copy(
                    isVisible = true,
                    isDownloading = false,
                    isApplying = false,
                    downloadProgress = 1f,
                    availableVersionCode = info.availableVersionCode
                )
            }
            return
        }

        if (info.updateInProgress && info.immediateAllowed) {
            launchFlow(activity, info.rawInfo, AppUpdateType.IMMEDIATE, launcher)
        }
    }

    /**
     * Handles the Activity result from Play Core's update confirmation dialog.
     */
    fun onUpdateFlowResult(resultCode: Int) {
        when (resultCode) {
            Activity.RESULT_OK -> Unit
            Activity.RESULT_CANCELED -> {
                _bannerState.update { it.copy(isDownloading = false) }
                _events.tryEmit(UpdateEvent.UpdateCanceled)
            }
            ActivityResult.RESULT_IN_APP_UPDATE_FAILED -> {
                _bannerState.update { it.copy(isDownloading = false) }
                _events.tryEmit(UpdateEvent.UpdateFailed(resultCode))
            }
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