package com.medhurb.app.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.data.navigation.AppRoute
import com.medhurb.app.data.navigation.AppRoutes
import com.medhurb.app.data.navigation.IncomingTarget
import com.medhurb.app.data.navigation.NavPayloadStore
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.core.security.DeviceIntegrity
import com.medhurb.app.core.time.MonotonicClock
import com.medhurb.app.data.local.storage.StorageLayout
import com.medhurb.app.data.local.MedVixDatabase
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.repository.AccountRepository
import com.medhurb.app.data.repository.BillingRepository
import com.medhurb.app.data.repository.NotificationRepository
import com.medhurb.app.data.repository.ReferralRepository
import com.medhurb.app.data.sync.SyncManager
import com.medhurb.app.system.review.PlayReviewManager
import com.medhurb.app.system.update.PlayUpdateManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * ============================================================================
 * MedvixAppCoordinator — Master Android Lifecycle, Bootstrap & Deep-Link Engine
 * ============================================================================
 * Pure Kotlin (zero XML) translation of `scripts/app.js`, interconnecting:
 *  - Batch 1: [DeviceIntegrity], [MonotonicClock], [NetworkMonitor], [AppEventBus]
 *  - Batch 2: [MedVixDatabase], [StorageLayout], [AppPreferences], [SyncManager]
 *  - Batch 3: [AccountRepository], [BillingRepository]
 *  - Batch 4: [ReferralRepository]
 *  - File 1:  [AppRoutes] & [AppRoute]
 *  - File 2:  [PlayUpdateManager]
 *  - File 3:  [PlayReviewManager]
 *  - File 4:  [NotificationRepository]
 *  - Batch 8: [scheduleRemindersCallback] -> `StudyReminderWorker.schedulePeriodic()`
 */
class MedvixAppCoordinator(
    context: Context,
    private val database: MedVixDatabase,
    private val storageLayout: StorageLayout,
    private val appPreferences: AppPreferences,
    private val deviceIntegrity: DeviceIntegrity,
    private val monotonicClock: MonotonicClock,
    private val networkMonitor: NetworkMonitor,
    private val appEventBus: AppEventBus,
    private val accountRepository: AccountRepository,
    private val billingRepository: BillingRepository,
    private val referralRepository: ReferralRepository,
    private val syncManager: SyncManager,
    val notificationRepository: NotificationRepository,
    val playUpdateManager: PlayUpdateManager,
    val playReviewManager: PlayReviewManager
) {
    companion object {
        private const val TAG = "MedvixApp"

        const val MIN_BOOTSTRAP_MS = 8_000L
        const val LOCAL_INIT_HARD_TIMEOUT_MS = 15_000L
        const val REFERRER_POLL_TIMEOUT_MS = 6_000L
        const val REFERRER_COLD_RACE_MS = 400L
        const val BACK_DOUBLE_PRESS_WINDOW_MS = 2_000L

        const val KEY_FIRST_LAUNCH = "medvix.firstLaunch.v1"
        const val KEY_STORAGE_MIGRATED = "medvix.storage.migrated.v13"

        private val STAGE_STEPS: List<Pair<Int, String>> = listOf(
            0 to "Initializing MedVix",
            15 to "Preparing local environment",
            30 to "Restoring application session",
            50 to "Initializing application services",
            70 to "Preparing your learning environment",
            85 to "Wiring up notifications",
            95 to "Almost ready",
            100 to "Application ready"
        )

        fun stageLabelFor(percent: Int): String {
            var label = STAGE_STEPS.first().second
            for ((threshold, title) in STAGE_STEPS) {
                if (percent >= threshold) label = title
            }
            return label
        }
    }

    // ========================================================================
    // UI STATE & ONE-SHOT ACTIVITY COMMANDS
    // ========================================================================

    enum class TaskStatus {
        PENDING,
        ACTIVE,
        DONE
    }

    data class BootstrapTaskStates(
        val services: TaskStatus = TaskStatus.PENDING,
        val resources: TaskStatus = TaskStatus.PENDING,
        val connection: TaskStatus = TaskStatus.PENDING,
        val environment: TaskStatus = TaskStatus.PENDING
    )

    data class BootstrapUiState(
        val isSplashVisible: Boolean = true,
        val lockPortraitOrientation: Boolean = true,
        val progressPercent: Int = 0,
        val stageTitle: String = "Initializing MedVix",
        val tasks: BootstrapTaskStates = BootstrapTaskStates(),
        val referralCodeBadge: String? = null,
        val showNotificationRationale: Boolean = false,
        val initialRoute: AppRoute? = null,
        val timeWarningMessage: String? = null,
        val fatalBootstrapError: String? = null
    )

    data class StorageMigrationResult(
        val ok: Boolean,
        val moved: Int,
        val failed: Int,
        val from: String? = null,
        val to: String? = null,
        val reason: String? = null
    )

    sealed interface CoordinatorCommand {
        data class Navigate(
            val route: AppRoute,
            val clearBackStack: Boolean = false
        ) : CoordinatorCommand

        data object RequestNotificationPermission : CoordinatorCommand
        data class ShowToast(val message: String) : CoordinatorCommand
        data object ExitApp : CoordinatorCommand
    }

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _bootstrapState = MutableStateFlow(BootstrapUiState())
    val bootstrapState: StateFlow<BootstrapUiState> = _bootstrapState.asStateFlow()

    private val _commands = MutableSharedFlow<CoordinatorCommand>(extraBufferCapacity = 32)
    val commands: SharedFlow<CoordinatorCommand> = _commands.asSharedFlow()

    // Hook wired by DI / Batch 8 (`StudyReminderWorker.schedulePeriodic(appContext)`)
    var scheduleRemindersCallback: (() -> Unit)? = null

    // App-level lifecycle flags (`app.js` state parity)
    @Volatile var appInitialized: Boolean = false
        private set

    @Volatile var appAuthenticated: Boolean = false
        private set

    @Volatile private var pendingAppUrl: String? = null
    @Volatile private var pendingExternalFile: IncomingTarget.ExternalFile? = null
    @Volatile private var pendingNotificationRoute: AppRoute? = null
    @Volatile private var earlyQueueFrozen: Boolean = false

    private val earlyDeepLinkQueue = ConcurrentLinkedQueue<String>()
    private val bootstrapStarted = AtomicBoolean(false)
    private val tamperListenerInstalled = AtomicBoolean(false)
    private val networkTimeObserverInstalled = AtomicBoolean(false)
    private val handlingTimeTamper = AtomicBoolean(false)

    private var deviceWarmDeferred: Deferred<DeviceIntegrity.DeviceIdentity?>? = null
    private var notificationRationaleDeferred: CompletableDeferred<Boolean>? = null
    private var lastRootBackPressElapsedMs: Long = 0L

    init {
        installTimeTamperListener()
        installNetworkTimeSyncObserver()
    }

    // ========================================================================
    // 1. DEVICE IDENTITY WARM-UP (`app.js#warmDeviceIdentity`)
    // ========================================================================

    fun warmDeviceIdentity(): Deferred<DeviceIntegrity.DeviceIdentity?> {
        deviceWarmDeferred?.let { return it }

        val startedAt = SystemClock.elapsedRealtime()
        val deferred = scope.async(Dispatchers.IO) {
            try {
                val identity = deviceIntegrity.buildDeviceIdentity()
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                Log.i(TAG, "[Device] Ready in ${elapsed}ms -> ${identity.deviceId} (${identity.platform})")
                identity
            } catch (e: Exception) {
                Log.w(TAG, "[Device] Warm-up failed: ${e.message}")
                null
            }
        }
        deviceWarmDeferred = deferred
        return deferred
    }

    // ========================================================================
    // 2. FIRST-LAUNCH GATE (`app.js#isFirstLaunch`, `markLaunched`)
    // ========================================================================

    fun isFirstLaunch(): Boolean =
        appPreferences.getLong(KEY_FIRST_LAUNCH, 0L) == 0L

    fun markLaunched() {
        appPreferences.setLong(KEY_FIRST_LAUNCH, monotonicClock.nowMs())
    }

    // ========================================================================
    // 3. FOREGROUND / BACKGROUND LIFECYCLE HOOKS (`MainActivity` hook)
    // ========================================================================

    fun onAppForeground() {
        monotonicClock.startMonitoring()
        val localResult = monotonicClock.detectDrift(emitEvent = true)
        applyClockResultState(localResult)

        if (networkMonitor.isOnline.value) {
            scope.launch(Dispatchers.IO) {
                val synced = monotonicClock.syncServerTime(force = false)
                applyClockResultState(synced)
                if (synced.status == MonotonicClock.DriftStatus.OK) {
                    handlingTimeTamper.set(false)
                }
            }
        }
    }

    fun onAppBackground() {
        monotonicClock.recordWatermark()
    }

    // ========================================================================
    // 4. INBOUND INTENT, DEEP LINK & FILE CAPTURE (`MainActivity` hook)
    // ========================================================================

    /**
     * Call from `MainActivity.onCreate` (cold start) and `MainActivity.onNewIntent` (warm start).
     */
    fun onIncomingIntent(intent: Intent?) {
        val target = AppRoutes.fromIntent(appContext, intent) ?: return

        when (target) {
            is IncomingTarget.ExternalFile -> {
                Log.i(TAG, "[FileOpen] Incoming file: ${target.displayName} (${target.mimeType})")
                val viewerRoute = AppRoute.Viewer(
                    externalUri = target.uri.toString(),
                    title = target.displayName,
                    mimeType = target.mimeType
                )
                if (!appInitialized) {
                    pendingExternalFile = target
                } else {
                    _commands.tryEmit(CoordinatorCommand.Navigate(viewerRoute))
                }
            }

            is IncomingTarget.Screen -> {
                val rawUrl = intent?.dataString ?: target.rawPath
                Log.i(TAG, "[DeepLink] Incoming URL: $rawUrl")
                if (!appInitialized) {
                    if (pendingAppUrl == null) {
                        pendingAppUrl = rawUrl
                    } else if (!earlyQueueFrozen) {
                        earlyDeepLinkQueue.add(rawUrl)
                    }
                } else {
                    dispatchDeepLink(rawUrl)
                }
            }
        }
    }

    /**
     * Stashes a cold-start FCM notification tap route before bootstrap resolves
     * (`app.js` `nativeNotifications.consumePendingRoute()` parity).
     */
    fun setPendingNotificationRoute(
        routeString: String?,
        extraParams: Map<String, String> = emptyMap()
    ) {
        val clean = routeString?.trim()?.removePrefix("/") ?: return
        if (clean.isBlank()) return
        val resolved = AppRoutes.fromRouteString(
            raw = clean,
            extraParams = extraParams,
            isAuthenticated = appAuthenticated
        )
        if (!appInitialized) {
            pendingNotificationRoute = resolved
        } else {
            _commands.tryEmit(CoordinatorCommand.Navigate(resolved))
        }
    }

    fun dispatchDeepLink(rawUrl: String?) {
        if (rawUrl.isNullOrBlank()) return
        val target = AppRoutes.fromUri(appContext, Uri.parse(rawUrl))
        when (target) {
            is IncomingTarget.ExternalFile -> {
                _commands.tryEmit(
                    CoordinatorCommand.Navigate(
                        AppRoute.Viewer(
                            externalUri = target.uri.toString(),
                            title = target.displayName,
                            mimeType = target.mimeType
                        )
                    )
                )
            }
            is IncomingTarget.Screen -> {
                target.extractedReferralCode?.let { code ->
                    if (!appAuthenticated) {
                        referralRepository.savePendingReferralCode(code)
                    }
                }
                _commands.tryEmit(CoordinatorCommand.Navigate(target.route))
            }
        }
    }

    private fun drainEarlyQueue() {
        while (true) {
            val nextUrl = earlyDeepLinkQueue.poll() ?: break
            dispatchDeepLink(nextUrl)
        }
    }

    // ========================================================================
    // 5. PLAY INSTALL REFERRER DEFERRED DEEP LINK (`app.js#capturePendingDeepLink`)
    // ========================================================================

    suspend fun capturePendingDeepLink(): String? = withContext(Dispatchers.IO) {
        val start = SystemClock.elapsedRealtime()
        var delayMs = 200L

        while (SystemClock.elapsedRealtime() - start < REFERRER_POLL_TIMEOUT_MS) {
            val result = queryInstallReferrerOnce()
            if (result.checked) {
                if (!result.referralCode.isNullOrBlank()) {
                    referralRepository.savePendingReferralCode(result.referralCode)
                }
                return@withContext result.deferredRouteUrl
            }
            delay(delayMs)
            delayMs = (delayMs * 2L).coerceAtMost(1_500L)
        }

        Log.w(TAG, "[DeepLink] Referrer poll timed out")
        null
    }

    private data class ReferrerPollResult(
        val checked: Boolean,
        val deferredRouteUrl: String? = null,
        val referralCode: String? = null
    )

    private suspend fun queryInstallReferrerOnce(): ReferrerPollResult =
        suspendCancellableCoroutine { cont ->
            val client = try {
                InstallReferrerClient.newBuilder(appContext).build()
            } catch (e: Exception) {
                Log.w(TAG, "[DeepLink] InstallReferrerClient unavailable: ${e.message}")
                if (cont.isActive) cont.resume(ReferrerPollResult(checked = true))
                return@suspendCancellableCoroutine
            }

            cont.invokeOnCancellation {
                runCatching { client.endConnection() }
            }

            try {
                client.startConnection(object : InstallReferrerStateListener {
                    override fun onInstallReferrerSetupFinished(responseCode: Int) {
                        val outcome = when (responseCode) {
                            InstallReferrerClient.InstallReferrerResponse.OK -> {
                                try {
                                    val rawReferrer = client.installReferrer?.installReferrer.orEmpty()
                                    parsePlayReferrerPayload(rawReferrer)
                                } catch (e: Exception) {
                                    Log.w(TAG, "[DeepLink] Referrer read failed: ${e.message}")
                                    ReferrerPollResult(checked = true)
                                }
                            }
                            InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED,
                            InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE -> {
                                ReferrerPollResult(checked = true)
                            }
                            else -> ReferrerPollResult(checked = false)
                        }
                        runCatching { client.endConnection() }
                        if (cont.isActive) cont.resume(outcome)
                    }

                    override fun onInstallReferrerServiceDisconnected() {
                        runCatching { client.endConnection() }
                        if (cont.isActive) cont.resume(ReferrerPollResult(checked = false))
                    }
                })
            } catch (e: Exception) {
                runCatching { client.endConnection() }
                if (cont.isActive) cont.resume(ReferrerPollResult(checked = true))
            }
        }

    private fun parsePlayReferrerPayload(rawReferrer: String): ReferrerPollResult {
        if (rawReferrer.isBlank()) return ReferrerPollResult(checked = true)
        val decoded = runCatching { URLDecoder.decode(rawReferrer, "UTF-8") }.getOrDefault(rawReferrer)
        val params = AppRoutes.extractQuery("?$decoded")

        val refCode = (params["ref"] ?: params["referral"] ?: params["referral_code"])
            ?.takeIf { it.isNotBlank() }

        val route = (params["route"] ?: params["deep_link"] ?: params["link"] ?: params["path"])
            ?.takeIf { it.isNotBlank() }

        return ReferrerPollResult(
            checked = true,
            deferredRouteUrl = route,
            referralCode = refCode
        )
    }

    // ========================================================================
    // 6. COLD-START ROUTE RESOLUTION (`app.js#resolveInitialRoute`)
    // ========================================================================

    fun resolveInitialRoute(referralCode: String?): AppRoute {
        // Hard block if monotonic clock detected tampering during startup
        if (monotonicClock.isBlocked.value) {
            Log.w(TAG, "[App] Clock tampered -> forcing Login(error=time_tamper)")
            return AppRoute.Login(error = "time_tamper")
        }

        // 1. Cold-start notification tap overrides default landing
        val notifTap = pendingNotificationRoute
        pendingNotificationRoute = null
        if (notifTap != null) {
            Log.i(TAG, "[App] Cold-start notification tap -> $notifTap")
            return notifTap
        }

        // 2. Explicit native deep link wins unconditionally (target screen owns auth)
        val rawDeepLink = pendingAppUrl
        if (!rawDeepLink.isNullOrBlank()) {
            when (val target = AppRoutes.fromUri(appContext, Uri.parse(rawDeepLink))) {
                is IncomingTarget.ExternalFile -> {
                    return AppRoute.Viewer(
                        externalUri = target.uri.toString(),
                        title = target.displayName,
                        mimeType = target.mimeType
                    )
                }
                is IncomingTarget.Screen -> {
                    return target.route
                }
            }
        }

        // 3. External file intent (`ACTION_VIEW` / `ACTION_SEND`)
        val fileIntent = pendingExternalFile
        pendingExternalFile = null
        if (fileIntent != null) {
            Log.i(TAG, "[App] Initial route: Viewer (file intent)")
            return AppRoute.Viewer(
                externalUri = fileIntent.uri.toString(),
                title = fileIntent.displayName,
                mimeType = fileIntent.mimeType
            )
        }

        // 4. Default landing based on confirmed authentication state
        return if (appAuthenticated) {
            Log.i(TAG, "[App] Auth confirmed -> Subjects")
            AppRoute.Subjects(referralCode = referralCode)
        } else {
            Log.i(TAG, "[App] Unauthenticated -> Welcome")
            AppRoute.Welcome(referralCode = referralCode)
        }
    }

    // ========================================================================
    // 7. MAIN BOOTSTRAP SEQUENCE (`app.js#bootstrap`)
    // ========================================================================

    fun startBootstrap(activityProvider: () -> Activity?) {
        if (!bootstrapStarted.compareAndSet(false, true)) return

        scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            try {
                warmDeviceIdentity()

                val firstLaunch = isFirstLaunch()
                val deferredDeepLinkJob = if (firstLaunch) {
                    async(Dispatchers.IO) { capturePendingDeepLink() }
                } else {
                    CompletableDeferred<String?>(null)
                }

                // Run local initialization with a 15-second hard safety cap
                val localOk = withTimeoutOrNull(LOCAL_INIT_HARD_TIMEOUT_MS) {
                    initializeAppLocal()
                } ?: false

                val clockBlocked = monotonicClock.isBlocked.value
                val hasToken = !accountRepository.getAccessToken().isNullOrBlank()
                appAuthenticated = if (clockBlocked) {
                    false
                } else {
                    accountRepository.isAuthenticated() || hasToken
                }
                appInitialized = true

                if (clockBlocked) {
                    clearSessionForTimeTamper()
                }

                // Detect any referral code from inbound deep link or stored pending code
                val refFromUrl = pendingAppUrl?.let { url ->
                    val q = AppRoutes.extractQuery(url)
                    (q["ref"] ?: q["referral"])?.takeIf { it.isNotBlank() }
                }
                val activeReferral = refFromUrl ?: referralRepository.getPendingReferralCode()
                if (!activeReferral.isNullOrBlank()) {
                    referralRepository.savePendingReferralCode(activeReferral)
                    _bootstrapState.update { it.copy(referralCodeBadge = activeReferral) }
                }

                // First-launch only: 400ms race on Play Install Referrer deferred link
                if (firstLaunch) {
                    if (pendingAppUrl.isNullOrBlank()) {
                        val racedUrl = withTimeoutOrNull(REFERRER_COLD_RACE_MS) {
                            deferredDeepLinkJob.await()
                        }
                        if (!racedUrl.isNullOrBlank()) {
                            pendingAppUrl = racedUrl
                            Log.i(TAG, "[DeepLink] Deferred route adopted before resolution: $racedUrl")
                        }
                    }
                    markLaunched()
                }

                // Resolve starting destination and publish to Compose NavHost
                val resolvedStartRoute = resolveInitialRoute(activeReferral)
                _bootstrapState.update { it.copy(initialRoute = resolvedStartRoute) }
                if (!clockBlocked) {
                    drainEarlyQueue()
                }

                // Milestone 85: Wiring up notifications + Android 13+ permission gate
                paceIfSplashVisible(1_000L)
                updateProgress(85)
                paceIfSplashVisible(1_000L)

                maybePromptNotificationPermission()

                // If deferred deep link arrives after the 400ms cold race, dispatch dynamically
                launch {
                    val lateUrl = deferredDeepLinkJob.await()
                    if (!lateUrl.isNullOrBlank() &&
                        pendingAppUrl.isNullOrBlank() &&
                        appInitialized &&
                        !monotonicClock.isBlocked.value
                    ) {
                        Log.i(TAG, "[DeepLink] Deferred route arrived late -> dispatching: $lateUrl")
                        dispatchDeepLink(lateUrl)
                    }
                }

                earlyQueueFrozen = true

                // Milestone 95: Almost ready
                updateProgress(95)
                paceIfSplashVisible(1_000L)

                // Milestone 100: Application ready
                updateProgress(100)
                paceIfSplashVisible(1_000L)

                // Enforce minimum 8000ms total splash visibility
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (elapsed < MIN_BOOTSTRAP_MS) {
                    paceIfSplashVisible(MIN_BOOTSTRAP_MS - elapsed)
                }

                // Tear down splash & release portrait orientation lock
                _bootstrapState.update {
                    it.copy(
                        isSplashVisible = false,
                        lockPortraitOrientation = false
                    )
                }

                val totalMs = SystemClock.elapsedRealtime() - t0
                Log.i(TAG, "[Boot] First paint + splash teardown: ${totalMs}ms")

                if (!localOk) {
                    Log.w(TAG, "[App] Local init used fallback — running deferred work anyway")
                }

                scheduleDeferredWork(activityProvider)
            } catch (e: Exception) {
                Log.e(TAG, "[App] Bootstrap failed", e)
                _bootstrapState.update {
                    it.copy(
                        isSplashVisible = false,
                        lockPortraitOrientation = false,
                        fatalBootstrapError = e.message ?: "Unknown bootstrap error"
                    )
                }
            }
        }
    }

    // ========================================================================
    // 8. LOCAL & NETWORK INITIALIZATION (`initializeAppLocal`, `initializeNetworkPhase`)
    // ========================================================================

    suspend fun initializeApp() {
        val ok = initializeAppLocal()
        if (ok) initializeNetworkPhase()
    }

    suspend fun initializeAppLocal(): Boolean {
        Log.i(TAG, "[App] Local init...")
        updateProgress(5)
        warmDeviceIdentity()

        paceIfSplashVisible(900L)

        return try {
            if (accountRepository.getAccessToken().isNullOrBlank()) {
                val urlCode = pendingAppUrl?.let { url ->
                    val q = AppRoutes.extractQuery(url)
                    (q["ref"] ?: q["referral"])?.takeIf { it.isNotBlank() }
                }
                if (!urlCode.isNullOrBlank()) {
                    referralRepository.savePendingReferralCode(urlCode)
                    Log.i(TAG, "[App] Referral code detected: $urlCode")
                }
            }
            updateProgress(15)
            paceIfSplashVisible(900L)

            // Theme & app settings are persisted in AppPreferences and observed reactively
            updateProgress(30)
            paceIfSplashVisible(1_100L)

            val timeCheck = monotonicClock.detectDrift(emitEvent = true)
            applyClockResultState(timeCheck)
            if (timeCheck.isUsageBlocked) {
                Log.w(TAG, "[App] Time verification blocked — aborting local init: ${timeCheck.message}")
                return false
            }
            updateProgress(50)
            paceIfSplashVisible(1_200L)

            coroutineScope {
                val userJob = async(Dispatchers.IO) { accountRepository.initUser() }
                val subJob = async(Dispatchers.IO) { billingRepository.initSubscription() }
                userJob.await()
                subJob.await()
            }
            updateProgress(70)

            Log.i(TAG, "[App] Local init complete. UserId=${accountRepository.getCurrentUserId()}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "[App] Local init error, using cached Room fallback", e)
            runCatching { accountRepository.fallbackLoadUser() }
            runCatching { billingRepository.fallbackLoadSubscription() }
            false
        }
    }

    suspend fun initializeNetworkPhase() = withContext(Dispatchers.IO) {
        if (!networkMonitor.isOnline.value) {
            Log.i(TAG, "[App] Offline – skipping network init")
            return@withContext
        }

        // 1. Anchor monotonic clock to authoritative server time even when logged out
        val syncedTime = withTimeoutOrNull(5_000L) {
            monotonicClock.syncServerTime(force = false)
        }
        if (syncedTime != null) {
            applyClockResultState(syncedTime)
            if (syncedTime.status == MonotonicClock.DriftStatus.OK) {
                handlingTimeTamper.set(false)
            } else if (syncedTime.isUsageBlocked) {
                Log.w(TAG, "[App] Server time sync detected tamper: ${syncedTime.message}")
                handleTimeTamper(syncedTime.message)
                return@withContext
            }
        }

        // 2. Validate pending referral code when user is NOT yet authenticated
        val token = accountRepository.getAccessToken()
        if (token.isNullOrBlank()) {
            val pendingRef = referralRepository.getPendingReferralCode()
            if (!pendingRef.isNullOrBlank()) {
                runCatching {
                    val valid = referralRepository.validateReferralCode(pendingRef)
                    if (!valid) {
                        Log.w(TAG, "[App] Referral invalid, clearing")
                        referralRepository.clearPendingReferralCode()
                    }
                }
            }
            Log.i(TAG, "[App] No auth token – skipping authenticated sync")
            return@withContext
        }

        // 3. Authenticated notifications, session refresh & sync
        runCatching {
            notificationRepository.init()
            notificationRepository.drainReadQueue()
        }.onFailure { e ->
            Log.w(TAG, "[App] notificationRepository.init failed: ${e.message}")
        }

        val validToken = try {
            Log.i(TAG, "[App] Online with token – silent session refresh...")
            withTimeoutOrNull(4_000L) {
                accountRepository.refreshSession()
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "[App] Session refresh error: ${e.message}")
            false
        }

        if (!validToken) return@withContext

        try {
            coroutineScope {
                val userSync = async {
                    withTimeoutOrNull(5_000L) { syncManager.syncUserData() }
                }
                val fullSync = async {
                    withTimeoutOrNull(5_000L) { syncManager.triggerFullSync() }
                }
                userSync.await()
                fullSync.await()
            }
            notificationRepository.startPolling()
            Log.i(TAG, "[App] Network sync complete")
        } catch (e: Exception) {
            Log.w(TAG, "[App] Data sync timed out: ${e.message}")
        }
    }

    // ========================================================================
    // 9. POST-SPLASH DEFERRED WORK (`app.js#scheduleDeferredWork`)
    // ========================================================================

    private fun scheduleDeferredWork(activityProvider: () -> Activity?) {
        // 1. Scaffold storage namespaces
        scope.launch(Dispatchers.IO) {
            runCatching { initStorageLayout() }
                .onFailure { Log.w(TAG, "[Storage] initStorageLayout failed: ${it.message}") }
        }

        // 2. Google Play In-App Update check
        scope.launch {
            val activity = activityProvider() ?: return@launch
            val versionCode = readCurrentVersionCode()
            runCatching {
                playUpdateManager.runUpdatePolicy(activity, versionCode)
            }.onFailure { e ->
                Log.w(TAG, "[PlayUpdate] Policy check failed: ${e.message}")
            }
        }

        // 3. Background server-time anchor + referral check + session refresh + full sync
        scope.launch(Dispatchers.IO) {
            initializeNetworkPhase()
        }

        // 4. One-time legacy Capacitor WebView storage cleanup (delayed 2000ms)
        scope.launch(Dispatchers.IO) {
            delay(2_000L)
            runCatching { cleanupLegacyWebViewStorageOnce() }
                .onFailure { Log.w(TAG, "[Storage] Legacy cleanup failed: ${it.message}") }
        }

        // 5. Reconcile native Android planner reminders (`StudyReminderWorker`)
        runCatching { scheduleRemindersCallback?.invoke() }
            .onFailure { Log.w(TAG, "[Reminders] Schedule sync failed: ${it.message}") }
    }

    // ========================================================================
    // 10. NOTIFICATION PERMISSION GATE (`app.js#maybePromptNotificationPermission`)
    // ========================================================================

    private suspend fun maybePromptNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (granted) {
            Log.i(TAG, "[Bootstrap] Notification permission already granted")
            return
        }

        Log.i(TAG, "[Bootstrap] Notification permission not granted — presenting rationale")
        val gate = CompletableDeferred<Boolean>()
        notificationRationaleDeferred = gate
        _bootstrapState.update { it.copy(showNotificationRationale = true) }

        gate.await()
        notificationRationaleDeferred = null
        Log.i(TAG, "[Bootstrap] Notification rationale dismissed")
    }

    fun onNotificationRationaleAccepted() {
        _bootstrapState.update { it.copy(showNotificationRationale = false) }
        _commands.tryEmit(CoordinatorCommand.RequestNotificationPermission)
        notificationRationaleDeferred?.complete(true)
    }

    fun onNotificationRationaleDeferred() {
        _bootstrapState.update { it.copy(showNotificationRationale = false) }
        notificationRationaleDeferred?.complete(false)
    }

    // ========================================================================
    // 11. PROGRESS & TASK STATE UPDATES (`app.js#updateProgress`)
    // ========================================================================

    fun updateProgress(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _bootstrapState.update { current ->
            if (clamped <= current.progressPercent) return@update current

            current.copy(
                progressPercent = clamped,
                stageTitle = stageLabelFor(clamped),
                tasks = BootstrapTaskStates(
                    services = taskStatusFor(clamped, activeAt = 5, doneAt = 20),
                    resources = taskStatusFor(clamped, activeAt = 20, doneAt = 50),
                    connection = taskStatusFor(clamped, activeAt = 50, doneAt = 85),
                    environment = taskStatusFor(clamped, activeAt = 85, doneAt = 100)
                )
            )
        }
    }

    private fun taskStatusFor(percent: Int, activeAt: Int, doneAt: Int): TaskStatus = when {
        percent >= doneAt -> TaskStatus.DONE
        percent >= activeAt -> TaskStatus.ACTIVE
        else -> TaskStatus.PENDING
    }

    private suspend fun paceIfSplashVisible(ms: Long) {
        if (ms <= 0L) return
        if (!_bootstrapState.value.isSplashVisible) return
        delay(ms)
    }

    // ========================================================================
    // 12. STORAGE MANAGEMENT (`initStorageLayout`, `migrateStorageRoots`, `deleteAllLocalData`)
    // ========================================================================

    fun initStorageLayout(): Boolean {
        storageLayout.registerNamespace(
            name = "resources",
            description = "Learning materials: textbooks, past papers, references"
        )
        storageLayout.registerNamespace(
            name = "media",
            description = "Media: anatomy models, diagrams, audio"
        )
        storageLayout.registerNamespace(
            name = "user",
            description = "User-generated content: exports, notes"
        )

        val ok = storageLayout.scaffoldDirectories()
        if (ok) {
            storageLayout.persistLayoutDescriptor()
            Log.i(
                TAG,
                "[Storage] Layout ready v${storageLayout.getLayoutVersion()} " +
                    "(${storageLayout.getStorageRootType()}) — " +
                    "${storageLayout.getRegisteredNamespaces().size} namespaces"
            )
        } else {
            Log.w(TAG, "[Storage] Scaffold failed")
        }
        return ok
    }

    suspend fun migrateStorageRoots(): StorageMigrationResult = withContext(Dispatchers.IO) {
        val from = storageLayout.getStorageRootType()
        val roots = storageLayout.getAvailableRoots()
        val targetRoot = roots.firstOrNull { it.type != from && it.available }
            ?: return@withContext StorageMigrationResult(
                ok = false,
                moved = 0,
                failed = 0,
                reason = "No alternate storage location available"
            )

        val filesToMove = storageLayout.listFilesInRoot(from, "content")
        if (filesToMove.isEmpty()) {
            storageLayout.setPreferredRoot(targetRoot.type)
            return@withContext StorageMigrationResult(
                ok = true,
                moved = 0,
                failed = 0,
                from = from,
                to = targetRoot.type
            )
        }

        var moved = 0
        var failed = 0
        var processed = 0

        for (relativePath in filesToMove) {
            val success = runCatching {
                storageLayout.relocateToOtherRoot(relativePath)
            }.getOrDefault(false)

            if (success) moved++ else failed++

            if (++processed % 10 == 0) {
                yield()
            }
        }

        if (failed == 0) {
            storageLayout.setPreferredRoot(targetRoot.type)
            StorageMigrationResult(
                ok = true,
                moved = moved,
                failed = 0,
                from = from,
                to = targetRoot.type
            )
        } else {
            StorageMigrationResult(
                ok = false,
                moved = moved,
                failed = failed,
                from = from,
                to = targetRoot.type,
                reason = "$failed file${if (failed == 1) "" else "s"} could not be moved. Preference unchanged."
            )
        }
    }

    private fun cleanupLegacyWebViewStorageOnce() {
        if (appPreferences.getString(KEY_STORAGE_MIGRATED, null) != null) return

        val dataDir = appContext.dataDir ?: return
        val legacyWebViewDir = File(dataDir, "app_webview/Default")
        if (legacyWebViewDir.exists()) {
            val idbDir = File(legacyWebViewDir, "IndexedDB")
            if (idbDir.exists()) {
                idbDir.deleteRecursively()
                Log.i(TAG, "[Storage] Cleaned up legacy WebView IndexedDB directory")
            }
        }

        appPreferences.setString(KEY_STORAGE_MIGRATED, "native-clean:${monotonicClock.nowMs()}")
    }

    suspend fun deleteAllLocalData(): Boolean = withContext(Dispatchers.IO) {
        database.clearAllTables()
        runCatching {
            storageLayout.deleteDirectory("content")
            storageLayout.deleteDirectory("cache")
        }
        true
    }

    // ========================================================================
    // 13. TIME TAMPER LOCKDOWN & RECONNECT TIME SYNC
    // ========================================================================

    private fun installTimeTamperListener() {
        if (!tamperListenerInstalled.compareAndSet(false, true)) return

        // Direct MonotonicClock stream: warn on WARNING (3 min), lock on TAMPERED (10 min / rollback)
        scope.launch {
            monotonicClock.tamperEvents.collect { event ->
                when (event.status) {
                    MonotonicClock.DriftStatus.WARNING -> {
                        Log.w(TAG, "[App] Clock drift warning: ${event.reason}")
                        _bootstrapState.update { it.copy(timeWarningMessage = event.reason) }
                        if (!_bootstrapState.value.isSplashVisible) {
                            _commands.tryEmit(
                                CoordinatorCommand.ShowToast(
                                    "Device clock mismatch. Please turn on automatic date & time."
                                )
                            )
                        }
                    }

                    MonotonicClock.DriftStatus.TAMPERED -> {
                        handleTimeTamper(event.reason)
                    }

                    MonotonicClock.DriftStatus.OK,
                    MonotonicClock.DriftStatus.UNANCHORED -> Unit
                }
            }
        }

        // Preserve AppEventBus listener for external/container-emitted tamper signals
        scope.launch {
            appEventBus.events.collect { event ->
                if (event is AppEvent.TimeTamperDetected) {
                    handleTimeTamper("AppEvent.TimeTamperDetected")
                }
            }
        }
    }

    private fun installNetworkTimeSyncObserver() {
        if (!networkTimeObserverInstalled.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            networkMonitor.reconnectEvents.collect {
                val synced = monotonicClock.syncServerTime(force = false)
                applyClockResultState(synced)
                when (synced.status) {
                    MonotonicClock.DriftStatus.OK -> handlingTimeTamper.set(false)
                    MonotonicClock.DriftStatus.TAMPERED -> handleTimeTamper(synced.message)
                    MonotonicClock.DriftStatus.WARNING,
                    MonotonicClock.DriftStatus.UNANCHORED -> Unit
                }
            }
        }
    }

    private fun applyClockResultState(result: MonotonicClock.TimeVerificationResult) {
        when (result.status) {
            MonotonicClock.DriftStatus.OK -> {
                _bootstrapState.update { it.copy(timeWarningMessage = null) }
            }
            MonotonicClock.DriftStatus.WARNING,
            MonotonicClock.DriftStatus.TAMPERED -> {
                _bootstrapState.update { it.copy(timeWarningMessage = result.message) }
            }
            MonotonicClock.DriftStatus.UNANCHORED -> Unit
        }
    }

    private fun clearSessionForTimeTamper() {
        appAuthenticated = false
        accountRepository.clearUser()
        notificationRepository.clearOnLogout()
        referralRepository.clearCachedDashboards()
        NavPayloadStore.clear()
    }

    private fun handleTimeTamper(reason: String) {
        if (!handlingTimeTamper.compareAndSet(false, true)) return
        Log.w(TAG, "[App] Time tamper detected ($reason) – logging out and locking session")
        clearSessionForTimeTamper()
        _bootstrapState.update { it.copy(timeWarningMessage = reason) }

        if (!_bootstrapState.value.isSplashVisible) {
            _commands.tryEmit(
                CoordinatorCommand.Navigate(
                    route = AppRoute.Login(error = "time_tamper"),
                    clearBackStack = true
                )
            )
        }
    }

    // ========================================================================
    // 14. SMART HARDWARE BACK BUTTON AT ROOT (`app.js#installSmartBackButton`)
    // ========================================================================

    fun onRootBackPressed() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastRootBackPressElapsedMs
        if (lastRootBackPressElapsedMs > 0L && elapsed < BACK_DOUBLE_PRESS_WINDOW_MS) {
            lastRootBackPressElapsedMs = 0L
            _commands.tryEmit(CoordinatorCommand.ExitApp)
        } else {
            lastRootBackPressElapsedMs = now
            _commands.tryEmit(CoordinatorCommand.ShowToast("Press back again to exit"))
        }
    }

    fun resetBackTimer() {
        lastRootBackPressElapsedMs = 0L
    }

    private fun readCurrentVersionCode(): Int {
        return try {
            val pm = appContext.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appContext.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
        } catch (_: Exception) {
            0
        }
    }
}