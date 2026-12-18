package com.medhurb.app

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.medhurb.app.app.MedvixAppCoordinator
import com.medhurb.app.data.navigation.AppRoutes
import com.medhurb.app.data.navigation.IncomingTarget
import com.medhurb.app.system.notifications.MedVixFirebaseMessagingService
import com.medhurb.app.ui.navigation.MedvixNavHost
import com.medhurb.app.ui.theme.MedvixTheme
import com.medhurb.app.viewer.ui.MedvixPdfActivity
import kotlinx.coroutines.launch

/**
 * ============================================================================
 * MainActivity — 100% Native Jetpack Compose Entry Point (Zero Capacitor / WebView)
 * ============================================================================
 * Replaces `MainActivity.java`:
 *  - Extends [ComponentActivity] directly (no `BridgeActivity`, no `WebView`,
 *    no `addJavascriptInterface`, no `evaluateJavascript`).
 *  - Draws edge-to-edge (`WindowCompat.setDecorFitsSystemWindows(window, false)`)
 *    with Compose `WindowInsets` handling status & navigation bars natively.
 *  - Locks portrait orientation during bootstrap splash and releases it
 *    automatically upon splash teardown.
 *  - Captures cold-start and warm-start (`onNewIntent`) notification tap routes,
 *    verified HTTPS App Links (`app.medvix.co.ke`), `medvix://` deep links, and
 *    external `ACTION_VIEW` / `ACTION_SEND` PDF/image files.
 *  - Hosts native Android 13+ `POST_NOTIFICATIONS` permission launcher and
 *    Google Play Core In-App Update launcher.
 */
class MainActivity : ComponentActivity() {

    private lateinit var container: MedvixAppContainer
    private lateinit var coordinator: MedvixAppCoordinator

    // ── Android 13+ Runtime Notification Permission Launcher ────────────────
    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                // Re-sync FCM token immediately once user grants notification permission
                val cachedToken = container.appPreferences.getString(
                    MedVixFirebaseMessagingService.PREF_FCM_TOKEN,
                    null
                )
                if (!cachedToken.isNullOrBlank()) {
                    lifecycleScope.launch {
                        container.notificationRepository.syncFcmToken(cachedToken)
                    }
                }
            }
        }

    // ── Google Play In-App Update Confirmation Launcher ─────────────────────
    private val appUpdateLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            container.playUpdateManager.onUpdateFlowResult(result.resultCode)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        container = MedvixApplication.from(this).container
        coordinator = container.coordinator

        // Edge-to-edge window layout across all API levels (Android 15+ compliant)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Process cold-start Intent (notification tap, deep link, or external file)
        handleIncomingIntent(intent)

        // Start cold-start bootstrap pipeline
        coordinator.startBootstrap(activityProvider = { this })

        setContent {
            val bootstrapState by coordinator.bootstrapState.collectAsState()
            val bannerState by container.playUpdateManager.bannerState.collectAsState()
            val darkTheme = container.appPreferences.getBoolean("dark_mode", true)

            // Sync orientation lock with bootstrap splash lifecycle
            LaunchedEffect(bootstrapState.lockPortraitOrientation) {
                requestedOrientation = if (bootstrapState.lockPortraitOrientation) {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }

            // Collect one-shot Activity-level commands from coordinator
            LaunchedEffect(coordinator) {
                coordinator.commands.collect { command ->
                    when (command) {
                        MedvixAppCoordinator.CoordinatorCommand.RequestNotificationPermission -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                requestNotificationPermissionLauncher.launch(
                                    Manifest.permission.POST_NOTIFICATIONS
                                )
                            }
                        }
                        is MedvixAppCoordinator.CoordinatorCommand.ShowToast -> {
                            Toast.makeText(this@MainActivity, command.message, Toast.LENGTH_SHORT).show()
                        }
                        MedvixAppCoordinator.CoordinatorCommand.ExitApp -> {
                            finish()
                        }
                        is MedvixAppCoordinator.CoordinatorCommand.Navigate -> {
                            // Handled inside MedvixNavHost's NavController collector
                        }
                    }
                }
            }

            MedvixTheme(darkTheme = darkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = if (darkTheme) Color(0xFF0B1120) else Color(0xFFF8FAFC)
                ) {
                    MedvixNavHost(
                        container = container,
                        bootstrapState = bootstrapState,
                        updateBannerState = bannerState,
                        onApplyFlexibleUpdate = {
                            lifecycleScope.launch {
                                container.playUpdateManager.applyDownloadedUpdate()
                            }
                        },
                        onDismissFlexibleUpdate = {
                            container.playUpdateManager.dismissFlexibleBanner()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Resume interrupted Immediate Play Update or show Downloaded Flexible banner
        lifecycleScope.launch {
            container.playUpdateManager.onActivityResumed(
                activity = this@MainActivity,
                launcher = appUpdateLauncher
            )
        }
    }

    override fun onDestroy() {
        container.playUpdateManager.release()
        super.onDestroy()
    }

    // ========================================================================
    // INBOUND INTENT ROUTING (Notification Taps, Deep Links, External Files)
    // ========================================================================

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return

        // 1. Check notification-tap route extra (`medvix_notification_route`)
        val rawNotifRoute = incoming.getStringExtra(MedVixFirebaseMessagingService.EXTRA_NOTIFICATION_ROUTE)
        if (!rawNotifRoute.isNullOrBlank()) {
            val safeRoute = validateDeferredRoute(rawNotifRoute)
            if (safeRoute != null) {
                coordinator.setPendingNotificationRoute(safeRoute)
                return
            }
        }

        // 2. Check if OS handed us an external PDF/image via ACTION_VIEW / ACTION_SEND;
        //    launch native MedvixPdfActivity directly with zero-copy URI forwarding.
        val resolvedTarget = AppRoutes.fromIntent(this, incoming)
        if (resolvedTarget is IncomingTarget.ExternalFile) {
            val pdfIntent = Intent(this, MedvixPdfActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(resolvedTarget.uri, resolvedTarget.mimeType)
                putExtra(MedvixPdfActivity.EXTRA_TITLE, resolvedTarget.displayName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                startActivity(pdfIntent)
            }.onFailure {
                // Fallback to Compose Viewer destination if MedvixPdfActivity cannot open it
                coordinator.onIncomingIntent(incoming)
            }
            return
        }

        // 3. Forward standard App Links (`https://app.medvix.co.ke/...`) or `medvix://...`
        coordinator.onIncomingIntent(incoming)
    }

    /**
     * Security guard matching `MainActivity.java#validateDeferredRoute`:
     * Ensures notification & referrer routes are relative paths starting with a
     * single `/`, blocking protocol-relative (`//evil.com`) and header-injection
     * (`\`, `\n`, `\r`) payloads.
     */
    private fun validateDeferredRoute(destination: String?): String? {
        if (destination.isNullOrBlank()) return null
        if (!destination.startsWith("/") ||
            destination.startsWith("//") ||
            destination.contains('\\') ||
            destination.contains('\n') ||
            destination.contains('\r')
        ) {
            return null
        }
        val uri = Uri.parse(destination)
        val path = uri.path
        if (path.isNullOrEmpty()) return null
        return uri.toString()
    }
}