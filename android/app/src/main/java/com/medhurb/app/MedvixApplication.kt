package com.medhurb.app

import android.app.Application
import android.content.Context
import com.medhurb.app.app.MedvixAppCoordinator
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.core.security.DeviceIntegrity
import com.medhurb.app.core.time.MonotonicClock
import com.medhurb.app.data.local.MedVixDatabase
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.local.storage.StorageLayout
import com.medhurb.app.data.repository.AccountRepository
import com.medhurb.app.data.repository.AnalyticsRepository
import com.medhurb.app.data.repository.BillingRepository
import com.medhurb.app.data.repository.NotificationRepository
import com.medhurb.app.data.repository.QuestionRepository
import com.medhurb.app.data.repository.ReferralRepository
import com.medhurb.app.data.repository.ResourceRepository
import com.medhurb.app.data.sync.SyncManager
import com.medhurb.app.domain.intelligence.MedVixEngine
import com.medhurb.app.domain.rating.PerformanceRatingEngine
import com.medhurb.app.domain.viewer.DocumentVaultManager
import com.medhurb.app.system.notifications.NotificationHelper
import com.medhurb.app.system.notifications.StudyReminderWorker
import com.medhurb.app.system.review.PlayReviewManager
import com.medhurb.app.system.update.PlayUpdateManager

/**
 * ============================================================================
 * MedvixApplication — Native Process Entry Point & Dependency Registry
 * ============================================================================
 * Instantiates and interconnects every native repository, domain engine,
 * database, and system manager once per process so [MainActivity],
 * [MedvixPdfActivity], [MedVixFirebaseMessagingService], [MedVixBootReceiver],
 * and [MedVixNotificationReceiver] share one single source of truth.
 */
class MedvixApplication : Application() {

    lateinit var container: MedvixAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        container = MedvixAppContainer(applicationContext)

        // Ensure Android 8+ notification channels exist immediately at process start
        // so background FCM pushes or alarm reminders never drop on uninitialized channels.
        NotificationHelper.createNotificationChannels(applicationContext)

        // Wire high/critical foreground polling alerts to native Android status-bar alerts
        container.notificationRepository.onHighPriorityAlert = { item ->
            container.notificationHelper.showNotification(
                notificationId = item.id.hashCode(),
                title = item.title,
                body = item.snippet.ifBlank { item.body },
                channelId = NotificationHelper.CHANNEL_ANNOUNCEMENTS,
                route = item.data["route"] ?: "/notifications/${item.id}"
            )
        }

        // Wire post-splash reminder reconciliation hook
        container.coordinator.scheduleRemindersCallback = {
            StudyReminderWorker.schedulePeriodic(applicationContext)
        }
    }

    companion object {
        @Volatile
        private var instance: MedvixApplication? = null

        @JvmStatic
        fun from(context: Context): MedvixApplication =
            (context.applicationContext as? MedvixApplication)
                ?: instance
                ?: throw IllegalStateException("MedvixApplication not initialized")
    }
}

/**
 * Strongly-typed dependency graph wired to checked-in constructors and singletons.
 */
class MedvixAppContainer(
    val appContext: Context
) {
    // ── Core Security, Network & Event Bus ──────────────────────────────────
    val appEventBus: AppEventBus = AppEventBus
    val appPreferences: AppPreferences = AppPreferences.getInstance(appContext)
    val networkMonitor = NetworkMonitor(appContext)
    val deviceIntegrity = DeviceIntegrity(appContext, appPreferences)
    val monotonicClock = MonotonicClock(
        context = appContext,
        convexUrl = BuildConfig.CONVEX_URL,
        onTamperDetected = {
            appEventBus.emit(AppEvent.TimeTamperDetected())
        }
    )
    val convexClient = ConvexClient(
        baseUrl = BuildConfig.CONVEX_URL,
        networkMonitor = networkMonitor
    )

    // ── Encrypted Room Database & Storage Layout ────────────────────────────
    val database: MedVixDatabase = MedVixDatabase.getInstance(appContext)
    val storageLayout: StorageLayout = StorageLayout

    // ── Auth, User Profile & Billing (M-Pesa + Play Billing) ────────────────
    val accountRepository: AccountRepository = AccountRepository.getInstance(appContext)
    val billingRepository: BillingRepository = BillingRepository.getInstance(appContext)

    // ── Offline Sync (must initialize before AnalyticsRepository) ───────────
    val syncManager: SyncManager = SyncManager.initialize(
        context = appContext,
        convexUrl = BuildConfig.CONVEX_URL,
        tokenProvider = accountRepository
    )

    // ── Analytics, Performance Rating & Referrals ───────────────────────────
    val medVixEngine = MedVixEngine()
    val performanceRatingEngine = PerformanceRatingEngine()

    val analyticsRepository = AnalyticsRepository(
        examDao = database.examDao(),
        userDao = database.userDao(),
        analyticsDao = database.analyticsDao(),
        appPreferences = appPreferences,
        syncManager = syncManager,
        networkMonitor = networkMonitor,
        ratingEngine = performanceRatingEngine
    )

    val referralRepository = ReferralRepository(
        context = appContext,
        appPreferences = appPreferences,
        accountRepository = accountRepository,
        networkMonitor = networkMonitor,
        convexUrl = BuildConfig.CONVEX_URL
    )

    // ── Question Bank ───────────────────────────────────────────────────────
    val questionRepository = QuestionRepository(
        context = appContext,
        questionDao = database.questionDao(),
        fileMetaDao = database.fileMetaDao(),
        analyticsDao = database.analyticsDao(),
        analyticsRepository = analyticsRepository
    )

    // ── Resource Library & Native Document Vault ────────────────────────────
    val resourceRepository = ResourceRepository(
        context = appContext,
        convexClient = convexClient,
        networkMonitor = networkMonitor,
        billingRepository = billingRepository,
        appPreferences = appPreferences,
        questionRepository = questionRepository,
        fileMetaDao = database.fileMetaDao(),
        analyticsDao = database.analyticsDao(),
        appEventBus = appEventBus
    )

    val documentVaultManager = DocumentVaultManager(
        context = appContext,
        resourceRepository = resourceRepository,
        billingRepository = billingRepository,
        questionRepository = questionRepository,
        fileMetaDao = database.fileMetaDao(),
        analyticsDao = database.analyticsDao(),
        appEventBus = appEventBus
    )

    // ── Play Updates, Play Review & Notifications ───────────────────────────
    val playUpdateManager = PlayUpdateManager(appContext)
    val playReviewManager = PlayReviewManager(appContext, appPreferences)
    val notificationHelper = NotificationHelper(appContext)

    val notificationRepository = NotificationRepository(
        convexClient = convexClient,
        notificationDao = database.notificationDao(),
        appPreferences = appPreferences,
        accountRepository = accountRepository,
        networkMonitor = networkMonitor,
        deviceIntegrity = deviceIntegrity,
        appEventBus = appEventBus
    )

    // ── Master App Lifecycle & Bootstrap Coordinator ────────────────────────
    val coordinator = MedvixAppCoordinator(
        context = appContext,
        database = database,
        storageLayout = storageLayout,
        appPreferences = appPreferences,
        deviceIntegrity = deviceIntegrity,
        monotonicClock = monotonicClock,
        networkMonitor = networkMonitor,
        appEventBus = appEventBus,
        accountRepository = accountRepository,
        billingRepository = billingRepository,
        referralRepository = referralRepository,
        syncManager = syncManager,
        notificationRepository = notificationRepository,
        playUpdateManager = playUpdateManager,
        playReviewManager = playReviewManager
    )
}