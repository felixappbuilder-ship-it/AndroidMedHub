package com.medhurb.app.system.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ============================================================================
 * MedVixBootReceiver — Reboot & Play Store Update Alarm Recovery Receiver
 * ============================================================================
 * Pure Kotlin replacement for `MedVixBootReceiver.java` (zero WebView / zero JS).
 *
 * Registered in `AndroidManifest.xml` (`android:exported="false"`) for the
 * protected system broadcasts:
 *  - `android.intent.action.BOOT_COMPLETED` (device power cycle clears `AlarmManager`)
 *  - `android.intent.action.MY_PACKAGE_REPLACED` (Play Store update clears `AlarmManager`)
 *
 * Policy:
 *  1. Ensures Android 8+ notification channels exist via
 *     [NotificationHelper.createNotificationChannels].
 *  2. Loads persisted reminders from shared preferences and partitions them
 *     against `System.currentTimeMillis()`:
 *      - Future reminders (`triggerAtMillis > now`) are re-armed verbatim via
 *        [NotificationHelper.scheduleAlarm] so request codes match cancellation IDs.
 *      - Past-due reminders (`triggerAtMillis <= now`) are silently dropped so
 *        users never receive stale study alerts after device downtime.
 *  3. Atomically replaces the persisted reminder store with only the surviving
 *     future reminders via [NotificationHelper.replacePersistedReminders].
 *  4. Re-enqueues [StudyReminderWorker.schedulePeriodic] so background study
 *     planner reconciliation continues uninterrupted.
 */
class MedVixBootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "MedVixBootReceiver"
        private const val BOOT_RECOVERY_TIMEOUT_MS = 6_000L

        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }

    private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in ALLOWED_ACTIONS) {
            Log.w(TAG, "Ignoring unexpected broadcast action: $action")
            return
        }

        val appContext = context.applicationContext
        val pendingResult = goAsync()

        receiverScope.launch {
            try {
                withTimeoutOrNull(BOOT_RECOVERY_TIMEOUT_MS) {
                    NotificationHelper.createNotificationChannels(appContext)

                    val persisted = NotificationHelper.loadPersistedReminders(appContext)
                    val now = System.currentTimeMillis()

                    val surviving = ArrayList<NotificationHelper.Reminder>(persisted.size)
                    var restored = 0
                    var dropped = 0

                    for (reminder in persisted) {
                        if (reminder.triggerAtMillis > now) {
                            NotificationHelper.scheduleAlarm(appContext, reminder)
                            surviving.add(reminder)
                            restored++
                        } else {
                            dropped++
                        }
                    }

                    // Single atomic overwrite prevents races when MY_PACKAGE_REPLACED
                    // executes concurrently with a post-update cold launch.
                    NotificationHelper.replacePersistedReminders(appContext, surviving)

                    // Re-arm periodic WorkManager planner reconciliation
                    runCatching {
                        StudyReminderWorker.schedulePeriodic(appContext)
                    }.onFailure { err ->
                        Log.w(TAG, "StudyReminderWorker.schedulePeriodic failed: ${err.message}")
                    }

                    Log.i(
                        TAG,
                        "Boot recovery ($action): $restored restored, $dropped past-due dropped"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed during boot alarm recovery ($action)", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}