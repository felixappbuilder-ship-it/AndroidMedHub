package com.medhurb.app.system.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.medhurb.app.MainActivity
import com.medhurb.app.MedvixApplication
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.data.repository.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * ============================================================================
 * MedVixNotificationReceiver — Alarm & Notification Shade Action Receiver
 * ============================================================================
 * Pure Kotlin replacement for `MedVixNotificationReceiver.java` (zero WebView).
 *
 * Registered in `AndroidManifest.xml` (`android:exported="false"`). Handles two
 * distinct system broadcasts safely without requiring an active Activity:
 *
 *  1. Scheduled Reminder Alarms (triggered by `AlarmManager`):
 *     - Rejects broadcasts with `id == 0` so unexpected intents never fabricate
 *       a notification.
 *     - Renders a rich, styled notification via [NotificationHelper.showRichNotification]
 *       and ingests the reminder into the encrypted Room inbox via
 *       [NotificationRepository.ingestPushNotification].
 *     - Removes the fired reminder from persisted storage via
 *       [NotificationHelper.removePersistedReminder] so [MedVixBootReceiver] will
 *       not re-arm it on the next reboot or Play Store app update.
 *
 *  2. Interactive Notification Shade Action Buttons ([NotificationHelper.ACTION_NOTIFICATION_BUTTON]):
 *     - Executes background actions (e.g., "Mark Read", "Dismiss", or Convex
 *       `api:*` mutations) directly from the notification tray using `goAsync()`
 *       and [NotificationRepository], then dismisses the tray notification.
 */
class MedVixNotificationReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "MedVixNotifReceiver"
        private const val BROADCAST_WORK_TIMEOUT_MS = 8_000L
    }

    private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return

        val appContext = context.applicationContext
        val action = intent.action

        if (action == NotificationHelper.ACTION_NOTIFICATION_BUTTON) {
            handleNotificationActionButton(appContext, intent)
            return
        }

        handleScheduledReminderAlarm(appContext, intent)
    }

    // ========================================================================
    // 1. SCHEDULED REMINDER ALARM HANDLER
    // ========================================================================

    private fun handleScheduledReminderAlarm(context: Context, intent: Intent) {
        val id = intent.getIntExtra("id", 0)
        if (id == 0) {
            Log.w(TAG, "Received alarm broadcast with id=0 — ignoring")
            return
        }

        val title = intent.getStringExtra("title")
            ?.takeIf { it.isNotBlank() }
            ?: "Study Reminder"
        val body = intent.getStringExtra("body").orEmpty()
        val route = intent.getStringExtra("route")
            ?.takeIf { NotificationHelper.validateRoute(it) }
            ?: "/"
        val type = intent.getStringExtra("type")
            ?.takeIf { it.isNotBlank() }
            ?: "study_reminder"
        val subtitle = intent.getStringExtra("subtitle")
            ?.takeIf { it.isNotBlank() }

        // Build rich notification payload so scheduled reminders get full Android styling
        val payloadMap = LinkedHashMap<String, String>().apply {
            put("id", id.toString())
            put("title", title)
            put("body", body)
            put("route", route)
            put("type", type)
            put("channelId", NotificationHelper.CHANNEL_GENERAL)
            if (subtitle != null) put("subtitle", subtitle)
            intent.getStringExtra("imageUrl")?.takeIf { it.isNotBlank() }?.let {
                put("imageUrl", it)
            }
            intent.getStringExtra("largeIconUrl")?.takeIf { it.isNotBlank() }?.let {
                put("largeIconUrl", it)
            }
            intent.getStringExtra("accentColor")?.takeIf { it.isNotBlank() }?.let {
                put("accentColor", it)
            }
            intent.getStringExtra("inboxLines")?.takeIf { it.isNotBlank() }?.let {
                put("inboxLines", it)
            }
            intent.getStringExtra("groupKey")?.takeIf { it.isNotBlank() }?.let {
                put("groupKey", it)
            }
        }

        val richPayload = NotificationHelper.RichNotificationPayload.fromMap(payloadMap)

        // Consume the persisted reminder immediately so a reboot in the next second
        // cannot re-schedule an alarm that has already fired.
        NotificationHelper.removePersistedReminder(context, id)

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_WORK_TIMEOUT_MS) {
                    // 1. Display native styled system notification
                    NotificationHelper.showRichNotification(context, richPayload)

                    // 2. Record in encrypted Room inbox if user session exists
                    val container = runCatching {
                        MedvixApplication.from(context).container
                    }.getOrNull()

                    if (container != null) {
                        val inboxId = "reminder_${id}_${richPayload.timestampMillis}"
                        runCatching {
                            container.notificationRepository.ingestPushNotification(
                                id = inboxId,
                                title = richPayload.title,
                                body = richPayload.body,
                                type = richPayload.type,
                                data = payloadMap,
                                timestamp = richPayload.timestampMillis
                            )
                            container.appEventBus.emit(AppEvent.NewNotifications(count = 1))
                        }.onFailure { err ->
                            Log.w(TAG, "Failed to persist fired reminder in Room: ${err.message}")
                        }
                    }
                }
                Log.i(TAG, "Fired scheduled reminder id=$id (type=$type)")
            } catch (e: Exception) {
                Log.e(TAG, "Error firing scheduled reminder id=$id", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    // ========================================================================
    // 2. NOTIFICATION SHADE INTERACTIVE ACTION BUTTON HANDLER
    // ========================================================================

    private fun handleNotificationActionButton(context: Context, intent: Intent) {
        val trayNotificationId = intent.getIntExtra("id", 0)
        val backendNotificationId = intent.getStringExtra(
            NotificationHelper.EXTRA_BACKEND_NOTIFICATION_ID
        )
        val buttonAction = intent.getStringExtra(NotificationHelper.EXTRA_BUTTON_ACTION)
            ?.takeIf { it.isNotBlank() }
            ?: return
        val buttonApi = intent.getStringExtra(NotificationHelper.EXTRA_BUTTON_API)
            ?.takeIf { it.isNotBlank() }
        val fallbackRoute = intent.getStringExtra("route")
            ?.takeIf { NotificationHelper.validateRoute(it) }
        val rawDataJson = intent.getStringExtra(NotificationHelper.EXTRA_BUTTON_DATA_JSON)

        // Dismiss the system tray notification immediately upon action tap
        if (trayNotificationId != 0) {
            runCatching {
                NotificationManagerCompat.from(context).cancel(trayNotificationId)
            }
        }

        val actionData = parseActionDataMap(rawDataJson, buttonAction, buttonApi, fallbackRoute)
        val pendingResult = goAsync()

        receiverScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_WORK_TIMEOUT_MS) {
                    val container = runCatching {
                        MedvixApplication.from(context).container
                    }.getOrNull() ?: return@withTimeoutOrNull

                    val repo = container.notificationRepository

                    // Fast-path for built-in "Mark Read" / "Dismiss" tray buttons
                    if (buttonAction.equals("mark_read", ignoreCase = true) ||
                        buttonAction.equals("dismiss", ignoreCase = true)
                    ) {
                        if (!backendNotificationId.isNullOrBlank()) {
                            repo.markRead(backendNotificationId)
                        }
                        return@withTimeoutOrNull
                    }

                    // Delegate custom or Convex `api:*` actions to NotificationRepository
                    val existingItem = backendNotificationId?.let { id ->
                        repo.uiState.value.allItems.find { it.id == id }
                    }

                    val outcome = repo.processAction(
                        action = buttonAction,
                        data = actionData,
                        notif = existingItem
                    )

                    if (!backendNotificationId.isNullOrBlank()) {
                        repo.markRead(backendNotificationId)
                    }

                    if (outcome is NotificationRepository.NotificationActionOutcome.Navigate) {
                        val targetRouteStr = "/" + outcome.route.toRouteString().removePrefix("/")
                        launchMainActivityWithRoute(context, targetRouteStr, trayNotificationId)
                    } else if (fallbackRoute != null && buttonApi == null) {
                        launchMainActivityWithRoute(context, fallbackRoute, trayNotificationId)
                    }
                }
                Log.i(TAG, "Processed notification button action='$buttonAction' (id=$trayNotificationId)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process notification button action='$buttonAction'", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun parseActionDataMap(
        rawJson: String?,
        action: String,
        api: String?,
        route: String?
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!rawJson.isNullOrBlank() && rawJson.trimStart().startsWith("{")) {
            runCatching {
                val obj = JSONObject(rawJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!obj.isNull(k)) {
                        map[k] = obj.get(k).toString()
                    }
                }
            }
        }
        map["action"] = action
        if (api != null) map["api"] = api
        if (route != null) map["route"] = route
        return map
    }

    private fun launchMainActivityWithRoute(
        context: Context,
        route: String,
        notificationId: Int
    ) {
        if (!NotificationHelper.validateRoute(route)) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = NotificationHelper.ACTION_OPEN_NOTIFICATION
            putExtra(NotificationHelper.EXTRA_NOTIFICATION_ROUTE, route)
            putExtra(NotificationHelper.EXTRA_NOTIFICATION_ID, notificationId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching {
            context.startActivity(openIntent)
        }.onFailure { err ->
            Log.w(TAG, "Could not launch MainActivity from notification button: ${err.message}")
        }
    }
}