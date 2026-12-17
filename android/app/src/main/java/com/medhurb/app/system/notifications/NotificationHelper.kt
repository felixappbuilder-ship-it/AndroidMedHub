package com.medhurb.app.system.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.medhurb.app.MainActivity
import com.medhurb.app.R
import com.medhurb.app.data.repository.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * ============================================================================
 * NotificationHelper — Native Android Rich Notification & Reminder Engine
 * ============================================================================
 * Pure Kotlin replacement for `MedVixNotifications.java` (zero WebView / zero JS).
 *
 * Parses and renders every backend JSON / FCM notification field:
 *  - Core: `id`/`notificationId`/`_id`, `title`, `body`/`message` (HTML-cleaned),
 *    `subtitle`/`subText` (or auto-derived from `type` + `data`), `summaryText`,
 *    `type`/`category`, `priority` (`critical`, `high`, `normal`, `low`, `silent`),
 *    `route`/`deepLink`, `timestamp`/`createdAt`, `badge`/`unreadCount`.
 *  - Rich Visuals: `largeIcon`/`avatarUrl` (circular crop), `imageUrl`/`bigPicture`/
 *    `media.url` (`BigPictureStyle`), `inboxLines`/`lines` (`InboxStyle`),
 *    `progress` (`value`, `max`, `indeterminate`), `accentColor`/`color` (or semantic
 *    brand color by category), `groupKey`/`tag` with automatic group bundling.
 *  - Interactive Actions: up to 3 `NotificationCompat.Action` buttons supporting
 *    deep-link routes (`route`) or background actions (`mark_read`, `api`).
 *  - Local File Exports: `showFileNotification(...)` with `FLAG_GRANT_READ_URI_PERMISSION`.
 *  - Exact/Inexact Alarms: `scheduleReminder(...)`, `cancelReminder(...)`, and
 *    `SharedPreferences` persistence shared with [MedVixBootReceiver] and
 *    [MedVixNotificationReceiver].
 */
class NotificationHelper(
    context: Context
) {
    private val appContext: Context = context.applicationContext

    fun createNotificationChannels() = Companion.createNotificationChannels(appContext)

    fun hasNotificationPermission(): Boolean = Companion.hasNotificationPermission(appContext)

    fun isChannelEnabled(channelId: String = CHANNEL_GENERAL): Boolean =
        Companion.isChannelEnabled(appContext, channelId)

    fun openSystemNotificationSettings() = Companion.openSystemNotificationSettings(appContext)

    fun showNotification(
        notificationId: Int,
        title: String,
        body: String,
        channelId: String = CHANNEL_GENERAL,
        route: String = "/",
        type: String = "general",
        subtitle: String? = null,
        imageUrl: String? = null,
        largeIconUrl: String? = null,
        accentColorHex: String? = null
    ) {
        val payload = RichNotificationPayload(
            id = notificationId,
            title = title,
            body = body,
            type = type,
            channelIdOverride = channelId,
            route = route,
            subtitle = subtitle,
            imageUrl = imageUrl,
            largeIconUrl = largeIconUrl,
            accentColorHex = accentColorHex
        )
        showRichNotificationAsync(appContext, payload)
    }

    suspend fun showRichNotification(payload: RichNotificationPayload) {
        Companion.showRichNotification(appContext, payload)
    }

    fun showFileNotification(
        id: Int,
        title: String,
        body: String,
        fileUri: Uri,
        mimeType: String? = "application/pdf",
        route: String? = null
    ) {
        Companion.showFileNotification(appContext, id, title, body, fileUri, mimeType, route)
    }

    fun scheduleReminder(reminder: Reminder) {
        Companion.createNotificationChannels(appContext)
        Companion.savePersistedReminder(appContext, reminder)
        Companion.scheduleAlarm(appContext, reminder)
    }

    fun cancelReminder(id: Int) {
        Companion.cancelAlarm(appContext, id)
        Companion.removePersistedReminder(appContext, id)
    }

    fun cancelAllNotificationsAndReminders() {
        for (r in Companion.loadPersistedReminders(appContext)) {
            Companion.cancelAlarm(appContext, r.id)
        }
        Companion.clearPersistedReminders(appContext)
        NotificationManagerCompat.from(appContext).cancelAll()
    }

    companion object {
        const val TAG = "MedVixNotifications"

        // Shared storage keys — 100% compatible with legacy installs & receivers
        const val PREFS_NAME = "medvix_notification_state"
        const val KEY_PENDING_ROUTE = "pending_route"
        const val KEY_FCM_TOKEN = "fcm_token"
        const val KEY_FCM_TOKEN_AT = "fcm_token_updated_at"
        const val KEY_REMINDERS = "scheduled_reminders"

        // Intent extras & actions
        const val ACTION_OPEN_NOTIFICATION = "com.medvix.OPEN_NOTIFICATION"
        const val ACTION_NOTIFICATION_BUTTON = "com.medvix.NOTIFICATION_ACTION_BUTTON"
        const val EXTRA_NOTIFICATION_ROUTE = "medvix_notification_route"
        const val EXTRA_NOTIFICATION_ID = "medvix_notification_id"
        const val EXTRA_BACKEND_NOTIFICATION_ID = "medvix_backend_notification_id"
        const val EXTRA_BUTTON_ACTION = "medvix_button_action"
        const val EXTRA_BUTTON_API = "medvix_button_api"
        const val EXTRA_BUTTON_DATA_JSON = "medvix_button_data_json"

        // Semantic Android Notification Channels
        const val CHANNEL_CRITICAL = "medvix_critical"
        const val CHANNEL_ANNOUNCEMENTS = "medvix_announcements"
        const val CHANNEL_GENERAL = "medvix_general"
        const val CHANNEL_SILENT = "medvix_silent"

        private const val GROUP_KEY_PREFIX = "com.medhurb.app.NOTIF_GROUP_"
        private const val IMAGE_CONNECT_TIMEOUT_MS = 4_000
        private const val IMAGE_READ_TIMEOUT_MS = 5_000
        private const val MAX_LARGE_ICON_PX = 256
        private const val MAX_BIG_PICTURE_W_PX = 1024
        private const val MAX_BIG_PICTURE_H_PX = 512

        // Brand palette for semantic notification accents
        private const val COLOR_BRAND_CYAN = 0xFF0EA5E9.toInt()
        private const val COLOR_EMERALD = 0xFF10B981.toInt()
        private const val COLOR_AMBER = 0xFFF59E0B.toInt()
        private const val COLOR_CRIMSON = 0xFFEF4444.toInt()
        private const val COLOR_INDIGO = 0xFF6366F1.toInt()

        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // ====================================================================
        // 1. MULTI-CHANNEL SETUP
        // ====================================================================

        fun createNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val channels = listOf(
                NotificationChannel(
                    CHANNEL_CRITICAL,
                    "Security & Urgent Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Account security alerts, payment failures, and expiry warnings"
                    enableLights(true)
                    lightColor = COLOR_CRIMSON
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0L, 220L, 120L, 220L)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
                NotificationChannel(
                    CHANNEL_ANNOUNCEMENTS,
                    "Announcements & Shared Content",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Shared exams, notes, challenges, rewards, and MedVix announcements"
                    enableLights(true)
                    lightColor = COLOR_BRAND_CYAN
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(
                    CHANNEL_GENERAL,
                    "Study Reminders & Updates",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Scheduled study reminders, exam results, and exported PDFs"
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(
                    CHANNEL_SILENT,
                    "Background & Low Priority Updates",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Quiet informational updates and sync summaries"
                    setShowBadge(false)
                }
            )

            nm.createNotificationChannels(channels)
        }

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun isChannelEnabled(context: Context, channelId: String = CHANNEL_GENERAL): Boolean {
            if (!hasNotificationPermission(context)) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
            val channel = nm.getNotificationChannel(channelId) ?: return true
            return channel.importance != NotificationManager.IMPORTANCE_NONE
        }

        fun openSystemNotificationSettings(context: Context) {
            runCatching {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }.onFailure { e ->
                Log.e(TAG, "openSystemNotificationSettings failed", e)
            }
        }

        // ====================================================================
        // 2. RICH BACKEND PAYLOAD MODEL & UNIVERSAL JSON/FCM PARSER
        // ====================================================================

        data class NotificationActionSpec(
            val id: String,
            val title: String,
            val route: String? = null,
            val api: String? = null,
            val dataJson: String? = null
        )

        data class RichNotificationPayload(
            val id: Int,
            val backendId: String? = null,
            val title: String,
            val body: String,
            val type: String = "general",
            val priority: String = "normal",
            val channelIdOverride: String? = null,
            val route: String = "/",
            val subtitle: String? = null,
            val summaryText: String? = null,
            val senderName: String? = null,
            val timestampMillis: Long = System.currentTimeMillis(),
            val groupKey: String? = null,
            val badgeCount: Int? = null,
            val accentColorHex: String? = null,
            val largeIconUrl: String? = null,
            val imageUrl: String? = null,
            val inboxLines: List<String> = emptyList(),
            val progressValue: Int? = null,
            val progressMax: Int = 100,
            val progressIndeterminate: Boolean = false,
            val actions: List<NotificationActionSpec> = emptyList(),
            val silent: Boolean = false,
            val ongoing: Boolean = false,
            val autoCancel: Boolean = true
        ) {
            companion object {
                /**
                 * Parses flat FCM `RemoteMessage.getData()` maps OR nested JSON strings
                 * (`data`, `media`, `progress`, `actions`, `inboxLines`) into a complete
                 * [RichNotificationPayload].
                 */
                fun fromMap(
                    rawMap: Map<String, String>,
                    fallbackMessageId: String? = null
                ): RichNotificationPayload {
                    // Merge nested `data` JSON object if the backend wrapped fields inside `data`
                    val merged = LinkedHashMap<String, String>(rawMap)
                    rawMap["data"]?.let { nestedRaw ->
                        if (nestedRaw.trimStart().startsWith("{")) {
                            runCatching {
                                val nested = JSONObject(nestedRaw)
                                val keys = nested.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    if (!merged.containsKey(k) && !nested.isNull(k)) {
                                        merged[k] = nested.get(k).toString()
                                    }
                                }
                            }
                        }
                    }

                    val backendId = merged["notificationId"]
                        ?: merged["_id"]
                        ?: merged["id"]
                    val numericId = resolveStableNotificationId(backendId, fallbackMessageId)

                    val type = (merged["type"] ?: merged["category"] ?: "general")
                        .trim()
                        .ifEmpty { "general" }

                    val rawTitle = merged["title"] ?: merged["subject"] ?: ""
                    val title = cleanHtmlText(rawTitle).ifBlank { "MedVix" }

                    val rawBody = merged["body"] ?: merged["message"] ?: merged["text"] ?: ""
                    val body = cleanHtmlText(rawBody)

                    val priority = (merged["priority"]
                        ?: if (merged["important"].equals("true", true)) "high" else null
                        ?: defaultPriorityForType(type))
                        .lowercase(Locale.US)

                    val explicitSubtitle = merged["subtitle"] ?: merged["subText"]
                    val derivedSubtitle = explicitSubtitle?.takeIf { it.isNotBlank() }
                        ?: NotificationRepository.getSubtitleForType(type, merged).takeIf { it.isNotBlank() }
                        ?: merged["senderName"]?.takeIf { it.isNotBlank() }?.let { "From $it" }

                    val route = (merged["route"] ?: merged["deepLink"] ?: merged["url"] ?: "/")
                        .trim()
                        .ifEmpty { "/" }

                    val timestamp = merged["timestamp"]?.toLongOrNull()
                        ?: merged["createdAt"]?.toLongOrNull()
                        ?: System.currentTimeMillis()

                    // Parse `media` JSON object (`{"type":"image","url":"..."}`) or flat keys
                    var resolvedImageUrl = merged["imageUrl"]
                        ?: merged["image"]
                        ?: merged["bigPicture"]
                        ?: merged["picture"]
                    merged["media"]?.let { mediaRaw ->
                        if (mediaRaw.trimStart().startsWith("{")) {
                            runCatching {
                                val mObj = JSONObject(mediaRaw)
                                val mType = mObj.optString("type", "image")
                                val mUrl = mObj.optString("url", "")
                                if (mUrl.isNotBlank() && (mType == "image" || resolvedImageUrl.isNullOrBlank())) {
                                    resolvedImageUrl = mUrl
                                }
                            }
                        }
                    }

                    val largeIconUrl = merged["largeIcon"]
                        ?: merged["largeIconUrl"]
                        ?: merged["avatarUrl"]
                        ?: merged["iconUrl"]

                    // Parse `progress` JSON (`{"value":50,"max":100,"indeterminate":false}`) or flat keys
                    var progVal = merged["progressValue"]?.toIntOrNull()
                    var progMax = merged["progressMax"]?.toIntOrNull() ?: 100
                    var progIndet = merged["progressIndeterminate"].equals("true", ignoreCase = true)
                    merged["progress"]?.let { progRaw ->
                        if (progRaw.trimStart().startsWith("{")) {
                            runCatching {
                                val pObj = JSONObject(progRaw)
                                if (pObj.has("value")) progVal = pObj.optInt("value")
                                if (pObj.has("max")) progMax = pObj.optInt("max", 100)
                                if (pObj.has("indeterminate")) {
                                    progIndet = pObj.optBoolean("indeterminate", false)
                                }
                            }
                        }
                    }

                    // Parse `inboxLines` / `lines` JSON array or newline list
                    val inboxLines = parseInboxLines(merged["inboxLines"] ?: merged["lines"])

                    // Parse up to 3 interactive action buttons from `actions` JSON array
                    val actions = parseActionSpecs(merged["actions"], backendId, route)

                    return RichNotificationPayload(
                        id = numericId,
                        backendId = backendId,
                        title = title,
                        body = body,
                        type = type,
                        priority = priority,
                        channelIdOverride = merged["channelId"]?.takeIf { it.isNotBlank() },
                        route = route,
                        subtitle = derivedSubtitle,
                        summaryText = merged["summaryText"]?.takeIf { it.isNotBlank() },
                        senderName = merged["senderName"]?.takeIf { it.isNotBlank() },
                        timestampMillis = timestamp,
                        groupKey = (merged["groupKey"] ?: merged["tag"] ?: merged["collapseKey"])
                            ?.takeIf { it.isNotBlank() }
                            ?: defaultGroupForType(type),
                        badgeCount = (merged["badge"] ?: merged["unreadCount"])?.toIntOrNull(),
                        accentColorHex = merged["accentColor"] ?: merged["color"],
                        largeIconUrl = largeIconUrl?.takeIf { it.isNotBlank() },
                        imageUrl = resolvedImageUrl?.takeIf { it.isNotBlank() },
                        inboxLines = inboxLines,
                        progressValue = progVal,
                        progressMax = progMax.coerceAtLeast(1),
                        progressIndeterminate = progIndet,
                        actions = actions,
                        silent = merged["silent"].equals("true", true) || priority == "silent",
                        ongoing = merged["ongoing"].equals("true", true) || merged["sticky"].equals("true", true),
                        autoCancel = !merged["autoCancel"].equals("false", true)
                    )
                }

                fun fromJsonString(jsonStr: String, fallbackMessageId: String? = null): RichNotificationPayload {
                    val obj = JSONObject(jsonStr)
                    val map = LinkedHashMap<String, String>()
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (!obj.isNull(k)) {
                            map[k] = obj.get(k).toString()
                        }
                    }
                    return fromMap(map, fallbackMessageId)
                }
            }
        }

        // ====================================================================
        // 3. RICH ANDROID NOTIFICATION RENDERING
        // ====================================================================

        /**
         * Non-blocking launcher that fetches any remote `largeIconUrl` / `imageUrl`
         * on [Dispatchers.IO] and posts the styled notification immediately.
         */
        fun showRichNotificationAsync(context: Context, payload: RichNotificationPayload) {
            ioScope.launch {
                showRichNotification(context.applicationContext, payload)
            }
        }

        /**
         * Suspends while downloading bounded remote images (if present), builds the
         * styled [NotificationCompat.Builder] with `BigPictureStyle` / `InboxStyle` /
         * `BigTextStyle`, progress bar, semantic accent color, group summary, and
         * action buttons, and posts via [NotificationManagerCompat].
         */
        suspend fun showRichNotification(context: Context, payload: RichNotificationPayload) {
            createNotificationChannels(context)

            if (!hasNotificationPermission(context)) {
                Log.w(TAG, "Skipping notification id=${payload.id}: POST_NOTIFICATIONS not granted")
                return
            }

            val channelId = resolveChannelId(payload)
            val safeRoute = if (validateRoute(payload.route)) payload.route else "/"

            // Download optional largeIcon (avatar) and bigPicture (banner) safely on IO
            val largeIconBitmap: Bitmap? = payload.largeIconUrl?.let { url ->
                withContext(Dispatchers.IO) {
                    fetchBoundedBitmap(url, MAX_LARGE_ICON_PX, MAX_LARGE_ICON_PX, circularCrop = true)
                }
            }
            val bigPictureBitmap: Bitmap? = payload.imageUrl?.let { url ->
                withContext(Dispatchers.IO) {
                    fetchBoundedBitmap(url, MAX_BIG_PICTURE_W_PX, MAX_BIG_PICTURE_H_PX, circularCrop = false)
                }
            }

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_NOTIFICATION
                putExtra(EXTRA_NOTIFICATION_ROUTE, safeRoute)
                putExtra(EXTRA_NOTIFICATION_ID, payload.id)
                payload.backendId?.let { putExtra(EXTRA_BACKEND_NOTIFICATION_ID, it) }
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

            val tapPendingIntent = PendingIntent.getActivity(
                context,
                payload.id,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val accentColor = resolveAccentColor(payload)
            val groupIdentifier = GROUP_KEY_PREFIX + (payload.groupKey ?: "general")

            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_medvix_notification)
                .setColor(accentColor)
                .setColorized(false)
                .setContentTitle(payload.title)
                .setContentText(payload.body)
                .setContentIntent(tapPendingIntent)
                .setWhen(payload.timestampMillis)
                .setShowWhen(true)
                .setAutoCancel(payload.autoCancel)
                .setOngoing(payload.ongoing)
                .setSilent(payload.silent)
                .setPriority(resolveCompatPriority(payload))
                .setCategory(resolveNotificationCategory(payload.type))
                .setVisibility(resolveVisibility(payload.type))
                .setGroup(groupIdentifier)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)

            payload.subtitle?.let { builder.setSubText(it) }
            payload.badgeCount?.takeIf { it > 0 }?.let { builder.setNumber(it) }
            if (largeIconBitmap != null) {
                builder.setLargeIcon(largeIconBitmap)
            }

            // Native progress bar (e.g., offline pack download, PDF export, sync)
            if (payload.progressValue != null || payload.progressIndeterminate) {
                builder.setProgress(
                    payload.progressMax,
                    (payload.progressValue ?: 0).coerceIn(0, payload.progressMax),
                    payload.progressIndeterminate
                )
            }

            // Adaptive rich expand style: BigPicture -> InboxStyle -> BigTextStyle
            when {
                bigPictureBitmap != null -> {
                    val style = NotificationCompat.BigPictureStyle()
                        .bigPicture(bigPictureBitmap)
                        .setBigContentTitle(payload.title)
                        .setSummaryText(payload.summaryText ?: payload.body)
                    // Hide duplicate largeIcon thumbnail when expanded
                    style.bigLargeIcon(null as Bitmap?)
                    builder.setStyle(style)
                }

                payload.inboxLines.isNotEmpty() -> {
                    val inbox = NotificationCompat.InboxStyle()
                        .setBigContentTitle(payload.title)
                    payload.summaryText?.let { inbox.setSummaryText(it) }
                    for (line in payload.inboxLines.take(7)) {
                        inbox.addLine(line)
                    }
                    builder.setStyle(inbox)
                }

                payload.body.isNotEmpty() -> {
                    val bigText = NotificationCompat.BigTextStyle()
                        .bigText(payload.body)
                        .setBigContentTitle(payload.title)
                    (payload.summaryText ?: payload.subtitle)?.let {
                        bigText.setSummaryText(it)
                    }
                    builder.setStyle(bigText)
                }
            }

            // Attach up to 3 native action buttons
            payload.actions.take(3).forEachIndexed { index, spec ->
                val actionPi = buildActionPendingIntent(context, payload, spec, index)
                builder.addAction(
                    NotificationCompat.Action.Builder(
                        0,
                        spec.title,
                        actionPi
                    ).build()
                )
            }

            try {
                val nmCompat = NotificationManagerCompat.from(context)
                nmCompat.notify(payload.id, builder.build())
                postGroupSummaryIfNeeded(context, nmCompat, channelId, groupIdentifier, payload, accentColor)
            } catch (e: SecurityException) {
                Log.w(TAG, "notify() rejected for id=${payload.id}", e)
            }
        }

        /**
         * Posts a notification on [CHANNEL_GENERAL] that opens an exported PDF or
         * document directly inside MedVix with `FLAG_GRANT_READ_URI_PERMISSION`.
         */
        fun showFileNotification(
            context: Context,
            id: Int,
            title: String,
            body: String,
            fileUri: Uri,
            mimeType: String? = "application/pdf",
            route: String? = null
        ) {
            createNotificationChannels(context)
            if (!hasNotificationPermission(context)) return

            val safeMime = mimeType?.takeIf { it.isNotBlank() } ?: "application/pdf"
            val openIntent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(fileUri, safeMime)
                if (validateRoute(route)) {
                    putExtra(EXTRA_NOTIFICATION_ROUTE, route)
                }
                putExtra(EXTRA_NOTIFICATION_ID, id)
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

            val tapIntent = PendingIntent.getActivity(
                context,
                id,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val safeTitle = title.trim().ifEmpty { "MedVix Document Ready" }
            val safeBody = body.trim()

            val notification = NotificationCompat.Builder(context, CHANNEL_GENERAL)
                .setSmallIcon(R.drawable.ic_medvix_notification)
                .setColor(COLOR_EMERALD)
                .setContentTitle(safeTitle)
                .setContentText(safeBody)
                .setSubText("PDF Document")
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(safeBody)
                        .setBigContentTitle(safeTitle)
                )
                .setContentIntent(tapIntent)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()

            try {
                NotificationManagerCompat.from(context).notify(id, notification)
            } catch (e: SecurityException) {
                Log.w(TAG, "showFileNotification notify() rejected", e)
            }
        }

        // ====================================================================
        // 4. GROUP BUNDLING & ACTION BUTTON PENDING INTENTS
        // ====================================================================

        private fun postGroupSummaryIfNeeded(
            context: Context,
            nmCompat: NotificationManagerCompat,
            channelId: String,
            groupIdentifier: String,
            latest: RichNotificationPayload,
            accentColor: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val activeInGroup = nm.activeNotifications.filter { sbn ->
                sbn.notification.group == groupIdentifier &&
                    (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
            }
            if (activeInGroup.size < 2) return

            val inboxStyle = NotificationCompat.InboxStyle()
                .setBigContentTitle("${activeInGroup.size} MedVix updates")
                .setSummaryText(groupDisplayTitle(latest.groupKey))

            activeInGroup.take(5).forEach { sbn ->
                val t = sbn.notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                val b = sbn.notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                val line = if (t.isNotBlank() && b.isNotBlank()) "$t: $b" else t.ifBlank { b }
                if (line.isNotBlank()) inboxStyle.addLine(line)
            }

            val summaryIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_NOTIFICATION
                putExtra(EXTRA_NOTIFICATION_ROUTE, "/notifications")
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val summaryPi = PendingIntent.getActivity(
                context,
                groupIdentifier.hashCode(),
                summaryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val summary = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_medvix_notification)
                .setColor(accentColor)
                .setContentTitle("MedVix")
                .setContentText("${activeInGroup.size} new notifications")
                .setStyle(inboxStyle)
                .setGroup(groupIdentifier)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setContentIntent(summaryPi)
                .setAutoCancel(true)
                .build()

            runCatching {
                nmCompat.notify(groupIdentifier.hashCode(), summary)
            }
        }

        private fun buildActionPendingIntent(
            context: Context,
            payload: RichNotificationPayload,
            spec: NotificationActionSpec,
            index: Int
        ): PendingIntent {
            val requestCode = (payload.id * 31) + index + 1000

            // If the action button specifies a route and no background API call, open MainActivity directly
            if (!spec.route.isNullOrBlank() && spec.api.isNullOrBlank()) {
                val safeTarget = if (validateRoute(spec.route)) spec.route else "/"
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_OPEN_NOTIFICATION
                    putExtra(EXTRA_NOTIFICATION_ROUTE, safeTarget)
                    putExtra(EXTRA_NOTIFICATION_ID, payload.id)
                    payload.backendId?.let { putExtra(EXTRA_BACKEND_NOTIFICATION_ID, it) }
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                return PendingIntent.getActivity(
                    context,
                    requestCode,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            // Otherwise route to MedVixNotificationReceiver to execute background action (e.g. Mark Read)
            val broadcastIntent = Intent(context, MedVixNotificationReceiver::class.java).apply {
                action = ACTION_NOTIFICATION_BUTTON
                putExtra("id", payload.id)
                payload.backendId?.let { putExtra(EXTRA_BACKEND_NOTIFICATION_ID, it) }
                putExtra(EXTRA_BUTTON_ACTION, spec.id)
                spec.api?.let { putExtra(EXTRA_BUTTON_API, it) }
                spec.route?.let { putExtra("route", it) }
                spec.dataJson?.let { putExtra(EXTRA_BUTTON_DATA_JSON, it) }
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                broadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        // ====================================================================
        // 5. ALARM SCHEDULING & PERSISTENCE (`MedVixBootReceiver` & `Receiver`)
        // ====================================================================

        data class Reminder(
            val id: Int,
            val title: String,
            val body: String,
            val route: String,
            val triggerAtMillis: Long,
            val type: String = "study_reminder",
            val subtitle: String? = null
        ) {
            fun toJson(): JSONObject = JSONObject().apply {
                put("id", id)
                put("title", title)
                put("body", body)
                put("route", route)
                put("triggerAtMillis", triggerAtMillis)
                put("type", type)
                subtitle?.let { put("subtitle", it) }
            }

            companion object {
                fun fromJson(o: JSONObject): Reminder? = try {
                    Reminder(
                        id = o.getInt("id"),
                        title = o.optString("title", ""),
                        body = o.optString("body", ""),
                        route = o.optString("route", "/"),
                        triggerAtMillis = o.getLong("triggerAtMillis"),
                        type = o.optString("type", "study_reminder"),
                        subtitle = o.optString("subtitle", "").takeIf { it.isNotBlank() }
                    )
                } catch (_: JSONException) {
                    null
                }
            }
        }

        fun scheduleAlarm(context: Context, r: Reminder) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

            val intent = Intent(context, MedVixNotificationReceiver::class.java).apply {
                putExtra("id", r.id)
                putExtra("title", r.title)
                putExtra("body", r.body)
                putExtra("route", r.route)
                putExtra("type", r.type)
                r.subtitle?.let { putExtra("subtitle", it) }
            }

            val pi = PendingIntent.getBroadcast(
                context,
                r.id,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
            } else {
                true
            }

            try {
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMillis, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMillis, pi)
                }
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMillis, pi)
            }
        }

        fun cancelAlarm(context: Context, id: Int) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, MedVixNotificationReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                id,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
        }

        fun loadPersistedReminders(context: Context): List<Reminder> {
            val out = ArrayList<Reminder>()
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_REMINDERS, "[]") ?: "[]"
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    Reminder.fromJson(o)?.let { out.add(it) }
                }
            } catch (e: JSONException) {
                Log.w(TAG, "Corrupt reminders JSON — discarding", e)
            }
            return out
        }

        fun savePersistedReminder(context: Context, r: Reminder) {
            val next = loadPersistedReminders(context)
                .filterNot { it.id == r.id }
                .toMutableList()
            next.add(r)
            replacePersistedReminders(context, next)
        }

        fun removePersistedReminder(context: Context, id: Int) {
            val next = loadPersistedReminders(context).filterNot { it.id == id }
            replacePersistedReminders(context, next)
        }

        fun clearPersistedReminders(context: Context) {
            replacePersistedReminders(context, emptyList())
        }

        fun replacePersistedReminders(context: Context, list: List<Reminder>) {
            val arr = JSONArray()
            for (r in list) {
                runCatching { arr.put(r.toJson()) }
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_REMINDERS, arr.toString())
                .apply()
        }

        fun persistFcmToken(context: Context, token: String) {
            if (token.isBlank()) return
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_FCM_TOKEN, token)
                .putLong(KEY_FCM_TOKEN_AT, System.currentTimeMillis())
                .apply()
        }

        fun getCachedFcmToken(context: Context): String =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_FCM_TOKEN, "")
                .orEmpty()

        // ====================================================================
        // 6. VALIDATION, CLASSIFICATION & BITMAP HELPERS
        // ====================================================================

        fun validateRoute(route: String?): Boolean {
            if (route.isNullOrEmpty()) return false
            if (!route.startsWith("/")) return false
            if (route.startsWith("//")) return false
            if (route.contains('\\')) return false
            if (route.indexOf('\n') >= 0 || route.indexOf('\r') >= 0) return false
            val uri = Uri.parse(route)
            val path = uri.path
            return !path.isNullOrEmpty()
        }

        fun resolveStableNotificationId(
            backendId: String?,
            fallbackMessageId: String? = null
        ): Int {
            if (!backendId.isNullOrBlank()) {
                backendId.toIntOrNull()?.let { parsed ->
                    if (parsed != 0) return parsed and 0x7FFFFFFF
                }
                val hashed = backendId.hashCode() and 0x7FFFFFFF
                if (hashed != 0) return hashed
            }
            if (!fallbackMessageId.isNullOrBlank()) {
                val hashed = fallbackMessageId.hashCode() and 0x7FFFFFFF
                if (hashed != 0) return hashed
            }
            val fromClock = (System.currentTimeMillis() and 0x7FFFFFFFL).toInt()
            return if (fromClock != 0) fromClock else 1
        }

        private fun resolveChannelId(payload: RichNotificationPayload): String {
            payload.channelIdOverride?.let { return it }
            if (payload.silent || payload.priority == "low" || payload.priority == "silent") {
                return CHANNEL_SILENT
            }
            val t = payload.type.lowercase(Locale.US)
            return when {
                payload.priority == "critical" ||
                    t in setOf(
                        "security", "payment_failed", "subscription_expiry",
                        "subscription_expiry_warning", "new_device",
                        "admin_account_locked", "admin_force_logout", "admin_system_lockdown"
                    ) -> CHANNEL_CRITICAL

                payload.priority == "high" ||
                    t in setOf(
                        "admin_broadcast", "exam_shared", "note_shared",
                        "note_shared_with_user", "challenge_invite", "challenge_results",
                        "payment_success", "referral_reward", "trial_started",
                        "subscription_renewed"
                    ) -> CHANNEL_ANNOUNCEMENTS

                else -> CHANNEL_GENERAL
            }
        }

        private fun resolveCompatPriority(payload: RichNotificationPayload): Int {
            if (payload.silent || payload.priority == "silent") return NotificationCompat.PRIORITY_MIN
            return when (payload.priority) {
                "critical", "high" -> NotificationCompat.PRIORITY_HIGH
                "low" -> NotificationCompat.PRIORITY_LOW
                else -> NotificationCompat.PRIORITY_DEFAULT
            }
        }

        private fun resolveAccentColor(payload: RichNotificationPayload): Int {
            payload.accentColorHex?.trim()?.takeIf { it.isNotEmpty() }?.let { hex ->
                runCatching {
                    val normalized = if (hex.startsWith("#")) hex else "#$hex"
                    return Color.parseColor(normalized)
                }
            }
            return when (payload.type.lowercase(Locale.US)) {
                "payment_success", "subscription_renewed", "trial_started",
                "referral_reward", "admin_subscription_extended", "admin_trial_granted",
                "admin_agent_verified" -> COLOR_EMERALD

                "subscription_expiry", "subscription_expiry_warning",
                "challenge_timeout" -> COLOR_AMBER

                "payment_failed", "subscription_cancelled", "security",
                "new_device", "admin_account_locked", "admin_force_logout",
                "admin_subscription_terminated", "admin_system_lockdown",
                "admin_withdrawal_rejected" -> COLOR_CRIMSON

                "exam_shared", "note_shared", "note_shared_with_user",
                "challenge_invite", "challenge_created", "challenge_results" -> COLOR_INDIGO

                else -> COLOR_BRAND_CYAN
            }
        }

        private fun resolveNotificationCategory(type: String): String =
            when (type.lowercase(Locale.US)) {
                "study_reminder", "subscription_expiry", "subscription_expiry_warning" ->
                    NotificationCompat.CATEGORY_REMINDER
                "security", "new_device", "admin_account_locked", "admin_force_logout" ->
                    NotificationCompat.CATEGORY_ALARM
                "exam_shared", "note_shared", "note_shared_with_user", "challenge_invite" ->
                    NotificationCompat.CATEGORY_SOCIAL
                "admin_broadcast" ->
                    NotificationCompat.CATEGORY_RECOMMENDATION
                else ->
                    NotificationCompat.CATEGORY_STATUS
            }

        private fun resolveVisibility(type: String): Int =
            when (type.lowercase(Locale.US)) {
                "security", "new_device", "password_changed",
                "password_reset_requested", "admin_account_locked" ->
                    NotificationCompat.VISIBILITY_PRIVATE
                else ->
                    NotificationCompat.VISIBILITY_PUBLIC
            }

        private fun defaultPriorityForType(type: String): String =
            when (NotificationRepository.getPriority(type)) {
                NotificationRepository.NotificationPriority.CRITICAL -> "critical"
                NotificationRepository.NotificationPriority.HIGH -> "high"
                NotificationRepository.NotificationPriority.LOW -> "low"
                NotificationRepository.NotificationPriority.SILENT -> "silent"
                NotificationRepository.NotificationPriority.NORMAL -> "normal"
            }

        private fun defaultGroupForType(type: String): String {
            val t = type.lowercase(Locale.US)
            return when {
                t.startsWith("payment") || t.startsWith("subscription") || t == "trial_started" ->
                    "billing"
                t.startsWith("exam") || t.startsWith("challenge") ->
                    "exams"
                t.startsWith("note") ->
                    "notes"
                t == "security" || t == "new_device" || t.startsWith("admin_account") ->
                    "security"
                t == "study_reminder" ->
                    "reminders"
                else -> "general"
            }
        }

        private fun groupDisplayTitle(groupKey: String?): String =
            when (groupKey?.lowercase(Locale.US)) {
                "billing" -> "Subscription & Payments"
                "exams" -> "Exams & Challenges"
                "notes" -> "Shared Notes"
                "security" -> "Account Security"
                "reminders" -> "Study Reminders"
                else -> "MedVix Updates"
            }

        private fun cleanHtmlText(raw: String): String {
            if (raw.isBlank()) return ""
            var text = raw
            if (text.contains('<') || text.contains('&')) {
                text = text
                    .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                    .replace(Regex("</(p|li|div|h[1-6])>", RegexOption.IGNORE_CASE), "\n")
                    .replace(Regex("<[^>]+>"), "")
                    .replace("&nbsp;", " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
            }
            return text.replace(Regex("[ \\t]+"), " ")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()
        }

        private fun parseInboxLines(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) {
                runCatching {
                    val arr = JSONArray(trimmed)
                    val out = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val line = cleanHtmlText(arr.optString(i, ""))
                        if (line.isNotBlank()) out.add(line)
                    }
                    return out
                }
            }
            return trimmed.lines()
                .map { cleanHtmlText(it) }
                .filter { it.isNotBlank() }
        }

        private fun parseActionSpecs(
            rawActions: String?,
            backendId: String?,
            defaultRoute: String
        ): List<NotificationActionSpec> {
            if (rawActions.isNullOrBlank() || !rawActions.trimStart().startsWith("[")) {
                return emptyList()
            }
            return runCatching {
                val arr = JSONArray(rawActions)
                val out = ArrayList<NotificationActionSpec>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title", obj.optString("label", "")).trim()
                    if (title.isEmpty()) continue
                    val id = obj.optString("id", obj.optString("action", "action_$i"))
                    val route = obj.optString("route", "").takeIf { it.isNotBlank() }
                    val api = obj.optString("api", "").takeIf { it.isNotBlank() }
                    out.add(
                        NotificationActionSpec(
                            id = id,
                            title = title,
                            route = route ?: if (api == null && id == "open") defaultRoute else null,
                            api = api,
                            dataJson = obj.toString()
                        )
                    )
                }
                out
            }.getOrDefault(emptyList())
        }

        private fun fetchBoundedBitmap(
            urlString: String,
            maxWidth: Int,
            maxHeight: Int,
            circularCrop: Boolean
        ): Bitmap? {
            if (!urlString.startsWith("https://", ignoreCase = true)) return null
            return try {
                val url = URL(urlString)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = IMAGE_CONNECT_TIMEOUT_MS
                    readTimeout = IMAGE_READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    doInput = true
                }
                conn.connect()
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return null
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()

                // Pass 1: Bounds only
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

                // Pass 2: Downsampled decode
                var sampleSize = 1
                while ((opts.outWidth / sampleSize) > maxWidth * 2 ||
                    (opts.outHeight / sampleSize) > maxHeight * 2
                ) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                    ?: return null

                if (circularCrop) toCircularBitmap(decoded) else decoded
            } catch (e: Exception) {
                Log.w(TAG, "Image download failed ($urlString): ${e.message}")
                null
            }
        }

        private fun toCircularBitmap(source: Bitmap): Bitmap {
            val size = minOf(source.width, source.height)
            val xOffset = (source.width - size) / 2
            val yOffset = (source.height - size) / 2
            val squared = Bitmap.createBitmap(source, xOffset, yOffset, size, size)
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val rect = Rect(0, 0, size, size)
            canvas.drawARGB(0, 0, 0, 0)
            canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(squared, rect, rect, paint)
            if (squared !== source) squared.recycle()
            source.recycle()
            return output
        }
    }
}