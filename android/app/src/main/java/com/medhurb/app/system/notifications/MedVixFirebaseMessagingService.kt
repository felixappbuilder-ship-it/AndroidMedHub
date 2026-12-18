package com.medhurb.app.system.notifications

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.medhurb.app.MedvixApplication
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.data.repository.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale

/**
 * ============================================================================
 * MedVixFirebaseMessagingService — Native Kotlin FCM Entry Point
 * ============================================================================
 * Pure Kotlin replacement for `MedVixFirebaseMessagingService.java` (zero WebView).
 *
 * Wired in `AndroidManifest.xml` under `com.google.firebase.MESSAGING_EVENT`.
 * Operates safely both when the app is active in the foreground and when the
 * Android process was previously terminated:
 *
 *  1. `onNewToken(token)`:
 *     - Persists the token to shared notification prefs and encrypted [AppPreferences].
 *     - Immediately calls [NotificationRepository.syncFcmToken] so Convex always
 *       holds the latest device registration token without waiting for Activity resume.
 *
 *  2. `onMessageReceived(message)`:
 *     - Extracts all flat and nested JSON fields from `message.data` (merging any
 *       `message.notification` fallback fields if present).
 *     - Persists the notification into the encrypted Room database via
 *       [NotificationRepository.ingestPushNotification] and emits
 *       [AppEvent.NewNotifications] on [AppEventBus] so open Compose screens
 *       update their badge and inbox list instantaneously.
 *     - Renders a rich, styled Android system notification via
 *       [NotificationHelper.showRichNotification] (with `BigPictureStyle`,
 *       `InboxStyle`, `BigTextStyle`, circular avatar `largeIcon`, progress bar,
 *       semantic accent color, group bundling, and action buttons).
 */
class MedVixFirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "MedVixFCM"

        // Re-exported constants referenced by `MainActivity.kt` & `NotificationHelper.kt`
        const val EXTRA_NOTIFICATION_ROUTE = NotificationHelper.EXTRA_NOTIFICATION_ROUTE
        const val PREF_FCM_TOKEN = NotificationRepository.PREF_FCM_TOKEN

        private const val MESSAGE_PROCESSING_TIMEOUT_MS = 8_500L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        if (token.isBlank()) return

        Log.i(TAG, "FCM token refreshed (length=${token.length})")

        // 1. Persist synchronously to shared prefs so receivers & cold-start boot see it immediately
        NotificationHelper.persistFcmToken(applicationContext, token)

        // 2. Persist in encrypted AppPreferences and sync directly to Convex backend
        val container = runCatching {
            MedvixApplication.from(applicationContext).container
        }.getOrNull() ?: return

        container.appPreferences.setString(PREF_FCM_TOKEN, token)

        serviceScope.launch {
            val synced = runCatching {
                container.notificationRepository.syncFcmToken(token)
            }.getOrDefault(false)
            Log.i(TAG, "FCM token Convex sync result: synced=$synced")
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)

        val rawData = message.data
        val notifBlock = message.notification

        if (rawData.isEmpty() && notifBlock == null) {
            Log.w(TAG, "onMessageReceived: empty payload — ignoring")
            return
        }

        // Merge flat data map + any nested `data` JSON + optional `notification` block
        val mergedData = buildMergedPayloadMap(rawData, notifBlock)

        // Parse every backend field into a rich structured payload
        val richPayload = NotificationHelper.RichNotificationPayload.fromMap(
            rawMap = mergedData,
            fallbackMessageId = message.messageId
        )

        val isForeground = isAppInForeground(applicationContext)
        val hasSystemNotificationBlock = notifBlock != null

        if (hasSystemNotificationBlock && !isForeground) {
            // Android already auto-displayed the `notification` block in the background tray.
            // Skip client-side tray display to prevent duplicate notifications, while still
            // persisting the data payload into Room for the in-app inbox.
            Log.w(
                TAG,
                "Received notification+data FCM while backgrounded; skipping duplicate tray " +
                    "post and ingesting data into local inbox (id=${richPayload.id})"
            )
        }

        val container = runCatching {
            MedvixApplication.from(applicationContext).container
        }.getOrNull()

        // Execute Room ingestion + rich notification rendering within FCM's WakeLock window
        runBlocking {
            withTimeoutOrNull(MESSAGE_PROCESSING_TIMEOUT_MS) {
                // 1. Ingest into encrypted Room inbox if a user session exists on this device
                if (container != null) {
                    val inboxId = richPayload.backendId
                        ?: message.messageId
                        ?: "fcm_${richPayload.id}_${richPayload.timestampMillis}"

                    runCatching {
                        container.notificationRepository.ingestPushNotification(
                            id = inboxId,
                            title = richPayload.title,
                            body = richPayload.body,
                            type = richPayload.type,
                            data = mergedData,
                            timestamp = richPayload.timestampMillis
                        )
                        container.appEventBus.emit(AppEvent.NewNotifications(count = 1))
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to ingest push into Room inbox: ${err.message}")
                    }
                }

                // 2. Display native styled Android system notification unless:
                //    - Android already displayed a `notification` block in the background, OR
                //    - Payload is an explicit silent background command with no visible message.
                val isSilentCommand = richPayload.silent &&
                    mergedData["title"].isNullOrBlank() &&
                    mergedData["body"].isNullOrBlank() &&
                    mergedData["message"].isNullOrBlank()

                val shouldPostToTray = !isSilentCommand &&
                    (!hasSystemNotificationBlock || isForeground)

                if (shouldPostToTray) {
                    NotificationHelper.createNotificationChannels(applicationContext)
                    NotificationHelper.showRichNotification(applicationContext, richPayload)
                    Log.i(
                        TAG,
                        "FCM message displayed (id=${richPayload.id}, type=${richPayload.type}, " +
                            "priority=${richPayload.priority})"
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    // ========================================================================
    // PAYLOAD NORMALIZATION & FOREGROUND DETECTION
    // ========================================================================

    private fun buildMergedPayloadMap(
        rawData: Map<String, String>,
        notifBlock: RemoteMessage.Notification?
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>(rawData.size + 6)
        merged.putAll(rawData)

        // Flatten nested JSON string inside `data` if Convex serialized a sub-object
        rawData["data"]?.let { nestedRaw ->
            val trimmed = nestedRaw.trimStart()
            if (trimmed.startsWith("{")) {
                runCatching {
                    val nestedObj = JSONObject(trimmed)
                    val keys = nestedObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (!merged.containsKey(key) && !nestedObj.isNull(key)) {
                            merged[key] = nestedObj.get(key).toString()
                        }
                    }
                }
            }
        }

        // Backfill from `RemoteMessage.Notification` only when `data` did not supply the field
        if (notifBlock != null) {
            notifBlock.title?.takeIf { it.isNotBlank() }?.let {
                merged.putIfAbsent("title", it)
            }
            notifBlock.body?.takeIf { it.isNotBlank() }?.let {
                merged.putIfAbsent("body", it)
            }
            notifBlock.imageUrl?.toString()?.takeIf { it.isNotBlank() }?.let {
                merged.putIfAbsent("imageUrl", it)
            }
            notifBlock.channelId?.takeIf { it.isNotBlank() }?.let {
                merged.putIfAbsent("channelId", it)
            }
            notifBlock.tag?.takeIf { it.isNotBlank() }?.let {
                merged.putIfAbsent("groupKey", it)
            }
            notifBlock.color?.takeIf { it.isNotBlank() }?.let {
                merged.putIfAbsent("accentColor", it)
            }
            notifBlock.clickAction?.takeIf { it.isNotBlank() && it.startsWith("/") }?.let {
                merged.putIfAbsent("route", it)
            }
        }

        return merged
    }

    private fun isAppInForeground(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        val runningProcesses = am.runningAppProcesses ?: return false
        val pkgName = context.packageName.lowercase(Locale.US)
        return runningProcesses.any { info ->
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND &&
                info.processName.lowercase(Locale.US) == pkgName
        }
    }
}