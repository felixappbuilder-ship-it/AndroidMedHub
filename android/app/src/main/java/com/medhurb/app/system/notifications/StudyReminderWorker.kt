package com.medhurb.app.system.notifications

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.medhurb.app.MedvixApplication
import com.medhurb.app.data.local.prefs.AppPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * ============================================================================
 * StudyReminderWorker — Periodic Alarm Reconciler & Daily Study Scheduler
 * ============================================================================
 * Pure Kotlin AndroidX WorkManager (`CoroutineWorker`) completing Batch 8's
 * native notification subsystem.
 *
 * Responsibilities:
 *  1. Audits persisted `AlarmManager` reminders via [NotificationHelper],
 *     pruning past-due items and re-arming valid future alarms in case an OEM
 *     battery manager cleared pending alarms while dozing.
 *  2. Reconciles custom study-planner reminders stored in [AppPreferences]
 *     under `medvix.planner.reminders` (JSON array) into exact/inexact
 *     `AlarmManager` schedules.
 *  3. Arms the user's recurring daily study session reminder
 *     ([DAILY_STUDY_REMINDER_ID]) at their configured hour/minute (default
 *     19:00 local time), automatically skipping today if they have already
 *     completed a study session today.
 *  4. Cancels active study alarms cleanly when the user disables notifications
 *     or logs out of MedVix.
 */
class StudyReminderWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "StudyReminderWorker"

        const val PERIODIC_WORK_NAME = "medvix_study_reminder_periodic_reconciler"
        const val IMMEDIATE_WORK_NAME = "medvix_study_reminder_immediate_reconcile"

        // Deterministic positive Int IDs so updating/cancelling never creates duplicates
        const val DAILY_STUDY_REMINDER_ID = 770_001
        const val STREAK_PROTECT_REMINDER_ID = 770_002

        // AppPreferences keys
        const val PREF_NOTIFICATIONS_ENABLED = "notifications"
        const val PREF_STUDY_REMINDERS_ENABLED = "study_reminders_enabled"
        const val PREF_REMINDER_HOUR = "study_reminder_hour"
        const val PREF_REMINDER_MINUTE = "study_reminder_minute"
        const val PREF_PLANNER_REMINDERS_JSON = "medvix.planner.reminders"
        const val PREF_LAST_STUDY_MS = "medvix.study.lastActiveMs"
        const val PREF_STREAK_DAYS = "medvix.study.streakDays"

        const val DEFAULT_REMINDER_HOUR = 19 // 7:00 PM local time
        const val DEFAULT_REMINDER_MINUTE = 0

        private const val MIN_FUTURE_BUFFER_MS = 2L * 60L * 1000L // 2 minutes

        /**
         * Enqueues the 6-hour periodic WorkManager reconciler.
         * Called from `MedvixApplication.onCreate()` (post-splash) and
         * `MedVixBootReceiver.onReceive()`.
         */
        fun schedulePeriodic(context: Context) {
            val appCtx = context.applicationContext
            val request = PeriodicWorkRequestBuilder<StudyReminderWorker>(
                repeatInterval = 6L,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
                flexTimeInterval = 30L,
                flexTimeIntervalTimeUnit = TimeUnit.MINUTES
            )
                .addTag(PERIODIC_WORK_NAME)
                .build()

            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        /**
         * Triggers an immediate one-shot reconciliation (e.g. after login or
         * importing a study timetable).
         */
        fun triggerImmediateReconcile(context: Context) {
            val appCtx = context.applicationContext
            val request = OneTimeWorkRequestBuilder<StudyReminderWorker>()
                .addTag(IMMEDIATE_WORK_NAME)
                .build()

            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /**
         * Called directly by Compose Profile / Study Settings UI when the user
         * toggles daily reminders or changes their preferred reminder time.
         */
        fun updateReminderSchedule(
            context: Context,
            enabled: Boolean,
            hour: Int = DEFAULT_REMINDER_HOUR,
            minute: Int = DEFAULT_REMINDER_MINUTE
        ) {
            val appCtx = context.applicationContext
            val clampedHour = hour.coerceIn(0, 23)
            val clampedMinute = minute.coerceIn(0, 59)

            runCatching {
                val prefs = MedvixApplication.from(appCtx).container.appPreferences
                prefs.setBoolean(PREF_STUDY_REMINDERS_ENABLED, enabled)
                prefs.setInt(PREF_REMINDER_HOUR, clampedHour)
                prefs.setInt(PREF_REMINDER_MINUTE, clampedMinute)
            }

            if (!enabled) {
                NotificationHelper.cancelAlarm(appCtx, DAILY_STUDY_REMINDER_ID)
                NotificationHelper.removePersistedReminder(appCtx, DAILY_STUDY_REMINDER_ID)
                NotificationHelper.cancelAlarm(appCtx, STREAK_PROTECT_REMINDER_ID)
                NotificationHelper.removePersistedReminder(appCtx, STREAK_PROTECT_REMINDER_ID)
            }

            triggerImmediateReconcile(appCtx)
        }

        /**
         * Cancels periodic reconciliation and all scheduled study alarms (e.g. on logout).
         */
        fun cancelAll(context: Context) {
            val appCtx = context.applicationContext
            WorkManager.getInstance(appCtx).cancelUniqueWork(PERIODIC_WORK_NAME)
            WorkManager.getInstance(appCtx).cancelUniqueWork(IMMEDIATE_WORK_NAME)
            NotificationHelper.cancelAlarm(appCtx, DAILY_STUDY_REMINDER_ID)
            NotificationHelper.removePersistedReminder(appCtx, DAILY_STUDY_REMINDER_ID)
            NotificationHelper.cancelAlarm(appCtx, STREAK_PROTECT_REMINDER_ID)
            NotificationHelper.removePersistedReminder(appCtx, STREAK_PROTECT_REMINDER_ID)
        }
    }

    override suspend fun doWork(): Result {
        val appCtx = applicationContext
        NotificationHelper.createNotificationChannels(appCtx)

        val container = runCatching {
            MedvixApplication.from(appCtx).container
        }.getOrNull() ?: return Result.retry()

        val prefs = container.appPreferences
        val now = System.currentTimeMillis()

        // 1. Audit and re-arm any valid future persisted AlarmManager entries
        reconcilePersistedAlarms(appCtx, now)

        // 2. Check authentication & notification opt-in preferences
        val userId = container.accountRepository.getCurrentUserId()
        val masterNotificationsOn = prefs.getBoolean(PREF_NOTIFICATIONS_ENABLED, true)
        val studyRemindersOn = prefs.getBoolean(PREF_STUDY_REMINDERS_ENABLED, true)

        if (userId.isNullOrBlank() || !masterNotificationsOn || !studyRemindersOn) {
            NotificationHelper.cancelAlarm(appCtx, DAILY_STUDY_REMINDER_ID)
            NotificationHelper.removePersistedReminder(appCtx, DAILY_STUDY_REMINDER_ID)
            NotificationHelper.cancelAlarm(appCtx, STREAK_PROTECT_REMINDER_ID)
            NotificationHelper.removePersistedReminder(appCtx, STREAK_PROTECT_REMINDER_ID)
            Log.i(TAG, "Study reminders inactive (auth=${!userId.isNullOrBlank()}, enabled=$studyRemindersOn)")
            return Result.success()
        }

        // 3. Reconcile custom user study-planner reminders stored in AppPreferences
        reconcilePlannerReminders(appCtx, prefs, now)

        // 4. Arm the recurring daily study reminder for the next eligible slot
        val hour = prefs.getInt(PREF_REMINDER_HOUR, DEFAULT_REMINDER_HOUR).coerceIn(0, 23)
        val minute = prefs.getInt(PREF_REMINDER_MINUTE, DEFAULT_REMINDER_MINUTE).coerceIn(0, 59)
        val lastStudyMs = prefs.getLong(PREF_LAST_STUDY_MS, 0L)
        val streakDays = prefs.getInt(PREF_STREAK_DAYS, 0)

        val nextTriggerMs = computeNextDailyTriggerMillis(
            targetHour = hour,
            targetMinute = minute,
            nowMillis = now,
            lastStudyMillis = lastStudyMs
        )

        val (title, body, subtitle) = buildDailyReminderCopy(streakDays)

        val dailyReminder = NotificationHelper.Reminder(
            id = DAILY_STUDY_REMINDER_ID,
            title = title,
            body = body,
            route = "/exam?mode=quick&count=10",
            triggerAtMillis = nextTriggerMs,
            type = "study_reminder",
            subtitle = subtitle
        )

        NotificationHelper.savePersistedReminder(appCtx, dailyReminder)
        NotificationHelper.scheduleAlarm(appCtx, dailyReminder)

        Log.i(
            TAG,
            "Reconciled daily study reminder for $hour:${minute.toString().padStart(2, '0')} " +
                "(triggerAt=$nextTriggerMs, streak=$streakDays)"
        )

        return Result.success()
    }

    // ========================================================================
    // INTERNAL RECONCILIATION & SCHEDULING HELPERS
    // ========================================================================

    private fun reconcilePersistedAlarms(context: Context, now: Long) {
        val persisted = NotificationHelper.loadPersistedReminders(context)
        if (persisted.isEmpty()) return

        val survivors = ArrayList<NotificationHelper.Reminder>(persisted.size)
        for (reminder in persisted) {
            if (reminder.triggerAtMillis > now) {
                NotificationHelper.scheduleAlarm(context, reminder)
                survivors.add(reminder)
            }
        }

        if (survivors.size != persisted.size) {
            NotificationHelper.replacePersistedReminders(context, survivors)
        }
    }

    private fun reconcilePlannerReminders(
        context: Context,
        prefs: AppPreferences,
        now: Long
    ) {
        val rawJson = prefs.getString(PREF_PLANNER_REMINDERS_JSON, null) ?: return
        if (!rawJson.trimStart().startsWith("[")) return

        runCatching {
            val array = JSONArray(rawJson)
            val keptArray = JSONArray()

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val triggerAt = obj.optLong("triggerAtMillis", 0L)
                if (triggerAt <= now) continue

                val id = obj.optInt("id", 0).let { rawId ->
                    if (rawId != 0) rawId else ("planner_$i".hashCode() and 0x7FFFFFFF)
                }
                val title = obj.optString("title", "Planned Study Session")
                    .ifBlank { "Planned Study Session" }
                val body = obj.optString("body", "Your scheduled MedVix revision session is starting now.")
                val route = obj.optString("route", "/exam")
                    .takeIf { NotificationHelper.validateRoute(it) }
                    ?: "/exam"
                val subtitle = obj.optString("subtitle", "Study Planner")
                    .takeIf { it.isNotBlank() }

                val reminder = NotificationHelper.Reminder(
                    id = id,
                    title = title,
                    body = body,
                    route = route,
                    triggerAtMillis = triggerAt,
                    type = "study_reminder",
                    subtitle = subtitle
                )

                NotificationHelper.savePersistedReminder(context, reminder)
                NotificationHelper.scheduleAlarm(context, reminder)
                keptArray.put(obj)
            }

            if (keptArray.length() != array.length()) {
                if (keptArray.length() == 0) {
                    prefs.remove(PREF_PLANNER_REMINDERS_JSON)
                } else {
                    prefs.setString(PREF_PLANNER_REMINDERS_JSON, keptArray.toString())
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed reconciling planner reminders: ${err.message}")
        }
    }

    private fun computeNextDailyTriggerMillis(
        targetHour: Int,
        targetMinute: Int,
        nowMillis: Long,
        lastStudyMillis: Long
    ): Long {
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMillis }

        val alreadyStudiedToday = if (lastStudyMillis > 0L) {
            val studyCal = Calendar.getInstance().apply { timeInMillis = lastStudyMillis }
            studyCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
                studyCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        } else {
            false
        }

        val targetCal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, targetMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        // Advance to tomorrow if user already studied today or today's window has passed
        if (alreadyStudiedToday || targetCal.timeInMillis <= nowMillis + MIN_FUTURE_BUFFER_MS) {
            targetCal.add(Calendar.DAY_OF_YEAR, 1)
        }

        return targetCal.timeInMillis
    }

    private fun buildDailyReminderCopy(streakDays: Int): Triple<String, String, String> {
        return when {
            streakDays >= 7 -> Triple(
                "Protect Your $streakDays-Day Streak 🔥",
                "Complete a quick 10-question revision sprint on MedVix today to keep your momentum unbroken.",
                "$streakDays-Day Study Streak"
            )
            streakDays >= 2 -> Triple(
                "Keep Your $streakDays-Day Streak Going 📚",
                "Consistency builds clinical mastery. Take 5 minutes for a targeted practice set.",
                "Daily Revision"
            )
            else -> Triple(
                "Time for Your Daily MedVix Revision 🧠",
                "Sharpen your clinical recall with a quick 10-question practice session.",
                "Study Reminder"
            )
        }
    }
}